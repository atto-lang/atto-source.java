package dev.oreslang.runtime;

import java.util.Objects;

/**
 * Deterministic bounded restart-intensity circuit for one supervisor.
 *
 * <p>This class decides restart <em>admission</em> and enforces the ordering
 * proof around it; it does not create actors, sleep, schedule timers or invoke
 * guest code. The caller must first observe a generation-fenced terminal
 * CONTROL notice, ask this circuit for a plan, quiesce selected old generations
 * in reverse declaration order, wait the returned delay without blocking a
 * carrier, then publish replacements in declaration order.</p>
 *
 * <p>Restart budget is charged per replacement child, not merely per failure
 * episode. Restart history uses a fixed primitive ring buffer, so restart storms
 * do not allocate boxed timestamps on the hot failure path.</p>
 */
final class ActorSupervisorRestartCircuit {
    enum Strategy { ONE_FOR_ONE, ONE_FOR_ALL, REST_FOR_ONE }
    enum RestartPolicy { PERMANENT, TRANSIENT, TEMPORARY }
    enum ExitClass { NORMAL, SHUTDOWN, ABNORMAL }
    enum DecisionKind { RESTART, NO_RESTART, STALE, ESCALATE }

    record Config(
            int childCount,
            int maxRestarts,
            long windowNanos,
            long baseBackoffNanos,
            long maxBackoffNanos,
            long stableResetNanos) {
        Config {
            if (childCount < 1 || childCount > 4096) {
                throw new IllegalArgumentException("childCount must be 1..4096");
            }
            if (maxRestarts < 0 || maxRestarts > 4096) {
                throw new IllegalArgumentException("maxRestarts must be 0..4096");
            }
            if (windowNanos <= 0) {
                throw new IllegalArgumentException("windowNanos must be positive");
            }
            if (baseBackoffNanos < 0 || maxBackoffNanos < baseBackoffNanos) {
                throw new IllegalArgumentException("invalid restart backoff bounds");
            }
            if (stableResetNanos < 0) {
                throw new IllegalArgumentException("stableResetNanos cannot be negative");
            }
        }
    }

    record RestartPlan(
            DecisionKind kind,
            int firstChild,
            int endExclusive,
            int attempt,
            int chargedRestarts,
            long delayNanos,
            long decisionSequence,
            String reason) {
        RestartPlan {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(reason, "reason");
            if (firstChild < 0 || endExclusive < firstChild) {
                throw new IllegalArgumentException("invalid restart span");
            }
            if (attempt < 0 || chargedRestarts < 0 || delayNanos < 0
                    || decisionSequence <= 0) {
                throw new IllegalArgumentException("invalid restart decision metadata");
            }
            if (kind != DecisionKind.RESTART
                    && (attempt != 0 || chargedRestarts != 0 || delayNanos != 0)) {
                throw new IllegalArgumentException(
                        "non-restart decisions cannot carry restart work");
            }
        }

        int width() {
            return endExclusive - firstChild;
        }
    }

    record Snapshot(
            int restartsInWindow,
            int pendingReplacements,
            int quiescedPendingReplacements,
            long acceptedReplacementRestarts,
            long escalations,
            long overlappingEpisodeEscalations,
            long staleNotices,
            long staleQuiescenceAcks,
            long noRestartDecisions,
            long clockRegressions,
            long nextDecisionSequence) { }

    private final Config config;
    private final long[] generation;
    private final long[] startedAtNanos;
    private final int[] consecutiveAttempts;
    private final boolean[] live;

    /**
     * Selected generations are logically fenced immediately. Early terminal
     * notices require explicit physical quiescence for every selected member;
     * the legacy entry point requires an already-quiesced anchor.
     */
    private final boolean[] restartPending;
    private final boolean[] restartQuiesced;
    private final long[] restartEpisode;
    // Store elapsed-time origin and duration, never a signed absolute
    // deadline: nanoTime can wrap while the episode is pending.
    private final long[] restartDecidedAtNanos;
    private final long[] restartDelayNanos;

