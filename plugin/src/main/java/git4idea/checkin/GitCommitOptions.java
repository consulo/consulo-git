// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
/*
 * Copyright 2013-2026 consulo.io
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package git4idea.checkin;

import consulo.util.dataholder.Key;
import consulo.versionControlSystem.change.CommitContext;
import consulo.versionControlSystem.commit.CommitToAmend;
import org.jspecify.annotations.Nullable;

import java.util.Date;

public record GitCommitOptions(
    CommitToAmend commitToAmend,
    boolean isSignOff,
    boolean isSkipHooks,
    @Nullable String commitAuthor,
    @Nullable Date commitAuthorDate,
    boolean isCleanupCommitMessage
) {
    private static final Key<Boolean> IS_COMMIT_RENAMES_SEPARATELY_KEY = Key.create("Git.Commit.IsCommitRenamesSeparately");

    public GitCommitOptions() {
        this(CommitToAmend.None.INSTANCE, false, false, null, null, false);
    }

    public static boolean isCommitRenamesSeparately(CommitContext commitContext) {
        Boolean value = commitContext.getUserData(IS_COMMIT_RENAMES_SEPARATELY_KEY);
        return value != null && value;
    }

    static void setCommitRenamesSeparately(CommitContext commitContext, boolean value) {
        commitContext.putUserData(IS_COMMIT_RENAMES_SEPARATELY_KEY, value);
    }
}
