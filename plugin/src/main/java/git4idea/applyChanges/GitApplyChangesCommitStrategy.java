// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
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

import consulo.application.Application;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.versionControlSystem.AbstractVcsHelper;
import consulo.versionControlSystem.change.Change;
import consulo.versionControlSystem.change.ChangeListManager;
import consulo.versionControlSystem.change.ChangesUtil;
import consulo.versionControlSystem.change.CommitResultHandler;
import consulo.versionControlSystem.change.LocalChangeList;
import consulo.versionControlSystem.change.VcsDirtyScopeManager;
import consulo.versionControlSystem.log.ChangeListData;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import git4idea.repo.GitRepository;

import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public sealed abstract class GitApplyChangesCommitStrategy permits ChangeListGitApplyChangesCommit, SimplifiedGitApplyChangesCommit {
    private static final Logger LOG = Logger.getInstance(GitApplyChangesCommitStrategy.class);

    protected final ChangeListManager myChangeListManager;
    protected final AbstractVcsHelper myVcsHelper;

    protected GitApplyChangesCommitStrategy(Project project) {
        myChangeListManager = ChangeListManager.getInstance(project);
        myVcsHelper = AbstractVcsHelper.getInstance(project);
    }

    public void start() {
    }

    public void finish() {
    }

    public void afterChangesRefreshed(VcsCommitMetadata stoppedAtCommit, String commitMessage) {
    }

    public abstract boolean doUserCommit(
        VcsCommitMetadata commit,
        String commitMessage,
        Consumer<VcsCommitMetadata> onSuccessfulCommit,
        Consumer<VcsCommitMetadata> onSkippedCommit,
        Consumer<VcsCommitMetadata> onCancelledCommit
    );

    static boolean commitChangelist(
        GitRepository repository,
        GitApplyChangesProcess gitApplyChangesProcess,
        ChangeListManager changeListManager,
        VcsCommitMetadata commit,
        String commitMessage,
        LocalChangeList changeList,
        AbstractVcsHelper vcsHelper,
        Consumer<VcsCommitMetadata> onSuccessfulCommit,
        Consumer<VcsCommitMetadata> onSkippedCommit,
        Consumer<VcsCommitMetadata> onCancelledCommit
    ) {
        LocalChangeList actualList = changeListManager.getChangeList(changeList.getId());
        if (actualList == null) {
            LOG.error(
                "Couldn't find the changelist with id " + changeList.getId() + " and name " + changeList.getName() +
                    " among " + getAllChangesInLogFriendlyPresentation(changeListManager)
            );
            return false;
        }
        Collection<Change> changes = actualList.getChanges();
        if (changes.isEmpty()) {
            LOG.debug(
                "No changes in the " + actualList + ". All changes in the CLM: " +
                    getAllChangesInLogFriendlyPresentation(changeListManager)
            );
            onSkippedCommit.accept(commit);
            return true;
        }

        LOG.debug("Showing commit dialog for changes: " + changes);
        gitApplyChangesProcess.cleanupBeforeCommit(repository);
        boolean committed = showCommitDialogAndWaitForCommit(repository.getProject(), vcsHelper, changeList, commitMessage, changes);
        if (committed) {
            markDirty(repository.getProject(), changes);
            changeListManager.waitForUpdate();

            onSuccessfulCommit.accept(commit);
            return true;
        }
        else {
            onCancelledCommit.accept(commit);
            return false;
        }
    }

    private static List<String> getAllChangesInLogFriendlyPresentation(ChangeListManager changeListManager) {
        return changeListManager.getChangeLists().stream().map(it -> "[" + it.getName() + "] " + it.getChanges()).toList();
    }

    static ChangeListData toChangeListData(VcsCommitMetadata commit) {
        return new ChangeListData(commit.getAuthor(), new Date(commit.getAuthorTime()), true);
    }

    private static void markDirty(Project project, Collection<Change> changes) {
        VcsDirtyScopeManager.getInstance(project).filePathsDirty(ChangesUtil.getPaths(changes), null);
    }

    private static boolean showCommitDialogAndWaitForCommit(
        Project project,
        AbstractVcsHelper vcsHelper,
        LocalChangeList changeList,
        String commitMessage,
        Collection<Change> changes
    ) {
        AtomicBoolean commitSucceeded = new AtomicBoolean();
        Semaphore sem = new Semaphore(0);
        Runnable runnable = () -> {
            try {
                // the platform's commitChanges reports the "not cancelled" result asynchronously,
                // and its CommitResultHandler has no separate onCancel
                vcsHelper.commitChanges(changes, changeList, commitMessage, new CommitResultHandler() {
                    @Override
                    public void onSuccess(String commitMessage1) {
                        commitSucceeded.set(true);
                        sem.release();
                    }

                    @Override
                    public void onFailure() {
                        commitSucceeded.set(false);
                        sem.release();
                    }
                }).whenComplete((commitNotCancelled, error) -> {
                    if (error != null) {
                        LOG.error(error);
                    }
                    if (error != null || !commitNotCancelled) {
                        commitSucceeded.set(false);
                        sem.release();
                    }
                });
            }
            catch (Throwable t) {
                LOG.error(t);
                commitSucceeded.set(false);
                sem.release();
            }
        };
        Application application = project.getApplication();
        application.invokeAndWait(runnable, application.getNoneModalityState());

        // Need additional waiting because commitChanges is asynchronous
        try {
            sem.acquire();
        }
        catch (InterruptedException e) {
            LOG.error(e);
            return false;
        }

        return commitSucceeded.get();
    }
}
