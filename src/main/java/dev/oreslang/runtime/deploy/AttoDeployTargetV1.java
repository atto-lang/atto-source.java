package dev.oreslang.runtime.deploy;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Actors whose code {@link AttoDeployEndpointV1} can change. The endpoint owns
 * the socket, the protocol and the receipts, and keeps a request from running
 * twice. A target only knows its actors. Its methods are called by the thread
 * that polls the endpoint, and must return soon.
 */
public interface AttoDeployTargetV1 {
    /**
     * Load exactly the bytes with this lower-case hexadecimal SHA-256. The
     * result is the target's own handle: the endpoint only compares it and
     * passes it back. Any exception means that the file is unusable.
     */
    CompletableFuture<Object> load(Path path, String sha256);

    /**
     * Let go of an image that is neither stable nor the candidate.
     *
     * @return false while something still runs it; the endpoint asks again
     */
    boolean retire(Object image);

    State state();

    /**
     * Run one change, or refuse it without any effect. A change that needs
     * longer starts here and goes on in {@link #tick}.
     */
    Outcome run(Change change, long expectedEpoch);

    /**
     * Called after each request and then regularly for as long as it returns true.
     *
     * @param milliseconds {@link System#nanoTime} in milliseconds
     */
    boolean tick(long milliseconds);

    sealed interface Change {
        record Stage(Object image) implements Change { }
        /** @param bps the candidate's share of 10,000 */
        record SetTraffic(int bps) implements Change { }
        record Promote() implements Change { }
        record Abort() implements Change { }
        record StartCanary(CanaryPolicy policy) implements Change { }
        /** Let a held canary go on after its step. */
        record ContinueCanary() implements Change { }
        /** Always applies, so the expected epoch is not compared. */
        record CancelCanary() implements Change { }
    }

    /**
     * @param status one of {@link AttoDeployRouteV1}
     * @param reason why it was refused, in one line for the operator, or null
     */
    record Outcome(int status, int movedToCandidate, int movedToStable, String reason) {
        public static Outcome of(int status) { return new Outcome(status, 0, 0, null); }
        public static Outcome refused(int status, String reason) { return new Outcome(status, 0, 0, reason); }
    }

    /**
     * @param stepsBps the candidate's share in each step: rising, and 10,000 at the end
     * @param samples  good messages that the candidate must handle in each step
     * @param failures allowed in the whole canary
     * @param held     after each step, wait for {@link Change.ContinueCanary}
     */
    record CanaryPolicy(List<Integer> stepsBps, long samples, long stepMilliseconds, long failures, boolean held) {
        public static final int MAXIMUM_STEPS = 16;
        private static final long MAXIMUM_STEP = 366L * 24 * 3600 * 1000;

        public CanaryPolicy { stepsBps = List.copyOf(stepsBps); }

        public boolean valid() {
            int previous = 0;
            for (int bps : stepsBps) {
                if (!AttoCanaryControlV1.stepValid(previous, bps)) return false;
                previous = bps;
            }
            return stepsBps.size() <= MAXIMUM_STEPS && previous == AttoDeployRouteV1.BUCKETS && samples >= 1
                    && stepMilliseconds >= 1 && stepMilliseconds <= MAXIMUM_STEP && failures >= 0;
        }
    }

    enum CanaryPhase { RUNNING, ROLLING_BACK, PROMOTED, ROLLED_BACK, HALTED }

    /**
     * @param step    counted from 1
     * @param samples good messages in this step
     * @param waiting held, and its step has passed
     */
    record Canary(CanaryPhase phase, int step, int steps, long samples, long failures, boolean held, boolean waiting) { }

    /**
     * @param stable          the handle of the current image, or null for the version the program was built with
     * @param candidate       the handle of the staged image, or null
     * @param stableUnhealthy members that should run the stable version and do not, or that failed on it
     * @param canary          the last canary since the candidate was staged, or null
     */
    record State(long epoch, int candidateBps, Object stable, Object candidate, int stableMembers, int candidateMembers,
                 int stableUnhealthy, int candidateUnhealthy, Canary canary) { }
}
