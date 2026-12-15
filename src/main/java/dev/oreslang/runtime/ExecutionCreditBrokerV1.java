package dev.oreslang.runtime;

import java.util.concurrent.locks.ReentrantLock;

/** Trusted host prototype. Physical quiescence is a host obligation. */
public final class ExecutionCreditBrokerV1 {
    public enum Lane { SHARED, PRIVATE, UNTRUSTED, CONTROL }
    public enum Status { OK, BUSY, DENIED }
    private enum Phase { IDLE, RUNNING, CANCELLING }
    private static final class Slot {
        Phase phase = Phase.IDLE;
        long epoch;
    }
    public static final class Lease {
        private final Object identity;
        private final Lane lane;
        private final long epoch;
        private Lease(Object identity, Lane lane, long epoch) {
            this.identity = identity; this.lane = lane; this.epoch = epoch;
        }
        public long epochBits() { return epoch; }
    }
    public record Admission(Status status, Lease lease) {}
    public record Snapshot(int used, int capacity, boolean controlPending) {}
    private final ReentrantLock gate = new ReentrantLock();
    private final Object identity = new Object();
    private final Slot[] slots = {new Slot(), new Slot(), new Slot(), new Slot()};
    private final int capacity;
    private final long maxEpoch;
    private int used;
    private boolean pending;
    public ExecutionCreditBrokerV1(int capacity) { this(capacity, -1L); }
    // Unsigned 64-bit epoch represented as raw bits; zero is reserved.
    public ExecutionCreditBrokerV1(int capacity, long maxEpoch) {
        if (capacity < 1 || capacity > 4 || maxEpoch == 0)
            throw new IllegalArgumentException("invalid capacity or epoch");
        this.capacity = capacity; this.maxEpoch = maxEpoch;
    }
    public Snapshot snapshot() {
        if (!gate.tryLock()) return null;
        try { return new Snapshot(used, capacity, pending); }
        finally { gate.unlock(); }
    }
    public Status setControlPending(boolean value) {
        if (!gate.tryLock()) return Status.BUSY;
        try { pending = value; return Status.OK; }
        finally { gate.unlock(); }
    }
    public Admission tryAcquire(Lane lane) {
        if (!gate.tryLock()) return new Admission(Status.BUSY, null);
        try {
            if (lane == null) return new Admission(Status.DENIED, null);
            Slot s = slots[lane.ordinal()];
            if (s.phase != Phase.IDLE || used >= capacity ||
                (lane != Lane.CONTROL && pending && capacity - used == 1) ||
                s.epoch == maxEpoch) return new Admission(Status.DENIED, null);
            // Allocate the entire result before changing quota.
            long next = s.epoch + 1;
            Lease lease = new Lease(identity, lane, next);
            Admission result = new Admission(Status.OK, lease);
            s.epoch = next; s.phase = Phase.RUNNING; used++;
            return result;
        } finally { gate.unlock(); }
    }
    private boolean authentic(Lease lease) {
        if (lease == null || lease.identity != identity) return false;
        Slot s = slots[lease.lane.ordinal()];
        return s.phase != Phase.IDLE && s.epoch == lease.epoch;
    }
    public Status cancel(Lease lease) {
        if (!gate.tryLock()) return Status.BUSY;
        try {
            if (!authentic(lease)) return Status.DENIED;
            Slot s = slots[lease.lane.ordinal()];
            if (s.phase != Phase.RUNNING) return Status.DENIED;
            s.phase = Phase.CANCELLING; return Status.OK;
        } finally { gate.unlock(); }
    }
    public Status retire(Lease lease, boolean physicallyQuiescent) {
        if (!gate.tryLock()) return Status.BUSY;
        try {
            if (!physicallyQuiescent || !authentic(lease) || used == 0)
                return Status.DENIED;
            slots[lease.lane.ordinal()].phase = Phase.IDLE; used--;
            return Status.OK;
        } finally { gate.unlock(); }
    }
}
