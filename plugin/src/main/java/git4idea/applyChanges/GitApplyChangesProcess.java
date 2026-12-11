// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
/*
 * Copyright 2013-2026 consulo.io
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package git4idea.applyChanges;

import consulo.application.util.HtmlChunk;
import consulo.git.localize.GitLocalize;
import consulo.localHistory.ActivityId;
import consulo.localHistory.LocalHistory;
import consulo.localHistory.LocalHistoryAction;
import consulo.localize.LocalizeValue;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationService;
import consulo.util.lang.StringUtil;
import consulo.versionControlSystem.VcsApplicationSettings;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.change.Change;
import consulo.versionControlSystem.change.ChangeListManager;
import consulo.versionControlSystem.change.VcsDirtyScopeManager;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsFullCommitDetails;
import consulo.versionControlSystem.log.util.VcsUserUtil;
import consulo.versionControlSystem.update.RefreshVFsSynchronously;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitNotificationIdsHolder;
import git4idea.GitUtil;
import git4idea.actions.GitAbortOperationAction;
import git4idea.changes.GitChangeUtils;
import git4idea.cherrypick.GitLocalChangesConflictDetector;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitLineHandlerListener;
import git4idea.commands.GitSimpleEventDetector;
import git4idea.commands.GitUntrackedFilesOverwrittenByOperationDetector;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import git4idea.stash.GitChangesSaver;
import git4idea.util.GitUntrackedFilesHelper;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.stream.Collectors;

import static git4idea.commands.GitSimpleEventDetector.Event.CHERRY_PICK_CONFLICT;

/**
 * Applies the given Git operation (e.g. cherry-pick or revert) to the current working tree,
 * waits for the {@link ChangeListManager} update, shows the commit dialog and removes the changelist after commit,
 * if the commit was successful.
 */
public abstract class GitApplyChangesProcess {
    private static final Logger LOG = Logger.getInstance(GitApplyChangesProcess.class);

    protected final Project myProject;
    // DvcsUtil.groupCommitsByRoots accepts only VcsFullCommitDetails in the platform
    private final List<VcsFullCommitDetails> myCommits;
    private final LocalizeValue myOperationName;
    private final LocalizeValue myAppliedWord;
    private final GitAbortOperationAction myAbortCommand;
    private final boolean myPreserveCommitMetadata;
    private final LocalizeValue myActivityName;
    private final ActivityId myActivityId;

    private final GitRepositoryManager myRepositoryManager;
    private final NotificationService myNotificationService;
    private final ChangeListManager myChangeListManager;
    private final GitApplyChangesNotificationsHandler myNotificationsHandler;

    protected GitApplyChangesProcess(
        Project project,
        List<VcsFullCommitDetails> commits,
        LocalizeValue operationName,
        LocalizeValue appliedWord,
        GitAbortOperationAction abortCommand,
        boolean preserveCommitMetadata,
        LocalizeValue activityName,
        ActivityId activityId
    ) {
        myProject = project;
        myCommits = commits;
        myOperationName = operationName;
        myAppliedWord = appliedWord;
        myAbortCommand = abortCommand;
        myPreserveCommitMetadata = preserveCommitMetadata;
        myActivityName = activityName;
        myActivityId = activityId;

        myRepositoryManager = GitUtil.getRepositoryManager(project);
        myNotificationService = NotificationService.getInstance();
        myChangeListManager = ChangeListManager.getInstance(project);
        myNotificationsHandler = GitApplyChangesNotificationsHandler.getInstance(project);
    }

    public void execute() {
        myNotificationsHandler.beforeApply();
        execute(null, myCommits);
    }

    private void execute(@Nullable GitChangesSaver changesSaver, List<VcsFullCommitDetails> commits) {
        // ensure there are no stall changes (ex: from recent commit) that prevent changes from being moved into temp changelist
        if (myChangeListManager.areChangeListsEnabled()) {
            myChangeListManager.waitForUpdate();
        }

        Map<GitRepository, List<VcsFullCommitDetails>> commitsInRoots = DvcsUtil.groupCommitsByRoots(myRepositoryManager, commits);
        LOG.info(myOperationName.get() + "ing commits: " + toString(commitsInRoots));

        if (changesSaver != null) {
            List<VirtualFile> roots = commitsInRoots.keySet().stream().map(GitRepository::getRoot).collect(Collectors.toList());
            if (!changesSaver.trySaveLocalChanges(roots)) {
                return;
            }
        }

        Set<VcsCommitMetadata> successfulCommits = new LinkedHashSet<>();
        Set<VcsCommitMetadata> skippedCommits = new LinkedHashSet<>();

        for (Map.Entry<GitRepository, List<VcsFullCommitDetails>> entry : commitsInRoots.entrySet()) {
            GitRepository repository = entry.getKey();
            List<VcsCommitMetadata> repoCommits = Collections.unmodifiableList(entry.getValue());
            try {
                if (!executeForRepository(repository, repoCommits, successfulCommits, skippedCommits)) {
                    myNotificationsHandler.operationFailed(myOperationName, repository, changesSaver);
                    return;
                }
            }
            finally {
                repository.update();
            }
        }

        notifyResult(successfulCommits, skippedCommits);
        if (changesSaver != null) {
            LOG.info("Restoring saved changes after successful " + myOperationName.get());
            changesSaver.load();
        }
    }

