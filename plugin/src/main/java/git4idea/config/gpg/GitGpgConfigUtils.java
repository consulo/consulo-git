// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.config.gpg;

import consulo.logging.Logger;
import consulo.project.Project;
import consulo.versionControlSystem.VcsException;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.config.GitConfigUtil;
import git4idea.repo.GitProjectConfigurationCache;
import git4idea.repo.GitRepository;
import org.jspecify.annotations.Nullable;

public final class GitGpgConfigUtils {
    private static final Logger LOG = Logger.getInstance(GitConfigUtil.class);

    private GitGpgConfigUtils() {
    }

    public static boolean isGpgSignEnabledCached(GitRepository repository) {
        return Boolean.TRUE.equals(GitConfigUtil.getBooleanValue(
            GitProjectConfigurationCache.getInstance(repository.getProject())
                .readRepositoryConfig(repository.getRoot(), GitConfigUtil.GPG_COMMIT_SIGN)
        ));
    }

    public static boolean isGpgSignEnabled(Project project, VirtualFile root) {
        try {
            return Boolean.TRUE.equals(GitConfigUtil.getBooleanValue(GitConfigUtil.getValue(project, root, GitConfigUtil.GPG_COMMIT_SIGN)));
        }
        catch (VcsException e) {
            LOG.warn("Cannot get " + GitConfigUtil.GPG_COMMIT_SIGN + " config value", e);
            return false;
        }
    }

    public static @Nullable String getGpgSignKeyCached(GitRepository repository) {
        return GitProjectConfigurationCache.getInstance(repository.getProject())
            .readRepositoryConfig(repository.getRoot(), GitConfigUtil.GPG_COMMIT_SIGN_KEY);
    }
}
