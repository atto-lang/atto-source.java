package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** One-shot ownership transfer for an independently authorized dormant cohort.
 * This ledger does not authenticate physical receipts or publish actor refs.
 * The recovery coordinator owns the wider roster and runtime transaction. */
final class CohortStagingClaimV1<T extends CohortStagingClaimV1.Reservation> {
    /** Reservation-local fence shared by issuance, publication and runtime cleanup.
     * The reservation monitor never acquires a claim or runtime lifecycle lock. */
    static class Reservation {
        private final long episode;
        private enum State { FRESH, STAGED, CLEANUP, RELEASED, PUBLISHED }
        private State state = State.FRESH;
        Reservation(long episode) {
            if (episode <= 0) throw new IllegalArgumentException("invalid reservation episode");
            this.episode = episode;
        }
        private synchronized boolean issue(long expected) {
            if (expected != episode || state != State.FRESH) return false;
            state = State.STAGED;
            return true;
        }
        private synchronized boolean staged() { return state == State.STAGED; }
        private synchronized boolean claimDiscard() {
            if (state != State.STAGED) return false;
            state = State.CLEANUP;
            return true;
        }
        /** Runtime cleanup may fence a fresh or staged handle (e.g. close).
         * A claim-discard already fenced the same handle. Physical cleanup is
         * separately serialized by the runtime lifecycle lock. */
        final synchronized boolean fenceCleanup() {
            if (state == State.PUBLISHED) return false;
            if (state != State.RELEASED) state = State.CLEANUP;
            return true;
        }
        /** Called by the runtime only after physical cleanup and accounting release. */
        final synchronized void confirmCleanupReleased() {
            if (state != State.CLEANUP) throw new IllegalStateException("cleanup not pending");
            state = State.RELEASED;
        }
        final synchronized boolean cleanupReleased() { return state == State.RELEASED; }
        private synchronized <V> boolean publish(AtomicReference<V> current, V before, V after) {
            if (state != State.STAGED || !current.compareAndSet(before, after)) return false;
            state = State.PUBLISHED;
            return true;
        }
    }
    enum Phase { UNCLAIMED, RESERVING, STAGED, DISCARDING, CLOSED }
    private final long episode;
    private Phase phase = Phase.UNCLAIMED;
    private T reservation;

    CohortStagingClaimV1(long episode) {
        if (episode <= 0) throw new IllegalArgumentException("invalid episode");
        this.episode = episode;
    }

    synchronized boolean canBegin(long expected) {
        return expected == episode && phase == Phase.UNCLAIMED;
    }

    synchronized void begin(long expected) {
        if (!canBegin(expected)) throw new IllegalStateException("staging already claimed");
        phase = Phase.RESERVING;
    }

    synchronized void finishReservation(T owned) {
        if (phase != Phase.RESERVING) throw new IllegalStateException("no reservation claim");
        Reservation candidate = Objects.requireNonNull(owned, "reservation");
        if (!candidate.issue(episode)) throw new IllegalStateException("foreign or already issued reservation");
        reservation = owned;
        phase = Phase.STAGED;
    }

    synchronized void failReservation() {
        if (phase != Phase.RESERVING) throw new IllegalStateException("no reservation claim");
        phase = Phase.CLOSED;
    }

    synchronized T takeForDiscard(long expected) {
        if (expected != episode || phase != Phase.STAGED)
            throw new IllegalStateException("no matching staged reservation");
        T owned = reservation;
        Reservation candidate = owned;
        if (!candidate.claimDiscard()) throw new IllegalStateException("reservation no longer staged");
        // Retain the exact handle until physical release is confirmed.
        phase = Phase.DISCARDING;
        return owned;
    }

    synchronized void finishDiscard() {
        if (phase != Phase.DISCARDING || !reconcileReleased(episode))
            throw new IllegalStateException("no confirmed discard release");
    }

    /** Runtime close may release a staged handle without a coordinator discard.
     * A cleanup fence or fault alone is not a receipt. No runtime lock is taken. */
    synchronized boolean reconcileReleased(long expected) {
        if (expected != episode || (phase != Phase.STAGED && phase != Phase.DISCARDING)
                || reservation == null || !reservation.cleanupReleased()) return false;
        reservation = null;
        phase = Phase.CLOSED;
        return true;
    }

    // Identity, not equals(), identifies the retained reservation. The
    // publication primitive holds this monitor through CAS and ownership transfer.
    synchronized boolean ownsStaged(long expected, Object owned) {
        return expected == episode && phase == Phase.STAGED
                && owned != null && reservation == owned && ((Reservation) reservation).staged();
    }

    /** Package-trusted registry CAS and ownership consumption are one operation.
     * No caller callback, allocation, or separate completion transition.
     * A failed CAS leaves the exact reservation available for disposal. */
    synchronized <V> boolean commitPublication(long expected, Object owned,
            AtomicReference<V> current, V before, V after) {
        if (!ownsStaged(expected, owned) || current == null || before == null
                || after == null || before == after || !((Reservation) reservation).publish(current, before, after))
            return false;
        reservation = null;
        phase = Phase.CLOSED;
        return true;
    }

    synchronized Phase phase() { return phase; }
}
