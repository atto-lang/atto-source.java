package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCanaryControlV1;
import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployEndpointV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoRestartDeployTargetV1;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lets {@code atto-deploy} change the code of an HTTP worker pool while it
 * serves requests. Offer it with
 * {@link dev.oreslang.runtime.deploy.AttoDeployEndpointV1#add}.
 *
 * <p>The members are the pool's live workers. A listener gives its requests to
 * its workers in turn, so the candidate's share of the workers is its share of
 * the requests. Workers switch one at a time and keep their state.</p>
 *
 * <p>An image is a file made by {@code ActorImageCli}. A version that changes
 * the fields of the state and has no way back can only take all traffic or
 * none.</p>
 *
 * <p>In a canary a good sample is a request that the candidate answered below
 * 500. A failure is an answer from 500 on, a crash, or a worker that could not
 * be switched. A request whose client left counts as neither.</p>
 *
 * <p>If the endpoint keeps promoted versions, offer the pool before its first
 * request. Only the thread that polls the endpoint may call this, once it is
 * offered.</p>
 */
public final class AttoPoolDeployTargetV1 implements AttoRestartDeployTargetV1 {
    private static final int RETRY_MILLISECONDS = 1000;
    /** For all workers that one call switches, together. An idle worker switches at once. */
    private static final int WAIT_MILLISECONDS = 20;

    /** How long one worker of a running program may take to finish its requests before it is tried again. */
    static final Duration DRAIN = Duration.ofSeconds(5);

    /** Makes the version in a file ready to run, if the file has this SHA-256. */
    interface Loader { ActorImageV1.Loaded load(Path path, String sha256) throws IOException; }

    private final Loader loader;
    private final NativeHttp.Handler.PoolCode pool;
    private final Duration drainDeadline;
    private final AttoCohortRoutingV1 routing = AttoCohortRoutingV1.open(1);
    private long lastImage = 1;
    private ActorImageV1.Loaded promoted, candidate;

    private record Switch(NativeHttp.Handler.PoolPlan plan, OresFuture<ActorUpgrade.Result> result) { }
    private Switch current;
    /** Workers that did not switch, until the next try. */
    private final Set<Object> later = Collections.newSetFromMap(new IdentityHashMap<>());
    private long retryAt;
    private String problem;

    private volatile SharedCodeImageStore.CodeImage watched;
    private final AtomicLong good = new AtomicLong(), bad = new AtomicLong();

    private CanaryPolicy policy;
    private CanaryPhase phase;
    private int step;
    private long stepStart, goodBefore;
    private boolean waiting, released;

    /**
     * @param pool          a handler made with {@code pooled}. From now on only this target changes its code
     * @param drainDeadline how long one worker may take to finish its requests before it is tried again
     */
    public AttoPoolDeployTargetV1(NativeHttp http, NativeHttp.Handler pool, SharedCodeImageStore store, Duration drainDeadline) {
        this(pool, loader(http, store), drainDeadline);
    }

    private static Loader loader(NativeHttp http, SharedCodeImageStore store) {
        Objects.requireNonNull(http, "http");
        Objects.requireNonNull(store, "store");
        return (path, sha256) -> ActorImageV1.load(path, sha256, store, http);
    }

    AttoPoolDeployTargetV1(NativeHttp.Handler pool, Loader loader, Duration drainDeadline) {
        this.loader = Objects.requireNonNull(loader, "loader");
        this.drainDeadline = Objects.requireNonNull(drainDeadline, "drainDeadline");
        if (drainDeadline.isNegative() || drainDeadline.isZero()) throw new IllegalArgumentException("drain deadline must be positive");
        this.pool = pool.operate((image, well) -> {
            if (image == watched) (well ? good : bad).incrementAndGet();
        });
    }

    /** Names the target after its actor. A second pool of that actor gets a number. */
    static void offer(AttoDeployEndpointV1 endpoint, NativeHttp.Handler pool, AttoPoolDeployTargetV1 target) {
        String type = pool.actorType(), name = type.substring(type.lastIndexOf('.') + 1);
        for (int at = 1; at <= AttoDeployEndpointV1.MAXIMUM_TARGETS; at++) {
            if (endpoint.add(at == 1 ? name : name + "-" + at, type, target)) return;
        }
        System.err.println("actor control cannot offer another pool of " + type);
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    private boolean canaryRuns() { return phase == CanaryPhase.RUNNING || phase == CanaryPhase.ROLLING_BACK; }

    private NativeHttp.Handler.PoolPlan plan() {
        return pool.plan(candidate == null ? null : candidate.code(), (int) routing.trafficBps(), later);
    }

    @Override public CompletableFuture<Object> load(Path path, String sha256) {
        try {
            return CompletableFuture.completedFuture(loader.load(path, sha256));
        } catch (IOException | RuntimeException unusable) {
            return CompletableFuture.failedFuture(unusable);
        }
    }

    @Override public boolean retire(Object image) { return !pool.runs(((ActorImageV1.Loaded) image).code()); }

    @Override public State state() {
        var plan = plan();
        int stable = plan.workers() - plan.wanted();
        return new State(routing.routingEpoch(), (int) routing.trafficBps(), promoted, candidate, stable, plan.wanted(),
                Math.max(0, stable - plan.onStable()), Math.max(0, plan.wanted() - plan.onCandidate()),
                phase == null ? null : new Canary(phase, step + 1, policy.stepsBps().size(), samples(), bad.get(), policy.held(),
                        phase == CanaryPhase.RUNNING && waiting));
    }

    /** Why a worker does not switch at the moment, for the host's log, or null. */
    public String problem() { return problem; }

    @Override public Outcome run(Change change, long expectedEpoch) {
        if (change instanceof Change.Restore) return Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, Change.Restore.UNKNOWN);
        if (change instanceof Change.CancelCanary) {
            if (!canaryRuns()) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
            goBack();
            return Outcome.of(AttoDeployRouteV1.OK);
        }
        if (change instanceof Change.ContinueCanary) {
            if (!canaryRuns()) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
            if (expectedEpoch != routing.routingEpoch()) return Outcome.of(AttoDeployRouteV1.STALE_EPOCH);
            if (phase != CanaryPhase.RUNNING || !waiting) return Outcome.of(AttoDeployRouteV1.BUSY);
            released = true;
            return Outcome.of(AttoDeployRouteV1.OK);
        }
        if (change instanceof Change.StartCanary start && !start.policy().valid()) return Outcome.of(AttoDeployRouteV1.INVALID_ARGUMENT);
        if (canaryRuns()) return Outcome.refused(AttoDeployRouteV1.BUSY, "a canary is running");
        if (expectedEpoch != routing.routingEpoch()) return Outcome.of(AttoDeployRouteV1.STALE_EPOCH);
        return switch (change) {
            case Change.Stage stage -> stage((ActorImageV1.Loaded) stage.image());
            case Change.SetTraffic traffic -> route(traffic.bps());
            case Change.Promote ignored -> promote();
            case Change.Abort ignored -> abort();
            case Change.StartCanary start -> startCanary(start.policy());
            default -> Outcome.of(AttoDeployRouteV1.INVALID_ARGUMENT);
        };
    }

    private Outcome stage(ActorImageV1.Loaded image) {
        if (candidate != null) return Outcome.refused(AttoDeployRouteV1.BUSY, "another version is staged");
        String type = pool.actorType();
        if (!image.actorType().equals(type)) return incompatible("the image is for actor " + image.actorType());
        ActorRuntime.ActorCodeExecutor stable = pool.startsOn();
        if (image.code().codeImage() == stable.codeImage()) return incompatible("this version runs already");
        if (image.code().servesUnaryHttp(type) != pool.unary()) return incompatible("it handles requests in another way");
        ActorRuntime.SourceUpgradeIdentity from = stable.upgradeIdentity(type), to = image.code().upgradeIdentity(type);
        String mismatch = from.incompatibilityWith(to);
        if (mismatch != null) return incompatible("it changes the " + mismatch);
        lastImage++;
        int status = from.migratesStateTo(to)
                ? routing.stageMigrating(lastImage, true, true, to.incompatibilityWith(from) == null)
                : routing.stage(lastImage, true);
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        candidate = image;
        phase = null;
        policy = null;
        problem = null;
        watched = image.code().codeImage();
        return Outcome.of(status);
    }

    private static Outcome incompatible(String reason) { return Outcome.refused(AttoDeployRouteV1.INCOMPATIBLE, reason); }

    private Outcome route(int bps) {
        int before = plan().wanted(), status = routing.setTraffic(bps, routing.routingEpoch());
        if (status == AttoDeployRouteV1.ROLLBACK_UNAVAILABLE)
            return Outcome.refused(status, "its state cannot go back to the old version: give it all traffic or none");
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        later.clear();
        int after = plan().wanted();
        settle();
        return new Outcome(status, Math.max(0, after - before), Math.max(0, before - after), null);
    }

    private Outcome promote() {
        if (candidate != null && routing.trafficBps() == AttoDeployRouteV1.BUCKETS && !settle())
            return Outcome.refused(AttoDeployRouteV1.BUSY, "some workers are still busy with requests of the old version");
        int status = routing.promote(routing.routingEpoch());
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        // A worker that started on the old code just before this is switched by the next tick.
        pool.startOn(candidate.code());
        promoted = candidate;
        candidate = null;
        return Outcome.of(status);
    }

    private Outcome abort() {
        int status = routing.abort(routing.routingEpoch());
        if (status == AttoDeployRouteV1.OK) candidate = null; // tick brings back any worker that still runs it
        return Outcome.of(status);
    }

    // ---- Workers ----

    /** Switch workers, for a short time. True once each one runs what the traffic wants. */
    private boolean settle() {
        long start = System.nanoTime(), limit = TimeUnit.MILLISECONDS.toNanos(WAIT_MILLISECONDS);
        if (!later.isEmpty() && now() - retryAt >= 0) later.clear();
        while (true) {
            if (current == null) {
                var plan = plan();
                if (plan.next() == null) return later.isEmpty();
                // What the candidate waits for is cancelled on the way back, so that it cannot hold a worker.
                boolean back = candidate == null || plan.to() != candidate.code();
                // No further worker tries a version that has failed already.
                if (!back && phase == CanaryPhase.RUNNING && bad.get() > policy.failures()) return false;
                var how = ActorUpgrade.source_checkpoint(plan.to()).drain_deadline(drainDeadline);
                if (back) how = how.on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL);
                current = new Switch(plan, pool.switchOver(plan, how));
            }
            ActorUpgrade.Result result = null;
            Throwable failure = null;
            try {
                result = current.result().get(Math.max(0, limit - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
            } catch (TimeoutException running) {
                return false;
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | CancellationException failed) {
                failure = failed.getCause() == null ? failed : failed.getCause();
            }
            NativeHttp.Handler.PoolPlan plan = current.plan();
            current = null;
            if (result != null && result.outcome() == ActorUpgrade.Outcome.COMMITTED) {
                problem = null;
            } else if (!pool.ended(plan)) {
                if (later.isEmpty()) retryAt = now() + RETRY_MILLISECONDS;
                later.add(plan.next());
                boolean busy = result != null && result.outcome() == ActorUpgrade.Outcome.ROLLED_BACK_DRAIN_TIMEOUT;
                problem = busy ? "a worker is still busy with its requests"
                        : "a worker could not be switched: " + (result != null ? result.failureType() : failure);
                if (!busy && candidate != null && plan.to() == candidate.code()) bad.incrementAndGet();
            }
            if (System.nanoTime() - start >= limit) return false;
        }
    }

    // ---- Canary ----

    private long samples() { return Math.max(0, good.get() - goodBefore); }

    private Outcome startCanary(CanaryPolicy wanted) {
        if (candidate == null) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
        if (routing.candidateMigrates() && !routing.candidateReturns())
            return Outcome.refused(AttoDeployRouteV1.ROLLBACK_UNAVAILABLE, "its state cannot go back to the old version, so a canary could not undo it");
        if (routing.trafficBps() != 0) return Outcome.refused(AttoDeployRouteV1.BUSY, "the staged version has traffic");
        if (!settle()) return Outcome.refused(AttoDeployRouteV1.BUSY, "workers are still switching");
        bad.set(0);
        Outcome routed = route(wanted.stepsBps().getFirst());
        if (routed.status() != AttoDeployRouteV1.OK) return routed;
        policy = wanted;
        phase = CanaryPhase.RUNNING;
        step = 0;
        startStep(now());
        return routed;
    }

    private void startStep(long now) {
        stepStart = now;
        goodBefore = good.get();
        waiting = released = false;
    }

    private void goBack() {
        if (phase != CanaryPhase.RUNNING) return;
        phase = CanaryPhase.ROLLING_BACK;
        waiting = false;
        route(0);
    }

    private void tickCanary(long now, boolean settled) {
        if (phase == CanaryPhase.ROLLING_BACK) {
            if (settled && abort().status() == AttoDeployRouteV1.OK) phase = CanaryPhase.ROLLED_BACK;
            return;
        }
        // Answers are looked at only once all workers of the step run the candidate.
        long samples = settled ? samples() : 0, elapsed = Math.max(0, now - stepStart);
        // A pool without workers has shown nothing, so it waits for some until the deadline.
        int action = AttoCanaryControlV1.decide(Math.max(1, plan().wanted()), bad.get(), policy.failures(), samples, policy.samples(),
                elapsed, policy.stepMilliseconds());
        if (policy.held()) {
            waiting = settled && action == AttoCanaryControlV1.ADVANCE;
            action = AttoCanaryControlV1.heldDecide(action, released, elapsed, policy.stepMilliseconds());
        }
        if (action == AttoCanaryControlV1.ROLLBACK) {
            goBack();
        } else if (action == AttoCanaryControlV1.ADVANCE) {
            if (step + 1 == policy.stepsBps().size()) {
                if (promote().status() == AttoDeployRouteV1.OK) phase = CanaryPhase.PROMOTED;
            } else {
                route(policy.stepsBps().get(++step));
                startStep(now);
            }
        }
    }

    @Override public boolean tick(long milliseconds) {
        boolean settled = settle();
        if (canaryRuns()) tickCanary(milliseconds, settled);
        // With traffic on the candidate, a worker that is replaced has to be switched again.
        return canaryRuns() || !settled || routing.trafficBps() != 0;
    }
}
