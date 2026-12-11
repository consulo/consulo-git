/*
 * Copyright 2000-2013 JetBrains s.r.o.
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
package git4idea.repo;

import consulo.application.util.LineTokenizer;
import consulo.logging.Logger;
import consulo.util.collection.ContainerUtil;
import consulo.util.lang.Pair;
import consulo.versionControlSystem.distributed.DvcsUtil;
import consulo.versionControlSystem.distributed.repository.RepoStateException;
import consulo.versionControlSystem.distributed.repository.Repository;
import consulo.versionControlSystem.log.Hash;
import git4idea.*;
import git4idea.branch.GitBranchUtil;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.jetbrains.annotations.NonNls;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static git4idea.GitReference.BRANCH_NAME_HASHING_STRATEGY;
import static java.util.Collections.emptyList;

/**
 * <p>Reads information about the Git repository from Git service files located in the {@code .git} folder.</p>
 * <p>NB: works with {@link Path}, i.e. reads from disk (of the local machine or of the platform of a remote project). Consider using caching.
 * Throws a {@link RepoStateException} in the case of incorrect Git file format.</p>
 */
public class GitRepositoryReader {

    private static final Logger LOG = Logger.getInstance(GitRepositoryReader.class);

    @NonNls
    private static final String REFS_HEADS_PREFIX = "refs/heads/";
    @NonNls
    private static final String REFS_REMOTES_PREFIX = "refs/remotes/";

    @Nonnull
    private final Path myHeadFile;       // .git/HEAD
    @Nonnull
    private final Path myRefsHeadsDir;   // .git/refs/heads/
    @Nonnull
    private final Path myRefsRemotesDir; // .git/refs/remotes/
    @Nonnull
    private final Path myPackedRefsFile; // .git/packed-refs
    @Nonnull
    private final GitRepositoryFiles myGitFiles;

    GitRepositoryReader(@Nonnull GitRepositoryFiles gitFiles) {
        myGitFiles = gitFiles;
        myHeadFile = gitFiles.getHeadFile();
        DvcsUtil.assertFileExists(myHeadFile, ".git/HEAD file not found at " + myHeadFile);
        myRefsHeadsDir = gitFiles.getRefsHeadsFile();
        myRefsRemotesDir = gitFiles.getRefsRemotesFile();
        myPackedRefsFile = gitFiles.getPackedRefsPath();
    }

    @Nonnull
    GitBranchState readState(@Nonnull Collection<GitRemote> remotes) {
        Pair<Map<GitLocalBranch, Hash>, Map<GitRemoteBranch, Hash>> branches = readBranches(remotes);
        Map<GitLocalBranch, Hash> localBranches = branches.first;

        HeadInfo headInfo = readHead();
        Repository.State state = readRepositoryState(headInfo);

        GitLocalBranch currentBranch;
        String currentRevision;
        if (!headInfo.isBranch || !localBranches.isEmpty()) {
            currentBranch = findCurrentBranch(headInfo, state, localBranches.keySet());
            currentRevision = getCurrentRevision(headInfo, currentBranch == null ? null : localBranches.get(currentBranch));
        }
        else if (headInfo.content != null) {
            currentBranch = new GitLocalBranch(headInfo.content);
            currentRevision = null;
        }
        else {
            currentBranch = null;
            currentRevision = null;
        }
        if (currentBranch == null && currentRevision == null) {
            LOG.error("Couldn't identify neither current branch nor current revision. .git/HEAD content: [" + headInfo.content + "]");
        }
        return new GitBranchState(currentRevision, currentBranch, state, localBranches, branches.second);
    }

    @Nonnull
    GitHooksInfo readHooksInfo() {
        return new GitHooksInfo(
            isExistingExecutableFile(myGitFiles.getPreCommitHookFile()),
            isExistingExecutableFile(myGitFiles.getPrePushHookFile())
        );
    }

    private static boolean isExistingExecutableFile(@Nonnull Path file) {
        return Files.exists(file) && Files.isExecutable(file);
    }

    @Nullable
    private static String getCurrentRevision(@Nonnull HeadInfo headInfo, @Nullable Hash currentBranchHash) {
        String currentRevision;
        if (!headInfo.isBranch) {
            currentRevision = headInfo.content;
        }
        else if (currentBranchHash == null) {
            currentRevision = null;
        }
        else {
            currentRevision = currentBranchHash.asString();
        }
        return currentRevision;
    }

