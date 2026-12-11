// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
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

import consulo.application.progress.ProgressBuilderFactory;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationAction;
import consulo.project.ui.notification.NotificationType;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.localize.VcsLocalize;
import git4idea.GitRestoreSavedChangesNotificationAction;
import git4idea.stash.GitChangesSaver;

public class GitApplyChangesCanRestoreNotification extends GitApplyChangesNotification {
    public GitApplyChangesCanRestoreNotification(
        Project project,
        GitChangesSaver changesSaver,
        LocalizeValue operationName
    ) {
        super(
            VcsNotifier.IMPORTANT_ERROR_NOTIFICATION,
            GitLocalize.applyChangesRestoreNotificationTitle(),
            GitLocalize.applyChangesRestoreNotificationDescription(operationName),
            NotificationType.INFORMATION
        );

        addAction(new GitRestoreSavedChangesNotificationAction(changesSaver));
        addAction(NotificationAction.createExpiring(
            changesSaver.getSaveMethod().selectBundleMessage(
                GitLocalize.unstashTitle(),
                VcsLocalize.unshelveChangesAction()
            ),
            (e, notification) -> project.getApplication().getInstance(ProgressBuilderFactory.class)
                .newProgressBuilder(
                    project,
                    changesSaver.getSaveMethod().selectBundleMessage(
                        GitLocalize.unstashUnstashing(),
                        // VcsBundle "unshelve.changes.progress.title" is missing in VcsLocalize
                        VcsLocalize.unshelveChangesProgressTitle()
                    )
                )
                .execute(project.getUIAccess(), () -> Coroutine.first(CodeExecution.run(c -> {
                    changesSaver.load();
                })))
        ));
    }
}
