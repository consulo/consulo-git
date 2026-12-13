// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase.interactive;

import git4idea.rebase.GitRebaseEntry;
import git4idea.rebase.GitRebaseEntryWithDetails;
import git4idea.rebase.GitSquashedCommitsMessage;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

public final class GitRebaseTodoModelConverter {
    private GitRebaseTodoModelConverter() {
    }

    public static <T extends GitRebaseEntry> GitRebaseTodoModel<T> convertToModel(List<T> entries) {
        List<GitRebaseTodoModel.Element<T>> result = new ArrayList<>();
        // consider auto-squash
        for (T entry : entries) {
            int index = result.size();
            GitRebaseEntry.Action action = entry.getAction();
            if (action == GitRebaseEntry.Action.PICK.INSTANCE || action == GitRebaseEntry.Action.REWORD.INSTANCE) {
                GitRebaseTodoModel.Type.NonUnite type = GitRebaseTodoModel.Type.NonUnite.KeepCommit.Pick.INSTANCE;
                result.add(new GitRebaseTodoModel.Element.Simple<>(index, type, entry));
            }
            else if (action == GitRebaseEntry.Action.EDIT.INSTANCE) {
                GitRebaseTodoModel.Type.NonUnite type = GitRebaseTodoModel.Type.NonUnite.KeepCommit.Edit.INSTANCE;
                result.add(new GitRebaseTodoModel.Element.Simple<>(index, type, entry));
            }
            else if (action == GitRebaseEntry.Action.DROP.INSTANCE) {
                // move them to the end
            }
            else if (action instanceof GitRebaseEntry.Action.FIXUP || action == GitRebaseEntry.Action.SQUASH.INSTANCE) {
                if (result.isEmpty()) {
                    throw new IllegalArgumentException("Couldn't unite with non-existed commit");
                }
                GitRebaseTodoModel.Element<T> lastElement = result.get(result.size() - 1);
                GitRebaseTodoModel.Element.UniteRoot<T> root;
                if (lastElement instanceof GitRebaseTodoModel.Element.UniteChild<T> child) {
                    root = child.getRoot();
                }
                else if (lastElement instanceof GitRebaseTodoModel.Element.UniteRoot<T> uniteRoot) {
                    root = uniteRoot;
                }
                else {
                    GitRebaseTodoModel.Element.Simple<T> simple = (GitRebaseTodoModel.Element.Simple<T>) lastElement;
                    if (simple.getType() instanceof GitRebaseTodoModel.Type.NonUnite.KeepCommit rootType) {
                        GitRebaseTodoModel.Element.UniteRoot<T> newRoot =
                            new GitRebaseTodoModel.Element.UniteRoot<>(simple.getIndex(), rootType, simple.getEntry());
                        result.set(newRoot.getIndex(), newRoot);
                        root = newRoot;
                    }
                    else {
                        throw new IllegalStateException();
                    }
                }
                GitRebaseTodoModel.Element.UniteChild<T> element = new GitRebaseTodoModel.Element.UniteChild<>(index, entry, root);
                root.addChild(element);
                result.add(element);

                String newMessage = amendCommitMessage(root, entry);
                if (newMessage != null) {
                    root.setType(new GitRebaseTodoModel.Type.NonUnite.KeepCommit.Reword(newMessage));
                }
            }
            else if (action == GitRebaseEntry.Action.UPDATE_REF.INSTANCE) {
                GitRebaseTodoModel.Type.NonUnite type = GitRebaseTodoModel.Type.NonUnite.UpdateRef.INSTANCE;
                GitRebaseTodoModel.Element.Simple<T> element = new GitRebaseTodoModel.Element.Simple<>(index, type, entry);
                result.add(element);
            }
            else if (action instanceof GitRebaseEntry.Action.Other) {
                throw new IllegalArgumentException("Couldn't convert unknown action to the model");
            }
        }
        for (T entry : entries) {
            if (entry.getAction() instanceof GitRebaseEntry.Action.DROP) {
                int index = result.size();
                result.add(new GitRebaseTodoModel.Element.Simple<>(index, GitRebaseTodoModel.Type.NonUnite.Drop.INSTANCE, entry));
            }
        }
        return new GitRebaseTodoModel<>(result);
    }

    private static <T extends GitRebaseEntry> @Nullable String amendCommitMessage(
        GitRebaseTodoModel.Element.UniteRoot<T> root,
        GitRebaseEntry newEntry
    ) {
        if (!(newEntry instanceof GitRebaseEntryWithDetails newEntryWithDetails)
            || !(root.getEntry() instanceof GitRebaseEntryWithDetails rootEntryWithDetails)) {
            return null;
        }

        String oldMessage = root.getType() instanceof GitRebaseTodoModel.Type.NonUnite.KeepCommit.Reword reword
            ? reword.getNewMessage()
            : rootEntryWithDetails.getCommitDetails().getFullMessage();
        String entryCommitMessage = GitSquashedCommitsMessage.trimAutosquashSubject(newEntryWithDetails.getCommitDetails().getFullMessage());
        if (entryCommitMessage.isBlank()) {
            return null;
        }

        String newMessage;
        if (newEntry.getAction() == GitRebaseEntry.Action.SQUASH.INSTANCE) {
            newMessage = GitSquashedCommitsMessage.squash(oldMessage, entryCommitMessage);
        }
        else if (newEntry.getAction() instanceof GitRebaseEntry.Action.FIXUP fixup && fixup.getOverrideMessage()) {
            newMessage = entryCommitMessage;
        }
        else {
            return null;
        }

        if (oldMessage.equals(newMessage)) {
            return null;
        }
        return newMessage;
    }

    public static List<GitRebaseEntry> convertToEntries(GitRebaseTodoModel<? extends GitRebaseEntry> model) {
        List<GitRebaseEntry> result = new ArrayList<>();
        for (GitRebaseTodoModel.Element<? extends GitRebaseEntry> element : model.getElements()) {
            GitRebaseEntry entry = element.getEntry();
            result.add(new GitRebaseEntry(element.getType().getCommand(), entry.getCommit(), entry.getSubject()));
        }
        return result;
    }
}
