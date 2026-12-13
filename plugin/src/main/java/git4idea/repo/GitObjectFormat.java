// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.repo;

import org.jspecify.annotations.Nullable;

public enum GitObjectFormat {
    SHA1("sha1", 40),
    SHA256("sha256", 64);

    private final String myValue;
    private final int myHexSize;

    GitObjectFormat(String value, int hexSize) {
        myValue = value;
        myHexSize = hexSize;
    }

    public String getValue() {
        return myValue;
    }

    public int getHexSize() {
        return myHexSize;
    }

    public static GitObjectFormat parse(@Nullable String value) {
        if (value == null) {
            return SHA1;
        }
        GitObjectFormat format = parseOrNull(value);
        if (format == null) {
            throw new IllegalArgumentException("Unknown object format: " + value);
        }
        return format;
    }

    public static @Nullable GitObjectFormat parseOrNull(String value) {
        for (GitObjectFormat format : values()) {
            if (format.myValue.equals(value)) {
                return format;
            }
        }
        return null;
    }
}
