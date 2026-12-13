// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase.interactive;

import consulo.logging.Logger;
import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.VcsShortCommitDetails;
import git4idea.branch.GitRebaseParams;
import git4idea.inMemory.objects.GitObject;
import git4idea.inMemory.objects.Oid;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public final class GitInteractiveRebaseUsingLog {
    private static final Logger LOG = Logger.getInstance(GitInteractiveRebaseUsingLog.class);

    private GitInteractiveRebaseUsingLog() {
    }

    public static GitRebaseParams.RebaseUpstream getRebaseUpstreamFor(VcsShortCommitDetails commit) {
        return getRebaseUpstreamFor(commit.getId(), commit.getParents());
    }

    public static GitRebaseParams.RebaseUpstream getRebaseUpstreamFor(GitObject.Commit commit) {
        List<Hash> parents = new ArrayList<>();
        for (Oid parent : commit.getParentsOids()) {
            parents.add(parent.toHash());
        }
        return getRebaseUpstreamFor(commit.getOid().toHash(), parents);
    }

    public static GitRebaseParams.RebaseUpstream getRebaseUpstreamFor(Hash commit, List<Hash> parents) {
        if (parents.isEmpty()) {
            return GitRebaseParams.RebaseUpstream.Root.INSTANCE;
        }
        else if (parents.size() == 1) {
            return new GitRebaseParams.RebaseUpstream.Commit(parents.get(0));
        }
        else {
            LOG.warn(new Throwable("Unexpected rebase of a merge commit: " + commit + ", parents: " +
                parents.stream().map(Object::toString).collect(Collectors.joining(" "))));
            return new GitRebaseParams.RebaseUpstream.Commit(parents.get(0));
        }
    }
}
