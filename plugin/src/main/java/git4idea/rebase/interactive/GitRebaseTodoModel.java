// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package git4idea.rebase.interactive;

import git4idea.rebase.GitRebaseEntry;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

public class GitRebaseTodoModel<T extends GitRebaseEntry> {
    private final ElementList<T> myRows;

    public GitRebaseTodoModel(List<Element<T>> initialState) {
        myRows = new ElementList<>(initialState);
    }

    public List<Element<T>> getElements() {
        return myRows.getElements();
    }

    public boolean canPick(List<Integer> indices) {
        return anyOfType(indices, it -> !(it instanceof Type.NonUnite.KeepCommit.Pick) && !(it instanceof Type.NonUnite.UpdateRef));
    }

    public void pick(List<Integer> indices) {
        keepCommitAction(indices, Type.NonUnite.KeepCommit.Pick.INSTANCE);
    }

    public boolean canEdit(List<Integer> indices) {
        return anyOfType(indices, it -> !(it instanceof Type.NonUnite.KeepCommit.Edit) && !(it instanceof Type.NonUnite.UpdateRef));
    }

    public void edit(List<Integer> indices) {
        keepCommitAction(indices, Type.NonUnite.KeepCommit.Edit.INSTANCE);
    }

    public boolean canReword(int index) {
        return !(myRows.get(index) instanceof Element.UniteChild) && !(myRows.get(index).getType() instanceof Type.NonUnite.UpdateRef);
    }

    public void reword(int index, String message) {
        keepCommitAction(List.of(index), new Type.NonUnite.KeepCommit.Reword(message));
    }

    public boolean canDrop(List<Integer> indices) {
        return anyOfType(indices, it -> !(it instanceof Type.NonUnite.Drop) && !(it instanceof Type.NonUnite.UpdateRef));
    }

    public void drop(List<Integer> indices) {
        List<Element<T>> elements = new ArrayList<>();
        for (int index : indices) {
            Element<T> element = myRows.get(index);
            if (element.getType() != Type.NonUnite.UpdateRef.INSTANCE) {
                elements.add(element);
            }
        }
        for (Element<T> element : elements) {
            if (element instanceof Element.Simple<T> simple) {
                simple.setType(Type.NonUnite.Drop.INSTANCE);
            }
        }
        myRows.modifyList(list -> {
            for (Element<T> element : elements) {
                if (element instanceof Element.UniteRoot<T> root) {
                    list.convertUniteGroupToSimple(root, Type.NonUnite.Drop.INSTANCE);
                }
            }
        });
        // some UniteChildren could be dropped, but indices have not been changed. We should move them away from UniteGroup
        List<Integer> sortedIndices = new ArrayList<>(indices);
        sortedIndices.sort(Comparator.reverseOrder());
        List<Element.UniteChild<T>> uniteChildren = new ArrayList<>();
        for (int index : sortedIndices) {
            if (myRows.get(index) instanceof Element.UniteChild<T> child) {
                uniteChildren.add(child);
            }
        }
        myRows.modifyList(list -> {
            for (Element.UniteChild<T> child : uniteChildren) {
                list.removeAndMoveUniteChild(child, Type.NonUnite.Drop.INSTANCE);
            }
        });
    }

    public boolean canUnite(List<Integer> indices) {
        if (indices.size() < 2) {
            return false;
        }
        for (int index : indices) {
            if (myRows.get(index).getType() == Type.NonUnite.UpdateRef.INSTANCE) {
                return false;
            }
        }
        Element<T> first = myRows.get(indices.get(0));
        Element.UniteRoot<T> root;
        if (first instanceof Element.Simple) {
            return true;
        }
        else if (first instanceof Element.UniteRoot<T> uniteRoot) {
            root = uniteRoot;
        }
        else {
            root = ((Element.UniteChild<T>) first).getRoot();
        }
        for (int index : indices.subList(1, indices.size())) {
            if (!(myRows.get(index) instanceof Element.UniteChild<T> element)) {
                return true;
            }
            if (element.getRoot() != root) {
                return true;
            }
        }
        return false;
    }

