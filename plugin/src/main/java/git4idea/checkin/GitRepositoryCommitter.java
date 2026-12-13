// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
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
package git4idea.checkin;

import consulo.git.localize.GitLocalize;
import consulo.process.ProcessOutputType;
import consulo.project.Project;
import consulo.util.dataholder.Key;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.commit.CommitToAmend;
import consulo.versionControlSystem.log.base.HashImpl;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.commands.Git;
import git4idea.commands.GitCommand;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitLineHandler;
import git4idea.commands.GitLineHandlerAdapter;
import git4idea.rebase.GitSquashedCommitsMessage;
import git4idea.repo.GitRepository;

import java.nio.file.Path;
import java.util.Date;
import java.util.List;

public class GitRepositoryCommitter {
    private static final List<String> EMPTY_COMMIT_PATTERNS = List.of(
        "No changes",
        "no changes added to commit",
        "nothing added to commit",
        "nothing to commit"
    );

    private final GitRepository myRepository;
    private final GitCommitOptions myCommitOptions;

    public GitRepositoryCommitter(GitRepository repository, GitCommitOptions commitOptions) {
        myRepository = repository;
        myCommitOptions = commitOptions;
    }

    public GitRepository getRepository() {
        return myRepository;
    }

    public Project getProject() {
        return myRepository.getProject();
    }

    public VirtualFile getRoot() {
        return myRepository.getRoot();
    }

    public void commitStaged(String commitMessage) throws VcsException {
        String fullMessage = myCommitOptions.commitToAmend() instanceof CommitToAmend.Specific commitToAmend
            ? GitSquashedCommitsMessage.formatAmendSpecificCommitMessage(commitToAmend.getSubject(), commitMessage)
            : commitMessage;

        GitCheckinEnvironment.runWithMessageFile(getProject(), getRoot(), fullMessage, this::performCommit);

        performPostCommitSquashIfNeeded(commitMessage);
    }

    private void performCommit(Path messageFile) throws VcsException {
        boolean[] emptyCommitDetected = new boolean[1];
        GitLineHandler handler = new GitLineHandler(getProject(), getRoot(), GitCommand.COMMIT);
        handler.setStdoutSuppressed(false);
        handler.addLineListener(new GitLineHandlerAdapter() {
            @Override
            public void onLineAvailable(String line, Key outputType) {
                if (ProcessOutputType.isStdout(outputType)
                    && EMPTY_COMMIT_PATTERNS.stream().anyMatch(it -> line.regionMatches(true, 0, it, 0, it.length()))) {
                    emptyCommitDetected[0] = true;
                }
            }
        });

        setCommitMessage(handler, messageFile);
        setCommitOptions(handler, myCommitOptions);
        handler.endOptions();

        GitCommandResult command = Git.getInstance().runCommand(handler);
        try {
            command.throwOnError();
        }
        catch (VcsException e) {
            if (emptyCommitDetected[0]) {
                throw new VcsException(GitLocalize.gitCommitNothingToCommitErrorMessage());
            }
            throw e;
        }
    }

    private void performPostCommitSquashIfNeeded(String commitMessage) throws VcsException {
        if (myCommitOptions.commitToAmend() instanceof CommitToAmend.Specific commitToAmend) {
            GitAmendSpecificCommitSquasher.squashAmendCommitIntoTarget(
                myRepository,
                HashImpl.build(commitToAmend.getHash().asString()),
                commitMessage
            );
        }
    }

    private static void setCommitOptions(GitLineHandler handler, GitCommitOptions options) {
        if (options.commitToAmend() instanceof CommitToAmend.Last) {
            handler.addParameters("--amend");
        }
        if (options.commitToAmend() instanceof CommitToAmend.Specific) {
            handler.addParameters("--allow-empty");
        }
        if (options.isSignOff()) {
            handler.addParameters("--signoff");
        }
        if (options.isSkipHooks()) {
            handler.addParameters("--no-verify");
        }
        if (options.isCleanupCommitMessage()) {
            handler.addParameters("--cleanup=strip");
        }

        String commitAuthor = options.commitAuthor();
        if (commitAuthor != null) {
            handler.addParameters("--author=" + commitAuthor);
        }
        Date commitAuthorDate = options.commitAuthorDate();
        if (commitAuthorDate != null) {
            handler.addParameters("--date", GitCheckinEnvironment.COMMIT_DATE_FORMAT.format(commitAuthorDate));
        }
    }

    private static void setCommitMessage(GitLineHandler handler, Path messageFile) {
        handler.addParameters("-F");
        handler.addAbsoluteFile(messageFile);
    }
}
