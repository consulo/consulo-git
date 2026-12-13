// Copyright 2000-2023 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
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

import consulo.annotation.component.ComponentScope;
import consulo.annotation.component.ExtensionAPI;
import consulo.localize.LocalizeValue;
import consulo.util.lang.Couple;
import consulo.versionControlSystem.FilePath;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Extension point to force two-step committing of moved files.
 * This is necessary, when files are heavily modified and git rename detection might fail to detect renames.
 * 4ex: if files were converted from one programming language to another.
 * <p>
 * This will create two commits: commit with explicit file movements,
 * and commit with content modifications in these files and the rest of affected files
 */
@ExtensionAPI(ComponentScope.PROJECT)
public abstract class GitCheckinExplicitMovementProvider {
    public abstract boolean isEnabled();

    /**
     * @return Text for checkbox in commit options
     */
    public abstract LocalizeValue getDescription();

    /**
     * @return commit message for the commit with movements
     */
    public abstract String getCommitMessage(String originalCommitMessage);

    /**
     * This method could be called several times per commit operation. For instance, to update commit options UI so that it reflects current
     * local changes state. Use {@link #afterMovementsCommitted(List)} to perform after-commit cleanup if necessary.
     *
     * @return file movements, that should be committed explicitly
     */
    public abstract Collection<Movement> collectExplicitMovements(List<FilePath> beforePaths, List<FilePath> afterPaths);

    /**
     * Notifies that commit with explicit movements was created
     */
    public void afterMovementsCommitted(List<Couple<FilePath>> movedPaths) {
    }

    public static class Movement {
        private final FilePath myBeforePath;
        private final FilePath myAfterPath;

        public Movement(FilePath beforePath, FilePath afterPath) {
            myBeforePath = beforePath;
            myAfterPath = afterPath;
        }

        public FilePath getBefore() {
            return myBeforePath;
        }

        public FilePath getAfter() {
            return myAfterPath;
        }

        @Override
        public boolean equals(@Nullable Object o) {
            if (this == o) {
                return true;
            }
            if (o == null || getClass() != o.getClass()) {
                return false;
            }
            Movement movement = (Movement) o;
            return Objects.equals(myBeforePath, movement.myBeforePath) &&
                Objects.equals(myAfterPath, movement.myAfterPath);
        }

        @Override
        public int hashCode() {
            return Objects.hash(myBeforePath, myAfterPath);
        }
    }
}
