// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase;

import consulo.application.progress.ProgressManager;
import consulo.application.util.registry.Registry;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.ui.notification.NotificationService;
import consulo.util.lang.Pair;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.log.base.HashImpl;
import git4idea.GitNotificationIdsHolder;
import git4idea.config.GitVersionSpecialty;
import git4idea.inMemory.GitObjectRepository;
import git4idea.inMemory.GitObjectRepositoryExtensions;
import git4idea.inMemory.MergeConflictException;
import git4idea.inMemory.objects.GitObject;
import git4idea.inMemory.objects.Oid;
import git4idea.inMemory.rebase.log.GitInMemoryCommitEditingOperation;
import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.interactive.GitRebaseTodoModel;
import git4idea.rebase.log.GitCommitEditingNotifications;
import git4idea.rebase.log.GitCommitEditingOperationResult;
import git4idea.repo.GitRepository;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Performs an interactive rebase without modifying the working directory and index.
 * Supports pick, reword, fixup, and drop operations on a linear sequence of commits.
 *
 * @throws MergeConflictException if rebase fails due to merge conflicts.
 */
public class GitInMemoryInteractiveRebaseProcess extends GitInMemoryCommitEditingOperation {
    private static final Map<Class<? extends GitRebaseEntry.Action>, RebaseActionProcessor> ACTION_PROCESSORS = createActionProcessors();

    public static final Set<Class<? extends GitRebaseEntry.Action>> SUPPORTED_ACTIONS = ACTION_PROCESSORS.keySet();

    private final GitInMemoryRebaseData myRebaseData;

    public GitInMemoryInteractiveRebaseProcess(GitObjectRepository objectRepo, GitInMemoryRebaseData rebaseData) {
        super(objectRepo, rebaseData.baseCommit());
        myRebaseData = rebaseData;
    }

    @Override
    protected LocalizeValue getOperationName() {
        return GitLocalize.actionGitInteractiveRebaseOperationName();
    }

    @Override
    protected LocalizeValue getFailureTitle() {
        return GitLocalize.inMemoryRebaseLogInteractiveFailedTitle();
    }

    @Override
    protected CommitEditingResult editCommits() throws VcsException {
        if (!myInitialHeadPosition.equals(myRebaseData.initialHead())) {
            throw new VcsException(GitLocalize.inMemoryRebaseFailHeadMove());
        }

        List<GitObject.Commit> baseToHeadCommitsRange = getBaseToHeadCommitsRange();
        List<Oid> firstParents = baseToHeadCommitsRange.get(0).getParentsOids();
        GitObject.Commit initialRebaseHead = firstParents.size() == 1 ? myObjectRepo.findCommit(firstParents.get(0)) : null;

        List<Pair<GitRebaseEntry, GitObject.Commit>> entriesWithCommits = new ArrayList<>();
        for (GitRebaseEntry entry : myRebaseData.entries()) {
            GitObject.Commit commit = null;
            for (GitObject.Commit rangeCommit : baseToHeadCommitsRange) {
                if (rangeCommit.getOid().hex().equals(entry.getCommit())) {
                    commit = rangeCommit;
                    break;
                }
            }
            if (commit == null) {
                throw new IllegalStateException("Couldn't find a commit corresponding to entry " + entry);
            }
            entriesWithCommits.add(Pair.create(entry, commit));
        }

        RebaseState state = new RebaseState(initialRebaseHead, List.of(), List.of());
        for (Pair<GitRebaseEntry, GitObject.Commit> entryWithCommit : entriesWithCommits) {
            GitRebaseEntry entry = entryWithCommit.getFirst();
            RebaseActionProcessor processor = ACTION_PROCESSORS.get(entry.getAction().getClass());
            if (processor == null) {
                throw new UnsupportedOperationException("Action " + entry.getAction() + " not supported in in-memory rebase");
            }
            state = processor.process(myObjectRepo, state, entryWithCommit.getSecond(), entry);
            ProgressManager.checkCanceled();
        }

        GitObject.Commit finalRebaseHead = state.head();
        if (finalRebaseHead == null) {
            // To have the same behavior as regular interactive rebase action, creates empty commit
            finalRebaseHead = myObjectRepo.findCommit(myObjectRepo.commitTree(myObjectRepo.getEmptyTree().getOid(), List.of(), new byte[0]));
        }
        RebaseState finalState = state.withHead(finalRebaseHead).flushRewrittenPending();

        boolean modifiesTree = !finalRebaseHead.getTreeOid().equals(baseToHeadCommitsRange.get(baseToHeadCommitsRange.size() - 1).getTreeOid());
        return new CommitEditingResult(finalRebaseHead.getOid(), modifiesTree, finalState.rewrittenList());
    }

