package dev.oreslang.runtime;

import dev.oreslang.runtime.deploy.AttoCodeImageLedgerV1;
import dev.oreslang.runtime.deploy.AttoCohortRoutingV1;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BAD_MEMBER;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.BUSY;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INCOMPATIBLE;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.INVALID_ARGUMENT;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.RESOURCE_LIMIT;

/**
 * Same-process canary cohort for compiled source actors: the Java counterpart
 * of LLVM's {@code AttoActorCohortV1} (atto-source.llvm AttoActorDeployV1.h).
 *
 * <p>It joins three existing parts and adds no upgrade mechanism of its own:
 * {@link AttoCohortRoutingV1} decides which image a key runs,
 * {@link ActorUpgrade#sourceCheckpoint} moves a live actor to that image, and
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
 * candidate has no reverse migration, so partial traffic and rollback return
 * {@link AttoDeployRouteV1#ROLLBACK_UNAVAILABLE}.</p>
 *
 * <p><b>Restart.</b> A terminated member is never revived here on its own. The
 * host calls {@link #restartMember}, which spawns a new incarnation, with
 * fresh state, from the image routed for the key now.</p>
 *
 * <p>Not provided: health evaluation, automatic rollback, durable state, and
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
        int bucket = AttoDeployRouteV1.bucket(salt, key);
        synchronized (this) {
            if (members.containsKey(key)) throw new IllegalArgumentException("key already has a member: " + key);
            image = leaseRouted(bucket);
            members.put(key, null); // reserve the key while spawning off the lock
        }
        return spawnInto(key, bucket, image, null);
    }

    /** Holds the monitor. The routed image is referenced by the cohort, so it cannot be retired. */
    private Image leaseRouted(int bucket) {
        Image image = images.get(routing.memberImage(bucket));
        if (image.ledger.acquireLease() < 0) throw new IllegalStateException("code image lease limit reached");
        return image;
    }

    /** Spawns off the monitor; {@code image} already carries this incarnation's lease. */
    private ActorRuntime.ActorRef<Object> spawnInto(long key, int bucket, Image image, Slot replaced) {
        ActorRuntime.ActorRef<Object> ref;
        try {
            ref = actors.spawnCodeActor(kind, policy, image.executor, actorType);
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                image.ledger.releaseLease();
                if (replaced == null) members.remove(key);
                else replaced.restarting = false;
            }
            throw failure;
        }
        Slot slot = new Slot(key, bucket, ref, image);
        synchronized (this) { members.put(key, slot); }
        ref.done().whenCompleteRuntime((ignored, failure) -> retired(slot));
        route(slot); // traffic may have moved while spawning
        return ref;
    }

    private synchronized void retired(Slot slot) {
        slot.terminated = true;
        slot.installed.ledger.releaseLease();
        slot.installed = null;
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
        // An image still leased from an earlier rollout keeps its one ledger.
        Image image = images.values().stream()
                .filter(known -> known.executor == executor).findFirst().orElseGet(() -> register(executor));
        int status = from.migratesStateTo(to)
                ? routing.stageMigrating(image.id, true, true)
                : routing.stage(image.id, true);
        if (status == OK) image.ledger.addReference();
        return status;
    }

    /** Route {@code bps} basis points of keys to the candidate, by compare-and-swap on the epoch. */
    public int setTraffic(long bps, long expectedEpoch) {
        int status;
        synchronized (this) { status = routing.setTraffic(bps, expectedEpoch); }
        if (status == OK) routeAll();
        return status;
    }

    /** Make a fully rolled-out candidate stable. The old stable image stays until unleased. */
    public synchronized int promote(long expectedEpoch) {
        Image previous = images.get(routing.stable());
        int status = routing.promote(expectedEpoch);
        if (status == OK) previous.ledger.dropReference();
        return status;
    }

    /** Drop a candidate that has no traffic. Its image stays until unleased. */
    public synchronized int abort(long expectedEpoch) {
        Image candidate = images.get(routing.candidate());
        int status = routing.abort(expectedEpoch);
        if (status == OK) candidate.ledger.dropReference();
        return status;
    }

    /** Retry members whose last upgrade failed. */
    public void reconcile() { routeAll(); }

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
        synchronized (this) {
            if (slot.terminated || slot.pending != null) return;
            long routed = routing.memberImage(slot.bucket);
            if (routed == slot.installed.id) {
                slot.lastFailure = "";
                return;
            }
            target = images.get(routed);
            if (target.ledger.acquireLease() < 0) {
                slot.lastFailure = "code image lease limit reached";
                return;
            }
            slot.pending = target;
        }
        // Off the monitor: the runtime takes the actor's own lifecycle lock.
        try {
            slot.ref.upgrade(ActorUpgrade.sourceCheckpoint(target.executor).drainDeadline(drainDeadline))
                    .whenCompleteRuntime((result, failure) -> settled(slot, target,
                            failure == null && result.outcome() == ActorUpgrade.Outcome.COMMITTED,
                            failure != null ? failure.toString() : result.outcome() + " " + result.failureType()));
        } catch (RuntimeException refused) {
            settled(slot, target, false, refused.toString());
        }
    }

    /**
     * May run on the actor's turn, where host operations are refused, so it
     * only updates bookkeeping and hands any follow-up to the timer thread.
     */
    private void settled(Slot slot, Image target, boolean committed, String failure) {
        boolean moved;
        synchronized (this) {
            slot.pending = null;
            if (slot.terminated) {
                target.ledger.releaseLease();
                return;
            }
            if (committed) {
                slot.installed.ledger.releaseLease();
                slot.installed = target;
                slot.lastFailure = "";
            } else {
                target.ledger.releaseLease();
                slot.lastFailure = failure.strip();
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
        synchronized (this) {
            slot = members.get(key);
            if (slot == null || failed == null || slot.ref != failed) return new Restart(BAD_MEMBER, null, 0);
            if (!slot.terminated || slot.pending != null || slot.restarting) return new Restart(BUSY, null, 0);
            image = images.get(routing.restartImage(slot.bucket));
            if (image.ledger.acquireLease() < 0) return new Restart(RESOURCE_LIMIT, null, 0);
            slot.restarting = true;
        }
        return new Restart(OK, spawnInto(key, slot.bucket, image, slot), image.id);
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

    public synchronized Member member(long key) {
        Slot slot = members.get(key);
        if (slot == null) throw new IllegalArgumentException("no member for key " + key);
        long routed = routing.memberImage(slot.bucket);
        return new Member(key, slot.bucket, slot.ref, routed,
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