    @Nullable
    private GitLocalBranch findCurrentBranch(
        @Nonnull HeadInfo headInfo,
        @Nonnull Repository.State state,
        @Nonnull Set<GitLocalBranch> localBranches
    ) {
        final String currentBranchName = findCurrentBranchName(state, headInfo);
        if (currentBranchName == null) {
            return null;
        }
        return ContainerUtil.find(localBranches, branch -> BRANCH_NAME_HASHING_STRATEGY.equals(branch.getFullName(), currentBranchName));
    }

    @Nonnull
    private Repository.State readRepositoryState(@Nonnull HeadInfo headInfo) {
        if (isMergeInProgress()) {
            return Repository.State.MERGING;
        }
        if (isRebaseInProgress()) {
            return Repository.State.REBASING;
        }
        if (!headInfo.isBranch) {
            return Repository.State.DETACHED;
        }
        if (isCherryPickInProgress()) {
            return Repository.State.GRAFTING;
        }
        if (isRevertInProgress()) {
            return Repository.State.REVERTING;
        }

        Repository.State sequencerTodoBasedState = getSequencerTodoBasedState(myGitFiles);
        if (sequencerTodoBasedState != null) {
            return sequencerTodoBasedState;
        }

        return Repository.State.NORMAL;
    }

    private boolean isCherryPickInProgress() {
        return Files.exists(myGitFiles.getCherryPickHead());
    }

    private boolean isRevertInProgress() {
        return Files.exists(myGitFiles.getRevertHead());
    }

    private static final String REVERT_COMMAND = "revert";
    private static final String CHERRY_PICK_COMMAND = "pick";

    /**
     * The repository can still have cherry-pick/revert in progress with the corresponding HEAD file missing
     * (see {@link GitRepositoryFiles#getCherryPickHead()} and {@link GitRepositoryFiles#getRevertHead()}).
     * <p>
     * It can happen when a conflict occurred while cherry-picking multiple commits and calling "git commit" after the conflict resolution.
     */
    @Nullable
    static Repository.State getSequencerTodoBasedState(@Nonnull GitRepositoryFiles gitFiles) {
        Path sequencerTodoFile = gitFiles.getSequencerTodoFile();
        if (!Files.exists(sequencerTodoFile)) {
            return null;
        }

        int charsToRead = Math.max(REVERT_COMMAND.length(), CHERRY_PICK_COMMAND.length());
        try (Reader reader = Files.newBufferedReader(sequencerTodoFile, StandardCharsets.UTF_8)) {
            char[] buffer = new char[charsToRead];
            int read = reader.read(buffer);
            String firstChars = read > 0 ? new String(buffer, 0, read) : "";
            if (firstChars.startsWith(CHERRY_PICK_COMMAND)) {
                return Repository.State.GRAFTING;
            }
            if (firstChars.startsWith(REVERT_COMMAND)) {
                return Repository.State.REVERTING;
            }
            return null;
        }
        catch (IOException e) {
            LOG.warn("Couldn't read " + sequencerTodoFile, e);
            return null;
        }
    }

    @Nullable
    private String findCurrentBranchName(@Nonnull Repository.State state, @Nonnull HeadInfo headInfo) {
        String currentBranch = null;
        if (headInfo.isBranch) {
            currentBranch = headInfo.content;
        }
        else if (state == Repository.State.REBASING) {
            currentBranch = readRebaseDirBranchFile(myGitFiles.getRebaseApplyDir());
            if (currentBranch == null) {
                currentBranch = readRebaseDirBranchFile(myGitFiles.getRebaseMergeDir());
            }
        }
        return GitRefUtil.addRefsHeadsPrefixIfNeeded(currentBranch);
    }

