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

import consulo.dataContext.DataContext;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.ui.ex.action.AnActionEvent;
import consulo.ui.ex.action.AnActionWithSyncUpdate;
import consulo.ui.ex.action.DumbAwareAction;
import consulo.ui.image.Image;
import consulo.versionControlSystem.distributed.repository.Repository;
import git4idea.GitUtil;
import git4idea.branch.GitBranchUtil;
import git4idea.repo.GitRepository;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;

public abstract class GitOperationActionBase extends DumbAwareAction implements AnActionWithSyncUpdate {
    protected final Repository.State myRepositoryState;

    protected GitOperationActionBase(Repository.State repositoryState) {
        myRepositoryState = repositoryState;
    }

    protected abstract LocalizeValue getOperationName();

    @Override
    public void update(AnActionEvent e) {
        // the merge/rebase toolbar widget (and its place) is not available
        e.getPresentation().setEnabledAndVisible(!getAffectedRepositories(e.getData(Project.KEY)).isEmpty());
    }

    @Nullable
    public Image getMainToolbarIcon() {
        return null;
    }

    @Override
    @RequiredUIAccess
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getData(Project.KEY);
        if (project == null) {
            return;
        }
        GitRepository repository = getChosenRepository(project, e.getDataContext());

        if (repository != null) {
            performInBackground(repository);
        }
    }

    @RequiredUIAccess
    public abstract void performInBackground(GitRepository repository);

    @Nullable
    private GitRepository getChosenRepository(Project project, DataContext dataContext) {
        Collection<GitRepository> affectedRepositories = getAffectedRepositories(project);
        if (affectedRepositories.isEmpty()) {
            return null;
        }
        GitRepository defaultRepo = GitBranchUtil.guessRepositoryForOperation(project, dataContext);
        return chooseRepository(project, affectedRepositories, defaultRepo);
    }

    private Collection<GitRepository> getAffectedRepositories(@Nullable Project project) {
        if (project == null) {
            return List.of();
        }
        return GitUtil.getRepositoriesInState(project, myRepositoryState);
    }

    @Nullable
    private GitRepository chooseRepository(
        Project project,
        Collection<GitRepository> repositories,
        @Nullable GitRepository defaultRepo
    ) {
        if (repositories.size() == 1) {
            return repositories.iterator().next();
        }
        // GitSelectRootDialog is not ported yet
        return null;
    }
}
