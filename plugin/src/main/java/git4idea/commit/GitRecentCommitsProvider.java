// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.commit;

import consulo.application.util.concurrent.SequentialTaskExecutor;
import consulo.disposer.Disposable;
import consulo.disposer.Disposer;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.distributed.commit.RecentCommitsProvider;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsLogFilter;
import consulo.versionControlSystem.log.VcsLogFilterCollection;
import consulo.versionControlSystem.log.VcsLogFilterObject;
import consulo.versionControlSystem.log.VcsLogRangeFilter;
import consulo.versionControlSystem.log.VcsUser;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitProtectedBranches;
import git4idea.GitUserRegistry;
import git4idea.GitUtil;
import git4idea.history.GitLogCommandParameters;
import git4idea.history.GitLogUtil;
import git4idea.log.GitLogProvider;
import git4idea.repo.GitRepoInfo;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import git4idea.repo.GitRepositoryStateChangeListener;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * A caching loader for recent commits in Git repositories
 */
public class GitRecentCommitsProvider implements RecentCommitsProvider, Disposable {
    private static final Logger LOG = Logger.getInstance(GitRecentCommitsProvider.class);
    private static final int MAX_REPOSITORIES = 10;

    public enum UserScope {
        CURRENT_USER,
        ALL_USERS,
    }

    private final Project myProject;
    private final int myLimit;
    private final UserScope myUserScope;
    private final boolean myStopAtFirstMergeCommit;
    private final boolean myUnpublishedOnly;
    private final boolean myPreload;

    private final ExecutorService myLimitedExecutor = SequentialTaskExecutor.createSequentialApplicationPoolExecutor("GitRecentCommitsProvider");

