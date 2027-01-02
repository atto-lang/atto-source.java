package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A final flush can wake a client before its request actor has exited.
 * Such an actor still consumes a permit. Only its pending exit can open
 * waiting room on the existing bounded transport. Never call the transport,
 * a timer or the scheduler while holding this monitor.
 */
final class HttpRequestAdmission<T> {
    enum Decision { ADMIT, WAIT, REJECT }

    // A waiter has two different deadlines. Only the queue competes with
    // physical retirement. Once a permit has changed hands, the control
    // carrier may dispatch until the original request deadline, never later.
    record Window(long start, int requestMillis) {
        int waitMillis() { return Math.min(1_000, requestMillis / 4); }

        boolean canDispatch(long acquired, long now) {
            return acquired - start < TimeUnit.MILLISECONDS.toNanos(waitMillis())
                    && now - start < TimeUnit.MILLISECONDS.toNanos(requestMillis);
        }
    }

    private static final int MAX_WAITING = 64;
    private final ArrayDeque<T> waiting = new ArrayDeque<>();
    private final int capacity;
    private int available;
    private int flushed;
    private boolean closed;

    HttpRequestAdmission(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("listener capacity");
        this.available = this.capacity = capacity;
    }

    // With a null entry WAIT is only a hint. Retry atomically with the
    // constructed timer and socket in case a release won the race.
    synchronized Decision request(T entry) {
        if (closed) return Decision.REJECT;
        if (available != 0) {
            available--;
            return Decision.ADMIT;
        }
        if (waiting.size() >= Math.min(MAX_WAITING, flushed)) return Decision.REJECT;
        if (entry != null) waiting.addLast(entry);
        return Decision.WAIT;
    }

    synchronized void flushedOwner() {
        if (flushed >= capacity - available) throw new IllegalStateException("unmatched HTTP flush");
        flushed++;
    }

    synchronized boolean expire(T entry) {
        return waiting.remove(entry);
    }

    // Called by the unique physical retirement winner, or to give back a
    // permit if dispatch failed. A returned entry inherits that same permit.
    synchronized T release(boolean countedFlush) {
        if (available == capacity || (countedFlush ? flushed == 0 : flushed == capacity - available))
            throw new IllegalStateException("unmatched HTTP admission release");
        if (countedFlush) flushed--;
        T next = waiting.pollFirst();
        if (next == null) available++;
        return next;
    }

    synchronized List<T> close() {
        closed = true;
        List<T> pending = List.copyOf(waiting);
        waiting.clear();
        return pending;
    }
}
