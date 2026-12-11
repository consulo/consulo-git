// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea;

import consulo.git.localize.GitLocalize;
import consulo.project.ui.notification.Notification;
import consulo.project.ui.notification.NotificationAction;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.ui.ex.action.AnActionEvent;
import git4idea.stash.GitChangesSaver;

public class GitRestoreSavedChangesNotificationAction extends NotificationAction {
    private final GitChangesSaver mySaver;

    public GitRestoreSavedChangesNotificationAction(GitChangesSaver saver) {
        super(saver.getSaveMethod().selectBundleMessage(
            GitLocalize.rebaseNotificationActionViewStashText(),
            GitLocalize.rebaseNotificationActionViewShelfText()
        ));
        mySaver = saver;
    }

    @Override
    @RequiredUIAccess
    public void actionPerformed(AnActionEvent e, Notification notification) {
        mySaver.showSavedChanges();
    }
}