    /** Fixed-capacity primitive ring: no Long boxing during a restart storm. */
    private final long[] restartTimes;
    private int restartHead;
    private int restartSize;

    // Escalation transfers authority to the parent/root. This circuit must
    // never resume admission merely because time passes or a child retries.
    private boolean escalated;
    private boolean hasNowNanos;
    private long lastNowNanos;
    private long clockElapsedNanos;
    private long nextDecisionSequence = 1L;
    private long acceptedReplacementRestarts;
    private long escalations;
    private long overlappingEpisodeEscalations;
    private long staleNotices;
    private long staleQuiescenceAcks;
    private long noRestartDecisions;
    private long clockRegressions;

    ActorSupervisorRestartCircuit(Config config) {
        this.config = Objects.requireNonNull(config, "config");
        this.generation = new long[config.childCount()];
        this.startedAtNanos = new long[config.childCount()];
        this.consecutiveAttempts = new int[config.childCount()];
        this.live = new boolean[config.childCount()];
        this.restartPending = new boolean[config.childCount()];
        this.restartQuiesced = new boolean[config.childCount()];
        this.restartEpisode = new long[config.childCount()];
        this.restartDecidedAtNanos = new long[config.childCount()];
        this.restartDelayNanos = new long[config.childCount()];
        this.restartTimes = new long[config.maxRestarts()];
    }

    synchronized void admitGeneration(
            int childIndex,
            long actorGeneration,
            long nowNanos) {
        requireChild(childIndex);
        requireMonotonicTime(nowNanos);
        if (escalated) {
            throw new IllegalStateException("supervisor restart circuit escalated; parent recovery required");
        }
        if (actorGeneration <= 0) {
            throw new IllegalArgumentException("actor generation must be positive");
        }
        if (live[childIndex]) {
            throw new IllegalStateException("child already has a live generation");
        }
        if (actorGeneration <= generation[childIndex]) {
            throw new IllegalStateException("replacement generation must increase");
        }

        if (restartPending[childIndex]) {
            if (!restartQuiesced[childIndex]) {
                throw new IllegalStateException(
                        "replacement cannot start before old generation physically quiesces");
            }
            long elapsed = nonNegativeElapsed(nowNanos, restartDecidedAtNanos[childIndex]);
            if (elapsed < restartDelayNanos[childIndex]) {
                throw new IllegalStateException(
                        "replacement cannot start before its admitted restart backoff elapses");
            }
            long episode = restartEpisode[childIndex];
            // Reverse-order retirement must finish for the ENTIRE episode
            // before any replacement starts, including a failed first child
            // whose terminal CONTROL already proves its own quiescence.
            for (int i = 0; i < config.childCount(); ++i) {
                if (restartPending[i] && restartEpisode[i] == episode
                        && !restartQuiesced[i]) {
                    throw new IllegalStateException(
                            "all selected old generations must physically quiesce before replacement");
                }
            }
            for (int i = 0; i < childIndex; ++i) {
                if (restartPending[i] && restartEpisode[i] == episode) {
                    throw new IllegalStateException(
                            "replacement generations must start in declaration order");
                }
            }
        }

        long admittedEpisode = restartEpisode[childIndex];
        generation[childIndex] = actorGeneration;
        startedAtNanos[childIndex] = nowNanos;
        live[childIndex] = true;
        clearRestartState(childIndex);
        if (admittedEpisode != 0) {
            boolean incomplete = false;
            for (int i = 0; i < config.childCount(); ++i) {
                if (restartPending[i] && restartEpisode[i] == admittedEpisode) {
                    incomplete = true;
                    break;
                }
            }
            if (incomplete) {
                // A live replacement remains part of its original episode
                // until the final selected child has been admitted.
                restartEpisode[childIndex] = admittedEpisode;
            } else {
                for (int i = 0; i < config.childCount(); ++i) {
                    if (restartEpisode[i] == admittedEpisode) {
                        restartEpisode[i] = 0L;
                    }
                }
            }
        }
    }

