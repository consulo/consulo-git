/*
 * Copyright 2000-2014 JetBrains s.r.o.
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
package git4idea.reset;

import consulo.application.AccessToken;
import consulo.application.Application;
import consulo.application.progress.ProgressIndicator;
import consulo.document.FileDocumentManager;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationService;
import consulo.util.collection.ContainerUtil;
import consulo.util.collection.MultiMap;
import consulo.util.lang.StringUtil;
import consulo.util.lang.ref.SimpleReference;
import consulo.versionControlSystem.VcsNotifier;
import consulo.versionControlSystem.change.Change;
import consulo.versionControlSystem.change.VcsDirtyScopeManager;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.log.Hash;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitActivity;
import git4idea.GitNotificationIdsHolder;
import git4idea.GitUtil;
import git4idea.branch.GitBranchUiHandlerImpl;
import git4idea.branch.GitSmartOperationDialog;
import git4idea.commands.Git;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitLocalChangesWouldBeOverwrittenDetector;
import git4idea.config.GitVcsSettings;
import git4idea.repo.GitRepository;
import git4idea.util.GitPreservingProcess;
import jakarta.annotation.Nonnull;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static git4idea.commands.GitLocalChangesWouldBeOverwrittenDetector.Operation.RESET;

public class GitResetOperation {
    @Nonnull
    private final Project myProject;
    @Nonnull
    private final Map<GitRepository, String> myCommits;
    @Nonnull
    private final GitResetMode myMode;
    @Nonnull
    private final ProgressIndicator myIndicator;
    @Nonnull
    private final Git myGit;
    @Nonnull
    protected final NotificationService myNotificationService;
    @Nonnull
    private final GitBranchUiHandlerImpl myUiHandler;
    @Nonnull
    private final OperationPresentation myPresentation;
    @Nonnull
    private final SmartResetPolicy mySmartResetPolicy;

    public GitResetOperation(
        @Nonnull Project project,
        @Nonnull Map<GitRepository, Hash> targetCommits,
        @Nonnull GitResetMode mode,
        @Nonnull ProgressIndicator indicator
    ) {
        this(project, toStrings(targetCommits), mode, indicator, new OperationPresentation(), SmartResetPolicy.PROPOSE);
    }

    public GitResetOperation(
        @Nonnull Project project,
        @Nonnull Map<GitRepository, Hash> targetCommits,
        @Nonnull GitResetMode mode,
        @Nonnull ProgressIndicator indicator,
        @Nonnull SmartResetPolicy smartResetPolicy
    ) {
        this(project, toStrings(targetCommits), mode, indicator, new OperationPresentation(), smartResetPolicy);
    }

    public GitResetOperation(
        @Nonnull Project project,
        @Nonnull Map<GitRepository, String> targetCommits,
        @Nonnull GitResetMode mode,
        @Nonnull ProgressIndicator indicator,
        @Nonnull OperationPresentation operationPresentation
    ) {
        this(project, targetCommits, mode, indicator, operationPresentation, SmartResetPolicy.PROPOSE);
    }

    public GitResetOperation(
        @Nonnull Project project,
        @Nonnull Map<GitRepository, String> targetCommits,
        @Nonnull GitResetMode mode,
        @Nonnull ProgressIndicator indicator,
        @Nonnull OperationPresentation operationPresentation,
        @Nonnull SmartResetPolicy smartResetPolicy
    ) {
        myProject = project;
        myCommits = targetCommits;
        myMode = mode;
        myIndicator = indicator;
        myPresentation = operationPresentation;
        myGit = Git.getInstance();
        myNotificationService = NotificationService.getInstance();
        myUiHandler = new GitBranchUiHandlerImpl(myProject, myGit, indicator);
        mySmartResetPolicy = smartResetPolicy;
    }

    private static Map<GitRepository, String> toStrings(Map<GitRepository, Hash> targetCommits) {
        Map<GitRepository, String> result = new LinkedHashMap<>();
        for (Map.Entry<GitRepository, Hash> entry : targetCommits.entrySet()) {
            result.put(entry.getKey(), entry.getValue().asString());
        }
        return result;
    }

    public boolean execute() {
        return execute(true);
    }

    public boolean execute(boolean notify) {
        saveAllDocuments();
        Map<GitRepository, GitCommandResult> results = new HashMap<>();
        try (AccessToken ignored = DvcsUtil.workingTreeChangeStarted(myProject, myPresentation.activityName.get(), GitActivity.Reset)) {
            for (Map.Entry<GitRepository, String> entry : myCommits.entrySet()) {
                GitRepository repository = entry.getKey();
                VirtualFile root = repository.getRoot();
                String target = entry.getValue();
                GitLocalChangesWouldBeOverwrittenDetector detector = new GitLocalChangesWouldBeOverwrittenDetector(root, RESET);

                Hash startHash = GitUtil.getHead(repository);

                GitCommandResult result = myGit.reset(repository, myMode, target, detector);
                if (!result.success() && detector.wasMessageDetected() && mySmartResetPolicy == SmartResetPolicy.PROPOSE) {
                    GitCommandResult smartResult = proposeSmartReset(detector, repository, target);
                    if (smartResult != null) {
                        result = smartResult;
                    }
                }
                results.put(repository, result);

                GitUtil.updateAndRefreshChangedVfs(repository, startHash);
                VcsDirtyScopeManager.getInstance(myProject).dirDirtyRecursively(root);
                // 'git reset --mixed' may make a file untracked without changing anything else
                repository.getUntrackedFilesHolder().invalidate();
            }
        }
        if (notify) {
            notifyResult(results);
        }

        return ContainerUtil.all(results.values(), GitCommandResult::success);
    }

    @Nullable
    private GitCommandResult proposeSmartReset(
        @Nonnull GitLocalChangesWouldBeOverwrittenDetector detector,
        @Nonnull GitRepository repository,
        @Nonnull String target
    ) {
        Collection<String> absolutePaths = GitUtil.toAbsolute(repository.getRoot(), detector.getRelativeFilePaths());
        List<Change> affectedChanges = GitUtil.findLocalChangesForPaths(myProject, repository.getRoot(), absolutePaths, false);
        int choice = myUiHandler.showSmartOperationDialog(
            myProject,
            affectedChanges,
            absolutePaths,
            myPresentation.operationTitle.get(),
            myPresentation.forceButtonTitle.get()
        );
        if (choice == GitSmartOperationDialog.SMART_EXIT_CODE) {
            SimpleReference<GitCommandResult> result = SimpleReference.create();
            GitVcsSettings.UpdateChangesPolicy saveMethod = GitVcsSettings.getInstance(myProject).updateChangesPolicy();
            new GitPreservingProcess(
                myProject,
                myGit,
                Collections.singleton(repository.getRoot()),
                myPresentation.operationTitle.get(),
                target,
                saveMethod,
                myIndicator,
                () -> result.set(myGit.reset(repository, myMode, target))
            ).execute();
            return result.get();
        }
        if (choice == GitSmartOperationDialog.FORCE_EXIT_CODE) {
            return myGit.reset(repository, GitResetMode.HARD, target);
        }
        return null;
    }

    private void notifyResult(@Nonnull Map<GitRepository, GitCommandResult> results) {
        Map<GitRepository, GitCommandResult> successes = new HashMap<>();
        Map<GitRepository, GitCommandResult> errors = new HashMap<>();
        for (Map.Entry<GitRepository, GitCommandResult> entry : results.entrySet()) {
            GitCommandResult result = entry.getValue();
            GitRepository repository = entry.getKey();
            if (result.success()) {
                successes.put(repository, result);
            }
            else {
                errors.put(repository, result);
            }
        }

        if (errors.isEmpty()) {
            myNotificationService.newInfo(VcsNotifier.NOTIFICATION_GROUP_ID)
                .displayId(GitNotificationIdsHolder.RESET_SUCCESSFUL)
                .content(myPresentation.notificationSuccess)
                .notify(myProject);
        }
        else if (!successes.isEmpty()) {
            myNotificationService.newWarn(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
                .displayId(GitNotificationIdsHolder.RESET_PARTIALLY_FAILED)
                .title(myPresentation.notificationPartialFailureTitle)
                .content(myPresentation.notificationPartialFailureMessage.apply(new String[]{
                    joinRepos(successes.keySet()),
                    joinRepos(errors.keySet()),
                    formErrorReport(errors).get()
                }))
                .notify(myProject);
        }
        else {
            myNotificationService.newError(VcsNotifier.IMPORTANT_ERROR_NOTIFICATION)
                .displayId(GitNotificationIdsHolder.RESET_FAILED)
                .title(myPresentation.notificationFailure)
                .content(formErrorReport(errors))
                .notify(myProject);
        }
    }

    @Nonnull
    private static LocalizeValue formErrorReport(@Nonnull Map<GitRepository, GitCommandResult> errorResults) {
        MultiMap<LocalizeValue, GitRepository> grouped = groupByResult(errorResults);
        if (grouped.size() == 1) {
            return grouped.keySet().iterator().next().map(s -> "<code>" + s + "</code>");
        }
        return LocalizeValue.of(StringUtil.join(
            grouped.entrySet(),
            entry -> joinRepos(entry.getValue()) + ":<br/><code>" + entry.getKey() + "</code>",
            "<br/>"
        ));
    }

    // to avoid duplicate error reports if they are the same for different repositories
    @Nonnull
    private static MultiMap<LocalizeValue, GitRepository> groupByResult(@Nonnull Map<GitRepository, GitCommandResult> results) {
        MultiMap<LocalizeValue, GitRepository> grouped = MultiMap.create();
        for (Map.Entry<GitRepository, GitCommandResult> entry : results.entrySet()) {
            grouped.putValue(entry.getValue().getErrorOutputAsHtmlValue(), entry.getKey());
        }
        return grouped;
    }

    @Nonnull
    private static String joinRepos(@Nonnull Collection<GitRepository> repositories) {
        return StringUtil.join(DvcsUtil.sortRepositories(repositories), ", ");
    }

    private static void saveAllDocuments() {
        Application application = Application.get();
        application.invokeAndWait(
            () -> FileDocumentManager.getInstance().saveAllDocuments(),
            application.getDefaultModalityState()
        );
    }

    public static class OperationPresentation {
        public LocalizeValue activityName = GitLocalize.activityNameReset();
        public LocalizeValue operationTitle = GitLocalize.gitResetOperation();
        public LocalizeValue forceButtonTitle = GitLocalize.gitResetHardButton();
        public LocalizeValue notificationSuccess = GitLocalize.gitResetSuccessfulNotificationMessage();
        public LocalizeValue notificationFailure = GitLocalize.gitResetFailedNotificationTitle();
        public LocalizeValue notificationPartialFailureTitle = GitLocalize.gitResetPartiallyFailedNotificationTitle();
        /**
         * {0} success repos, {1} failure repos, {2} error message
         */
        public Function<String[], LocalizeValue> notificationPartialFailureMessage =
            args -> GitLocalize.gitResetPartiallyFailedNotificationMsg(args[0], args[1], args[2]);
    }

    public enum SmartResetPolicy {
        PROPOSE, // shows a smart operation dialog offering to shelve/stash changes before reset
        FAIL     // fails the operation immediately if local changes would be overwritten
    }
}
