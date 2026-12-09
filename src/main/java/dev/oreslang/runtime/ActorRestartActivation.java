package dev.oreslang.runtime;

/** Fixed-span activation ledger. The runtime must authenticate all receipts,
 * quiesce old generations and reserve budget before construction. Not a scheduler. */
final class ActorRestartActivation {
    enum Phase { STAGING, ACTIVE, ROLLING_BACK, QUARANTINED, ESCALATED }
    private final long episode;
    private final long[] old;
    private final long[] staged;
    private final boolean[] ready;
    private int size;
    private int readyCount;
    private Phase phase = Phase.STAGING;

    ActorRestartActivation(long episode, long[] generations) {
        if (episode <= 0 || generations.length == 0 || generations.length > 4096)
            throw new IllegalArgumentException("invalid episode or roster");
        this.episode = episode;
        old = generations.clone();
        staged = new long[old.length];
        ready = new boolean[old.length];
        for (long g : old) if (g <= 0 || g == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid predecessor");
    }

    synchronized boolean stage(long e, int child, long generation) {
        if (phase != Phase.STAGING || e != episode || child != size || child >= old.length
                || generation <= old[child]) return false;
        staged[size++] = generation;
        return true;
    }

    synchronized boolean initialized(long e, int child, long generation) {
        if (phase != Phase.STAGING || e != episode || child < 0 || child >= size
                || staged[child] != generation || ready[child]) return false;
        ready[child] = true;
        readyCount++;
        return true;
    }

    synchronized boolean commit(long e) {
        if (phase != Phase.STAGING || e != episode || size != old.length
                || readyCount != size) return false;
        phase = Phase.ACTIVE;
        return true;
    }

    synchronized boolean abort(long e) {
        if (phase != Phase.STAGING || e != episode) return false;
        phase = size == 0 ? Phase.ESCALATED : Phase.ROLLING_BACK;
        return true;
    }

    synchronized boolean retirementFailed(long e, int child, long generation) {
        if (phase != Phase.ROLLING_BACK || !topMatches(e, child, generation)) return false;
        phase = Phase.QUARANTINED;
        return true;
    }

    private boolean topMatches(long e, int child, long generation) {
        return e == episode && size > 0 && child == size - 1 && staged[child] == generation;
    }

    /** Only an authenticated physical retirement receipt may remove retained ownership. */
    synchronized boolean retired(long e, int child, long generation) {
        if ((phase != Phase.ROLLING_BACK && phase != Phase.QUARANTINED)
                || !topMatches(e, child, generation)) return false;
        if (ready[child]) {
            ready[child] = false;
            readyCount--;
        }
        staged[--size] = 0;
        phase = size == 0 ? Phase.ESCALATED : Phase.ROLLING_BACK;
        return true;
    }

    synchronized boolean visible(int child, long generation) {
        return phase == Phase.ACTIVE && child >= 0 && child < old.length
                && staged[child] == generation;
    }

    synchronized Phase phase() { return phase; }
    synchronized int retained() { return size; }
    synchronized int initializedCount() { return readyCount; }
}
