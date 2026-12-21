package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A reader/writer API on the ORIGINAL legacy CriticalGate admission engine.
 *
 * <p>Construct a standalone gate for a distinct protection domain, or obtain
 * the cached facade from CriticalGate.rwGate() when old and new critical
 * callables protect the same receiver, class or code unit. All tickets on
 * that domain share FIFO queues, reader cohorts and deadlock detection.</p>
 */
public final class CriticalRwGate implements AutoCloseable {
    /**
     * Runtime-owned logical execution whose terminal notification is fenced to
     * the complete guest-turn unwind. A foreign close may request cancellation,
     * but it must not free a granted permit while that guest code is live.
     * Detached host tickets deliberately do not implement this protocol.
     */
    interface FencedLogicalOwner {
        void cancelAndReleaseAfterUnwind(Runnable release);
    }
    public static final int MAX_WAITERS = CriticalGate.MAX_WAITERS;
    public static final int MAX_ACTIVE_READERS = CriticalGate.MAX_ACTIVE_READERS;
    public enum Mode { READ, WRITE }

    private static final Object OWNER_LOCK = new Object();
    private static final IdentityHashMap<Object, Ticket> OWNERS =
            new IdentityHashMap<>();

    private final CriticalGate engine;
    private final Set<Ticket> tickets = ConcurrentHashMap.newKeySet();
    private boolean closed;

    public CriticalRwGate() { this(new CriticalGate()); }

