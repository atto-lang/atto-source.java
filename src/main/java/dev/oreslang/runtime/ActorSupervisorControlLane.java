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
        ActorRuntime.RootControlEffectAttempt effectAttempt;
        // Managed root restart only. Reciprocal edges are lane-owned.
        Slot predecessor;
        Slot successor;
        boolean successorReserved;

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
    // Once selected, strict settlement is irreversible for this lane.
    private boolean strictMode;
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

    /**
     * Bind the replacement before actor visibility or failure publication.
     * The already-admitted executor may outlive its observation delivery;
     * its exact predecessor Slot and invocation must still be authoritative.
     */
    synchronized void reserveManagedReplacement(Delivery admittedDelivery,
            ActorRuntime.RootControlEffectAttempt attempt,
            ActorRuntime.ActorId child, long generation) {
        Objects.requireNonNull(admittedDelivery, "admittedDelivery");
        Objects.requireNonNull(attempt, "attempt");
        Slot original = admittedDelivery.slot;
        if (!strictMode || admittedDelivery.owner != this
                || slots.get(original.child) != original
                || original.notice != admittedDelivery.notice
                || original.effectAttempt != attempt
                || attempt.kind() != ActorRuntime.RootControlEffectKind.RESTART
                || original.successorReserved || original.predecessor != null
                || generation <= original.generation) {
            throw new IllegalStateException("stale or duplicate managed replacement reservation");
        }
        attempt.managedRestart.requireAdmittedUnrecorded();
        reserve(child, generation);
        Slot replacement = slots.get(child);
        original.successorReserved = true;
        original.successor = replacement;
        replacement.predecessor = original;
    }

    /** Only the admitted executor may report a preconstruction rejection. */
    synchronized void recordManagedConstructionFailure(Delivery admittedDelivery,
            ActorRuntime.RootControlEffectAttempt attempt,
            ManagedRestartConstructionFailure reason) {
        Objects.requireNonNull(admittedDelivery, "admittedDelivery");
        Objects.requireNonNull(attempt, "attempt");
        Slot original = admittedDelivery.slot;
        if (!strictMode || admittedDelivery.owner != this
                || slots.get(original.child) != original
                || original.notice != admittedDelivery.notice
                || original.effectAttempt != attempt
                || attempt.kind() != ActorRuntime.RootControlEffectKind.RESTART
                || original.successorReserved || original.predecessor != null) {
            throw new IllegalStateException("no matching preconstruction execution");
        }
        attempt.managedRestart.rejectBeforeConstruction(reason);
    }

    synchronized Optional<ManagedRestartConstructionFailure> managedConstructionFailure(
            Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        requiredUncertain(delivery, attempt);
        return attempt.managedRestart.constructionFailure();
    }

    synchronized void confirmManagedConstructionFailure(
            Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        Slot original = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireConstructionFailure();
        if (original.successorReserved)
            throw new IllegalStateException("construction already reserved a successor");
        // Fence this invocation permanently; reoffer its original notice.
        original.effectAttempt = null;
        requeue(original);
    }

    synchronized boolean publish(ActorRuntime.ActorFailureNotice notice) {
        return publish(notice, null);
    }

    private boolean publish(ActorRuntime.ActorFailureNotice notice,
            ActorRuntime.RootControlEffectAttempt effectAttempt) {
        Objects.requireNonNull(notice, "notice");
        Slot slot = required(notice.actor(), notice.generation());
        if (slot.notice != null) {
            duplicatePublishRejected = saturatingIncrement(duplicatePublishRejected);
            return false;
        }
        slot.notice = notice;
        slot.effectAttempt = effectAttempt;
        enqueue(slot);
        published = saturatingIncrement(published);
        return true;
    }

    /**
     * Opaque single-attempt settlement authority. Identity is the exact
     * source lane, Slot and active Delivery object; never an actor ID or
     * guest-manufacturable generation alone. Reachable stale references cannot
     * alias new objects, so no finite numeric receipt counter is needed.
     */
    static final class Delivery {
        private final ActorSupervisorControlLane owner;
        private final Slot slot;
        private final ActorRuntime.ActorFailureNotice notice;
        private final boolean reconciliationRequired;
        private final ActorRuntime.RootControlEffectAttempt legacyAttempt;

        private Delivery(ActorSupervisorControlLane owner, Slot slot) {
            this.owner = owner;
            this.slot = slot;
            this.notice = slot.notice;
            this.reconciliationRequired = slot.effectAttempt != null;
            this.legacyAttempt = new ActorRuntime.RootControlEffectAttempt(
                    ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN);
        }

        ActorRuntime.ActorFailureNotice notice() {
            return notice;
        }

        boolean requiresReconciliation() {
            return reconciliationRequired;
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
        // Preserve FIFO among eligible notices. Pinned successors count as
        // pending but cannot be consumed until their predecessor settles.
        Slot previous = null;
        Slot slot = head;
        while (slot != null && slot.predecessor != null) {
            previous = slot;
            slot = slot.next;
        }
        if (slot == null) {
            if (strict) strictMode = true;
            return Optional.empty();
        }
        if (!strict && slot.effectAttempt != null && slot.effectAttempt.kind()
                != ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN) {
            throw new IllegalStateException("typed CONTROL recovery requires strict polling");
        }
        // Allocate both the opaque delivery lease and its Optional wrapper
        // before removing the notice from the queue. An allocation failure
        // must leave the original CONTROL notice reachable and retryable.
        Delivery delivery = new Delivery(this, slot);
        Optional<T> ready = Optional.of(receipt.apply(delivery));
        if (strict) strictMode = true;
        if (previous == null) head = slot.next;
        else previous.next = slot.next;
        if (tail == slot) tail = previous;
        slot.next = null;
        slot.queued = false;
        slot.inFlight = true;
        slot.activeDelivery = delivery;
        inFlight = 1;
        pending--;
        return ready;
    }

    synchronized boolean requiresReconciliation(Delivery delivery) {
        return requiredDelivery(delivery).effectAttempt != null;
    }

    // Mark uncertainty BEFORE calling an effectful host. Neither polling
    // nor a transport receipt constitutes effect admission or commitment.
    synchronized Optional<ActorRuntime.RootControlEffectAttempt> pendingEffect(Delivery delivery) {
        return Optional.ofNullable(requiredDelivery(delivery).effectAttempt);
    }

    synchronized ActorRuntime.RootControlEffectAttempt beginEffect(Delivery delivery,
            ActorRuntime.RootControlEffectKind kind) {
        Slot slot = requiredDelivery(delivery);
        Objects.requireNonNull(kind, "kind");
        if (!strictMode || slot.effectAttempt != null
                || kind == ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN) {
            throw new IllegalStateException("CONTROL effect is not eligible to start");
        }
        // Allocate before mutation. Observation reoffers retain this identity.
        var attempt = new ActorRuntime.RootControlEffectAttempt(kind);
        slot.effectAttempt = attempt;
        return attempt;
    }

    /**
     * Consume a typed policy decision, not a callback. The ledger performs
     * no lifecycle I/O under its monitor. A non-ACK decision reserves an
     * invocation and returns it to the trusted effect executor.
     */
    synchronized Optional<ActorRuntime.RootControlEffectAttempt> submitDecision(
            Delivery delivery, ActorRuntime.RootControlDecision decision) {
        Slot slot = requiredDelivery(delivery);
        Objects.requireNonNull(decision, "decision");
        if (!strictMode || slot.effectAttempt != null) {
            throw new IllegalStateException("CONTROL decision is not eligible");
        }
        if (decision == ActorRuntime.RootControlDecision.ACKNOWLEDGE) {
            settle(slot);
            return Optional.empty();
        }
        var kind = switch (decision) {
            case STOP -> ActorRuntime.RootControlEffectKind.STOP;
            case RESTART -> ActorRuntime.RootControlEffectKind.RESTART;
            case ESCALATE -> ActorRuntime.RootControlEffectKind.ESCALATE;
            case ACKNOWLEDGE -> throw new AssertionError("handled above");
        };
        // Materialize the outward result before mutating the slot.
        var attempt = new ActorRuntime.RootControlEffectAttempt(kind);
        var result = Optional.of(attempt);
        slot.effectAttempt = attempt;
        return result;
    }

    /**
     * Trusted local parent dispatcher admits escalation before invoking its
     * existing fail-stop path. Never called by guest policy code.
     */
    synchronized void admitParentEscalation(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (strictMode || slot.effectAttempt != null) {
            throw new IllegalStateException("parent CONTROL escalation is not eligible");
        }
        slot.effectAttempt = new ActorRuntime.RootControlEffectAttempt(
                ActorRuntime.RootControlEffectKind.ESCALATE);
    }

    synchronized void ack(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (slot.effectAttempt != null && (strictMode || slot.effectAttempt.kind()
                != ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN)) {
            throw new IllegalStateException("uncertain CONTROL requires authoritative reconciliation");
        }
        settle(slot);
    }

    synchronized void confirmApplied(Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        Slot slot = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireUnmanaged();
        settle(slot);
    }

    synchronized void confirmFencedNotApplied(Delivery delivery,
            ActorRuntime.RootControlEffectAttempt attempt) {
        Slot slot = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireUnmanaged();
        // Caller must have proved nonapplication AND fenced prior execution.
        // Retire the old receipt; only a fresh offer may start an effect.
        slot.effectAttempt = null;
        requeue(slot);
    }

    /** Admission and generic reconciliation share the same lane monitor. */
    synchronized void admitManagedRestart(Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        requiredUncertain(delivery, attempt);
        if (attempt.kind() != ActorRuntime.RootControlEffectKind.RESTART)
            throw new IllegalArgumentException("not a RESTART invocation");
        // Check space for a distinct replacement CONTROL slot. This is
        // a pre-execution rejection, not an exception from spawn or startup.
        if (slots.size() == capacity) {
            attempt.managedRestart.defer();
            reservationRejected = saturatingIncrement(reservationRejected);
            throw new RejectedExecutionException("managed restart needs a spare CONTROL slot");
        }
        attempt.managedRestart.admit();
    }

    synchronized void abandonDeferredManagedRestart(Delivery delivery,
            ActorRuntime.RootControlEffectAttempt attempt) {
        Slot slot = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireDeferred();
        // No executor was admitted. Retire this invocation, not its notice.
        slot.effectAttempt = null;
        requeue(slot);
    }

    synchronized Optional<ActorRuntime.ActorRef<?>> managedReplacement(
            Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        requiredUncertain(delivery, attempt);
        return attempt.managedRestart.replacement();
    }

    synchronized void confirmManagedRestart(Delivery delivery,
            ActorRuntime.RootControlEffectAttempt attempt, ActorRuntime.ActorRef<?> replacement) {
        Slot slot = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireExactReplacement(replacement);
        settle(slot);
    }

    /**
     * Failed startup is a completed failed attempt, NOT proof of
     * nonapplication. Retain the replacement's independent failure notice
     * as the next policy input before releasing the original slot.
     */
    synchronized void confirmManagedRestartFailure(Delivery delivery,
            ActorRuntime.RootControlEffectAttempt attempt, ActorRuntime.ActorRef<?> replacement,
            ActorRuntime.ActorFailureNotice replacementFailure) {
        Slot original = requiredUncertain(delivery, attempt);
        attempt.managedRestart.requireExactReplacement(replacement);
        if (replacementFailure == null || !replacement.id().equals(replacementFailure.actor())
                || replacement.generation() != replacementFailure.generation())
            throw new IllegalArgumentException("failure notice does not identify replacement");
        Slot successor = required(replacementFailure.actor(), replacementFailure.generation());
        if (successor == original || original.successor != successor
                || successor.predecessor != original || successor.notice != replacementFailure
                || !successor.queued || successor.inFlight || successor.effectAttempt != null)
            throw new IllegalStateException("replacement failure is not an untouched pending CONTROL notice");
        settle(original);
    }

    private Slot requiredUncertain(Delivery delivery, ActorRuntime.RootControlEffectAttempt attempt) {
        Slot slot = requiredDelivery(delivery);
        if (!strictMode || attempt == null || slot.effectAttempt != attempt) {
            throw new IllegalStateException("no strict uncertain CONTROL effect");
        }
        return slot;
    }

    private void settle(Slot slot) {
        // A pinned successor cannot acquire a delivery. Settling the
        // predecessor releases the exact edge without moving queue entries.
        if (slot.predecessor != null)
            throw new IllegalStateException("pinned CONTROL cannot settle");
        detachSuccessor(slot);
        slots.remove(slot.child);
        slot.inFlight = false;
        slot.activeDelivery = null;
        slot.notice = null;
        inFlight = 0;
        acknowledged = saturatingIncrement(acknowledged);
    }

    synchronized void retry(Delivery delivery) {
        Slot slot = requiredDelivery(delivery);
        if (!strictMode && slot.effectAttempt != null && slot.effectAttempt.kind()
                != ActorRuntime.RootControlEffectKind.LEGACY_POLICY_UNKNOWN) {
            throw new IllegalStateException("typed CONTROL effect requires recovery");
        }
        requeue(slot);
    }

    private void requeue(Slot slot) {
        // In strict mode a retry of uncertainty is observation-only; it
        // preserves the marker and cannot authorize another effect.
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

    private void detachSuccessor(Slot original) {
        Slot successor = original.successor;
        if (successor != null) {
            successor.predecessor = null;
            original.successor = null;
        }
    }

    synchronized void retireGracefully(ActorRuntime.ActorId child, long generation) {
        Slot slot = required(child, generation);
        if (slot.notice != null || slot.queued || slot.inFlight) {
            throw new IllegalStateException(
                    "cannot retire unacknowledged child CONTROL failure");
        }
        // Spawn rollback or clean retirement may retire an unpublished
        // replacement. Drop the reciprocal edge, never the predecessor.
        if (slot.predecessor != null) detachSuccessor(slot.predecessor);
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
        transferPublishedTo(root, true);
    }

    // Caller holds actor lifecycle authority. False transfers queued notices
    // only; true requires local callback exit or no active callback.
    void transferPublishedTo(ActorSupervisorControlLane root, boolean includeInFlight) {
        Objects.requireNonNull(root, "root");
        if (root == this) {
            throw new IllegalArgumentException("cannot transfer CONTROL to its own lane");
        }
        synchronized (TRANSFER_COORDINATOR) {
            synchronized (this) {
                transferLocked(root, includeInFlight);
            }
        }
    }

    private void transferLocked(ActorSupervisorControlLane root, boolean includeInFlight) {
        // Strict mode is the root recovery boundary, never a source of
        // transfers to a less strict ledger.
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
                        // A source policy turn may have started or committed an
                        // effect. Transfer is not proof of nonexecution; preserve
                        // the immutable notice but mark its delivery as uncertain.
                        root.publish(slot.notice, slot.effectAttempt != null
                                ? slot.effectAttempt : slot.activeDelivery.legacyAttempt);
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
                root.publish(slot.notice, slot.effectAttempt);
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

    private static void validateTarget(ActorSupervisorControlLane root, Slot source) {
        Slot reserved = root.required(source.child, source.generation);
        if (reserved.notice != null || reserved.queued || reserved.inFlight
                || reserved.predecessor != null) {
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
