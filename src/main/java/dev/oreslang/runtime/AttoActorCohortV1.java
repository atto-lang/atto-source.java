package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCanaryControlV1;
import dev.oreslang.runtime.deploy.AttoCodeImageLedgerV1;
import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployReceiptV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;

import java.lang.ref.WeakReference;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BAD_MEMBER;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BUSY;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INCOMPATIBLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INVALID_ARGUMENT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.NO_CANDIDATE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.NO_ELIGIBLE_ROUTE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OPERATION_CONFLICT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OUTCOME_UNKNOWN;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.RECEIPT_EXPIRED;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.RESOURCE_LIMIT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.ROLLBACK_UNAVAILABLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.STALE_EPOCH;

/**
 * Same-process canary cohort for compiled source actors: the Java counterpart
 * of LLVM's {@code AttoActorCohortV1} (atto-source.llvm AttoActorDeployV1.h).
 *
 * <p>It joins three existing parts and adds no upgrade mechanism of its own:
 * {@link AttoCohortRoutingV1} decides which image a key runs,
 * {@link ActorUpgrade#source_checkpoint} moves a live actor to that image, and
 * {@link AttoCodeImageLedgerV1} keeps an image until nothing runs it.</p>
 *
 * <p><b>Routed versus installed.</b> {@link #setTraffic} publishes a routing
 * decision immediately, but each actor changes code only on its own turn, once
 * drained. Until then {@link Member#routedImage} and
 * {@link Member#installedImage} differ and both images are leased. A route
 * that changes again while an upgrade is in flight is followed up when that
 * upgrade settles. An upgrade that fails leaves the actor serving on its old
 * image and is reported in {@link Member#lastFailure}; it is retried only by
 * {@link #reconcile}, never silently.</p>
 *
 * <p><b>Rollback keeps state, not history.</b> Routing back to the stable
 * image is a fresh upgrade that carries the state the candidate left behind.
 * Acknowledged writes survive, including wrong ones. A schema-changing
 * candidate can go back only with a {@code downgrade to} block for the stable
 * version's state. Without one, partial traffic and rollback return
 * {@link AttoDeployRouteV1#ROLLBACK_UNAVAILABLE}.</p>
 *
 * <p><b>Restart.</b> A terminated member is never revived here on its own. The
 * host calls {@link #restartMember}, which spawns a new incarnation, with
 * fresh state, from the image routed for the key now.</p>
 *
 * <p><b>Automatic canary.</b> {@link #startCanary} hands routing to a
 * controller that raises traffic step by step, promotes after the last step,
 * and rolls back on failures or a missed deadline (shared contract
 * {@code stdlib/core/canary_control.atto}). It has no thread and no clock: it
 * acts only inside {@link #tickCanary}, which the host's control loop calls
 * with its own time. Until it ends, {@link #setTraffic}, {@link #promote} and
 * {@link #abort} return BUSY. Messages sent through {@link #send} never reach
 * a candidate the controller has given up on.</p>
 *
 * <p><b>Operation receipts.</b> A controller that may lose a reply gets an ID
 * from {@link #issueOperation}, passes it to {@link #submit}, and on doubt
 * submits the same request under the same ID again: it runs at most once
 * (shared contract {@code stdlib/core/deploy_receipt.atto}).</p>
 *
 * <p>Not provided: durable state (a rollout does not survive the process), and
 * unlinking a retired code unit from its context. Ledgers are per cohort, so
 * {@link #retireImage} speaks only for this cohort's actors. Host/supervisor
 * use only.</p>
 */
public final class AttoActorCohortV1 {
    private static final Duration DEFAULT_DRAIN_DEADLINE = Duration.ofSeconds(30);

    /**
     * One member as of now.
     *
     * @param routedImage    image the routing policy selects for this key
     * @param installedImage image the incarnation runs, 0 once terminated
     * @param lastFailure    why the latest upgrade did not commit, else empty
     */
    public record Member(long key, int bucket, ActorRuntime.ActorRef<Object> ref, long routedImage,
                         long installedImage, boolean onCandidate, boolean upgrading,
                         boolean terminated, String lastFailure) { }

    /** Outcome of a restart; {@code replacement} is null unless status is OK. */
    public record Restart(int status, ActorRuntime.ActorRef<Object> replacement, long image) { }

    /**
     * How to roll a candidate out.
     *
     * @param stepsBps    traffic steps, strictly increasing, 1 to 16 of them, the last 10000
     * @param minSamples  turns the candidate must finish in a step before the next one, at least 1
     * @param maxTicks    ticks a step may take before it counts as failed, at least 1
     * @param maxFailures failures tolerated over the whole rollout
     * @param healthy     asked about members that have finished a turn on the candidate; false, or an
     *                    exception, is a failure. Runs on the caller of tickCanary or send, without
     *                    locks. Null to judge by crashes and refused upgrades only.
     * @param held        after each step, wait for {@link #continueCanary}. The wait counts as part of the step
     */
    public record CanaryPolicy(List<Integer> stepsBps, long minSamples, long maxTicks, long maxFailures,
                               Predicate<Member> healthy, boolean held) {
        public CanaryPolicy { stepsBps = List.copyOf(stepsBps); }

        public CanaryPolicy(List<Integer> stepsBps, long minSamples, long maxTicks, long maxFailures,
                            Predicate<Member> healthy) {
            this(stepsBps, minSamples, maxTicks, maxFailures, healthy, false);
        }

        boolean valid() {
            if (stepsBps.isEmpty() || stepsBps.size() > MAX_CANARY_STEPS || minSamples < 1 || maxTicks < 1
                    || maxFailures < 0 || stepsBps.get(stepsBps.size() - 1) != AttoDeployRouteV1.BUCKETS) return false;
            int previous = 0;
            for (int bps : stepsBps) {
                if (!AttoCanaryControlV1.stepValid(previous, bps)) return false;
                previous = bps;
            }
            return true;
        }
    }

