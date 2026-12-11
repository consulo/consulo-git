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

import consulo.versionControlSystem.change.LocalChangeList;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import git4idea.repo.GitRepository;

import java.util.function.Consumer;

public final class SimplifiedGitApplyChangesCommit extends GitApplyChangesCommitStrategy {
    private final GitRepository myRepository;
    private final GitApplyChangesProcess myGitApplyChangesProcess;
    private final boolean myPreserveCommitMetadata;

    public SimplifiedGitApplyChangesCommit(
        GitRepository repository,
        GitApplyChangesProcess gitApplyChangesProcess,
        boolean preserveCommitMetadata
    ) {
        super(repository.getProject());
        myRepository = repository;
        myGitApplyChangesProcess = gitApplyChangesProcess;
        myPreserveCommitMetadata = preserveCommitMetadata;
    }

    @Override
    public boolean doUserCommit(
        VcsCommitMetadata commit,
        String commitMessage,
        Consumer<VcsCommitMetadata> onSuccessfulCommit,
        Consumer<VcsCommitMetadata> onSkippedCommit,
        Consumer<VcsCommitMetadata> onCancelledCommit
    ) {
        return commitChangelist(
            myRepository,
            myGitApplyChangesProcess,
            myChangeListManager,
            commit,
            commitMessage,
            myChangeListManager.getDefaultChangeList(),
            myVcsHelper,
            onSuccessfulCommit,
            onSkippedCommit,
            onCancelledCommit
        );
    }

    @Override
    public void afterChangesRefreshed(VcsCommitMetadata stoppedAtCommit, String commitMessage) {
        LocalChangeList list = myChangeListManager.getDefaultChangeList();
        if (myPreserveCommitMetadata && myChangeListManager.areChangeListsEnabled() && !list.getChanges().isEmpty()) {
            myChangeListManager.editChangeListData(list.getName(), toChangeListData(stoppedAtCommit));
        }
    }
}
