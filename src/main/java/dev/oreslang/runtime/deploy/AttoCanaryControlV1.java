package dev.oreslang.runtime.deploy;

/**
 * Java host port of atto-common-source {@code stdlib/core/canary_control.atto}:
 * the decisions of the automatic canary controller. Pure; no clock, no thread.
 * {@code canary-vectors-v1.txt} is normative for {@link #decide}.
 */
public final class AttoCanaryControlV1 {
    private AttoCanaryControlV1() { }

    public static final int HOLD = 0;
    /** Next traffic step, or promote after the last one. */
    public static final int ADVANCE = 1;
    public static final int ROLLBACK = 2;

    /**
     * {@code canary_decide}. Failure beats success, enough evidence beats the
     * deadline, and a missed deadline rolls back: missing telemetry is never
     * read as health. Invalid input rolls back.
     *
     * @param members  members routed to the candidate at this step
     * @param failures candidate failures seen in the whole rollout
     * @param samples  turns the candidate image finished in this step
     * @param elapsed  ticks since the step began
     */
    public static int decide(long members, long failures, long maxFailures,
                             long samples, long minSamples, long elapsed, long maxElapsed) {
        if (members < 0 || failures < 0 || maxFailures < 0 || samples < 0
                || minSamples < 1 || elapsed < 0 || maxElapsed < 1 || failures > maxFailures) return ROLLBACK;
        if (members == 0 || samples >= minSamples) return ADVANCE;
        return elapsed >= maxElapsed ? ROLLBACK : HOLD;
    }

    /** {@code canary_held_decide}: a held canary advances only once it is released, and not after its deadline. */
    public static int heldDecide(int action, boolean released, long elapsed, long maxElapsed) {
        return action != ADVANCE || released ? action : elapsed >= maxElapsed ? ROLLBACK : HOLD;
    }

    /** {@code canary_step_valid}. Start with previous 0; the last step must also be 10000. */
    public static boolean stepValid(long previousBps, long nextBps) {
        return previousBps >= 0 && nextBps > previousBps && nextBps <= AttoDeployRouteV1.BUCKETS;
    }

    /** {@code canary_admits}: may a new message go to this member? */
    public static boolean admits(boolean onCandidate, boolean fenced, boolean stopped, boolean memberFailed) {
        return !stopped && (!onCandidate || (!fenced && !memberFailed));
    }
}
