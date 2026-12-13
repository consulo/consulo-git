// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase;

import consulo.versionControlSystem.log.VcsCommitMetadata;
import org.jspecify.annotations.Nullable;

public class GitRebaseEntryWithDetails extends GitRebaseEntry {
    private final GitRebaseEntry myEntry;
    private final VcsCommitMetadata myCommitDetails;

    public GitRebaseEntryWithDetails(GitRebaseEntry entry, VcsCommitMetadata commitDetails) {
        super(entry.getAction(), entry.getCommit(), entry.getSubject());
        myEntry = entry;
        myCommitDetails = commitDetails;
    }

    public GitRebaseEntry getEntry() {
        return myEntry;
    }

    public VcsCommitMetadata getCommitDetails() {
        return myCommitDetails;
    }

    public static @Nullable String getFullCommitMessage(GitRebaseEntry entry) {
        return entry instanceof GitRebaseEntryWithDetails withDetails ? withDetails.getCommitDetails().getFullMessage() : null;
    }
}