    /**
     * Atomically commit the logical generations of one fully retired episode.
     * Runtime publication must separately reserve dormant actors, authenticate
     * the roster and publish/rollback the actual actor registry transaction.
     * This method does not create actors or grant a physical resource receipt.
     *
     * The supplied roster is the entire original episode in declaration order;
     * a partially admitted episode cannot be converted into a batch commit.
     * Validation of every slot precedes all generation/episode mutations.
     * Monotonic clock observation may advance even on denied admission,
     * just as for the single-slot admission API.
     */
    synchronized void admitCohortGenerations(long decisionSequence, int firstChild,
            long[] replacements, long nowNanos) {
        Objects.requireNonNull(replacements, "replacements");
        if (decisionSequence <= 0 || firstChild < 0 || firstChild >= config.childCount()
                || replacements.length == 0
                || replacements.length > config.childCount() - firstChild) {
            throw new IllegalArgumentException("invalid cohort activation span");
        }
        // Copy before validation so a caller cannot change validated values
        // before they are installed. No guest callbacks occur under this lock.
        long[] admitted = replacements.clone();
        requireMonotonicTime(nowNanos);
        if (escalated) throw new IllegalStateException("restart circuit escalated");
        int end = firstChild + admitted.length;
        for (int i = 0; i < config.childCount(); ++i) {
            boolean selected = i >= firstChild && i < end;
            if ((restartEpisode[i] == decisionSequence) != selected) {
                throw new IllegalStateException("activation does not cover exact episode");
            }
            if (!selected) continue;
            if (live[i] || !restartPending[i] || !restartQuiesced[i]) {
                throw new IllegalStateException("episode not entirely retired and pending");
            }
            if (admitted[i - firstChild] <= generation[i]) {
                throw new IllegalStateException("replacement generation must increase");
            }
            if (nonNegativeElapsed(nowNanos, restartDecidedAtNanos[i])
                    < restartDelayNanos[i]) {
                throw new IllegalStateException("cohort restart backoff not elapsed");
            }
        }
        // No fallible work after this boundary: publish all logical slots
        // under one monitor and clear the entire episode. Other synchronized
        // circuit operations can observe either the old or the new roster.
        for (int i = firstChild; i < end; ++i) {
            generation[i] = admitted[i - firstChild];
            startedAtNanos[i] = nowNanos;
            live[i] = true;
            clearRestartState(i);
        }
    }

    /**
     * Record physical finalization of one selected old sibling. A duplicate or
     * stale generation returns false; an out-of-order quiescence proof is a
     * runtime orchestration bug and fails closed.
     */
    synchronized boolean acknowledgeQuiesced(
            int childIndex,
            long actorGeneration,
            long nowNanos) {
        requireChild(childIndex);
        requireMonotonicTime(nowNanos);

        if (!restartPending[childIndex]
                || generation[childIndex] != actorGeneration
                || restartQuiesced[childIndex]) {
            staleQuiescenceAcks = saturatingIncrement(staleQuiescenceAcks);
            return false;
        }

        long episode = restartEpisode[childIndex];
        for (int i = childIndex + 1; i < config.childCount(); ++i) {
            if (restartPending[i]
                    && restartEpisode[i] == episode
                    && !restartQuiesced[i]) {
                throw new IllegalStateException(
                        "selected old generations must quiesce in reverse declaration order");
            }
        }

        restartQuiesced[childIndex] = true;
        return true;
    }

    synchronized RestartPlan onExit(
            int childIndex,
            long actorGeneration,
            RestartPolicy policy,
            ExitClass exitClass,
            Strategy strategy,
            long nowNanos) {
        return decideExit(childIndex, actorGeneration, policy, exitClass, strategy, nowNanos, true);
    }

    /** Early terminal notice is not a physical release receipt. The trusted
     * coordinator must subsequently acknowledge EVERY selected generation,
     * including the triggering child, in reverse declaration order. */
    synchronized RestartPlan onExitAwaitingQuiescence(
            int childIndex, long actorGeneration, RestartPolicy policy,
            ExitClass exitClass, Strategy strategy, long nowNanos) {
        return decideExit(childIndex, actorGeneration, policy, exitClass, strategy, nowNanos, false);
    }