    /**
     * @param head             Top of the current commit sequence being built (null if a sequence is empty).
     * @param rewrittenPending A list of commits that have been rewritten
     *                         but their image is not yet finalized, i.e., a chain of the most recent consecutive fixups
     *                         that wait for a final squashed commit to all point to it
     * @param rewrittenList    A mapping from the original commit
     *                         to the corresponding rewritten commit. Serves as input to `post-rewrite` git hook
     */
    private record RebaseState(
        GitObject.@Nullable Commit head,
        List<Oid> rewrittenPending,
        List<Pair<Oid, Oid>> rewrittenList
    ) {
        RebaseState flushRewrittenPending() {
            if (rewrittenPending.isEmpty()) {
                return this;
            }
            if (head == null) {
                throw new IllegalStateException("Non-empty rewrittenPending implies a non-null head");
            }
            List<Pair<Oid, Oid>> newRewrittenList = new ArrayList<>(rewrittenList);
            for (Oid pending : rewrittenPending) {
                if (!pending.equals(head.getOid())) {
                    newRewrittenList.add(Pair.create(pending, head.getOid()));
                }
            }
            return new RebaseState(head, List.of(), newRewrittenList);
        }

        RebaseState withHead(GitObject.@Nullable Commit newHead) {
            return new RebaseState(newHead, rewrittenPending, rewrittenList);
        }
    }

    /**
     * Implementations should cover rebase actions {@link GitRebaseEntry.Action}.
     * Each call takes a {@link RebaseState} and should return the next state.
     * All created objects must be persisted to the repository.
     */
    private interface RebaseActionProcessor {
        RebaseState process(
            GitObjectRepository objectRepo,
            RebaseState state,
            GitObject.Commit commitToRebase,
            GitRebaseEntry entry
        ) throws VcsException;
    }

    private static Map<Class<? extends GitRebaseEntry.Action>, RebaseActionProcessor> createActionProcessors() {
        Map<Class<? extends GitRebaseEntry.Action>, RebaseActionProcessor> processors = new LinkedHashMap<>();
        processors.put(GitRebaseEntry.Action.PICK.class, GitInMemoryInteractiveRebaseProcess::processPick);
        processors.put(GitRebaseEntry.Action.REWORD.class, GitInMemoryInteractiveRebaseProcess::processReword);
        processors.put(GitRebaseEntry.Action.FIXUP.class, GitInMemoryInteractiveRebaseProcess::processFixup);
        processors.put(GitRebaseEntry.Action.DROP.class, GitInMemoryInteractiveRebaseProcess::processDrop);
        return processors;
    }

    private static RebaseState processPick(
        GitObjectRepository objectRepo,
        RebaseState state,
        GitObject.Commit commitToRebase,
        GitRebaseEntry entry
    ) throws VcsException {
        RebaseState flushed = state.flushRewrittenPending();

        GitObject.Commit flushedHead = flushed.head();
        List<Oid> parents = commitToRebase.getParentsOids();
        Oid singleParent = parents.size() == 1 ? parents.get(0) : null;
        GitObject.Commit newHead;
        if (Objects.equals(singleParent, flushedHead != null ? flushedHead.getOid() : null)) {
            newHead = commitToRebase;
        }
        else {
            Oid rebased = GitObjectRepositoryExtensions.rebaseCommit(objectRepo, commitToRebase, flushedHead);
            newHead = rebased != null ? objectRepo.findCommit(rebased) : flushedHead;
        }
        return new RebaseState(newHead, List.of(commitToRebase.getOid()), flushed.rewrittenList());
    }

