// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory;

import consulo.application.progress.ProgressManager;
import consulo.git.localize.GitLocalize;
import consulo.util.lang.Pair;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import git4idea.inMemory.objects.GitObject;
import git4idea.inMemory.objects.Oid;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class GitObjectRepositoryExtensions {
    private GitObjectRepositoryExtensions() {
    }

    /**
     * Finds a linear range of commits between two commit hashes.
     * Traverses the commit history from the {@code endCommit} back to the {@code startCommit}.
     *
     * @throws VcsException if a merge commit is encountered during traversal or {@code startCommit} is not reached
     */
    public static List<GitObject.Commit> findCommitsRange(GitObjectRepository objectRepo, Hash startCommit, Hash endCommit)
        throws VcsException {
        GitObject.Commit currentCommit = objectRepo.findCommit(Oid.fromHash(endCommit));
        List<GitObject.Commit> commits = new ArrayList<>();
        commits.add(currentCommit);

        Oid commitOid = Oid.fromHash(startCommit);
        while (!currentCommit.getOid().equals(commitOid)) {
            if (currentCommit.getParentsOids().size() != 1) {
                throw new VcsException(GitLocalize.rebaseLogMultipleCommitEditingActionSpecificCommitRootOrMerge(
                    currentCommit.getOid(),
                    currentCommit.getParentsOids().size()
                ));
            }
            currentCommit = objectRepo.findCommit(currentCommit.getParentsOids().get(0));
            commits.add(currentCommit);
        }
        Collections.reverse(commits);
        return commits;
    }

    /**
     * Chains commits sequentially on top of a base commit, preserving their original content
     * but updating parent references to form a linear history.
     */
    public static ChainCommitsResult chainCommits(GitObjectRepository objectRepo, Oid base, List<GitObject.Commit> commits)
        throws VcsException {
        Oid head = base;
        List<Pair<Oid, Oid>> rewrittenList = new ArrayList<>();
        for (GitObject.Commit commit : commits) {
            head = objectRepo.commitTreeWithOverrides(commit, null, List.of(head), null, null);
            rewrittenList.add(Pair.create(commit.getOid(), head));

            ProgressManager.checkCanceled();
        }
        return new ChainCommitsResult(head, rewrittenList);
    }

    /**
     * Rebases a commit onto a new parent by applying the commit's changes (diff from its original parent)
     * to the new parent's tree, preserving the original commit's metadata.
     * <p>
     * Returns `null` when the rebased commit would be empty (the merged tree equals the new parent's tree),
     * matching `git rebase --empty=drop` behavior.
     */
    public static @Nullable Oid rebaseCommit(GitObjectRepository objectRepo, GitObject.Commit commit, GitObject.@Nullable Commit newParent)
        throws VcsException {
        GitObject.Tree tree = mergeTrees(objectRepo, commit, newParent);
        Oid parentTreeOid = newParent != null ? newParent.getTreeOid() : objectRepo.getEmptyTree().getOid();
        if (tree.getOid().equals(parentTreeOid)) {
            return null;
        }
        objectRepo.persistObject(tree);
        return objectRepo.commitTreeWithOverrides(commit, tree.getOid(), newParent != null ? List.of(newParent.getOid()) : List.of(), null, null);
    }

    /**
     * Performs a 3-way merge of trees to rebase a commit onto a new parent.
     * Uses the commit's original parent as the merge base, the new parent as "ours",
     * and the commit's tree as "theirs" to resolve conflicts.
     */
    public static GitObject.Tree mergeTrees(GitObjectRepository objectRepo, GitObject.Commit commit, GitObject.@Nullable Commit newParent)
        throws VcsException {
        if (commit.getParentsOids().size() > 1) {
            throw new IllegalArgumentException("Rebasing merge commit is not allowed");
        }

        GitObject.Tree ourTree = newParent != null ? objectRepo.findTree(newParent.getTreeOid()) : objectRepo.getEmptyTree();
        GitObject.Tree theirTree = objectRepo.findTree(commit.getTreeOid());
        GitObject.Tree baseTree = commit.getParentsOids().size() == 1
            ? objectRepo.findTree(objectRepo.findCommit(commit.getParentsOids().get(0)).getTreeOid())
            : objectRepo.getEmptyTree();

        return objectRepo.mergeTrees(ourTree, theirTree, baseTree);
    }

    public static GitObject.Tree getTreeFromEntry(GitObjectRepository objectRepo, GitObject.Tree.@Nullable Entry entry)
        throws VcsException {
        if (entry != null && entry.mode() == GitObject.Tree.FileMode.DIR) {
            return objectRepo.findTree(entry.oid());
        }
        return objectRepo.getEmptyTree();
    }
}
