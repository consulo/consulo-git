// Copyright 2000-2022 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.checkin;

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.application.util.concurrent.AppExecutorUtil;
import consulo.application.util.registry.Registry;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.commit.CommitToAmend;
import consulo.versionControlSystem.distributed.commit.AmendCommitService;
import consulo.versionControlSystem.distributed.commit.RecentCommitsProvider;
import consulo.versionControlSystem.log.VcsCommitMetadata;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.GitRevisionNumber;
import git4idea.GitVcs;
import git4idea.commands.Git;
import git4idea.commands.GitCommand;
import git4idea.commands.GitLineHandler;
import git4idea.commit.GitRecentCommitsProvider;
import git4idea.config.GitVersionSpecialty;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

@Singleton
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
public class GitAmendCommitService extends AmendCommitService {
    private final CompletableFuture<RecentCommitsProvider> myRecentCommitsProvider;

    @Inject
    public GitAmendCommitService(Project project) {
        super(project);
        myRecentCommitsProvider = CompletableFuture.<RecentCommitsProvider>supplyAsync(
            () -> new GitRecentCommitsProvider(
                project,
                project,
                Registry.intValue("git.commit.recent.commits.limit", 20),
                GitRecentCommitsProvider.UserScope.ALL_USERS,
                true,
                true,
                true
            ),
            AppExecutorUtil.getAppExecutorService()
        );
    }

    @Override
    public boolean isAmendCommitSupported() {
        return true;
    }

    @Override
    public boolean isAmendSpecificCommitSupported() {
        return Registry.is("git.amend.specific.commit", true);
    }

    @Override
    public String getLastCommitMessage(VirtualFile root) throws VcsException {
        GitLineHandler h = new GitLineHandler(myProject, root, GitCommand.LOG);
        h.addParameters("--max-count=1");
        h.addParameters("--encoding=UTF-8");
        h.addParameters("--pretty=format:" + getCommitMessageFormatPattern());
        return Git.getInstance().runCommand(h).getOutputOrThrow();
    }

    @Override
    public CompletableFuture<List<CommitToAmend.Resolved>> getAmendSpecificCommitTargets(VirtualFile root) {
        List<GitRepository> repositories = GitRepositoryManager.getInstance(myProject).getRepositories();
        if (repositories.size() != 1) {
            return CompletableFuture.completedFuture(List.of());
        }
        GitRepository repo = repositories.get(0);
        return myRecentCommitsProvider
            .thenCompose(provider -> provider.getRecentCommits(repo.getRoot()))
            .thenApply(commits -> {
                List<CommitToAmend.Resolved> result = new ArrayList<>();
                for (int index = 0; index < commits.size(); index++) {
                    VcsCommitMetadata metadata = commits.get(index);
                    GitRevisionNumber hash = new GitRevisionNumber(metadata.getId().asString());
                    if (index == 0) {
                        result.add(new CommitToAmend.Last.Known(hash, metadata.getSubject()));
                    }
                    else {
                        result.add(new CommitToAmend.Specific(hash, metadata.getSubject()));
                    }
                }
                return result;
            });
    }

    private String getCommitMessageFormatPattern() {
        GitVcs vcs = GitVcs.getInstance(myProject);
        if (vcs != null && GitVersionSpecialty.STARTED_USING_RAW_BODY_IN_FORMAT.existsIn(vcs.getVersion())) {
            return "%B";
        }
        else {
            // only message: subject + body; "%-b" means that preceding line-feeds will be deleted if the body is empty
            // %s strips newlines from subject; there is no way to work around it before 1.7.2 with %B (unless parsing some fixed format)
            return "%s%n%n%-b";
        }
    }
}
