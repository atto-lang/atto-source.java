package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Actor-confined native scalar arena, backed by bounded FFM regions.
 *
 * Persistent slots survive mailbox turns. A scratch turn recycles native slots
 * by generation-checked drop before the caller yields/suspends. No raw
 * MemorySegment escapes. Java wrappers remain JVM GC managed.
 *
 * This first host API is i64-only: arbitrary source structs/classes and
 * automatic suspension/cancellation unwinding are not implemented.
 */
public final class ActorArena implements AutoCloseable {
    private final ActorRuntime.ActorMemorySlice owner;
    private final ExplicitNativeI64Region persistent;
    private final ExplicitNativeI64Region scratch;
    private volatile ScratchTurn activeTurn;
    private int externalLeases;

    private ActorArena(ActorRuntime.ActorMemorySlice owner,
                       ExplicitNativeI64Region persistent,
                       ExplicitNativeI64Region scratch) {
        this.owner = owner;
        this.persistent = persistent;
        this.scratch = scratch;
    }

    static ActorArena open(ActorRuntime.ActorMemorySlice owner,
                           int persistentSlots, int scratchSlots) {
        Objects.requireNonNull(owner, "actor memory");
        if (persistentSlots < 1 || persistentSlots > 65536
                || scratchSlots < 1 || scratchSlots > 65536) {
            throw new IllegalArgumentException("actor arena slots must be 1..65536 per region");
        }
        ExplicitNativeI64Region durable = owner.newExplicitNativeI64Region(persistentSlots);
        ExplicitNativeI64Region ephemeral = null;
        try {
            ephemeral = owner.newExplicitNativeI64Region(scratchSlots);
            return new ActorArena(owner, durable, ephemeral);
        } catch (RuntimeException | Error failure) {
            Throwable finalFailure = failure;
            try { durable.close(); }
            catch (RuntimeException | Error closing) {
                finalFailure = CleanupFailurePrecedence.merge(finalFailure, closing);
            }
            rethrowCleanupFailure(finalFailure);
            throw new AssertionError("unreachable");
        }
    }

    /** Slots are opaque, owner-checked, generation-checked native handles. */
    public ExplicitNativeI64Region.Slot allocatePersistent(long value) {
        requireOwner();
        return persistent.allocate(value);
    }

    public long readPersistent(ExplicitNativeI64Region.Slot slot) {
        requireOwner();
        return persistent.read(slot);
    }

    public void writePersistent(ExplicitNativeI64Region.Slot slot, long value) {
        requireOwner();
        persistent.write(slot, value);
    }

    public ExplicitNativeI64Region.Loan borrowPersistent(ExplicitNativeI64Region.Slot slot) {
        requireOwner();
        return persistent.borrow(slot);
    }

    /**
     * Register lifetime-only authority for a continuation/FFI/I/O callback.
     * The returned lease exposes no actor-memory operations and may be closed
     * from an arbitrary completion carrier.
     */
    public synchronized ExternalLease acquireExternalLease() {
        requireOwner();
        if (closed()) throw new IllegalStateException("actor arena retired");
        if (externalLeases == Integer.MAX_VALUE) {
            throw new IllegalStateException("actor arena external lease limit reached");
        }
        var persistentPin = persistent.pinLifetime();
        ExplicitNativeI64Region.LifetimePin scratchPin = null;
        try {
            scratchPin = scratch.pinLifetime();
            // Construct the lease before publishing its actor-level count.
            // If object allocation itself fails (for example OutOfMemoryError),
            // both already-acquired region pins must be rolled back.
            var lease = new ExternalLease(persistentPin, scratchPin);
            externalLeases++;
            return lease;
        } catch (RuntimeException | Error failure) {
            // Merge into the original failure in visitation order. Avoid
            // nested suppression cycles if a pin rethrows the same instance.
            Throwable merged = failure;
            if (scratchPin != null) {
                try { scratchPin.close(); }
                catch (RuntimeException | Error closing) {
                    merged = mergeRetirementFailure(merged, closing);
                }
            }
            try { persistentPin.close(); }
            catch (RuntimeException | Error closing) {
                cleanupFailure = CleanupFailurePrecedence.merge(cleanupFailure, closing);
            }
            Throwable finalFailure = failure;
            if (cleanupFailure != null && cleanupFailure != failure) {
                finalFailure = CleanupFailurePrecedence.merge(finalFailure, cleanupFailure);
            }
            rethrowCleanupFailure(finalFailure);
            throw new AssertionError("unreachable");
        }
    }

    public final class ExternalLease implements AutoCloseable {
        private final ExplicitNativeI64Region.LifetimePin persistentPin;
        private final ExplicitNativeI64Region.LifetimePin scratchPin;
        private final AtomicBoolean accounted = new AtomicBoolean();

        private ExternalLease(ExplicitNativeI64Region.LifetimePin persistentPin,
                              ExplicitNativeI64Region.LifetimePin scratchPin) {
            this.persistentPin = persistentPin;
            this.scratchPin = scratchPin;
        }

