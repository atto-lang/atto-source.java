package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;

/**
 * Bounded, generation-fenced CONTROL transport for child terminal failures.
 *
 * <p>Slots are reserved before child admission. Publication therefore never
 * borrows ordinary actor-mailbox capacity and never allocates queue capacity
 * after a child has already failed. A polled event remains reserved/in-flight
 * until ack/retry/transfer, so supervisor overload cannot silently drop a
 * terminal notice.</p>
 *
 * <p>Guest callbacks must always run outside this monitor.</p>
 */
final class ActorSupervisorControlLane {
    record Snapshot(
            int capacity,
            int reserved,
            int pending,
            int inFlight,
            long published,
            long acknowledged,
            long retried,
            long transferred,
            long reservationRejected,
            long duplicatePublishRejected) { }

    private static final class Slot {
        final ActorRuntime.ActorId child;
        final long generation;
        ActorRuntime.ActorFailureNotice notice;
        Slot next;
        boolean queued;
        boolean inFlight;
        Delivery activeDelivery;
        boolean priorCallbackUncertain;

        Slot(ActorRuntime.ActorId child, long generation) {
            this.child = child;
            this.generation = generation;
        }
    }

    private static final Object TRANSFER_COORDINATOR = new Object();

    private final int capacity;
    private final Map<ActorRuntime.ActorId, Slot> slots = new HashMap<>();
    private Slot head;
    private Slot tail;
    private int pending;
    private int inFlight;
    private boolean strictMode; // irreversible root-only selection
    private long published;
    private long acknowledged;
    private long retried;
    private long transferred;
    private long reservationRejected;
    private long duplicatePublishRejected;