    /**
     * Function that defines how the commits for a repository should be processed.
     * e.g., Can be used to process everything at once or chunk one by one.
     * Defaults to one by one.
     *
     * @return true to continue with other repositories, false to break execution
     */
    protected boolean executeForRepository(
        GitRepository repository,
        List<VcsCommitMetadata> repoCommits,
        Set<VcsCommitMetadata> successfulCommits,
        Set<VcsCommitMetadata> alreadyPicked
    ) {
        for (VcsCommitMetadata commit : repoCommits) {
            if (!executeForCommitChunk(repository, List.of(commit), successfulCommits, alreadyPicked)) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param commits commits to be applied, as defined by the {@link #executeForRepository} function
     * @return true to continue with other commits, false to break execution
     */
    protected boolean executeForCommitChunk(
        GitRepository repository,
        List<VcsCommitMetadata> commits,
        Set<VcsCommitMetadata> successfulCommits,
        Set<VcsCommitMetadata> alreadyPicked
    ) {
        GitSimpleEventDetector conflictDetector = new GitSimpleEventDetector(CHERRY_PICK_CONFLICT);
        GitLocalChangesConflictDetector localChangesOverwrittenDetector = new GitLocalChangesConflictDetector();
        GitUntrackedFilesOverwrittenByOperationDetector untrackedFilesDetector =
            new GitUntrackedFilesOverwrittenByOperationDetector(repository.getRoot());

        GitApplyChangesCommitStrategy strategy;
        // the staging area (isStagingAreaAvailable, StagingAreaGitApplyChangesCommit) is not available
        if (myChangeListManager.areChangeListsEnabled() &&
            VcsApplicationSettings.getInstance().getState().CREATE_CHANGELISTS_AUTOMATICALLY) {
            VcsCommitMetadata base = commits.getFirst();
            String commitMessage = generateDefaultMessage(repository, base);
            strategy = new ChangeListGitApplyChangesCommit(repository, this, base, commitMessage, myPreserveCommitMetadata);
        }
        else {
            strategy = new SimplifiedGitApplyChangesCommit(repository, this, myPreserveCommitMetadata);
        }

        LocalHistoryAction action = LocalHistory.getInstance().startAction(myActivityName, myActivityId);
        strategy.start();
        try {
            Hash startHash = GitUtil.getHead(repository);

            GitCommandResult result =
                applyChanges(repository, commits, List.of(conflictDetector, localChangesOverwrittenDetector, untrackedFilesDetector));

            if (result.success()) {
                GitUtil.refreshChangedVfs(repository, startHash);
                addSuccessfulCommits(successfulCommits, commits);
                return true;
            }
            else {
                // Applying the whole sequence failed, need to find where we stopped
                // In this case we should find how many were applied and mark them as successful
                VcsCommitMetadata stoppedAtCommit = findStoppedCommitInSequence(repository, commits);
                List<VcsCommitMetadata> toAdd = commits.subList(0, commits.indexOf(stoppedAtCommit));
                addSuccessfulCommits(successfulCommits, toAdd);
                if (conflictDetector.hasHappened()) {
                    boolean mergeCompleted = new GitApplyChangesConflictResolver(
                        myProject,
                        repository.getRoot(),
                        stoppedAtCommit.getId().toShortString(),
                        VcsUserUtil.getShortPresentation(stoppedAtCommit.getAuthor()),
                        stoppedAtCommit.getSubject(),
                        myOperationName
                    ).merge();

                    refreshStagedVfs(repository.getRoot()); // `ConflictResolver` only refreshes conflicted files
                    VcsDirtyScopeManager.getInstance(myProject).rootDirty(repository.getRoot());
                    myChangeListManager.waitForUpdate();
                    String stoppedAtMessage = generateDefaultMessage(repository, stoppedAtCommit);
                    strategy.afterChangesRefreshed(stoppedAtCommit, stoppedAtMessage);

                    if (mergeCompleted) {
                        LOG.debug("All conflicts resolved, will show commit dialog.");
                        return strategy.doUserCommit(
                            stoppedAtCommit,
                            stoppedAtMessage,
                            it -> addSuccessfulCommits(successfulCommits, List.of(it)),
                            alreadyPicked::add,
                            it -> {
                                // don't notify about canceled commit. Notify just in the case when there were already successful commits in the queue.
                                if (!successfulCommits.isEmpty()) {
                                    notifyCommitCancelled(it, successfulCommits, myOperationName);
                                }
                            }
                        );
                    }
                    else {
                        notifyConflictWarning(repository, stoppedAtCommit, successfulCommits);
                        return false;
                    }
                }
                else if (untrackedFilesDetector.wasMessageDetected()) {
                    LocalizeValue description = getSuccessfulCommitDetailsIfAny(successfulCommits);

                    GitUntrackedFilesHelper.notifyUntrackedFilesOverwrittenBy(
                        myProject,
                        repository.getRoot(),
                        untrackedFilesDetector.getRelativeFilePaths(),
                        myOperationName,
                        description
                    );
                    return false;
                }
                else if (localChangesOverwrittenDetector.isDetected()) {
                    handleLocalChangesDetected(
                        repository,
                        localChangesOverwrittenDetector.isByMerge() ? stoppedAtCommit : null,
                        successfulCommits,
                        alreadyPicked
                    );
                    return false;
                }
                else if (isEmptyCommit(result)) {
                    alreadyPicked.add(stoppedAtCommit);
                    return true;
                }
                else {
                    notifyError(result.getErrorOutputAsHtmlString(), commits, successfulCommits);
                    return false;
                }
            }
        }
        finally {
            strategy.finish();
            action.finish();
        }
    }

    private void handleLocalChangesDetected(
        GitRepository repository,
        @Nullable VcsCommitMetadata failedOnCommit,
        Set<VcsCommitMetadata> successfulCommits,
        Set<VcsCommitMetadata> alreadyPicked
    ) {
        GitApplyChangesLocalChangesDetectedNotification notification = new GitApplyChangesLocalChangesDetectedNotification(
            myOperationName,
            failedOnCommit,
            new ArrayList<>(successfulCommits),
            repository,
            saver -> {
                Set<VcsCommitMetadata> alreadyPickedSet = new HashSet<>(alreadyPicked);
                alreadyPickedSet.addAll(successfulCommits);
                LOG.info("Re-trying " + myOperationName.get() + ", skipping " + alreadyPickedSet.size() + " already processed commits");
                execute(saver, myCommits.stream().filter(commit -> !alreadyPickedSet.contains(commit)).collect(Collectors.toList()));
            }
        );
        myNotificationService.notify(notification, myProject);
    }

    private void addSuccessfulCommits(Collection<VcsCommitMetadata> successfulCommits, List<VcsCommitMetadata> toAdd) {
        successfulCommits.addAll(toAdd);
        onSuccessfulCommitsAdded(toAdd);
    }

    protected abstract boolean isEmptyCommit(GitCommandResult result);

    public abstract void cleanupBeforeCommit(GitRepository repository);

    protected abstract String generateDefaultMessage(GitRepository repository, VcsCommitMetadata commit);

    protected void onSuccessfulCommitsAdded(Collection<VcsCommitMetadata> commits) {
    }

    protected abstract VcsCommitMetadata findStoppedCommitInSequence(GitRepository repository, List<VcsCommitMetadata> commits);

    protected abstract GitCommandResult applyChanges(
        GitRepository repository,
        Collection<VcsCommitMetadata> commits,
        List<GitLineHandlerListener> listeners
    );

    private void refreshStagedVfs(VirtualFile root) {
        Collection<Change> staged;
        try {
            staged = GitChangeUtils.getStagedChanges(myProject, root);
        }
        catch (VcsException e) {
            // Kotlin propagates the checked exception of GitChangeUtils.getStagedChanges
            throw new RuntimeException(e);
        }
        RefreshVFsSynchronously.updateChanges(staged);
    }

    private void notifyResult(Collection<VcsCommitMetadata> successfulCommits, Collection<VcsCommitMetadata> skipped) {
        if (skipped.isEmpty()) {
            myNotificationService.newSuccess(VcsNotifier.NOTIFICATION_GROUP_ID)
                .displayId(GitNotificationIdsHolder.APPLY_CHANGES_SUCCESS)
                .title(GitLocalize.applyChangesOperationSuccessful(myOperationName.capitalize()))
                .content(LocalizeValue.of(getCommitsDetails(successfulCommits)))
                .notify(myProject);
        }
        else if (!successfulCommits.isEmpty()) {
            LocalizeValue title = GitLocalize.applyChangesAppliedForCommits(
                myAppliedWord.capitalize(),
                successfulCommits.size(),
                successfulCommits.size() + skipped.size()
            );
            LocalizeValue description = LocalizeValue.join(
                LocalizeValue.of(getCommitsDetails(successfulCommits) + HtmlChunk.hr()),
                formSkippedDescription(skipped, true)
            );
            myNotificationService.newSuccess(VcsNotifier.NOTIFICATION_GROUP_ID)
                .displayId(GitNotificationIdsHolder.APPLY_CHANGES_SUCCESS)
                .title(title)
                .content(description)
                .notify(myProject);
        }
        else {
            myNotificationService.notify(
                new GitApplyChangesNothingToDoNotification(myOperationName, formSkippedDescription(skipped, false)),
                myProject
            );
        }
    }

    private void notifyConflictWarning(
        GitRepository repository,
        VcsCommitMetadata commit,
        Collection<VcsCommitMetadata> successfulCommits
    ) {
        LocalizeValue description = LocalizeValue.join(
            LocalizeValue.of(commitDetails(commit) + HtmlChunk.br()),
            GitLocalize.applyChangesUnresolvedConflictsText(),
            getSuccessfulCommitDetailsIfAny(successfulCommits)
        );
        myNotificationService.notify(
            new GitApplyChangesConflictNotification(myOperationName, description, commit, repository, myAbortCommand),
            myProject
        );
    }

    private void notifyError(
        String content,
        Collection<VcsCommitMetadata> failedCommit,
        Collection<VcsCommitMetadata> successfulCommits
    ) {
        LocalizeValue description = LocalizeValue.join(
            LocalizeValue.of(
                failedCommit.stream().map(GitApplyChangesProcess::commitDetails).collect(Collectors.joining(", ")) +
                    HtmlChunk.br() +
                    content
            ),
            getSuccessfulCommitDetailsIfAny(successfulCommits)
        );
        myNotificationService.newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.APPLY_CHANGES_ERROR)
            .title(GitLocalize.applyChangesOperationFailed(myOperationName.capitalize()))
            .content(description)
            .notify(myProject);
    }

    private void notifyCommitCancelled(
        VcsCommitMetadata commit,
        Collection<VcsCommitMetadata> successfulCommits,
        LocalizeValue operationName
    ) {
        LocalizeValue description = LocalizeValue.join(
            LocalizeValue.of(commitDetails(commit)),
            getSuccessfulCommitDetailsIfAny(successfulCommits, operationName)
        );
        myNotificationService.newWarn(VcsNotifier.STANDARD_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.COMMIT_CANCELLED)
            .title(GitLocalize.applyChangesOperationCanceled(operationName.capitalize()))
            .content(description)
            .notify(myProject);
    }

    private LocalizeValue getSuccessfulCommitDetailsIfAny(Collection<VcsCommitMetadata> successfulCommits) {
        return getSuccessfulCommitDetailsIfAny(successfulCommits, myOperationName);
    }

    private LocalizeValue formSkippedDescription(Collection<VcsCommitMetadata> skipped, boolean but) {
        String hashes = skipped.stream().map(it -> it.getId().toShortString()).collect(Collectors.joining(", "));
        return but
            ? GitLocalize.applyChangesSkipped(hashes, skipped.size(), myAppliedWord)
            : GitLocalize.applyChangesEverythingApplied(hashes, myAppliedWord);
    }

    private static String toString(Map<GitRepository, List<VcsFullCommitDetails>> commitsInRoots) {
        return commitsInRoots.entrySet().stream().map(entry -> {
            String commits = entry.getValue().stream().map(it -> it.getId().asString()).collect(Collectors.joining(", "));
            return DvcsUtil.getShortRepositoryName(entry.getKey()) + ": [" + commits + "]";
        }).collect(Collectors.joining("; "));
    }

    static String commitDetails(VcsCommitMetadata commit) {
        return commit.getId().toShortString() + " " + StringUtil.escapeXmlEntities(commit.getSubject());
    }

    static LocalizeValue getSuccessfulCommitDetailsIfAny(Collection<VcsCommitMetadata> successfulCommits, LocalizeValue operationName) {
        if (successfulCommits.isEmpty()) {
            return LocalizeValue.empty();
        }
        return LocalizeValue.join(
            LocalizeValue.of(HtmlChunk.hr().toString()),
            GitLocalize.applyChangesOperationSuccessfulForCommits(operationName, successfulCommits.size()),
            LocalizeValue.of(HtmlChunk.br().toString()),
            LocalizeValue.of(getCommitsDetails(successfulCommits))
        );
    }

    static String getCommitsDetails(Collection<VcsCommitMetadata> commits) {
        return commits.stream().map(GitApplyChangesProcess::commitDetails).collect(Collectors.joining(HtmlChunk.br().toString()));
    }
}
