/*
 * Copyright 2000-2011 JetBrains s.r.o.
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
package git4idea.commands;

import consulo.annotation.component.ServiceImpl;
import consulo.externalProcessAuthHelper.AuthenticationGate;
import consulo.externalProcessAuthHelper.AuthenticationMode;
import consulo.git.localize.GitLocalize;
import consulo.logging.Logger;
import consulo.process.ProcessOutputTypes;
import consulo.project.Project;
import consulo.project.ProjectManager;
import consulo.util.collection.ContainerUtil;
import consulo.util.dataholder.Key;
import consulo.util.lang.ObjectUtil;
import consulo.util.lang.StringUtil;
import consulo.versionControlSystem.FilePath;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.base.HashImpl;
import consulo.versionControlSystem.util.VcsFileUtil;
import consulo.versionControlSystem.util.VcsUtil;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitBranch;
import git4idea.GitReference;
import git4idea.GitUtil;
import git4idea.GitVcs;
import git4idea.GitWorkingTree;
import git4idea.branch.GitRebaseParams;
import git4idea.config.GitVersionSpecialty;
import git4idea.rebase.GitInteractiveRebaseEditorHandler;
import git4idea.rebase.GitRebaseEditorService;
import git4idea.rebase.GitRebaseResumeMode;
import git4idea.repo.GitRemote;
import git4idea.repo.GitRepository;
import git4idea.reset.GitResetMode;
import git4idea.workingTrees.GitWorktreeListParser;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.util.Collections.singleton;

/**
 * Easy-to-use wrapper of common native Git commands.
 * Most of them return result as {@link GitCommandResult}.
 *
 * @author Kirill Likhodedov
 */
@Singleton
@ServiceImpl
public class GitImpl implements Git {

  private static final Logger LOG = Logger.getInstance(Git.class);
  private static final String HOOK_STDIN_FILE_PREFIX = "git-hook-stdin-";
  private static final String HOOK_STDIN_FILE_SUFFIX = ".txt";

  public GitImpl() {
  }

  /**
   * Calls 'git init' on the specified directory.
   */
  @Nonnull
  @Override
  public GitCommandResult init(@Nonnull Project project, @Nonnull VirtualFile root, @Nonnull GitLineHandlerListener... listeners) {
    GitLineHandler h = new GitLineHandler(project, root, GitCommand.INIT);
    for (GitLineHandlerListener listener : listeners) {
      h.addLineListener(listener);
    }
    h.setSilent(false);
    h.setStdoutSuppressed(false);
    return run(h);
  }

  /**
   * <p>Queries Git for the unversioned files in the given paths. </p>
   * <p>Ignored files are left ignored, i. e. no information is returned about them (thus this method may also be used as a
   * ignored files checker.</p>
   *
   * @param files files that are to be checked for the unversioned files among them.
   *              <b>Pass <code>null</code> to query the whole repository.</b>
   * @return Unversioned not ignored files from the given scope.
   */
  @Override
  @Nonnull
  public Set<VirtualFile> untrackedFiles(@Nonnull Project project,
                                         @Nonnull VirtualFile root,
                                         @Nullable Collection<VirtualFile> files) throws VcsException {
    final Set<VirtualFile> untrackedFiles = new HashSet<>();

    if (files == null) {
      untrackedFiles.addAll(untrackedFilesNoChunk(project, root, null));
    }
    else {
      for (List<String> relativePaths : VcsFileUtil.chunkFiles(root, files)) {
        untrackedFiles.addAll(untrackedFilesNoChunk(project, root, relativePaths));
      }
    }

    return untrackedFiles;
  }

  @Override
  @Nonnull
  public Set<FilePath> ignoredFilePaths(@Nonnull Project project, @Nonnull VirtualFile root) throws VcsException {
    final Set<FilePath> ignoredFilePaths = new HashSet<>();
    GitSimpleHandler h = new GitSimpleHandler(project, root, GitCommand.LS_FILES);
    h.setSilent(true);
    h.addParameters("--others", "--ignored", "--exclude-standard", "-z");
    h.endOptions();
    final String output = h.run();
    if (!StringUtil.isEmptyOrSpaces(output)) {
      for (String relPath : output.split("\u0000")) {
        if (!relPath.isEmpty()) {
          // Use path-based FilePath (not VirtualFile-based) so files not in the VFS are still tracked
          ignoredFilePaths.add(VcsUtil.getFilePath(root, relPath, false));
        }
      }
    }
    return ignoredFilePaths;
  }

