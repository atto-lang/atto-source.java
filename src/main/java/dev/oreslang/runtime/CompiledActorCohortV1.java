package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCanaryControlV1;
import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import dev.oreslang.runtime.deploy.AttoRestartDeployTargetV1;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * All actors of one type of a compiled program, now and later, for
 * {@code atto-deploy}. Only the thread that polls the endpoint may change it;
 * {@link #spawn} may be called by any thread.
 *
 * <p>Which actors try a version follows from the version's SHA-256 and the
 * actor's number, or a start value of it. So with a start value as the key all
 * processes choose the same customers, and the next version chooses others.</p>
 *
 * <p>In a canary a good sample is a message that an actor finished on the new
 * version. A failure is a message that failed on it, or an actor whose state
 * could not be moved to it.</p>
 *
 * <p>An actor on a new version is on trial (atto-spec chapter 27 section 3.5). If
 * the version fails there for good, the actor goes back by itself, and tries that
 * version again only when the traffic changes.</p>
 */
final class CompiledActorCohortV1 implements AttoRestartDeployTargetV1 {
    private static final int RETRY_MILLISECONDS = 1000;

    private static final class Version {
        final CompiledActorCode code;
        final long salt;
        int keyArgument;
        Drain drain = Drain.DEFAULT;
        final AtomicLong good = new AtomicLong(), bad = new AtomicLong();

        Version(CompiledActorCode code, long salt) {
            this.code = code;
            this.salt = salt;
        }
    }

    /** The code as it runs in one actor. */
    private final class Running extends AttoDelegatingActorExecutorV1 {
        final Member member;
        final Version version;
        final AtomicInteger failures = new AtomicInteger();

        Running(Member member, Version version) {
            super(version.code);
            this.member = member;
            this.version = version;
        }

        @Override public void receiveFinished(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorContext<Object> context) throws Exception {
            super.receiveFinished(type, state, context);
            version.good.incrementAndGet();
        }

        @Override public void reportFailure(String type, Throwable failure, boolean restarts) {
            failures.incrementAndGet();
            version.bad.incrementAndGet();
            super.reportFailure(type, failure, restarts);
        }

        @Override public void trialKeeps(String type, ActorRuntime.ActorCodeExecutor earlier) {
            synchronized (CompiledActorCohortV1.this) { member.kept = earlier == null ? null : ((Running) earlier).version; }
        }

        @Override public void wentBack(String type, ActorRuntime.ActorCodeExecutor earlier, Throwable cause, long lostChanges) {
            host.reportTrial(type, ActorRuntime.wentBackText(((Running) earlier).version != version, lostChanges));
            synchronized (CompiledActorCohortV1.this) {
                if (((Running) earlier).version == version) return;
                member.installed = (Running) earlier;
                member.refused = version;
                member.busy = false;
                member.retryAt = Long.MAX_VALUE;
            }
        }

        @Override public void keepsNoState(String type) { host.reportTrial(type, ActorRuntime.NO_KEPT_STATE); }

        @Override public void lostMail(String type, long messages) {
            host.reportTrial(type, ActorRuntime.lostMailText(messages));
            synchronized (CompiledActorCohortV1.this) { messagesLost += messages; }
        }
    }

    /** Guarded by the cohort, but for the finals. */
    private static final class Member {
        final long number;
        final List<Object> arguments;
        ActorRuntime.ActorRef<Object> ref; // null while it is being started
        Running installed, next;
        /** Says nothing about any version, and is forgotten once its last work is done. */
        boolean ended;
        /** The version that could not take over its state, or that it is still too busy for. */
        Version refused;
        /** The version whose state it keeps while it is on trial, or null. */
        Version kept;
        boolean busy;
        long retryAt;
        /** It is to get the state that it keeps, at the cost of so many later changes, or -1. */
        long lose = -1;

        Member(long number, List<Object> arguments) {
            this.number = number;
            this.arguments = arguments;
        }
    }

    private final ActorRuntime runtime;
    private final SharedCodeImageStore images;
    private final CompiledActorGuest host;
    private final String name;
    private final ActorRuntime.ActorKind kind;
    private final Duration time;
    private final boolean cancels;
    private final Version own;
    private final AttoCohortRoutingV1 routing = AttoCohortRoutingV1.open(1);
    private final Set<Member> members = new LinkedHashSet<>();
    private long lastImage = 1, lastNumber;
    private Version stable, candidate;
    /** The deploy that says what happens to an actor that takes too long, also on the way back. */
    private volatile Version way;
    private long receivesCancelled, messagesLost; // since the last stage

    private CanaryPolicy policy;
    private CanaryPhase phase;
    private int step, stepMembers;
    private long stepStart, goodBefore;
    private boolean waiting, released;

    /**
     * @param time    how long an actor may take to finish what it has begun, before {@code cancels} decides
     * @param cancels what happens then if the deploy does not say: cancel it, or else leave the actor on its version
     */
    CompiledActorCohortV1(ActorRuntime runtime, SharedCodeImageStore images, CompiledActorGuest host, String name,
                          ActorRuntime.ActorKind kind, CompiledActorCode own, Duration time, boolean cancels) {
        this.runtime = Objects.requireNonNull(runtime);
        this.images = Objects.requireNonNull(images);
        this.host = Objects.requireNonNull(host);
        this.name = Objects.requireNonNull(name);
        this.kind = Objects.requireNonNull(kind);
        this.time = Objects.requireNonNull(time);
        this.cancels = cancels;
        this.own = this.stable = this.way = new Version(own, 0);
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    // ---- Actors ----

    ActorRuntime.ActorRef<Object> spawn(List<Object> arguments) {
        return spawn(arguments, false, null);
    }

    ActorRuntime.ActorRef<Object> spawn(List<Object> arguments, boolean workers, Integer mailboxCapacity) {
        Member member;
        Running code;
        synchronized (this) {
            member = new Member(++lastNumber, List.copyOf(arguments));
            member.installed = code = new Running(member, chosen(member, routing.trafficBps()));
            members.add(member);
        }
        ActorRuntime.ActorRef<Object> ref;
        try {
            ref = workers ? runtime.spawnWorkersCodeActor(kind, code, name, member.arguments, mailboxCapacity)
                    : runtime.spawnProgramActor(kind, code, name, member.arguments, java.util.Map.of());
        } catch (RuntimeException | Error failure) {
            synchronized (this) { members.remove(member); }
            throw failure;
        }
        // If the traffic has changed meanwhile, the next tick moves it.
        synchronized (this) { member.ref = ref; }
        ref.done().whenCompleteRuntime((ignored, failure) -> {
            synchronized (this) {
                member.ended = true;
                members.remove(member);
            }
        });
        return ref;
    }

    private Version chosen(Member member, long bps) {
        if (candidate == null) return stable;
        Object value = candidate.keyArgument == 0 ? (Object) member.number : member.arguments.get(candidate.keyArgument - 1);
        long key = value instanceof String text ? AttoDeployRouteV1.textKey(text) : (long) value;
        return AttoDeployRouteV1.routesToCandidate(AttoDeployRouteV1.bucket(candidate.salt, key), bps) ? candidate : stable;
    }
    private Version chosen(Member member) { return chosen(member, routing.trafficBps()); }

    private void move() {
        record Step(Member member, Running to, long lose) { }
        List<Step> steps = new ArrayList<>();
        synchronized (this) {
            for (Member member : members) {
                Version to = chosen(member);
                if (member.ref == null || member.ended || member.next != null) continue;
                if (member.installed.version == to && member.lose < 0) {
                    member.refused = null;
                    continue;
                }
                if (member.refused == to && now() - member.retryAt < 0) continue;
                member.next = new Running(member, to);
                steps.add(new Step(member, member.next, member.lose));
            }
        }
        var late = way.drain == Drain.CANCEL || way.drain == Drain.DEFAULT && cancels
                ? ActorUpgrade.DeadlinePolicy.CANCEL : ActorUpgrade.DeadlinePolicy.ROLL_BACK;
        for (Step step : steps) {
            var how = ActorUpgrade.source_checkpoint(step.to).drain_deadline(time).on_drain_deadline(late);
            // Back from a version that failed, no state is worth keeping the actor on it.
            if (phase == CanaryPhase.ROLLING_BACK && candidateFailures() > policy.failures()) how = how.orKeptState(Long.MAX_VALUE);
            if (step.lose >= 0) how = how.toKeptState(step.lose);
            try {
                step.member.ref.upgrade(how).whenCompleteRuntime((result, failure) -> moved(step.member, step.to, result));
            } catch (ActorRuntime.ActorTerminatedException tooLate) {
                synchronized (this) {
                    step.member.next = null;
                    step.member.ended = true;
                }
            } catch (RuntimeException refused) {
                moved(step.member, step.to, null);
            }
        }
    }

    /** May run on the actor's own turn, so it only takes notes. */
    private synchronized void moved(Member member, Running to, ActorUpgrade.Result result) {
        member.next = null;
        if (result != null) {
            messagesLost += result.rejectedMail();
            receivesCancelled += result.cancelledWork();
            if (result.lostChanges() != 0) host.reportTrial(name, ActorRuntime.wentBackText(true, result.lostChanges()));
        }
        if (result != null && result.outcome() == ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED) member.ended = true;
        if (member.ended) return;
        if (result != null && result.outcome() == ActorUpgrade.Outcome.COMMITTED) {
            member.installed = to;
            member.refused = null;
            member.lose = -1;
            return;
        }
        member.busy = result != null && result.outcome() == ActorUpgrade.Outcome.ROLLED_BACK_DRAIN_TIMEOUT;
        if (!member.busy) member.lose = -1;
        if (!member.busy && member.refused != to.version) to.version.bad.incrementAndGet();
        member.refused = to.version;
        member.retryAt = now() + RETRY_MILLISECONDS;
    }

    /** No actor is on its way, or has work of the old version that it will finish. One that is being started may have the right version already. */
    private synchronized boolean settled() {
        for (Member member : members) {
            if (member.ended) continue;
            if (member.next != null) return false;
            Version to = chosen(member);
            if ((member.installed.version != to || member.lose >= 0) && (member.refused != to || member.busy)) return false;
        }
        return true;
    }

    // ---- Requests ----

    @Override public boolean choosesAndDrains() { return true; }

    @Override public synchronized String code(boolean ofCandidate) {
        return (ofCandidate ? candidate : stable).code.upgradeIdentity(name).codeSha256();
    }

    @Override public CompletableFuture<Object> load(Path path, String sha256) {
        try {
            ActorImageV1.Loaded image = ActorImageV1.load(path, sha256, images, host);
            if (!image.actorType().equals(name)) throw new IllegalArgumentException("the image is for actor " + image.actorType());
            CompiledActorCode code = (CompiledActorCode) image.code();
            host.requireActors(code);
            return CompletableFuture.completedFuture(new Version(code, Long.parseUnsignedLong(sha256.substring(0, 16), 16)));
        } catch (java.io.IOException | RuntimeException unusable) {
            return CompletableFuture.failedFuture(unusable);
        }
    }

    @Override public synchronized boolean retire(Object image) {
        for (Member member : members)
            if (member.installed.version == image || member.kept == image
                    || member.next != null && member.next.version == image) return false;
        return true;
    }

    @Override public synchronized State state() {
        int onStable = 0, onCandidate = 0, stableUnhealthy = 0, candidateUnhealthy = 0, draining = 0;
        for (Member member : members) {
            if (member.ended) continue;
            Version to = chosen(member);
            if (member.next != null) draining++;
            boolean unhealthy = member.installed.failures.get() != 0
                    || member.ref != null && member.next == null && member.installed.version != to;
            if (to == candidate) {
                onCandidate++;
                if (unhealthy) candidateUnhealthy++;
            } else {
                onStable++;
                if (unhealthy) stableUnhealthy++;
            }
        }
        return new State(routing.routingEpoch(), (int) routing.trafficBps(), stable == own ? null : stable, candidate,
                onStable, onCandidate, stableUnhealthy, candidateUnhealthy,
                phase == null ? null : new Canary(phase, step + 1, policy.stepsBps().size(), samples(),
                        candidateFailures(), policy.held(), phase == CanaryPhase.RUNNING && waiting),
                candidate == null ? 0 : candidate.keyArgument, candidate == null ? Drain.DEFAULT : candidate.drain,
                stable.code.arguments(), new Drained(draining, receivesCancelled, messagesLost));
    }

    @Override public Outcome run(Change change, long expectedEpoch) {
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
            case Change.Stage stage -> stage((Version) stage.image(), stage.keyArgument(), stage.drain());
            case Change.SetTraffic traffic -> route(traffic.bps());
            case Change.Promote ignored -> promote();
            case Change.Abort ignored -> abort();
            case Change.StartCanary start -> startCanary(start.policy());
            case Change.Restore restore -> restore(restore.changes());
            default -> Outcome.of(AttoDeployRouteV1.INVALID_ARGUMENT);
        };
    }

    private synchronized Outcome stage(Version version, int keyArgument, Drain drain) {
        if (candidate != null) return Outcome.refused(AttoDeployRouteV1.BUSY, "another version is staged");
        if (keyArgument != 0) {
            String[] arguments = stable.code.arguments().split(",");
            if (keyArgument > arguments.length || !arguments[keyArgument - 1].matches(".*:(int|String)"))
                return Outcome.refused(AttoDeployRouteV1.INVALID_ARGUMENT, "actor " + name + " has no int or String as start argument " + keyArgument);
        }
        if (version.code.codeImage() == stable.code.codeImage()) return incompatible("this version runs already");
        if (!starts(version).equals(starts(stable))) return incompatible("it has other start values: " + version.code.arguments());
        ActorRuntime.SourceUpgradeIdentity from = stable.code.upgradeIdentity(name), to = version.code.upgradeIdentity(name);
        String mismatch = from.incompatibilityWith(to);
        if (mismatch != null) return incompatible("it changes the " + mismatch);
        lastImage++;
        int status = from.migratesStateTo(to)
                ? routing.stageMigrating(lastImage, true, true, to.incompatibilityWith(from) == null)
                : routing.stage(lastImage, true);
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        runtime.expectSourceVersions(); // a new actor may start on a version that its senders do not have
        candidate = version;
        candidate.keyArgument = keyArgument;
        candidate.drain = drain;
        receivesCancelled = messagesLost = 0;
        phase = null;
        policy = null;
        return Outcome.of(status);
    }

    private static String starts(Version version) {
        String signature = version.code.signature();
        return signature.substring(0, signature.indexOf(')') + 1);
    }

    private static Outcome incompatible(String reason) { return Outcome.refused(AttoDeployRouteV1.INCOMPATIBLE, reason); }

    private Outcome route(int bps) {
        int toCandidate = 0, toStable = 0, status;
        synchronized (this) {
            long before = routing.trafficBps();
            for (Member member : members) {
                Version from = chosen(member, before), to = chosen(member, bps);
                if (from != to) if (to == candidate) toCandidate++; else toStable++;
            }
            status = routing.setTraffic(bps, routing.routingEpoch());
            if (candidate != null) way = candidate;
            if (status == AttoDeployRouteV1.OK) for (Member member : members) {
                member.retryAt = now();
                member.lose = -1;
            }
        }
        if (status == AttoDeployRouteV1.ROLLBACK_UNAVAILABLE)
            return Outcome.refused(status, "its state cannot go back to the old version: give it all traffic or none");
        if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
        move();
        return new Outcome(status, toCandidate, toStable, null);
    }

    /** {@code upgrade_restore} of atto-common-source {@code stdlib/core/deploy_upgrade.atto}, for each actor. */
    private Outcome restore(long changes) {
        int toStable = 0, carried = 0;
        List<Member> restored = new ArrayList<>();
        synchronized (this) {
            for (Member member : members) {
                if (member.ended) continue;
                if (member.ref == null || member.next != null)
                    return Outcome.refused(AttoDeployRouteV1.BUSY, "actor " + member.number + " is changing its code right now");
                boolean runsStable = member.installed.version == stable;
                long made = member.kept == stable ? runtime.changesOnTrial(member.ref) : -1;
                if (made > changes) return Outcome.refused(AttoDeployRouteV1.ROLLBACK_UNAVAILABLE, "actor " + member.number
                        + " has changed its state " + made + (made == 1 ? " time" : " times") + " since the upgrade");
                if (!runsStable) toStable++;
                if (made > 0 || made == 0 && !runsStable) restored.add(member);
                else if (!runsStable) {
                    if (member.installed.version.code.upgradeIdentity(name).incompatibilityWith(stable.code.upgradeIdentity(name)) != null)
                        return Outcome.refused(AttoDeployRouteV1.ROLLBACK_UNAVAILABLE, "the present state of actor " + member.number
                                + " cannot be carried back, and it has none from before the upgrade");
                    carried++;
                }
            }
            int status = routing.restore(routing.routingEpoch());
            if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
            for (Member member : members) {
                member.retryAt = now();
                member.lose = -1;
            }
            for (Member member : restored) member.lose = changes;
        }
        move();
        return new Outcome(AttoDeployRouteV1.OK, 0, toStable, null, restored.size(), carried);
    }

    private Outcome promote() {
        if (candidate != null && routing.trafficBps() == AttoDeployRouteV1.BUCKETS && !settled())
            return Outcome.refused(AttoDeployRouteV1.BUSY, "some actors still finish messages of the old version");
        List<ActorRuntime.ActorRef<Object>> accepted = new ArrayList<>();
        synchronized (this) {
            int status = routing.promote(routing.routingEpoch());
            if (status != AttoDeployRouteV1.OK) return Outcome.of(status);
            stable = candidate;
            candidate = null;
            for (Member member : members)
                if (member.ref != null && !member.ended && member.installed.version == stable) accepted.add(member.ref);
        }
        accepted.forEach(runtime::acceptUpgrade);
        return Outcome.of(AttoDeployRouteV1.OK);
    }

    private synchronized Outcome abort() {
        int status = routing.abort(routing.routingEpoch());
        if (status == AttoDeployRouteV1.OK) candidate = null; // tick brings back an actor that still runs it
        return Outcome.of(status);
    }

    // ---- Canary ----

    private boolean canaryRuns() { return phase == CanaryPhase.RUNNING || phase == CanaryPhase.ROLLING_BACK; }

    /** The version that the canary tries, or tried. */
    private Version tried;

    private long samples() { return Math.max(0, tried.good.get() - goodBefore); }
    private long candidateFailures() { return tried.bad.get(); }

    private Outcome startCanary(CanaryPolicy wanted) {
        if (candidate == null) return Outcome.of(AttoDeployRouteV1.NO_CANDIDATE);
        if (routing.candidateMigrates() && !routing.candidateReturns())
            return Outcome.refused(AttoDeployRouteV1.ROLLBACK_UNAVAILABLE, "its state cannot go back to the old version, so a canary could not undo it");
        if (routing.trafficBps() != 0) return Outcome.refused(AttoDeployRouteV1.BUSY, "the staged version has traffic");
        if (!settled()) return Outcome.refused(AttoDeployRouteV1.BUSY, "actors are still changing their version");
        tried = candidate;
        tried.bad.set(0);
        goodBefore = tried.good.get();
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
        stepMembers = state().candidateMembers();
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
        // An actor that is busy with an old message holds the step up, and at its deadline ends the canary.
        long samples = settled ? samples() : 0, elapsed = Math.max(0, now - stepStart);
        // All of them may have ended since the step began.
        if (elapsed >= policy.stepMilliseconds()) stepMembers = state().candidateMembers();
        int action = AttoCanaryControlV1.decide(stepMembers, candidateFailures(), policy.failures(), samples,
                policy.samples(), elapsed, policy.stepMilliseconds());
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
                goodBefore = tried.good.get();
                route(policy.stepsBps().get(++step));
                startStep(now);
            }
        }
    }

    @Override public boolean tick(long milliseconds) {
        if (!settled()) move();
        boolean settled = settled();
        if (canaryRuns()) tickCanary(milliseconds, settled);
        return canaryRuns() || !settled;
    }
}
