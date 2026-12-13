// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory;

import consulo.util.lang.Pair;
import git4idea.inMemory.objects.Oid;

import java.util.List;

/**
 * @param newHead       The resulting head commit
 * @param rewrittenList A mapping from the original commit to the corresponding rewritten commit
 */
public record ChainCommitsResult(Oid newHead, List<Pair<Oid, Oid>> rewrittenList) {
}
