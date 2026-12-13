// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory;

import consulo.project.Project;
import consulo.virtualFileSystem.VirtualFile;
import git4idea.config.GitConfigUtil;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Formatting of the message, according to the --cleanup=<mode>
 * git commit-tree doesn't respect it, so we have to do it ourselves.
 */
public final class GitCommitMessageFormatter {
    private GitCommitMessageFormatter() {
    }

    public static String format(Project project, VirtualFile root, String message) {
        CleanupMode mode = GitConfigUtil.getCommitMessageCleanupModeCached(project, root);
        if (mode == CleanupMode.NONE) {
            return message;
        }

        if (mode == CleanupMode.ALL) {
            String commentChar = GitConfigUtil.getCommitMessageCommentCharCached(project, root);
            return cleanupMessage(message, commentChar);
        }
        return cleanupMessage(message, null);
    }

    /**
     * Skips every line that starts with {@code commentChar}
     * Removes blank lines at the beginning and end of the message
     * as well as trailing blanks from every line
     * Multiple consecutive blank lines between non-empty lines are replaced with one blank line
     * Adds newline at the end of the last line if needed
     */
    private static String cleanupMessage(String message, @Nullable String commentChar) {
        List<String> lines = List.of(message.split("\r\n|\n|\r", -1));

        int startIndex = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).isBlank() && !isCommentLine(lines.get(i), commentChar)) {
                startIndex = i;
                break;
            }
        }
        if (startIndex == -1) {
            return "";
        }

        int endIndex = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!lines.get(i).isBlank() && !isCommentLine(lines.get(i), commentChar)) {
                endIndex = i;
                break;
            }
        }

        StringBuilder result = new StringBuilder();
        boolean previousLineEmpty = false;
        for (int i = startIndex; i <= endIndex; i++) {
            String line = lines.get(i).stripTrailing();
            if (isCommentLine(line, commentChar)) {
                continue;
            }
            if (line.isEmpty()) {
                if (!previousLineEmpty) {
                    result.append('\n');
                }
                previousLineEmpty = true;
                continue;
            }
            if (!result.isEmpty()) {
                result.append('\n');
            }
            result.append(line);
            previousLineEmpty = false;
        }
        result.append('\n');
        return result.toString();
    }

    private static boolean isCommentLine(String line, @Nullable String commentChar) {
        return commentChar != null && line.startsWith(commentChar);
    }

    public enum CleanupMode {
        SPACE,
        NONE,

        // Not used, as we don't open a commit message in the editor.
        SCISSORS,
        ALL;

        public static CleanupMode parse(@Nullable String value) {
            CleanupMode mode = parseOrNull(value);
            if (mode == null) {
                throw new IllegalArgumentException("Invalid commit message cleanup mode '" + value + "'");
            }
            return mode;
        }

        /**
         * Returns the cleanup mode that corresponds to the argument,
         * assuming the message is not open in the editor
         */
        private static @Nullable CleanupMode parseOrNull(@Nullable String value) {
            if (value == null) {
                return SPACE;
            }
            return switch (value) {
                case "default", "whitespace", "scissors" -> SPACE;
                case "verbatim" -> NONE;
                case "strip" -> ALL;
                default -> null;
            };
        }
    }
}
