// Copyright 2000-2019 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea;

import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsLogData;
import consulo.versionControlSystem.log.VcsProjectLog;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.branch.GitBranchUtil;
import git4idea.config.GitSharedSettings;
import git4idea.repo.GitRepository;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;

public final class GitProtectedBranches {
    private GitProtectedBranches() {
    }

    /**
     * Checks if there is a protected remote branch among the given branches, and returns one of them, or `null` otherwise.
     * <p>
     * `branches` are given in the "local" format, e.g. `origin/master`.
     */
    public static @Nullable String findProtectedRemoteBranch(GitRepository repository, Collection<String> branches) {
        GitSharedSettings settings = GitSharedSettings.getInstance(repository.getProject());
        // protected branches hold patterns for branch names without remote names
        for (GitRemoteBranch remoteBranch : repository.getBranches().getRemoteBranches()) {
            if (settings.isBranchProtected(remoteBranch.getNameForRemoteOperations())
                && branches.contains(remoteBranch.getNameForLocalOperations())) {
                return remoteBranch.getNameForLocalOperations();
            }
        }
        return null;
    }

    /**
     * Checks if the given remote branch is protected.
     *
     * @param branchName the name of the remote branch in the "local" format, e.g. `origin/master`
     */
    public static boolean isRemoteBranchProtected(Collection<GitRepository> repositories, String branchName) {
        for (GitRepository repository : repositories) {
            if (findProtectedRemoteBranch(repository, List.of(branchName)) != null) {
                return true;
            }
        }
        return false;
    }

    public static @Nullable String findProtectedRemoteBranchContainingCommit(GitRepository repository, Hash hash) throws VcsException {
        Project project = repository.getProject();
        VirtualFile root = repository.getRoot();
        VcsProjectLog projectLog = VcsProjectLog.getInstance(project);
        VcsLogData logData = projectLog.getDataManager();

        boolean isLogUpToDate = logData != null && project.getUIAccess().giveAndWaitIfNeed(projectLog::isLogUpToDate);

        Collection<String> branches = isLogUpToDate
            ? logData.getContainingBranchesSynchronously(root, hash)
            : GitBranchUtil.getBranches(project, root, false, true, hash.asString());

        return findProtectedRemoteBranch(repository, branches);
    }

    public static boolean isCommitPublished(GitRepository repository, Hash hash) throws VcsException {
        return findProtectedRemoteBranchContainingCommit(repository, hash) != null;
    }

    public static boolean isCommitPublishedBlocking(GitRepository repository, Hash hash) throws VcsException {
        return isCommitPublished(repository, hash);
    }
}
