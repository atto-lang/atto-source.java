package dev.oreslang.runtime;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Receive-only logical admission primitive for a single actor incarnation.
 *
 * <p>This gate is deliberately independent of the actor's other receiver
 * methods and of actor-state loans: a serial actor has exactly one live DATA
 * receive invocation, not a single-threaded object. A suspended receive keeps
 * its permit until terminal completion and physical cleanup. No OS thread is
 * blocked waiting for a permit; a full gate returns null to its bounded caller.
 *
 * <p>Integration note: ActorCell now tracks this permit across source DATA
 * receive suspension, completion and physical retirement, but its existing
 * single-writer carrier gate still limits all physical guest execution to one
 * turn at a time. The independent method/parallel receive runtime requires
 * per-invocation stacks, continuation ownership, and proven critical loans.
 */
public final class ActorReceiveAdmission implements AutoCloseable {
    private final long incarnation;
    private final int maximum;
    private final boolean serialReceive;
    private final Set<Permit> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private long nextTicket;
    private int peak;
    private boolean fenced;
    private boolean closed;
    private Capture<?> capture;

    /**
     * Supervisor-only snapshot of independent tryStartReceive frames. Never
     * await this from a receive counted by this gate (including self). ActorCell
     * also needs mailbox coordination and must not use this entry directly.
     * The caller owns non-DATA loan exclusion. Freeze must be bounded and
     * return a detached immutable image. Perform storage I/O separately.
     * Returns null on contention. Cancellation releases admission only at
     * physical exit. A permanent fence wins until the freeze turn is claimed.
     */
    <T> OresFuture<T> tryCapture(OresScheduler scheduler, long actorIncarnation,
                                 java.util.concurrent.Callable<T> freeze) {
        java.util.Objects.requireNonNull(scheduler);
        java.util.Objects.requireNonNull(freeze);
        Capture<T> request;
        boolean idle;
        synchronized (this) {
            if (actorIncarnation != incarnation)
                throw new SecurityException("stale or foreign actor incarnation");
            if (fenced || closed) throw new IllegalStateException("actor receive admission closed");
            if (capture != null) return null;
            request = new Capture<>(freeze);
            capture = request;
            idle = active.isEmpty();
        }
        try {
            if (idle) request.signal();
            return scheduler.start(request, request::release);
        } catch (RuntimeException | Error failure) {
            request.release();
            throw failure;
        }
    }

    private final class Capture<T> implements OresScheduler.Task<T> {
        private final OresFuture<Void> drained = new OresFuture<>(() -> false, () -> {});
        private final java.util.concurrent.Callable<T> freeze;

        Capture(java.util.concurrent.Callable<T> freeze) { this.freeze = freeze; }

        void signal() { drained.completeFromRuntime(null); }

        void release() {
            synchronized (ActorReceiveAdmission.this) {
                if (capture == this) capture = null;
            }
        }

        @Override public OresScheduler.Step<T> resume(OresScheduler.Resume turn) throws Exception {
            if (turn.initial() && !drained.isDone()) return OresScheduler.await(drained);
            synchronized (ActorReceiveAdmission.this) {
                if (turn.failure() != null || capture != this || fenced || !active.isEmpty())
                    throw new IllegalStateException("snapshot no longer admissible", turn.failure());
            }
            return OresScheduler.done(freeze.call());
        }
    }

    private ActorReceiveAdmission(long incarnation, int maximum, boolean serialReceive) {
        if (incarnation <= 0 || maximum <= 0)
            throw new IllegalArgumentException("receive incarnation and limits must be positive");
        if (serialReceive && maximum != 1)
            throw new IllegalArgumentException("serial actor has exactly one live receive");
        this.incarnation = incarnation;
        this.maximum = maximum;
        this.serialReceive = serialReceive;
    }

    public static ActorReceiveAdmission serial(long incarnation) {
        return new ActorReceiveAdmission(incarnation, 1, true);
    }

    public static ActorReceiveAdmission concurrent(long incarnation, int maxLiveReceives) {
        return new ActorReceiveAdmission(incarnation, maxLiveReceives, false);
    }

    public synchronized boolean isSerialReceive() { return serialReceive; }
    public synchronized int activeReceives() { return active.size(); }
    public synchronized int peakReceives() { return peak; }
    public synchronized boolean isClosed() { return closed; }

    /**
     * Mints an opaque one-shot logical receive identity. Only the trusted scheduler may admit a logical receive; full capacity does not spend tickets.
     * Validation uses the incarnation, not carrier thread identity.
     */
    public synchronized Permit tryEnter(long actorIncarnation) {
        if (actorIncarnation != incarnation)
            throw new SecurityException("stale or foreign actor incarnation");
        if (fenced || closed) throw new IllegalStateException("actor receive admission closed");
        if (capture != null || active.size() >= maximum) return null;
        if (nextTicket == Long.MAX_VALUE)
            throw new IllegalStateException("receive admission ticket sequence exhausted");
        Permit permit = new Permit(++nextTicket);
        active.add(permit);
        peak = Math.max(peak, active.size());
        return permit;
    }

    /**
     * A permit may not be returned on await, logical cancellation request or
     * a transient carrier unwind. Call only after terminal physical retirement.
     */
    public final class Permit implements AutoCloseable {
        private Wake pending;
        private boolean claimed;

        Wake suspend(long generation, long sequence) {
            synchronized (ActorReceiveAdmission.this) {
                if (retired || pending != null) throw new IllegalStateException("invalid receive suspension");
                claimed = false;
                return pending = new Wake(generation, sequence);
            }
        }

        // Claim before reserving a continuation slot. Consume again on the
        // owning carrier so a queued callback cannot settle replacement mail.
        boolean claim(Wake wake) {
            synchronized (ActorReceiveAdmission.this) {
                if (retired || pending == null || pending != wake || claimed) return false;
                claimed = true;
                return true;
            }
        }

        boolean consume(Wake wake) {
            synchronized (ActorReceiveAdmission.this) {
                if (retired || pending == null || pending != wake || !claimed) return false;
                pending = null;
                return true;
            }
        }

        private final long ticket;
        private boolean retired;

        private Permit(long ticket) { this.ticket = ticket; }

        public long ticket() { return ticket; }

        public boolean isRetired() {
            synchronized (ActorReceiveAdmission.this) { return retired; }
        }

        @Override public void close() {
            Capture<?> ready;
            synchronized (ActorReceiveAdmission.this) {
                if (retired) return;
                retired = true;
                pending = null;
                active.remove(this);
                ready = active.isEmpty() ? capture : null;
            }
            // A wake may schedule work synchronously. Leave the monitor first.
            if (ready != null) ready.signal();
        }
    }

    // Identity comparison is intentional. A borrowed producer must never
    // retain the permit, actor, admission ledger or heap through this token.
    static final class Wake {
        final long generation;
        final long sequence;
        private Wake(long generation, long sequence) {
            this.generation = generation;
            this.sequence = sequence;
        }
    }

    /** Fences new DATA admission without retiring existing physical work. */
    public synchronized void fence() { fenced = true; }

    /**
     * Final closure requires physical retirement of every issued permit.
     * A premature close fences new admission but fails closed, preserving
     * outstanding retirement debt until the trusted caller returns each permit.
     */
    @Override public synchronized void close() {
        if (closed) return;
        fenced = true;
        if (capture != null || !active.isEmpty()) {
            throw new IllegalStateException("actor receive admission has live retirement debt");
        }
        closed = true;
    }
}
