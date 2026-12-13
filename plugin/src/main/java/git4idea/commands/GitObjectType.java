// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.commands;

import org.jspecify.annotations.Nullable;

public enum GitObjectType {
    COMMIT("commit"),
    BLOB("blob"),
    TREE("tree");

    private final String myTag;

    GitObjectType(String tag) {
        myTag = tag;
    }

    public String getTag() {
        return myTag;
    }

    public static @Nullable GitObjectType fromTag(String tag) {
        for (GitObjectType type : values()) {
            if (type.myTag.equals(tag)) {
                return type;
            }
        }
        return null;
    }
}
