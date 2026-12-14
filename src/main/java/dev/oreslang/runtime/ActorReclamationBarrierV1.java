package dev.oreslang.runtime;

/** Actor lifecycle monitor owns this barrier. Quarantine is sticky. */
final class ActorReclamationBarrierV1 {
    enum Phase { WAITING, RECLAIMING, CONFIRMED, QUARANTINED }
    private Phase phase = Phase.WAITING;
    private Throwable failure;
    private boolean drainClaimed;
    private boolean drainComplete;

    boolean claimDrain() {
        if (phase != Phase.WAITING || drainClaimed) return false;
        drainClaimed = true;
        return true;
    }

    void finishDrain() {
        if (phase != Phase.WAITING || !drainClaimed || drainComplete)
            throw new IllegalStateException("invalid terminal drain completion");
        drainComplete = true;
    }

    boolean beginAfterDrain() {
        return drainComplete && begin();
    }

    void quarantineDrain(Throwable cause) {
        if (phase != Phase.WAITING || !drainClaimed || drainComplete || cause == null)
            throw new IllegalStateException("invalid terminal drain failure");
        failure = cause;
        phase = Phase.QUARANTINED;
    }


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
