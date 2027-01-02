package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Host-only bounded reply ledger. No per-call UUID, random source, hashing, or
 * guest-observable handle. Do not serialize Ticket or treat a slot as authority.
 *
 * <p>Tickets are opaque single-use local objects. Correlations are deterministic
 * process-local sequence numbers for diagnostics, while runtime/actor/incarnation
 * identity remains the authority fence.</p>
 *
 * <p>This is not actor mailbox integration, network correlation, CONTROL, or a
 * complete OresFuture implementation. No callbacks or guest code run under the
 * gate.</p>
 */
final class GenServerReplyLedger {
    static final class AdmissionException extends IllegalStateException {
        enum Reason { CLOSED, CAPACITY, CORRELATION_EXHAUSTED }
        private final Reason reason;

        AdmissionException(Reason reason, String message) {
            super(message, null);
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        Reason reason() { return reason; }
    }

    record Target(UUID runtimeId, UUID actorId, long incarnation) {
        Target {
            Objects.requireNonNull(runtimeId, "runtimeId");
            Objects.requireNonNull(actorId, "actorId");
            if (incarnation <= 0) {
                throw new IllegalArgumentException("incarnation must be positive");
            }
        }
    }

    static final class Ticket {
        private final GenServerReplyLedger ledger;
        private final Target target;
        private final int slotIndex;
        private final long slotGeneration;
        private final long correlation;

        private Ticket(GenServerReplyLedger ledger, Target target,
                       int slotIndex, long slotGeneration, long correlation) {
            this.ledger = ledger;
            this.target = target;
            this.slotIndex = slotIndex;
            this.slotGeneration = slotGeneration;
            this.correlation = correlation;
        }

        // Diagnostics for runtime-package tests; NOT remotely sendable IDs.
        int slotIndex() { return slotIndex; }
        long slotGeneration() { return slotGeneration; }
        long correlationForDiagnostics() { return correlation; }
        Target target() { return target; }
        boolean matchesTarget(Target candidate) { return target.equals(candidate); }
    }

    private static final long MAX_SLOT_GENERATION = 0xffff_ffffL;

    private static final class Slot {
        private long generation = 1;
        private Ticket current;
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
    private final Object gate = new Object();
    // Lazy slot expansion, bounded by capacity. Access always guarded by gate.
    private final ArrayList<Slot> slots = new ArrayList<>();
    private final ArrayDeque<Integer> free = new ArrayDeque<>();
    private boolean closed;
    private int live;
    /** Monotonic and local. Zero permanently marks sequence exhaustion. */
    private long nextCorrelation = 1L;
    private long registered;
    private long replyClaims;
    private long retireClaims;
    private long rejectedClaims;
    private long capacityRejected;

    GenServerReplyLedger(int capacity) {
        if (capacity < 1 || capacity > 1_000_000) {
            throw new IllegalArgumentException("capacity must be 1..1,000,000");
        }
        this.capacity = capacity;
    }

    Ticket register(Target target) {
        Objects.requireNonNull(target, "target");
        synchronized (gate) {
            if (closed) {
                throw new AdmissionException(AdmissionException.Reason.CLOSED,
                        "GenServer reply ledger is closed");
            }
            if (live >= capacity) {
                throw capacityRejected("bounded GenServer call quota exceeded");
            }
            if (nextCorrelation == 0L) {
                throw new AdmissionException(AdmissionException.Reason.CORRELATION_EXHAUSTED,
                        "GenServer correlation sequence exhausted");
            }
            final int index;
            final Slot slot;
            if (!free.isEmpty()) {
                index = free.removeLast();
                slot = slots.get(index);
            } else {
                if (slots.size() == capacity) {
                    throw capacityRejected("all reply slots permanently retired");
                }
                index = slots.size();
                slot = new Slot();
                slots.add(slot);
            }
            // Ticket construction can fail (e.g. OOM); do not strand a credit.
            try {
                Ticket ticket = new Ticket(this, target, index, slot.generation, nextCorrelation);
                if (slot.current != null)
                    throw new IllegalStateException("allocated occupied slot");
                slot.current = ticket;
                live++;
                nextCorrelation = nextCorrelation == Long.MAX_VALUE ? 0L : nextCorrelation + 1L;
                registered = saturatingIncrement(registered);
                return ticket;
            } catch (RuntimeException | Error failure) {
                // A fresh never-used slot is still eligible for reuse.
                free.addLast(index);
                throw failure;
            }
        }
    }

    private AdmissionException capacityRejected(String message) {
        capacityRejected = saturatingIncrement(capacityRejected);
        return new AdmissionException(AdmissionException.Reason.CAPACITY, message);
    }

    /**
     * True only once, for the exact live Ticket object and target incarnation.
     * False never settles another request and never proves actor death.
     */
    boolean tryReply(Ticket ticket, Target respondingActor) {
        Objects.requireNonNull(respondingActor, "respondingActor");
        synchronized (gate) {
            boolean won = ticket != null && ticket.ledger == this
                    && ticket.target.equals(respondingActor) && claim(ticket);
            if (won) replyClaims = saturatingIncrement(replyClaims);
            else rejectedClaims = saturatingIncrement(rejectedClaims);
            return won;
        }
    }

    /** Timeout/cancel retire only the original ticket; accepted work continues. */
    boolean retire(Ticket ticket) {
        synchronized (gate) {
            boolean won = ticket != null && ticket.ledger == this && claim(ticket);
            if (won) retireClaims = saturatingIncrement(retireClaims);
            else rejectedClaims = saturatingIncrement(rejectedClaims);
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
        synchronized (gate) {
            return new Snapshot(capacity, live, closed, nextCorrelation, registered,
                    replyClaims, retireClaims, rejectedClaims, capacityRejected);
        }
    }

    /**
     * Close atomically fences further registrations and replies, clears memory,
     * and returns the exact tickets that lost to shutdown in registration order.
     * The caller settles them after the lock is released.
     */
    List<Ticket> closeTickets() {
        synchronized (gate) {
            if (closed) return List.of();
            List<Ticket> discarded = slots.stream().map(slot -> slot.current)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparingLong(ticket -> ticket.correlation))
                    .toList();
            closed = true;
            live = 0;
            slots.clear();
            free.clear();
            return discarded;
        }
    }

    int close() {
        return closeTickets().size();
    }

    private static long saturatingIncrement(long value) {
        return value == Long.MAX_VALUE ? Long.MAX_VALUE : value + 1L;
    }
}