    public Element.UniteRoot<T> unite(List<Integer> indices) {
        List<Element.UniteRoot<T>> rootHolder = new ArrayList<>(1);
        myRows.modifyList(list -> {
            Element.UniteRoot<T> root = list.convertToRoot(indices.get(0));
            rootHolder.add(root);
            Set<Element<T>> newChildrenSet = new LinkedHashSet<>();
            for (int index : indices.subList(1, indices.size())) {
                Element<T> element = myRows.get(index);
                if (element instanceof Element.UniteChild<T> child && child.getRoot() == root) {
                    continue;
                }
                if (element instanceof Element.UniteRoot<T> uniteRoot) {
                    newChildrenSet.addAll(uniteRoot.getUniteGroup());
                }
                else {
                    newChildrenSet.add(element);
                }
            }
            List<Element<T>> newChildren = new ArrayList<>(newChildrenSet);
            list.moveElements(newChildren, root.newChildIndex());
            for (Element<T> newChild : newChildren) {
                list.addToUniteGroup(newChild.getIndex(), root);
            }
        });
        return rootHolder.get(0);
    }

    public void exchangeIndices(int oldIndex, int newIndex) {
        myRows.modifyList(list -> {
            Element<T> element = myRows.get(oldIndex);
            List<Element<T>> elementsToMove;
            if (element instanceof Element.UniteRoot<T> root) {
                elementsToMove = root.getUniteGroup();
            }
            else if (element instanceof Element.Simple<T>) {
                elementsToMove = List.of(element);
            }
            else {
                Element.UniteChild<T> child = (Element.UniteChild<T>) element;
                Element<T> newElement = list.removeAndMoveUniteChild(child, Type.NonUnite.KeepCommit.Pick.INSTANCE);
                if (newElement.getIndex() == newIndex) {
                    // moved to the last position of current UniteGroup
                    list.addToUniteGroup(newElement.getIndex(), child.getRoot());
                    elementsToMove = List.of();
                }
                else {
                    elementsToMove = List.of(newElement);
                }
            }
            list.moveElements(elementsToMove, newIndex);
            addToUniteGroupIfNeeded(list, elementsToMove);
        });
    }

    private void addToUniteGroupIfNeeded(MutableElementList<T> list, List<Element<T>> elements) {
        if (elements.isEmpty()) {
            return;
        }
        Element<T> next = getNextElement(elements.get(elements.size() - 1));
        if (next instanceof Element.UniteChild<T> child) {
            Element.UniteRoot<T> newRoot = child.getRoot();
            for (Element<T> element : elements) {
                list.addToUniteGroup(element.getIndex(), newRoot);
            }
        }
    }

    private @Nullable Element<T> getNextElement(Element<T> element) {
        int index = element.getIndex() + 1;
        return index < myRows.size() ? myRows.get(index) : null;
    }

    private void keepCommitAction(List<Integer> indices, Type.NonUnite.KeepCommit type) {
        myRows.modifyList(list -> {
            List<Integer> sortedIndices = new ArrayList<>(indices);
            sortedIndices.sort(Comparator.reverseOrder());
            for (int index : sortedIndices) {
                Element<T> element = myRows.get(index);
                if (element instanceof Element.Simple<T> simple) {
                    simple.setType(type);
                }
                else if (element instanceof Element.UniteRoot<T> root) {
                    root.setType(type);
                }
                else if (element instanceof Element.UniteChild<T> child) {
                    list.removeAndMoveUniteChild(child, type);
                }
            }
        });
    }

    private boolean anyOfType(List<Integer> indices, Predicate<Type> condition) {
        for (int index : indices) {
            if (condition.test(myRows.get(index).getType())) {
                return true;
            }
        }
        return false;
    }

    private static class ElementList<T extends GitRebaseEntry> {
        private final MutableElementList<T> myMutableElementList;
        private final int mySize;

        ElementList(List<Element<T>> initialState) {
            myMutableElementList = new MutableElementList<>(initialState);
            mySize = initialState.size();
        }

        int size() {
            return mySize;
        }

        List<Element<T>> getElements() {
            return myMutableElementList.getElements();
        }

        Element<T> get(int index) {
            return myMutableElementList.get(index);
        }

        void modifyList(Consumer<MutableElementList<T>> updateFunction) {
            updateFunction.accept(myMutableElementList);
            validateElements();
        }

