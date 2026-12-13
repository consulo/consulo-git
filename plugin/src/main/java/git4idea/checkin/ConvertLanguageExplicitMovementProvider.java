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

import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.util.dataholder.Key;
import consulo.util.lang.Couple;
import consulo.versionControlSystem.FilePath;
import consulo.virtualFileSystem.VirtualFile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public abstract class ConvertLanguageExplicitMovementProvider extends GitCheckinExplicitMovementProvider {
    private final String mySourceLanguageExtension;
    private final String myTargetLanguageExtension;
    private final Key<String> myUserDataKey;

    protected ConvertLanguageExplicitMovementProvider(
        String sourceLanguageExtension,
        String targetLanguageExtension,
        Key<String> userDataKey
    ) {
        mySourceLanguageExtension = sourceLanguageExtension;
        myTargetLanguageExtension = targetLanguageExtension;
        myUserDataKey = userDataKey;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public LocalizeValue getDescription() {
        return GitLocalize.convertLanguageExtraCommitDescription(mySourceLanguageExtension, myTargetLanguageExtension);
    }

    @Override
    public String getCommitMessage(String originalCommitMessage) {
        return GitLocalize.convertLanguageExtraCommitCommitMessage(mySourceLanguageExtension, myTargetLanguageExtension).get();
    }

    @Override
    public Collection<Movement> collectExplicitMovements(List<FilePath> beforePaths, List<FilePath> afterPaths) {
        String sourceSuffix = "." + mySourceLanguageExtension;
        String targetSuffix = "." + myTargetLanguageExtension;
        boolean beforeWasSourceLanguage = beforePaths.stream().anyMatch(it -> it.getPath().endsWith(sourceSuffix));
        boolean afterWasTargetLanguage = afterPaths.stream().anyMatch(it -> it.getPath().endsWith(targetSuffix));
        if (!beforeWasSourceLanguage || !afterWasTargetLanguage) {
            return List.of();
        }

        List<Movement> movedChanges = new ArrayList<>();
        for (FilePath after : afterPaths) {
            VirtualFile afterFile = after.getVirtualFile();
            String pathBeforeConversion = afterFile != null ? afterFile.getUserData(myUserDataKey) : null;
            if (pathBeforeConversion == null) {
                continue;
            }
            FilePath before = null;
            for (FilePath it : beforePaths) {
                if (it.getPath().equals(pathBeforeConversion)) {
                    before = it;
                    break;
                }
            }
            if (before == null) {
                continue;
            }
            movedChanges.add(new Movement(before, after));
        }

        // avoid processing huge changes
        if (beforePaths.size() > 1000) {
            return movedChanges;
        }
        Set<Movement> existing = new HashSet<>(movedChanges);
        Map<String, FilePath> map = new HashMap<>();
        for (FilePath before : beforePaths) {
            String path = before.getPath();
            if (!path.endsWith(sourceSuffix)) {
                continue;
            }
            map.put(path.substring(0, path.length() - mySourceLanguageExtension.length()) + myTargetLanguageExtension, before);
        }
        for (FilePath after : afterPaths) {
            FilePath before = map.get(after.getPath());
            if (before == null) {
                continue;
            }
            Movement movement = new Movement(before, after);
            if (existing.contains(movement)) {
                continue;
            }
            movedChanges.add(movement);
        }
        return movedChanges;
    }

    @Override
    public void afterMovementsCommitted(List<Couple<FilePath>> movedPaths) {
        for (Couple<FilePath> it : movedPaths) {
            VirtualFile file = it.getSecond().getVirtualFile();
            if (file != null) {
                file.putUserData(myUserDataKey, null);
            }
        }
    }
}
