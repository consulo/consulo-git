// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase.log;

import consulo.localize.LocalizeValue;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.versionControlSystem.log.base.HashImpl;
import git4idea.GitProtectedBranches;
import git4idea.GitUtil;
import git4idea.branch.GitRebaseParams;
import git4idea.commands.Git;
import git4idea.commands.GitCommandResult;
import git4idea.config.GitVersion;
import git4idea.history.GitLogUtil;
import git4idea.rebase.GitRebaseUtils;
import git4idea.repo.GitRepository;
import git4idea.reset.GitResetMode;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public abstract sealed class GitCommitEditingOperationResult
    permits GitCommitEditingOperationResult.Complete, GitCommitEditingOperationResult.Incomplete {

    public static final class Complete extends GitCommitEditingOperationResult {
        private final GitRepository myRepository;
        private final GitRebaseParams.RebaseUpstream myBase;
        private final String myOldHead;
        private final String myNewHead;
        private final @Nullable Hash myCommitToFocus;
        private final @Nullable Hash myCommitToFocusOnUndo;
        private final @Nullable Hash myFirstChangedHash;

        public Complete(
            GitRepository repository,
            GitRebaseParams.RebaseUpstream base,
            String oldHead,
            String newHead,
            @Nullable Hash commitToFocus,
            @Nullable Hash commitToFocusOnUndo
        ) throws VcsException {
            myRepository = repository;
            myBase = base;
            myOldHead = oldHead;
            myNewHead = newHead;
            myCommitToFocus = commitToFocus;
            myCommitToFocusOnUndo = commitToFocusOnUndo;
            myFirstChangedHash = findFirstChangedHash();
        }

        public Complete(GitRepository repository, GitRebaseParams.RebaseUpstream base, String oldHead, String newHead)
            throws VcsException {
            this(repository, base, oldHead, newHead, null, null);
        }

        public GitRepository getRepository() {
            return myRepository;
        }

        public @Nullable Hash getCommitToFocus() {
            return myCommitToFocus;
        }

        public @Nullable Hash getCommitToFocusOnUndo() {
            return myCommitToFocusOnUndo;
        }

        public @Nullable Hash getFirstChangedHash() {
            return myFirstChangedHash;
        }

        private @Nullable Hash findFirstChangedHash() throws VcsException {
            String changedCommitsRange = GitRebaseUtils.getCommitsRangeToRebase(myBase, myNewHead);
            List<VcsCommitMetadata> changedCommits =
                GitLogUtil.collectMetadata(myRepository.getProject(), myRepository.getRoot(), changedCommitsRange).getCommits();
            return changedCommits.isEmpty() ? null : changedCommits.get(changedCommits.size() - 1).getId();
        }

        public UndoPossibility checkUndoPossibility() throws VcsException {
            myRepository.update();
            if (!Objects.equals(myRepository.getCurrentRevision(), myNewHead)) {
                return UndoPossibility.Impossible.HeadMoved.INSTANCE;
            }
            if (myFirstChangedHash == null) {
                // list of changed commits is empty and head wasn't moved, so we can easily do undo action
                return UndoPossibility.Possible.INSTANCE;
            }
            String protectedBranch = GitProtectedBranches.findProtectedRemoteBranchContainingCommit(myRepository, myFirstChangedHash);
            if (protectedBranch != null) {
                return new UndoPossibility.Impossible.PushedToProtectedBranch(protectedBranch);
            }
            return UndoPossibility.Possible.INSTANCE;
        }

        public UndoResult undo() {
            GitCommandResult res = Git.getInstance().reset(myRepository, GitResetMode.KEEP, myOldHead);
            myRepository.update();
            if (res.success()) {
                GitUtil.updateAndRefreshChangedVfs(myRepository, HashImpl.build(myNewHead));
                return UndoResult.Success.INSTANCE;
            }
            else {
                return new UndoResult.Error(res.getErrorOutputAsHtmlValue());
            }
        }

        public Complete withFocusCommits(@Nullable Hash newCommitToFocus, @Nullable Hash newCommitToFocusOnUndo) throws VcsException {
            return new Complete(myRepository, myBase, myOldHead, myNewHead, newCommitToFocus, newCommitToFocusOnUndo);
        }

        public abstract static sealed class UndoResult permits UndoResult.Success, UndoResult.Error {
            public static final class Success extends UndoResult {
                public static final Success INSTANCE = new Success();

                private Success() {
                }
            }

            public static final class Error extends UndoResult {
                private final LocalizeValue myErrorHtml;

                public Error(LocalizeValue errorHtml) {
                    myErrorHtml = errorHtml;
                }

                public LocalizeValue getErrorHtml() {
                    return myErrorHtml;
                }
            }
        }

        public abstract static sealed class UndoPossibility permits UndoPossibility.Impossible, UndoPossibility.Possible {
            public abstract static sealed class Impossible extends UndoPossibility
                permits Impossible.HeadMoved, Impossible.PushedToProtectedBranch {

                public static final class HeadMoved extends Impossible {
                    public static final HeadMoved INSTANCE = new HeadMoved();

                    private HeadMoved() {
                    }
                }

                public static final class PushedToProtectedBranch extends Impossible {
                    private final String myBranch;

                    public PushedToProtectedBranch(String branch) {
                        myBranch = branch;
                    }

                    public String getBranch() {
                        return myBranch;
                    }
                }
            }

            public static final class Possible extends UndoPossibility {
                public static final Possible INSTANCE = new Possible();

                private Possible() {
                }
            }
        }
    }

    public abstract static sealed class Incomplete extends GitCommitEditingOperationResult
        permits Incomplete.Conflict, Incomplete.UnsupportedGitVersion, Incomplete.Unspecified {

        public static final class Conflict extends Incomplete {
            // git output describing the merge conflict
            private final String myDescription;

            public Conflict(String description) {
                myDescription = description;
            }

            public String getDescription() {
                return myDescription;
            }
        }

        public static final class UnsupportedGitVersion extends Incomplete {
            private final GitVersion myRequiredVersion;

            public UnsupportedGitVersion(GitVersion requiredVersion) {
                myRequiredVersion = requiredVersion;
            }

            public GitVersion getRequiredVersion() {
                return myRequiredVersion;
            }
        }

        public static final class Unspecified extends Incomplete {
            public static final Unspecified INSTANCE = new Unspecified();

            private Unspecified() {
            }
        }
    }
}
