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

import consulo.application.progress.EmptyProgressIndicator;
import consulo.application.progress.ProgressBuilderFactory;
import consulo.application.util.HtmlChunk;
import consulo.git.localize.GitLocalize;
import consulo.ide.localize.IdeLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationAction;
import consulo.project.ui.notification.NotificationType;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.versionControlSystem.FilePath;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.change.Change;
import consulo.versionControlSystem.change.ChangeListManager;
import consulo.versionControlSystem.change.ChangesUtil;
import consulo.versionControlSystem.localize.VcsLocalize;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import git4idea.GitNotificationIdsHolder;
import git4idea.changes.GitChangeUtils;
import git4idea.commands.Git;
import git4idea.config.GitSaveChangesPolicy;
import git4idea.config.GitVcsSettings;
import git4idea.repo.GitRepository;
import git4idea.stash.GitChangesSaver;
import git4idea.util.LocalChangesWouldBeOverwrittenHelper;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public class GitApplyChangesLocalChangesDetectedNotification extends GitApplyChangesNotification {
    public GitApplyChangesLocalChangesDetectedNotification(
        LocalizeValue operationName,
        @Nullable VcsCommitMetadata failedOnCommit,
        List<VcsCommitMetadata> successfulCommits,
        GitRepository repository,
        @Nullable Consumer<GitChangesSaver> retryAction
    ) {
        super(
            VcsNotifier.IMPORTANT_ERROR_NOTIFICATION,
            GitLocalize.applyChangesOperationFailed(operationName.capitalize()),
            getNotificationContent(operationName, repository.getProject(), failedOnCommit, successfulCommits),
            NotificationType.ERROR
        );

        Project project = repository.getProject();
        // GitStagingAreaHolder (repository.getStagingAreaHolder().getAllRecords()) is not available,
        // the paths of the local changes under the root are used instead
        List<FilePath> affectedPaths = ChangesUtil.getPaths(ChangeListManager.getInstance(project).getChangesIn(repository.getRoot()));
        List<Change> localChanges;
        try {
            localChanges = new ArrayList<>(GitChangeUtils.getLocalChangesDiff(project, repository.getRoot(), affectedPaths));
        }
        catch (VcsException e) {
            // Kotlin propagates the checked exception of GitChangeUtils.getLocalChangesDiff
            throw new RuntimeException(e);
        }

        setDisplayId(GitNotificationIdsHolder.APPLY_CHANGES_LOCAL_CHANGES_DETECTED);

        // NotificationAction.createSimple is not available in the platform, NotificationAction.create is its non-expiring equivalent
        addAction(NotificationAction.create(IdeLocalize.actionShowFiles(), (e, notification) -> {
            LocalChangesWouldBeOverwrittenHelper.showErrorDialog(
                project,
                operationName.get(),
                LocalizeValue.empty(),
                localChanges,
                affectedPaths.stream().map(FilePath::getPath).toList()
            );
        }));

        if (!localChanges.isEmpty() && retryAction != null) {
            addAction(saveAndRetryAction(project, operationName, retryAction));
        }
    }

    private static NotificationAction saveAndRetryAction(
        Project project,
        LocalizeValue operationName,
        Consumer<GitChangesSaver> retryAction
    ) {
        GitSaveChangesPolicy savingStrategy = getSavingStrategy(project);
        LocalizeValue actionText = GitLocalize.applyChangesSaveAndRetryOperation(savingStrategy.getText());
        return NotificationAction.createExpiring(actionText, (e, notification) -> {
            project.getApplication().getInstance(ProgressBuilderFactory.class)
                .newProgressBuilder(
                    project,
                    savingStrategy.selectBundleMessage(
                        GitLocalize.stashingProgressTitle(),
                        // VcsBundle "shelve.changes.progress.text" is missing in VcsLocalize
                        VcsLocalize.shelveChangesProgressText()
                    )
                )
                .execute(project.getUIAccess(), () -> Coroutine.first(CodeExecution.run(c -> {
                    GitChangesSaver changesSaver = GitChangesSaver.getSaver(
                        project,
                        Git.getInstance(),
                        new EmptyProgressIndicator(),
                        // VcsBundle "stash.changes.message" is missing in VcsLocalize
                        VcsLocalize.stashChangesMessage(operationName).get(),
                        savingStrategy
                    );
                    retryAction.accept(changesSaver);
                })));
        });
    }

    private static GitSaveChangesPolicy getSavingStrategy(Project project) {
        // the staging area (GitVcsApplicationSettings.isStagingAreaEnabled, which forces STASH) is not available
        return GitVcsSettings.getInstance(project).getSaveChangesPolicy();
    }

    private static LocalizeValue getNotificationContent(
        LocalizeValue operationName,
        Project project,
        @Nullable VcsCommitMetadata failedOnCommit,
        List<VcsCommitMetadata> successfulCommits
    ) {
        List<LocalizeValue> parts = new ArrayList<>();
        if (failedOnCommit != null) {
            parts.add(LocalizeValue.of(GitApplyChangesProcess.commitDetails(failedOnCommit)));
            parts.add(LocalizeValue.of(HtmlChunk.br().toString()));
        }

        LocalizeValue strategy = getSavingStrategy(project).getText().toLowerCase();
        parts.add(GitLocalize.warningYourLocalChangesWouldBeOverwrittenBy(operationName, strategy));

        parts.add(GitApplyChangesProcess.getSuccessfulCommitDetailsIfAny(successfulCommits, operationName));
        return LocalizeValue.join(parts.toArray(LocalizeValue[]::new));
    }
}
