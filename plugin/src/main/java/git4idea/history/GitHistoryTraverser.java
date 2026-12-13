// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.history;

import consulo.disposer.Disposable;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsLogData;
import consulo.versionControlSystem.log.VcsProjectLog;
import consulo.versionControlSystem.log.VcsUser;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitCommit;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

public interface GitHistoryTraverser {
    /**
     * Start traversing down through the repository history started from {@code start}.
     * Each commit will be handled by {@code commitHandler} which could return false to finish traversing
     * (in case of {@link TraverseType#BFS} the remaining elements in the queue will be fully processed).
     *
     * @throws IllegalArgumentException if given {@link StartNode} doesn't exist in the repository.
     */
    void traverse(
        VirtualFile root,
        StartNode start,
        TraverseType type,
        BiPredicate<Traverse, TraverseCommitInfo> commitHandler
    ) throws VcsException;

    default void traverse(VirtualFile root, StartNode start, BiPredicate<Traverse, TraverseCommitInfo> commitHandler)
        throws VcsException {
        traverse(root, start, TraverseType.DFS, commitHandler);
    }

    default void traverse(VirtualFile root, BiPredicate<Traverse, TraverseCommitInfo> commitHandler) throws VcsException {
        traverse(root, StartNode.Head.INSTANCE, TraverseType.DFS, commitHandler);
    }

    /**
     * Load commit hash.
     */
    Hash toHash(int id);

    /**
     * Load basic commit details like message, hash, commit time, author time, etc.
     * This method can be slow due to Git command execution, so it is better to use this method with commit batches.
     * <p>
     * Result commits order may be different from {@code ids} if {@code ids} contains commits from different roots.
     */
    List<VcsCommitMetadata> loadMetadata(List<Integer> ids) throws VcsException;

    /**
     * Load commits details with its changes.
     * If commit contains huge amount of changes, this method can be slow, so use it only if you need changes.
     * <p>
     * Also, this method can be slow due to Git command execution, so it is better to use this method with commit batches.
     * <p>
     * {@code fullDetailsHandler} calling order may be different from {@code ids} if {@code ids} contains commits from different roots.
     */
    void loadFullDetails(List<Integer> ids, GitCommitRequirements requirements, Consumer<GitCommit> fullDetailsHandler)
        throws VcsException;

    default void loadFullDetails(List<Integer> ids, Consumer<GitCommit> fullDetailsHandler) throws VcsException {
        loadFullDetails(ids, GitCommitRequirements.DEFAULT, fullDetailsHandler);
    }

    @Nullable
    VcsUser getCurrentUser(VirtualFile root);

    /**
     * Allows to request commit details loading. They will be loaded synchronously after {@link #traverse} execution.
     */
    interface Traverse {
        void loadMetadataLater(int id, Consumer<VcsCommitMetadata> onLoad);

        void loadFullDetailsLater(int id, GitCommitRequirements requirements, Consumer<GitCommit> onLoad);

        default void loadFullDetailsLater(int id, Consumer<GitCommit> onLoad) {
            loadFullDetailsLater(id, GitCommitRequirements.DEFAULT, onLoad);
        }
    }

    sealed interface StartNode permits StartNode.CommitHash, StartNode.Branch, StartNode.Head {
        record CommitHash(Hash hash) implements StartNode {
        }

        record Branch(String branchName) implements StartNode {
        }

        final class Head implements StartNode {
            public static final Head INSTANCE = new Head();

            private Head() {
            }
        }
    }

    enum TraverseType {
        DFS,
        BFS
    }

    record TraverseCommitInfo(int id, List<Integer> parents) {
    }

    static @Nullable GitHistoryTraverser create(Project project, Disposable parentDisposable) {
        VcsLogData logData = VcsProjectLog.getInstance(project).getDataManager();
        if (logData == null || !logData.getGraphData().isFull()) {
            return null;
        }
        return new GitHistoryTraverserImpl(project, logData, parentDisposable);
    }
}