    CriticalRwGate(CriticalGate engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    public final class Ticket implements AutoCloseable {
        private final Mode mode;
        private final CriticalGate.Ticket underlying;
        private boolean requested;
        private boolean closed;
        private boolean completionAttached;
        private boolean externalCloseRequested;
        private Object ownerDomain;

        private Ticket(Mode mode) {
            this.mode = mode;
            this.underlying = engine.newTicket(mode == Mode.READ
                    ? CriticalGate.Mode.READ : CriticalGate.Mode.WRITE);
        }

        public Mode mode() { return mode; }

        private void registerOwner(Object identity) {
            synchronized (this) {
                if (CriticalRwGate.this.closed)
                    throw new IllegalStateException("RW gate is closed");
                if (requested || closed)
                    throw new IllegalStateException("RW ticket already requested or closed");
                synchronized (OWNER_LOCK) {
                    Ticket held = OWNERS.get(identity);
                    if (held != null) {
                        if (held.mode == Mode.READ && mode == Mode.WRITE)
                            throw new IllegalStateException("read-to-write critical upgrade is forbidden");
                        throw new IllegalStateException(
                                "recursive logical nested critical RW admission is not verified");
                    }
                    OWNERS.put(identity, this);
                    ownerDomain = identity;
                }
                requested = true;
            }
        }

        private void unregisterOwner() {
            Object identity;
            synchronized (this) { identity = ownerDomain; ownerDomain = null; }
            if (identity != null) {
                synchronized (OWNER_LOCK) { OWNERS.remove(identity, this); }
            }
        }

        private Object logicalOwner(boolean synchronous) {
            Object identity = OresScheduler.currentTaskDomain();
            if (identity == null) identity = ActorRuntime.currentActorExecutionDomain();
            if (identity == null) identity = synchronous ? Thread.currentThread() : this;
            return identity;
        }

        public OresFuture<Void> enterAsync() {
            registerOwner(logicalOwner(false));
            try {
                OresFuture<Void> readiness = underlying.enterAsync();
                readiness.whenCompleteRuntime((value, failure) -> {
                    if (failure != null) unregisterOwner();
                });
                return readiness;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        public void enterSync() {
            registerOwner(logicalOwner(true));
            try {
                underlying.enterSync();
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        public OresFuture<Void> admission() {
            synchronized (this) {
                if (!requested && !closed)
                    throw new IllegalStateException("RW admission was not requested");
            }
            return underlying.admission();
        }

        public void releaseOnCompletion(OresFuture<?> completion) {
            Objects.requireNonNull(completion, "completion");
            synchronized (this) {
                if (closed) throw new IllegalStateException("cannot bind a released RW ticket");
                if (completionAttached)
                    throw new IllegalStateException("RW ticket completion already bound");
                completionAttached = true;
            }
            completion.whenCompleteRuntime((value, failure) -> close());
        }

        public boolean isHeld() { return underlying.isHeld(); }

        @Override
        public void close() {
            FencedLogicalOwner owner = null;
            synchronized (this) {
                if (closed || externalCloseRequested) return;
                // Synchronous host entry has no scheduler unwind barrier. An
                // unrelated host thread cannot prove the owner's critical
                // region has exited.
                if (underlying.isHeld() && ownerDomain instanceof Thread thread
                        && thread != Thread.currentThread()) {
                    throw new IllegalStateException(
                            "foreign thread cannot release a live synchronous critical permit");
                }
                // A compiler-owned logical task or actor may hold this permit
                // while guest instructions are executing on another carrier.
                // In that case close is a cancellation request, not release.
                if (underlying.isHeld()
                        && ownerDomain instanceof FencedLogicalOwner fenced
                        && ownerDomain != OresScheduler.currentTaskDomain()
                        && ownerDomain != ActorRuntime.currentActorExecutionDomain()) {
                    externalCloseRequested = true;
                    owner = fenced;
                }
            }
            if (owner != null) {
                owner.cancelAndReleaseAfterUnwind(this::finishClose);
                return;
            }
            finishClose();
        }

        private void closeAfterOwnerUnwind() {
            FencedLogicalOwner owner = null;
            synchronized (this) {
                if (closed || externalCloseRequested) return;
                if (underlying.isHeld() && ownerDomain instanceof FencedLogicalOwner fenced) {
                    externalCloseRequested = true;
                    owner = fenced;
                }
            }
            if (owner != null) owner.cancelAndReleaseAfterUnwind(this::finishClose);
            else finishClose();
        }

        private void finishClose() {
            synchronized (this) {
                if (closed) return;
                closed = true;
                externalCloseRequested = false;
            }
            try { underlying.close(); }
            finally {
                unregisterOwner();
                tickets.remove(this);
            }
        }
    }

    public Ticket newTicket(Mode mode) {
        Objects.requireNonNull(mode, "mode");
        synchronized (this) {
            if (closed) throw new IllegalStateException("RW gate is closed");
            Ticket ticket = new Ticket(mode);
            tickets.add(ticket);
            return ticket;
        }
    }

    /** An existing unqualified source critical always requests WRITE. */
    public Ticket newCriticalTicket() { return newTicket(Mode.WRITE); }

    public int queuedCount() { return engine.queuedCount(); }
    public int activeReaderCount() { return engine.activeReaderCount(); }
    public boolean hasWriter() { return engine.hasWriter(); }

    public static int waitingLogicalDomains() {
        return CriticalGate.waitingLogicalDomains();
    }

    @Override
    public void close() {
        List<Ticket> snapshot;
        synchronized (this) {
            if (closed) return;
            closed = true;
            snapshot = List.copyOf(tickets);
        }
        java.util.Set<CriticalGate.Ticket> preserved =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.Map<Ticket, FencedLogicalOwner> deferred =
                new java.util.IdentityHashMap<>();
        for (Ticket ticket : snapshot) {
            synchronized (ticket) {
                if (ticket.closed || !ticket.requested
                        || !ticket.underlying.isHeld()) continue;
                if (ticket.ownerDomain instanceof FencedLogicalOwner fenced) {
                    preserved.add(ticket.underlying);
                    deferred.put(ticket, fenced);
                } else if (ticket.ownerDomain instanceof Thread) {
                    preserved.add(ticket.underlying);
                }
            }
        }
        // Seal the shared legacy/RW domain, revoking every queued waiter and
        // un-fenced grant. Pending waiters cannot execute guest code and may
        // be revoked now. Active logical task/actor owners are deferred to
        // their terminal unwind barrier; a synchronous host thread keeps its
        // grant until it exits the lexical critical region and closes itself.
        engine.sealDomain(preserved);
        for (Ticket ticket : snapshot) {
            if (deferred.containsKey(ticket)) {
                deferred.get(ticket).cancelAndReleaseAfterUnwind(ticket::finishClose);
            } else {
                boolean heldThread;
                synchronized (ticket) {
                    heldThread = !ticket.closed && ticket.underlying.isHeld()
                            && ticket.ownerDomain instanceof Thread;
                }
                if (!heldThread) ticket.finishClose();
            }
        }
    }
}
