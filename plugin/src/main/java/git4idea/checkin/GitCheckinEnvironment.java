/*
 * Copyright 2000-2016 JetBrains s.r.o.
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

import consulo.virtualFileSystem.util.LoadTextUtil;
import consulo.versionControlSystem.util.VcsUtil;
import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.application.Application;
import consulo.component.ProcessCanceledException;
import consulo.diff.localize.DiffLocalize;
import consulo.diff.util.Side;
import consulo.disposer.Disposable;
import consulo.document.FileDocumentManager;
import consulo.git.localize.GitLocalize;
import consulo.language.editor.ui.EditorBox;
import consulo.language.editor.ui.EditorBoxBuilderFactory;
import consulo.language.editor.ui.textCompletion.DefaultTextCompletionValueDescriptor;
import consulo.language.editor.ui.textCompletion.TextCompletionProvider;
import consulo.language.editor.ui.textCompletion.ValuesCompletionProvider;
import consulo.localize.LocalizeValue;
import consulo.project.Project;
import consulo.ui.CheckBox;
import consulo.ui.Component;
import consulo.ui.Label;
import consulo.ui.UIAccess;
import consulo.ui.annotation.RequiredUIAccess;
import consulo.ui.layout.DockLayout;
import consulo.ui.layout.VerticalLayout;
import consulo.util.collection.ArrayUtil;
import consulo.util.collection.MultiMap;
import consulo.util.lang.Couple;
import consulo.util.lang.Pair;
import consulo.util.lang.StringUtil;
import consulo.util.lang.function.ThrowableConsumer;
import consulo.versionControlSystem.FilePath;
import consulo.versionControlSystem.IssueNavigationConfiguration;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.change.*;
import consulo.versionControlSystem.checkin.CheckinChangeListSpecificComponent;
import consulo.versionControlSystem.checkin.CheckinEnvironment;
import consulo.versionControlSystem.checkin.CheckinProjectPanel;
import consulo.versionControlSystem.commit.AmendCommitAware;
import consulo.versionControlSystem.commit.AmendCommitHandler;
import consulo.versionControlSystem.commit.AmendCommitModeListener;
import consulo.versionControlSystem.commit.CommitToAmend;
import consulo.versionControlSystem.commit.EditedCommitDetails;
import consulo.versionControlSystem.commit.ToggleAmendCommitOption;
import consulo.versionControlSystem.distributed.DistributedVersionControlHelper;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.history.VcsRevisionNumber;
import consulo.versionControlSystem.lineStatus.LineStatusTrackerManagerI;
import consulo.versionControlSystem.lineStatus.PartialChangesUtil;
import consulo.versionControlSystem.lineStatus.PartialCommitHelper;
import consulo.versionControlSystem.lineStatus.PartialLocalLineStatusTracker;
import consulo.versionControlSystem.log.ChangeListData;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsFullCommitDetails;
import consulo.versionControlSystem.log.VcsProjectLog;
import consulo.versionControlSystem.log.VcsUser;
import consulo.versionControlSystem.log.VcsUserRegistry;
import consulo.versionControlSystem.log.base.HashImpl;
import consulo.versionControlSystem.log.util.VcsUserUtil;
import consulo.versionControlSystem.root.VcsRoot;
import consulo.versionControlSystem.ui.RefreshableOnComponent;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitUserRegistry;
import git4idea.GitUtil;
import git4idea.GitVcs;
import git4idea.branch.GitBranchUtil;
import git4idea.checkin.GitCheckinExplicitMovementProvider.Movement;
import git4idea.config.GitConfigUtil;
import git4idea.config.GitVcsSettings;
import git4idea.index.GitIndexUtil;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import git4idea.repo.GitSubmodule;
import git4idea.util.GitFileUtils;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import jakarta.annotation.Nonnull;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static consulo.util.collection.ContainerUtil.*;
import static git4idea.GitUtil.getRepositoryManager;
import static java.util.Arrays.asList;

@Singleton
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
public class GitCheckinEnvironment implements CheckinEnvironment, AmendCommitAware {
    private static final Logger LOG = LoggerFactory.getLogger(GitCheckinEnvironment.class);
    private static final String GIT_COMMIT_MSG_FILE_PREFIX = "git-commit-msg-"; // the file name prefix for commit message file
    private static final String GIT_COMMIT_MSG_FILE_EXT = ".txt"; // the file extension for commit message file

    @Nonnull
    private final Project myProject;
    public static final SimpleDateFormat COMMIT_DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
    @Nonnull
    private final VcsDirtyScopeManager myDirtyScopeManager;
    private final GitVcsSettings mySettings;

    private String myNextCommitAuthor = null; // The author for the next commit
    private CommitToAmend myNextCommitToAmend = CommitToAmend.None.INSTANCE;
    private Date myNextCommitAuthorDate;
    private boolean myNextCommitSignOff;
    private boolean myNextCommitRenamesSeparately;

    @Inject
    public GitCheckinEnvironment(
        @Nonnull Project project,
        @Nonnull VcsDirtyScopeManager dirtyScopeManager,
        GitVcsSettings settings
    ) {
        myProject = project;
        myDirtyScopeManager = dirtyScopeManager;
        mySettings = settings;
    }

    @Override
    public boolean keepChangeListAfterCommit(ChangeList changeList) {
        return false;
    }

    @Override
    public boolean isRefreshAfterCommitNeeded() {
        return true;
    }

    @Override
    @RequiredUIAccess
    public @Nullable RefreshableOnComponent createAdditionalOptionsPanel(
        CheckinProjectPanel panel,
        BiConsumer<Object, Object> additionalDataConsumer
    ) {
        return new GitCheckinOptions(myProject, panel, ToggleAmendCommitOption.isAmendCommitOptionSupported(panel, this));
    }

    @Override
    public @Nullable String getDefaultMessageFor(FilePath[] filesToCheckin) {
        Set<String> messages = new LinkedHashSet<>();
        GitRepositoryManager manager = getRepositoryManager(myProject);
        for (VirtualFile root : GitUtil.gitRoots(asList(filesToCheckin))) {
            GitRepository repository = manager.getRepositoryForRootQuick(root);
            if (repository == null) { // unregistered nested submodule found by GitUtil.getGitRoot
                LOG.warn("Unregistered repository: {}", root);
                continue;
            }
            Path mergeMsg = repository.getRepositoryFiles().getMergeMessageFile();
            Path squashMsg = repository.getRepositoryFiles().getSquashMessageFile();
            try {
                if (!Files.exists(mergeMsg) && !Files.exists(squashMsg)) {
                    continue;
                }
                String encoding = GitConfigUtil.getCommitEncoding(myProject, root);
                if (Files.exists(mergeMsg)) {
                    messages.add(loadMessage(mergeMsg, encoding));
                }
                else {
                    messages.add(loadMessage(squashMsg, encoding));
                }
            }
            catch (IOException e) {
                LOG.debug("Unable to load merge message", e);
            }
        }
        return DvcsUtil.joinMessagesOrNull(messages);
    }

    private static String loadMessage(@Nonnull Path messageFile, @Nonnull String encoding) throws IOException {
        Charset charset = Charset.forName(encoding);
        return Files.readString(messageFile, charset);
    }

    @Override
    public String getHelpId() {
        return null;
    }

    private @Nullable Set<VirtualFile> findFreshUnhostedRoots(Collection<VirtualFile> roots) {
        Set<VirtualFile> freshRoots = new HashSet<>();
        for (VirtualFile root : roots) {
            GitRepository repository = GitRepositoryManager.getInstance(myProject).getRepositoryForRootQuick(root);
            if (repository != null && repository.isFresh() && repository.getRemotes().isEmpty()) {
                freshRoots.add(root);
            }
        }
        return freshRoots.isEmpty() ? null : freshRoots;
    }

    @Override
    public LocalizeValue getCheckinOperationName() {
        return GitLocalize.commitActionName();
    }

    @Override
    public boolean isAmendCommitSupported() {
        return getAmendService().isAmendCommitSupported();
    }

    @Override
    public boolean isAmendSpecificCommitSupported() {
        return getAmendService().isAmendSpecificCommitSupported();
    }

    @Override
    public CompletableFuture<List<CommitToAmend.Resolved>> getAmendSpecificCommitTargets(VirtualFile root) {
        return getAmendService().getAmendSpecificCommitTargets(root);
    }

    @Override
    public String getLastCommitMessage(VirtualFile root) throws VcsException {
        return getAmendService().getLastCommitMessage(root);
    }

    @Override
    public CompletableFuture<EditedCommitDetails> getAmendCommitDetails(VirtualFile root, CommitToAmend commitToAmend) {
        return getAmendService().getAmendCommitDetails(root, commitToAmend);
    }

    private GitAmendCommitService getAmendService() {
        return myProject.getInstance(GitAmendCommitService.class);
    }

    @Override
    public List<VcsException> commit(
        List<Change> changes,
        String message,
        CommitContext commitContext,
        Set<String> feedback
    ) {
        myNextCommitToAmend = commitContext.getCommitToAmend();

        List<VcsException> exceptions = new ArrayList<>();
        Map<GitRepository, Collection<Change>> sortedChanges = sortChangesByGitRoot(myProject, changes, exceptions);
        Collection<VcsRoot> commitWithoutChangesRoots = commitContext.getCommitWithoutChangesRoots();
        if (sortedChanges.isEmpty() && commitWithoutChangesRoots.isEmpty()) {
            LOG.error("Trying to commit an empty list of changes: {}", changes);
        }
        commitContext.setFreshUnhostedRoots(findFreshUnhostedRoots(map(sortedChanges.keySet(), GitRepository::getRoot)));
        GitCommitOptions.setCommitRenamesSeparately(commitContext, myNextCommitRenamesSeparately);

        GitCommitOptions commitOptions = createCommitOptions();

        List<GitRepository> repositories = collectRepositories(sortedChanges.keySet(), commitWithoutChangesRoots);

        runCommitPossiblyFreezingLog(commitOptions, repositories, sortedChanges, commitContext, message, exceptions);
        return exceptions;
    }

    private void runCommitPossiblyFreezingLog(
        GitCommitOptions commitOptions,
        List<GitRepository> repositories,
        Map<GitRepository, Collection<Change>> sortedChanges,
        CommitContext commitContext,
        String commitMessage,
        List<VcsException> exceptions
    ) {
        Runnable commitAction = () -> doCommit(repositories, sortedChanges, commitContext, commitMessage, commitOptions, exceptions);

        boolean needsLogFreeze = commitOptions.commitToAmend() instanceof CommitToAmend.Specific;
        if (!needsLogFreeze) {
            commitAction.run();
            return;
        }

        if (repositories.size() != 1) {
            throw new IllegalStateException("Freezing log is supported only for single repository commits");
        }
        GitRepository repository = repositories.get(0);
        VcsProjectLog.getInstance(repository.getProject()).<Object, RuntimeException>runWithFreezing(() -> {
            commitAction.run();
            return null;
        });
    }

    private void doCommit(
        List<GitRepository> repositories,
        Map<GitRepository, Collection<Change>> sortedChanges,
        CommitContext commitContext,
        String commitMessage,
        GitCommitOptions commitOptions,
        List<VcsException> exceptions
    ) {
        for (GitRepository repository : repositories) {
            Collection<Change> rootChanges = sortedChanges.getOrDefault(repository, List.of());
            Collection<CommitChange> toCommit = collectChangesToCommit(rootChanges);

            if (GitCommitOptions.isCommitRenamesSeparately(commitContext)) {
                Pair<Collection<CommitChange>, List<VcsException>> explicitResult =
                    commitExplicitRenames(repository, toCommit, commitMessage, commitOptions);
                toCommit = explicitResult.getFirst();
                List<VcsException> moveExceptions = explicitResult.getSecond();

                if (!moveExceptions.isEmpty()) {
                    exceptions.addAll(moveExceptions);
                    continue;
                }
            }

            exceptions.addAll(commitRepository(repository, toCommit, commitMessage, commitOptions));
        }

        if (exceptions.isEmpty()) {
            if (GitCommitAndPushExecutor.isPushAfterCommit(commitContext)) {
                List<GitRepository> preselectedRepositories = new ArrayList<>(repositories);
                Application application = myProject.getApplication();
                myProject.getUIAccess().giveLater(
                    () -> {
                        DistributedVersionControlHelper helper = application.getInstance(DistributedVersionControlHelper.class);

                        helper.showPushDialog(myProject, preselectedRepositories, GitBranchUtil.getCurrentRepository(myProject));
                    },
                    application.getDefaultModalityState()
                );
            }
        }
    }

    private List<GitRepository> collectRepositories(Collection<GitRepository> changesRepositories, Collection<VcsRoot> noChangesRoots) {
        GitRepositoryManager repositoryManager = getRepositoryManager(myProject);
        GitVcs vcs = GitVcs.getInstance(myProject);
        List<VirtualFile> noChangesPaths = new ArrayList<>();
        for (VcsRoot root : noChangesRoots) {
            if (Objects.equals(root.getVcs(), vcs)) {
                noChangesPaths.add(root.getPath());
            }
        }
        Collection<GitRepository> noChangesRepositories = GitUtil.getRepositoriesFromRoots(repositoryManager, noChangesPaths);

        Set<GitRepository> repositories = new LinkedHashSet<>(changesRepositories);
        repositories.addAll(noChangesRepositories);
        return repositoryManager.sortByDependency(repositories);
    }

    private GitCommitOptions createCommitOptions() {
        return new GitCommitOptions(myNextCommitToAmend, myNextCommitSignOff, false, myNextCommitAuthor, myNextCommitAuthorDate, false);
    }

    @Override
    public List<VcsException> scheduleMissingFileForDeletion(List<FilePath> files) {
        List<VcsException> rc = new ArrayList<>();
        Map<VirtualFile, List<FilePath>> sortedFiles;
        try {
            sortedFiles = GitUtil.sortFilePathsByGitRoot(files);
        }
        catch (VcsException e) {
            rc.add(e);
            return rc;
        }
        for (Map.Entry<VirtualFile, List<FilePath>> e : sortedFiles.entrySet()) {
            try {
                VirtualFile root = e.getKey();
                GitFileUtils.delete(myProject, root, e.getValue());
                markRootDirty(root);
            }
            catch (VcsException ex) {
                rc.add(ex);
            }
        }
        return rc;
    }

    @Override
    public List<VcsException> scheduleUnversionedFilesForAddition(List<VirtualFile> files) {
        List<VcsException> rc = new ArrayList<>();
        Map<VirtualFile, List<VirtualFile>> sortedFiles;
        try {
            sortedFiles = GitUtil.sortFilesByGitRoot(files);
        }
        catch (VcsException e) {
            rc.add(e);
            return rc;
        }
        for (Map.Entry<VirtualFile, List<VirtualFile>> e : sortedFiles.entrySet()) {
            try {
                VirtualFile root = e.getKey();
                GitFileUtils.addFiles(myProject, root, e.getValue());
                markRootDirty(root);
            }
            catch (VcsException ex) {
                rc.add(ex);
            }
        }
        return rc;
    }

    private void markRootDirty(VirtualFile root) {
        // Note that the root is invalidated because changes are detected per-root anyway.
        // Otherwise it is not possible to detect moves.
        myDirtyScopeManager.dirDirtyRecursively(root);
    }

    public void reset() {
        myNextCommitToAmend = CommitToAmend.None.INSTANCE;
        myNextCommitAuthor = null;
        myNextCommitAuthorDate = null;
    }

    private static List<VcsException> commitRepository(
        GitRepository repository,
        Collection<CommitChange> changes,
        String message,
        GitCommitOptions commitOptions
    ) {
        List<VcsException> exceptions = new ArrayList<>();
        Project project = repository.getProject();

        try {
            // Stage partial changes
            Pair<List<PartialCommitHelper>, List<CommitChange>> partialResult = addPartialChangesToIndex(repository, changes);
            List<PartialCommitHelper> partialCommitHelpers = partialResult.getFirst();
            Set<CommitChange> changedWithIndex = new HashSet<>(partialResult.getSecond());

            // Stage case-only renames
            List<CommitChange> caseOnlyRenameChanges = addCaseOnlyRenamesToIndex(repository, changes, changedWithIndex, exceptions);
            if (!exceptions.isEmpty()) {
                return exceptions;
            }
            changedWithIndex.addAll(caseOnlyRenameChanges);

            exceptions.addAll(commitUsingIndex(project, repository, changes, changedWithIndex, message, commitOptions));
            if (!exceptions.isEmpty()) {
                return exceptions;
            }

            applyPartialChanges(project, partialCommitHelpers);

            repository.update();
            if (GitSubmodule.isSubmodule(repository)) {
                VirtualFile parent = repository.getRoot().getParent();
                if (parent != null) {
                    VcsDirtyScopeManager.getInstance(project).dirDirtyRecursively(parent);
                }
            }
        }
        catch (VcsException e) {
            exceptions.add(e);
        }
        return exceptions;
    }

    public static List<VcsException> commitUsingIndex(
        Project project,
        GitRepository repository,
        Collection<? extends ChangedPath> rootChanges,
        Set<? extends ChangedPath> changedWithIndex,
        String message,
        GitCommitOptions commitOptions
    ) {
        return stageAndCommit(project, repository, rootChanges, changedWithIndex, commitOptions,
            committer -> committer.commitStaged(message));
    }

    private static List<VcsException> stageAndCommit(
        Project project,
        GitRepository repository,
        Collection<? extends ChangedPath> rootChanges,
        Set<? extends ChangedPath> changedWithIndex,
        GitCommitOptions commitOptions,
        ThrowableConsumer<GitRepositoryCommitter, VcsException> commitStaged
    ) {
        List<VcsException> exceptions = new ArrayList<>();
        try {
            Set<FilePath> toCommitAdded = new HashSet<>();
            Set<FilePath> toCommitRemoved = new HashSet<>();
            for (ChangedPath change : rootChanges) {
                addIfNotNull(toCommitAdded, change.getAfterPath());
                addIfNotNull(toCommitRemoved, change.getBeforePath());
            }

            // Save and reset what is staged besides our changes
            GitStagingAreaStateManager stagingAreaManager = GitStagingAreaStateManager.create(repository);
            stagingAreaManager.prepareStagingArea(toCommitAdded, toCommitRemoved);

            try (stagingAreaManager) {
                List<FilePath> alreadyHandledPaths = getPaths(changedWithIndex);
                // Stage what else is needed to commit
                Set<FilePath> toAdd = new HashSet<>(toCommitAdded);
                toAdd.removeAll(alreadyHandledPaths);

                Set<FilePath> toRemove = new HashSet<>(toCommitRemoved);
                toRemove.removeAll(toAdd);
                toRemove.removeAll(alreadyHandledPaths);

                LOG.debug(String.format("Updating index: added: %s, removed: %s", toAdd, toRemove));
                GitFileUtils.stageForCommit(project, repository.getRoot(), toAdd, toRemove, exceptions);
                if (!exceptions.isEmpty()) {
                    return exceptions;
                }

                // Commit the staging area
                LOG.debug("Performing commit...");
                GitRepositoryCommitter committer = new GitRepositoryCommitter(repository, commitOptions);
                commitStaged.consume(committer);
            }
        }
        catch (VcsException e) {
            exceptions.add(e);
        }
        return exceptions;
    }

    private static Pair<List<PartialCommitHelper>, List<CommitChange>> addPartialChangesToIndex(
        GitRepository repository,
        Collection<CommitChange> changes
    ) throws VcsException {
        Project project = repository.getProject();

        if (!exists(changes, it -> it.getChangelistIds() != null)) {
            return Pair.create(List.of(), List.of());
        }

        Pair<List<PartialCommitHelper>, List<CommitChange>> computed =
            GitCheckinEnvironment.<Pair<List<PartialCommitHelper>, List<CommitChange>>>computeAfterLSTManagerUpdate(project, () -> {
                List<PartialCommitHelper> helpers = new ArrayList<>();
                List<CommitChange> partialChanges = new ArrayList<>();

                for (CommitChange change : changes) {
                    List<String> changelistIds = change.getChangelistIds();
                    VirtualFile virtualFile = change.getVirtualFile();
                    if (changelistIds != null && virtualFile != null &&
                        change.getBeforePath() != null && change.getAfterPath() != null) {
                        PartialLocalLineStatusTracker tracker = PartialChangesUtil.getPartialTracker(project, virtualFile);
                        if (tracker != null && tracker.hasPartialChangesToCommit()) {
                            if (!tracker.isOperational()) {
                                LOG.warn("Tracker is not operational for " + virtualFile.getPresentableUrl());
                                return null; // commit failure
                            }

                            helpers.add(tracker.handlePartialCommit(Side.LEFT, changelistIds, true));
                            partialChanges.add(change);
                        }
                    }
                }
                return Pair.create(helpers, partialChanges);
            });
        if (computed == null) {
            throw new VcsException(GitLocalize.errorCommitCantCollectPartialChanges());
        }

        List<PartialCommitHelper> helpers = computed.getFirst();
        List<CommitChange> partialChanges = computed.getSecond();

        List<FilePath> pathsToDelete = new ArrayList<>();
        for (CommitChange change : partialChanges) {
            if (change.isMove()) {
                pathsToDelete.add(Objects.requireNonNull(change.getBeforePath()));
            }
        }
        LOG.debug(String.format("Updating index for partial changes: removing: %s", pathsToDelete));
        GitFileUtils.delete(project, repository.getRoot(), pathsToDelete, "--ignore-unmatch");

        LOG.debug(String.format("Updating index for partial changes: changes: %s", partialChanges));
        for (int i = 0; i < partialChanges.size(); i++) {
            CommitChange change = partialChanges.get(i);

            FilePath path = Objects.requireNonNull(change.getAfterPath());
            PartialCommitHelper helper = helpers.get(i);
            VirtualFile file = change.getVirtualFile();
            if (file == null) {
                throw new VcsException(DiffLocalize.cannotFileFileError(path.getPresentableUrl()));
            }

            GitIndexUtil.StagedFile stagedFile = getStagedFile(repository, change);
            boolean isExecutable = stagedFile != null && stagedFile.isExecutable();

            byte[] fileContent = convertDocumentContentToBytesWithBOM(repository, helper.getContent(), file);

            GitIndexUtil.write(repository, path, fileContent, isExecutable);
        }

        return Pair.create(helpers, partialChanges);
    }

    private static void applyPartialChanges(Project project, List<PartialCommitHelper> partialCommitHelpers) {
        project.getUIAccess().giveLater(
            () -> {
                for (PartialCommitHelper helper : partialCommitHelpers) {
                    try {
                        helper.applyChanges();
                    }
                    catch (Throwable e) {
                        LOG.error("Failed to apply partial changes", e);
                    }
                }
            },
            project.getApplication().getDefaultModalityState()
        );
    }

    private static byte[] convertDocumentContentToBytes(GitRepository repository, String documentContent, VirtualFile file) {
        String lineSeparator = FileDocumentManager.getInstance().getLineSeparator(file, repository.getProject());
        String text;
        if (lineSeparator.equals("\n")) {
            text = documentContent;
        }
        else {
            text = StringUtil.convertLineSeparators(documentContent, lineSeparator);
        }

        return LoadTextUtil.charsetForWriting(repository.getProject(), file, text, file.getCharset()).second;
    }

    public static byte[] convertDocumentContentToBytesWithBOM(GitRepository repository, String documentContent, VirtualFile file) {
        byte[] fileContent = convertDocumentContentToBytes(repository, documentContent, file);

        byte[] bom = file.getBOM();
        if (bom != null && !ArrayUtil.startsWith(fileContent, bom)) {
            fileContent = ArrayUtil.mergeArrays(bom, fileContent);
        }

        return fileContent;
    }

    private static GitIndexUtil.@Nullable StagedFile getStagedFile(GitRepository repository, CommitChange change) throws VcsException {
        FilePath bPath = change.getBeforePath();
        if (bPath != null) {
            GitIndexUtil.StagedFile file = GitIndexUtil.listStaged(repository, bPath);
            if (file != null) {
                return file;
            }
        }

        FilePath aPath = change.getAfterPath();
        if (aPath != null) {
            GitIndexUtil.StagedFile file = GitIndexUtil.listStaged(repository, aPath);
            if (file != null) {
                return file;
            }
        }
        return null;
    }

    private static <T> @Nullable T computeAfterLSTManagerUpdate(Project project, @RequiredUIAccess Supplier<@Nullable T> computation) {
        UIAccess.assetIsNotUIThread();
        CompletableFuture<@Nullable T> ref = new CompletableFuture<>();
        LineStatusTrackerManagerI.getInstance(project).invokeAfterUpdate(() -> {
            try {
                ref.complete(computation.get());
            }
            catch (Throwable e) {
                ref.completeExceptionally(e);
            }
        });
        try {
            return VcsUtil.awaitWithCheckCanceled(ref);
        }
        catch (ProcessCanceledException e) {
            throw e;
        }
        catch (Throwable e) {
            LOG.warn("Failed to compute after line status tracker manager update", e);
            return null;
        }
    }

    private static List<CommitChange> addCaseOnlyRenamesToIndex(
        GitRepository repository,
        Collection<CommitChange> changes,
        Set<CommitChange> alreadyProcessed,
        List<? super VcsException> exceptions
    ) {
        Project project = repository.getProject();
        if (project.getPlatform().fs().isCaseSensitive()) {
            return List.of();
        }

        List<CommitChange> caseOnlyRenames =
            filter(changes, change -> !alreadyProcessed.contains(change) && isCaseOnlyRename(project, change));
        if (caseOnlyRenames.isEmpty()) {
            return List.of();
        }

        LOG.info("Committing case only rename: " + getLogString(repository.getRoot().getPath(), caseOnlyRenames) +
            " in " + DvcsUtil.getShortRepositoryName(repository));

        List<FilePath> pathsToAdd = map(caseOnlyRenames, it -> Objects.requireNonNull(it.getAfterPath()));
        List<FilePath> pathsToDelete = map(caseOnlyRenames, it -> Objects.requireNonNull(it.getBeforePath()));

        LOG.debug(String.format("Updating index for case only changes: added: %s,\n removed: %s", pathsToAdd, pathsToDelete));
        GitFileUtils.stageForCommit(project, repository.getRoot(), pathsToAdd, pathsToDelete, exceptions);

        return caseOnlyRenames;
    }

    private static List<FilePath> getPaths(Collection<? extends ChangedPath> changes) {
        List<FilePath> files = new ArrayList<>();
        for (ChangedPath change : changes) {
            if (ChangesUtil.equalsCaseSensitive(change.getBeforePath(), change.getAfterPath())) {
                addIfNotNull(files, change.getBeforePath());
            }
            else {
                addIfNotNull(files, change.getBeforePath());
                addIfNotNull(files, change.getAfterPath());
            }
        }
        return files;
    }

    private static Pair<Collection<CommitChange>, List<VcsException>> commitExplicitRenames(
        GitRepository repository,
        Collection<CommitChange> changes,
        String message,
        GitCommitOptions commitOptions
    ) {
        Project project = repository.getProject();

        List<GitCheckinExplicitMovementProvider> providers =
            project.getExtensionPoint(GitCheckinExplicitMovementProvider.class)
                .collectFiltered(GitCheckinExplicitMovementProvider::isEnabled);

        List<VcsException> exceptions = new ArrayList<>();
        String newMessage = message;
        String issueLinks = getIssueLinks(project, newMessage);

        List<FilePath> beforePaths = mapNotNull(changes, ChangedPath::getBeforePath);
        List<FilePath> afterPaths = mapNotNull(changes, ChangedPath::getAfterPath);

        Set<Movement> movedPaths = new HashSet<>();
        for (GitCheckinExplicitMovementProvider provider : providers) {
            Collection<Movement> providerMovements = provider.collectExplicitMovements(beforePaths, afterPaths);
            if (!providerMovements.isEmpty()) {
                newMessage = provider.getCommitMessage(newMessage);
                movedPaths.addAll(providerMovements);
            }
        }

        if (!StringUtil.isEmptyOrSpaces(issueLinks)) {
            newMessage += "\n\n" + issueLinks;
        }

        try {
            Pair<List<CommitChange>, List<CommitChange>> result = addExplicitMovementsToIndex(repository, changes, movedPaths);
            if (result == null) {
                return Pair.create(changes, exceptions);
            }
            List<CommitChange> movedChanges = result.getFirst();
            List<CommitChange> newRootChanges = result.getSecond();

            exceptions.addAll(commitUsingIndex(project, repository, movedChanges, new HashSet<>(movedChanges),
                newMessage, commitOptions));

            List<Couple<FilePath>> committedMovements = map(movedChanges,
                it -> Couple.of(Objects.requireNonNull(it.getBeforePath()), Objects.requireNonNull(it.getAfterPath())));
            for (GitCheckinExplicitMovementProvider provider : providers) {
                provider.afterMovementsCommitted(committedMovements);
            }

            return Pair.create(newRootChanges, exceptions);
        }
        catch (VcsException e) {
            exceptions.add(e);
            return Pair.create(changes, exceptions);
        }
    }

    private static String getIssueLinks(Project project, String message) {
        List<IssueNavigationConfiguration.LinkMatch> matches = IssueNavigationConfiguration.getInstance(project).findIssueLinks(message);
        StringBuilder builder = new StringBuilder();
        for (IssueNavigationConfiguration.LinkMatch match : matches) {
            String issueId = match.getRange().substring(message);
            builder.append(issueId).append("\n");
        }
        return builder.toString();
    }

    private static @Nullable Pair<List<CommitChange>, List<CommitChange>> addExplicitMovementsToIndex(
        GitRepository repository,
        Collection<CommitChange> changes,
        Collection<Movement> allExplicitMoves
    ) throws VcsException {
        List<Movement> explicitMoves = filterExcludedChanges(allExplicitMoves, changes);
        if (explicitMoves.isEmpty()) {
            return null;
        }
        LOG.info("Committing explicit rename: " + explicitMoves + " in " + DvcsUtil.getShortRepositoryName(repository));

        Map<FilePath, Movement> movesMap = new HashMap<>();
        for (Movement move : explicitMoves) {
            movesMap.put(move.getBefore(), move);
            movesMap.put(move.getAfter(), move);
        }


        List<CommitChange> nextCommitChanges = new ArrayList<>();
        List<CommitChange> movedChanges = new ArrayList<>();

        Map<FilePath, CommitChange> affectedBeforePaths = new HashMap<>();
        Map<FilePath, CommitChange> affectedAfterPaths = new HashMap<>();
        for (CommitChange change : changes) {
            FilePath beforePath = change.getBeforePath();
            FilePath afterPath = change.getAfterPath();
            if (!movesMap.containsKey(beforePath) &&
                !movesMap.containsKey(afterPath)) {
                nextCommitChanges.add(change); // is not affected by explicit move
            }
            else {
                if (beforePath != null) {
                    affectedBeforePaths.put(beforePath, change);
                }
                if (afterPath != null) {
                    affectedAfterPaths.put(afterPath, change);
                }
            }
        }


        List<FilePath> pathsToDelete = map(explicitMoves, Movement::getBefore);
        LOG.debug(String.format("Updating index for explicit movements: removing: %s", pathsToDelete));
        GitFileUtils.delete(repository.getProject(), repository.getRoot(), pathsToDelete, "--ignore-unmatch");


        for (Movement move : explicitMoves) {
            FilePath beforeFilePath = move.getBefore();
            FilePath afterFilePath = move.getAfter();
            CommitChange bChange = Objects.requireNonNull(affectedBeforePaths.get(beforeFilePath));
            CommitChange aChange = Objects.requireNonNull(affectedAfterPaths.get(afterFilePath));

            VcsRevisionNumber bRev = bChange.getBeforeRevision();
            if (bRev == null) {
                LOG.warn(String.format("Unknown before revision: %s, %s", bChange, aChange));
                continue;
            }

            GitIndexUtil.StagedFile stagedFile = GitIndexUtil.listTree(repository, beforeFilePath, bRev);
            if (stagedFile == null) {
                LOG.warn(String.format("Can't get revision for explicit move: %s -> %s", beforeFilePath, afterFilePath));
                continue;
            }

            LOG.debug(String.format("Updating index for explicit movements: adding movement: %s -> %s", beforeFilePath, afterFilePath));
            Hash hash = HashImpl.build(stagedFile.getBlobHash());
            boolean isExecutable = stagedFile.isExecutable();
            GitIndexUtil.updateIndex(repository, afterFilePath, hash, isExecutable);

            // We do not use revision numbers after, and it's unclear which numbers should be used. For now, just pass null values.
            nextCommitChanges.add(new CommitChange(afterFilePath, afterFilePath,
                null, null,
                aChange.getChangelistIds(), aChange.getVirtualFile()));
            movedChanges.add(new CommitChange(beforeFilePath, afterFilePath,
                null, null,
                null, null));

            affectedBeforePaths.remove(beforeFilePath);
            affectedAfterPaths.remove(afterFilePath);
        }

        // Commit leftovers as added/deleted files (ex: if git detected files movements in a conflicting way)
        affectedBeforePaths.forEach((path, change) ->
            nextCommitChanges.add(new CommitChange(change.getBeforePath(), null,
                change.getBeforeRevision(), null,
                change.getChangelistIds(), change.getVirtualFile())));
        affectedAfterPaths.forEach((path, change) ->
            nextCommitChanges.add(new CommitChange(null, change.getAfterPath(),
                null, change.getAfterRevision(),
                change.getChangelistIds(), change.getVirtualFile())));

        if (movedChanges.isEmpty()) {
            return null;
        }
        return Pair.create(movedChanges, nextCommitChanges);
    }

    private static List<Movement> filterExcludedChanges(
        Collection<Movement> explicitMoves,
        Collection<CommitChange> changes
    ) {
        Object2IntMap<FilePath> movedPathsMultiSet = new Object2IntOpenHashMap<>();
        for (Movement move : explicitMoves) {
            movedPathsMultiSet.put(move.getBefore(), movedPathsMultiSet.getInt(move.getBefore()) + 1);
            movedPathsMultiSet.put(move.getAfter(), movedPathsMultiSet.getInt(move.getAfter()) + 1);
        }

        Object2IntMap<FilePath> beforePathsMultiSet = new Object2IntOpenHashMap<>();
        Object2IntMap<FilePath> afterPathsMultiSet = new Object2IntOpenHashMap<>();
        for (CommitChange change : changes) {
            FilePath beforePath = change.getBeforePath();
            if (beforePath != null) {
                beforePathsMultiSet.put(beforePath, beforePathsMultiSet.getInt(beforePath) + 1);
            }
            FilePath afterPath = change.getAfterPath();
            if (afterPath != null) {
                afterPathsMultiSet.put(afterPath, afterPathsMultiSet.getInt(afterPath) + 1);
            }
        }
        return filter(explicitMoves, move ->
            movedPathsMultiSet.getInt(move.getBefore()) == 1 && movedPathsMultiSet.getInt(move.getAfter()) == 1 &&
                beforePathsMultiSet.getInt(move.getBefore()) == 1 && afterPathsMultiSet.getInt(move.getAfter()) == 1 &&
                beforePathsMultiSet.getInt(move.getAfter()) == 0 && afterPathsMultiSet.getInt(move.getBefore()) == 0);
    }

    private static List<CommitChange> collectChangesToCommit(Collection<Change> changes) {
        List<CommitChange> result = new ArrayList<>();
        MultiMap<VirtualFile, CommitChange> map = new MultiMap<>();

        for (Change change : changes) {
            CommitChange commitChange = createCommitChange(change);
            VirtualFile virtualFile = commitChange.getVirtualFile();
            if (virtualFile != null) {
                map.putValue(virtualFile, commitChange);
            }
            else {
                result.add(commitChange);
            }
        }

        for (Map.Entry<VirtualFile, Collection<CommitChange>> entry : map.entrySet()) {
            VirtualFile virtualFile = entry.getKey();
            Collection<CommitChange> fileCommitChanges = entry.getValue();
            if (fileCommitChanges.size() < 2) {
                result.addAll(fileCommitChanges);
                continue;
            }

            boolean hasSpecificChangelists = exists(fileCommitChanges, change -> change.getChangelistIds() != null);
            if (!hasSpecificChangelists) {
                result.addAll(fileCommitChanges);
                continue;
            }

            boolean hasNonChangelists = exists(fileCommitChanges, change -> change.getChangelistIds() == null);
            boolean hasDeletions = exists(fileCommitChanges, change -> change.getAfterPath() == null);
            boolean hasAdditions = exists(fileCommitChanges, change -> change.getBeforePath() == null);
            if (hasNonChangelists || hasDeletions) {
                LOG.warn(String.format("Ignoring changelists on commit of %s: %s", virtualFile, fileCommitChanges));
                result.addAll(map(fileCommitChanges, change -> new CommitChange(
                    change.getBeforePath(), change.getAfterPath(),
                    change.getBeforeRevision(), change.getAfterRevision(),
                    null, change.getVirtualFile()
                )));
                continue;
            }

            CommitChange firstChange = fileCommitChanges.iterator().next();
            FilePath beforePath = hasAdditions ? null : firstChange.getBeforePath();
            FilePath afterPath = Objects.requireNonNull(firstChange.getAfterPath());
            VcsRevisionNumber beforeRevision = firstChange.getBeforeRevision();
            VcsRevisionNumber afterRevision = firstChange.getAfterRevision();
            Set<String> combinedChangeListIds = new HashSet<>();
            boolean hasMismatch = false;

            for (CommitChange change : fileCommitChanges) {
                List<String> changelistIds = change.getChangelistIds();
                if (changelistIds != null) {
                    combinedChangeListIds.addAll(changelistIds);
                }

                if (!Objects.equals(beforePath, change.getBeforePath()) ||
                    !Objects.equals(afterPath, change.getAfterPath())) {
                    // VcsRevisionNumber mismatch is not that important
                    hasMismatch = true;
                }
            }
            if (hasMismatch) {
                LOG.error(String.format("Change mismatch on commit of %s: %s", virtualFile, fileCommitChanges));
            }

            result.add(new CommitChange(
                beforePath, afterPath,
                beforeRevision, afterRevision,
                new ArrayList<>(combinedChangeListIds), virtualFile
            ));
        }

        return result;
    }

    private static CommitChange createCommitChange(Change change) {
        FilePath beforePath = ChangesUtil.getBeforePath(change);
        FilePath afterPath = ChangesUtil.getAfterPath(change);

        ContentRevision bRev = change.getBeforeRevision();
        ContentRevision aRev = change.getAfterRevision();
        VcsRevisionNumber beforeRevision = bRev != null ? bRev.getRevisionNumber() : null;
        VcsRevisionNumber afterRevision = aRev != null ? aRev.getRevisionNumber() : null;

        List<String> changelistIds = change instanceof ChangeListChange changeListChange
            ? List.of(changeListChange.getChangeListId())
            : null;
        VirtualFile virtualFile = aRev instanceof CurrentContentRevision currentContentRevision
            ? currentContentRevision.getVirtualFile()
            : null;

        return new CommitChange(beforePath, afterPath, beforeRevision, afterRevision, changelistIds, virtualFile);
    }

    private static Map<GitRepository, Collection<Change>> sortChangesByGitRoot(
        Project project,
        List<Change> changes,
        List<? super VcsException> exceptions
    ) {
        Map<GitRepository, Collection<Change>> result = new HashMap<>();
        for (Change change : changes) {
            try {
                // note that any path will work, because changes could happen within single vcs root
                FilePath filePath = ChangesUtil.getFilePath(change);

                // the parent paths for calculating roots in order to account for submodules that contribute
                // to the parent change. The path "." is never is valid change, so there should be no problem
                // with it.
                GitRepository repository = GitUtil.getRepositoryForFile(project, Objects.requireNonNull(filePath.getParentPath()));
                Collection<Change> changeList = result.computeIfAbsent(repository, it -> new ArrayList<>());
                changeList.add(change);
            }
            catch (VcsException e) {
                exceptions.add(e);
            }
        }
        return result;
    }

    public static List<GitCheckinExplicitMovementProvider> collectActiveMovementProviders(Project project) {
        List<GitCheckinExplicitMovementProvider> enabledProviders =
            project.getExtensionPoint(GitCheckinExplicitMovementProvider.class)
                .collectFiltered(GitCheckinExplicitMovementProvider::isEnabled);
        if (enabledProviders.isEmpty()) {
            return List.of();
        }

        List<CommitChange> changes = collectChangesToCommit(ChangeListManager.getInstance(project).getAllChanges());
        List<FilePath> beforePaths = mapNotNull(changes, ChangedPath::getBeforePath);
        List<FilePath> afterPaths = mapNotNull(changes, ChangedPath::getAfterPath);

        return filter(enabledProviders, provider -> {
            Collection<Movement> movements = provider.collectExplicitMovements(beforePaths, afterPaths);
            return !filterExcludedChanges(movements, changes).isEmpty();
        });
    }

    public static boolean isCaseOnlyRename(Project project, ChangedPath change) {
        if (project.getPlatform().fs().isCaseSensitive()) {
            return false;
        }
        if (!change.isMove()) {
            return false;
        }
        FilePath afterPath = Objects.requireNonNull(change.getAfterPath());
        FilePath beforePath = Objects.requireNonNull(change.getBeforePath());
        return GitUtil.isCaseOnlyChange(beforePath.getPath(), afterPath.getPath());
    }

    public static String getLogString(String rootPath, Collection<? extends ChangedPath> changes) {
        return GitUtil.getLogString(rootPath, changes, ChangedPath::getBeforePath, ChangedPath::getAfterPath);
    }

    private class GitCheckinOptions
        implements CheckinChangeListSpecificComponent, RefreshableOnComponent, AmendCommitModeListener, Disposable {
        @Nonnull
        private final VerticalLayout myPanel;
        @Nonnull
        private final EditorBox myAuthorField;
        @Nullable
        private Date myAuthorDate;
        private final AmendCommitHandler myAmendHandler;
        @Nonnull
        private final CheckBox mySignOffCheckbox;
        private final CheckBox myCommitRenamesSeparately;

        @RequiredUIAccess
        GitCheckinOptions(@Nonnull Project project, @Nonnull CheckinProjectPanel panel, boolean showAmendOption) {
            myAmendHandler = panel.getCommitWorkflowHandler().getAmendCommitHandler();

            myAuthorField = createTextField(project, getAuthors(project));
            myAuthorField.setToolTipText(GitLocalize.commitAuthorTooltip());
            Label authorLabel = Label.create(GitLocalize.commitAuthor());
            authorLabel.setTarget(myAuthorField);

            mySignOffCheckbox = CheckBox.create(GitLocalize.commitSignOff());
            mySignOffCheckbox.setValue(mySettings.shouldSignOffCommit());
            mySignOffCheckbox.setToolTipText(GitLocalize.commitSignOffTooltip(getSignature(project, panel)));

            myCommitRenamesSeparately = CheckBox.create(
                GitLocalize.commitOptionsCreateExtraCommitWithFileMovements(),
                mySettings.isCommitRenamesSeparately()
            );

            myPanel = VerticalLayout.create();
            myPanel.add(DockLayout.create().left(authorLabel).center(myAuthorField));
            if (showAmendOption) {
                myPanel.add(new ToggleAmendCommitOption(panel, this).getComponent());
            }
            myPanel.add(mySignOffCheckbox);
            myPanel.add(myCommitRenamesSeparately);

            myAmendHandler.addAmendCommitModeListener(this, this);
            updateRenamesCheckboxState();
        }

        @Override
        @RequiredUIAccess
        public void amendCommitModeToggled() {
            updateRenamesCheckboxState();
        }

        @Override
        public void dispose() {
        }

        public boolean isAmend() {
            return myAmendHandler.getCommitToAmend() instanceof CommitToAmend.Last;
        }

        @RequiredUIAccess
        private void updateRenamesCheckboxState() {
            List<GitCheckinExplicitMovementProvider> providers = collectActiveMovementProviders(myProject);

            @Nullable GitCheckinExplicitMovementProvider singleProvider = providers.size() == 1 ? providers.get(0) : null;
            myCommitRenamesSeparately.setLabelText(
                singleProvider != null ? singleProvider.getDescription() : GitLocalize.commitOptionsCreateExtraCommitWithFileMovements()
            );
            boolean visible = !providers.isEmpty();
            myCommitRenamesSeparately.setVisible(visible);
            myCommitRenamesSeparately.setEnabled(visible && myAmendHandler.getCommitToAmend() instanceof CommitToAmend.None);
        }

        @Nonnull
        private String getSignature(@Nonnull Project project, @Nonnull CheckinProjectPanel panel) {
            VcsUser user = getFirstItem(mapNotNull(panel.getRoots(), it -> GitUserRegistry.getInstance(project).getUser(it)));
            return user != null ? VcsUserUtil.toExactString(user) : "";
        }

        @Nonnull
        private List<String> getAuthors(@Nonnull Project project) {
            Set<String> authors = new HashSet<>(getUsersList(project));
            addAll(authors, mySettings.getCommitAuthors());
            List<String> list = new ArrayList<>(authors);
            Collections.sort(list);
            return list;
        }

        @Nonnull
        @RequiredUIAccess
        private EditorBox createTextField(@Nonnull Project project, @Nonnull List<String> list) {
            TextCompletionProvider completionProvider = new ValuesCompletionProvider.ValuesCompletionProviderDumbAware<>(
                new DefaultTextCompletionValueDescriptor.StringValueDescriptor(),
                list
            );
            return project.getApplication().getInstance(EditorBoxBuilderFactory.class)
                .create(project)
                .completion(completionProvider)
                .build();
        }

        @Nonnull
        private List<String> getUsersList(@Nonnull Project project) {
            VcsUserRegistry userRegistry = project.getInstance(VcsUserRegistry.class);
            return map(userRegistry.getUsers(), VcsUserUtil::toExactString);
        }

        @Override
        @RequiredUIAccess
        public void refresh() {
            myAuthorField.setValue("");
            myAuthorDate = null;
            reset();
        }

        @Override
        public void saveState() {
            String author = myAuthorField.getValue();
            if (StringUtil.isEmptyOrSpaces(author)) {
                myNextCommitAuthor = null;
            }
            else {
                myNextCommitAuthor = GitCommitAuthorCorrector.correct(author);
                mySettings.saveCommitAuthor(myNextCommitAuthor);
            }
            myNextCommitAuthorDate = myAuthorDate;
            mySettings.setSignOffCommit(mySignOffCheckbox.getValueOrError());
            myNextCommitSignOff = mySignOffCheckbox.getValueOrError();
            myNextCommitRenamesSeparately = myCommitRenamesSeparately.isEnabled() && myCommitRenamesSeparately.getValueOrError();
            mySettings.setCommitRenamesSeparately(myCommitRenamesSeparately.getValueOrError());
        }

        @Override
        @RequiredUIAccess
        public void restoreState() {
            updateRenamesCheckboxState();
            mySignOffCheckbox.setValue(mySettings.shouldSignOffCommit());
        }

        @Override
        @RequiredUIAccess
        public void onChangeListSelected(LocalChangeList list) {
            updateRenamesCheckboxState();

            if (list.getData() instanceof VcsFullCommitDetails commit) {
                String author = VcsUserUtil.toExactString(commit.getAuthor());
                myAuthorField.setValue(author);
                myAuthorDate = new Date(commit.getAuthorTime());
            }
            else if (ChangeListData.getChangeListData(list) instanceof ChangeListData data) {
                myAuthorField.setValue(data.author() != null ? VcsUserUtil.toExactString(data.author()) : "");
                myAuthorDate = data.date();
            }
            else {
                myAuthorField.setValue("");
                myAuthorDate = null;
            }
        }

        @Nonnull
        @Override
        @RequiredUIAccess
        public Component getUIComponent() {
            return myPanel;
        }
    }

    /**
     * Create a file that contains the specified message
     *
     * @param root    a git repository root
     * @param message a message to write
     * @return a file reference
     * @throws IOException if file cannot be created
     */
    public static Path createCommitMessageFile(Project project, VirtualFile root, String message) throws IOException {
        // on the machine git runs on - it reads the file
        Path file = project.getPlatform().fs().createTempFile(GIT_COMMIT_MSG_FILE_PREFIX, GIT_COMMIT_MSG_FILE_EXT);
        String encoding = GitConfigUtil.getCommitEncoding(project, root);
        try (Writer out = new OutputStreamWriter(Files.newOutputStream(file), encoding)) {
            out.write(message);
        }
        return file;
    }

    private static void deleteMessageFile(Path messageFile) {
        try {
            Files.deleteIfExists(messageFile);
        }
        catch (IOException e) {
            LOG.warn("Failed to remove temporary file: {}", messageFile, e);
        }
    }

    public static void runWithMessageFile(Project project,
                                          VirtualFile root,
                                          String message,
                                          ThrowableConsumer<? super Path, ? extends VcsException> task) throws VcsException {
        Path messageFile;
        try {
            messageFile = createCommitMessageFile(project, root, message);
        }
        catch (IOException ex) {
            throw new VcsException(GitLocalize.errorCommitCantCreateMessageFile(), ex);
        }

        try {
            task.consume(messageFile);
        }
        finally {
            deleteMessageFile(messageFile);
        }
    }

    public static class ChangedPath {
        private final @Nullable FilePath myBeforePath;
        private final @Nullable FilePath myAfterPath;

        public ChangedPath(@Nullable FilePath beforePath, @Nullable FilePath afterPath) {
            assert beforePath != null || afterPath != null;
            myBeforePath = beforePath;
            myAfterPath = afterPath;
        }

        public @Nullable FilePath getBeforePath() {
            return myBeforePath;
        }

        public @Nullable FilePath getAfterPath() {
            return myAfterPath;
        }

        public boolean isMove() {
            if (myBeforePath == null || myAfterPath == null) {
                return false;
            }
            return !ChangesUtil.equalsCaseSensitive(myBeforePath, myAfterPath);
        }

        @Override
        public String toString() {
            return String.format("%s -> %s", myBeforePath, myAfterPath);
        }
    }

    private static class CommitChange extends ChangedPath {
        private final @Nullable VcsRevisionNumber myBeforeRevision;
        private final @Nullable VcsRevisionNumber myAfterRevision;
        private final @Nullable List<String> myChangelistIds;
        private final @Nullable VirtualFile myVirtualFile;

        CommitChange(
            @Nullable FilePath beforePath,
            @Nullable FilePath afterPath,
            @Nullable VcsRevisionNumber beforeRevision,
            @Nullable VcsRevisionNumber afterRevision,
            @Nullable List<String> changelistIds,
            @Nullable VirtualFile virtualFile
        ) {
            super(beforePath, afterPath);
            myBeforeRevision = beforeRevision;
            myAfterRevision = afterRevision;
            myChangelistIds = changelistIds;
            myVirtualFile = virtualFile;
        }

        public @Nullable VcsRevisionNumber getBeforeRevision() {
            return myBeforeRevision;
        }

        public @Nullable VcsRevisionNumber getAfterRevision() {
            return myAfterRevision;
        }

        public @Nullable List<String> getChangelistIds() {
            return myChangelistIds;
        }

        public @Nullable VirtualFile getVirtualFile() {
            return myVirtualFile;
        }

        @Override
        public String toString() {
            return super.toString() + ", changelists: " + myChangelistIds;
        }
    }
}
