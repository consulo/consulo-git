// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.objects;

import git4idea.commands.GitObjectType;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Represents Git objects with both their raw body and parsed components.
 * All objects are immutable and uniquely identified by their OID --
 * a hash that depends on the body and object type.
 * Each object has a {@link #isPersisted()} field that indicates whether it was
 * explicitly persisted to the repository (this may be a false negative).
 */
public abstract sealed class GitObject permits GitObject.Commit, GitObject.Blob, GitObject.Tree {
    private boolean myPersisted = false;

    public abstract byte[] getBody();

    public abstract Oid getOid();

    public abstract GitObjectType getType();

    public boolean isPersisted() {
        return myPersisted;
    }

    public void setPersisted(boolean persisted) {
        myPersisted = persisted;
    }

    /**
     * List of OIDs that this object references and that must exist
     * in the repository before this object can be persisted
     */
    public List<Oid> getDependencies() {
        return List.of();
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof GitObject gitObject)) {
            return false;
        }
        return getOid().equals(gitObject.getOid());
    }

    @Override
    public int hashCode() {
        return getOid().hashCode();
    }

    public static final class Commit extends GitObject {
        private static final String TREE_HEADER = "tree";
        private static final String PARENT_HEADER = "parent";
        private static final String AUTHOR_HEADER = "author";
        private static final String COMMITTER_HEADER = "committer";
        private static final String GPGSIG_HEADER = "gpgsig";
        private static final String ENCODING_HEADER = "encoding";

        // ignores continuation lines in gpg-signature
        private static final Pattern NEW_LINE_REGEX = Pattern.compile("\n(?! )");
        private static final Pattern LINE_SEPARATOR_REGEX = Pattern.compile("\r\n|\n|\r");

        private final byte[] myBody;
        private final Oid myOid;
        private final Author myAuthor;
        private final Author myCommitter;
        private final List<Oid> myParentsOids;
        private final Oid myTreeOid;
        private final byte[] myMessage;
        // Will be used if we switch to git hash-object to create commits
        private final byte @Nullable [] myGpgSignature;
        private final List<Oid> myDependencies;

        public Commit(
            byte[] body,
            Oid oid,
            Author author,
            Author committer,
            List<Oid> parentsOids,
            Oid treeOid,
            byte[] message,
            byte @Nullable [] gpgSignature
        ) {
            myBody = body;
            myOid = oid;
            myAuthor = author;
            myCommitter = committer;
            myParentsOids = parentsOids;
            myTreeOid = treeOid;
            myMessage = message;
            myGpgSignature = gpgSignature;
            List<Oid> dependencies = new ArrayList<>(parentsOids);
            dependencies.add(treeOid);
            myDependencies = Collections.unmodifiableList(dependencies);
        }

        @Override
        public byte[] getBody() {
            return myBody;
        }

        @Override
        public Oid getOid() {
            return myOid;
        }

        @Override
        public GitObjectType getType() {
            return GitObjectType.COMMIT;
        }

        @Override
        public List<Oid> getDependencies() {
            return myDependencies;
        }

        public Author getAuthor() {
            return myAuthor;
        }

        public Author getCommitter() {
            return myCommitter;
        }

        public List<Oid> getParentsOids() {
            return myParentsOids;
        }

        public Oid getTreeOid() {
            return myTreeOid;
        }

        public byte[] getMessage() {
            return myMessage;
        }

        public byte @Nullable [] getGpgSignature() {
            return myGpgSignature;
        }

        /**
         * Format: `name <email> timestamp timezone`
         * Example: `John Doe <john@example.com> 1234567890 +0200`
         */
        public record Author(String nameAndEmail, long timestampSeconds, String timezone) {
            private static final Pattern AUTHOR_REGEX = Pattern.compile("(.+) (\\d+) (.+)");

            public String getGitFormat() {
                return nameAndEmail + " " + timestampSeconds + " " + timezone;
            }

            public String getName() {
                return substringBeforeLast(nameAndEmail, '<').trim();
            }

            public String getEmail() {
                return substringBeforeLast(substringAfterLast(nameAndEmail, '<'), '>').trim();
            }

            public String getTimestamp() {
                return timestampSeconds + " " + timezone;
            }

            public static Author parse(String value) {
                Matcher matchResult = AUTHOR_REGEX.matcher(value);
                if (!matchResult.matches()) {
                    throw new IllegalArgumentException("Invalid author format: " + value);
                }

                return new Author(matchResult.group(1), Long.parseLong(matchResult.group(2)), matchResult.group(3));
            }

            private static String substringBeforeLast(String value, char delimiter) {
                int index = value.lastIndexOf(delimiter);
                return index == -1 ? value : value.substring(0, index);
            }

            private static String substringAfterLast(String value, char delimiter) {
                int index = value.lastIndexOf(delimiter);
                return index == -1 ? value : value.substring(index + 1);
            }
        }

        public record ParsedData(
            Author author,
            Author committer,
            List<Oid> parentsOids,
            Oid treeOid,
            byte[] message,
            byte @Nullable [] gpgSignature
        ) {
        }

        /**
         * tree 6492093528503dd98e257825304e5beeb1d51f23
         * parent 2d5ec84702d59b06b01a85a0742de56ddcfdd1de
         * author John Doe <john.doe@example.com> 1753105582 +0200
         * committer John Doe <john.doe@example.com> 1753185710 +0200
         * gpgsig -----BEGIN PGP SIGNATURE-----
         * <p>
         * (lines of the signature, each with a leading space...)
         * -----END PGP SIGNATURE-----
         * <p>
         * Implement feature
         * <p>
         * The message is decoded with the charset from the `encoding` header and re-encoded to UTF-8.
         */
        public static ParsedData parseBody(byte[] body) {
            int separatorIndex = indexOfMessageSeparator(body);
            String headers = new String(body, 0, separatorIndex, StandardCharsets.UTF_8);

            Oid treeOid = null;
            Author author = null;
            Author committer = null;
            String gpgSignature = null;
            String encoding = null;
            List<Oid> parentsOids = new ArrayList<>();
            String[] headerLines = NEW_LINE_REGEX.split(headers, -1);
            for (String header : headerLines) {
                String[] keyValue = header.split(" ", 2);
                if (keyValue.length < 2) {
                    continue;
                }
                String key = keyValue[0];
                String value = keyValue[1].replace("\n ", "\n");
                switch (key) {
                    case TREE_HEADER -> treeOid = Oid.fromHex(value);
                    case PARENT_HEADER -> parentsOids.add(Oid.fromHex(value));
                    case AUTHOR_HEADER -> author = Author.parse(value);
                    case COMMITTER_HEADER -> committer = Author.parse(value);
                    case GPGSIG_HEADER -> gpgSignature = value;
                    case ENCODING_HEADER -> encoding = value;
                    default -> {
                    }
                }
            }
            if (author == null) {
                throw new IllegalArgumentException("Commit author not found");
            }
            if (committer == null) {
                throw new IllegalArgumentException("Committer not found");
            }
            if (treeOid == null) {
                throw new IllegalArgumentException("Commit tree not found");
            }

            byte[] messageBytes = Arrays.copyOfRange(body, separatorIndex + 2, body.length);
            byte[] message = new String(messageBytes, charsetOrUtf8(encoding)).getBytes(StandardCharsets.UTF_8);

            return new ParsedData(
                author,
                committer,
                parentsOids,
                treeOid,
                message,
                gpgSignature != null ? gpgSignature.getBytes(StandardCharsets.UTF_8) : null
            );
        }

        private static int indexOfMessageSeparator(byte[] body) {
            byte newLine = (byte) '\n';
            for (int i = 0; i < body.length - 1; i++) {
                if (body[i] == newLine && body[i + 1] == newLine) {
                    return i;
                }
            }
            throw new IllegalStateException("Invalid commit format: missing message separator");
        }

        private static Charset charsetOrUtf8(@Nullable String name) {
            if (name == null) {
                return StandardCharsets.UTF_8;
            }
            try {
                return Charset.forName(name);
            }
            catch (IllegalArgumentException e) {
                return StandardCharsets.UTF_8;
            }
        }

        public static byte[] buildBody(
            Author author,
            Author committer,
            List<Oid> parentsOids,
            Oid treeOid,
            byte[] message,
            byte @Nullable [] gpgSignature
        ) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            write(baos, TREE_HEADER + " " + treeOid.hex() + "\n");
            for (Oid parent : parentsOids) {
                write(baos, PARENT_HEADER + " " + parent.hex() + "\n");
            }
            write(baos, AUTHOR_HEADER + " " + author.getGitFormat() + "\n");
            write(baos, COMMITTER_HEADER + " " + committer.getGitFormat() + "\n");
            if (gpgSignature != null) {
                write(baos, GPGSIG_HEADER);
                baos.writeBytes(processGpgSignatureWithLeadingSpace(gpgSignature));
                write(baos, "\n");
            }
            write(baos, "\n");
            baos.writeBytes(message);
            return baos.toByteArray();
        }

        private static byte[] processGpgSignatureWithLeadingSpace(byte[] gpgSignature) {
            String[] lines = LINE_SEPARATOR_REGEX.split(new String(gpgSignature, StandardCharsets.UTF_8), -1);
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) {
                    builder.append('\n');
                }
                builder.append(' ').append(lines[i]);
            }
            return builder.toString().getBytes(StandardCharsets.UTF_8);
        }

        private static void write(ByteArrayOutputStream baos, String str) {
            baos.writeBytes(str.getBytes(StandardCharsets.UTF_8));
        }
    }

    public static final class Blob extends GitObject {
        private final byte[] myBody;
        private final Oid myOid;

        public Blob(byte[] body, Oid oid) {
            myBody = body;
            myOid = oid;
        }

        @Override
        public byte[] getBody() {
            return myBody;
        }

        @Override
        public Oid getOid() {
            return myOid;
        }

        @Override
        public GitObjectType getType() {
            return GitObjectType.BLOB;
        }
    }

    public static final class Tree extends GitObject {
        private final byte[] myBody;
        private final Oid myOid;
        private final Map<FileName, Entry> myEntries;
        private final List<Oid> myDependencies;

        public Tree(byte[] body, Oid oid, Map<FileName, Entry> entries) {
            myBody = body;
            myOid = oid;
            myEntries = entries;
            List<Oid> dependencies = new ArrayList<>();
            for (Entry entry : entries.values()) {
                if (entry.mode() != FileMode.GITLINK) {
                    dependencies.add(entry.oid());
                }
            }
            myDependencies = Collections.unmodifiableList(dependencies);
        }

        @Override
        public byte[] getBody() {
            return myBody;
        }

        @Override
        public Oid getOid() {
            return myOid;
        }

        @Override
        public GitObjectType getType() {
            return GitObjectType.TREE;
        }

        @Override
        public List<Oid> getDependencies() {
            return myDependencies;
        }

        public Map<FileName, Entry> getEntries() {
            return myEntries;
        }

        public record FileName(String value) {
            @Override
            public String toString() {
                return value;
            }
        }

        public enum FileMode {
            GITLINK("160000"),
            SYMLINK("120000"),
            DIR("40000"),
            REGULAR("100644"),
            EXEC("100755");

            private final String myValue;

            FileMode(String value) {
                myValue = value;
            }

            public String getValue() {
                return myValue;
            }

            public boolean isFile() {
                return this == REGULAR || this == EXEC || this == SYMLINK;
            }

            public static @Nullable FileMode fromValue(String value) {
                for (FileMode mode : values()) {
                    if (mode.myValue.equals(value)) {
                        return mode;
                    }
                }
                return null;
            }
        }

        public record Entry(FileMode mode, Oid oid) {
        }

        /**
         * Each entry: mode + space + name + null byte + raw object id bytes
         * There is no separator between entries.
         */
        public static Map<FileName, Entry> parseBody(byte[] body, int oidByteSize) {
            Map<FileName, Entry> entries = new LinkedHashMap<>();
            int ptr = 0;
            while (ptr < body.length) {
                int spacePos = indexOf(body, (byte) ' ', ptr);
                if (spacePos == -1) {
                    throw new IllegalArgumentException("Invalid tree object: missing mode separator");
                }
                String mode = new String(body, ptr, spacePos - ptr, StandardCharsets.UTF_8);
                ptr = spacePos + 1;

                int nullPos = indexOf(body, (byte) 0, ptr);
                if (nullPos == -1) {
                    throw new IllegalArgumentException("Invalid tree object: missing file name separator");
                }
                String name = new String(body, ptr, nullPos - ptr, StandardCharsets.UTF_8);
                ptr = nullPos + 1;

                if (ptr + oidByteSize > body.length) {
                    throw new IllegalArgumentException("Invalid tree object: truncated object id");
                }
                byte[] hashBytes = Arrays.copyOfRange(body, ptr, ptr + oidByteSize);
                ptr += oidByteSize;

                FileMode fileMode = FileMode.fromValue(mode);
                if (fileMode == null) {
                    throw new IllegalStateException("Unknown file mode: " + mode);
                }
                entries.put(new FileName(name), new Entry(fileMode, Oid.fromByteArray(hashBytes)));
            }
            return entries;
        }

        public static byte[] buildBody(Map<FileName, Entry> entries) {
            // Sort entries according to Git's tree object sorting rules:
            // Directories are sorted as if they have a trailing slash.
            List<Map.Entry<FileName, Entry>> sortedEntries = new ArrayList<>(entries.entrySet());
            sortedEntries.sort((entry1, entry2) -> {
                String name1 = entry1.getKey().value();
                String name2 = entry2.getKey().value();

                int commonPrefix = commonPrefixLength(name1, name2);
                if (commonPrefix == name1.length()) {
                    char effectiveChar = entry1.getValue().mode() == FileMode.DIR ? '/' : (char) 0;
                    return Character.compare(effectiveChar, name2.charAt(commonPrefix));
                }
                else if (commonPrefix == name2.length()) {
                    char effectiveChar = entry2.getValue().mode() == FileMode.DIR ? '/' : (char) 0;
                    return Character.compare(name1.charAt(commonPrefix), effectiveChar);
                }
                else {
                    return Character.compare(name1.charAt(commonPrefix), name2.charAt(commonPrefix));
                }
            });

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            for (Map.Entry<FileName, Entry> sortedEntry : sortedEntries) {
                writeSequence(
                    baos,
                    sortedEntry.getValue().mode().getValue().getBytes(StandardCharsets.UTF_8),
                    " ".getBytes(StandardCharsets.UTF_8),
                    sortedEntry.getKey().value().getBytes(StandardCharsets.UTF_8),
                    new byte[]{0},
                    sortedEntry.getValue().oid().toByteArray()
                );
            }
            return baos.toByteArray();
        }

        private static int commonPrefixLength(String value, String other) {
            int minLength = Math.min(value.length(), other.length());
            for (int i = 0; i < minLength; i++) {
                if (value.charAt(i) != other.charAt(i)) {
                    return i;
                }
            }
            return minLength;
        }

        private static void writeSequence(ByteArrayOutputStream baos, byte[]... arrays) {
            for (byte[] array : arrays) {
                baos.writeBytes(array);
            }
        }

        private static int indexOf(byte[] array, byte value, int startIndex) {
            for (int i = startIndex; i < array.length; i++) {
                if (array[i] == value) {
                    return i;
                }
            }
            return -1;
        }
    }
}
