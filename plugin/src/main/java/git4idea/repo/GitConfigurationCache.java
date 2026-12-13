// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.repo;

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ServiceAPI;
import consulo.annotation.component.ServiceImpl;
import consulo.application.Application;
import jakarta.inject.Singleton;

@Singleton
@ServiceAPI(ComponentScope.APPLICATION)
@ServiceImpl
public class GitConfigurationCache extends GitConfigurationCacheBase {
    public static GitConfigurationCache getInstance() {
        return Application.get().getInstance(GitConfigurationCache.class);
    }
}
