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
     * What its compiler says that the code of the version in use is, or of the candidate: a SHA-256 that the same
     * source always gives. Null if it is not known. The version in use is never an old one that still has actors.
     */
    default String code(boolean candidate) { return null; }

    /** Whether {@link Change.Stage} may have a key argument and a drain policy here. */
    default boolean choosesAndDrains() { return false; }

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

    /** What happens to an actor whose old work takes too long. */
    enum Drain {
        /** What the process was started with. */
        DEFAULT,
        /** It stays on its version, and is tried again. */
        ROLL_BACK,
        /** Its old work is cancelled. */
        CANCEL
    }

    /**
     * @param draining          actors that finish old work before they change their version
     * @param receivesCancelled since the last stage
     * @param messagesLost      old messages that no version could read, since the last stage
     */
    record Drained(int draining, long receivesCancelled, long messagesLost) { }

    sealed interface Change {
        /**
         * @param keyArgument the start value, counted from 1, that chooses the actors of the candidate, or 0: each by itself
         * @param drain       for every move of this deploy, also back
         */
        record Stage(Object image, int keyArgument, Drain drain) implements Change {
            public Stage(Object image) { this(image, 0, Drain.DEFAULT); }

            /** Why a target whose actors have no such choice refuses this, or null. */
            public String unsupported(String actorType) {
                return keyArgument != 0 ? "actor " + actorType + " has no start arguments to choose by"
                        : drain != Drain.DEFAULT ? "actor " + actorType + " has its own way to finish old work" : null;
            }
        }
        /** @param bps the candidate's share of 10,000 */
        record SetTraffic(int bps) implements Change { }
        record Promote() implements Change { }
        record Abort() implements Change { }
        record StartCanary(CanaryPolicy policy) implements Change { }
        /** Let a held canary go on after its step. */
        record ContinueCanary() implements Change { }
        /** Always applies, so the expected epoch is not compared. */
        record CancelCanary() implements Change { }
        /**
         * All actors go back to the stable version and the state that they had before the upgrade, if none of
         * them loses more than {@code changes} later changes of its state. Otherwise nothing changes.
         */
        record Restore(long changes) implements Change {
            public static final String UNKNOWN = "these actors keep no state from before an upgrade";
        }
    }

    /**
     * @param status one of {@link AttoDeployRouteV1}
     * @param reason why it was refused, in one line for the operator, or null
     * @param restored how many actors got the state from before the upgrade
     * @param carried  how many had none left and went back with their present state; both only after {@link Change.Restore}
     */
    record Outcome(int status, int movedToCandidate, int movedToStable, String reason, int restored, int carried) {
        public Outcome(int status, int movedToCandidate, int movedToStable, String reason) { this(status, movedToCandidate, movedToStable, reason, 0, 0); }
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
     * @param keyArgument     of the candidate, see {@link Change.Stage}
     * @param drain           of the candidate
     * @param arguments       {@code customer:String,number:int}, {@code none}, or empty if it is not known
     * @param drained         null if this target does not count it
     */
    record State(long epoch, int candidateBps, Object stable, Object candidate, int stableMembers, int candidateMembers,
                 int stableUnhealthy, int candidateUnhealthy, Canary canary,
                 int keyArgument, Drain drain, String arguments, Drained drained) {
        public State(long epoch, int candidateBps, Object stable, Object candidate, int stableMembers, int candidateMembers,
                     int stableUnhealthy, int candidateUnhealthy, Canary canary) {
            this(epoch, candidateBps, stable, candidate, stableMembers, candidateMembers, stableUnhealthy, candidateUnhealthy, canary,
                    0, Drain.DEFAULT, "", null);
        }
    }
}