    ActorSupervisorControlLane(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("CONTROL capacity must be positive");
        }
        this.capacity = capacity;
    }

    synchronized void reserve(ActorRuntime.ActorId child, long generation) {
        Objects.requireNonNull(child, "child");
        if (generation <= 0) {
            throw new IllegalArgumentException("CONTROL generation must be positive");
        }
        if (slots.containsKey(child)) {
            throw new IllegalStateException("duplicate actor CONTROL reservation");
        }
        if (slots.size() == capacity) {
            reservationRejected = saturatingIncrement(reservationRejected);
            throw new RejectedExecutionException(
                    "actor supervisor CONTROL slots exhausted; drain terminal events");
        }
        slots.put(child, new Slot(child, generation));
    }

    synchronized boolean publish(ActorRuntime.ActorFailureNotice notice) {
        Objects.requireNonNull(notice, "notice");
        Slot slot = required(notice.actor(), notice.generation());
        if (slot.notice != null) {
            duplicatePublishRejected = saturatingIncrement(duplicatePublishRejected);
            return false;
        }
        slot.notice = notice;
        enqueue(slot);
        published = saturatingIncrement(published);
        return true;
    }

    /**
     * Opaque single-attempt settlement authority. Identity is the exact
     * source lane, Slot object and active Delivery object; never an actor ID
     * or guest-manufacturable generation alone. JVM reference identity cannot
     * wrap or be reused while an old receipt remains reachable. This is local
     * authority only; it must never be serialized as a remote receipt.
     */
    static final class Delivery {
        private final ActorSupervisorControlLane owner;
        private final Slot slot;
        private final ActorRuntime.ActorFailureNotice notice;

        private Delivery(ActorSupervisorControlLane owner, Slot slot) {
            this.owner = owner;
            this.slot = slot;
            this.notice = slot.notice;
        }

        ActorRuntime.ActorFailureNotice notice() {
            return notice;
        }
    }

    Optional<Delivery> poll() {
        return pollMapped(delivery -> delivery);
    }

    // Trusted internal receipt factory only. Construct outward receipt before dequeue.
    synchronized <T> Optional<T> pollMapped(java.util.function.Function<Delivery, T> receipt) {
        if (strictMode) throw new IllegalStateException("strict CONTROL lane cannot downgrade");
        return pollMappedLocked(receipt, false);
    }

    synchronized <T> Optional<T> pollStrictMapped(java.util.function.Function<Delivery, T> receipt) {
        return pollMappedLocked(receipt, true);
    }

    private <T> Optional<T> pollMappedLocked(java.util.function.Function<Delivery, T> receipt,
            boolean strict) {
        if (inFlight != 0) {
            throw new IllegalStateException("overlapping supervisor CONTROL admissions");
        }
        if (head == null) {
            if (strict) strictMode = true;
            return Optional.empty();
        }
        Slot slot = head;
        // Allocate both the opaque delivery lease and its Optional wrapper
        // before removing the notice from the queue. An allocation failure
        // must leave the original CONTROL notice reachable and retryable.
        Delivery delivery = new Delivery(this, slot);
        Optional<T> ready = Optional.of(receipt.apply(delivery));
        if (strict) strictMode = true;
        head = slot.next;
        if (head == null) tail = null;
        slot.next = null;
        slot.queued = false;
        slot.inFlight = true;
        slot.activeDelivery = delivery;
        inFlight = 1;
        pending--;
        return ready;
    }

    synchronized boolean priorCallbackUncertain(Delivery delivery) {
        return requiredDelivery(delivery).priorCallbackUncertain;
    }

    // Trusted caller must establish nonapplication and fence the old callback.
    synchronized void clearPriorCallbackUncertainty(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (strictMode || !slot.priorCallbackUncertain)
            throw new IllegalStateException("legacy clear unavailable");
        slot.priorCallbackUncertain = false;
    }

    synchronized void confirmPriorApplied(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (!slot.priorCallbackUncertain)
            throw new IllegalStateException("no prior callback uncertainty");
        settle(slot);
    }

    synchronized void confirmPriorFencedNotApplied(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (!slot.priorCallbackUncertain)
            throw new IllegalStateException("no prior callback uncertainty");
        slot.priorCallbackUncertain = false;
        retry(delivery);
    }

    synchronized void ack(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (strictMode && slot.priorCallbackUncertain)
            throw new IllegalStateException("prior CONTROL effect requires reconciliation");
        settle(slot);
    }

    private void settle(Slot slot) {
        slots.remove(slot.child);
        slot.inFlight = false;
        slot.activeDelivery = null;
        slot.notice = null;
        inFlight = 0;
        acknowledged = saturatingIncrement(acknowledged);
    }

    synchronized void retry(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        slot.inFlight = false;
        slot.activeDelivery = null;
        inFlight = 0;
        retried = saturatingIncrement(retried);
        enqueue(slot);
    }

    private Slot requiredDelivery(Delivery delivery) {
        Objects.requireNonNull(delivery, "delivery");
        Slot slot = delivery.slot;
        if (delivery.owner != this || slots.get(slot.child) != slot
                || !slot.inFlight || slot.activeDelivery != delivery
                || slot.notice != delivery.notice) {
            throw new IllegalStateException(
                    "stale, foreign or already-settled supervisor CONTROL delivery");
        }
        return slot;
    }

    synchronized void retireGracefully(ActorRuntime.ActorId child, long generation) {
        Slot slot = required(child, generation);
        if (slot.notice != null || slot.queued || slot.inFlight) {
            throw new IllegalStateException(
                    "cannot retire unacknowledged child CONTROL failure");
        }
        slots.remove(child);
    }

    /**
     * Transfer every published event to pre-reserved root slots. Unpublished
     * reservations stay local because their child generations are still alive.
     * Validate the entire batch before any publication or source mutation.
     * Runtime calls this only from a child lane to its VM root fallback; the
     * root never transfers back into a child. Both monitors are held through
     * validation and commit so root poll/ack cannot observe a partial batch.
     */
    void transferPublishedTo(ActorSupervisorControlLane root) {
        transferPublishedTo(root, true, false);
    }

    // Runtime STOP may transfer queued notices immediately but must retain
    // the active callback's slot until the owning local turn exits.
    void transferPublishedTo(ActorSupervisorControlLane root, boolean includeInFlight,
            boolean markInFlightUncertain) {
        Objects.requireNonNull(root, "root");
        if (root == this) {
            throw new IllegalArgumentException("cannot transfer CONTROL to its own lane");
        }
        synchronized (TRANSFER_COORDINATOR) {
            synchronized (this) {
                transferLocked(root, includeInFlight, markInFlightUncertain);
            }
        }
    }

    private void transferLocked(ActorSupervisorControlLane root, boolean includeInFlight,
            boolean markInFlightUncertain) {
        if (strictMode) throw new IllegalStateException("strict root CONTROL cannot transfer");
        if ((!includeInFlight || inFlight == 0) && head == null) return;
        synchronized (root) {
            if (includeInFlight && inFlight != 0) {
                for (Slot slot : slots.values()) {
                    if (slot.inFlight) {
                        validateTarget(root, slot);
                        break;
                    }
                }
            }
            for (Slot slot = head; slot != null; slot = slot.next) {
                validateTarget(root, slot);
            }

            if (includeInFlight && inFlight != 0) {
                for (var iterator = slots.values().iterator(); iterator.hasNext();) {
                    Slot slot = iterator.next();
                    if (slot.inFlight) {
                        root.publishTransferred(slot, markInFlightUncertain);
                        iterator.remove();
                        slot.inFlight = false;
                        slot.activeDelivery = null;
                        slot.notice = null;
                        inFlight = 0;
                        transferred = saturatingIncrement(transferred);
                        break;
                    }
                }
            }

            while (head != null) {
                Slot slot = head;
                root.publishTransferred(slot, false);
                head = slot.next;
                slot.next = null;
                slot.queued = false;
                pending--;
                slots.remove(slot.child);
                slot.notice = null;
                transferred = saturatingIncrement(transferred);
            }
            tail = null;
        }
    }

    // Both monitors are held; destination was validated before any move.
    private void publishTransferred(Slot source, boolean uncertain) {
        Slot target = required(source.child, source.generation);
        target.priorCallbackUncertain = source.priorCallbackUncertain || uncertain;
        publish(source.notice);
    }

    private static void validateTarget(ActorSupervisorControlLane root, Slot source) {
        Slot reserved = root.required(source.child, source.generation);
        if (reserved.notice != null || reserved.queued || reserved.inFlight) {
            throw new IllegalStateException(
                    "duplicate root CONTROL publication for " + source.child);
        }
    }

    synchronized int pendingCount() {
        return pending;
    }

    synchronized boolean hasPending() {
        return pending != 0;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                capacity,
                slots.size(),
                pending,
                inFlight,
                published,
                acknowledged,
                retried,
                transferred,
                reservationRejected,
                duplicatePublishRejected);
    }

    private Slot required(ActorRuntime.ActorId id, long generation) {
        Slot slot = slots.get(id);
        if (slot == null || slot.generation != generation) {
            throw new IllegalStateException(
                    "unknown or stale CONTROL actor generation " + id + "#" + generation);
        }
        return slot;
    }

    private static long saturatingIncrement(long value) {
        return value == Long.MAX_VALUE ? Long.MAX_VALUE : value + 1L;
    }

    private void enqueue(Slot slot) {
        if (slot.notice == null || slot.queued || slot.inFlight) {
            throw new IllegalStateException("duplicate or empty CONTROL enqueue");
        }
        slot.next = null;
        slot.queued = true;
        if (tail == null) head = slot;
        else tail.next = slot;
        tail = slot;
        pending++;
    }
}
