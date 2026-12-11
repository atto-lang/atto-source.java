package dev.oreslang.runtime.persistence;

/** Trusted, process-local admission/drain barrier for ONE actor scope.
 * Not a durable fence, guest API, or network-effect guarantee. The supervisor
 * must establish the destination fence after draining and before activation.
 * A permit must cover the entire effect, including asynchronous completion.
 */
public final class EpochPublicationGate {
    private long epoch;
    private int active;
    private final int capacity;
    private Transition pending;

    public EpochPublicationGate(long epoch, int capacity) {
        if (epoch <= 0 || capacity <= 0) throw new IllegalArgumentException();
        this.epoch = epoch;
        this.capacity = capacity;
    }

    public final class Permit implements AutoCloseable {
        private boolean closed;
        private Permit() {}
        @Override public void close() {
            synchronized (EpochPublicationGate.this) {
                if (!closed) { closed = true; active--; }
            }
        }
    }
    public static final class Transition {
        private final long next;
        private Transition(long next) { this.next = next; }
        public long nextEpoch() { return next; }
    }

    /** Never waits for drain or invokes caller code under the monitor. */
    public synchronized Permit tryAcquire(long writerEpoch) {
        if (pending != null || writerEpoch != epoch || active >= capacity) return null;
        active++;
        return new Permit();
    }
    /** First close admission. No cancellation/reopening after fence outcome is unknown. */
    public synchronized Transition beginTransition(long next) {
        if (pending != null || next <= epoch) return null;
        pending = new Transition(next);
        return pending;
    }
    public synchronized boolean isDrained(Transition ticket) {
        return ticket != null && pending == ticket && active == 0;
    }
    /** Trusted supervisor ONLY: observedEpoch must be a confirmed durable destination
     * fence (not a guest value, guessed epoch or ambiguous acknowledgement).
     * A failed attempt leaves admission closed; there is no forced drain.
     */
    public synchronized boolean activate(Transition ticket, long observedEpoch) {
        if (!isDrained(ticket) || observedEpoch != ticket.next) return false;
        epoch = ticket.next;
        pending = null;
        return true;
    }
    public synchronized long currentEpoch() { return epoch; }
    public synchronized int activePermits() { return active; }
}
