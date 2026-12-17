package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Host-only bounded reply ledger. No per-call UUID, random source, hashing, or
 * guest-observable handle. Do not serialize Ticket or treat a slot as authority.
 *
 * This is not actor mailbox integration, network correlation, CONTROL, or a
 * complete OresFuture implementation. No callbacks execute under the gate.
 */
final class GenServerReplyLedger {
    record Target(UUID runtimeId, UUID actorId, long incarnation) {
        Target {
            Objects.requireNonNull(runtimeId, "runtimeId");
            Objects.requireNonNull(actorId, "actorId");
            if (incarnation <= 0) throw new IllegalArgumentException("incarnation must be positive");
        }
    }

    static final class Ticket {
        private final GenServerReplyLedger ledger;
        private final Target target;
        private final long correlation;

        private Ticket(GenServerReplyLedger ledger, Target target, long correlation) {
            this.ledger = ledger;
            this.target = target;
            this.slotIndex = slotIndex;
            this.slotGeneration = slotGeneration;
        }

        long correlationForDiagnostics() {
            return correlation;
        }
    }

    record Snapshot(
            int capacity,
            int pending,
            boolean closed,
            long nextCorrelation,
            long registered,
            long replyClaims,
            long retireClaims,
            long rejectedClaims,
            long capacityRejected) { }

    private final int capacity;
    private final Map<Long, Ticket> pending = new HashMap<>();
    private boolean closed;
    /** Monotonic, process-local, never serialized. Zero means permanently exhausted. */
    private long nextCorrelation = 1L;
    private long registered;
    private long replyClaims;
    private long retireClaims;
    private long rejectedClaims;
    private long capacityRejected;

    GenServerReplyLedger(int capacity) {
        if (capacity < 1 || capacity > 1_000_000)
            throw new IllegalArgumentException("capacity must be 1..1,000,000");
        this.capacity = capacity;
    }

    Ticket register(Target target) {
        Objects.requireNonNull(target, "target");
        synchronized (gate) {
            if (closed) throw new IllegalStateException("ledger is closed");
            if (pending.size() >= capacity) {
                capacityRejected++;
                throw new IllegalStateException("bounded call quota exceeded");
            }
            long correlation = nextCorrelation;
            if (correlation <= 0) {
                throw new IllegalStateException("GenServer correlation sequence exhausted");
            }
            nextCorrelation = correlation == Long.MAX_VALUE ? 0L : correlation + 1L;
            Ticket ticket = new Ticket(this, target, correlation);
            pending.put(correlation, ticket);
            registered++;
            return ticket;
        }
    }

    /** True only once for the exact live Ticket object and target incarnation. */
    boolean tryReply(Ticket ticket, Target respondingActor) {
        Objects.requireNonNull(respondingActor, "respondingActor");
        if (ticket == null || ticket.ledger != this || !ticket.target.equals(respondingActor)) {
            synchronized (pending) { rejectedClaims++; }
            return false;
        }
        synchronized (pending) {
            boolean won = pending.remove(ticket.correlation, ticket);
            if (won) replyClaims++;
            else rejectedClaims++;
            return won;
        }
    }

    /** Timeout/cancel retire only the original ticket; accepted work continues. */
    boolean retire(Ticket ticket) {
        if (ticket == null || ticket.ledger != this) {
            synchronized (pending) { rejectedClaims++; }
            return false;
        }
        synchronized (pending) {
            boolean won = pending.remove(ticket.correlation, ticket);
            if (won) retireClaims++;
            else rejectedClaims++;
            return won;
        }
    }

    private boolean claim(Ticket ticket) {
        if (closed || ticket.slotIndex >= slots.size() || ticket.slotIndex < 0)
            return false;
        Slot slot = slots.get(ticket.slotIndex);
        if (slot.current != ticket || slot.generation != ticket.slotGeneration)
            return false;
        slot.current = null;
        live--;
        // Never wrap generation: permanently retire an exhausted slot.
        if (slot.generation < MAX_SLOT_GENERATION) {
            slot.generation++;
            free.addLast(ticket.slotIndex);
        }
        return true;
    }

    int pendingCount() {
        synchronized (gate) { return live; }
    }

    Snapshot snapshot() {
        synchronized (pending) {
            return new Snapshot(
                    capacity,
                    pending.size(),
                    closed,
                    nextCorrelation,
                    registered,
                    replyClaims,
                    retireClaims,
                    rejectedClaims,
                    capacityRejected);
        }
    }

    /**
     * Close atomically fences further registrations/replies and returns the
     * exact tickets that lost to shutdown. The caller may settle associated
     * runtime-owned Futures only after this method releases the ledger lock.
     */
    List<Ticket> closeTickets() {
        synchronized (pending) {
            if (closed) return List.of();
            closed = true;
            List<Ticket> discarded = List.copyOf(pending.values());
            pending.clear();
            return discarded;
        }
    }

    /** Close atomically fences further registrations/replies; no callbacks. */
    int close() {
        return closeTickets().size();
    }
}
