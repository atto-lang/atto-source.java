package dev.oreslang.runtime;

import java.util.Objects;
import java.util.function.Consumer;

/** Fixed-span activation ledger. The runtime must authenticate all receipts,
 * quiesce old generations and reserve budget before construction. Not a scheduler. */
final class ActorRestartActivation {
    enum Phase { STAGING, ACTIVE, ROLLING_BACK, QUARANTINED, ESCALATED }
    private final long episode;
    private final long[] old;
    private final long[] staged;
    private final boolean[] ready;
    private final boolean[] forceHeld;
    private int size;
    private int readyCount;
    private int forceHolds;
    private Object boundOwner;
    private Consumer<Boolean> pendingCommit;
    private Phase phase = Phase.STAGING;

    /** Immutable runtime member identity; no caller-supplied slot at DATA admission. */
    static final class Member {
        private final ActorRestartActivation ledger;
        private final int child;
        private final long generation;

        private Member(ActorRestartActivation ledger, int child, long generation) {
            this.ledger = ledger;
            this.child = child;
            this.generation = generation;
        }

        boolean visible() { return ledger.visible(child, generation); }
        boolean initialized() { return ledger.initialized(ledger.episode, child, generation); }
        void abort() { ledger.abort(ledger.episode); }
        boolean fenceTermination() { return ledger.abort(ledger.episode); }
        boolean beginForceFence() { return ledger.beginForceFence(child, generation); }
        void endForceFence() { ledger.endForceFence(child, generation); }
    }

    ActorRestartActivation(long episode, long[] generations) {
        if (episode <= 0 || generations.length == 0 || generations.length > 4096)
            throw new IllegalArgumentException("invalid episode or roster");
        this.episode = episode;
        old = generations.clone();
        staged = new long[old.length];
        ready = new boolean[old.length];
        forceHeld = new boolean[old.length];
        for (long g : old) if (g <= 0 || g == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid predecessor");
    }

    private boolean canStage(long e, int child, long generation) {
        return phase == Phase.STAGING && e == episode && child == size
                && child < old.length && generation > old[child];
    }

    synchronized boolean stage(long e, int child, long generation) {
        if (boundOwner != null || !canStage(e, child, generation)) return false;
        staged[size++] = generation;
        return true;
    }

    /** Bind one ledger to one runtime; reject mixing bound and unbound staging. */
    synchronized Member stageMember(Object owner, long e, int child, long generation) {
        Objects.requireNonNull(owner, "owner");
        if ((boundOwner == null ? size != 0 : boundOwner != owner)
                || !canStage(e, child, generation)) return null;
        Member member = new Member(this, child, generation);
        boundOwner = owner;
        staged[size++] = generation;
        return member;
    }

    synchronized boolean initialized(long e, int child, long generation) {
        if (phase != Phase.STAGING || e != episode || child < 0 || child >= size
                || staged[child] != generation || ready[child]) return false;
        ready[child] = true;
        readyCount++;
        return true;
    }

    private synchronized boolean beginForceFence(int child, long generation) {
        if (phase != Phase.STAGING || child < 0 || child >= size
                || staged[child] != generation || forceHeld[child]) return false;
        forceHeld[child] = true;
        forceHolds++;
        return true;
    }

    private void endForceFence(int child, long generation) {
        Consumer<Boolean> notify = null;
        synchronized (this) {
            if (child < 0 || child >= size || staged[child] != generation
                    || !forceHeld[child]) return;
            forceHeld[child] = false;
            forceHolds--;
            if (forceHolds == 0 && pendingCommit != null && phase == Phase.STAGING) {
                phase = Phase.ACTIVE;
                notify = pendingCommit;
                pendingCommit = null;
            }
        }
        if (notify != null) notify.accept(true);
    }

    private boolean readyToCommit(long e) {
        return phase == Phase.STAGING && e == episode && size == old.length
                && readyCount == size;
    }

    synchronized boolean commit(long e) {
        if (!readyToCommit(e) || forceHolds != 0 || pendingCommit != null) return false;
        phase = Phase.ACTIVE;
        return true;
    }

    /** One runtime-owned, nonblocking commit request after full readiness.
     * The callback may only settle a dependent runtime Future; it must not
     * acquire runtime locks, invoke guest/host user code, or throw.
     * It runs outside the ledger monitor, but may hold an outer runtime lock.
     */
    boolean requestCommit(long e, Consumer<Boolean> completion) {
        Objects.requireNonNull(completion, "completion");
        synchronized (this) {
            if (!readyToCommit(e) || pendingCommit != null) return false;
            if (forceHolds != 0) {
                pendingCommit = completion;
                return true;
            }
            phase = Phase.ACTIVE;
        }
        completion.accept(true);
        return true;
    }

    boolean abort(long e) {
        Consumer<Boolean> notify;
        synchronized (this) {
            if (phase != Phase.STAGING || e != episode) return false;
            phase = size == 0 ? Phase.ESCALATED : Phase.ROLLING_BACK;
            notify = pendingCommit;
            pendingCommit = null;
        }
        if (notify != null) notify.accept(false);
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
        if (forceHeld[child]) {
            forceHeld[child] = false;
            forceHolds--;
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
