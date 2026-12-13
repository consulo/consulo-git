// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase.log;

import consulo.versionControlSystem.log.VcsCommitMetadata;
import git4idea.GitUtil;
import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.GitRebaseEntryWithDetails;

public class GitRebaseEntryGeneratedUsingLog extends GitRebaseEntryWithDetails {
    public GitRebaseEntryGeneratedUsingLog(VcsCommitMetadata details) {
        super(new GitRebaseEntry(Action.PICK.INSTANCE, details.getId().asString(), details.getSubject().stripLeading()), details);
    }

    public boolean equalsWithReal(GitRebaseEntry realEntry) {
        if (GitUtil.isPossibleHash(realEntry.getCommit())) {
            return getAction() == realEntry.getAction()
                && (getCommit().startsWith(realEntry.getCommit()) || realEntry.getCommit().startsWith(getCommit()));
        }
        else {
            return false;
        }
    }
}
