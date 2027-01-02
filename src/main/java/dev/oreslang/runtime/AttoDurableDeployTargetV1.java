package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Converted;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Moved;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Removed;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Status;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.UpgradeCheck;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Node;
import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoRestartDeployTargetV1;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Lets {@code atto-deploy} change the code of the saved actors of an
 * {@link AttoDurableKeyedActorsV1} while they run. Offer it with
 * {@link dev.oreslang.runtime.deploy.AttoDeployEndpointV1#add}.
 *
 * <p>The members are the table's shards, and traffic is a share of them: every
 * key of a shard runs the same version.</p>
 *
 * <p><b>Stage</b> reads what is stored. It refuses a version that would stop on
 * a saved state or a waiting message, or from which the actors could not come
 * back. <b>Traffic</b> moves shards once their running messages are saved, and
 * takes them back without waiting: what the new version was running runs again
 * on the old one. <b>Promote</b> needs every shard on the new version.
 * Then the keys that had stopped on the old one are tried again.</p>
 *
 * <p><b>Afterwards</b> the nodes of the version that lost leave the table and
 * are closed. If actors saved by it can only go on through its {@code downgrade
 * to} block, they are converted first, a few per tick.</p>
 *
 * <p><b>A restart</b> continues on the promoted version if the endpoint has a
 * store ({@link dev.oreslang.runtime.deploy.AttoDeployEndpointV1#keepPromoted}).
 * Offer this target before the table gets its first message. Otherwise, and for
 * a new build, the program's own version runs. That must be able to continue
 * what a promoted version saved, so build the promoted version into the next
 * program, or pass it to the table as {@code newer}. Actors that it cannot
 * continue stop, and what they saved stays.</p>
 *
 * <p><b>A crash</b> while a version is being tried leaves keys that it saved. With a
 * store the next process loads that version too, only to go on from it: it gets no
 * traffic, and its keys are converted back as after an abort.</p>
 *
 * <p>Only the thread that polls the endpoint may call this. {@code close} runs
 * there too. A polyglot context may only be closed by the thread that made it,
 * so a host whose nodes have contexts does both on one thread of its own.</p>
 */
public final class AttoDurableDeployTargetV1 implements AttoRestartDeployTargetV1 {
    private static final int CONVERT_PER_TICK = 8, RETRY_MILLISECONDS = 30_000;
    /** For all shards that one request moves, together. Most moves end within it. */
    private static final int WAIT_MILLISECONDS = 20;

    private static final class Version {
        /** Those that are not closed yet. */
        final List<Node> nodes;
        /** Those that are in the table. */
        final Set<Node> joined = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean left;

        Version(List<Node> nodes) { this.nodes = new ArrayList<>(nodes); }
        boolean has(String owner) { return joined.stream().anyMatch(node -> node.name().equals(owner)); }
        Node forShard(int shard) { return nodes.get(shard % nodes.size()); }
    }

    private record Step(boolean toCandidate, CompletableFuture<Moved> moved) { }

    private final AttoDurableKeyedActorsV1 table;
    private final BiFunction<Path, String, CompletableFuture<List<Node>>> load;
    private final Consumer<Node> close;
    private final Version own;
    private final AttoCohortRoutingV1 routing = AttoCohortRoutingV1.open(1);
    private long lastImage = 1;
    private Version promoted, candidate;

    private AttoDurableCanaryV1 canary;
    private AttoDurableCanaryV1.Report report;
    private CanaryPolicy policy;

    /** The last order to each shard. */
    private final Step[] steps;
    /** Shards are coming back from this version. The keys that stopped on it then get another chance. */
    private Version returnedFrom;

    private final Deque<Version> leaving = new ArrayDeque<>();
    private CompletableFuture<Removed> removal;
    private CompletableFuture<Converted> conversion;
    private boolean converting, convertedAll;
    private String convertedTo;
    private Long retryAt;
    private String problem;

    /**
     * @param nodes the table's nodes, all with one version
     * @param load  reads exactly the file with this SHA-256 and makes the nodes that run it, with
     *              names that the table does not use. It fails if the file cannot be used
     * @param close ends a node that the table has forgotten or never had
     */
    public AttoDurableDeployTargetV1(AttoDurableKeyedActorsV1 table, List<Node> nodes,
                                     BiFunction<Path, String, CompletableFuture<List<Node>>> load, Consumer<Node> close) {
        this.table = Objects.requireNonNull(table, "table");
        this.load = Objects.requireNonNull(load, "load");
        this.close = Objects.requireNonNull(close, "close");
        this.own = new Version(nodes);
        own.joined.addAll(nodes);
        if (nodes.isEmpty()) throw new IllegalArgumentException("no nodes");
        this.steps = new Step[table.shardCount()];
    }

    private Version stable() { return promoted != null ? promoted : own; }

    private boolean canaryRuns() {
        return report != null && (report.phase() == AttoDurableCanaryV1.Phase.RUNNING
                || report.phase() == AttoDurableCanaryV1.Phase.ROLLING_BACK);
    }

    /** The first shards are the candidate's: none at 0, all at 10,000, and at least one in between. */
    private int share(long bps) {
        return (int) ((table.shardCount() * bps + AttoDeployRouteV1.BUCKETS - 1) / AttoDeployRouteV1.BUCKETS);
    }

    private boolean inPlace(int shard, int share) {
        var at = table.placement(shard);
        return !at.moving() && (shard < share ? candidate : stable()).has(at.owner());
    }

    @Override public CompletableFuture<Object> load(Path path, String sha256) {
        return load.apply(path, sha256).thenApply(nodes -> {
            if (nodes.isEmpty()) throw new IllegalStateException("no node for the new version");
            return new Version(nodes);
        });
    }

    @Override public boolean retire(Object image) {
        Version version = (Version) image;
        leave(version); // one that was loaded but refused has not left yet
        return version.nodes.isEmpty();
    }

    @Override public State state() {
        int share = share(routing.trafficBps()), stableFaulty = 0, candidateFaulty = 0;
        for (int shard = 0; shard < steps.length; shard++) {
            if (inPlace(shard, share) && !table.hasStoppedKeys(shard)) continue;
            if (shard < share) candidateFaulty++; else stableFaulty++;
        }
        return new State(routing.routingEpoch(), (int) routing.trafficBps(), promoted, candidate,
                steps.length - share, share, stableFaulty, candidateFaulty,
                report == null ? null : new Canary(CanaryPhase.valueOf(report.phase().name()), report.step() + 1,
                        policy.stepsBps().size(), report.saved(), report.failures(), policy.held(), report.waiting()));
    }

    @Override public Outcome run(Change change, long expectedEpoch) {
        if (change instanceof Change.Restore) return Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, "saved actors keep no state from before an upgrade");
        if (change instanceof Change.CancelCanary) {
            if (!canaryRuns()) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
            follow(canary.cancel());
            return Outcome.of(AttoDeployRouteV1.OK);
        }
        if (change instanceof Change.ContinueCanary) {
            if (!canaryRuns()) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
            if (expectedEpoch != routing.routingEpoch()) return Outcome.of(AttoDeployRouteV1.STALE_EPOCH);
            return Outcome.of(canary.release() ? AttoDeployRouteV1.OK : AttoDeployRouteV1.BUSY);
        }
        if (change instanceof Change.StartCanary start && !start.policy().valid()) return Outcome.of(AttoDeployRouteV1.INVALID_ARGUMENT);
        if (canaryRuns()) return Outcome.refused(AttoDeployRouteV1.BUSY, "a canary is running");
        if (expectedEpoch != routing.routingEpoch()) return Outcome.of(AttoDeployRouteV1.STALE_EPOCH);
        return switch (change) {
            case Change.Stage stage -> stage((Version) stage.image());
            case Change.SetTraffic traffic -> route(traffic.bps());
            case Change.Promote ignored -> promote();
            case Change.Abort ignored -> abort();
            case Change.StartCanary start -> startCanary(start.policy());
            default -> Outcome.of(AttoDeployRouteV1.INVALID_ARGUMENT);
        };
    }

    private Outcome stage(Version version) {
        if (candidate != null) return Outcome.refused(AttoDeployRouteV1.BUSY, "another version is staged");
        try {
            UpgradeCheck check = table.check(version.nodes.getFirst().executor());
            for (var state : check.states()) if (state.problem() != null)
                return incompatible(state.actors() + " saved actors would stop: " + state.problem());
            for (var message : check.messages()) if (message.problem() != null)
                return incompatible(message.messages() + " waiting messages would stop their actors: " + message.type() + " " + message.problem());
            for (Node node : version.nodes) {
                table.addNode(node);
                version.joined.add(node);
            }
        } catch (IllegalArgumentException refused) {
            return incompatible(refused.getMessage());
        }
        int status = routing.stage(++lastImage, true);
        candidate = version;
        canary = null;
        report = null;
        policy = null;
        return Outcome.of(status);
    }

    /**
     * The promoted version was running every shard when the last process ended,
     * so what it saved does not have to fit the program's own version. Actors
     * may be left that neither can continue. Then the one that stops fewer runs.
     */
    @Override public Outcome begin(Object image) {
        Version version = (Version) image;
        long stops = stops(version);
        if (stops > 0 && stops > stops(own)) return incompatible(stops + " saved actors or waiting messages do not fit it");
        try {
            if (!table.startOn(version.nodes)) return Outcome.refused(AttoDeployRouteV1.BUSY, "the actors are in use already");
        } catch (IllegalArgumentException refused) {
            return incompatible(refused.getMessage());
        }
        version.joined.addAll(version.nodes);
        promoted = version;
        leave(own);
        return Outcome.of(AttoDeployRouteV1.OK);
    }

    /** What the actors save is in the table's store. */
    @Override public boolean stateOutlivesProcess() { return true; }

    /**
     * As after an abort: the stable version goes on with what this one saved, through its
     * {@code downgrade to} block if need be, and a few keys per tick are converted. Then the nodes leave.
     */
    @Override public Outcome takeBack(Object image) {
        Version version = (Version) image;
        try {
            table.takeBack(version.nodes);
        } catch (IllegalArgumentException refused) {
            return incompatible(refused.getMessage());
        }
        version.joined.addAll(version.nodes);
        leave(version);
        for (Node node : stable().joined) table.retryStopped(node.name()); // if the table is in use already
        return Outcome.of(AttoDeployRouteV1.OK);
    }

    private long stops(Version version) {
        UpgradeCheck check = table.check(version.nodes.getFirst().executor());
        return check.states().stream().filter(state -> state.problem() != null).mapToLong(state -> state.actors()).sum()
                + check.messages().stream().filter(message -> message.problem() != null).mapToLong(message -> message.messages()).sum();
    }

    private static Outcome incompatible(String reason) { return Outcome.refused(AttoDeployRouteV1.INCOMPATIBLE, reason); }

    private Outcome route(int bps) {
        int before = share(routing.trafficBps()), after = share(bps);
        int status = routing.setTraffic(bps, routing.routingEpoch());
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        moveShards();
        return new Outcome(status, Math.max(0, after - before), Math.max(0, before - after), null);
    }

    /** True once every shard is where the traffic wants it. */
    private boolean moveShards() {
        int share = share(routing.trafficBps());
        for (int shard = 0; shard < steps.length; shard++) {
            boolean toCandidate = shard < share;
            Step last = steps[shard];
            boolean underWay = last != null && !last.moved().isDone();
            // Only the way back overtakes: a move can wait for a message that never ends.
            if (underWay ? toCandidate || !last.toCandidate() : inPlace(shard, share)) continue;
            String to = (toCandidate ? candidate : stable()).forShard(shard).name();
            long epoch = table.placement(shard).epoch();
            steps[shard] = new Step(toCandidate, toCandidate ? table.move(shard, to, epoch) : table.takeOver(shard, to, epoch));
            if (!toCandidate && candidate != null) returnedFrom = candidate;
        }
        waitShortly();
        for (int shard = 0; shard < steps.length; shard++)
            if (steps[shard] != null && !steps[shard].moved().isDone() || !inPlace(shard, share)) return false;
        if (returnedFrom != null && share == 0) {
            for (Node node : returnedFrom.joined) table.retryStopped(node.name());
            returnedFrom = null;
        }
        return true;
    }

    /** So that a promote right after the last traffic step usually finds the shards moved. */
    private void waitShortly() {
        List<CompletableFuture<Moved>> open = new ArrayList<>();
        for (Step step : steps) if (step != null && !step.moved().isDone()) open.add(step.moved());
        if (open.isEmpty()) return;
        try {
            CompletableFuture.allOf(open.toArray(CompletableFuture[]::new)).get(WAIT_MILLISECONDS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException later) {
            // The next tick looks at every shard again.
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    private Outcome promote() {
        if (candidate != null && routing.trafficBps() == AttoDeployRouteV1.BUCKETS && !moveShards())
            return Outcome.refused(AttoDeployRouteV1.BUSY, "some shards are still busy with messages of the old version");
        int status = routing.promote(routing.routingEpoch());
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        // Not earlier: a message that no version can run would end a canary that is not at fault.
        for (Node node : stable().joined) table.retryStopped(node.name());
        leave(stable());
        promoted = candidate;
        candidate = null;
        return Outcome.of(status);
    }

    private Outcome abort() {
        int status = routing.abort(routing.routingEpoch());
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        leave(candidate); // its nodes go once every shard is back
        candidate = null;
        return Outcome.of(status);
    }

    // ---- Canary ----

    private Outcome startCanary(CanaryPolicy wanted) {
        if (candidate == null) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
        if (routing.trafficBps() != 0) return Outcome.refused(AttoDeployRouteV1.BUSY, "the staged version has traffic");
        if (!moveShards()) return Outcome.refused(AttoDeployRouteV1.BUSY, "shards are still moving");
        int first = wanted.stepsBps().getFirst();
        int status = routing.setTraffic(first, routing.routingEpoch());
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        policy = wanted;
        canary = new AttoDurableCanaryV1(table, candidate.nodes.stream().map(Node::name).toList(),
                new AttoDurableCanaryV1.Policy(wanted.stepsBps(), wanted.samples(), wanted.stepMilliseconds(), wanted.failures(), null, wanted.held()),
                System.nanoTime() / 1_000_000);
        report = null;
        follow(canary.tick(Long.MIN_VALUE)); // only asks: that time is before its start
        return new Outcome(status, share(first), 0, null);
    }

    /** Make the routing say what the canary did. */
    private void follow(AttoDurableCanaryV1.Report now) {
        int step = report == null ? 0 : report.step();
        report = now;
        switch (now.phase()) {
            case RUNNING -> {
                if (now.step() != step) routing.setTraffic(policy.stepsBps().get(now.step()), routing.routingEpoch());
            }
            case PROMOTED -> promote();
            case ROLLING_BACK -> {
                if (routing.trafficBps() != 0) routing.setTraffic(0, routing.routingEpoch());
            }
            case ROLLED_BACK -> {
                if (routing.trafficBps() != 0) routing.setTraffic(0, routing.routingEpoch());
                abort();
            }
        }
    }

    @Override public boolean tick(long milliseconds) {
        if (canaryRuns()) follow(canary.tick(milliseconds));
        boolean inOrder = canaryRuns() || moveShards();
        return canaryRuns() | !inOrder | (inOrder ? leaveNodes(milliseconds) : !leaving.isEmpty());
    }

    // ---- Versions that are over ----

    private void leave(Version version) {
        if (version.left) return;
        version.left = true;
        leaving.add(version);
        retryAt = null;
    }

    /** Why old code cannot leave at the moment, for the host's log, or null. It is tried again every 30 seconds. */
    public String problem() { return problem; }

    /** True while there are some. */
    private boolean leaveNodes(long now) {
        if (leaving.isEmpty()) return false;
        if (retryAt != null && now - retryAt < 0) return true;
        // Storage or the host's close may fail. That must not end the ticks.
        try {
            leaveStep(now);
        } catch (RuntimeException failure) {
            retryLater(now, String.valueOf(failure.getMessage()));
        }
        return !leaving.isEmpty();
    }

    private void leaveStep(long now) {
        if (conversion != null) {
            if (!conversion.isDone()) return;
            CompletableFuture<Converted> ended = conversion;
            conversion = null;
            convertedTo = ended.join().last();
            convertedAll = convertedTo == null;
            converting = !convertedAll;
        }
        Version version = leaving.getFirst();
        if (removal != null) {
            if (!removal.isDone()) return;
            CompletableFuture<Removed> ended = removal;
            removal = null;
            Removed removed = ended.join();
            if (removed.status() == Status.OK) {
                version.joined.remove(version.nodes.getFirst());
            } else if (removed.unconverted() != 0) {
                // Converted all, and some are left: they were busy or cannot be converted.
                if (convertedAll) {
                    retryLater(now, removed.reason());
                    return;
                }
                converting = true;
            }
        }
        if (converting) {
            // Converting needs all shards on one version. During a later rollout it waits.
            if (routing.trafficBps() == 0 && !canaryRuns()) conversion = table.convertIdle(convertedTo, CONVERT_PER_TICK);
            return;
        }
        while (!version.nodes.isEmpty() && !version.joined.contains(version.nodes.getFirst())) {
            close.accept(version.nodes.getFirst());
            version.nodes.removeFirst();
        }
        if (!version.nodes.isEmpty()) {
            removal = table.removeNode(version.nodes.getFirst().name());
            return;
        }
        leaving.removeFirst();
        convertedAll = false;
        problem = null;
    }

    private void retryLater(long now, String why) {
        retryAt = now + RETRY_MILLISECONDS;
        problem = why;
        converting = convertedAll = false;
        convertedTo = null;
        leaving.addLast(leaving.removeFirst()); // another one may be able to leave
    }
}