    private static RebaseState processReword(
        GitObjectRepository objectRepo,
        RebaseState state,
        GitObject.Commit commitToRebase,
        GitRebaseEntry entry
    ) throws VcsException {
        RebaseState flushed = state.flushRewrittenPending();
        String newMessage = ((GitRebaseRewordEntryWithMessage) entry).getNewMessage();
        GitObject.Commit rewordedCommit = objectRepo.findCommit(
            objectRepo.commitTreeWithOverrides(commitToRebase, null, null, newMessage.getBytes(StandardCharsets.UTF_8), null)
        );
        Oid rebased = GitObjectRepositoryExtensions.rebaseCommit(objectRepo, rewordedCommit, flushed.head());
        GitObject.Commit newHead = rebased != null ? objectRepo.findCommit(rebased) : flushed.head();
        return new RebaseState(newHead, List.of(commitToRebase.getOid()), flushed.rewrittenList());
    }

    private static RebaseState processFixup(
        GitObjectRepository objectRepo,
        RebaseState state,
        GitObject.Commit commitToRebase,
        GitRebaseEntry entry
    ) throws VcsException {
        GitObject.Commit head = state.head();
        if (head == null) {
            throw new IllegalStateException("Can't apply fixup as first action");
        }
        GitObject.Tree mergedTree = GitObjectRepositoryExtensions.mergeTrees(objectRepo, commitToRebase, head);
        objectRepo.persistObject(mergedTree);

        Oid resultCommitOid;
        if (((GitRebaseEntry.Action.FIXUP) entry.getAction()).getOverrideMessage()) {
            resultCommitOid = objectRepo.commitTreeWithOverrides(head, mergedTree.getOid(), null, commitToRebase.getMessage(), null);
        }
        else {
            resultCommitOid = objectRepo.commitTreeWithOverrides(head, mergedTree.getOid(), null, null, null);
        }
        List<Oid> rewrittenPending = new ArrayList<>(state.rewrittenPending());
        rewrittenPending.add(commitToRebase.getOid());
        return new RebaseState(objectRepo.findCommit(resultCommitOid), rewrittenPending, state.rewrittenList());
    }

    private static RebaseState processDrop(
        GitObjectRepository objectRepo,
        RebaseState state,
        GitObject.Commit commitToRebase,
        GitRebaseEntry entry
    ) {
        return state;
    }

    /**
     * Main entry point for performing an in-memory interactive rebase.
     * In-memory rebase doesn't support stops (in this case we would have to modify the working directory).
     * Thus, it fails if we have a merge conflict or doesn't start if we have an EDIT entry.
     * Optionally can show a success notification to the user.
     * There is a setting whether to show a failure to the user
     */
    public static GitCommitEditingOperationResult performInMemoryRebase(
        GitObjectRepository objectRepo,
        List<? extends GitRebaseEntry> entries,
        GitRebaseTodoModel<? extends GitRebaseEntry> model,
        InMemoryRebaseOrigin origin,
        boolean notifySuccess
    ) {
        GitCommitEditingOperationResult.Incomplete.UnsupportedGitVersion unsupportedGitVersionResult =
            checkInMemoryRebaseSupport(objectRepo.getRepository());
        if (unsupportedGitVersionResult != null) {
            return unsupportedGitVersionResult;
        }
        boolean showFailureNotification = Registry.is("git.in.memory.interactive.rebase.debug.notify.errors", false);

        GitInMemoryRebaseData rebaseData = createRebaseData(model, entries, objectRepo.getRepository(), showFailureNotification);
        if (rebaseData == null) {
            return GitCommitEditingOperationResult.Incomplete.Unspecified.INSTANCE;
        }
        GitCommitEditingOperationResult operationResult = executeRebase(objectRepo, rebaseData, showFailureNotification);

        if (operationResult instanceof GitCommitEditingOperationResult.Complete complete && notifySuccess) {
            GitCommitEditingNotifications.notifySuccess(
                complete,
                GitLocalize.inMemoryRebaseLogInteractiveActionNotificationSuccessful(),
                LocalizeValue.empty(),
                GitLocalize.inMemoryRebaseLogInteractiveActionProgressIndicatorUndoTitle(),
                GitLocalize.inMemoryRebaseLogInteractiveActionNotificationUndoNotAllowedTitle(),
                GitLocalize.inMemoryRebaseLogInteractiveActionNotificationUndoFailedTitle(),
                null
            );
        }
        return operationResult;
    }