        private void validateElements() {
            List<Element<T>> elements = getElements();
            for (int index = 0; index < elements.size(); index++) {
                Element<T> element = elements.get(index);
                check(element.getIndex() == index);
                if (element instanceof Element.UniteRoot<T> root) {
                    validateUniteGroup(root);
                }
                else if (element instanceof Element.UniteChild<T> child) {
                    check(child.getRoot() == elements.get(child.getRoot().getIndex()));
                }
            }
        }

        private void validateUniteGroup(Element.UniteRoot<T> root) {
            check(!root.getChildren().isEmpty());
            List<Element<T>> elements = getElements();
            for (int index = root.getIndex() + 1; index < root.getIndex() + root.getChildren().size(); index++) {
                Element<T> child = elements.get(index);
                check(child instanceof Element.UniteChild<T>);
                check(((Element.UniteChild<T>) child).getRoot() == root);
            }
        }

        private static void check(boolean value) {
            if (!value) {
                throw new IllegalStateException("Check failed.");
            }
        }
    }

    private static class MutableElementList<T extends GitRebaseEntry> {
        private final List<Element<T>> myElements;

        MutableElementList(List<Element<T>> initialState) {
            myElements = new ArrayList<>(initialState);
        }

        List<Element<T>> getElements() {
            return myElements;
        }

        Element<T> get(int index) {
            return myElements.get(index);
        }

        void forceChangeElement(Element<T> element, Element<T> newElement) {
            if (element.getIndex() != newElement.getIndex()) {
                throw new IllegalStateException("Check failed.");
            }
            myElements.set(element.getIndex(), newElement);
        }

        void changeSimple(Element.Simple<T> element, Element<T> newElement) {
            forceChangeElement(element, newElement);
        }

        void convertUniteGroupToSimple(Element.UniteRoot<T> root, Type.NonUnite newType) {
            for (Element<T> element : root.getUniteGroup()) {
                forceChangeElement(element, new Element.Simple<>(element.getIndex(), newType, element.getEntry()));
            }
        }

        void changeUniteChild(Element.UniteChild<T> child, Element<T> newElement) {
            Element.UniteRoot<T> root = child.getRoot();
            root.removeChild(child);
            if (root.getChildren().isEmpty()) {
                changeUniteRoot(root, new Element.Simple<>(root.getIndex(), root.getType(), root.getEntry()));
            }
            forceChangeElement(child, newElement);
        }

        void changeUniteRoot(Element.UniteRoot<T> element, Element<T> newElement) {
            convertUniteGroupToSimple(element, Type.NonUnite.KeepCommit.Pick.INSTANCE);
            forceChangeElement(element, newElement);
        }

        void addToUniteGroup(int index, Element.UniteRoot<T> root) {
            Element<T> element = myElements.get(index);
            Element.UniteChild<T> newChildElement = new Element.UniteChild<>(index, element.getEntry(), root);
            root.addChild(newChildElement);
            if (element instanceof Element.Simple<T> simple) {
                changeSimple(simple, newChildElement);
            }
            else if (element instanceof Element.UniteRoot<T> uniteRoot) {
                changeUniteRoot(uniteRoot, newChildElement);
            }
            else if (element instanceof Element.UniteChild<T> child) {
                changeUniteChild(child, newChildElement);
            }
        }

        Element.UniteRoot<T> convertToRoot(int rootIndex) {
            Element<T> element = myElements.get(rootIndex);
            if (element instanceof Element.UniteRoot<T> root) {
                return root;
            }
            if (element instanceof Element.UniteChild<T> child) {
                return child.getRoot();
            }
            Element.Simple<T> simple = (Element.Simple<T>) element;
            Type.NonUnite currentType = simple.getType();
            Type.NonUnite.KeepCommit newType = currentType instanceof Type.NonUnite.KeepCommit keepCommit
                ? keepCommit
                : Type.NonUnite.KeepCommit.Pick.INSTANCE;
            Element.UniteRoot<T> root = new Element.UniteRoot<>(rootIndex, newType, simple.getEntry());
            changeSimple(simple, root);
            return root;
        }

        Element<T> removeAndMoveUniteChild(Element.UniteChild<T> child, Type.NonUnite newType) {
            Element.UniteRoot<T> root = child.getRoot();
            int newIndex = root.lastChildIndex();
            Element<T> element = new Element.Simple<>(child.getIndex(), newType, child.getEntry());
            changeUniteChild(child, element);
            moveElements(List.of(element), newIndex);
            return element;
        }

