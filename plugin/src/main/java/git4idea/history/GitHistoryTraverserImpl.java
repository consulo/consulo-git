// Copyright 2000-2022 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.history;

import consulo.application.progress.ProgressManager;
import consulo.component.ProcessCanceledException;
import consulo.disposer.Disposable;
import consulo.disposer.Disposer;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.CommitId;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsLogData;
import consulo.versionControlSystem.log.VcsLogGraphData;
import consulo.versionControlSystem.log.VcsRef;
import consulo.versionControlSystem.log.VcsUser;
import consulo.versionControlSystem.log.graph.LinearGraphUtils;
import consulo.versionControlSystem.log.graph.LiteLinearGraph;
import consulo.versionControlSystem.log.graph.PermanentGraphInfo;
import consulo.versionControlSystem.log.graph.util.BfsWalk;
import consulo.versionControlSystem.log.graph.util.BitSetFlags;
import consulo.versionControlSystem.log.graph.util.DfsWalk;
import consulo.versionControlSystem.log.util.VcsLogUtil;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitCommit;
import git4idea.GitUtil;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

public class GitHistoryTraverserImpl implements GitHistoryTraverser, Disposable {
    private final Project myProject;
    private final VcsLogData myLogData;

    public GitHistoryTraverserImpl(Project project, VcsLogData logData, Disposable parentDisposable) {
        myProject = project;
        myLogData = logData;
        Disposer.register(parentDisposable, this);
    }

    @Override
    public Hash toHash(int id) {
        return Objects.requireNonNull(myLogData.getCommitId(id)).getHash();
    }

    @SuppressWarnings("unchecked")
    private void startSearch(
        Hash start,
        VirtualFile root,
        Walker walker,
        BiPredicate<Traverse, TraverseCommitInfo> commitHandler
    ) throws VcsException {
        VcsLogGraphData dataPack = myLogData.getGraphData();
        int hashIndex = myLogData.getCommitIndex(start, root);

        PermanentGraphInfo<Integer> permanentGraph = (PermanentGraphInfo<Integer>) dataPack.getPermanentGraph();

        int hashNodeId = permanentGraph.getPermanentCommitsInfo().getNodeId(hashIndex);
        if (hashNodeId == -1) {
            throw new IllegalArgumentException("Hash '" + start.asString() + "' doesn't exist in repository: " + root);
        }
        LiteLinearGraph graph = LinearGraphUtils.asLiteLinearGraph(permanentGraph.getLinearGraph());
        BitSetFlags visited = new BitSetFlags(graph.nodesCount());
        TraverseImpl traverse = new TraverseImpl(this);
        walker.walk(hashNodeId, graph, visited, it -> {
            ProgressManager.checkCanceled();
            if (Disposer.isDisposed(this)) {
                throw new ProcessCanceledException();
            }
            int commitId = permanentGraph.getPermanentCommitsInfo().getCommitId(it);
            List<Integer> parents = graph.getNodes(it, LiteLinearGraph.NodeFilter.DOWN);
            return commitHandler.test(traverse, new TraverseCommitInfo(commitId, parents));
        });
        traverse.loadDetails();
    }

    @Override
    public void traverse(
        VirtualFile root,
        StartNode start,
        TraverseType type,
        BiPredicate<Traverse, TraverseCommitInfo> commitHandler
    ) throws VcsException {
        Hash hash;
        if (start instanceof StartNode.CommitHash commitHash) {
            hash = commitHash.hash();
        }
        else if (start instanceof StartNode.Branch branch) {
            hash = findBranchHash(root, branch.branchName());
        }
        else {
            hash = findBranchHash(root, GitUtil.HEAD);
        }
        startSearch(
            hash,
            root,
            (hashNodeId, graph, visited, handler) -> {
                switch (type) {
                    case DFS -> new DfsWalk(List.of(hashNodeId), graph, visited).walk(true, handler);
                    case BFS -> new BfsWalk(hashNodeId, graph, visited).walk(handler);
                }
            },
            commitHandler
        );
    }

    private Hash findBranchHash(VirtualFile root, String branchName) {
        VcsRef branch = VcsLogUtil.findBranch(myLogData.getGraphData().getRefsModel(), root, branchName);
        if (branch == null) {
            throw new IllegalArgumentException("Branch '" + branchName + "' doesn't exist in the repository: " + root);
        }
        return branch.getCommitHash();
    }

    @Override
    public List<VcsCommitMetadata> loadMetadata(List<Integer> ids) throws VcsException {
        Map<VirtualFile, List<Integer>> byRoot = groupByRoot(ids);
        List<VcsCommitMetadata> result = new ArrayList<>();
        for (Map.Entry<VirtualFile, List<Integer>> entry : byRoot.entrySet()) {
            List<String> hashes = new ArrayList<>();
            for (int id : entry.getValue()) {
                hashes.add(toHash(id).asString());
            }
            result.addAll(GitLogUtil.collectMetadata(myProject, entry.getKey(), hashes));
        }
        return result;
    }

