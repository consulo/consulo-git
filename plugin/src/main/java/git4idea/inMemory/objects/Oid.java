// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.objects;

import consulo.versionControlSystem.log.Hash;
import consulo.versionControlSystem.log.base.HashImpl;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Represents a Git object id.
 */
public final class Oid {
    private final byte[] myBytes;

    private Oid(byte[] bytes) {
        myBytes = bytes;
    }

    public static Oid fromByteArray(byte[] bytes) {
        return new Oid(bytes.clone());
    }

    public static Oid fromHex(String hexString) {
        if (hexString.length() % 2 != 0) {
            throw new IllegalArgumentException("Expected even-length hex object id, got " + hexString.length());
        }

        byte[] bytes = new byte[hexString.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hexString.substring(i * 2, i * 2 + 2), 16);
        }
        return new Oid(bytes);
    }

    public static Oid fromHash(Hash hash) {
        return fromHex(hash.asString());
    }

    public String hex() {
        StringBuilder builder = new StringBuilder(myBytes.length * 2);
        for (byte b : myBytes) {
            builder.append(String.format("%02x", b));
        }
        return builder.toString();
    }

    public byte[] toByteArray() {
        return myBytes.clone();
    }

    public Hash toHash() {
        return HashImpl.build(hex());
    }

    @Override
    public String toString() {
        return hex();
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Oid oid)) {
            return false;
        }
        return Arrays.equals(myBytes, oid.myBytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(myBytes);
    }
}
