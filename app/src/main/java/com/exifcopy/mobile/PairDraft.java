package com.exifcopy.mobile;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class PairDraft<T> {
    enum Side { SOURCE, TARGET }

    private final ArrayList<T> sources;
    private final ArrayList<T> targets;
    private final ArrayDeque<Runnable> undo = new ArrayDeque<>();

    PairDraft(List<T> sources, List<T> targets) {
        this.sources = new ArrayList<>(sources);
        this.targets = new ArrayList<>(targets);
    }

    List<T> items(Side side) { return Collections.unmodifiableList(column(side)); }
    int count(Side side) { return column(side).size(); }
    int rows() { return Math.max(sources.size(), targets.size()); }
    boolean ready() { return !sources.isEmpty() && sources.size() == targets.size(); }
    boolean canUndo() { return !undo.isEmpty(); }

    T at(Side side, int index) {
        List<T> items = column(side);
        return index >= 0 && index < items.size() ? items.get(index) : null;
    }

    void remove(Side side, int index) {
        List<T> items = column(side);
        T removed = items.remove(index);
        undo.push(() -> items.add(index, removed));
    }

    void move(Side side, int from, int to) {
        if (from == to) return;
        List<T> items = column(side);
        move(items, from, to);
        undo.push(() -> move(items, to, from));
    }

    void swap(Side side, int first, int second) {
        if (first == second) return;
        List<T> items = column(side);
        Collections.swap(items, first, second);
        undo.push(() -> Collections.swap(items, first, second));
    }

    void undo() {
        if (!undo.isEmpty()) undo.pop().run();
    }

    private List<T> column(Side side) { return side == Side.SOURCE ? sources : targets; }

    private static <T> void move(List<T> items, int from, int to) {
        if (to < 0 || to >= items.size()) throw new IndexOutOfBoundsException(to);
        items.add(to, items.remove(from));
    }
}