    private RestartPlan decideExit(
            int childIndex, long actorGeneration, RestartPolicy policy,
            ExitClass exitClass, Strategy strategy, long nowNanos,
            boolean anchorAlreadyQuiesced) {
        requireChild(childIndex);
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(exitClass, "exitClass");
        Objects.requireNonNull(strategy, "strategy");
        requireMonotonicTime(nowNanos);
        long decisionSequence = nextDecisionSequence();

        if (!live[childIndex] || generation[childIndex] != actorGeneration) {
            staleNotices = saturatingIncrement(staleNotices);
            return new RestartPlan(
                    DecisionKind.STALE,
                    childIndex,
                    childIndex,
                    0,
                    0,
                    0,
                    decisionSequence,
                    "stale-or-already-planned-generation");
        }

        // Legacy onExit requires physical finalization before invocation.
        // Early terminal notices use onExitAwaitingQuiescence instead.
        live[childIndex] = false;

        if (escalated) {
            escalations = saturatingIncrement(escalations);
            return new RestartPlan(
                    DecisionKind.ESCALATE, childIndex, childIndex,
                    0, 0, 0, decisionSequence, "supervisor-already-escalated");
        }

        if (restartEpisode[childIndex] != 0) {
            // A replacement failed before its group completed. Even a
            // non-restart exit cannot silently complete that episode.
            escalated = true;
            escalations = saturatingIncrement(escalations);
            overlappingEpisodeEscalations =
                    saturatingIncrement(overlappingEpisodeEscalations);
            return new RestartPlan(
                    DecisionKind.ESCALATE, childIndex, childIndex,
                    0, 0, 0, decisionSequence, "overlapping-restart-episode");
        }

        if (!shouldRestart(policy, exitClass)) {
            noRestartDecisions = saturatingIncrement(noRestartDecisions);
            consecutiveAttempts[childIndex] = 0;
            clearRestartState(childIndex);
            return new RestartPlan(
                    DecisionKind.NO_RESTART,
                    childIndex,
                    childIndex,
                    0,
                    0,
                    0,
                    decisionSequence,
                    "restart-policy-declined");
        }

        int first = switch (strategy) {
            case ONE_FOR_ONE -> childIndex;
            case ONE_FOR_ALL -> 0;
            case REST_FOR_ONE -> childIndex;
        };
        int end = switch (strategy) {
            case ONE_FOR_ONE -> childIndex + 1;
            case ONE_FOR_ALL, REST_FOR_ONE -> config.childCount();
        };
        int width = end - first;

        // Never overwrite an already admitted restart episode. This can occur
        // when REST_FOR_ONE has younger replacements pending and an older live
        // child fails before that episode completes. Coalescing would require a
        // new budget/order proof; fail closed by escalating instead.
        for (int i = first; i < end; ++i) {
            if (restartEpisode[i] != 0) {
                escalated = true;
                escalations = saturatingIncrement(escalations);
                overlappingEpisodeEscalations =
                        saturatingIncrement(overlappingEpisodeEscalations);
                return new RestartPlan(
                        DecisionKind.ESCALATE,
                        first,
                        end,
                        0,
                        0,
                        0,
                        decisionSequence,
                        "overlapping-restart-episode");
            }
        }

        // The v1 planner has no authority to resurrect an inactive roster
        // slot or invent a physical-finalization receipt for it. Fail closed
        // before reserving any budget; a parent must reconcile the roster.
        for (int i = first; i < end; ++i) {
            if (i != childIndex && !live[i]) {
                escalated = true;
                escalations = saturatingIncrement(escalations);
                return new RestartPlan(DecisionKind.ESCALATE, first, end,
                        0, 0, 0, decisionSequence, "inactive-restart-member");
            }
            if (generation[i] == Long.MAX_VALUE) {
                escalated = true;
                escalations = saturatingIncrement(escalations);
                return new RestartPlan(DecisionKind.ESCALATE, first, end,
                        0, 0, 0, decisionSequence, "restart-generation-exhausted");
            }
        }

        pruneWindow(nowNanos);
        if (width > config.maxRestarts()
                || restartSize > config.maxRestarts() - width) {
            escalated = true;
            escalations = saturatingIncrement(escalations);
            return new RestartPlan(
                    DecisionKind.ESCALATE,
                    first,
                    end,
                    0,
                    0,
                    0,
                    decisionSequence,
                    "restart-intensity-exhausted");
        }

        long livedFor = nonNegativeElapsed(
                nowNanos, startedAtNanos[childIndex]);
        int attempt;
        if (config.stableResetNanos() > 0
                && livedFor >= config.stableResetNanos()) {
            attempt = 1;
        } else {
            attempt = incrementAttempt(consecutiveAttempts[childIndex]);
        }
        consecutiveAttempts[childIndex] = attempt;
        long delay = restartDelayNanos(childIndex, actorGeneration, attempt);

        // Fence the complete episode before returning the plan. Only the
        // legacy caller may assert that the anchor was already quiesced.
        for (int i = first; i < end; ++i) {
            live[i] = false;
            restartPending[i] = true;
            restartQuiesced[i] = i == childIndex && anchorAlreadyQuiesced;
            restartEpisode[i] = decisionSequence;
            restartDecidedAtNanos[i] = nowNanos;
            restartDelayNanos[i] = delay;
        }

        for (int i = 0; i < width; ++i) addRestartTime(nowNanos);
        acceptedReplacementRestarts =
                saturatingAdd(acceptedReplacementRestarts, width);

        return new RestartPlan(
                DecisionKind.RESTART,
                first,
                end,
                attempt,
                width,
                delay,
                decisionSequence,
                "restart-admitted");
    }