  // relativePaths are guaranteed to fit into command line length limitations.
  @Override
  @Nonnull
  public Collection<VirtualFile> untrackedFilesNoChunk(@Nonnull Project project,
                                                       @Nonnull VirtualFile root,
                                                       @Nullable List<String> relativePaths) throws VcsException {
    final Set<VirtualFile> untrackedFiles = new HashSet<>();
    GitSimpleHandler h = new GitSimpleHandler(project, root, GitCommand.LS_FILES);
    h.setSilent(true);
    h.addParameters("--exclude-standard", "--others", "-z");
    h.endOptions();
    if (relativePaths != null) {
      h.addParameters(relativePaths);
    }

    final String output = h.run();
    if (StringUtil.isEmptyOrSpaces(output)) {
      return untrackedFiles;
    }

    for (String relPath : output.split("\u0000")) {
      VirtualFile f = root.findFileByRelativePath(relPath);
      if (f == null) {
        // files was created on disk, but VirtualFile hasn't yet been created,
        // when the GitChangeProvider has already been requested about changes.
        LOG.info(String.format("VirtualFile for path [%s] is null", relPath));
      }
      else {
        untrackedFiles.add(f);
      }
    }

    return untrackedFiles;
  }

  @Override
  @Nonnull
  public GitCommandResult clone(@Nonnull final Project project,
                                @Nonnull final Path parentDirectory,
                                @Nonnull final String url,
                                @Nullable final String puttyKey,
                                @Nonnull final String clonedDirectoryName,
                                @Nullable final GitShallowCloneOptions shallowCloneOptions,
                                @Nonnull final GitLineHandlerListener... listeners) {
    return run(() ->
               {
                 GitLineHandler handler = new GitLineHandler(project, parentDirectory, GitCommand.CLONE);
                 handler.setStdoutSuppressed(false);
                 handler.setUrl(url);
                 handler.addParameters("--progress");
                 if (shallowCloneOptions != null) {
                   Integer depth = shallowCloneOptions.getDepth();
                   if (depth != null) {
                     handler.addParameters("--depth=" + depth);
                   }
                 }
                 handler.addParameters(url);
                 handler.setPuttyKey(puttyKey);
                 handler.endOptions();
                 handler.addParameters(clonedDirectoryName);
                 addListeners(handler, listeners);
                 return handler;
               });
  }