        void moveElements(List<Element<T>> moveGroup, int position) {
            if (moveGroup.isEmpty()) {
                return;
            }
            int moveGroupNewFirstIndex = Math.max(0, Math.min(position, myElements.size() - moveGroup.size()));
            Element<T> elementAtNewPosition = myElements.get(moveGroupNewFirstIndex);
            moveGroupNewFirstIndex = shiftIndexIfNeeded(moveGroup, position, elementAtNewPosition, moveGroupNewFirstIndex);
            int minIndex = Math.min(moveGroup.get(0).getIndex(), moveGroupNewFirstIndex);
            int maxIndex = Math.max(
                moveGroup.get(moveGroup.size() - 1).getIndex(),
                Math.min(moveGroupNewFirstIndex + moveGroup.size(), myElements.size() - 1)
            );

            Set<Integer> moveGroupIndices = new HashSet<>();
            for (Element<T> element : moveGroup) {
                moveGroupIndices.add(element.getIndex());
            }

            List<Element<T>> saveElements = new ArrayList<>();
            for (int i = minIndex; i <= maxIndex; i++) {
                if (!moveGroupIndices.contains(i)) {
                    saveElements.add(myElements.get(i));
                }
            }
            int saveElementsBeforeCount = moveGroupNewFirstIndex - minIndex;
            List<Element<T>> saveElementsBeforeMoveGroup = saveElements.subList(0, Math.min(saveElementsBeforeCount, saveElements.size()));
            List<Element<T>> saveElementsAfterMoveGroup = saveElements.subList(Math.min(saveElementsBeforeCount, saveElements.size()), saveElements.size());

            List<Element<T>> changedElementsInterval = new ArrayList<>(saveElementsBeforeMoveGroup);
            changedElementsInterval.addAll(moveGroup);
            changedElementsInterval.addAll(saveElementsAfterMoveGroup);

            for (int i = 0; i < changedElementsInterval.size(); i++) {
                Element<T> element = changedElementsInterval.get(i);
                int newIndex = minIndex + i;
                myElements.set(newIndex, element);
                element.setIndex(newIndex);
            }

            Set<Element.UniteRoot<T>> roots = new LinkedHashSet<>();
            for (Element<T> element : changedElementsInterval) {
                Element<T> rootCandidate = element instanceof Element.UniteChild<T> child ? child.getRoot() : element;
                if (rootCandidate instanceof Element.UniteRoot<T> root) {
                    roots.add(root);
                }
            }
            for (Element.UniteRoot<T> root : roots) {
                root.childrenIndicesChanged();
            }
        }

        //Shift index for "update-ref" entries, to not to add them into squashed groups
        private int shiftIndexIfNeeded(
            List<Element<T>> moveGroup,
            int position,
            Element<T> elementAtNewPosition,
            int moveGroupNewFirstIndex
        ) {
            boolean isGroupContainsUpdateRef = false;
            for (Element<T> element : moveGroup) {
                if (element.getType() == Type.NonUnite.UpdateRef.INSTANCE) {
                    isGroupContainsUpdateRef = true;
                    break;
                }
            }
            if (isGroupContainsUpdateRef) {
                boolean isMovingUp = moveGroup.get(0).getIndex() > position;
                if (elementAtNewPosition instanceof Element.UniteChild<T> child && isMovingUp) {
                    return child.getRoot().getIndex();
                }
                else if (elementAtNewPosition instanceof Element.UniteRoot<T> root && !isMovingUp) {
                    return root.lastChildIndex();
                }
            }
            return moveGroupNewFirstIndex;
        }
    }

    public abstract static class Type {
        private final GitRebaseEntry.KnownAction myCommand;

        private Type(GitRebaseEntry.KnownAction command) {
            myCommand = command;
        }

        public GitRebaseEntry.KnownAction getCommand() {
            return myCommand;
        }

        public abstract static class NonUnite extends Type {
            private NonUnite(GitRebaseEntry.KnownAction command) {
                super(command);
            }

            public abstract static class KeepCommit extends NonUnite {
                private KeepCommit(GitRebaseEntry.KnownAction command) {
                    super(command);
                }

