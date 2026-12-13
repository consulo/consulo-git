// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.checkin;

import consulo.application.progress.EmptyProgressIndicator;
import consulo.application.progress.ProgressBuilderFactory;
import consulo.application.progress.ProgressIndicator;
import consulo.application.progress.ProgressManager;
import consulo.component.messagebus.MessageBusConnection;
import consulo.git.localize.GitLocalize;
import consulo.logging.Logger;
import consulo.project.ui.notification.Notification;
import consulo.ui.ex.action.AnAction;
import consulo.ui.ex.action.DumbAwareAction;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.commit.CommitExceptionWithActions;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.util.VcsUtil;
import git4idea.GitUtil;
import git4idea.history.GitLogUtil;
import git4idea.inMemory.rebase.InMemoryRebaseOrigin;
import git4idea.inMemory.rebase.log.InMemoryRebaseOperations;
import git4idea.inMemory.rebase.log.RebaseEntriesSource;
import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.GitSquashedCommitsMessage;
import git4idea.rebase.log.GitCommitEditingOperationResult;
import git4idea.rebase.log.GitInteractiveRebaseEntriesProvider;
import git4idea.rebase.log.GitRebaseEntryGeneratedUsingLog;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryChangeListener;
import git4idea.reset.GitResetMode;
import git4idea.reset.GitResetOperation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

public final class GitAmendSpecificCommitSquasher {
    private static final Logger LOG = Logger.getInstance(GitAmendSpecificCommitSquasher.class);

    private GitAmendSpecificCommitSquasher() {
    }

    /**
     * Squashes the "amend!" commit that should be the current HEAD into the target commit
     * If squash fails, the "amend!" commit is undone
     */
    public static void squashAmendCommitIntoTarget(GitRepository repository, Hash target, String newMessage) throws VcsException {
        VcsCommitMetadata amendCommit = GitLogUtil.collectMetadataForCommit(repository.getProject(), repository.getRoot(), GitUtil.HEAD);
        if (amendCommit == null) {
            throw new IllegalStateException("No HEAD commit");
        }
        if (amendCommit.getParents().isEmpty()) {
            throw new NoSuchElementException("List is empty.");
        }
        if (amendCommit.getParents().size() > 1) {
            throw new IllegalArgumentException("List has more than one element.");
        }
        Hash amendCommitParent = amendCommit.getParents().get(0);
        VcsCommitMetadata targetCommit =
            GitLogUtil.collectMetadataForCommit(repository.getProject(), repository.getRoot(), target.asString());
        if (targetCommit == null) {
            throw new IllegalStateException("No target commit");
        }

        if (!GitSquashedCommitsMessage.canAutosquash(amendCommit.getFullMessage(), Set.of(targetCommit.getSubject()))) {
            throw new IllegalStateException("Check failed.");
        }

        // Collect entries down to the target from the amend commit's parent (the amend commit is appended below and is
        // not in the log yet). If the log doesn't contain that parent, entries are null and the amend is undone.
        List<GitRebaseEntryGeneratedUsingLog> logEntries = VcsUtil.awaitWithCheckCanceled(
            GitInteractiveRebaseEntriesProvider.getInstance(repository.getProject())
                .tryGetEntriesForCommitEditing(repository, targetCommit, null, amendCommitParent)
        );
        if (logEntries == null) {
            undoAmendCommit(repository, amendCommit.getId(), amendCommitParent);
            throw new VcsException(GitLocalize.gitCommitAmendSpecificCommitNotFoundErrorMessage());
        }
        List<GitRebaseEntry> entries = new ArrayList<>(logEntries);
        entries.add(new GitRebaseEntryGeneratedUsingLog(amendCommit));

        GitCommitEditingOperationResult result = InMemoryRebaseOperations.squash(
            repository,
            List.of(amendCommit, targetCommit),
            newMessage,
            new RebaseEntriesSource.Entries(entries),
            InMemoryRebaseOrigin.AMEND_COMMIT
        );

        if (result instanceof GitCommitEditingOperationResult.Complete) {
            return;
        }
        else if (result instanceof GitCommitEditingOperationResult.Incomplete.Conflict) {
            undoAmendCommit(repository, amendCommit.getId(), amendCommitParent);
            throw new AmendSpecificCommitConflictException(repository, amendCommit.getId(), amendCommitParent);
        }
        else if (result instanceof GitCommitEditingOperationResult.Incomplete.UnsupportedGitVersion unsupportedGitVersion) {
            undoAmendCommit(repository, amendCommit.getId(), amendCommitParent);
            throw new VcsException(GitLocalize.gitCommitAmendSpecificGitVersionNotSupportedErrorMessage(
                unsupportedGitVersion.getRequiredVersion().getPresentation()
            ));
        }
        else {
            undoAmendCommit(repository, amendCommit.getId(), amendCommitParent);
            throw new VcsException(GitLocalize.gitCommitAmendSpecificCommitErrorMessage());
        }
    }

