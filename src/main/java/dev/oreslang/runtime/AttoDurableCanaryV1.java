package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Moved;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.NodeStats;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Status;
import dev.oreslang.runtime.deploy.AttoCanaryControlV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * Rolls a new version out over the shards of an {@link AttoDurableKeyedActorsV1},
 * step by step, and takes it back if it fails. It is the durable counterpart of
 * the canary of {@link AttoActorCohortV1} and decides by the same shared rule
 * ({@code stdlib/core/canary_control.atto}).
 *
 * <p>A step moves more shards to the nodes with the new version. The next one
 * starts once these nodes have saved enough messages. The rollout fails if too
 * many keys stop on them, if the host's health check says no too often, or if a
 * step takes too long: no messages are not proof of health.</p>
 *
 * <p><b>Going back.</b> Every shard returns to the node it came from, without
 * waiting for messages that are running on the new version: those run again on
 * the old one. Then the keys that stopped on the new version are tried again.
 * What the new version saved stays, converted by the migration blocks.</p>
 *
 * <p><b>At the end</b> of a rollout that passed, the keys that had stopped on the
 * old version are tried again. Until then they wait, so that they do not count
 * against the new one.</p>
 *
 * <p>It has no thread and no clock: it acts only in {@link #tick}, which the
 * host's control loop calls with its own time. It is not stored. A host that
 * restarts makes a new table, which starts on the old version again.</p>
 */
public final class AttoDurableCanaryV1 {
    /**
     * @param stepsBps    shares of the shards, in hundredths of a percent, increasing, the last 10000
     * @param minSaved    messages the new version must save in a step before the next one, at least 1
     * @param maxTicks    time a step may take, in the units of {@link #tick}, at least 1
     * @param maxFailures failures tolerated over the whole rollout
     * @param healthy     asked once per tick; false, or an exception, is a failure. May be null.
     * @param held        after each step, wait for {@link #release}. A step that is not released in time is taken back.
     */
    public record Policy(List<Integer> stepsBps, long minSaved, long maxTicks, long maxFailures, BooleanSupplier healthy, boolean held) {
        public Policy {
            stepsBps = List.copyOf(stepsBps);
            int previous = 0;
            for (int bps : stepsBps) {
                if (!AttoCanaryControlV1.stepValid(previous, bps)) throw new IllegalArgumentException("steps " + stepsBps);
                previous = bps;
            }
            if (previous != AttoDeployRouteV1.BUCKETS) throw new IllegalArgumentException("the last step must be 10000");
            if (minSaved < 1 || maxTicks < 1 || maxFailures < 0) throw new IllegalArgumentException("limits");
        }

        public Policy(List<Integer> stepsBps, long minSaved, long maxTicks, long maxFailures, BooleanSupplier healthy) {
            this(stepsBps, minSaved, maxTicks, maxFailures, healthy, false);
        }
    }

    public enum Phase { RUNNING, PROMOTED, ROLLING_BACK, ROLLED_BACK }

    /**
     * @param shards   shards that this rollout has moved to the new version
     * @param saved    messages the new version saved in this step
     * @param failures over the whole rollout
     * @param reason   why it went back, else empty
     * @param waiting  held, and its step has passed
     */
    public record Report(Phase phase, int step, int shards, long saved, long failures, String reason, boolean waiting) { }

    private final AttoDurableKeyedActorsV1 table;
    private final List<String> candidates;
    private final Policy policy;
    private final long savedBefore, stoppedBefore;
    private record Origin(String node, CompletableFuture<Moved> move) { }

    /** Shards that were sent to the new version. */
    private final Map<Integer, Origin> moved = new LinkedHashMap<>();
    private CompletableFuture<?> back;
    private Phase phase = Phase.RUNNING;
    private int step;
    private long stepStart, lastTick, savedAtStep, unhealthy;
    private String reason = "";
    private boolean waiting, released;

    /**
     * Starts with the first step.
     *
     * @param candidates nodes that run the new version
     * @param now        the host's time, in any unit
     */
    public AttoDurableCanaryV1(AttoDurableKeyedActorsV1 table, List<String> candidates, Policy policy, long now) {
        this.table = Objects.requireNonNull(table, "table");
        this.candidates = List.copyOf(candidates);
        this.policy = Objects.requireNonNull(policy, "policy");
        if (this.candidates.isEmpty()) throw new IllegalArgumentException("no node runs the new version");
        for (int shard = 0; shard < table.shardCount(); shard++)
            if (this.candidates.contains(table.placement(shard).owner()))
                throw new IllegalArgumentException("shard " + shard + " already runs the new version");
        NodeStats before = stats();
        savedBefore = savedAtStep = before.saved();
        stoppedBefore = before.stopped();
        stepStart = lastTick = now;
        moveTo(policy.stepsBps().get(0));
    }

    private NodeStats stats() {
        long saved = 0, stopped = 0, converted = 0;
        for (String node : candidates) {
            NodeStats s = table.stats(node);
            saved += s.saved();
            stopped += s.stopped();
            converted += s.converted();
        }
        return new NodeStats(saved, stopped, converted);
    }

    private void moveTo(int bps) {
        int count = table.shardCount();
        // At least one shard, and every shard at 10000.
        int target = Math.toIntExact(((long) count * bps + AttoDeployRouteV1.BUCKETS - 1) / AttoDeployRouteV1.BUCKETS);
        for (int shard = 0; shard < count && moved.size() < target; shard++) {
            if (moved.containsKey(shard)) continue;
            var from = table.placement(shard);
            moved.put(shard, new Origin(from.owner(),
                    table.move(shard, candidates.get(moved.size() % candidates.size()), from.epoch())));
        }
    }

    /** @param now the host's time; a time before the previous one is ignored */
    public synchronized Report tick(long now) {
        if (phase == Phase.ROLLING_BACK && back.isDone()) {
            if (back.isCompletedExceptionally()) startBack(); // storage failed: try again
            else phase = Phase.ROLLED_BACK;
        }
        if (phase != Phase.RUNNING || now < lastTick) return report();
        lastTick = now;
        if (!healthy()) unhealthy++;
        boolean adopted = true;
        for (Origin origin : moved.values()) {
            CompletableFuture<Moved> move = origin.move();
            adopted &= move.isDone();
            if (move.isDone() && (move.isCompletedExceptionally() || move.join().status() != Status.OK))
                return goBack("a shard could not be moved");
        }
        long saved = adopted ? stats().saved() - savedAtStep : 0;
        int action = AttoCanaryControlV1.decide(moved.size(), failures(), policy.maxFailures(), saved, policy.minSaved(),
                now - stepStart, policy.maxTicks());
        if (policy.held()) {
            waiting = adopted && action == AttoCanaryControlV1.ADVANCE;
            action = AttoCanaryControlV1.heldDecide(action, released, now - stepStart, policy.maxTicks());
        }
        switch (action) {
            case AttoCanaryControlV1.HOLD: break;
            case AttoCanaryControlV1.ADVANCE:
                if (step + 1 == policy.stepsBps().size()) {
                    phase = Phase.PROMOTED;
                    // The new version may have the cure for what stopped on the old one.
                    moved.values().stream().map(Origin::node).distinct().filter(table.nodes()::contains).forEach(table::retryStopped);
                    break;
                }
                step++;
                waiting = released = false;
                stepStart = now;
                savedAtStep = stats().saved();
                moveTo(policy.stepsBps().get(step));
                break;
            default:
                return goBack(failures() > policy.maxFailures() ? failures() + " failures" : "step " + step + " took too long");
        }
        return report();
    }

    /** Let a held rollout go on at the next tick. False if its step has not passed yet. */
    public synchronized boolean release() {
        return phase == Phase.RUNNING && waiting && (released = true);
    }

    private long failures() { return stats().stopped() - stoppedBefore + unhealthy; }

    private boolean healthy() {
        try {
            return policy.healthy() == null || policy.healthy().getAsBoolean();
        } catch (RuntimeException unknown) {
            return false; // no answer is not health
        }
    }

    /** Take the new version back now, for example because an operator says so. Does nothing once it has ended. */
    public synchronized Report cancel() {
        return phase == Phase.RUNNING ? goBack("cancelled") : report();
    }

    private Report goBack(String why) {
        reason = why;
        phase = Phase.ROLLING_BACK;
        startBack();
        return report();
    }

    private void startBack() {
        List<CompletableFuture<Void>> returns = new ArrayList<>();
        moved.forEach((shard, origin) -> returns.add(takeBack(shard, origin)));
        back = CompletableFuture.allOf(returns.toArray(CompletableFuture[]::new)).thenCompose(done -> {
            List<CompletableFuture<Integer>> retries = new ArrayList<>();
            for (String node : candidates) retries.add(table.retryStopped(node));
            return CompletableFuture.allOf(retries.toArray(CompletableFuture[]::new));
        });
    }

    private CompletableFuture<Void> takeBack(int shard, Origin origin) {
        // First this, then the owner: the other way round, a move that finishes in between would go unseen.
        boolean ended = origin.move().isDone();
        var at = table.placement(shard);
        // The host may have moved it elsewhere, or the move may never have happened.
        if (!candidates.contains(at.owner()) && ended) return CompletableFuture.completedFuture(null);
        // If the move still waits, this ends it. If it finishes first, the epoch is stale and this looks again.
        return table.takeOver(shard, origin.node(), at.epoch()).thenCompose(result ->
                result.status() == Status.STALE_EPOCH ? takeBack(shard, origin) : CompletableFuture.completedFuture(null));
    }

    private Report report() {
        return new Report(phase, step, phase == Phase.ROLLED_BACK ? 0 : moved.size(),
                stats().saved() - savedAtStep, failures(), reason, phase == Phase.RUNNING && waiting);
    }

    /** Messages the new version has saved since the rollout began. */
    public long savedInTotal() { return stats().saved() - savedBefore; }
}
