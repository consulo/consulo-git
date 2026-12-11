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

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.project.ui.notification.NotificationService;
import consulo.versionControlSystem.distributed.repository.Repository;
import git4idea.repo.GitRepoInfo;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryStateChangeListener;
import git4idea.stash.GitChangesSaver;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Helper class for hiding or showing notifications related to applying changes
 * when {@link GitApplyChangesProcess#execute()} is already finished
 */
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
@Singleton
public class GitApplyChangesNotificationsHandler {
    private static final Logger LOG = Logger.getInstance(GitApplyChangesNotificationsHandler.class);

    private final Project myProject;
    private final AtomicReference<@Nullable GitChangesSaver> myChangesSaver = new AtomicReference<>();

    @Inject
    public GitApplyChangesNotificationsHandler(Project project) {
        myProject = project;

        project.getMessageBus().connect().subscribe(GitRepositoryStateChangeListener.class, new GitRepositoryStateChangeListener() {
            @Override
            public void repositoryChanged(GitRepository repository, GitRepoInfo previousInfo, GitRepoInfo info) {
                if (wasCherryPickingOrReverting(previousInfo, info)) {
                    LOG.debug("Hiding notifications");
                    GitApplyChangesNotification.expireAll(GitApplyChangesNotification.ExpireAfterRepoStateChanged.class, project);

                    GitChangesSaver changesSaver = myChangesSaver.getAndSet(null);
                    if (changesSaver != null) {
                        LocalizeValue operation = switch (previousInfo.getState()) {
                            case GRAFTING -> GitLocalize.cherryPickName();
                            case REVERTING -> GitLocalize.revertOperationName();
                            default -> throw new IllegalStateException("Unexpected state: " + previousInfo.getState());
                        };
                        LOG.debug("Suggesting to restore saved changes after " + operation.get());
                        showRestoreChangesNotification(changesSaver, operation);
                    }
                }
            }

            private boolean wasCherryPickingOrReverting(GitRepoInfo previousInfo, GitRepoInfo info) {
                return isCherryPickingOrReverting(previousInfo.getState()) && !isCherryPickingOrReverting(info.getState());
            }
        });
    }

    public static GitApplyChangesNotificationsHandler getInstance(Project project) {
        return project.getInstance(GitApplyChangesNotificationsHandler.class);
    }

    public void beforeApply() {
        myChangesSaver.set(null);
    }

    public void operationFailed(LocalizeValue operationName, GitRepository repository, @Nullable GitChangesSaver changesSaver) {
        if (changesSaver != null) {
            if (isCherryPickingOrReverting(repository.getInfo().getState())) {
                myChangesSaver.set(changesSaver);
            }
            else {
                showRestoreChangesNotification(changesSaver, operationName);
            }
        }
    }

    private void showRestoreChangesNotification(GitChangesSaver changesSaver, LocalizeValue operation) {
        NotificationService.getInstance().notify(
            new GitApplyChangesCanRestoreNotification(myProject, changesSaver, operation),
            myProject
        );
    }

    private static boolean isCherryPickingOrReverting(Repository.State state) {
        return state == Repository.State.GRAFTING || state == Repository.State.REVERTING;
    }
}