    private static void undoAmendCommit(GitRepository repository, Hash amendCommit, Hash amendCommitParent) {
        repository.update();
        if (!repository.isHead(amendCommit)) {
            return;
        }
        // try to reset, don't report on fail
        ProgressIndicator indicator = ProgressManager.getInstance().getProgressIndicator();
        new GitResetOperation(
            repository.getProject(),
            Map.of(repository, amendCommitParent),
            GitResetMode.MIXED,
            indicator != null ? indicator : new EmptyProgressIndicator(),
            GitResetOperation.SmartResetPolicy.FAIL
        ).execute(false);
    }

    public static class AmendSpecificCommitConflictException extends VcsException implements CommitExceptionWithActions {
        private final GitRepository myRepository;
        private final Hash myAmendCommit;
        private final Hash myAmendCommitParent;

        public AmendSpecificCommitConflictException(GitRepository repository, Hash amendCommit, Hash amendCommitParent) {
            super(GitLocalize.gitCommitAmendSpecificCommitMergeConflictErrorMessage());
            myRepository = repository;
            myAmendCommit = amendCommit;
            myAmendCommitParent = amendCommitParent;
        }

        @Override
        public List<AnAction> getActions(Notification notification) {
            MessageBusConnection connection = myRepository.getProject().getMessageBus().connect();
            notification.whenExpired(connection::disconnect);
            connection.subscribe(GitRepositoryChangeListener.class, repo -> {
                if (repo == myRepository) {
                    if (!canReset()) {
                        notification.expire();
                    }
                }
            });

            return List.of(DumbAwareAction.create(
                GitLocalize.gitCommitAmendSpecificCommitMergeConflictCreateAnywayText(),
                e -> {
                    notification.expire();
                    resetToAmendCommit();
                }
            ));
        }

        @Override
        public boolean shouldAddShowDetailsAction() {
            return false;
        }

        private boolean canReset() {
            myRepository.update();
            return myRepository.isHead(myAmendCommitParent);
        }

        public void resetToAmendCommit() {
            GitResetOperation.OperationPresentation presentation = new GitResetOperation.OperationPresentation();
            presentation.notificationSuccess = GitLocalize.gitCommitAmendSpecificCommitResetSuccessfulNotificationMessage();
            presentation.notificationFailure = GitLocalize.gitCommitAmendSpecificCommitResetFailedNotificationTitle();
            myRepository.getProject().getApplication().getInstance(ProgressBuilderFactory.class)
                .newProgressBuilder(myRepository.getProject(), presentation.activityName)
                .execute(myRepository.getProject().getUIAccess(), () -> Coroutine.first(CodeExecution.<Object, Object>apply((input, continuation) -> {
                    if (!canReset()) {
                        return null;
                    }
                    new GitResetOperation(
                        myRepository.getProject(),
                        Map.of(myRepository, myAmendCommit.asString()),
                        GitResetMode.MIXED,
                        ProgressIndicator.from(continuation),
                        presentation,
                        GitResetOperation.SmartResetPolicy.FAIL
                    ).execute();
                    return null;
                })))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        LOG.error(error);
                    }
                });
        }
    }
}
