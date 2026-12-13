// Copyright 2000-2022 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase.log;

import consulo.application.progress.ProgressBuilderFactory;
import consulo.component.messagebus.MessageBusConnection;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.project.ui.notification.Notification;
import consulo.project.ui.notification.NotificationService;
import consulo.ui.ex.action.DumbAwareAction;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.VcsNotifier;
import git4idea.GitNotificationIdsHolder;
import git4idea.rebase.log.GitCommitEditingOperationResult.Complete.UndoPossibility;
import git4idea.rebase.log.GitCommitEditingOperationResult.Complete.UndoResult;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryChangeListener;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class GitCommitEditingNotifications {
    private static final Logger LOG = Logger.getInstance(GitCommitEditingNotifications.class);

    private GitCommitEditingNotifications() {
    }

    public static void notifySuccess(
        List<GitCommitEditingOperationResult.Complete> results,
        LocalizeValue title,
        LocalizeValue content,
        LocalizeValue undoProgressTitle,
        LocalizeValue undoImpossibleTitle,
        LocalizeValue undoErrorTitle,
        @Nullable Runnable editAgain
    ) {
        Map<GitRepository, GitCommitEditingOperationResult.Complete> resultsByRepository = new LinkedHashMap<>();
        for (GitCommitEditingOperationResult.Complete result : results) {
            resultsByRepository.put(result.getRepository(), result);
        }
        Project project = results.get(0).getRepository().getProject();
        Notification.Builder builder = NotificationService.getInstance().newInfo(VcsNotifier.STANDARD_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.COMMIT_EDIT_SUCCESS)
            .title(title);
        if (!content.isEmpty()) {
            builder.content(content);
        }
        builder.addAction(notification -> DumbAwareAction.create(
            GitLocalize.actionNotificationactionGitrewordoperationTextUndo(),
            e -> {
                for (GitCommitEditingOperationResult.Complete completeResult : results) {
                    undoInBackground(project, undoProgressTitle, undoImpossibleTitle, undoErrorTitle, completeResult, notification::expire);
                }
            }
        ));

        if (editAgain != null) {
            builder.addClosingAction(GitLocalize.actionNotificationactionGitrewordoperationTextEditAgain(), editAgain);
        }

        MessageBusConnection connection = project.getMessageBus().connect();
        builder.whenExpired(connection::disconnect);

        Notification notification = builder.notifyAndGet(project);

        connection.subscribe(GitRepositoryChangeListener.class, changedRepository -> {
            GitCommitEditingOperationResult.Complete completeResult = resultsByRepository.get(changedRepository);
            if (completeResult == null) {
                return;
            }
            project.getApplication().executeOnPooledThread(() -> {
                try {
                    if (completeResult.checkUndoPossibility() != UndoPossibility.Possible.INSTANCE) {
                        notification.expire();
                    }
                }
                catch (VcsException e) {
                    LOG.warn(e);
                }
            });
        });
    }

    public static void notifySuccess(
        GitCommitEditingOperationResult.Complete result,
        LocalizeValue title,
        LocalizeValue content,
        LocalizeValue undoProgressTitle,
        LocalizeValue undoImpossibleTitle,
        LocalizeValue undoErrorTitle,
        @Nullable Runnable editAgain
    ) {
        notifySuccess(List.of(result), title, content, undoProgressTitle, undoImpossibleTitle, undoErrorTitle, editAgain);
    }

    public static void notifyUndoError(UndoResult.Error error, Project project, LocalizeValue title) {
        NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
            .displayId(GitNotificationIdsHolder.REBASE_COMMIT_EDIT_UNDO_ERROR)
            .title(title)
            .content(error.getErrorHtml())
            .notify(project);
    }

    public static void notifyUndoImpossible(UndoPossibility.Impossible impossible, Project project, LocalizeValue title) {
        if (impossible instanceof UndoPossibility.Impossible.HeadMoved) {
            NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
                .displayId(GitNotificationIdsHolder.REBASE_COMMIT_EDIT_UNDO_ERROR_REPO_CHANGES)
                .title(title)
                .content(GitLocalize.rebaseLogRewordActionNotificationUndoNotAllowedRepositoryChangedMessage())
                .notify(project);
        }
        else if (impossible instanceof UndoPossibility.Impossible.PushedToProtectedBranch pushed) {
            NotificationService.getInstance().newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
                .displayId(GitNotificationIdsHolder.REBASE_COMMIT_EDIT_UNDO_ERROR_PROTECTED_BRANCH)
                .title(title)
                .content(GitLocalize.rebaseLogUndoImpossiblePushedToProtectedBranchNotificationText(pushed.getBranch()))
                .notify(project);
        }
    }

    private static void undoInBackground(
        Project project,
        LocalizeValue undoProgressTitle,
        LocalizeValue undoImpossibleTitle,
        LocalizeValue undoErrorTitle,
        GitCommitEditingOperationResult.Complete result,
        Runnable expireUndoAction
    ) {
        project.getApplication().getInstance(ProgressBuilderFactory.class)
            .newProgressBuilder(project, undoProgressTitle)
            .execute(project.getUIAccess(), () -> Coroutine.first(CodeExecution.<Object, Object>apply((input, continuation) -> {
                UndoPossibility possibility;
                try {
                    possibility = result.checkUndoPossibility();
                }
                catch (VcsException e) {
                    LOG.warn(e);
                    return null;
                }
                if (possibility instanceof UndoPossibility.Impossible impossible) {
                    notifyUndoImpossible(impossible, project, undoImpossibleTitle);
                    expireUndoAction.run();
                    return null;
                }
                UndoResult undoResult = result.undo();
                if (undoResult instanceof UndoResult.Error error) {
                    notifyUndoError(error, project, undoErrorTitle);
                }
                else if (undoResult instanceof UndoResult.Success) {
                    expireUndoAction.run();
                }
                return null;
            })))
            .whenComplete((ignored, error) -> {
                if (error != null) {
                    LOG.error(error);
                }
            });
    }
}
