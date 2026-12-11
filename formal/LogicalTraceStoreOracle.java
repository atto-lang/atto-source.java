package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Objects;

/** Sequential finite differential oracle for the current trace store.
 * No concurrent linearizability, byte budget, or guest execution claim.
 */
public final class LogicalTraceStoreOracle {
    private record Issued(LogicalTraceStore.Handle handle, int slot, int generation) {}
    private static final class Model {
        final Integer[] values;
        final int[] generations;
        final ArrayDeque<Integer> free = new ArrayDeque<>();
        int next;
        boolean closed;
        Model(int capacity) {
            values = new Integer[capacity];
            generations = new int[capacity];
        }
        int insert(int value) {
            if (closed || (free.isEmpty() && next == values.length)) return -1;
            int slot = free.isEmpty() ? next++ : free.pop();
            if (generations[slot] == 0) generations[slot] = 1;
            values[slot] = value;
            return slot;
        }
        Integer load(Issued h) {
            return !closed && generations[h.slot()] == h.generation()
                    ? values[h.slot()] : null;
        }
        boolean release(Issued h) {
            if (load(h) == null) return false;
            values[h.slot()] = null;
            if (generations[h.slot()] < Integer.MAX_VALUE) {
                generations[h.slot()]++;
                free.push(h.slot());
            }
            return true;
        }
        void close() {
            closed = true;
            java.util.Arrays.fill(values, null);
            free.clear();
        }
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void closeStore(LogicalTraceStore<?> store) { store.close(); }
    private static long observations;
    private static void observe(LogicalTraceStore<Integer> store, Model model,
                                ArrayList<Issued> issued, LogicalTraceStore.Handle foreign) {
        for (Issued h : issued) {
            check(Objects.equals(model.load(h), store.load(h.handle())), "load mismatch");
            observations++;
        }
        check(store.load(foreign) == null && !store.release(foreign), "foreign handle");
        check(store.load(LogicalTraceStore.Handle.NONE) == null
                && !store.release(LogicalTraceStore.Handle.NONE), "absent handle");
    }
    private static void insert(LogicalTraceStore<Integer> store, Model model,
                               ArrayList<Issued> issued, int value) {
        int slot = model.insert(value);
        var h = store.insert(value);
        if (slot < 0) {
            check(h.equals(LogicalTraceStore.Handle.NONE), "full or closed");
            return;
        }
        check(h.isPresent() && h.storeId() > 0, "present");
        long expected = ((long) model.generations[slot] << 32) | (slot + 1L);
        check(h.slotGeneration() == expected, "generation and slot encoding");
        for (Issued old : issued) check(!old.handle().equals(h), "identity revived");
        if (!issued.isEmpty()) check(issued.get(0).handle().storeId() == h.storeId(), "store identity");
        issued.add(new Issued(h, slot, model.generations[slot]));
    }
    private static void run(int capacity, int word, LogicalTraceStore.Handle foreign) {
        try (var store = new LogicalTraceStore<Integer>(capacity)) {
            var model = new Model(capacity);
            var issued = new ArrayList<Issued>();
            for (int step = 0; step < 5; step++, word /= 6) {
                switch (word % 6) {
                    case 0, 1 -> insert(store, model, issued, step + 1);
                    case 2, 3 -> {
                        if (!issued.isEmpty()) {
                            var h = issued.get(word % 6 == 2 ? 0 : issued.size() - 1);
                            check(store.release(h.handle()) == model.release(h), "release mismatch");
                        }
                    }
                    case 4 -> {
                        if (!issued.isEmpty()) {
                            var h = issued.get(issued.size() - 1);
                            check(Objects.equals(store.load(h.handle()), model.load(h)), "load");
                        }
                    }
                    case 5 -> { closeStore(store); model.close(); }
                    default -> throw new AssertionError();
                }
                observe(store, model, issued, foreign);
            }
        }
    }
    private static void boundary(LogicalTraceStore.Handle foreign) {
        try (var store = new LogicalTraceStore<Integer>(9)) {
            var model = new Model(9);
            var issued = new ArrayList<Issued>();
            for (int i = 0; i < 10; i++) insert(store, model, issued, i);
            observe(store, model, issued, foreign);
            for (int i = 8; i >= 0; i--) {
                var h = issued.get(i);
                check(store.release(h.handle()) == model.release(h), "boundary release");
            }
            for (int i = 0; i < 9; i++) insert(store, model, issued, i + 100);
            observe(store, model, issued, foreign);
            closeStore(store); model.close();
            observe(store, model, issued, foreign);
        }
    }
    public static void main(String[] args) {
        try (var foreign = new LogicalTraceStore<Integer>(1)) {
            var h = foreign.insert(9);
            for (int cap : new int[]{1, 2, 9})
                for (int word = 0; word < 7776; word++) run(cap, word, h);
            boundary(h);
        }
        System.out.println("ATTO_LOGICAL_TRACE_STORE_ORACLE_PASS traces=23328 transitions=116640 observations=" + observations);
    }
}
