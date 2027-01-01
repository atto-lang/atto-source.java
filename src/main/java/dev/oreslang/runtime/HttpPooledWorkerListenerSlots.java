package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;

/**
 * Host-only, listener-scoped slot ownership for reusable HTTP actor workers.
 *
 * A Handler may be shared by multiple listeners, but an actor incarnation
 * may be selected only from the slots belonging to its exact Server identity.
 * Identity semantics are intentional: an owner-selected equals()/hashCode()
 * method must not merge two unrelated listeners.
 *
 * The Handler still serializes next() and replace() under its monitor.
 * A separate generation registry retains displaced physical actor lifetimes.
 */
final class HttpPooledWorkerListenerSlots<L, W> {
    record Selection<W>(int index, W previous) {}

    private final int size;
    private final IdentityHashMap<L, SlotSet<W>> listeners = new IdentityHashMap<>();

    private static final class SlotSet<W> {
        final Object[] workers;
        int cursor;

        SlotSet(int size) {
            workers = new Object[size];
        }

        @SuppressWarnings("unchecked")
        W at(int index) {
            return (W) workers[index];
        }
    }

    HttpPooledWorkerListenerSlots(int size) {
        if (size < 1 || size > 4096) {
            throw new IllegalArgumentException("HTTP pool size must be 1..4096");
        }
        this.size = size;
    }

    int size() {
        return size;
    }

    /**
     * Gives the slots of {@code from} to {@code to}, unless {@code to} already
     * has its own. Returns the workers that changed hands.
     */
    synchronized List<W> adopt(L from, L to) {
        Objects.requireNonNull(to, "to");
        if (from == to || listeners.containsKey(to)) return List.of();
        SlotSet<W> slots = listeners.remove(from);
        if (slots == null) return List.of();
        listeners.put(to, slots);
        return workers(to).stream().filter(Objects::nonNull).toList();
    }

    /** One entry per slot, null where it is still empty; no entries for an unknown listener. */
    synchronized List<W> workers(L listener) {
        SlotSet<W> slots = listeners.get(listener);
        if (slots == null) return List.of();
        List<W> result = new ArrayList<>(size);
        for (int index = 0; index < size; index++) result.add(slots.at(index));
        return result;
    }

    synchronized Selection<W> next(L listener) {
        Objects.requireNonNull(listener, "listener");
        SlotSet<W> pool = listeners.computeIfAbsent(listener, ignored -> new SlotSet<>(size));
        int at = pool.cursor;
        pool.cursor = (at + 1) % size;
        return new Selection<>(at, pool.at(at));
    }

    synchronized void replace(L listener, Selection<W> selected, W worker) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(selected, "selected");
        Objects.requireNonNull(worker, "worker");
        SlotSet<W> pool = listeners.get(listener);
        if (pool == null || selected.index() < 0 || selected.index() >= size
                || pool.at(selected.index()) != selected.previous()) {
            throw new IllegalStateException("stale HTTP listener worker slot replacement");
        }
        pool.workers[selected.index()] = worker;
    }

    synchronized void forget(L listener) {
        Objects.requireNonNull(listener, "listener");
        // This drops only slot references, NEVER physical worker generations.
        // The independent registry keeps all generations until true exit.
        listeners.remove(listener);
    }

    synchronized void clear() {
        listeners.clear();
    }

    synchronized int listenerCount() {
        return listeners.size();
    }
}
