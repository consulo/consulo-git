// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase;

public enum InMemoryRebaseOrigin {
    INTERACTIVE_REBASE,
    SQUASH,
    DROP,
    AMEND_COMMIT
}
