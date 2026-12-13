// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.repo;

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.logging.Logger;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.versionControlSystem.distributed.repository.VcsRepositoryMappingListener;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.config.GitConfigUtil;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

@Singleton
@ServiceAPI(ComponentScope.PROJECT)
@ServiceImpl
public class GitProjectConfigurationCache extends GitConfigurationCacheBase {
    private static final Logger LOG = Logger.getInstance(GitProjectConfigurationCache.class);

    public static GitProjectConfigurationCache getInstance(Project project) {
        return project.getInstance(GitProjectConfigurationCache.class);
    }

    private final Project myProject;

    @Inject
    public GitProjectConfigurationCache(Project project) {
        myProject = project;
        project.getMessageBus().connect(this).subscribe(VcsRepositoryMappingListener.class, this::clearInvalidKeys);
    }

    public Project getProject() {
        return myProject;
    }

    public @Nullable String readRepositoryConfig(VirtualFile root, String key) {
        return computeCachedValue(new RepositoryConfigKey(root, key), () -> {
            try {
                return GitConfigUtil.getValue(myProject, root, key);
            }
            catch (VcsException e) {
                LOG.warn(e);
                return null;
            }
        });
    }

    public void clearForRepo(GitRepository repository) {
        myCache.keySet().removeIf(it -> it instanceof GitRepositoryConfigKey<?> configKey && configKey.getRoot().equals(repository.getRoot()));
    }

    private void clearInvalidKeys() {
        GitRepositoryManager gitRepositoryManager = GitRepositoryManager.getInstance(myProject);
        Set<VirtualFile> activeRoots = new HashSet<>();
        for (GitRepository repository : gitRepositoryManager.getRepositories()) {
            activeRoots.add(repository.getRoot());
        }

        myCache.keySet().removeIf(it -> it instanceof GitRepositoryConfigKey<?> configKey && !activeRoots.contains(configKey.getRoot()));
    }

    public record RepositoryConfigKey(VirtualFile root, String key) implements GitRepositoryConfigKey<@Nullable String> {
        @Override
        public VirtualFile getRoot() {
            return root;
        }
    }
}
