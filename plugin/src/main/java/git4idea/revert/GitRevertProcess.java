// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.revert;

import consulo.git.localize.GitLocalize;
import consulo.project.Project;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsFullCommitDetails;
import git4idea.GitActivity;
import git4idea.actions.GitAbortOperationAction;
import git4idea.applyChanges.GitApplyChangesProcess;
import git4idea.commands.Git;
import git4idea.commands.GitCommandResult;
import git4idea.commands.GitLineHandlerListener;
import git4idea.repo.GitRepository;

import java.util.Collection;
import java.util.List;

/**
 * Commits should be provided in the "UI" order, i.e. as if {@code git log --date-order} is called, i.e. in reverse-chronological order.
 */
public class GitRevertProcess extends GitApplyChangesProcess {
    private static final boolean AUTO_COMMIT = true;

    private final Git myGit = Git.getInstance();

    public GitRevertProcess(Project project, List<VcsFullCommitDetails> commits) {
        super(
            project,
            commits,
            GitLocalize.revertOperationName(),
            GitLocalize.revertOperationApplied(),
            new GitAbortOperationAction.Revert(),
            false,
            GitLocalize.activityNameRevert(),
            GitActivity.Revert
        );
    }

    @Override
    public void cleanupBeforeCommit(GitRepository repository) {
    }

    @Override
    protected String generateDefaultMessage(GitRepository repository, VcsCommitMetadata commit) {
        return "Revert \"" + commit.getSubject() + "\"\n\nThis reverts commit " + commit.getId().toShortString();
    }

    @Override
    protected VcsCommitMetadata findStoppedCommitInSequence(GitRepository repository, List<VcsCommitMetadata> commits) {
        return commits.getFirst();
    }

    @Override
    protected GitCommandResult applyChanges(
        GitRepository repository,
        Collection<VcsCommitMetadata> commits,
        List<GitLineHandlerListener> listeners
    ) {
        return myGit.revert(
            repository,
            commits.iterator().next().getId().asString(),
            AUTO_COMMIT,
            listeners.toArray(new GitLineHandlerListener[0])
        );
    }

    @Override
    protected boolean isEmptyCommit(GitCommandResult result) {
        String stdout = result.getOutputAsJoinedString();
        return stdout.contains("nothing to commit") ||
            stdout.contains("nothing added to commit but untracked files present");
    }
}
