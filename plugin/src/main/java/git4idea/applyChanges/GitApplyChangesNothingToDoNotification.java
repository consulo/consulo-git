// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.applyChanges;

import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.ui.notification.NotificationType;
import consulo.versionControlSystem.VcsNotifier;
import git4idea.GitNotificationIdsHolder;

public class GitApplyChangesNothingToDoNotification extends GitApplyChangesNotification
    implements GitApplyChangesNotification.ExpireAfterAbort {

    public GitApplyChangesNothingToDoNotification(LocalizeValue operationName, LocalizeValue description) {
        super(
            VcsNotifier.IMPORTANT_ERROR_NOTIFICATION,
            GitLocalize.applyChangesNothingToDo(operationName),
            description,
            NotificationType.WARNING
        );

        setDisplayId(GitNotificationIdsHolder.APPLY_CHANGES_SUCCESS);
    }
}
