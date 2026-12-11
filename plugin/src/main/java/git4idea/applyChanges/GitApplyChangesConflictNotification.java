// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.applyChanges;

import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.ui.notification.NotificationAction;
import consulo.project.ui.notification.NotificationType;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.util.VcsUserUtil;
import git4idea.GitNotificationIdsHolder;
import git4idea.actions.GitAbortOperationAction;
import git4idea.repo.GitRepository;

public class GitApplyChangesConflictNotification extends GitApplyChangesNotification
    implements GitApplyChangesNotification.ExpireAfterAbort, GitApplyChangesNotification.ExpireAfterRepoStateChanged {

    public GitApplyChangesConflictNotification(
        LocalizeValue operationName,
        LocalizeValue description,
        VcsCommitMetadata commit,
        GitRepository repository,
        GitAbortOperationAction abortCommand
    ) {
        super(
            VcsNotifier.IMPORTANT_ERROR_NOTIFICATION,
            GitLocalize.applyChangesOperationPerformedWithConflicts(operationName.capitalize()),
            description,
            NotificationType.WARNING
        );

        setDisplayId(GitNotificationIdsHolder.APPLY_CHANGES_CONFLICTS);

        // NotificationAction.createSimple is not available in the platform, NotificationAction.create is its non-expiring equivalent
        addAction(NotificationAction.create(
            GitLocalize.applyChangesUnresolvedConflictsNotificationResolveActionText(),
            (e, notification) -> {
                String hash = commit.getId().toShortString();
                String commitAuthor = VcsUserUtil.getShortPresentation(commit.getAuthor());
                String commitMessage = commit.getSubject();
                new GitApplyChangesConflictResolver(repository.getProject(), repository.getRoot(), hash, commitAuthor, commitMessage, operationName)
                    .mergeNoProceedInBackground();
            }
        ));

        addAction(NotificationAction.create(
            GitLocalize.applyChangesUnresolvedConflictsNotificationAbortActionText(operationName.capitalize()),
            (e, notification) -> abortCommand.performInBackground(repository)
        ));
    }
}
