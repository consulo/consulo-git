// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.repo;

import consulo.virtualFileSystem.VirtualFile;

public interface GitRepositoryConfigKey<T> extends GitConfigKey<T> {
    VirtualFile getRoot();
}