    synchronized boolean escalated() {
        return escalated;
    }

    synchronized boolean restartPending(int childIndex) {
        requireChild(childIndex);
        return restartPending[childIndex];
    }

    synchronized boolean restartQuiesced(int childIndex) {
        requireChild(childIndex);
        return restartQuiesced[childIndex];
    }

    synchronized long generation(int childIndex) {
        requireChild(childIndex);
        return generation[childIndex];
    }

    synchronized Snapshot snapshot(long nowNanos) {
        requireMonotonicTime(nowNanos);
        pruneWindow(nowNanos);
        int pending = 0;
        int quiesced = 0;
        for (int i = 0; i < config.childCount(); ++i) {
            if (restartPending[i]) {
                pending++;
                if (restartQuiesced[i]) quiesced++;
            }
        }
        return new Snapshot(
                restartSize,
                pending,
                quiesced,
                acceptedReplacementRestarts,
                escalations,
                overlappingEpisodeEscalations,
                staleNotices,
                staleQuiescenceAcks,
                noRestartDecisions,
                clockRegressions,
                nextDecisionSequence);
    }

    private boolean shouldRestart(RestartPolicy policy, ExitClass exitClass) {
        return switch (policy) {
            case PERMANENT -> true;
            case TRANSIENT -> exitClass == ExitClass.ABNORMAL;
            case TEMPORARY -> false;
        };
    }

    private long restartDelayNanos(
            int childIndex,
            long actorGeneration,
            int attempt) {
        if (config.baseBackoffNanos() == 0 || attempt <= 0) return 0;
        long delay = config.baseBackoffNanos();
        for (int i = 1; i < attempt; ++i) {
            if (delay >= config.maxBackoffNanos()) {
                return config.maxBackoffNanos();
            }
            if (delay > config.maxBackoffNanos() / 2) {
                delay = config.maxBackoffNanos();
                break;
            }
            delay *= 2;
        }
        delay = Math.min(delay, config.maxBackoffNanos());

        // Deterministic <=12.5% phase spread avoids synchronized supervisor
        // herds without sacrificing reproducibility or requiring entropy.
        long remaining = config.maxBackoffNanos() - delay;
        long spreadCap = Math.min(delay >>> 3, remaining);
        if (spreadCap <= 0) return delay;

        long mixed = mix64(
                actorGeneration
                        ^ (((long) childIndex) << 32)
                        ^ ((long) attempt * 0x9E3779B97F4A7C15L));
        long spread = Long.remainderUnsigned(mixed, spreadCap + 1L);
        return delay + spread;
    }

