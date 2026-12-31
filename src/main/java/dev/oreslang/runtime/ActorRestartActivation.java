package dev.oreslang.runtime;

/** Candidate single-episode activation ledger. Runtime must authenticate receipts,
 * quiesce old generations and reserve budget before construction. Not a scheduler. */
final class ActorRestartActivation {
    enum Phase { STAGING, ACTIVE, ROLLING_BACK, ESCALATED }
    private final long episode;
    private final long[] old;
    private final long[] staged;
    private int size;
    private Phase phase = Phase.STAGING;

    ActorRestartActivation(long episode, long[] generations) {
        if (episode <= 0 || generations.length == 0 || generations.length > 4096)
            throw new IllegalArgumentException("invalid episode or roster");
        this.episode = episode;
        old = generations.clone();
        staged = new long[old.length];
        for (long g : old) if (g <= 0 || g == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid predecessor");
    }

    synchronized boolean stage(long e, int child, long generation) {
        if (phase != Phase.STAGING || e != episode || child != size || child >= old.length
                || generation <= old[child]) return false;
        staged[size++] = generation;
        return true;
    }

    synchronized boolean commit(long e) {
        if (phase != Phase.STAGING || e != episode || size != old.length) return false;
        phase = Phase.ACTIVE;
        return true;
    }

    synchronized boolean abort(long e) {
        if (phase != Phase.STAGING || e != episode) return false;
        phase = size == 0 ? Phase.ESCALATED : Phase.ROLLING_BACK;
        return true;
    }

    synchronized boolean retired(long e, int child, long generation) {
        if (phase != Phase.ROLLING_BACK || e != episode || child != size - 1
                || generation != staged[child]) return false;
        staged[--size] = 0;
        if (size == 0) phase = Phase.ESCALATED;
        return true;
    }

    synchronized boolean visible(int child, long generation) {
        return phase == Phase.ACTIVE && child >= 0 && child < old.length
                && staged[child] == generation;
    }

    synchronized Phase phase() { return phase; }
    synchronized int retained() { return size; }
}