    @Override
    public void loadFullDetails(List<Integer> ids, GitCommitRequirements requirements, Consumer<GitCommit> fullDetailsHandler)
        throws VcsException {
        Map<VirtualFile, List<Integer>> byRoot = groupByRoot(ids);
        for (Map.Entry<VirtualFile, List<Integer>> entry : byRoot.entrySet()) {
            List<String> hashes = new ArrayList<>();
            for (int id : entry.getValue()) {
                hashes.add(toHash(id).asString());
            }
            GitLogUtil.readFullDetailsForHashes(myProject, entry.getKey(), hashes, requirements, fullDetailsHandler::accept);
        }
    }

    @Override
    public @Nullable VcsUser getCurrentUser(VirtualFile root) {
        return myLogData.getCurrentUser().get(root);
    }

    @Override
    public void dispose() {
    }

    private Map<VirtualFile, List<Integer>> groupByRoot(List<Integer> ids) {
        Map<VirtualFile, List<Integer>> result = new LinkedHashMap<>();
        for (int id : ids) {
            result.computeIfAbsent(getRoot(id), root -> new ArrayList<>()).add(id);
        }
        return result;
    }

    private VirtualFile getRoot(int id) {
        CommitId commitId = Objects.requireNonNull(myLogData.getCommitId(id));
        return commitId.getRoot();
    }

    @FunctionalInterface
    private interface Walker {
        void walk(int startId, LiteLinearGraph graph, BitSetFlags visited, IntPredicate handler);
    }

    private static class TraverseImpl implements Traverse {
        private final GitHistoryTraverser myTraverser;
        private final List<Request> myRequests = new ArrayList<>();

        TraverseImpl(GitHistoryTraverser traverser) {
            myTraverser = traverser;
        }

        @Override
        public void loadMetadataLater(int id, Consumer<VcsCommitMetadata> onLoad) {
            myRequests.add(new Request.LoadMetadata(id, onLoad));
        }

        @Override
        public void loadFullDetailsLater(int id, GitCommitRequirements requirements, Consumer<GitCommit> onLoad) {
            myRequests.add(new Request.LoadFullDetails(id, requirements, onLoad));
        }

        void loadDetails() throws VcsException {
            List<Request.LoadMetadata> metadataRequests = new ArrayList<>();
            List<Request.LoadFullDetails> fullDetailsRequests = new ArrayList<>();
            for (Request request : myRequests) {
                if (request instanceof Request.LoadMetadata loadMetadata) {
                    metadataRequests.add(loadMetadata);
                }
                else if (request instanceof Request.LoadFullDetails loadFullDetails) {
                    fullDetailsRequests.add(loadFullDetails);
                }
            }
            loadMetadata(metadataRequests);
            loadFullDetails(fullDetailsRequests);
        }

        private void loadMetadata(List<Request.LoadMetadata> loadMetadataRequests) throws VcsException {
            List<Integer> ids = new ArrayList<>();
            for (Request.LoadMetadata request : loadMetadataRequests) {
                ids.add(request.id());
            }
            Map<Hash, VcsCommitMetadata> commitsMetadata = new HashMap<>();
            for (VcsCommitMetadata metadata : myTraverser.loadMetadata(ids)) {
                commitsMetadata.put(metadata.getId(), metadata);
            }
            for (Request.LoadMetadata request : loadMetadataRequests) {
                Hash hash = myTraverser.toHash(request.id());
                VcsCommitMetadata details = commitsMetadata.get(hash);
                if (details == null) {
                    continue;
                }
                request.onLoad().accept(details);
            }
        }

        private void loadFullDetails(List<Request.LoadFullDetails> loadFullDetailsRequests) throws VcsException {
            Map<Hash, Map<GitCommitRequirements, List<Consumer<GitCommit>>>> handlers = new HashMap<>();
            for (Request.LoadFullDetails request : loadFullDetailsRequests) {
                Hash hash = myTraverser.toHash(request.id());
                Map<GitCommitRequirements, List<Consumer<GitCommit>>> requirementsToHandlers =
                    handlers.computeIfAbsent(hash, it -> new HashMap<>());
                requirementsToHandlers.computeIfAbsent(request.requirements(), it -> new ArrayList<>()).add(request.onLoad());
            }

            LinkedHashSet<GitCommitRequirements> requirementTypes = new LinkedHashSet<>();
            List<Integer> ids = new ArrayList<>();
            for (Request.LoadFullDetails request : loadFullDetailsRequests) {
                requirementTypes.add(request.requirements());
                ids.add(request.id());
            }
            for (GitCommitRequirements requirements : requirementTypes) {
                myTraverser.loadFullDetails(ids, requirements, details -> {
                    Map<GitCommitRequirements, List<Consumer<GitCommit>>> byRequirements = handlers.get(details.getId());
                    if (byRequirements == null) {
                        return;
                    }
                    List<Consumer<GitCommit>> onLoads = byRequirements.get(requirements);
                    if (onLoads == null) {
                        return;
                    }
                    for (Consumer<GitCommit> onLoad : onLoads) {
                        onLoad.accept(details);
                    }
                });
            }
        }

        private sealed interface Request permits Request.LoadMetadata, Request.LoadFullDetails {
            int id();

            record LoadMetadata(int id, Consumer<VcsCommitMetadata> onLoad) implements Request {
            }

            record LoadFullDetails(int id, GitCommitRequirements requirements, Consumer<GitCommit> onLoad) implements Request {
            }
        }
    }
}