    private static long mix64(long value) {
        long z = value;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private void addRestartTime(long nowNanos) {
        if (restartTimes.length == 0 || restartSize >= restartTimes.length) {
            throw new IllegalStateException("restart intensity ring overflow");
        }
        int tail = (restartHead + restartSize) % restartTimes.length;
        restartTimes[tail] = nowNanos;
        restartSize++;
    }

    private void pruneWindow(long nowNanos) {
        /*
         * Compare elapsed age, never absolute signed timestamps. System.nanoTime
         * has an arbitrary signed origin and may cross Long.MAX_VALUE ->
         * Long.MIN_VALUE while the VM is alive. Signed cutoff comparisons would
         * retain stale restart entries across that boundary and can manufacture
         * a false restart-storm escalation.
         *
         * requireMonotonicTime() already establishes forward modulo-long time
         * for each observation. Exact-window entries still count; only ages
         * strictly greater than windowNanos expire.
         */
        while (restartSize != 0) {
            long age = nowNanos - restartTimes[restartHead];
            if (age < 0) {
                throw new IllegalStateException(
                        "restart history age exceeded the supported monotonic interval");
            }
            if (age <= config.windowNanos()) break;
            restartHead = (restartHead + 1) % restartTimes.length;
            restartSize--;
        }
        if (restartSize == 0) restartHead = 0;
    }

    private void requireMonotonicTime(long nowNanos) {
        // Preserve the parent's bounded cumulative elapsed-time contract while
        // keeping raw modulo-long timestamps for the v2 ring and backoff.
        if (hasNowNanos) {
            long delta = nowNanos - lastNowNanos;
            if (delta < 0) {
                clockRegressions = saturatingIncrement(clockRegressions);
                throw new IllegalArgumentException("supervisor monotonic clock regressed");
            }
            final long nextElapsed;
            try {
                nextElapsed = Math.addExact(clockElapsedNanos, delta);
            } catch (ArithmeticException exhausted) {
                // Do not publish the rejected raw sample or partial elapsed time.
                throw new IllegalStateException("supervisor elapsed-time sequence exhausted", exhausted);
            }
            clockElapsedNanos = nextElapsed;
        }
        hasNowNanos = true;
        lastNowNanos = nowNanos;
    }

    private long nextDecisionSequence() {
        long value = nextDecisionSequence;
        if (value <= 0) {
            throw new IllegalStateException("restart decision sequence exhausted");
        }
        nextDecisionSequence = value == Long.MAX_VALUE ? 0 : value + 1;
        return value;
    }

    private void clearRestartState(int childIndex) {
        restartPending[childIndex] = false;
        restartQuiesced[childIndex] = false;
        restartEpisode[childIndex] = 0L;
        restartDecidedAtNanos[childIndex] = 0L;
        restartDelayNanos[childIndex] = 0L;
    }

    private static int incrementAttempt(int previous) {
        if (previous == Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return previous + 1;
    }

    private static long nonNegativeElapsed(long now, long started) {
        long elapsed = now - started;
        if (elapsed < 0) {
            throw new IllegalStateException("child start time is in the future");
        }
        return elapsed;
    }

    private void requireChild(int childIndex) {
        if (childIndex < 0 || childIndex >= config.childCount()) {
            throw new IndexOutOfBoundsException("child index out of range");
        }
    }

    private static long saturatingIncrement(long value) {
        return value == Long.MAX_VALUE ? Long.MAX_VALUE : value + 1L;
    }

    private static long saturatingAdd(long value, long delta) {
        if (delta <= 0) return value;
        return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
    }
}
