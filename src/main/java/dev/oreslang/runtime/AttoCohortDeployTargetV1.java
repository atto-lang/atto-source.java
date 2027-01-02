package dev.oreslang.runtime;

import dev.oreslang.runtime.AttoActorCohortV1.CanaryReport;
import dev.oreslang.runtime.AttoActorCohortV1.Member;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoRestartDeployTargetV1;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Lets {@code atto-deploy} change the code of an {@link AttoActorCohortV1}.
 * Offer it with {@link dev.oreslang.runtime.deploy.AttoDeployEndpointV1#add}.
 * Only the thread that polls the endpoint may call it.
 *
 * <p>While it is offered, leave stage, traffic and canaries of the cohort to
 * it. The host program still adds members, sends to them, and restarts those
 * that ended.</p>
 *
 * <p>In a canary a good sample is a turn that an actor finished on the new
 * version. A failure is a crash, a refused switch, or a health check that says
 * no.</p>
 *
 * <p>If the endpoint keeps promoted versions, offer the cohort before its first
 * member is added.</p>
 */
public final class AttoCohortDeployTargetV1 implements AttoRestartDeployTargetV1 {
    private static final int RETRY_MILLISECONDS = 1000;

    private final AttoActorCohortV1 cohort;
    private final BiFunction<Path, String, CompletableFuture<ActorRuntime.ActorCodeExecutor>> loader;
    private final Predicate<Member> healthy;
    /** The cohort wants a time that is not negative. */
    private final long start = now();
    private ActorRuntime.ActorCodeExecutor promoted, candidate;
    private long stagedImage;
    private CanaryPolicy policy;
    private long triedAt = start;

    /**
     * @param loader  makes code of a file, or fails if its SHA-256 is another. May finish on any thread
     * @param healthy see {@link AttoActorCohortV1.CanaryPolicy}; null to judge by crashes and refused switches only
     */
    public AttoCohortDeployTargetV1(AttoActorCohortV1 cohort,
                                    BiFunction<Path, String, CompletableFuture<ActorRuntime.ActorCodeExecutor>> loader,
                                    Predicate<Member> healthy) {
        this.cohort = Objects.requireNonNull(cohort, "cohort");
        this.loader = Objects.requireNonNull(loader, "loader");
        this.healthy = healthy;
    }

    /** With images made by {@code ActorImageCli}. */
    public static AttoCohortDeployTargetV1 ofImages(AttoActorCohortV1 cohort, SharedCodeImageStore store, NativeHttp http,
                                                    Predicate<Member> healthy) {
        return new AttoCohortDeployTargetV1(cohort, (path, sha256) -> {
            try {
                return CompletableFuture.completedFuture(ActorImageV1.load(path, sha256, store, http).code());
            } catch (java.io.IOException | RuntimeException unusable) {
                return CompletableFuture.failedFuture(unusable);
            }
        }, healthy);
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    @Override public CompletableFuture<Object> load(Path path, String sha256) {
        return loader.apply(path, sha256).thenApply(code -> code);
    }

    @Override public boolean retire(Object image) {
        long id = cohort.imageOf((ActorRuntime.ActorCodeExecutor) image);
        return id == 0 || cohort.retireImage(id) == AttoDeployRouteV1.OK;
    }

    @Override public State state() {
        notice();
        int[] members = new int[2], unhealthy = new int[2];
        for (Member member : cohort.members()) {
            int version = member.onCandidate() ? 1 : 0;
            members[version]++;
            if (member.terminated() || member.installedImage() != member.routedImage()) unhealthy[version]++;
        }
        CanaryReport canary = cohort.canaryReport();
        return new State(cohort.routingEpoch(), (int) cohort.trafficBps(), promoted, candidate, members[0], members[1],
                unhealthy[0], unhealthy[1], policy == null || canary.phase() == AttoActorCohortV1.CanaryPhase.IDLE ? null
                : new Canary(CanaryPhase.valueOf(canary.phase().name()), canary.step() + 1, policy.stepsBps().size(),
                        canary.samples(), canary.failures(), policy.held(), canary.waiting()));
    }

    /** See what became of the candidate: a canary promotes or drops it by itself. */
    private void notice() {
        if (candidate == null || cohort.candidateImage() == stagedImage) return;
        if (cohort.stableImage() == stagedImage) promoted = candidate;
        candidate = null;
    }

    private int onCandidate() { return (int) cohort.members().stream().filter(Member::onCandidate).count(); }

    private boolean canaryRuns() {
        var phase = cohort.canaryReport().phase();
        return phase == AttoActorCohortV1.CanaryPhase.RUNNING || phase == AttoActorCohortV1.CanaryPhase.ROLLING_BACK;
    }

    @Override public Outcome run(Change change, long expectedEpoch) {
        if (change instanceof Change.Restore) return Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, Change.Restore.UNKNOWN);
        int before = onCandidate();
        int status = switch (change) {
            case Change.CancelCanary ignored -> cohort.cancelCanary().status();
            case Change.ContinueCanary ignored -> cohort.continueCanary(expectedEpoch);
            case Change.StartCanary start -> startCanary(start.policy(), expectedEpoch);
            case Change.Stage stage -> stage((ActorRuntime.ActorCodeExecutor) stage.image(), expectedEpoch);
            case Change.SetTraffic traffic -> cohort.setTraffic(traffic.bps(), expectedEpoch);
            case Change.Promote ignored -> cohort.promote(expectedEpoch);
            case Change.Abort ignored -> cohort.abort(expectedEpoch);
            case Change.Restore ignored -> AttoDeployRouteV1.INVALID_ARGUMENT;
        };
        notice();
        String reason = switch (status) {
            case AttoDeployRouteV1.INCOMPATIBLE -> "it is another actor, runs already, or cannot take over the state or messages";
            case AttoDeployRouteV1.ROLLBACK_UNAVAILABLE -> change instanceof Change.CancelCanary
                    ? "the canary has stopped, but the state of its actors cannot go back to the old version"
                    : "its state cannot go back to the old version: give it all traffic or none";
            case AttoDeployRouteV1.BUSY -> canaryRuns() && !(change instanceof Change.ContinueCanary) ? "a canary is running" : null;
            default -> null;
        };
        if (status != AttoDeployRouteV1.OK) return Outcome.refused(status, reason);
        // After a promotion the same actors run the same code, so nothing has moved.
        int moved = change instanceof Change.Promote ? 0 : onCandidate() - before;
        return new Outcome(status, Math.max(0, moved), Math.max(0, -moved), null);
    }

    private int startCanary(CanaryPolicy wanted, long expectedEpoch) {
        if (!wanted.valid()) return AttoDeployRouteV1.INVALID_ARGUMENT;
        int status = cohort.startCanary(new AttoActorCohortV1.CanaryPolicy(List.copyOf(wanted.stepsBps()), wanted.samples(),
                wanted.stepMilliseconds(), wanted.failures(), healthy, wanted.held()), now() - start, expectedEpoch).status();
        if (status == AttoDeployRouteV1.OK) policy = wanted;
        return status;
    }

    private int stage(ActorRuntime.ActorCodeExecutor image, long expectedEpoch) {
        if (canaryRuns()) return AttoDeployRouteV1.BUSY;
        if (expectedEpoch != cohort.routingEpoch()) return AttoDeployRouteV1.STALE_EPOCH;
        int status = cohort.stage(image);
        if (status == AttoDeployRouteV1.OK) {
            candidate = image;
            stagedImage = cohort.candidateImage();
            policy = null;
        }
        return status;
    }

    @Override public boolean tick(long milliseconds) {
        boolean canary = canaryRuns();
        if (canary) cohort.tickCanary(Math.max(0, milliseconds - start));
        notice();
        boolean settled = cohort.converged();
        // The cohort does not try a failed switch again by itself. Within a canary that is up to the canary.
        if (!settled && !canary && milliseconds - triedAt >= RETRY_MILLISECONDS) {
            triedAt = milliseconds;
            cohort.reconcile();
        }
        return canary || !settled;
    }
}