    public static GitCommitEditingOperationResult.Incomplete.@Nullable UnsupportedGitVersion checkInMemoryRebaseSupport(
        GitRepository repository
    ) {
        if (GitVersionSpecialty.MERGE_TREE_PASS_THREE_TREES_SUPPORTED.existsIn(repository.getProject())) {
            return null;
        }
        return new GitCommitEditingOperationResult.Incomplete.UnsupportedGitVersion(
            GitVersionSpecialty.MERGE_TREE_PASS_THREE_TREES_SUPPORTED.getVersion()
        );
    }

    private static @Nullable GitInMemoryRebaseData createRebaseData(
        GitRebaseTodoModel<? extends GitRebaseEntry> model,
        List<? extends GitRebaseEntry> entries,
        GitRepository repository,
        boolean showFailureNotification
    ) {
        GitInMemoryRebaseData.ValidationResult validationResult = GitInMemoryRebaseData.createValidatedRebaseData(
            model,
            HashImpl.build(entries.get(0).getCommit()),
            HashImpl.build(entries.get(entries.size() - 1).getCommit())
        );

        if (validationResult instanceof GitInMemoryRebaseData.ValidationResult.Valid valid) {
            return valid.rebaseData();
        }
        GitInMemoryRebaseData.ValidationResult.Invalid invalid = (GitInMemoryRebaseData.ValidationResult.Invalid) validationResult;
        if (showFailureNotification) {
            notifyValidationFailure(repository, invalid.reason());
        }
        return null;
    }

    private static GitCommitEditingOperationResult executeRebase(
        GitObjectRepository objectRepo,
        GitInMemoryRebaseData rebaseData,
        boolean showFailureNotification
    ) {
        try {
            return new GitInMemoryInteractiveRebaseProcess(objectRepo, rebaseData).execute(showFailureNotification);
        }
        catch (MergeConflictException e) {
            if (showFailureNotification) {
                notifyMergeConflict(objectRepo.getRepository(), e);
            }
            return new GitCommitEditingOperationResult.Incomplete.Conflict(e.getDescription());
        }
    }

    private static void notifyValidationFailure(GitRepository repository, LocalizeValue reason) {
        LocalizeValue message = LocalizeValue.join(
            GitLocalize.inMemoryRebaseFailedRebaseData(),
            LocalizeValue.of("\n"),
            reason,
            LocalizeValue.of("\n\n"),
            GitLocalize.inMemoryRebaseInteractiveFailedMessage()
        );
        NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.IN_MEMORY_REBASE_VALIDATION_FAILED)
            .title(GitLocalize.inMemoryRebaseInteractiveFailedTitle())
            .content(message)
            .notify(repository.getProject());
    }

    private static void notifyMergeConflict(GitRepository repository, MergeConflictException exception) {
        LocalizeValue message = LocalizeValue.join(
            LocalizeValue.of(exception.getMessage() + "\n\n"),
            GitLocalize.inMemoryRebaseInteractiveFailedMessage()
        );
        NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.IN_MEMORY_REBASE_MERGE_CONFLICT)
            .title(GitLocalize.inMemoryRebaseInteractiveFailedTitle())
            .content(message)
            .notify(repository.getProject());
    }
}