    private final Map<VirtualFile, CompletableFuture<List<VcsCommitMetadata>>> myCache =
        new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<VirtualFile, CompletableFuture<List<VcsCommitMetadata>>> eldest) {
                if (size() > MAX_REPOSITORIES) {
                    eldest.getValue().cancel(false);
                    return true;
                }
                return false;
            }
        };

    private volatile boolean myDisposed;

    /**
     * @param limit                  The maximum number of commits to retrieve per repository
     * @param userScope              Specifies whether to filter commits by the user
     * @param stopAtFirstMergeCommit If true, only return commits from HEAD until (but not including) the first merge commit
     * @param unpublishedOnly        If true, only return commits that haven't been pushed to a protected remote branch
     * @param preload                If true, preload cache entries for existing and changed/created repositories
     */
    public GitRecentCommitsProvider(
        Project project,
        Disposable parentDisposable,
        int limit,
        UserScope userScope,
        boolean stopAtFirstMergeCommit,
        boolean unpublishedOnly,
        boolean preload
    ) {
        myProject = project;
        myLimit = limit;
        myUserScope = userScope;
        myStopAtFirstMergeCommit = stopAtFirstMergeCommit;
        myUnpublishedOnly = unpublishedOnly;
        myPreload = preload;
        Disposer.register(parentDisposable, this);

        project.getMessageBus().connect(this).subscribe(GitRepositoryStateChangeListener.class, new GitRepositoryStateChangeListener() {
            @Override
            public void repositoryCreated(GitRepository repository, GitRepoInfo info) {
                if (myPreload) {
                    synchronized (myCache) {
                        if (myCache.size() < MAX_REPOSITORIES) {
                            put(repository.getRoot(), scheduleRefresh(repository.getRoot(), false));
                        }
                    }
                }
            }

            @Override
            public void repositoryChanged(GitRepository repository, GitRepoInfo previousInfo, GitRepoInfo info) {
                LOG.debug("Repository changed, handling cache entry for " + repository.getRoot());
                if (myPreload) {
                    put(repository.getRoot(), scheduleRefresh(repository.getRoot(), false));
                }
                else {
                    invalidate(repository.getRoot());
                }
            }
        });

        if (preload) {
            List<GitRepository> repositories = GitRepositoryManager.getInstance(project).getRepositories();
            for (GitRepository repository : repositories.subList(0, Math.min(MAX_REPOSITORIES, repositories.size()))) {
                put(repository.getRoot(), scheduleRefresh(repository.getRoot(), false));
            }
        }
    }

    @Override
    public CompletableFuture<List<VcsCommitMetadata>> getRecentCommits(VirtualFile root) {
        if (myDisposed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Provider's scope got cancelled"));
        }
        CompletableFuture<List<VcsCommitMetadata>> deferred;
        synchronized (myCache) {
            deferred = myCache.computeIfAbsent(root, r -> scheduleRefresh(r, true));
        }

        return deferred.handle((result, error) -> {
            if (error == null) {
                return CompletableFuture.completedFuture(result);
            }
            Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            if (cause instanceof CancellationException) {
                // refresh canceled by removal from the cache, retry
                return getRecentCommits(root);
            }
            synchronized (myCache) {
                myCache.remove(root, deferred);
            }
            return CompletableFuture.<List<VcsCommitMetadata>>failedFuture(cause);
        }).thenCompose(Function.identity());
    }

    private void put(VirtualFile root, CompletableFuture<List<VcsCommitMetadata>> deferred) {
        synchronized (myCache) {
            CompletableFuture<List<VcsCommitMetadata>> previous = myCache.put(root, deferred);
            if (previous != null && previous != deferred) {
                previous.cancel(false);
            }
        }
    }

    private void invalidate(VirtualFile root) {
        synchronized (myCache) {
            CompletableFuture<List<VcsCommitMetadata>> previous = myCache.remove(root);
            if (previous != null) {
                previous.cancel(false);
            }
        }
    }

    private CompletableFuture<List<VcsCommitMetadata>> scheduleRefresh(VirtualFile root, boolean immediate) {
        Executor executor = immediate ? myLimitedExecutor : CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS, myLimitedExecutor);
        return CompletableFuture.supplyAsync(() -> {
            try {
                return readRecentCommits(root);
            }
            catch (VcsException e) {
                throw new CompletionException(e);
            }
        }, executor);
    }

    private List<VcsCommitMetadata> readRecentCommits(VirtualFile root) throws VcsException {
        LOG.debug("Reading recent commits for " + root + " (limit: " + myLimit + ", userScope: " + myUserScope +
            ", stopAtFirstMergeCommit: " + myStopAtFirstMergeCommit + ", filterNotPublished: " + myUnpublishedOnly + ")");

        List<VcsCommitMetadata> commits = loadCommits(root);

        LOG.debug("Loaded " + commits.size() + " commits for " + root);

        return myUnpublishedOnly ? keepOnlyUnpublished(root, commits) : commits;
    }

    private List<VcsCommitMetadata> loadCommits(VirtualFile root) throws VcsException {
        VcsLogRangeFilter.RefRange range = myStopAtFirstMergeCommit ? findFromFirstMergeCommitRange(root) : null;

        VcsLogFilterCollection filters = VcsLogFilterObject.collection(
            VcsLogFilterObject.fromBranch(GitUtil.HEAD),
            getUserFilter(root)
        );

        GitLogCommandParameters parameters = GitLogProvider.getGitLogParameters(myProject, root, filters, range, myLimit);
        if (parameters == null) {
            return List.of();
        }

        long start = System.currentTimeMillis();
        List<VcsCommitMetadata> commits = GitLogUtil.collectMetadata(myProject, root, parameters).getCommits();
        long duration = System.currentTimeMillis() - start;

        LOG.debug("Git log completed for " + root + " in " + duration + "ms");

        return commits;
    }

    private @Nullable VcsLogFilter getUserFilter(VirtualFile root) {
        return switch (myUserScope) {
            case ALL_USERS -> null;
            case CURRENT_USER -> {
                VcsUser currentUser = GitUserRegistry.getInstance(myProject).getOrReadUser(root);
                yield currentUser == null ? null : VcsLogFilterObject.fromUser(currentUser);
            }
        };
    }

    private List<VcsCommitMetadata> keepOnlyUnpublished(VirtualFile root, List<VcsCommitMetadata> commits) throws VcsException {
        GitRepository repository = GitRepositoryManager.getInstance(myProject).getRepositoryForRootQuick(root);
        if (repository == null) {
            return commits;
        }

        // If a commit is published, then all its parents as well.
        // So we can find this published suffix using binary search.
        int low = 0;
        int high = commits.size();
        while (low < high) {
            int mid = (low + high) / 2;
            if (GitProtectedBranches.isCommitPublished(repository, commits.get(mid).getId())) {
                high = mid;
            }
            else {
                low = mid + 1;
            }
        }
        return new ArrayList<>(commits.subList(0, low));
    }

    private VcsLogRangeFilter.@Nullable RefRange findFromFirstMergeCommitRange(VirtualFile root) throws VcsException {
        VcsLogFilterCollection filters = VcsLogFilterObject.collection(
            VcsLogFilterObject.fromBranch(GitUtil.HEAD),
            VcsLogFilterObject.fromParentCount(2, null)
        );
        GitLogCommandParameters parameters = GitLogProvider.getGitLogParameters(myProject, root, filters, null, 1);
        if (parameters == null) {
            return null;
        }

        List<VcsCommitMetadata> commits = GitLogUtil.collectMetadata(myProject, root, parameters).getCommits();
        if (commits.isEmpty()) {
            return null;
        }
        String mergeCommitHash = commits.get(0).getId().asString();
        return new VcsLogRangeFilter.RefRange(mergeCommitHash, GitUtil.HEAD);
    }

    @Override
    public void dispose() {
        myDisposed = true;
        synchronized (myCache) {
            for (CompletableFuture<List<VcsCommitMetadata>> deferred : myCache.values()) {
                deferred.cancel(false);
            }
            myCache.clear();
        }
    }
}
