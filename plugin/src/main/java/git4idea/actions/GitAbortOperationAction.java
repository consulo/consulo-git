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
package git4idea.actions;

import consulo.application.AccessToken;
import consulo.application.progress.ProgressBuilderFactory;
import consulo.application.progress.ProgressIndicator;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationService;
import consulo.ui.MessageBoxBuilder;
import consulo.ui.MessageButtonRole;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.util.lang.StringUtil;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.change.Change;
import consulo.versionControlSystem.change.ChangeListManager;
import consulo.versionControlSystem.change.LocalChangeList;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.distributed.repository.Repository;
import consulo.versionControlSystem.log.ChangeListData;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.update.RefreshVFsSynchronously;
import git4idea.GitActivity;
import git4idea.GitNotificationIdsHolder;
import git4idea.GitUtil;
import git4idea.applyChanges.GitApplyChangesNotification;
import git4idea.changes.GitChangeUtils;
import git4idea.commands.Git;
import git4idea.commands.GitCommand;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitLineHandler;
import git4idea.repo.GitRepository;
import git4idea.util.GitFreezingProcess;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.concurrent.CompletableFuture;

public abstract class GitAbortOperationAction extends GitOperationActionBase {
    private final LocalizeValue myOperationName;
    private final GitCommand myGitCommand;

    private final LocalizeValue myOperationNameCapitalised;

    protected GitAbortOperationAction(
        Repository.State repositoryState,
        LocalizeValue operationName,
        GitCommand gitCommand
    ) {
        super(repositoryState);
        myOperationName = operationName;
        myGitCommand = gitCommand;
        myOperationNameCapitalised = operationName.map(it -> StringUtil.capitalizeWords(it, true));
    }

    @Override
    protected final LocalizeValue getOperationName() {
        return myOperationName;
    }

    protected abstract String getNotificationSuccessDisplayId();

    protected abstract String getNotificationErrorDisplayId();

    public static class Merge extends GitAbortOperationAction {
        public Merge() {
            super(Repository.State.MERGING, GitLocalize.abortOperationMergeName(), GitCommand.MERGE);
        }

        @Override
        protected String getNotificationSuccessDisplayId() {
            return GitNotificationIdsHolder.MERGE_ABORT_SUCCESS;
        }

        @Override
        protected String getNotificationErrorDisplayId() {
            return GitNotificationIdsHolder.MERGE_ABORT_FAILED;
        }
    }

    public static class CherryPick extends GitAbortOperationAction {
        public CherryPick() {
            super(Repository.State.GRAFTING, GitLocalize.abortOperationCherryPickName(), GitCommand.CHERRY_PICK);
        }

        @Override
        protected String getNotificationSuccessDisplayId() {
            return GitNotificationIdsHolder.CHERRY_PICK_ABORT_SUCCESS;
        }

        @Override
        protected String getNotificationErrorDisplayId() {
            return GitNotificationIdsHolder.CHERRY_PICK_ABORT_FAILED;
        }
    }

    public static class Revert extends GitAbortOperationAction {
        public Revert() {
            super(Repository.State.REVERTING, GitLocalize.abortOperationRevertName(), GitCommand.REVERT);
        }

        @Override
        protected String getNotificationSuccessDisplayId() {
            return GitNotificationIdsHolder.REVERT_ABORT_SUCCESS;
        }

        @Override
        protected String getNotificationErrorDisplayId() {
            return GitNotificationIdsHolder.REVERT_ABORT_FAILED;
        }
    }

    // getMainToolbarIcon() is not overridden: there is no Vcs.Abort icon in the platform

    @Override
    @RequiredUIAccess
    public void performInBackground(GitRepository repository) {
        Project project = repository.getProject();
        confirmAbort(repository).whenCompleteAsync((confirmed, error) -> {
            if (!Boolean.TRUE.equals(confirmed)) {
                return;
            }

            project.getApplication().getInstance(ProgressBuilderFactory.class)
                .newProgressBuilder(project, GitLocalize.abortOperationProgressTitle(myOperationNameCapitalised))
                .execute(project.getUIAccess(), () -> Coroutine.first(CodeExecution.run(c -> {
                    doAbort(repository, ProgressIndicator.from(c));
                })));

            GitApplyChangesNotification.expireAll(GitApplyChangesNotification.ExpireAfterAbort.class, project);
        }, project.getUIAccess());
    }

    @RequiredUIAccess
    private CompletableFuture<Boolean> confirmAbort(GitRepository repository) {
        LocalizeValue title = GitLocalize.abortOperationDialogTitle(myOperationNameCapitalised);
        LocalizeValue message = GitLocalize.abortOperationDialogMsg(myOperationName, GitUtil.mention(repository));
        return MessageBoxBuilder.<Boolean>create()
            .asQuestion()
            .title(title)
            .text(message)
            .button(MessageButtonRole.OK, GitLocalize.abort(), Boolean.TRUE)
            .asDefaultButton()
            .button(MessageButtonRole.CANCEL, Boolean.FALSE)
            .asExitButton()
            .showAsync(repository.getProject());
    }

    private void doAbort(GitRepository repository, ProgressIndicator indicator) {
        Project project = repository.getProject();
        new GitFreezingProcess(project, GitLocalize.abort().get(), () -> {
            try (AccessToken ignored = DvcsUtil.workingTreeChangeStarted(
                project,
                GitLocalize.activityNameAbortCommand(myOperationName).get(),
                GitActivity.Abort
            )) {
                indicator.setText2(GitLocalize.abortOperationIndicatorText(myGitCommand.name(), GitUtil.mention(repository)));

                Hash startHash = GitUtil.getHead(repository);
                Collection<Change> stagedChanges;
                try {
                    stagedChanges = GitChangeUtils.getStagedChanges(project, repository.getRoot());
                }
                catch (VcsException e) {
                    // Kotlin propagates the checked exception of GitChangeUtils.getStagedChanges
                    throw new RuntimeException(e);
                }

                GitLineHandler handler = new GitLineHandler(project, repository.getRoot(), myGitCommand);
                handler.addParameters("--abort");
                GitCommandResult result = Git.getInstance().runCommand(handler);

                if (!result.success()) {
                    NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
                        .displayId(getNotificationErrorDisplayId())
                        .title(GitLocalize.abortOperationFailed(myOperationNameCapitalised))
                        .content(LocalizeValue.of(result.getErrorOutputAsHtmlString()))
                        .notify(project);
                }
                else {
                    NotificationService.getInstance().newSuccess(VcsNotifier.NOTIFICATION_GROUP_ID)
                        .displayId(getNotificationSuccessDisplayId())
                        .content(GitLocalize.abortOperationSucceeded(myOperationNameCapitalised))
                        .notify(project);

                    GitUtil.updateAndRefreshChangedVfs(repository, startHash);
                    RefreshVFsSynchronously.updateChangesForRollback(new ArrayList<>(stagedChanges));

                    if (myRepositoryState == Repository.State.GRAFTING) {
                        // cleanup after GitApplyChangesProcess
                        ChangeListManager changeListManager = ChangeListManager.getInstance(project);
                        for (LocalChangeList list : changeListManager.getChangeLists()) {
                            boolean isAutomatic = list.getData() instanceof ChangeListData data && data.automatic();
                            if (isAutomatic) {
                                changeListManager.editChangeListData(list.getName(), null);
                            }
                        }
                    }
                }
            }
        }).execute();
    }
}
