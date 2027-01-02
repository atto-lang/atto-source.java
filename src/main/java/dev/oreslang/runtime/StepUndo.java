package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Takes back what the running step of one actor changed inside the arrays,
 * objects and maps that its state holds (atto-spec chapter 18, "Commit").
 * {@link AttoActorStateSteps} does the same for the state fields themselves.
 *
 * <p>A value comes under this when it is stored in the state, or in something
 * that the state holds, and stays so. A value that no state ever held costs one
 * null check per change. Used on the owning actor's turn.</p>
 */
public final class StepUndo {
    /** A mutable value that can take back its changes since the last commit. */
    public interface Part {
        StepUndo undoneBy();
        void undoneBy(StepUndo undo);
        /** The values directly inside it. */
        Iterable<?> parts();
        void commitStep();
        void rollbackStep();
    }

    private final ArrayList<Part> changed = new ArrayList<>();
    /** The values inside an immutable value of the language, or null for any other value. */
    private final Function<Object, Iterable<?>> immutableParts;

    public StepUndo(Function<Object, Iterable<?>> immutableParts) { this.immutableParts = immutableParts; }

    private static boolean scalar(Object value) {
        return value == null || value instanceof Number || value instanceof String || value instanceof Boolean;
    }

    /** From now on a failed step takes back its changes in this value, and in all that it holds. */
    public void adopt(Object value) {
        if (scalar(value)) return;
        ArrayDeque<Object> open = new ArrayDeque<>();
        open.push(value);
        while (!open.isEmpty()) {
            Object next = open.pop();
            Iterable<?> inside;
            if (next instanceof Part part) {
                if (part.undoneBy() == this) continue;
                part.undoneBy(this);
                inside = part.parts();
            } else {
                inside = immutableParts.apply(next);
            }
            if (inside != null) for (Object item : inside) if (!scalar(item)) open.push(item);
        }
    }

    /** False if a step could have changed something in this value that is not taken back, as in a channel. */
    public boolean covers(Object value, Predicate<Object> immutable) {
        if (scalar(value)) return true;
        var seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        ArrayDeque<Object> open = new ArrayDeque<>();
        open.push(value);
        while (!open.isEmpty()) {
            Object next = open.pop();
            if (!seen.add(next) || immutable.test(next)) continue;
            if (next instanceof Part part && part.undoneBy() != this) return false;
            Iterable<?> inside = next instanceof Part part ? part.parts() : immutableParts.apply(next);
            if (inside == null) return false;
            for (Object item : inside) if (!scalar(item)) open.push(item);
        }
        return true;
    }

    /** A part calls this before its first change in a step. */
    synchronized void first(Part part) { changed.add(part); }

    /** For parts outside this package. */
    public void firstChange(Part part) { first(part); }

    /** Whether the running step has changed anything. */
    public synchronized boolean stepChanged() { return !changed.isEmpty(); }

    public synchronized void commit() {
        for (Part part : changed) part.commitStep();
        changed.clear();
    }

    public synchronized void rollback() {
        for (Part part : changed) part.rollbackStep();
        changed.clear();
    }

    /**
     * What an array held before the step: its length, and the first old value of
     * each position below that length. So it never grows beyond the array as it
     * was, however often a step writes, and appending records nothing.
     */
    public static final class Positions {
        private final int length;
        private final Map<Integer, Object> old = new HashMap<>();
        /** Every position from here up to {@link #length} has been recorded. */
        private int recordedFrom;

        public Positions(int length) {
            this.length = length;
            recordedFrom = length;
        }

        /** The positions {@code from} to {@code to} are about to change; {@code size} is the length now. */
        public void changing(int from, int to, int size, java.util.function.IntFunction<Object> value) {
            int end = Math.min(to, recordedFrom);
            for (int i = from; i < end; i++) if (!old.containsKey(i)) old.put(i, value.apply(i));
            // Positions that the array has lost were recorded when it lost them.
            if (to == size || to >= recordedFrom) recordedFrom = Math.min(recordedFrom, from);
        }

        /** The old length. Then {@link #values} says what to write. */
        public int length() { return length; }
        public Map<Integer, Object> values() { return old; }
    }

    /** Puts the old values back into an ordinary list. */
    public static void restore(List<Object> items, Positions before) {
        if (items.size() > before.length()) items.subList(before.length(), items.size()).clear();
        while (items.size() < before.length()) items.add(null);
        before.values().forEach(items::set);
    }
}