  @Nonnull
  @Override
  public GitCommandResult config(@Nonnull GitRepository repository, String... params) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CONFIG);
    h.addParameters(params);
    return run(h);
  }

  @Nonnull
  @Override
  public GitCommandResult diff(@Nonnull GitRepository repository, @Nonnull List<String> parameters, @Nonnull String range) {
    final GitLineHandler diff = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.DIFF);
    diff.addParameters(parameters);
    diff.addParameters(range);
    diff.setStdoutSuppressed(true);
    diff.setStderrSuppressed(true);
    diff.setSilent(true);
    return run(diff);
  }

  @Nonnull
  @Override
  public GitCommandResult checkAttr(@Nonnull final GitRepository repository,
                                    @Nonnull final Collection<String> attributes,
                                    @Nonnull Collection<VirtualFile> files) {
    List<List<String>> listOfPaths = VcsFileUtil.chunkFiles(repository.getRoot(), files);
    return runAll(ContainerUtil.map(listOfPaths, (Function<List<String>, Supplier<GitCommandResult>>)relativePaths -> () ->
    {
      final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CHECK_ATTR);
      h.addParameters(new ArrayList<>(attributes));
      h.endOptions();
      h.addParameters(relativePaths);
      return run(h);
    }));
  }

  @Nonnull
  @Override
  public GitCommandResult stashSave(@Nonnull GitRepository repository, @Nonnull String message) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.STASH);
    h.addParameters("save");
    h.addParameters(message);
    return run(h);
  }

  @Nonnull
  @Override
  public GitCommandResult stashPop(@Nonnull GitRepository repository, @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.STASH);
    handler.addParameters("pop");
    addListeners(handler, listeners);
    return run(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult merge(@Nonnull GitRepository repository,
                                @Nonnull String branchToMerge,
                                @Nullable List<String> additionalParams,
                                @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler mergeHandler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.MERGE);
    mergeHandler.setSilent(false);
    mergeHandler.addParameters(branchToMerge);
    if (additionalParams != null) {
      mergeHandler.addParameters(additionalParams);
    }
    for (GitLineHandlerListener listener : listeners) {
      mergeHandler.addLineListener(listener);
    }
    return run(mergeHandler);
  }


  /**
   * {@code git checkout &lt;reference&gt;} <br/>
   * {@code git checkout -b &lt;newBranch&gt; &lt;reference&gt;}
   */
  @Nonnull
  @Override
  public GitCommandResult checkout(@Nonnull GitRepository repository,
                                   @Nonnull String reference,
                                   @Nullable String newBranch,
                                   boolean force,
                                   boolean detach,
                                   @Nonnull GitLineHandlerListener... listeners) {
    return checkout(repository, reference, newBranch, force, detach, false, false, listeners);
  }

  /**
   * {@code git checkout <reference>} <br/>
   * {@code git checkout -b <newBranch> <reference>} <br/>
   * or withReset<br/>
   * {@code git checkout -B <newBranch> <reference>}
   */
  @Nonnull
  @Override
  public GitCommandResult checkout(@Nonnull GitRepository repository,
                                   @Nonnull String reference,
                                   @Nullable String newBranch,
                                   boolean force,
                                   boolean detach,
                                   boolean withReset,
                                   boolean ignoreOtherWorktrees,
                                   @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CHECKOUT);
    h.setSilent(false);
    h.setStdoutSuppressed(false);
    if (force) {
      h.addParameters("--force");
    }
    if (ignoreOtherWorktrees) {
      h.addParameters("--ignore-other-worktrees");
    }
    if (newBranch == null) { // simply checkout
      h.addParameters(detach ? reference + "^0" : reference); // we could use `--detach` here, but it is supported only since 1.7.5.
    }
    else { // checkout reference as new branch
      h.addParameters(withReset ? "-B" : "-b", newBranch, reference);
    }
    h.endOptions();
    for (GitLineHandlerListener listener : listeners) {
      h.addLineListener(listener);
    }
    return run(h);
  }

  /**
   * {@code git checkout -b &lt;branchName&gt;}
   */
  @Nonnull
  @Override
  public GitCommandResult checkoutNewBranch(@Nonnull GitRepository repository,
                                            @Nonnull String branchName,
                                            @Nullable GitLineHandlerListener listener) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CHECKOUT.readLockingCommand());
    h.setSilent(false);
    h.setStdoutSuppressed(false);
    h.addParameters("-b");
    h.addParameters(branchName);
    if (listener != null) {
      h.addLineListener(listener);
    }
    return run(h);
  }

  @Nonnull
  @Override
  public GitCommandResult createNewTag(@Nonnull GitRepository repository,
                                       @Nonnull String tagName,
                                       @Nullable GitLineHandlerListener listener,
                                       @Nonnull String reference) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.TAG);
    h.setSilent(false);
    h.addParameters(tagName);
    if (!reference.isEmpty()) {
      h.addParameters(reference);
    }
    if (listener != null) {
      h.addLineListener(listener);
    }
    return run(h);
  }

  /**
   * {@code git branch -d <reference>} or {@code git branch -D <reference>}
   */
  @Nonnull
  @Override
  public GitCommandResult branchDelete(@Nonnull GitRepository repository,
                                       @Nonnull String branchName,
                                       boolean force,
                                       @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.BRANCH);
    h.setSilent(false);
    h.setStdoutSuppressed(false);
    h.addParameters(force ? "-D" : "-d");
    h.addParameters(branchName);
    for (GitLineHandlerListener listener : listeners) {
      h.addLineListener(listener);
    }
    return run(h);
  }

  /**
   * Get branches containing the commit.
   * {@code git branch --contains <commit>}
   */
  @Override
  @Nonnull
  public GitCommandResult branchContains(@Nonnull GitRepository repository, @Nonnull String commit) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.BRANCH);
    h.addParameters("--contains", commit);
    return run(h);
  }

  @Override
  @Nonnull
  public GitCommandResult branchCreate(@Nonnull GitRepository repository, @Nonnull String branchName, @Nonnull String startPoint) {
    return branchCreate(repository, branchName, startPoint, false);
  }

  @Override
  @Nonnull
  public GitCommandResult branchCreate(@Nonnull GitRepository repository,
                                       @Nonnull String branchName,
                                       @Nonnull String startPoint,
                                       boolean force) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.BRANCH);
    h.setSilent(false);
    h.setStdoutSuppressed(false);
    if (force) {
      h.addParameters("-f");
    }
    h.addParameters(branchName);
    h.addParameters(startPoint);
    return run(h);
  }

  @Nonnull
  @Override
  public GitCommandResult renameBranch(@Nonnull GitRepository repository,
                                       @Nonnull String currentName,
                                       @Nonnull String newName,
                                       @Nonnull GitLineHandlerListener... listeners) {
    GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.BRANCH);
    h.setStdoutSuppressed(false);
    h.addParameters("-m", currentName, newName);
    return run(h);
  }

  @Override
  @Nonnull
  public GitCommandResult reset(@Nonnull GitRepository repository,
                                @Nonnull GitResetMode mode,
                                @Nonnull String target,
                                @Nonnull GitLineHandlerListener... listeners) {
    return reset(repository, mode, target, null, listeners);
  }

  @Override
  @Nonnull
  public GitCommandResult reset(@Nonnull GitRepository repository,
                                @Nonnull GitResetMode mode,
                                @Nonnull String target,
                                @Nullable String reflogMessage,
                                @Nonnull GitLineHandlerListener... listeners) {
    return reset(repository, mode.getArgument(), target, reflogMessage, listeners);
  }

  @Override
  @Nonnull
  public GitCommandResult resetMerge(@Nonnull GitRepository repository, @Nullable String revision) {
    return reset(repository, "--merge", revision, null);
  }

  @Nonnull
  private static GitCommandResult reset(@Nonnull GitRepository repository,
                                        @Nonnull String argument,
                                        @Nullable String target,
                                        @Nullable String reflogMessage,
                                        @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.RESET);
    handler.addParameters(argument);
    if (target != null) {
      handler.addParameters(target);
    }
    if (reflogMessage != null) {
      handler.addCustomEnvironmentVariable(GitCommand.GIT_REFLOG_ACTION_ENV, reflogMessage);
    }
    addListeners(handler, listeners);
    return run(handler);
  }

  /**
   * Returns the last (tip) commit on the given branch.<br/>
   * {@code git rev-list -1 <branchName>}
   */
  @Nonnull
  @Override
  public GitCommandResult tip(@Nonnull GitRepository repository, @Nonnull String branchName) {
    final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.REV_LIST);
    h.addParameters("-1");
    h.addParameters(branchName);
    return run(h);
  }

  @Override
  @Nonnull
  public GitCommandResult push(@Nonnull GitRepository repository,
                               @Nonnull String remote,
                               @Nullable String url,
                               @Nullable String puttyKey,
                               @Nonnull String spec,
                               boolean updateTracking,
                               @Nonnull GitLineHandlerListener... listeners) {
    return doPush(repository, remote, puttyKey, singleton(url), spec, List.of(), updateTracking, false, null, listeners);
  }

  @Override
  @Nonnull
  public GitCommandResult push(@Nonnull GitRepository repository,
                               @Nonnull GitRemote remote,
                               @Nonnull String spec,
                               @Nonnull List<String> forceParameters,
                               boolean updateTracking,
                               boolean skipHook,
                               @Nullable String tagMode,
                               GitLineHandlerListener... listeners) {
    return doPush(repository,
                  remote.getName(),
                  remote.getPuttyKeyFile(),
                  remote.getPushUrls(),
                  spec,
                  forceParameters,
                  updateTracking,
                  skipHook,
                  tagMode,
                  listeners);
  }

  @Nonnull
  private GitCommandResult doPush(@Nonnull final GitRepository repository,
                                  @Nonnull final String remoteName,
                                  @Nullable String puttyKey,
                                  @Nonnull final Collection<String> remoteUrls,
                                  @Nonnull final String spec,
                                  @Nonnull final List<String> forceParameters,
                                  final boolean updateTracking,
                                  boolean skipHook,
                                  @Nullable final String tagMode,
                                  @Nonnull final GitLineHandlerListener... listeners) {
    return runCommand(() ->
                      {
                        final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.PUSH);
                        h.setUrls(remoteUrls);
                        h.setPuttyKey(puttyKey);
                        h.setSilent(false);
                        h.setStdoutSuppressed(false);
                        addListeners(h, listeners);
                        h.addProgressParameter();
                        h.addParameters("--porcelain");
                        h.addParameters(remoteName);
                        h.addParameters(spec);
                        if (updateTracking) {
                          h.addParameters("--set-upstream");
                        }
                        h.addParameters(forceParameters);
                        if (tagMode != null) {
                          h.addParameters(tagMode);
                        }
                        if (skipHook) {
                          h.addParameters("--no-verify");
                        }
                        return h;
                      });
  }

  @Nonnull
  @Override
  public GitCommandResult show(@Nonnull GitRepository repository, @Nonnull String... params) {
    final GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.SHOW);
    handler.addParameters(params);
    return run(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult cherryPick(@Nonnull GitRepository repository,
                                     @Nonnull String hash,
                                     boolean autoCommit,
                                     @Nonnull GitLineHandlerListener... listeners) {
    final GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CHERRY_PICK);
    handler.addParameters("-x");
    if (!autoCommit) {
      handler.addParameters("-n");
    }
    handler.addParameters(hash);
    addListeners(handler, listeners);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    return run(handler);
  }

  @Nonnull
  @Override
  public GitCommandResult getUnmergedFiles(@Nonnull GitRepository repository) {
    GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.LS_FILES);
    h.addParameters("--unmerged");
    h.setSilent(true);
    return run(h);
  }

  /**
   * Fetch remote branch
   * {@code git fetch <remote> <params>}
   */
  @Override
  @Nonnull
  public GitCommandResult fetch(@Nonnull final GitRepository repository,
                                @Nonnull final GitRemote remote,
                                @Nonnull final List<GitLineHandlerListener> listeners,
                                final String... params) {
    return fetch(repository, remote, listeners, null, null, params);
  }

  @Nonnull
  public GitCommandResult fetch(@Nonnull final GitRepository repository,
                                @Nonnull final GitRemote remote,
                                @Nonnull final List<GitLineHandlerListener> listeners,
                                @Nullable AuthenticationGate authenticationGate,
                                @Nullable AuthenticationMode authenticationMode,
                                final String... params) {
    return runCommand(() ->
                      {
                        final GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.FETCH);
                        if (authenticationGate != null) {
                          h.setAuthenticationGate(authenticationGate);
                        }
                        if (authenticationMode != null) {
                          h.setIgnoreAuthenticationMode(authenticationMode);
                        }
                        h.setSilent(false);
                        h.setStdoutSuppressed(false);
                        h.setUrls(remote.getUrls());
                        h.setPuttyKey(remote.getPuttyKeyFile());
                        h.addParameters(remote.getName());
                        h.addParameters(params);
                        h.addProgressParameter();
                        GitVcs vcs = GitVcs.getInstance(repository.getProject());
                        if (vcs != null && GitVersionSpecialty.SUPPORTS_FETCH_PRUNE.existsIn(vcs.getVersion())) {
                          h.addParameters("--prune");
                        }
                        addListeners(h, listeners);
                        return h;
                      });
  }

  @Nonnull
  @Override
  public GitCommandResult addRemote(@Nonnull GitRepository repository, @Nonnull String name, @Nonnull String url) {
    GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.REMOTE);
    h.addParameters("add", name, url);
    return run(h);
  }

  @Nonnull
  @Override
  public GitCommandResult lsRemote(@Nonnull final Project project, @Nonnull final Path workingDir, @Nonnull final String url) {
    return doLsRemote(project, workingDir, url, singleton(url));
  }

  @Nonnull
  @Override
  public GitCommandResult lsRemote(@Nonnull Project project,
                                   @Nonnull VirtualFile workingDir,
                                   @Nonnull GitRemote remote,
                                   String... additionalParameters) {
    return doLsRemote(project, workingDir.toNioPath(), remote.getName(), remote.getUrls(), additionalParameters);
  }

  @Nonnull
  @Override
  public GitCommandResult remotePrune(@Nonnull final GitRepository repository, @Nonnull final GitRemote remote) {
    return run(() ->
               {
                 GitLineHandler h =
                   new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.REMOTE.writeLockingCommand());
                 h.setStdoutSuppressed(false);
                 h.addParameters("prune");
                 h.addParameters(remote.getName());
                 h.setUrls(remote.getUrls());
                 return h;
               });
  }

  @Nonnull
  @Override
  public GitCommandResult rebase(@Nonnull GitRepository repository,
                                 @Nonnull GitRebaseParams parameters,
                                 @Nonnull GitLineHandlerListener... listeners) {
    Project project = repository.getProject();
    VirtualFile root = repository.getRoot();
    GitLineHandler handler = new GitLineHandler(project, root, GitCommand.REBASE);
    handler.addParameters(parameters.asCommandLineArguments());
    addListeners(handler, listeners);
    return parameters.isInteractive() ? runWithEditor(project, root, handler, true) : run(handler);
  }

  @Nonnull
  @Override
  public GitCommandResult rebaseAbort(@Nonnull GitRepository repository, @Nonnull GitLineHandlerListener... listeners) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.REBASE);
    handler.addParameters("--abort");
    addListeners(handler, listeners);
    return run(handler);
  }

  @Nonnull
  @Override
  public GitCommandResult rebaseContinue(@Nonnull GitRepository repository, @Nonnull GitLineHandlerListener... listeners) {
    return rebaseResume(repository, GitRebaseResumeMode.CONTINUE, listeners);
  }

  @Nonnull
  @Override
  public GitCommandResult rebaseSkip(@Nonnull GitRepository repository, @Nonnull GitLineHandlerListener... listeners) {
    return rebaseResume(repository, GitRebaseResumeMode.SKIP, listeners);
  }

  @Nonnull
  @Override
  public GitCommandResult revert(@Nonnull GitRepository repository,
                                 @Nonnull String commit,
                                 boolean autoCommit,
                                 @Nonnull GitLineHandlerListener... listeners) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.REVERT);
    handler.addParameters(commit);
    if (!autoCommit) {
      handler.addParameters("--no-commit");
    }
    addListeners(handler, listeners);
    return runCommand(handler);
  }

  @Nonnull
  private GitCommandResult rebaseResume(@Nonnull GitRepository repository,
                                        @Nonnull GitRebaseResumeMode rebaseMode,
                                        @Nonnull GitLineHandlerListener[] listeners) {
    Project project = repository.getProject();
    VirtualFile root = repository.getRoot();
    GitLineHandler handler = new GitLineHandler(project, root, GitCommand.REBASE);
    handler.addParameters(rebaseMode.asCommandLineArgument());
    addListeners(handler, listeners);
    return runWithEditor(project, root, handler, false);
  }

  @Nonnull
  private GitCommandResult runWithEditor(@Nonnull Project project,
                                         @Nonnull VirtualFile root,
                                         @Nonnull GitLineHandler handler,
                                         boolean commitListAware) {
    GitInteractiveRebaseEditorHandler editor = configureEditor(project, root, handler, commitListAware);
    try {
      GitCommandResult result = run(handler);
      return editor.wasEditorCancelled() ? toCancelledResult(result) : result;
    }
    finally {
      editor.close();
    }
  }

  @Nonnull
  private static GitCommandResult toCancelledResult(@Nonnull GitCommandResult result) {
    int exitCode = result.getExitCode() == 0 ? 1 : result.getExitCode();
    return new GitCommandResult(false, exitCode, result.getErrorOutput(), result.getOutput(), result.getException()) {
      @Override
      public boolean cancelled() {
        return true;
      }
    };
  }

  @Nonnull
  protected GitInteractiveRebaseEditorHandler configureEditor(@Nonnull Project project,
                                                              @Nonnull VirtualFile root,
                                                              @Nonnull GitLineHandler handler,
                                                              boolean commitListAware) {
    GitRebaseEditorService service = GitRebaseEditorService.getInstance();
    GitInteractiveRebaseEditorHandler editor = new GitInteractiveRebaseEditorHandler(service, project, root, handler);
    if (!commitListAware) {
      editor.setRebaseEditorShown();
    }
    service.configureHandler(handler, editor.getHandlerNo());
    return editor;
  }

  @Nonnull
  private static GitCommandResult doLsRemote(@Nonnull final Project project,
                                             @Nonnull final Path workingDir,
                                             @Nonnull final String remoteId,
                                             @Nonnull final Collection<String> authenticationUrls,
                                             final String... additionalParameters) {
    return run(() ->
               {
                 GitLineHandler h = new GitLineHandler(project, workingDir, GitCommand.LS_REMOTE);
                 h.addParameters(additionalParameters);
                 h.addParameters(remoteId);
                 h.setUrls(authenticationUrls);
                 return h;
               });
  }

  private static void addListeners(@Nonnull GitLineHandler handler, @Nonnull GitLineHandlerListener... listeners) {
    addListeners(handler, Arrays.asList(listeners));
  }

  private static void addListeners(@Nonnull GitLineHandler handler, @Nonnull List<GitLineHandlerListener> listeners) {
    for (GitLineHandlerListener listener : listeners) {
      handler.addLineListener(listener);
    }
  }

  private static class OutputCollector {
    final List<String> errorOutput = new ArrayList<>();
    final List<String> output = new ArrayList<>();

    public void addOutput(String text) {
      synchronized (output) {
        output.add(text);
      }
    }

    public void addErrorOutput(String text) {
      synchronized (errorOutput) {
        errorOutput.add(text);
      }
    }
  }

  @Nonnull
  private static GitCommandResult run(@Nonnull Supplier<GitLineHandler> handlerFactory) {
    return run(handlerFactory, true);
  }

  @Nonnull
  private static GitCommandResult run(@Nonnull Supplier<GitLineHandler> handlerFactory, boolean collectOutput) {
    OutputCollector output;
    final AtomicInteger exitCode = new AtomicInteger();
    final AtomicBoolean startFailed = new AtomicBoolean();
    final AtomicReference<Throwable> exception = new AtomicReference<>();

    int authAttempt = 0;
    boolean authFailed;
    boolean success;
    do {
      output = new OutputCollector();
      exitCode.set(0);
      startFailed.set(false);
      exception.set(null);

      final OutputCollector tempCollector = output;
      GitLineHandler handler = handlerFactory.get();
      handler.addLineListener(new GitLineHandlerListener() {
        @Override
        public void onLineAvailable(String line, Key outputType) {
          if (ProcessOutputTypes.STDERR == outputType || looksLikeError(line)) {
            tempCollector.addErrorOutput(line);
          }
          else if (collectOutput) {
            tempCollector.addOutput(line);
          }
        }

        @Override
        public void processTerminated(int code) {
          exitCode.set(code);
        }

        @Override
        public void startFailed(Throwable t) {
          startFailed.set(true);
          tempCollector.addErrorOutput("Failed to start Git process");
          exception.set(t);
        }
      });

      handler.runInCurrentThread(null);
      authFailed = handler.hasHttpAuthFailed();
      success = !startFailed.get() && (handler.isIgnoredErrorCode(exitCode.get()) || exitCode.get() == 0);
    }
    while (authFailed && authAttempt++ < 2);
    return new GitCommandResult(success, exitCode.get(), output.errorOutput, output.output, null);
  }

  /**
   * Runs the given {@link GitLineHandler} in the current thread and returns the {@link GitCommandResult}.
   */
  @Nonnull
  private static GitCommandResult run(@Nonnull GitLineHandler handler) {
    return run(() -> handler);
  }

  @Override
  @Nonnull
  public GitCommandResult runCommandWithoutCollectingOutput(@Nonnull GitLineHandler handler) {
    return run(() -> handler, false);
  }

  @Override
  @Nonnull
  public GitCommandResult deleteWorkingTree(@Nonnull GitRepository repository, @Nonnull GitWorkingTree tree) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    handler.setStderrSuppressed(false);
    handler.addParameters("remove");
    handler.addAbsoluteFile(tree.getPath().getNioPath());
    handler.addParameters("--force");
    return runCommand(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult deleteWorkingTreeWithoutProject(@Nonnull Path mainWorktreePath, @Nonnull GitWorkingTree tree) {
    Project defaultProject = ProjectManager.getInstance().getDefaultProject();
    GitLineHandler handler = new GitLineHandler(defaultProject, mainWorktreePath, GitCommand.WORKTREE);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    handler.setStderrSuppressed(false);
    handler.addParameters("remove");
    handler.addAbsoluteFile(tree.getPath().getNioPath());
    handler.addParameters("--force");
    return runCommand(handler);
  }

  @Override
  @Nonnull
  public List<GitWorkingTree> listWorktrees(@Nonnull GitRepository repository) throws VcsException {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.addParameters("list");
    handler.addParameters("--porcelain");

    GitCommandResult result = runCommand(handler);
    result.throwOnError();
    return new GitWorktreeListParser(repository.getRoot().toNioPath(),
                                     repository.getRepositoryFiles().getWorktreeGitDir().toNioPath())
      .parseOrEmpty(result.getOutput());
  }

  @Override
  @Nonnull
  public GitCommandResult createWorkingTree(@Nonnull GitRepository repository,
                                            @Nonnull FilePath workingTreePath,
                                            @Nonnull GitReference sourceRef,
                                            @Nullable String newBranchName,
                                            boolean force) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    handler.setStderrSuppressed(false);
    handler.addParameters("add");
    if (force) {
      handler.addParameters("--force");
    }
    if (newBranchName != null) {
      handler.addParameters("-b", newBranchName);
    }
    handler.addAbsoluteFile(workingTreePath.getNioPath());
    handler.addParameters(sourceRef instanceof GitBranch ? sourceRef.getName() : sourceRef.getFullName());
    return runCommand(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult pruneWorktrees(@Nonnull GitRepository repository) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.addParameters("prune");
    return runCommand(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult lockWorkingTree(@Nonnull GitRepository repository, @Nonnull GitWorkingTree tree) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    handler.setStderrSuppressed(false);
    handler.addParameters("lock");
    handler.addAbsoluteFile(tree.getPath().getNioPath());
    return runCommand(handler);
  }

  @Override
  @Nonnull
  public GitCommandResult unlockWorkingTree(@Nonnull GitRepository repository, @Nonnull GitWorkingTree tree) {
    GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.WORKTREE);
    handler.setSilent(false);
    handler.setStdoutSuppressed(false);
    handler.setStderrSuppressed(false);
    handler.addParameters("unlock");
    handler.addAbsoluteFile(tree.getPath().getNioPath());
    return runCommand(handler);
  }

  @Override
  @Nullable
  public Hash resolveReference(@Nonnull GitRepository repository, @Nonnull String ref) {
    VirtualFile root = repository.getRoot();
    GitLineHandler handler = new GitLineHandler(repository.getProject(), root, GitCommand.REV_PARSE);
    handler.addParameters("--verify");
    handler.addParameters(ref + "^{commit}");
    GitCommandResult result = runCommand(handler);
    String output = result.getOutputAsJoinedString();
    if (result.success()) {
      if (GitUtil.isHashString(output)) {
        return HashImpl.build(output);
      }
      else {
        LOG.error("Invalid output for git rev-parse " + ref + " in " + root + ": " + output);
        return null;
      }
    }
    else {
      LOG.debug("Reference [" + ref + "] is unknown to Git in " + root);
      return null;
    }
  }

  @Override
  @Nonnull
  public GitCommandResult runCommand(@Nonnull Supplier<GitLineHandler> handlerConstructor) {
    return run(handlerConstructor);
  }

  @Nonnull
  @Override
  public GitCommandResult runCommand(@Nonnull final GitLineHandler handler) {
    return runCommand(() -> handler);
  }

  @Nonnull
  @Override
  public GitCommandResult updateReference(@Nonnull GitRepository repository,
                                          @Nonnull String reference,
                                          @Nonnull Hash newObjectId,
                                          @Nullable String reflogMessage) {
    GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.UPDATE_REF);
    h.addParameters(reference, newObjectId.asString());
    if (reflogMessage != null) {
      h.addParameters("-m", reflogMessage);
    }
    return runCommand(h);
  }

  @Nonnull
  @Override
  public GitCommandResult getObjectType(@Nonnull GitRepository repository, @Nonnull String object) {
    GitLineHandler h = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.CAT_FILE);
    h.setSilent(true);
    h.addParameters("-t", object);
    return runCommand(h);
  }

  @Nullable
  @Override
  public GitObjectType getObjectTypeEnum(@Nonnull GitRepository repository, @Nonnull String object) {
    GitCommandResult result = getObjectType(repository, object);
    if (!result.success()) {
      return null;
    }
    String string = result.getOutputAsJoinedString();
    try {
      return GitObjectType.valueOf(StringUtil.toUpperCase(string));
    }
    catch (IllegalArgumentException e) {
      LOG.warn(e);
      return null;
    }
  }

  @Nonnull
  @Override
  public GitCommandResult runHook(@Nonnull GitRepository repository,
                                  @Nonnull String hookName,
                                  @Nonnull List<String> hookArgs,
                                  @Nonnull List<String> stdinLines) {
    // `git hook run` doesn't pass stdin to the hook through its own stdin, only through the file
    Path stdinFile;
    if (stdinLines.isEmpty()) {
      stdinFile = null;
    }
    else {
      try {
        stdinFile = Files.createTempFile(HOOK_STDIN_FILE_PREFIX, HOOK_STDIN_FILE_SUFFIX);
        Files.write(stdinFile, stdinLines, StandardCharsets.UTF_8);
      }
      catch (IOException e) {
        LOG.warn("Failed to prepare stdin file for git hook '" + hookName + "', skipping the hook", e);
        return GitCommandResult.error(GitLocalize.hookDidNotRunFailedToCreateStdinFile(hookName).get());
      }
    }

    try {
      GitLineHandler handler = new GitLineHandler(repository.getProject(), repository.getRoot(), GitCommand.HOOK);
      handler.setSilent(true);
      handler.addParameters("run");
      if (stdinFile != null) {
        handler.addParameters("--to-stdin=" + stdinFile.toAbsolutePath());
      }
      handler.addParameters(hookName);
      if (!hookArgs.isEmpty()) {
        handler.endOptions();
        handler.addParameters(hookArgs);
      }
      return runCommand(handler);
    }
    finally {
      if (stdinFile != null) {
        try {
          Files.deleteIfExists(stdinFile);
        }
        catch (IOException ignored) {
        }
      }
    }
  }

  @Nonnull
  private static GitCommandResult runAll(@Nonnull List<Supplier<GitCommandResult>> commands) {
    if (commands.isEmpty()) {
      LOG.error("List of commands should not be empty", new Exception());
      return GitCommandResult.error("Internal error");
    }
    GitCommandResult compoundResult = null;
    for (Supplier<GitCommandResult> command : commands) {
      compoundResult = GitCommandResult.merge(compoundResult, command.get());
    }
    return ObjectUtil.assertNotNull(compoundResult);
  }

  private static boolean looksLikeError(@Nonnull final String text) {
    return ContainerUtil.exists(ERROR_INDICATORS, indicator -> StringUtil.startsWithIgnoreCase(text.trim(), indicator));
  }

  // could be upper-cased, so should check case-insensitively
  public static final String[] ERROR_INDICATORS = {
    "error:",
    "remote: error",
    "fatal:",
    "Cannot",
    "Could not",
    "Interactive rebase already started",
    "refusing to pull",
    "cannot rebase:",
    "conflict",
    "unable"
  };
}
