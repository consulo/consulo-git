// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase.log;

import consulo.application.Application;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.logging.Logger;
import consulo.project.ui.notification.NotificationService;
import consulo.util.lang.Pair;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.base.HashImpl;
import git4idea.GitNotificationIdsHolder;
import git4idea.GitUtil;
import git4idea.branch.GitRebaseParams;
import git4idea.commands.Git;
import git4idea.commands.GitCommand;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitHandlerInputProcessorUtil;
import git4idea.commands.GitLineHandler;
import git4idea.inMemory.GitObjectRepository;
import git4idea.inMemory.GitObjectRepositoryExtensions;
import git4idea.inMemory.objects.GitObject;
import git4idea.inMemory.objects.Oid;
import git4idea.rebase.interactive.GitInteractiveRebaseUsingLog;
import git4idea.rebase.log.GitCommitEditingOperationResult;
import git4idea.reset.GitResetMode;
import git4idea.util.GitPreservingProcess;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public abstract class GitInMemoryCommitEditingOperation {
    private static final Logger LOG = Logger.getInstance(GitInMemoryCommitEditingOperation.class);

    protected final GitObjectRepository myObjectRepo;
    private final Hash myBaseCommit;

    protected Hash myInitialHeadPosition;

    private @Nullable List<GitObject.Commit> myBaseToHeadCommitsRange;

    protected GitInMemoryCommitEditingOperation(GitObjectRepository objectRepo, Hash baseCommit) {
        myObjectRepo = objectRepo;
        myBaseCommit = baseCommit;
    }

    protected abstract CommitEditingResult editCommits() throws VcsException;

    protected abstract LocalizeValue getOperationName();

    protected abstract LocalizeValue getFailureTitle();

    /**
     * A linear range of commits that is being edited is loaded into memory
     */
    protected List<GitObject.Commit> getBaseToHeadCommitsRange() throws VcsException {
        List<GitObject.Commit> range = myBaseToHeadCommitsRange;
        if (range == null) {
            range = GitObjectRepositoryExtensions.findCommitsRange(myObjectRepo, myBaseCommit, myInitialHeadPosition);
            myBaseToHeadCommitsRange = range;
        }
        return range;
    }

    public GitCommitEditingOperationResult execute(boolean showFailureNotification) {
        myObjectRepo.getRepository().update();
        myInitialHeadPosition = HashImpl.build(Objects.requireNonNull(myObjectRepo.getRepository().getCurrentRevision()));

        try {
            CommitEditingResult result = editCommits();
            assertCurrentRevMatchesInitialHead();

            if (result.requiresWorkingTreeUpdate()) {
                resetToNewHead(result.newHead());
            }
            else {
                updateRefToNewHead(result.newHead());
            }

            if (!result.rewrittenList().isEmpty()) {
                copyNotesForRewrite(result.rewrittenList());
                runPostRewriteHook(result.rewrittenList());
            }

            myObjectRepo.getRepository().update();
            GitRebaseParams.RebaseUpstream upstream = GitInteractiveRebaseUsingLog.getRebaseUpstreamFor(getBaseToHeadCommitsRange().get(0));

            Oid commitToFocus = result.commitToFocus();
            Oid commitToFocusOnUndo = result.commitToFocusOnUndo();
            return new GitCommitEditingOperationResult.Complete(
                myObjectRepo.getRepository(),
                upstream,
                myInitialHeadPosition.asString(),
                result.newHead().hex(),
                commitToFocus != null ? commitToFocus.toHash() : null,
                commitToFocusOnUndo != null ? commitToFocusOnUndo.toHash() : null
            );
        }
        catch (VcsException e) {
            if (showFailureNotification) {
                notifyOperationFailed(e);
            }
            LOG.warn("Failed to execute in-memory rebase operation", e);
            return GitCommitEditingOperationResult.Incomplete.Unspecified.INSTANCE;
        }
    }

    public GitCommitEditingOperationResult execute() {
        return execute(true);
    }

    private void updateRefToNewHead(Oid newHead) throws VcsException {
        GitUtil.updateHeadReference(myObjectRepo.getRepository(), newHead.toHash(), getFullReflogMessage());
    }

    /**
     * Both index and working tree are updated on files that are different between current and new head
     * Local changes are saved before reset and then restored
     */
    private void resetToNewHead(Oid newHead) throws VcsException {
        String currentBranchName = myObjectRepo.getRepository().getCurrentBranchName();
        String destinationName = currentBranchName != null ? currentBranchName : newHead.hex();
        GitPreservingProcess.runWithPreservedLocalChanges(
            myObjectRepo.getRepository(),
            getOperationName().get(),
            destinationName,
            () -> {
                Git.getInstance().reset(
                    myObjectRepo.getRepository(),
                    GitResetMode.KEEP,
                    newHead.hex(),
                    getFullReflogMessage()
                ).throwOnError();
                GitUtil.refreshChangedVfs(myObjectRepo.getRepository(), myInitialHeadPosition);
                return null;
            }
        );
    }

    private String getFullReflogMessage() {
        return getOperationName().get() + " " + getReflogMessageSuffix();
    }

    private void notifyOperationFailed(VcsException exception) {
        NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.IN_MEMORY_OPERATION_FAILED)
            .title(getFailureTitle())
            .content(LocalizeValue.of(exception.getMessage()))
            .notify(myObjectRepo.getRepository().getProject());
    }

    private void copyNotesForRewrite(List<Pair<Oid, Oid>> rewrittenList) {
        List<String> lines = toLines(rewrittenList);
        GitLineHandler handler =
            new GitLineHandler(myObjectRepo.getRepository().getProject(), myObjectRepo.getRepository().getRoot(), GitCommand.NOTES);
        handler.setSilent(true);
        handler.addParameters("copy", "--for-rewrite=rebase");
        handler.setInputProcessor(GitHandlerInputProcessorUtil.writeLines(lines, handler.getCharset()));
        GitCommandResult result = Git.getInstance().runCommand(handler);

        if (!result.success()) {
            LOG.warn("git notes copy --for-rewrite=rebase exited with errors: " + result.getErrorOutputAsJoinedString());
        }
    }

    private void runPostRewriteHook(List<Pair<Oid, Oid>> rewrittenList) {
        List<String> lines = toLines(rewrittenList);
        GitCommandResult result = Git.getInstance().runHook(myObjectRepo.getRepository(), "post-rewrite", List.of("rebase"), lines);

        if (!result.success()) {
            LOG.warn("post-rewrite hook exited with errors: " + result.getErrorOutputAsJoinedString());
        }
    }

    private static List<String> toLines(List<Pair<Oid, Oid>> rewrittenList) {
        List<String> lines = new ArrayList<>();
        for (Pair<Oid, Oid> pair : rewrittenList) {
            lines.add(pair.getFirst().hex() + " " + pair.getSecond().hex());
        }
        return lines;
    }

    protected void assertCurrentRevMatchesInitialHead(boolean performUpdate) throws VcsException {
        if (performUpdate) {
            myObjectRepo.getRepository().update();
        }

        if (!myObjectRepo.getRepository().isHead(myInitialHeadPosition)) {
            throw new VcsException(GitLocalize.inMemoryRebaseFailHeadMove());
        }
    }

    protected void assertCurrentRevMatchesInitialHead() throws VcsException {
        assertCurrentRevMatchesInitialHead(true);
    }

    private static String getReflogMessageSuffix() {
        return "by " + Application.get().getName().get() + " Git plugin";
    }

    /**
     * @param rewrittenList A mapping from the original commit
     *                      to the corresponding rewritten commit. Serves as input to `post-rewrite` git hook
     */
    protected record CommitEditingResult(
        Oid newHead,
        boolean requiresWorkingTreeUpdate,
        @Nullable Oid commitToFocus,
        @Nullable Oid commitToFocusOnUndo,
        List<Pair<Oid, Oid>> rewrittenList
    ) {
        public CommitEditingResult(Oid newHead, boolean requiresWorkingTreeUpdate, List<Pair<Oid, Oid>> rewrittenList) {
            this(newHead, requiresWorkingTreeUpdate, null, null, rewrittenList);
        }
    }
}