    public enum CanaryPhase {
        IDLE, RUNNING,
        /** Routed back to stable; some actor still runs the candidate. Keep ticking. */
        ROLLING_BACK,
        PROMOTED, ROLLED_BACK,
        /** A schema-changing candidate failed and cannot go back. It is fenced; an operator must decide. */
        HALTED
    }

    /**
     * @param status      result of the call that returned this report
     * @param step        index of the current step
     * @param onCandidate members routed to the candidate
     * @param samples     turns the candidate finished in this step, as of the latest tick
     * @param failures    candidate failures over the whole rollout
     * @param fenced      new messages through {@link #send} are refused for candidate members
     * @param waiting     held, and its step has passed, as of the latest tick
     */
    public record CanaryReport(int status, CanaryPhase phase, int step, long candidateBps, int onCandidate,
                               long samples, long failures, boolean fenced, boolean waiting, long routingEpoch) { }

    public static final int MAX_CANARY_STEPS = 16;

    /** Receipts kept: each until this many later IDs have been issued, at least. */
    public static final int RECEIPT_CAPACITY = 32;

    /** Belongs to one cohort in one process. {@code namespace} is random, never 0; sequences are 1, 2, 3, ... */
    public record OperationId(long namespace, long sequence) { }

    /** A deployment operation for {@link #submit}. Requests are the same when all their fields are. */
    public sealed interface Request {
        /** {@link #stage}, refused as STALE_EPOCH unless the epoch matches. */
        record Stage(ActorRuntime.ActorCodeExecutor candidate, long expectedEpoch) implements Request {
            public Stage { Objects.requireNonNull(candidate, "candidate"); }
        }
        record SetTraffic(long bps, long expectedEpoch) implements Request { }
        record Promote(long expectedEpoch) implements Request { }
        record Abort(long expectedEpoch) implements Request { }
        record StartCanary(CanaryPolicy policy, long now, long expectedEpoch) implements Request {
            public StartCanary { Objects.requireNonNull(policy, "policy"); }
        }
        /** Always applies, so it carries no epoch. */
        record CancelCanary() implements Request { }
    }

    /**
     * What an operation did. Routing figures are from right after it ran.
     *
     * @param operation   null when there is no receipt: nothing ran, and {@code status} says why
     * @param status      the operation's own status, the same on every replay
     * @param onCandidate members routed to the candidate
     * @param replayed    nothing ran this time
     */
    public record OperationReceipt(OperationId operation, int status, long routingEpoch, long candidateBps,
                                   int members, int onCandidate, boolean replayed) { }

    /** A finished operation. It must not keep a retired image's code alive, so the candidate is held weakly. */
    private static final class Kept {
        final OperationReceipt receipt;
        private final Request request;
        private final WeakReference<ActorRuntime.ActorCodeExecutor> candidate;
        private final long stageEpoch;

        Kept(Request request, OperationReceipt receipt) {
            this.receipt = receipt;
            if (request instanceof Request.Stage stage) {
                this.request = null;
                this.candidate = new WeakReference<>(stage.candidate());
                this.stageEpoch = stage.expectedEpoch();
            } else {
                this.request = request;
                this.candidate = null;
                this.stageEpoch = 0;
            }
        }

        boolean isFor(Request other) {
            return candidate == null ? request.equals(other)
                    : other instanceof Request.Stage stage && candidate.refersTo(stage.candidate())
                            && stageEpoch == stage.expectedEpoch();
        }
    }

    /** One automatic rollout. Guarded by the cohort monitor. */
    private static final class Canary {
        final CanaryPolicy policy;
        final long image;
        CanaryPhase phase = CanaryPhase.RUNNING;
        int step;
        long stepStart;
        long lastTick;
        long samples;
        long failures;
        boolean fenced;
        boolean ticking;
        /** Held: the step has passed; the operator lets it go on. */
        boolean waiting, released;

        Canary(CanaryPolicy policy, long image, long now) {
            this.policy = policy;
            this.image = image;
            this.stepStart = this.lastTick = now;
        }
    }

    /**
     * The candidate's code as installed in one actor, noting where its turns
     * begin. The end of a turn is the runtime's to say: a receive that suspends
     * returns from here unfinished.
     */
    private static final class Probe extends AttoDelegatingActorExecutorV1 {
        private volatile boolean adopted;
        private volatile long firstTurn = -1;

        Probe(ActorRuntime.ActorCodeExecutor delegate) { super(delegate); }

        /** Turns finished on this image, given the actor's last finished message. */
        long finished(long lastProcessedSequence) {
            long first = firstTurn;
            return first < 0 ? 0 : Math.max(0, lastProcessedSequence - first + 1);
        }

