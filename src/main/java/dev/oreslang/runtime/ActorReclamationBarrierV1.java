package dev.oreslang.runtime;

/** Actor lifecycle monitor owns this barrier. Quarantine is sticky. */
final class ActorReclamationBarrierV1 {
    enum Phase { WAITING, RECLAIMING, CONFIRMED, QUARANTINED }
    private Phase phase = Phase.WAITING;
    private Throwable failure;

    boolean begin() {
        if (phase != Phase.WAITING) return false;
        phase = Phase.RECLAIMING;
        return true;
    }

    void confirm() {
        if (phase != Phase.RECLAIMING) throw new IllegalStateException("not reclaiming");
        phase = Phase.CONFIRMED;
    }

    void quarantine(Throwable cause) {
        if (phase != Phase.RECLAIMING || cause == null)
            throw new IllegalStateException("invalid quarantine");
        failure = cause;
        phase = Phase.QUARANTINED;
    }

    boolean quarantined() { return phase == Phase.QUARANTINED; }
    boolean confirmed() { return phase == Phase.CONFIRMED; }
    Throwable failure() { return failure; }
}
