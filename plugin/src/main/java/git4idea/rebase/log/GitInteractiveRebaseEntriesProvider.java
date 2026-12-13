// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase.log;

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.application.progress.ProgressBuilderFactory;
import consulo.disposer.Disposable;
import consulo.disposer.Disposer;
import consulo.git.localize.GitLocalize;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.util.concurrent.coroutine.Coroutine;
import consulo.util.concurrent.coroutine.step.CodeExecution;
import consulo.util.concurrent.coroutine.step.CompletableFutureStep;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.VcsLogData;
import consulo.versionControlSystem.log.VcsProjectLog;
import consulo.versionControlSystem.log.VcsShortCommitDetails;
import consulo.versionControlSystem.log.base.HashImpl;
import git4idea.config.GitConfigUtil;
import git4idea.history.GitHistoryTraverser;
import git4idea.history.GitHistoryTraverserImpl;
import git4idea.rebase.GitSquashedCommitsMessage;
import git4idea.repo.GitRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

@Singleton
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
public class GitInteractiveRebaseEntriesProvider {
    private static final Logger LOG = Logger.getInstance(GitInteractiveRebaseEntriesProvider.class);

    private final Project myProject;
    private final ProgressBuilderFactory myProgressBuilderFactory;

    @Inject
    public GitInteractiveRebaseEntriesProvider(Project project, ProgressBuilderFactory progressBuilderFactory) {
        myProject = project;
        myProgressBuilderFactory = progressBuilderFactory;
    }

    public static GitInteractiveRebaseEntriesProvider getInstance(Project project) {
        return project.getInstance(GitInteractiveRebaseEntriesProvider.class);
    }

    /**
     * Generate rebase entries using log for the dialog
     * Fails when we can't build them identical to git, i.e.,
     * we have fixup! commits that should be rearranged or there should be an update-ref entry
     */
    public CompletableFuture<@Nullable List<GitRebaseEntryGeneratedUsingLog>> tryGetEntriesForDialog(
        GitRepository repository,
        VcsCommitMetadata commit,
        @Nullable VcsLogData logData
    ) {
        return tryGetEntries(repository, logData, actualLogData -> getEntriesForDialog(repository, commit, actualLogData));
    }

    /**
     * @param head the tip commit to collect entries down to {@code commit} from; defaults to the repository HEAD.
     *             Callers that append their own newest entry (e.g. amend-to-specific-commit) pass the parent of that entry.
     */
    public CompletableFuture<@Nullable List<GitRebaseEntryGeneratedUsingLog>> tryGetEntriesForCommitEditing(
        GitRepository repository,
        VcsCommitMetadata commit,
        @Nullable VcsLogData logData,
        @Nullable Hash head
    ) {
        return tryGetEntries(repository, logData, actualLogData -> getEntriesForCommitEditing(repository, commit, actualLogData, head));
    }

    private CompletableFuture<@Nullable List<GitRebaseEntryGeneratedUsingLog>> tryGetEntries(
        GitRepository repository,
        @Nullable VcsLogData logData,
        Function<VcsLogData, GetEntriesUsingLogResult> entriesProvider
    ) {
        return myProgressBuilderFactory.newProgressBuilder(repository.getProject(), GitLocalize.rebaseProgressIndicatorPreparingTitle())
            .execute(myProject.getUIAccess(), () -> Coroutine
                .first(CompletableFutureStep.<Object, @Nullable VcsLogData>await(input -> logData != null
                    ? CompletableFuture.completedFuture(logData)
                    : VcsProjectLog.getInstance(repository.getProject()).awaitLogIsReady()))
                .then(CodeExecution.<@Nullable VcsLogData, @Nullable List<GitRebaseEntryGeneratedUsingLog>>apply(actualLogData -> {
                    if (actualLogData == null) {
                        LOG.warn("Couldn't use log for rebasing - log not available");
                        return null;
                    }

                    GetEntriesUsingLogResult result = entriesProvider.apply(actualLogData);
                    if (result instanceof GetEntriesUsingLogResult.Success success) {
                        return success.entries();
                    }
                    GetEntriesUsingLogResult.Failure failure = (GetEntriesUsingLogResult.Failure) result;
                    LOG.warn("Couldn't use log for rebasing: " + failure.reason());
                    return null;
                })));
    }

    public GetEntriesUsingLogResult getEntriesForDialog(GitRepository repository, VcsCommitMetadata commit, VcsLogData logData) {
        GetEntriesUsingLogResult result = getEntriesForCommitEditing(repository, commit, logData, null);

        if (result instanceof GetEntriesUsingLogResult.Success success) {
            for (GitRebaseEntryGeneratedUsingLog entry : success.entries()) {
                if (GitSquashedCommitsMessage.isAutosquashCommitMessage(entry.getCommitDetails().getSubject())) {
                    return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.FIXUP_SQUASH);
                }
            }
            if (GitConfigUtil.isRebaseUpdateRefsEnabledCached(repository.getProject(), repository.getRoot())) {
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.UPDATE_REFS);
            }
        }
        return result;
    }

    private GetEntriesUsingLogResult getEntriesForCommitEditing(
        GitRepository repository,
        VcsShortCommitDetails commit,
        VcsLogData logData,
        @Nullable Hash head
    ) {
        // Start the walk from a concrete tip commit (the repository HEAD by default) instead of the log's HEAD ref.
        // If that commit is not in the current data pack yet - e.g. a commit was just made and the log refresh hasn't
        // finished - the traversal fails fast (the hash is absent from the graph, caught below), so we fall back to
        // Git-native generation instead of silently walking from a stale HEAD and dropping recent commits.
        Hash startHash = head;
        if (startHash == null) {
            String currentRevision = repository.getCurrentRevision();
            if (currentRevision == null) {
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.LOG_NOT_UP_TO_DATE);
            }
            startHash = HashImpl.build(currentRevision);
        }
        GitHistoryTraverser.StartNode startNode = new GitHistoryTraverser.StartNode.CommitHash(startHash);

        Disposable disposable = Disposable.newDisposable();
        try {
            GitHistoryTraverser traverser = new GitHistoryTraverserImpl(repository.getProject(), logData, disposable);
            List<VcsCommitMetadata> details = new ArrayList<>();
            try {
                traverser.traverse(repository.getRoot(), startNode, (traverse, info) -> {
                    traverse.loadMetadataLater(info.id(), details::add);

                    Hash hash = traverser.toHash(info.id());
                    // stop when we reach merge commit or target commit
                    return info.parents().size() <= 1 && !hash.equals(commit.getId());
                });
            }
            catch (IllegalArgumentException e) {
                // The repository HEAD is not present in the current data pack yet, i.e. the log is behind the repository.
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.LOG_NOT_UP_TO_DATE);
            }
            catch (VcsException e) {
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.UNRESOLVED_HASH);
            }

            VcsCommitMetadata last = details.get(details.size() - 1);
            if (last.getParents().size() > 1) {
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.MERGE);
            }

            if (!last.getId().equals(commit.getId())) {
                return new GetEntriesUsingLogResult.Failure(GetEntriesUsingLogResult.FailureReason.UNEXPECTED_HASH);
            }

            List<GitRebaseEntryGeneratedUsingLog> entries = new ArrayList<>();
            for (VcsCommitMetadata detail : details) {
                entries.add(new GitRebaseEntryGeneratedUsingLog(detail));
            }
            Collections.reverse(entries);
            return new GetEntriesUsingLogResult.Success(entries);
        }
        finally {
            Disposer.dispose(disposable);
        }
    }
}
