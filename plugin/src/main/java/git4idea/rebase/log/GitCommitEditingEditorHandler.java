// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase.log;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

public final class GitCommitEditingEditorHandler {
    private GitCommitEditingEditorHandler() {
    }

    public static <T> List<Integer> indicesByPredicate(List<? extends T> list, Predicate<? super T> predicate) {
        List<Integer> result = new ArrayList<>();
        for (int index = 0; index < list.size(); index++) {
            if (predicate.test(list.get(index))) {
                result.add(index);
            }
        }
        return result;
    }
}
