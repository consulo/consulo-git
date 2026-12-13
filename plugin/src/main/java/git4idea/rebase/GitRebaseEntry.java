// Copyright 2000-2020 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
package git4idea.rebase;

import consulo.git.localize.GitLocalize;
import consulo.localize.LocalizeValue;

import java.util.List;
import java.util.function.Supplier;

public class GitRebaseEntry {
    private final Action myAction;
    private final String myCommit;
    private final String mySubject;

    public GitRebaseEntry(Action action, String commit, String subject) {
        myAction = action;
        myCommit = commit;
        mySubject = subject;
    }

    public Action getAction() {
        return myAction;
    }

    public String getCommit() {
        return myCommit;
    }

    public String getSubject() {
        return mySubject;
    }

    @Override
    public String toString() {
        return myAction + " " + myCommit + " " + mySubject;
    }

    public abstract static class Action {
        private final String myCommand;
        private final boolean myIsCommit;
        private final Supplier<LocalizeValue> myVisibleName;

        private Action(String command, boolean isCommit, Supplier<LocalizeValue> visibleName) {
            myCommand = command;
            myIsCommit = isCommit;
            myVisibleName = visibleName;
        }

        public String getCommand() {
            return myCommand;
        }

        public boolean isCommit() {
            return myIsCommit;
        }

        public LocalizeValue getVisibleName() {
            return myVisibleName.get();
        }

        protected boolean consumeParameter(String parameter) {
            return false;
        }

        @Override
        public String toString() {
            return myCommand;
        }

        public static final class PICK extends KnownAction {
            public static final PICK INSTANCE = new PICK();

            private PICK() {
                super("pick", true, GitLocalize::rebaseEntryActionNamePick, "p");
            }
        }

        public static final class EDIT extends KnownAction {
            public static final EDIT INSTANCE = new EDIT();

            private EDIT() {
                super("edit", true, GitLocalize::rebaseEntryActionNameEdit, "e");
            }
        }

        public static final class DROP extends KnownAction {
            public static final DROP INSTANCE = new DROP();

            private DROP() {
                super("drop", true, GitLocalize::rebaseEntryActionNameDrop, "d");
            }
        }

        public static final class REWORD extends KnownAction {
            public static final REWORD INSTANCE = new REWORD();

            private REWORD() {
                super("reword", true, GitLocalize::rebaseEntryActionNameReword, "r");
            }
        }

        public static final class SQUASH extends KnownAction {
            public static final SQUASH INSTANCE = new SQUASH();

            private SQUASH() {
                super("squash", true, GitLocalize::rebaseEntryActionNameSquash, "s");
            }
        }

        public static final class FIXUP extends KnownAction {
            private boolean myOverrideMessage = false;

            public FIXUP() {
                super("fixup", true, GitLocalize::rebaseEntryActionNameFixup, "f");
            }

            public boolean getOverrideMessage() {
                return myOverrideMessage;
            }

            @Override
            protected boolean consumeParameter(String parameter) {
                if (!myOverrideMessage && parameter.equals("-c") || parameter.equals("-C")) {
                    myOverrideMessage = true;
                    return true;
                }
                return false;
            }
        }

        public static final class UPDATE_REF extends KnownAction {
            public static final UPDATE_REF INSTANCE = new UPDATE_REF();

            private UPDATE_REF() {
                super("update-ref", false, GitLocalize::rebaseEntryActionNameUpdateRef);
            }
        }

        public static final class Other extends Action {
            public Other(String command) {
                super(command, false, GitLocalize::rebaseEntryActionNameUnknown);
            }
        }
    }

    public abstract static class KnownAction extends Action {
        private final List<String> mySynonyms;

        private KnownAction(String command, boolean isCommit, Supplier<LocalizeValue> visibleName, String... synonyms) {
            super(command, isCommit, visibleName);
            mySynonyms = List.of(synonyms);
        }

        public List<String> getSynonyms() {
            return mySynonyms;
        }
    }

    public static final List<KnownAction> KNOWN_ACTIONS = List.of(
        Action.PICK.INSTANCE,
        Action.EDIT.INSTANCE,
        Action.DROP.INSTANCE,
        Action.REWORD.INSTANCE,
        Action.SQUASH.INSTANCE,
        new Action.FIXUP(),
        Action.UPDATE_REF.INSTANCE
    );

    public static Action parseAction(String action) {
        for (KnownAction knownAction : KNOWN_ACTIONS) {
            if (knownAction.getCommand().equals(action) || knownAction.getSynonyms().contains(action)) {
                return knownAction;
            }
        }
        return new Action.Other(action);
    }
}
