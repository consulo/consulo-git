// Copyright 2000-2025 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.inMemory.rebase;

import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;
import consulo.versionControlSystem.log.Hash;
import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.interactive.GitRebaseTodoModel;

import java.util.ArrayList;
import java.util.List;

/**
 * Represents the data needed to perform an in-memory rebase.
 * {@code baseCommit} is needed to load initial range of commits (entries may be reordered)
 * {@code initialHead} is used to validate that HEAD didn't move during rebase
 */
public record GitInMemoryRebaseData(List<GitRebaseEntry> entries, Hash baseCommit, Hash initialHead) {
    public static ValidationResult createValidatedRebaseData(
        GitRebaseTodoModel<? extends GitRebaseEntry> model,
        Hash baseCommit,
        Hash initialHead
    ) {
        List<GitRebaseEntry> entries = new ArrayList<>();
        for (GitRebaseTodoModel.Element<? extends GitRebaseEntry> element : model.getElements()) {
            if (element.getType() instanceof GitRebaseTodoModel.Type.NonUnite.KeepCommit.Reword reword) {
                entries.add(new GitRebaseRewordEntryWithMessage(
                    new GitRebaseEntry(element.getType().getCommand(), element.getEntry().getCommit(), element.getEntry().getSubject()),
                    reword.getNewMessage()
                ));
            }
            else {
                entries.add(new GitRebaseEntry(element.getType().getCommand(), element.getEntry().getCommit(), element.getEntry().getSubject()));
            }
        }

        GitInMemoryRebaseData rebaseData = new GitInMemoryRebaseData(entries, baseCommit, initialHead);
        return validate(rebaseData);
    }

    private static ValidationResult validate(GitInMemoryRebaseData rebaseData) {
        for (GitRebaseEntry entry : rebaseData.entries()) {
            if (!GitInMemoryInteractiveRebaseProcess.SUPPORTED_ACTIONS.contains(entry.getAction().getClass())) {
                return new ValidationResult.Invalid(GitLocalize.inMemoryRebaseDataContainsEntryWithUnsupportedAction(entry));
            }
        }

        for (GitRebaseEntry entry : rebaseData.entries()) {
            if (entry.getAction() instanceof GitRebaseEntry.Action.REWORD && !(entry instanceof GitRebaseRewordEntryWithMessage)) {
                return new ValidationResult.Invalid(GitLocalize.inMemoryRebaseDataContainsMissingRewordMessageForEntry(entry));
            }
        }

        for (GitRebaseEntry entry : rebaseData.entries()) {
            if (entry.getAction() instanceof GitRebaseEntry.Action.REWORD
                && entry instanceof GitRebaseRewordEntryWithMessage withMessage
                && withMessage.getNewMessage().isBlank()) {
                return new ValidationResult.Invalid(GitLocalize.inMemoryRebaseDataContainsEmptyRewordMessageForEntry(entry));
            }
        }

        return new ValidationResult.Valid(rebaseData);
    }

    public sealed interface ValidationResult permits ValidationResult.Valid, ValidationResult.Invalid {
        record Valid(GitInMemoryRebaseData rebaseData) implements ValidationResult {
        }

        record Invalid(LocalizeValue reason) implements ValidationResult {
        }
    }
}
