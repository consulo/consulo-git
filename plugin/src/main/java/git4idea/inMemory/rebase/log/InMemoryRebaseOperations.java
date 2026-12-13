// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase.log;

import consulo.logging.Logger;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.util.VcsUtil;
import git4idea.inMemory.GitObjectRepository;
import git4idea.inMemory.rebase.GitInMemoryInteractiveRebaseProcess;
import git4idea.inMemory.rebase.InMemoryRebaseOrigin;
import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.interactive.GitRebaseTodoModel;
import git4idea.rebase.interactive.GitRebaseTodoModelConverter;
import git4idea.rebase.log.GitCommitEditingEditorHandler;
import git4idea.rebase.log.GitCommitEditingOperationResult;
import git4idea.rebase.log.GitInteractiveRebaseEntriesProvider;
import git4idea.repo.GitRepository;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

public final class InMemoryRebaseOperations {
    private static final Logger LOG = Logger.getInstance(InMemoryRebaseOperations.class);

    private InMemoryRebaseOperations() {
    }

    public static GitCommitEditingOperationResult squash(
        GitRepository repository,
        List<? extends VcsCommitMetadata> commitsToSquash,
        String newMessage,
        RebaseEntriesSource entriesSource,
        InMemoryRebaseOrigin origin
    ) {
        return executeInMemoryCommitModification(repository, commitsToSquash, entriesSource, origin, (model, toSquashIndices) -> {
            GitRebaseTodoModel.Element.UniteRoot<? extends GitRebaseEntry> uniteRoot = model.unite(toSquashIndices);
            model.reword(uniteRoot.getIndex(), newMessage);
        });
    }

    public static GitCommitEditingOperationResult squash(
        GitRepository repository,
        List<? extends VcsCommitMetadata> commitsToSquash,
        String newMessage,
        RebaseEntriesSource entriesSource
    ) {
        return squash(repository, commitsToSquash, newMessage, entriesSource, InMemoryRebaseOrigin.SQUASH);
    }

    public static GitCommitEditingOperationResult drop(
        GitRepository repository,
        List<? extends VcsCommitMetadata> commitsToDrop,
        RebaseEntriesSource entriesSource,
        InMemoryRebaseOrigin origin
    ) {
        return executeInMemoryCommitModification(repository, commitsToDrop, entriesSource, origin, GitRebaseTodoModel::drop);
    }

    public static GitCommitEditingOperationResult drop(
        GitRepository repository,
        List<? extends VcsCommitMetadata> commitsToDrop,
        RebaseEntriesSource entriesSource
    ) {
        return drop(repository, commitsToDrop, entriesSource, InMemoryRebaseOrigin.DROP);
    }

    private static GitCommitEditingOperationResult executeInMemoryCommitModification(
        GitRepository repository,
        List<? extends VcsCommitMetadata> commits,
        RebaseEntriesSource entriesSource,
        InMemoryRebaseOrigin origin,
        BiConsumer<GitRebaseTodoModel<? extends GitRebaseEntry>, List<Integer>> modelModifier
    ) {
        List<? extends GitRebaseEntry> generatedEntries;
        if (entriesSource instanceof RebaseEntriesSource.Entries entries) {
            generatedEntries = entries.entries();
        }
        else {
            RebaseEntriesSource.LogData logData = (RebaseEntriesSource.LogData) entriesSource;
            generatedEntries = VcsUtil.awaitWithCheckCanceled(
                GitInteractiveRebaseEntriesProvider.getInstance(repository.getProject())
                    .tryGetEntriesForCommitEditing(repository, commits.get(commits.size() - 1), logData.logData(), null)
            );
        }
        if (generatedEntries == null) {
            return GitCommitEditingOperationResult.Incomplete.Unspecified.INSTANCE;
        }

        GitRebaseTodoModel<? extends GitRebaseEntry> model = GitRebaseTodoModelConverter.convertToModel(generatedEntries);
        Set<String> commitHashes = new HashSet<>();
        for (VcsCommitMetadata commit : commits) {
            commitHashes.add(commit.getId().asString());
        }
        List<Integer> targetIndices = GitCommitEditingEditorHandler.indicesByPredicate(
            model.getElements(),
            element -> commitHashes.contains(element.getEntry().getCommit())
        );

        if (targetIndices.size() != commits.size()) {
            LOG.warn("Couldn't find all commits in the model");
            return GitCommitEditingOperationResult.Incomplete.Unspecified.INSTANCE;
        }

        modelModifier.accept(model, targetIndices);

        GitObjectRepository objectRepo = new GitObjectRepository(repository);
        return GitInMemoryInteractiveRebaseProcess.performInMemoryRebase(objectRepo, generatedEntries, model, origin, false);
    }
}
