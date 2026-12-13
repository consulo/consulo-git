// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GitSquashedCommitsMessage {
    private static final String REBASE_SQUASH_SEPARATOR = "\n\n\n";

    private static final String AMEND_PREFIX = "amend! ";

    private static final Pattern AUTOSQUASH_SUBJECT_REGEX = Pattern.compile("^(fixup|squash|amend)! (.+)");

    private GitSquashedCommitsMessage() {
    }

    public static String trimAutosquashSubject(String commitMessage) {
        if (isAutosquashCommitMessage(commitMessage)) {
            return removeSubject(commitMessage);
        }
        else {
            return commitMessage;
        }
    }

    public static boolean isAutosquashCommitMessage(String commitMessage) {
        return AUTOSQUASH_SUBJECT_REGEX.matcher(getSubject(commitMessage)).matches();
    }

    public static String squash(String message1, String message2) {
        return message1 + REBASE_SQUASH_SEPARATOR + message2;
    }

    /**
     * Combines commits messages removing duplicates and trimming autosquash subjects (if target commit is present)
     */
    public static String prettySquash(Collection<String> messages) {
        Set<String> distinctSubjects = new LinkedHashSet<>();
        for (String message : messages) {
            if (!isAutosquashCommitMessage(message)) {
                distinctSubjects.add(getSubject(message));
            }
        }

        Set<String> result = new LinkedHashSet<>();
        for (String message : messages) {
            if (canAutosquash(message, distinctSubjects)) {
                String trimmed = trimAutosquashSubject(message);
                if (!trimmed.isBlank()) {
                    result.add(trimmed);
                }
            }
            else {
                result.add(message);
            }
        }
        return String.join(REBASE_SQUASH_SEPARATOR, result);
    }

    public static String formatAmendSpecificCommitMessage(String targetSubject, String newMessage) {
        return AMEND_PREFIX + targetSubject + "\n\n" + newMessage;
    }

    /**
     * Returns true if {@code commitMessage} has autosquash prefix and target commit subject is present in {@code commitsSubjects}
     */
    public static boolean canAutosquash(String commitMessage, Set<String> commitsSubjects) {
        String subject = getSubject(commitMessage);
        Matcher matcher = AUTOSQUASH_SUBJECT_REGEX.matcher(subject);
        String autosquashWith = matcher.find() ? matcher.group(2) : null;
        return autosquashWith != null && commitsSubjects.contains(autosquashWith);
    }

    public static String getSubject(String message) {
        return message.lines().findFirst().orElse("");
    }

    private static String removeSubject(String commitMessage) {
        int index = commitMessage.indexOf('\n');
        return index < 0 ? "" : commitMessage.substring(index + 1).trim();
    }
}
