package dev.oreslang.runtime.deploy;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BUSY;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INCOMPATIBLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INVALID_ARGUMENT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.NO_CANDIDATE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.RESOURCE_LIMIT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.ROLLBACK_UNAVAILABLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.STALE_EPOCH;

/**
 * Java host port of atto-common-source {@code stdlib/std/deployment.atto}
 * ({@code CohortRouting}): the stage / set_traffic / promote / abort decisions
 * and the restart routing rule. Decision logic only; no code loading or
 * scheduling.
 *
 * <p>A cohort has a stable image and at most one candidate (image 0 = none).
 * A member runs the candidate iff its {@link AttoDeployRouteV1#bucket bucket}
 * is below {@code candidate_bps}. Each accepted mutation advances the routing
 * epoch by exactly one, by compare-and-swap on the caller's expected epoch.</p>
 *
 * <p>Supervisor seam: a code swap keeps the incarnation; a restart creates a
 * new one, which must be spawned from {@link #restartImage(long)} -- the image
 * routed for the member's bucket now, never the image the host happened to
 * link. Check order in every method matches the shared module exactly, so the
 * same failure is reported first on every backend.</p>
 */
public final class AttoCohortRoutingV1 {
    private long stableImage;
    private long candidateImage;
    private long candidateBps;
    /** Candidate changes the state schema (stage_migrating). */
    private boolean candidateMigrates;
    /** ... and has a {@code downgrade to} block that leads back to the stable schema. */
    private boolean candidateReturns;
    private long epoch = 1;

    private AttoCohortRoutingV1(long stable) { this.stableImage = stable; }

    public static AttoCohortRoutingV1 open(long stable) { return new AttoCohortRoutingV1(stable); }

    public synchronized long routingEpoch() { return epoch; }
    public synchronized long trafficBps() { return candidateBps; }
    public synchronized long stable() { return stableImage; }
    public synchronized long candidate() { return candidateImage; }
    public synchronized boolean candidateMigrates() { return candidateMigrates; }
    public synchronized boolean candidateReturns() { return candidateReturns; }

    /** Image a member with this bucket runs right now. */
    public synchronized long memberImage(long bucket) {
        if (candidateImage != 0 && AttoDeployRouteV1.routesToCandidate(bucket, candidateBps)) return candidateImage;
        return stableImage;
    }

    /** Image a restarted incarnation for this bucket must be spawned from. */
    public long restartImage(long bucket) { return memberImage(bucket); }

    /** {@code compatible} is the caller's verified {@link AttoDeployRouteV1#codeAbiCompatible} result. */
    public synchronized int stage(long image, boolean compatible) {
        if (candidateImage != 0) return BUSY;
        if (image < 1 || image == stableImage || !compatible) return INCOMPATIBLE;
        candidateImage = image;
        candidateMigrates = false;
        candidateReturns = false;
        return OK;
    }

    /**
     * Stage a candidate whose state schema differs. {@code derivable} is the caller's verified
     * derived-migration result (same name+type carried, constant initializers for new fields,
     * nothing removed, renamed or retyped). Such a candidate is promote-all or
     * abort-before-routing: see {@link #setTraffic}.
     */
    public synchronized int stageMigrating(long image, boolean compatible, boolean derivable) {
        return stageMigrating(image, compatible, derivable, false);
    }

    /** As above; with {@code returns}, partial traffic and rollback are allowed as for a code-only change. */
    public synchronized int stageMigrating(long image, boolean compatible, boolean derivable, boolean returns) {
        if (candidateImage != 0) return BUSY;
        if (image < 1 || image == stableImage || !compatible || !derivable) return INCOMPATIBLE;
        candidateImage = image;
        candidateMigrates = true;
        candidateReturns = returns;
        return OK;
    }

    public synchronized int setTraffic(long bps, long expected) {
        if (!AttoDeployRouteV1.bpsValid(bps)) return INVALID_ARGUMENT;
        if (!AttoDeployRouteV1.epochAccepts(expected, epoch)) return STALE_EPOCH;
        if (bps > 0 && candidateImage == 0) return NO_CANDIDATE;
        long next = AttoDeployRouteV1.generationNext(epoch);
        if (next < 0) return RESOURCE_LIMIT;
        if (candidateMigrates && !candidateReturns && ((bps != 0 && bps != AttoDeployRouteV1.BUCKETS) || bps < candidateBps)) {
            return ROLLBACK_UNAVAILABLE;
        }
        candidateBps = bps;
        epoch = next;
        return OK;
    }

    /** All members run the stable image, also one whose candidate declares no way back: their hosts have the earlier states. */
    public synchronized int restore(long expected) {
        if (!AttoDeployRouteV1.epochAccepts(expected, epoch)) return STALE_EPOCH;
        long next = AttoDeployRouteV1.generationNext(epoch);
        if (next < 0) return RESOURCE_LIMIT;
        candidateBps = 0;
        epoch = next;
        return OK;
    }

    /** Full rollout only: the candidate becomes stable. */
    public synchronized int promote(long expected) {
        if (!AttoDeployRouteV1.epochAccepts(expected, epoch)) return STALE_EPOCH;
        if (candidateImage == 0) return NO_CANDIDATE;
        if (candidateBps != AttoDeployRouteV1.BUCKETS) return BUSY;
        long next = AttoDeployRouteV1.generationNext(epoch);
        if (next < 0) return RESOURCE_LIMIT;
        stableImage = candidateImage;
        candidateImage = 0;
        candidateMigrates = false;
        candidateReturns = false;
        candidateBps = 0;
        epoch = next;
        return OK;
    }

    /** Drop the candidate after traffic rollback (bps must already be 0). */
    public synchronized int abort(long expected) {
        if (!AttoDeployRouteV1.epochAccepts(expected, epoch)) return STALE_EPOCH;
        if (candidateImage == 0) return NO_CANDIDATE;
        if (candidateBps != 0) return BUSY;
        long next = AttoDeployRouteV1.generationNext(epoch);
        if (next < 0) return RESOURCE_LIMIT;
        candidateImage = 0;
        candidateMigrates = false;
        candidateReturns = false;
        epoch = next;
        return OK;
    }

    /** Test hook: start at a given epoch to exercise exhaustion (RESOURCE_LIMIT). */
    static AttoCohortRoutingV1 openAtEpoch(long stable, long epoch) {
        AttoCohortRoutingV1 c = new AttoCohortRoutingV1(stable);
        c.epoch = epoch;
        return c;
    }
}
