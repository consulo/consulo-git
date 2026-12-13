// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.repo;

import consulo.disposer.Disposable;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public abstract class GitConfigurationCacheBase implements Disposable {
    protected final Map<GitConfigKey<?>, Optional<?>> myCache = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public <T> T computeCachedValue(GitConfigKey<T> configKey, Supplier<T> computeValue) {
        Optional<?> cached = myCache.get(configKey);
        if (cached != null) {
            return (T) cached.orElse(null);
        }
        Optional<?> computed = Optional.ofNullable(computeValue.get());
        Optional<?> existing = myCache.putIfAbsent(configKey, computed);
        return (T) (existing != null ? existing : computed).orElse(null);
    }

    public void clearCache() {
        myCache.clear();
    }

    @Override
    public void dispose() {
        clearCache();
    }
}
