// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase.log;

import consulo.versionControlSystem.log.VcsLogData;
import git4idea.rebase.GitRebaseEntry;

import java.util.List;

public sealed interface RebaseEntriesSource permits RebaseEntriesSource.Entries, RebaseEntriesSource.LogData {
    record Entries(List<? extends GitRebaseEntry> entries) implements RebaseEntriesSource {
    }

    record LogData(VcsLogData logData) implements RebaseEntriesSource {
    }
}