        @Override public synchronized void close() {
            // A native-region close may fail after logical pin release. Keep
            // this token retryable and charged until BOTH physical regions
            // and the enclosing actor lease counter settle successfully.
            Throwable failure = null;
            try { scratchPin.close(); }
            catch (RuntimeException | Error error) {
                failure = CleanupFailurePrecedence.merge(failure, error);
            }
            try { persistentPin.close(); }
            catch (RuntimeException | Error error) {
                failure = CleanupFailurePrecedence.merge(failure, error);
            }
            if (failure != null) rethrowCleanupFailure(failure);
            synchronized (ActorArena.this) {
                if (!accounted.get()) {
                    if (externalLeases <= 0) {
                        throw new IllegalStateException("actor arena external lease accounting underflow");
                    }
                    externalLeases--;
                    accounted.set(true);
                }
            }
        }
    }

    public void dropPersistent(ExplicitNativeI64Region.Slot slot) {
        requireOwner();
        persistent.drop(slot);
    }

    /** A scope must be closed before returning/yielding from the actor turn. */
    public synchronized ScratchTurn beginTurn() {
        requireOwner();
        if (closed()) throw new IllegalStateException("actor arena retired");
        if (activeTurn != null) throw new IllegalStateException("actor scratch turn already active");
        ScratchTurn turn = new ScratchTurn();
        activeTurn = turn;
        return turn;
    }

    public final class ScratchTurn implements AutoCloseable {
        private final ArrayDeque<ExplicitNativeI64Region.Slot> slots = new ArrayDeque<>();
        private volatile boolean done;

        private ScratchTurn() { }

        private void requireActive() {
            requireOwner();
            if (done || activeTurn != this || closed()) {
                throw new IllegalStateException("stale or inactive actor scratch turn");
            }
        }

        public synchronized ExplicitNativeI64Region.Slot allocate(long value) {
            requireActive();
            var slot = scratch.allocate(value);
            try {
                slots.push(slot);
            } catch (RuntimeException | Error failure) {
                // If ArrayDeque must grow and its allocation fails, the native
                // slot must not remain live but absent from the scratch ledger.
                Throwable finalFailure = failure;
                try {
                    scratch.drop(slot);
                } catch (RuntimeException | Error cleanup) {
                    finalFailure = CleanupFailurePrecedence.merge(finalFailure, cleanup);
                }
                rethrowCleanupFailure(finalFailure);
                throw new AssertionError("unreachable");
            }
            return slot;
        }

        public synchronized long read(ExplicitNativeI64Region.Slot slot) {
            requireActive();
            return scratch.read(slot);
        }

        public synchronized void write(ExplicitNativeI64Region.Slot slot, long value) {
            requireActive();
            scratch.write(slot, value);
        }

        /** Reverse-order deterministic scratch reclamation; no scratch borrows. */
        @Override public synchronized void close() {
            if (done) return;
            requireActive();
            while (!slots.isEmpty()) {
                scratch.drop(slots.peek());
                slots.pop(); // Keep slot if drop fails so cleanup can be retried.
            }
            done = true;
            activeTurn = null;
        }

        public boolean done() { return done; }
    }

    static boolean isVmFatalRetirementFailure(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    static Throwable mergeRetirementFailure(Throwable current, Throwable next) {
        Objects.requireNonNull(next, "next");
        if (current == null || current == next) return current == null ? next : current;
        if (isVmFatalRetirementFailure(next) && !isVmFatalRetirementFailure(current)) {
            next.addSuppressed(current);
            return next;
        }
        current.addSuppressed(next);
        return current;
    }

    static void rethrowRetirementFailure(Throwable failure) {
        if (failure == null) return;
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
        throw new IllegalStateException("unexpected checked actor arena retirement failure", failure);
    private static void rethrowCleanupFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
        throw new IllegalStateException("unexpected checked actor-arena cleanup failure", failure);
    }

    private void requireOwner() {
        // No temporary MemoryReservation object on the hot read/write path.
        owner.requireOwnerActive();
    }

    boolean hasActiveScratchTurn() { return activeTurn != null; }

    public boolean closed() { return persistent.closed() || scratch.closed(); }
    public boolean physicallyClosed() {
        return persistent.physicallyClosed() && scratch.physicallyClosed();
    }
    public int outstandingLoans() { return persistent.activeLoans(); }
    public synchronized int outstandingExternalLeases() { return externalLeases; }

    @Override public synchronized void close() {
        requireOwner();
        if (activeTurn != null) {
            throw new IllegalStateException("close the scratch turn before actor arena retirement");
        }
        // Revoke both FFM regions even if the first physical close fails.
        // Failed native release is retryable and must not be misreported as
        // completed; do not unregister this arena on incomplete cleanup.
        Throwable failure = null;
        try { scratch.close(); }
        catch (RuntimeException | Error error) {
            failure = CleanupFailurePrecedence.merge(failure, error);
        }
        try { persistent.close(); }
        catch (RuntimeException | Error error) {
            failure = CleanupFailurePrecedence.merge(failure, error);
        }
        if (failure != null) rethrowCleanupFailure(failure);
        owner.unregisterArena(this);
    }
}