    @Nullable
    private static String readRebaseDirBranchFile(@NonNls Path rebaseDir) {
        if (Files.exists(rebaseDir)) {
            Path headName = rebaseDir.resolve("head-name");
            if (Files.exists(headName)) {
                return DvcsUtil.tryLoadFileOrReturn(headName, null, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private boolean isMergeInProgress() {
        return Files.exists(myGitFiles.getMergeHeadFile());
    }

    private boolean isRebaseInProgress() {
        return Files.exists(myGitFiles.getRebaseApplyDir()) || Files.exists(myGitFiles.getRebaseMergeDir());
    }

    @Nonnull
    private Map<String, String> readPackedBranches() {
        if (!Files.exists(myPackedRefsFile)) {
            return Collections.emptyMap();
        }
        try {
            String content = DvcsUtil.tryLoadFile(myPackedRefsFile, StandardCharsets.UTF_8);
            return Arrays.stream(LineTokenizer.tokenize(content, false))
                .map(GitRefUtil::parseBranchesLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(Pair::getKey, Pair::getValue));
        }
        catch (RepoStateException e) {
            return Collections.emptyMap();
        }
    }

    @Nonnull
    private Pair<Map<GitLocalBranch, Hash>, Map<GitRemoteBranch, Hash>> readBranches(@Nonnull Collection<GitRemote> remotes) {
        Map<String, String> data = readBranchRefsFromFiles();
        Map<String, Hash> resolvedRefs = GitRefUtil.resolveRefs(data);
        return createBranchesFromData(remotes, resolvedRefs);
    }

    @Nonnull
    private Map<String, String> readBranchRefsFromFiles() {
        Map<String, String> result =
            new HashMap<>(readPackedBranches()); // reading from packed-refs first to overwrite values by values from unpacked refs
        result.putAll(GitRefUtil.readFromRefsFiles(myRefsHeadsDir, REFS_HEADS_PREFIX, myGitFiles));
        result.putAll(GitRefUtil.readFromRefsFiles(myRefsRemotesDir, REFS_REMOTES_PREFIX, myGitFiles));
        result.remove(REFS_REMOTES_PREFIX + GitUtil.ORIGIN_HEAD);
        return result;
    }

    @Nonnull
    private static Pair<Map<GitLocalBranch, Hash>, Map<GitRemoteBranch, Hash>> createBranchesFromData(
        @Nonnull Collection<GitRemote> remotes,
        @Nonnull Map<String, Hash> data
    ) {
        Map<GitLocalBranch, Hash> localBranches = new HashMap<>();
        Map<GitRemoteBranch, Hash> remoteBranches = new HashMap<>();
        for (Map.Entry<String, Hash> entry : data.entrySet()) {
            String refName = entry.getKey();
            Hash hash = entry.getValue();
            if (refName.startsWith(REFS_HEADS_PREFIX)) {
                localBranches.put(new GitLocalBranch(refName), hash);
            }
            else if (refName.startsWith(REFS_REMOTES_PREFIX)) {
                remoteBranches.put(parseRemoteBranch(refName, remotes), hash);
            }
            else {
                LOG.warn("Unexpected ref format: " + refName);
            }
        }
        return Pair.create(localBranches, remoteBranches);
    }

    @Nonnull
    private static GitRemoteBranch parseRemoteBranch(@Nonnull String fullBranchName, @Nonnull Collection<GitRemote> remotes) {
        String stdName = GitBranchUtil.stripRefsPrefix(fullBranchName);

        int slash = stdName.indexOf('/');
        if (slash == -1) { // .git/refs/remotes/my_branch => git-svn
            return new GitSvnRemoteBranch(fullBranchName);
        }
        else {
            GitRemote remote;
            String remoteName;
            String branchName;
            do {
                remoteName = stdName.substring(0, slash);
                branchName = stdName.substring(slash + 1);
                remote = GitUtil.findRemoteByName(remotes, remoteName);
                slash = stdName.indexOf('/', slash + 1);
            }
            while (remote == null && slash >= 0);

            if (remote == null) {
                // user may remove the remote section from .git/config, but leave remote refs untouched in .git/refs/remotes
                LOG.debug(String.format("No remote found with the name [%s]. All remotes: %s", remoteName, remotes));
                GitRemote fakeRemote = new GitRemote(remoteName, emptyList(), emptyList(), emptyList(), emptyList(), emptyList());
                return new GitStandardRemoteBranch(fakeRemote, branchName);
            }
            return new GitStandardRemoteBranch(remote, branchName);
        }
    }

    @Nonnull
    private HeadInfo readHead() {
        String headContent;
        try {
            headContent = DvcsUtil.tryLoadFile(myHeadFile, StandardCharsets.UTF_8);
        }
        catch (RepoStateException e) {
            LOG.error(e);
            return new HeadInfo(false, null);
        }

        Hash hash = GitRefUtil.parseHash(headContent);
        if (hash != null) {
            return new HeadInfo(false, headContent);
        }
        String target = GitRefUtil.getTarget(headContent);
        if (target != null) {
            return new HeadInfo(true, target);
        }
        LOG.error(new RepoStateException("Invalid format of the .git/HEAD file: [" + headContent + "]")); // including "refs/tags/v1"
        return new HeadInfo(false, null);
    }

    /**
     * Container to hold two information items: current .git/HEAD value and is Git on branch.
     */
    private static class HeadInfo {
        @Nullable
        private final String content;
        private final boolean isBranch;

        HeadInfo(boolean branch, @Nullable String content) {
            isBranch = branch;
            this.content = content;
        }
    }
}
