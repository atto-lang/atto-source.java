package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** One-shot ownership transfer for an independently authorized dormant cohort.
 * This ledger does not authenticate physical receipts or publish actor refs.
 * The recovery coordinator owns the wider roster and runtime transaction. */
final class CohortStagingClaimV1<T extends CohortStagingClaimV1.Reservation> {
    /** The issuance bit belongs to the reservation, not a particular claim.
     * Never clear it: a consumed or discarded handle cannot be reissued. */
    static class Reservation {
        private final long episode;
        private final AtomicBoolean issued = new AtomicBoolean();
        Reservation(long episode) {
            if (episode <= 0) throw new IllegalArgumentException("invalid reservation episode");
            this.episode = episode;
        }
        private boolean issue(long expected) {
            return expected == episode && issued.compareAndSet(false, true);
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
        reservation = null;
        phase = Phase.DISCARDING;
        return owned;
    }

    synchronized void finishDiscard() {
        if (phase != Phase.DISCARDING) throw new IllegalStateException("no discard claim");
        phase = Phase.CLOSED;
    }

    // Identity, not equals(), identifies the retained reservation. The
    // publication primitive holds this monitor through CAS and ownership transfer.
    synchronized boolean ownsStaged(long expected, Object owned) {
        return expected == episode && phase == Phase.STAGED
                && owned != null && reservation == owned;
    }

    /** Package-trusted registry CAS and ownership consumption are one operation.
     * No caller callback, allocation, or separate completion transition.
     * A failed CAS leaves the exact reservation available for disposal. */
    synchronized <V> boolean commitPublication(long expected, Object owned,
            AtomicReference<V> current, V before, V after) {
        if (!ownsStaged(expected, owned) || current == null || before == null
                || after == null || before == after || !current.compareAndSet(before, after))
            return false;
        reservation = null;
        phase = Phase.CLOSED;
        return true;
    }

    synchronized Phase phase() { return phase; }
}