                public static final class Pick extends KeepCommit {
                    public static final Pick INSTANCE = new Pick();

                    private Pick() {
                        super(GitRebaseEntry.Action.PICK.INSTANCE);
                    }
                }

                public static final class Edit extends KeepCommit {
                    public static final Edit INSTANCE = new Edit();

                    private Edit() {
                        super(GitRebaseEntry.Action.EDIT.INSTANCE);
                    }
                }

                public static final class Reword extends KeepCommit {
                    private final String myNewMessage;

                    public Reword(String newMessage) {
                        super(GitRebaseEntry.Action.REWORD.INSTANCE);
                        myNewMessage = newMessage;
                    }

                    public String getNewMessage() {
                        return myNewMessage;
                    }
                }
            }

            public static final class UpdateRef extends NonUnite {
                public static final UpdateRef INSTANCE = new UpdateRef();

                private UpdateRef() {
                    super(GitRebaseEntry.Action.UPDATE_REF.INSTANCE);
                }
            }

            public static final class Drop extends NonUnite {
                public static final Drop INSTANCE = new Drop();

                private Drop() {
                    super(GitRebaseEntry.Action.DROP.INSTANCE);
                }
            }
        }

        public static final class Unite extends Type {
            public static final Unite INSTANCE = new Unite();

            private Unite() {
                super(new GitRebaseEntry.Action.FIXUP());
            }
        }
    }

    public abstract static class Element<T extends GitRebaseEntry> {
        private int myIndex;
        private final T myEntry;

        private Element(int index, T entry) {
            myIndex = index;
            myEntry = entry;
        }

        public int getIndex() {
            return myIndex;
        }

        public void setIndex(int index) {
            myIndex = index;
        }

        public T getEntry() {
            return myEntry;
        }

        public abstract Type getType();

        public static final class Simple<T extends GitRebaseEntry> extends Element<T> {
            private Type.NonUnite myType;

            public Simple(int index, Type.NonUnite type, T entry) {
                super(index, entry);
                myType = type;
            }

            @Override
            public Type.NonUnite getType() {
                return myType;
            }

            public void setType(Type.NonUnite type) {
                myType = type;
            }
        }

        public static final class UniteRoot<T extends GitRebaseEntry> extends Element<T> {
            private Type.NonUnite.KeepCommit myType;
            private final List<UniteChild<T>> myChildren = new ArrayList<>();

            public UniteRoot(int index, Type.NonUnite.KeepCommit type, T entry) {
                super(index, entry);
                myType = type;
            }

            @Override
            public Type.NonUnite.KeepCommit getType() {
                return myType;
            }

            public void setType(Type.NonUnite.KeepCommit type) {
                myType = type;
            }

            public List<UniteChild<T>> getChildren() {
                return Collections.unmodifiableList(myChildren);
            }

            public List<Element<T>> getUniteGroup() {
                List<Element<T>> group = new ArrayList<>();
                group.add(this);
                group.addAll(myChildren);
                return group;
            }

            public void addChild(UniteChild<T> child) {
                if (child.getIndex() < getIndex() + 1 || child.getIndex() > newChildIndex()) {
                    throw new IllegalStateException("Check failed.");
                }
                if (child.getIndex() == newChildIndex()) {
                    myChildren.add(child);
                }
                else {
                    myChildren.add(child.getIndex() - getIndex() - 1, child);
                }
            }

            public int lastChildIndex() {
                return myChildren.isEmpty() ? getIndex() : myChildren.get(myChildren.size() - 1).getIndex();
            }

            public int newChildIndex() {
                return lastChildIndex() + 1;
            }

            public void removeChild(UniteChild<T> child) {
                myChildren.remove(child);
            }

            public void childrenIndicesChanged() {
                myChildren.sort(Comparator.comparingInt(Element::getIndex));
            }
        }

        public static final class UniteChild<T extends GitRebaseEntry> extends Element<T> {
            private final UniteRoot<T> myRoot;

            public UniteChild(int index, T entry, UniteRoot<T> root) {
                super(index, entry);
                myRoot = root;
            }

            @Override
            public Type getType() {
                return Type.Unite.INSTANCE;
            }

            public UniteRoot<T> getRoot() {
                return myRoot;
            }
        }
    }
}
