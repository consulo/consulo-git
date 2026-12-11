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

import consulo.versionControlSystem.change.ChangeListUtil;
import consulo.versionControlSystem.change.LocalChangeList;
import consulo.versionControlSystem.log.ChangeListData;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import git4idea.repo.GitRepository;

import java.util.function.Consumer;

public final class ChangeListGitApplyChangesCommit extends GitApplyChangesCommitStrategy {
    private final GitRepository myRepository;
    private final GitApplyChangesProcess myGitApplyChangesProcess;
    private final VcsCommitMetadata myCommit;
    private final String myCommitMessage;
    private final boolean myPreserveCommitMetadata;

    private LocalChangeList myChangeList;
    private LocalChangeList myPreviousDefaultChangelist;

    public ChangeListGitApplyChangesCommit(
        GitRepository repository,
        GitApplyChangesProcess gitApplyChangesProcess,
        VcsCommitMetadata commit,
        String commitMessage,
        boolean preserveCommitMetadata
    ) {
        super(repository.getProject());
        myRepository = repository;
        myGitApplyChangesProcess = gitApplyChangesProcess;
        myCommit = commit;
        myCommitMessage = commitMessage;
        myPreserveCommitMetadata = preserveCommitMetadata;
    }

    @Override
    public void start() {
        myPreviousDefaultChangelist = myChangeListManager.getDefaultChangeList();

        String changeListName = ChangeListUtil.createNameForChangeList(myRepository.getProject(), myCommitMessage);
        ChangeListData changeListData = myPreserveCommitMetadata ? toChangeListData(myCommit) : null;
        myChangeList = myChangeListManager.addChangeList(changeListName, myCommitMessage, changeListData);
        myChangeListManager.setDefaultChangeList(myChangeList, true);
    }

    @Override
    public void finish() {
        myChangeListManager.setDefaultChangeList(myPreviousDefaultChangelist, true);
        myChangeListManager.scheduleAutomaticEmptyChangeListDeletion(myChangeList, true);
    }

    @Override
    public void afterChangesRefreshed(VcsCommitMetadata stoppedAtCommit, String commitMessage) {
        String newName = ChangeListUtil.createNameForChangeList(myRepository.getProject(), commitMessage);
        myChangeListManager.editName(myChangeList.getName(), newName);
        if (myPreserveCommitMetadata) {
            myChangeListManager.editChangeListData(newName, toChangeListData(stoppedAtCommit));
        }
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
}