        @Override ActorRuntime.ActorOwnedGuestState begin(
                String type, ActorRuntime.ActorContext<Object> context, Start start) throws Exception {
            adopted = true; // a failing start is this image's failure
            return super.begin(type, context, start);
        }

        @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                           ActorRuntime.ActorInboxMail<Object> mail,
                                           ActorRuntime.ActorContext<Object> context) throws Exception {
            if (firstTurn < 0) {
                firstTurn = mail.sequence();
                adopted = true;
            }
            super.receiveActor(type, state, mail, context);
        }
    }

    private static final class Image {
        final long id;
        final ActorRuntime.ActorCodeExecutor executor;
        final AttoCodeImageLedgerV1 ledger;

        Image(long id, ActorRuntime.ActorCodeExecutor executor) {
            this.id = id;
            this.executor = executor;
            this.ledger = AttoCodeImageLedgerV1.open(id);
        }
    }

    /** One incarnation. Fields are guarded by the cohort monitor. */
    private static final class Slot {
        final long key;
        final int bucket;
        final ActorRuntime.ActorRef<Object> ref;
        Image installed;
        /** Upgrade target, leased, while an upgrade is in flight. */
        Image pending;
        boolean terminated;
        boolean restarting;
        String lastFailure = "";
        /** Image whose latest upgrade failed here; retried only by reconcile or a rollback. 0 if none. */
        long refused;
        /** Set once an automatic rollout has sent this incarnation to the candidate. */
        Probe probe;
        /** Candidate turns already counted. */
        long turnsSeen;
        /** Its failure is counted, or is not the candidate's. */
        boolean faultCounted;

        Slot(long key, int bucket, ActorRuntime.ActorRef<Object> ref, Image installed) {
            this.key = key;
            this.bucket = bucket;
            this.ref = ref;
            this.installed = installed;
        }
    }

    private final ActorRuntime actors;
    private final IsolatePolicy policy;
    private final ActorRuntime.ActorKind kind;
    private final String actorType;
    private final long salt;
    private final Duration drainDeadline;
    private final AttoCohortRoutingV1 routing;
    private final Map<Long, Image> images = new HashMap<>();
    private final Map<Long, Slot> members = new LinkedHashMap<>();
    private long nextImageId = 1;
    /** The latest automatic rollout of the current candidate, or null. */
    private Canary canary;
    private final long operationNamespace = newNamespace();
    private long operationsIssued;
    /** Highest sequence run. It outlives the receipts, so an evicted ID can never run again. */
    private long operationsHigh;
    private final Kept[] receipts = new Kept[RECEIPT_CAPACITY];

    private AttoActorCohortV1(ActorRuntime actors, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                              String actorType, long salt, ActorRuntime.ActorCodeExecutor stable,
                              Duration drainDeadline) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.actorType = Objects.requireNonNull(actorType, "actorType");
        this.salt = salt;
        this.drainDeadline = Objects.requireNonNull(drainDeadline, "drainDeadline");
        Objects.requireNonNull(stable, "stable").upgradeIdentity(actorType); // refuses unknown types
        Image image = register(stable);
        image.ledger.addReference();
        this.routing = AttoCohortRoutingV1.open(image.id);
    }

    public static AttoActorCohortV1 open(ActorRuntime actors, ActorRuntime.ActorKind kind,
                                         IsolatePolicy policy, String actorType, long salt,
                                         ActorRuntime.ActorCodeExecutor stable) {
        return open(actors, kind, policy, actorType, salt, stable, DEFAULT_DRAIN_DEADLINE);
    }

    public static AttoActorCohortV1 open(ActorRuntime actors, ActorRuntime.ActorKind kind,
                                         IsolatePolicy policy, String actorType, long salt,
                                         ActorRuntime.ActorCodeExecutor stable, Duration drainDeadline) {
        return new AttoActorCohortV1(actors, kind, policy, actorType, salt, stable, drainDeadline);
    }

    private static long newNamespace() {
        SecureRandom random = new SecureRandom();
        long namespace;
        do namespace = random.nextLong(); while (namespace == 0);
        return namespace;
    }

    private Image register(ActorRuntime.ActorCodeExecutor executor) {
        Image image = new Image(nextImageId++, executor);
        images.put(image.id, image);
        return image;
    }

    public long routingEpoch() { return routing.routingEpoch(); }
    public long trafficBps() { return routing.trafficBps(); }
    public long stableImage() { return routing.stable(); }
    /** The staged candidate's image id, or 0. */
    public long candidateImage() { return routing.candidate(); }

    /** Spawn this key's actor from the image routed for it now. The key must be new. */
    public ActorRuntime.ActorRef<Object> addMember(long key) {
        Image image;
        Probe probe;
        int bucket = AttoDeployRouteV1.bucket(salt, key);
        synchronized (this) {
            if (members.containsKey(key)) throw new IllegalArgumentException("key already has a member: " + key);
            image = leaseRouted(bucket);
            probe = probeFor(image);
            members.put(key, null); // reserve the key while spawning off the lock
        }
        return spawnInto(key, bucket, image, probe, null);
    }

    /** Holds the monitor. Only an automatic rollout needs evidence, so only its candidate is wrapped. */
    private Probe probeFor(Image image) {
        return canary != null && canary.phase == CanaryPhase.RUNNING && canary.image == image.id
                ? new Probe(image.executor) : null;
    }

    /** Holds the monitor. The routed image is referenced by the cohort, so it cannot be retired. */
    private Image leaseRouted(int bucket) {
        Image image = images.get(routing.memberImage(bucket));
        if (image.ledger.acquireLease() < 0) throw new IllegalStateException("code image lease limit reached");
        return image;
    }

    /** Spawns off the monitor; {@code image} already carries this incarnation's lease. */
    private ActorRuntime.ActorRef<Object> spawnInto(long key, int bucket, Image image, Probe probe, Slot replaced) {
        ActorRuntime.ActorRef<Object> ref;
        try {
            ref = actors.spawnCodeActor(kind, policy, probe != null ? probe : image.executor, actorType);
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                image.ledger.releaseLease();
                if (replaced == null) members.remove(key);
                else replaced.restarting = false;
            }
            throw failure;
        }
        Slot slot = new Slot(key, bucket, ref, image);
        slot.probe = probe;
        synchronized (this) { members.put(key, slot); }
        ref.done().whenCompleteRuntime((ignored, failure) -> retired(slot));
        route(slot); // traffic may have moved while spawning
        return ref;
    }

    private synchronized void retired(Slot slot) {
        slot.terminated = true;
        slot.installed.ledger.releaseLease();
        slot.installed = null;
        // Attribution is by the image that ran, not the one routed: an actor
        // that dies on its old image says nothing about the candidate.
        if (slot.probe != null && slot.probe.adopted) fault(slot);
        // An in-flight upgrade settles separately and releases its own lease.
    }

    /**
     * Stage {@code executor} as the only candidate, with no traffic. Refused
     * as INCOMPATIBLE when the stable image could not hand its state, protocol
     * or CONTROL contract over to it.
     */
    public synchronized int stage(ActorRuntime.ActorCodeExecutor executor) {
        Objects.requireNonNull(executor, "executor");
        if (routing.candidate() != 0) return BUSY;
        Image stable = images.get(routing.stable());
        if (executor == stable.executor) return INCOMPATIBLE;
        ActorRuntime.SourceUpgradeIdentity from = stable.executor.upgradeIdentity(actorType);
        ActorRuntime.SourceUpgradeIdentity to;
        try {
            to = executor.upgradeIdentity(actorType);
        } catch (RuntimeException notThisActor) {
            return INCOMPATIBLE; // e.g. the unit no longer declares this actor type
        }
        if (from.incompatibilityWith(to) != null) return INCOMPATIBLE;
        actors.expectSourceVersions(); // a new member may start on a version its senders do not have
        // An image still leased from an earlier rollout keeps its one ledger.
        Image image = images.values().stream()
                .filter(known -> known.executor == executor).findFirst().orElseGet(() -> register(executor));
        int status = from.migratesStateTo(to)
                ? routing.stageMigrating(image.id, true, true, to.downgradesByBlockTo(from))
                : routing.stage(image.id, true);
        if (status == OK) {
            image.ledger.addReference();
            canary = null; // a new candidate has no history and no fence
        }
        return status;
    }

    /** Route {@code bps} basis points of keys to the candidate, by compare-and-swap on the epoch. */
    public int setTraffic(long bps, long expectedEpoch) {
        int status;
        synchronized (this) { status = setTrafficLocked(bps, expectedEpoch); }
        if (status == OK) routeAll();
        return status;
    }

    private int setTrafficLocked(long bps, long expectedEpoch) {
        return canaryOwnsRouting() ? BUSY : routing.setTraffic(bps, expectedEpoch);
    }

    /** Make a fully rolled-out candidate stable. The old stable image stays until unleased. */
    public synchronized int promote(long expectedEpoch) {
        return canaryOwnsRouting() ? BUSY : promoteLocked(expectedEpoch);
    }

    private int promoteLocked(long expectedEpoch) {
        Image previous = images.get(routing.stable());
        int status = routing.promote(expectedEpoch);
        if (status == OK) previous.ledger.dropReference();
        return status;
    }

    /** Drop a candidate that has no traffic. Its image stays until unleased. */
    public synchronized int abort(long expectedEpoch) {
        return canaryOwnsRouting() ? BUSY : abortLocked(expectedEpoch);
    }

    private int abortLocked(long expectedEpoch) {
        Image candidate = images.get(routing.candidate());
        int status = routing.abort(expectedEpoch);
        if (status == OK) candidate.ledger.dropReference();
        return status;
    }

    /** Retry members whose last upgrade failed. */
    public void reconcile() {
        synchronized (this) {
            for (Slot slot : members.values()) if (slot != null) slot.refused = 0;
        }
        routeAll();
    }

    private void routeAll() {
        List<Slot> slots;
        synchronized (this) {
            slots = new ArrayList<>(members.values());
        }
        for (Slot slot : slots) if (slot != null) route(slot);
    }

    /** Start moving one incarnation to its routed image, unless it is there or already moving. */
    private void route(Slot slot) {
        Image target;
        ActorRuntime.ActorCodeExecutor code;
        synchronized (this) {
            if (slot.terminated || slot.pending != null) return;
            long routed = routing.memberImage(slot.bucket);
            if (routed == slot.installed.id) {
                slot.lastFailure = "";
                slot.refused = 0;
                return;
            }
            if (routed == slot.refused) return;
            target = images.get(routed);
            if (target.ledger.acquireLease() < 0) {
                slot.lastFailure = "code image lease limit reached";
                return;
            }
            slot.pending = target;
            Probe probe = probeFor(target);
            if (probe != null) slot.probe = probe;
            code = probe != null ? probe : target.executor;
        }
        // Off the monitor: the runtime takes the actor's own lifecycle lock.
        try {
            slot.ref.upgrade(ActorUpgrade.source_checkpoint(code).drain_deadline(drainDeadline))
                    .whenCompleteRuntime((result, failure) -> settled(slot, target,
                            failure != null ? null : result.outcome(),
                            failure != null ? failure.toString() : result.outcome() + " " + result.failureType()));
        } catch (ActorRuntime.ActorTerminatedException ended) {
            // Dead before the image reached it: neither this death nor the restart is the candidate's.
            synchronized (this) { slot.faultCounted |= canary != null && target.id == canary.image; }
            settled(slot, target, ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED, ended.toString());
        } catch (RuntimeException refused) {
            settled(slot, target, null, refused.toString());
        }
    }

    /**
     * May run on the actor's turn, where host operations are refused, so it
     * only updates bookkeeping and hands any follow-up to the timer thread.
     */
    private void settled(Slot slot, Image target, ActorUpgrade.Outcome outcome, String failure) {
        boolean moved;
        synchronized (this) {
            slot.pending = null;
            if (slot.terminated || outcome == ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED) {
                target.ledger.releaseLease(); // the actor ended, which retired() accounts for; nothing was refused
                return;
            }
            if (outcome == ActorUpgrade.Outcome.COMMITTED) {
                slot.installed.ledger.releaseLease();
                slot.installed = target;
                slot.lastFailure = "";
            } else {
                target.ledger.releaseLease();
                slot.lastFailure = failure.strip();
                slot.refused = target.id;
                if (canary != null && target.id == canary.image) fault(slot); // refused adoption
            }
            long routed = routing.memberImage(slot.bucket);
            // The route changed while this upgrade ran. A plain failure is not retried here.
            moved = routed != target.id && routed != slot.installed.id;
        }
        if (moved) ActorUpgrade.TIMERS.execute(() -> route(slot));
    }

    /**
     * Replace a terminated member with a new incarnation from the image routed
     * for its key now. {@code failed} must be the member's current ref: BUSY
     * while it is still retiring, BAD_MEMBER once it has been replaced.
     */
    public Restart restartMember(long key, ActorRuntime.ActorRef<Object> failed) {
        Slot slot;
        Image image;
        Probe probe;
        synchronized (this) {
            slot = members.get(key);
            if (slot == null || failed == null || slot.ref != failed) return new Restart(BAD_MEMBER, null, 0);
            if (!slot.terminated || slot.pending != null || slot.restarting) return new Restart(BUSY, null, 0);
            image = images.get(routing.restartImage(slot.bucket));
            if (image.ledger.acquireLease() < 0) return new Restart(RESOURCE_LIMIT, null, 0);
            slot.restarting = true;
            probe = probeFor(image);
            if (probe != null) fault(slot); // losing a candidate member is a failure, whatever the reason
        }
        return new Restart(OK, spawnInto(key, slot.bucket, image, probe, slot), image.id);
    }

    /** Holds the monitor. */
    private boolean canaryOwnsRouting() {
        return canary != null
                && (canary.phase == CanaryPhase.RUNNING || canary.phase == CanaryPhase.ROLLING_BACK);
    }

    /** Holds the monitor. Counts one failure per incarnation, and fences at once when that is too many. */
    private void fault(Slot slot) {
        if (canary == null || canary.phase != CanaryPhase.RUNNING || slot.faultCounted) return;
        slot.faultCounted = true;
        if (++canary.failures > canary.policy.maxFailures()) canary.fenced = true;
    }

    /** Holds the monitor. Routed to the canary image, still running it, or moving to it. */
    private boolean onCanary(Slot slot) {
        if (canary == null || routing.stable() == canary.image) return false;
        return routing.memberImage(slot.bucket) == canary.image || runsCanary(slot);
    }

    /** Holds the monitor. */
    private boolean runsCanary(Slot slot) {
        return !slot.terminated && (slot.installed.id == canary.image
                || slot.pending != null && slot.pending.id == canary.image);
    }

    /** Holds the monitor. */
    private CanaryReport report(int status) {
        if (canary == null)
            return new CanaryReport(status, CanaryPhase.IDLE, 0, routing.trafficBps(), 0, 0, 0, false, false,
                    routing.routingEpoch());
        int on = 0;
        for (Slot slot : members.values())
            if (slot != null && routing.candidate() == canary.image
                    && routing.memberImage(slot.bucket) == canary.image) on++;
        return new CanaryReport(status, canary.phase, canary.step, routing.trafficBps(), on, canary.samples,
                canary.failures, canary.fenced, canary.phase == CanaryPhase.RUNNING && canary.waiting,
                routing.routingEpoch());
    }

    /** The latest automatic rollout of the current candidate, without a decision. */
    public synchronized CanaryReport canaryReport() { return report(OK); }

    /**
     * Roll the staged candidate out automatically, beginning with the first
     * step's traffic. {@code now} is in the host's ticks, any unit, never
     * decreasing. BUSY while a rollout runs, or while any member is routed to
     * or still runs the candidate.
     */
    public CanaryReport startCanary(CanaryPolicy policy, long now, long expectedEpoch) {
        CanaryReport report;
        synchronized (this) { report = report(startCanaryLocked(policy, now, expectedEpoch)); }
        if (report.status() == OK) routeAll();
        return report;
    }

    private int startCanaryLocked(CanaryPolicy policy, long now, long expectedEpoch) {
        if (now < 0 || !policy.valid()) return INVALID_ARGUMENT;
        if (canaryOwnsRouting()) return BUSY;
        if (expectedEpoch != routing.routingEpoch()) return STALE_EPOCH;
        if (routing.candidate() == 0) return NO_CANDIDATE;
        long image = routing.candidate();
        if (routing.trafficBps() != 0 || images.get(image).ledger.leaseCount() != 0) return BUSY;
        int status = routing.setTraffic(policy.stepsBps().get(0), expectedEpoch);
        if (status != OK) return status;
        canary = new Canary(policy, image, now);
        for (Slot slot : members.values()) {
            if (slot == null) continue;
            slot.probe = null;
            slot.turnsSeen = 0;
            slot.faultCounted = false;
            slot.refused = 0;
        }
        excuseTheDead(0);
        return OK;
    }

    /** Holds the monitor. A member already dead when traffic reaches it did not fail on the candidate. */
    private void excuseTheDead(long previousBps) {
        for (Slot slot : members.values())
            if (slot != null && slot.terminated && !AttoDeployRouteV1.routesToCandidate(slot.bucket, previousBps))
                slot.faultCounted = true;
    }

    private record Observed(Slot slot, Member member, Probe probe, boolean judge, long turns, boolean healthy) { }

    /**
     * Gather evidence and take at most one decision: hold, next step, promote,
     * or roll back. Call it regularly from the host's control loop, not from an
     * actor. Never waits. INVALID_ARGUMENT if time went backwards, BUSY if
     * another tick is in progress.
     */
    public CanaryReport tickCanary(long now) {
        Canary rollout;
        List<Observed> observed = new ArrayList<>();
        synchronized (this) {
            if (canary == null) return report(NO_CANDIDATE);
            if (now < canary.lastTick) return report(INVALID_ARGUMENT);
            if (!canaryOwnsRouting()) return report(OK);
            if (canary.ticking) return report(BUSY);
            rollout = canary;
            rollout.lastTick = now;
            rollout.ticking = true;
            for (Slot slot : members.values())
                if (slot != null && !slot.terminated && slot.probe != null)
                    observed.add(new Observed(slot, view(slot), slot.probe, !slot.faultCounted, 0, true));
        }
        CanaryReport report;
        try {
            // Off the monitor: the runtime takes each actor's own lock, and the health check is host code.
            if (rollout.phase == CanaryPhase.RUNNING) observed.replaceAll(this::observe);
        } finally {
            synchronized (this) { rollout.ticking = false; }
        }
        synchronized (this) {
            if (canary != rollout || !canaryOwnsRouting()) return report(OK); // cancelled meanwhile
            report = report(rollout.phase == CanaryPhase.RUNNING ? decide(now, observed) : finishRollback());
        }
        routeAll();
        return report;
    }

    private Observed observe(Observed o) {
        long turns;
        try {
            turns = o.probe.finished(actors.actorDiagnostics(o.slot.ref).lastProcessedUserMessageSequence());
        } catch (ActorRuntime.ActorTerminatedException gone) {
            return o; // its failure is counted when its termination is published
        }
        return new Observed(o.slot, o.member, o.probe, o.judge, turns,
                turns == 0 || !o.judge || healthy(o.member));
    }

    /** Without the monitor. */
    private boolean healthy(Member member) {
        CanaryPolicy policy;
        synchronized (this) { policy = canary == null ? null : canary.policy; }
        if (policy == null || policy.healthy() == null) return true;
        try {
            return policy.healthy().test(member);
        } catch (RuntimeException unknown) {
            return false; // no answer is not health
        }
    }

    /** Holds the monitor; the rollout is RUNNING. */
    private int decide(long now, List<Observed> observed) {
        for (Observed o : observed) {
            if (o.slot.probe != o.probe) continue;
            if (o.turns > o.slot.turnsSeen) {
                canary.samples += o.turns - o.slot.turnsSeen;
                o.slot.turnsSeen = o.turns;
            }
            if (!o.healthy) fault(o.slot);
        }
        int routed = 0;
        boolean unadopted = false;
        for (Slot slot : members.values()) {
            if (slot == null || routing.memberImage(slot.bucket) != canary.image) continue;
            routed++;
            unadopted |= !slot.terminated && slot.installed.id != canary.image;
        }
        // A schema change is final once promoted, so every live member must have migrated first.
        long samples = routing.candidateMigrates() && unadopted ? 0 : canary.samples;
        CanaryPolicy policy = canary.policy;
        long elapsed = now - canary.stepStart;
        int action = AttoCanaryControlV1.decide(routed, canary.failures, policy.maxFailures(), samples,
                policy.minSamples(), elapsed, policy.maxTicks());
        if (policy.held()) {
            canary.waiting = action == AttoCanaryControlV1.ADVANCE;
            action = AttoCanaryControlV1.heldDecide(action, canary.released, elapsed, policy.maxTicks());
        }
        switch (action) {
            case AttoCanaryControlV1.HOLD: return OK;
            case AttoCanaryControlV1.ADVANCE: break;
            default: return rollBack();
        }
        if (canary.step + 1 == policy.stepsBps().size()) {
            int status = promoteLocked(routing.routingEpoch());
            if (status == OK) canary.phase = CanaryPhase.PROMOTED;
            return status;
        }
        long previous = routing.trafficBps();
        int status = routing.setTraffic(policy.stepsBps().get(canary.step + 1), routing.routingEpoch());
        if (status == OK) {
            excuseTheDead(previous);
            canary.step++;
            canary.stepStart = now;
            canary.samples = 0;
            canary.waiting = canary.released = false;
        }
        return status;
    }

    /** Holds the monitor. */
    private int rollBack() {
        canary.fenced = true; // before any routing change
        if (routing.candidateMigrates() && !routing.candidateReturns()) {
            canary.phase = CanaryPhase.HALTED;
            return ROLLBACK_UNAVAILABLE;
        }
        canary.phase = CanaryPhase.ROLLING_BACK;
        return finishRollback();
    }

    /** Holds the monitor. The caller routes members afterwards. */
    private int finishRollback() {
        if (routing.trafficBps() != 0) {
            int status = routing.setTraffic(0, routing.routingEpoch());
            if (status != OK) return status;
        }
        boolean gone = true;
        for (Slot slot : members.values()) {
            if (slot == null) {
                // Still being spawned, possibly from the candidate, which its lease then shows.
                gone &= images.get(canary.image).ledger.leaseCount() == 0;
            } else if (runsCanary(slot)) {
                gone = false;
                slot.refused = 0; // keep trying
            }
        }
        if (!gone) return OK;
        int status = abortLocked(routing.routingEpoch());
        if (status == OK) canary.phase = CanaryPhase.ROLLED_BACK;
        return status;
    }

    /**
     * Let a held rollout go on once its step has passed. The next tick acts on
     * it. BUSY if the step has not passed yet, NO_CANDIDATE if no rollout runs.
     */
    public synchronized int continueCanary(long expectedEpoch) {
        if (!canaryOwnsRouting()) return NO_CANDIDATE;
        if (expectedEpoch != routing.routingEpoch()) return STALE_EPOCH;
        if (canary.phase != CanaryPhase.RUNNING || !canary.waiting) return BUSY;
        canary.released = true;
        return OK;
    }

    /** Roll back now. NO_CANDIDATE if no rollout is running. Keep ticking until the phase is ROLLED_BACK. */
    public CanaryReport cancelCanary() {
        CanaryReport report;
        synchronized (this) {
            if (!canaryOwnsRouting()) return report(NO_CANDIDATE);
            report = report(rollBack());
        }
        routeAll();
        return report;
    }

    /** A new operation ID, or null when this cohort has none left. */
    public synchronized OperationId issueOperation() {
        long next = AttoDeployReceiptV1.issue(operationsIssued);
        if (next == 0) return null;
        operationsIssued = next;
        return new OperationId(operationNamespace, next);
    }

    /**
     * Run {@code request} under {@code id}, at most once. Submitting the same
     * request again returns the first receipt and changes nothing. A refusal
     * is an outcome too: after fixing its cause, use a new ID.
     *
     * <p>Without a receipt, status is OPERATION_CONFLICT (the ID belongs to
     * another request), RECEIPT_EXPIRED (it ran and its receipt is gone, or a
     * later ID ran first), OUTCOME_UNKNOWN (another cohort or process issued
     * it: inspect the current state before resending) or INVALID_ARGUMENT
     * (never issued).</p>
     */
    public OperationReceipt submit(OperationId id, Request request) {
        Objects.requireNonNull(request, "request");
        OperationReceipt receipt;
        synchronized (this) {
            int admitted = admit(id, request);
            if (admitted == AttoDeployReceiptV1.REPLAY) return replayed(id);
            if (admitted != AttoDeployReceiptV1.RUN) return noReceipt(refusal(admitted));
            operationsHigh = id.sequence(); // first: if the operation throws, its ID is still used up
            int status = run(request);
            int on = 0;
            for (Slot slot : members.values())
                if (slot != null && routing.candidate() != 0
                        && routing.memberImage(slot.bucket) == routing.candidate()) on++;
            receipt = new OperationReceipt(id, status, routing.routingEpoch(), routing.trafficBps(),
                    members.size(), on, false);
            receipts[slotOf(id)] = new Kept(request, receipt);
        }
        routeAll();
        return receipt;
    }

    /** The receipt for {@code id}. OUTCOME_UNKNOWN, without a receipt, also when it was not submitted yet. */
    public synchronized OperationReceipt operationStatus(OperationId id) {
        int admitted = admit(id, null);
        if (admitted == AttoDeployReceiptV1.REPLAY) return replayed(id);
        return noReceipt(admitted == AttoDeployReceiptV1.RUN ? OUTCOME_UNKNOWN : refusal(admitted));
    }

    /** Holds the monitor. A null request matches any. */
    private int admit(OperationId id, Request request) {
        int slot = slotOf(id);
        Kept kept = slot < 0 ? null : receipts[slot];
        boolean retained = kept != null && kept.receipt.operation().sequence() == id.sequence();
        return AttoDeployReceiptV1.admit(id.namespace() == operationNamespace, id.sequence(), operationsIssued,
                operationsHigh, retained, retained && (request == null || kept.isFor(request)));
    }

    private static int slotOf(OperationId id) {
        return (int) AttoDeployReceiptV1.slot(id.sequence(), RECEIPT_CAPACITY);
    }

    private OperationReceipt replayed(OperationId id) {
        OperationReceipt first = receipts[slotOf(id)].receipt;
        return new OperationReceipt(first.operation(), first.status(), first.routingEpoch(), first.candidateBps(),
                first.members(), first.onCandidate(), true);
    }

    private static OperationReceipt noReceipt(int status) {
        return new OperationReceipt(null, status, 0, 0, 0, 0, false);
    }

    private static int refusal(int admitted) {
        return switch (admitted) {
            case AttoDeployReceiptV1.CONFLICT -> OPERATION_CONFLICT;
            case AttoDeployReceiptV1.EXPIRED -> RECEIPT_EXPIRED;
            case AttoDeployReceiptV1.UNKNOWN -> OUTCOME_UNKNOWN;
            default -> INVALID_ARGUMENT;
        };
    }

    /** Holds the monitor. The caller routes members afterwards. */
    private int run(Request request) {
        return switch (request) {
            case Request.Stage q -> canaryOwnsRouting() ? BUSY
                    : q.expectedEpoch() != routing.routingEpoch() ? STALE_EPOCH : stage(q.candidate());
            case Request.SetTraffic q -> setTrafficLocked(q.bps(), q.expectedEpoch());
            case Request.Promote q -> promote(q.expectedEpoch());
            case Request.Abort q -> abort(q.expectedEpoch());
            case Request.StartCanary q -> startCanaryLocked(q.policy(), q.now(), q.expectedEpoch());
            case Request.CancelCanary q -> canaryOwnsRouting() ? rollBack() : NO_CANDIDATE;
        };
    }

    /**
     * Send to the key's actor if its image may take new work. NO_ELIGIBLE_ROUTE
     * when the actor is gone, or is on a candidate that is fenced or has failed
     * in this actor; the message is then not sent anywhere. BUSY when the
     * mailbox is full, INCOMPATIBLE when the version it runs or is moving to
     * does not read this message. A message accepted before a fence is not recalled.
     */
    public int send(long key, Object message) {
        Slot slot;
        Member judged = null;
        synchronized (this) {
            slot = members.get(key);
            if (slot == null) return BAD_MEMBER;
            boolean on = onCanary(slot);
            if (!AttoCanaryControlV1.admits(on, on && canary.fenced, slot.terminated, slot.faultCounted))
                return NO_ELIGIBLE_ROUTE;
            if (on && canary.phase == CanaryPhase.RUNNING && slot.turnsSeen > 0) judged = view(slot);
        }
        if (judged != null && !healthy(judged)) {
            synchronized (this) { fault(slot); }
            return NO_ELIGIBLE_ROUTE;
        }
        try {
            slot.ref.send(message);
            return OK;
        } catch (ActorRuntime.ActorMailboxFullException full) {
            return BUSY;
        } catch (ActorRuntime.ActorMessageClosedException closed) {
            return INCOMPATIBLE;
        } catch (ActorRuntime.ActorTerminatedException gone) {
            return NO_ELIGIBLE_ROUTE;
        }
    }

    /**
     * Forget an image no actor of this cohort runs or is moving to. BUSY while
     * it is leased or is the stable or candidate image.
     */
    public synchronized int retireImage(long imageId) {
        Image image = images.get(imageId);
        if (image == null) return INVALID_ARGUMENT;
        int status = image.ledger.retire();
        if (status == OK) images.remove(imageId);
        return status;
    }

    /** Incarnations running, or moving to, an image. */
    public synchronized long leases(long imageId) {
        Image image = images.get(imageId);
        return image == null ? 0 : image.ledger.leaseCount();
    }

    /** The id of an image that this cohort knows, or 0. */
    synchronized long imageOf(ActorRuntime.ActorCodeExecutor code) {
        for (Image image : images.values()) if (image.executor == code) return image.id;
        return 0;
    }

    /** All members. */
    public synchronized List<Member> members() {
        List<Member> all = new ArrayList<>();
        for (Slot slot : members.values()) if (slot != null) all.add(view(slot));
        return all;
    }

    public synchronized Member member(long key) {
        Slot slot = members.get(key);
        if (slot == null) throw new IllegalArgumentException("no member for key " + key);
        return view(slot);
    }

    /** Holds the monitor. */
    private Member view(Slot slot) {
        long routed = routing.memberImage(slot.bucket);
        return new Member(slot.key, slot.bucket, slot.ref, routed,
                slot.installed == null ? 0 : slot.installed.id,
                routing.candidate() != 0 && routed == routing.candidate(),
                slot.pending != null, slot.terminated, slot.lastFailure);
    }

    /** True when every live member runs its routed image and no upgrade is in flight. */
    public synchronized boolean converged() {
        for (Slot slot : members.values()) {
            if (slot == null || slot.pending != null || slot.restarting) return false;
            if (!slot.terminated && slot.installed.id != routing.memberImage(slot.bucket)) return false;
        }
        return true;
    }
}
