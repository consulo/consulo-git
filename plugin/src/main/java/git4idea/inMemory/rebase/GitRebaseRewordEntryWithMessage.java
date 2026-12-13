// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase;

import git4idea.rebase.GitRebaseEntry;

public class GitRebaseRewordEntryWithMessage extends GitRebaseEntry {
    private final String myNewMessage;

    public GitRebaseRewordEntryWithMessage(GitRebaseEntry entry, String newMessage) {
        super(entry.getAction(), entry.getCommit(), entry.getSubject());
        myNewMessage = newMessage;
    }

    public String getNewMessage() {
        return myNewMessage;
    }
}
