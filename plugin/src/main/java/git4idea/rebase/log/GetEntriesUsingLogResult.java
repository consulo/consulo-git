// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase.log;

import java.util.List;

public sealed interface GetEntriesUsingLogResult permits GetEntriesUsingLogResult.Success, GetEntriesUsingLogResult.Failure {
    record Success(List<GitRebaseEntryGeneratedUsingLog> entries) implements GetEntriesUsingLogResult {
    }

    record Failure(FailureReason reason) implements GetEntriesUsingLogResult {
    }

    enum FailureReason {
        MERGE,
        FIXUP_SQUASH,
        UNEXPECTED_HASH,
        UNRESOLVED_HASH,
        UPDATE_REFS, // should generate an update-ref entry in the editor, which is not supported when using log
        LOG_NOT_UP_TO_DATE // the VCS log is behind the repository HEAD, so generated entries would miss recent commits
    }
}
