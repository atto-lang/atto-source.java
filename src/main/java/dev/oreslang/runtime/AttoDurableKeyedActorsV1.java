package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One durable actor per key, placed by shard. It is the counterpart of
 * {@link AttoKeyedActorShardsV1} for actors whose state must outlive their owner.
 *
 * <p><b>One message, one transaction</b> (atto-spec chapter 22). {@link #tell}
 * reports {@link Status#OK} once the message is stored. A key handles one
 * message at a time: the actor runs it, then the store commits "message
 * consumed", the new state and the outputs together, and only then do the
 * outputs leave. A crash before the commit runs the message again on the saved
 * state; a crash after it does not.</p>
 *
 * <p><b>Changing owner.</b> The store holds everything a key needs, so the next
 * owner reads it from there. Activating a key raises its stored epoch, after
 * which the previous owner can commit nothing. {@link #move} lets running
 * messages finish first; {@link #takeOver} does not wait, for an owner that is
 * presumed dead. Several tables, also in different processes, may share a
 * store: the store keeps them from both writing a key, but deciding which one
 * should own it is up to the host.</p>
 *
 * <p><b>Outputs</b> reach the sink in order per key, <em>at least once</em>. A
 * crash between delivery and its receipt delivers the output again with the same
 * ID, so the receiver can drop the repeat.</p>
 *
 * <p><b>Failures stop the key.</b> If its actor crashes, or storage fails or
 * refuses a write, the key is {@link KeyState#STOPPED} until {@link #resume}.
 * Nothing is lost: the message is still stored, and so are later ones. It does
 * not restart by itself, because a message that always crashes would run forever,
 * and an owner that was replaced would take the key back.</p>
 *
 * <p><b>Threads.</b> The table has none. Storage calls block, so they run on the
 * host's {@code storage} executor, one at a time per shard, and never on an actor
 * carrier. The sink runs there too, so it should be short.</p>
 *
 * <p>A receive that waits at an {@code await} is still one transaction, at its
 * end: until then its outputs are held back. If it needs an answer to one of
 * them, it waits forever; {@link #takeOver} ends it.</p>
 *
 * <p><b>State of another version</b> is converted by the rules of a hot upgrade:
 * an {@code upgrade from} block that names exactly the saved fields, or else the
 * derived rule. The result is saved together with the key's first message, so
 * until then the earlier version can still continue the key. Afterwards it
 * needs the later version's {@code downgrade to} block ({@code newer} in the
 * constructor). A key whose state cannot be converted stops, unchanged, and so
 * does one with a message of a type that this version does not receive.</p>
 *
 * <p><b>Two versions at once.</b> Nodes may run different versions, so
 * {@link #move moving} one shard to a node with the new one tries it on that
 * shard's keys, and moving it back undoes that. The versions must be able to
 * convert each other's state and receive the same messages. {@link #addNode}
 * and {@link #removeNode} change the versions of a running table.</p>
 *
 * <p>Not provided: output from {@code on_start}, mail sent straight to another
 * actor (it is not held back or saved). Host use only.</p>
 */
public final class AttoDurableKeyedActorsV1 implements AutoCloseable {
    public enum Status {
        /** The message is stored and will run. */
        OK,
        /** This delivery ID was already accepted, with the same contents. */
        DUPLICATE,
        /** The caller's placement epoch is not the shard's current one. */
        STALE_EPOCH,
        /** A move of this shard is in progress, or the node is in use or being removed. */
        BUSY,
        /** The move was replaced by a takeover. */
        SUPERSEDED,
        CLOSED,
        /** Another process runs the shard; see {@link AttoDurableKeyedActorsV1#shareShards}. */
        NOT_OWNER
    }

    public enum KeyState { IDLE, ACTIVE, STOPPED }

    /** What {@link #resume} does with the message the key stopped on. */
    public enum Resume {
        /** Run it again, from the state saved before it. */
        RETRY,
        /** Drop it. The state stays as it was before the message. */
        DISCARD
    }

    /** @param reason why the key is stopped, else empty */
    public record KeyStatus(KeyState state, String reason) { }

    public record Moved(Status status, long epoch) { }

    @FunctionalInterface
    public interface OutputSink {
        /** @param outputId the same for every delivery of this output, and unique within the key */
        void accept(String key, String outputId, Object value);
    }

    /** One key on its current owner. Used only on the shard's lane, except the fields the actor writes. */
    private static final class Active {
        final String key;
        final AttoKeyedActorShardsV1.Node node;
        /** Ends each turn's outputs. Random, so that a guest cannot produce it. */
        final String turnEnd = "atto-turn-end:" + UUID.randomUUID();
        long epoch;
        DurableActorStore.Snapshot state;
        /** How to read {@link #state}, if another version saved it. */
        Conversion conversion;
        final Deque<DurableActorStore.Inbound> pending = new ArrayDeque<>();
        final List<Object> outputs = new ArrayList<>();
        ActorRuntime.ActorRef<Object> ref;
        /** Running a message, or being converted without one. */
        boolean running;
        boolean retired;
        /** The number of its last message, on its shard. */
        long used;
        /** Set if the actor was started only to convert its state. */
        CompletableFuture<Outcome> converting;
        /** Written by the actor before it emits {@link #turnEnd}. */
        volatile byte[] nextState;
        /** Written by the actor if it cannot start from the saved state. */
        volatile Throwable startFailure;

        Active(String key, AttoKeyedActorShardsV1.Node node) {
            this.key = key;
            this.node = node;
        }
    }

    /**
     * @param from   the saved state's descriptor
     * @param downgrade the version whose {@code downgrade to} block does it, or null
     */
    private record Conversion(String from, ActorRuntime.ActorCodeExecutor downgrade) { }

    private record Stop(String node, String reason) { }

    private static final class Counts {
        final AtomicLong saved = new AtomicLong(), stopped = new AtomicLong(), converted = new AtomicLong();
    }

    /**
     * What a node did since the table was made.
     *
     * @param saved     messages that were run and saved
     * @param stopped   times that a key stopped
     * @param converted keys whose state, saved by another version, was converted
     */
    public record NodeStats(long saved, long stopped, long converted) { }

    /** A key's first state is being made on this node. @param waiting its messages, in order */
    private record Provisioning(AttoKeyedActorShardsV1.Node node, List<Consumer<RuntimeException>> waiting) { }

    private enum Outcome { CONVERTED, STOPPED, NOTHING_TO_DO }

    /** Everything about a shard happens on its lane, one step at a time, so it needs no lock. */
    private final class Shard {
        final int index;
        volatile AttoKeyedActorShardsV1.Placement placement;
        final Map<String, Active> active = new HashMap<>();
        /** The size of {@link #active}, for other threads. */
        volatile int running;
        long messages;
        /** Written on the lane, read anywhere. */
        final Map<String, Stop> stopped = new ConcurrentHashMap<>();
        final Map<String, Provisioning> provisioning = new HashMap<>();
        CompletableFuture<Moved> move;
        /** Keys without an actor that got a message during the move. */
        final Set<String> afterMove = new LinkedHashSet<>();
        AttoKeyedActorShardsV1.Node moveTarget;
        /** This process's hold on the shard, if it shares the shards with others and has this one. */
        SharedDurableActorStore.ShardClaim claim;
        /** Another process is to get the shard, so no message starts. */
        boolean giving;

        /** This process may run its messages. */
        boolean runs() { return sharing == null || claim != null && !giving; }

        private final Deque<Runnable> steps = new ArrayDeque<>();
        private boolean scheduled;

        Shard(int index, String owner) {
            this.index = index;
            this.placement = new AttoKeyedActorShardsV1.Placement(index, owner, 1, false);
        }

        void execute(Runnable step) {
            if (!used) synchronized (membership) { used = true; }
            synchronized (steps) {
                steps.add(step);
                if (scheduled) return;
                scheduled = true;
            }
            storage.execute(this::turn);
        }

        private void turn() {
            Runnable step;
            synchronized (steps) { step = steps.poll(); }
            try {
                step.run();
            } finally {
                boolean more;
                synchronized (steps) { more = scheduled = !steps.isEmpty(); }
                if (more) storage.execute(this::turn);
            }
        }
    }

    private final DurableActorStore store;
    private final Executor storage;
    private final String tenant;
    private final String domain;
    private final String actorType;
    private final ActorRuntime.ActorKind kind;
    private final IsolatePolicy policy;
    private final OutputSink sink;
    /** Changed only under {@link #membership}, and last, so a node found here has its schema, counts and version. */
    private final Map<String, AttoKeyedActorShardsV1.Node> nodes = new ConcurrentHashMap<>();
    private final Shard[] shards;
    /** One of each version that may have saved a key: those of the nodes, and {@code newer}. */
    private final List<ActorRuntime.ActorCodeExecutor> versions = new CopyOnWriteArrayList<>();
    /** By node: what its version calls its state schema. Any version with the same one can read the state. */
    private final Map<String, String> schemas = new ConcurrentHashMap<>();
    /** The versions whose state schema storage has a description of. */
    private final Set<ActorRuntime.ActorCodeExecutor> described = ConcurrentHashMap.newKeySet();
    private final Map<String, Counts> counts = new ConcurrentHashMap<>();
    private final Object membership = new Object();
    /** Nodes being removed. They get no more shards. */
    private final Set<String> leaving = ConcurrentHashMap.newKeySet();
    /** Something was asked of a shard. Set under {@link #membership}. */
    private volatile boolean used;
    private volatile boolean closed;
    private volatile Sharing sharing;
    private static final long MOST_BETWEEN_PASSES = 3_600_000;
    /** In milliseconds, or -1 for ever. */
    private volatile long remembered = Duration.ofDays(7).toMillis();
    private volatile int idleKeys = 256;
    /** Held by the thread that removes receipts. It guards the two below. */
    private final ReentrantLock forgetting = new ReentrantLock();
    private DurableActorStore.ReceiptPass pass;
    private long nextPass;
    private volatile String removalProblem = "";
    private final AttoDurableReportV1.Clock saves = new AttoDurableReportV1.Clock();

    /**
     * Shards start spread over the nodes that run the first node's version, in
     * order, at epoch 1. A node with another version gets shards by {@link #move}.
     *
     * @param storage runs blocking storage calls and the sink; it must outlive the table
     */
    public AttoDurableKeyedActorsV1(DurableActorStore store, Executor storage, String tenant, String domain,
                                    String actorType, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                                    int shardCount, List<AttoKeyedActorShardsV1.Node> nodes, OutputSink sink) {
        this(store, storage, tenant, domain, actorType, kind, policy, shardCount, nodes, sink, null);
    }

    /**
     * For going back to an earlier version.
     *
     * @param newer the version that ran before, whose {@code downgrade to} block
     *     continues the keys it saved; or null
     */
    public AttoDurableKeyedActorsV1(DurableActorStore store, Executor storage, String tenant, String domain,
                                    String actorType, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                                    int shardCount, List<AttoKeyedActorShardsV1.Node> nodes, OutputSink sink,
                                    ActorRuntime.ActorCodeExecutor newer) {
        this.store = Objects.requireNonNull(store, "store");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.tenant = Objects.requireNonNull(tenant, "tenant");
        this.domain = Objects.requireNonNull(domain, "domain");
        this.actorType = Objects.requireNonNull(actorType, "actorType");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.sink = Objects.requireNonNull(sink, "sink");
        if (shardCount < 1 || shardCount > AttoKeyedActorShardsV1.MAX_SHARDS)
            throw new IllegalArgumentException("shard count " + shardCount);
        if (nodes.isEmpty()) throw new IllegalArgumentException("at least one node is required");
        List<String> initial = new ArrayList<>();
        for (AttoKeyedActorShardsV1.Node node : nodes) {
            addNode(node);
            if (versions.size() == 1) initial.add(node.name());
        }
        if (newer != null) versions.add(newer);
        this.shards = new Shard[shardCount];
        for (int i = 0; i < shardCount; i++) shards[i] = new Shard(i, initial.get(i % initial.size()));
    }

    /**
     * How long a message ID is recognized after the message was accepted, if not 7 days. Repeated
     * later, the message runs again. Its receipt is removed while the table handles other messages,
     * once it has run and its outputs were delivered. Call this before the table is used.
     *
     * @param time at least a millisecond, or null for ever
     * @return this table
     */
    public AttoDurableKeyedActorsV1 remember(Duration time) {
        if (time != null && time.toMillis() < 1) throw new IllegalArgumentException("time to remember: " + time);
        remembered = time == null ? -1 : time.toMillis();
        return this;
    }

    /**
     * How many keys without work each shard keeps in memory, if not 256. Of more, the one that was
     * idle for longest is dropped; its next message loads it again, which costs a write.
     *
     * @return this table
     */
    public AttoDurableKeyedActorsV1 keepIdle(int keys) {
        if (keys < 0) throw new IllegalArgumentException("idle keys: " + keys);
        idleKeys = keys;
        return this;
    }

    /**
     * Share the shards with other processes that use the same store. Call this before the table is
     * used, and then {@link #shareShards} all the time.
     *
     * @param process a name for messages and for reading the store; it need not be unique
     * @param lease after this time without {@link #shareShards} the others count this process as dead
     * @return this table
     */
    public AttoDurableKeyedActorsV1 share(String process, Duration lease) {
        if (process.isBlank()) throw new IllegalArgumentException("a process needs a name");
        if (lease.toMillis() < 100 || lease.toHours() > 1) throw new IllegalArgumentException("lease " + lease);
        if (!(store instanceof SharedDurableActorStore shared)) throw new IllegalArgumentException("this store cannot be shared");
        synchronized (membership) {
            if (used) throw new IllegalStateException("the table is in use");
            sharing = new Sharing(shared, process + "/" + UUID.randomUUID().toString().replace("-", ""), lease);
        }
        return this;
    }

    /** What this process knows about its share. Used by one call of {@link #shareShards} at a time. */
    private static final class Sharing {
        final SharedDurableActorStore store;
        /** Another one for each table, so that a restarted process does not take its predecessor for itself. */
        final String process;
        final Duration lease;
        final AtomicBoolean busy = new AtomicBoolean();
        List<Integer> surplus = List.of();
        boolean tooFew, started;
        long changes, read, renewAt, retryAt;
        volatile List<Integer> mine = List.of();

        Sharing(SharedDurableActorStore store, String process, Duration lease) {
            this.store = store;
            this.process = process;
            this.lease = lease;
        }
    }

    /**
     * Say that this process is alive, take and give back shards, and look for messages that other
     * processes accepted. Any process may accept a message; the one that has the key's shard runs it.
     *
     * <p>The host calls it again and again, also when there is nothing to do, since the table has no
     * timer for it. Messages that others accepted wait for the next call. Most calls only ask the store
     * if something changed. If the calls stop for the time of the lease, the others take the shards.
     * That is safe also when this process was only slow: it can then save nothing more for a key that
     * another process has gone on with.</p>
     *
     * <p>After the death of a process its messages run on others once the lease has ended. A key that
     * had stopped there is tried again.</p>
     *
     * @return the shards of this process. It fails if the store does, or if a live process has another
     *     number of shards. Calling again is right
     */
    public CompletableFuture<List<Integer>> shareShards() {
        Sharing share = sharing;
        if (share == null) throw new IllegalStateException("the table does not share its shards");
        if (closed || !share.busy.compareAndSet(false, true)) return CompletableFuture.completedFuture(share.mine);
        // Before anything is read, so that nothing can be missed.
        return CompletableFuture.supplyAsync(share.store::changes, storage).thenComposeAsync(changes -> {
            boolean changed = !share.started || changes != share.changes;
            long now = System.nanoTime();
            boolean renew = !share.started || now - share.renewAt >= 0 || !share.surplus.isEmpty()
                    || share.tooFew && changed && now - share.retryAt >= 0;
            return (renew ? renew(share) : CompletableFuture.<Void>completedFuture(null)).thenApplyAsync(done -> {
                if (changed) {
                    SharedDurableActorStore.Arrived arrived = share.store.arrived(tenant, domain, actorType, share.read);
                    wake(arrived.keys());
                    share.read = arrived.last();
                    share.changes = changes;
                    share.started = true;
                }
                return share.mine;
            }, storage);
        }, storage).whenComplete((mine, failure) -> share.busy.set(false));
    }

    /** The shards that this process had after the last {@link #shareShards}. */
    public List<Integer> shards() { return sharing == null ? java.util.stream.IntStream.range(0, shards.length).boxed().toList() : sharing.mine; }

    private CompletableFuture<Void> renew(Sharing share) {
        List<Integer> surplus = share.surplus;
        List<Integer> given = Collections.synchronizedList(new ArrayList<>());
        List<CompletableFuture<Void>> gives = new ArrayList<>();
        for (int shard : surplus) gives.add(onLane(shards[shard], null, () -> {
            if (give(shards[shard])) given.add(shard);
            return CompletableFuture.completedFuture(null);
        }));
        return all(gives).thenComposeAsync(done -> {
            // Their messages end first. No new ones start, so a later call succeeds.
            if (!surplus.isEmpty() && given.isEmpty() && System.nanoTime() - share.renewAt < 0)
                return CompletableFuture.<Void>completedFuture(null);
            if (closed) return CompletableFuture.<Void>completedFuture(null);
            long before = System.nanoTime(), lease = share.lease.toNanos();
            SharedDurableActorStore.Shares result =
                    share.store.share(tenant, domain, actorType, share.process, shards.length, share.lease, List.copyOf(given));
            share.renewAt = before + lease / 3;
            share.retryAt = before + lease / 50;
            Map<Integer, SharedDurableActorStore.ShardClaim> claims = new HashMap<>();
            for (SharedDurableActorStore.ShardClaim claim : result.claims()) claims.put(claim.shard(), claim);
            AtomicBoolean gained = new AtomicBoolean();
            List<CompletableFuture<Void>> changes = new ArrayList<>();
            for (Shard s : shards) changes.add(onLane(s, null, () -> {
                if (claimed(s, claims.get(s.index), result.surplus().contains(s.index))) gained.set(true);
                return CompletableFuture.completedFuture(null);
            }));
            return all(changes).thenComposeAsync(applied -> {
                share.mine = claims.keySet().stream().sorted().toList();
                share.surplus = result.surplus();
                share.tooFew = result.tooFew();
                if (gained.get()) wake(share.store.unfinished(tenant, domain, actorType));
                return surplus.isEmpty() && !share.surplus.isEmpty() ? renew(share) : CompletableFuture.<Void>completedFuture(null);
            }, storage);
        }, storage);
    }

    private static CompletableFuture<Void> all(List<CompletableFuture<Void>> steps) {
        return CompletableFuture.allOf(steps.toArray(CompletableFuture[]::new));
    }

    /** On the lane. Whether the shard is free of running messages, and so no longer ours. */
    private boolean give(Shard s) {
        s.giving = true;
        if (s.move != null) return false;
        for (Active a : s.active.values()) if (a.running) return false;
        lose(s);
        return true;
    }

    /** On the lane. Whether the shard's keys have to be looked at, as it is ours now and was not before. */
    private boolean claimed(Shard s, SharedDurableActorStore.ShardClaim claim, boolean surplus) {
        boolean had = s.runs();
        if (s.claim != null && !s.claim.equals(claim)) {
            lose(s);
            had = false;
        }
        s.claim = claim;
        if (!surplus) s.giving = false;
        return s.runs() && !had;
    }

    /** On the lane. Messages that run are abandoned: nothing of them is saved here. */
    private void lose(Shard s) {
        for (Active a : List.copyOf(s.active.values())) retire(s, a);
        s.stopped.clear();
        s.afterMove.clear();
        s.claim = null;
        s.giving = false;
        long epoch = Math.addExact(s.placement.epoch(), 1);
        s.placement = new AttoKeyedActorShardsV1.Placement(s.index, s.placement.owner(), epoch, false);
        CompletableFuture<Moved> move = s.move;
        s.move = null;
        if (move != null) move.complete(new Moved(Status.NOT_OWNER, epoch));
    }

    private void wake(List<String> keys) {
        for (String key : keys) {
            Shard s = shards[shardOf(key)];
            s.execute(() -> {
                Active a = s.active.get(key);
                if (a == null) activate(s, key);
                else next(s, a);
            });
        }
    }

    private DurableActorStore.Activation activated(Shard s, String key) {
        return sharing == null ? store.activate(address(key)) : sharing.store.activate(address(key), s.claim);
    }

    /** Removes some receipts that are old enough. Never many, as a message waits for it. */
    private void forgetReceipts() {
        long remember = remembered;
        if (remember < 0 || closed || !forgetting.tryLock()) return;
        try {
            long now = System.currentTimeMillis();
            if (pass == null) {
                if (now < nextPass && nextPass - now <= MOST_BETWEEN_PASSES) return; // not if the clock was set back
                nextPass = now + Math.min(MOST_BETWEEN_PASSES, remember / 8);
                pass = store.beginReceiptPass(now, now - remember);
            }
            if (pass != null) pass = store.forgetReceipts(tenant, domain, actorType, pass, 256);
            removalProblem = "";
        } catch (IllegalStateException failure) { // no reason to refuse the message
            pass = null;
            removalProblem = String.valueOf(failure.getMessage());
        } finally {
            forgetting.unlock();
        }
    }

    /**
     * Let another node own shards, for instance one with a new version. It gets
     * them by {@link #move}.
     *
     * @throws IllegalArgumentException if the name is taken, or if a shard could
     *     not go from each present version to this one and back
     */
    public void addNode(AttoKeyedActorShardsV1.Node node) {
        synchronized (membership) {
            if (nodes.containsKey(node.name())) throw new IllegalArgumentException("duplicate node " + node.name());
            ActorRuntime.SourceUpgradeIdentity code = node.executor().upgradeIdentity(actorType);
            requireSavable(actorType, node.executor());
            for (AttoKeyedActorShardsV1.Node other : nodes.values()) {
                ActorRuntime.SourceUpgradeIdentity present = other.executor().upgradeIdentity(actorType);
                requireSwitch(present, other.name(), code, node.name());
                requireSwitch(code, node.name(), present, other.name());
            }
            join(node, code);
        }
    }

    private void join(AttoKeyedActorShardsV1.Node node, ActorRuntime.SourceUpgradeIdentity code) {
        boolean known = nodes.values().stream().anyMatch(other -> other.executor().upgradeIdentity(actorType).equals(code));
        schemas.put(node.name(), schema(code));
        counts.put(node.name(), new Counts());
        if (!known) versions.add(node.executor());
        nodes.put(node.name(), node);
    }

    /**
     * Start on other nodes than those the table was made with, for instance on
     * a version that was deployed to an earlier process. They get all shards.
     * The first nodes stay in the table until {@link #removeNode}.
     *
     * <p>Unlike {@link #addNode} this does not ask that a shard could go back to
     * the first nodes: several deploys may lie between the two versions.</p>
     *
     * @param start nodes that all run one version
     * @return false, without any effect, if the table was used before
     * @throws IllegalArgumentException without any effect, if a name is taken, the versions differ, or the
     *     version cannot save its actors or receives other messages than the first nodes
     */
    public boolean startOn(List<AttoKeyedActorShardsV1.Node> start) {
        if (start.isEmpty()) throw new IllegalArgumentException("at least one node is required");
        synchronized (membership) {
            if (used || closed) return false;
            ActorRuntime.SourceUpgradeIdentity code = start.getFirst().executor().upgradeIdentity(actorType);
            requireSavable(actorType, start.getFirst().executor());
            // The host goes on sending what it was built to send.
            if (!code.messageAbiSha256().equals(nodes.values().iterator().next().executor().upgradeIdentity(actorType).messageAbiSha256()))
                throw new IllegalArgumentException("the version receives other messages");
            Set<String> names = new HashSet<>(nodes.keySet());
            for (AttoKeyedActorShardsV1.Node node : start) {
                if (!names.add(node.name())) throw new IllegalArgumentException("duplicate node " + node.name());
                if (!node.executor().upgradeIdentity(actorType).equals(code))
                    throw new IllegalArgumentException("node " + node.name() + " runs another version than " + start.getFirst().name());
            }
            for (AttoKeyedActorShardsV1.Node node : start) join(node, code);
            for (Shard s : shards) s.placement = new AttoKeyedActorShardsV1.Placement(
                    s.index, start.get(s.index % start.size()).name(), s.placement.epoch(), false);
            return true;
        }
    }

    /**
     * Know a version that an earlier process was trying when it ended, so that the
     * running version can go on with what that one saved. Its nodes get no shard. Once
     * {@link #convertIdle} has converted the rest, {@link #removeNode} lets them go.
     *
     * <p>Unlike {@link #addNode} this asks only for the way back: from this version to the one that the shards run.</p>
     *
     * @param tried nodes that all run that version
     * @throws IllegalArgumentException without any effect, if a name is taken, the versions differ, or the
     *     running version cannot go on from this one
     */
    public void takeBack(List<AttoKeyedActorShardsV1.Node> tried) {
        if (tried.isEmpty()) throw new IllegalArgumentException("at least one node is required");
        synchronized (membership) {
            ActorRuntime.SourceUpgradeIdentity code = tried.getFirst().executor().upgradeIdentity(actorType);
            requireSavable(actorType, tried.getFirst().executor());
            Set<String> names = new HashSet<>(nodes.keySet());
            for (AttoKeyedActorShardsV1.Node node : tried) {
                if (!names.add(node.name())) throw new IllegalArgumentException("duplicate node " + node.name());
                if (!node.executor().upgradeIdentity(actorType).equals(code))
                    throw new IllegalArgumentException("node " + node.name() + " runs another version than " + tried.getFirst().name());
            }
            Set<String> running = new HashSet<>();
            for (Shard s : shards) running.add(s.placement.owner());
            for (String owner : running)
                requireSwitch(code, tried.getFirst().name(), nodes.get(owner).executor().upgradeIdentity(actorType), owner);
            for (AttoKeyedActorShardsV1.Node node : tried) join(node, code);
        }
    }

    /**
     * @param reason      why the node is still there, or empty
     * @param unconverted actors that still need this version's code; {@link #convertIdle} converts them
     */
    public record Removed(Status status, String reason, long unconverted) {
        Removed(Status status, String reason) { this(status, reason, 0); }
    }

    /**
     * Forget a node that owns no shard. Afterwards the host may end its runtime
     * and unload its code.
     *
     * <p>BUSY if it owns a shard, is getting one or still starts an actor, or if there are actors whose
     * saved state the remaining versions can only read through this version's
     * {@code downgrade to} block. {@link #convertIdle} converts those.</p>
     */
    public CompletableFuture<Removed> removeNode(String name) {
        AttoKeyedActorShardsV1.Node node = node(name);
        if (!leaving.add(name)) return CompletableFuture.completedFuture(new Removed(Status.BUSY, "it is being removed"));
        List<CompletableFuture<Status>> lanes = new ArrayList<>();
        // A move either ran before this step and is seen here, or sees that the node is leaving.
        for (Shard s : shards) lanes.add(onLane(s, Status.CLOSED, () -> CompletableFuture.completedFuture(
                s.placement.owner().equals(name) || s.move != null && s.moveTarget == node
                        || s.provisioning.values().stream().anyMatch(p -> p.node() == node) ? Status.BUSY : Status.OK)));
        return CompletableFuture.allOf(lanes.toArray(CompletableFuture[]::new)).thenApplyAsync(all -> {
            for (CompletableFuture<Status> lane : lanes) {
                if (lane.join() == Status.CLOSED) return new Removed(Status.CLOSED, "");
                if (lane.join() == Status.BUSY) return new Removed(Status.BUSY, "it owns shards or is starting an actor");
            }
            return forget(node);
        }, storage).whenComplete((removed, failure) -> leaving.remove(name));
    }

    private Removed forget(AttoKeyedActorShardsV1.Node node) {
        synchronized (membership) {
            ActorRuntime.SourceUpgradeIdentity code = node.executor().upgradeIdentity(actorType);
            List<ActorRuntime.ActorCodeExecutor> rest = new ArrayList<>();
            for (AttoKeyedActorShardsV1.Node other : nodes.values()) if (other != node) rest.add(other.executor());
            if (rest.isEmpty()) return new Removed(Status.BUSY, "it is the only node");
            // Several nodes may share one executor. Then it stays.
            ActorRuntime.ActorCodeExecutor same = rest.contains(node.executor()) ? node.executor() : rest.stream()
                    .filter(other -> other.upgradeIdentity(actorType).equals(code)).findFirst().orElse(null);
            if (same == null) {
                List<ActorRuntime.ActorCodeExecutor> others = new ArrayList<>(versions);
                others.remove(node.executor());
                for (DurableActorStore.SavedStates saved : store.savedStates(tenant, domain, actorType)) {
                    if (!saved.codeGeneration().equals(schema(code))) continue;
                    for (ActorRuntime.ActorCodeExecutor other : rest) {
                        try {
                            conversion(store, actorType, saved.codeGeneration(), saved.sample(), other, others);
                        } catch (RuntimeException needed) {
                            return new Removed(Status.BUSY, saved.actors() + " saved actors still need its downgrade block", saved.actors());
                        }
                    }
                }
            }
            // The list is read without a lock, so the replacement goes in first.
            if (same != node.executor() && versions.contains(node.executor())) {
                if (same != null) versions.add(same);
                versions.remove(node.executor());
            }
            described.retainAll(versions);
            nodes.remove(node.name());
            schemas.remove(node.name());
            counts.remove(node.name());
            return new Removed(Status.OK, "");
        }
    }

    public Set<String> nodes() { return Set.copyOf(nodes.keySet()); }

    /**
     * A shard must be able to go to another version and back. Its stored messages
     * go with it, and no old version finishes them first, so both versions must
     * receive the same message type.
     */
    private static void requireSwitch(ActorRuntime.SourceUpgradeIdentity from, String fromNode,
                                      ActorRuntime.SourceUpgradeIdentity to, String toNode) {
        String problem = from.equals(to) ? null
                : !from.messageAbiSha256().equals(to.messageAbiSha256()) ? "DATA message ABI"
                : from.incompatibilityWith(to);
        if (problem != null) throw new IllegalArgumentException(
                "a shard cannot move from node " + fromNode + " to " + toNode + ", which runs another version: " + problem);
    }

    /**
     * Actors saved with one state schema.
     *
     * @param descriptor the schema's fields, or empty if they cannot be read
     * @param problem why the checked version would stop these actors, or null
     */
    public record SavedVersion(String descriptor, long actors, String problem) { }

    /** @param problem why the checked version would stop on these messages, or null */
    public record WaitingType(String type, long messages, String problem) { }

    public record UpgradeCheck(List<SavedVersion> states, List<WaitingType> messages) {
        /** No actor would stop because of its version. */
        public boolean ok() {
            return states.stream().allMatch(s -> s.problem() == null)
                    && messages.stream().allMatch(m -> m.problem() == null);
        }
    }

    /**
     * What a version would do with the actors in storage, before it runs there.
     * It only reads, and the current version may keep running meanwhile.
     *
     * <p>It compares schemas and message types, not each actor's values: a
     * migration block can still fail on some of them, for instance by overflow,
     * and damaged data is found only when it is used.</p>
     *
     * @param newer as in the constructor, or null
     */
    public static UpgradeCheck check(DurableActorStore store, String tenant, String domain, String actorType,
                                     ActorRuntime.ActorCodeExecutor version, ActorRuntime.ActorCodeExecutor newer) {
        return check(store, tenant, domain, actorType, version, newer == null ? List.of() : List.of(newer));
    }

    /** The same for this table: what a version would do with its actors if it were added now. */
    public UpgradeCheck check(ActorRuntime.ActorCodeExecutor version) {
        return check(store, tenant, domain, actorType, version, versions);
    }

    private static UpgradeCheck check(DurableActorStore store, String tenant, String domain, String actorType,
                                      ActorRuntime.ActorCodeExecutor version, List<ActorRuntime.ActorCodeExecutor> versions) {
        List<SavedVersion> states = new ArrayList<>();
        for (DurableActorStore.SavedStates saved : store.savedStates(tenant, domain, actorType)) {
            String descriptor = "";
            String problem = null;
            try {
                ActorRuntime.SourceUpgradeIdentity code = version.upgradeIdentity(actorType);
                descriptor = saved.codeGeneration().equals(schema(code)) ? code.stateDescriptor()
                        : descriptor(store, actorType, saved.codeGeneration(), saved.sample(), version);
                requireSavable(actorType, version);
                conversion(store, actorType, saved.codeGeneration(), saved.sample(), version, versions);
            } catch (RuntimeException failure) {
                problem = failure.getMessage();
            }
            states.add(new SavedVersion(descriptor, saved.actors(), problem));
        }
        List<WaitingType> messages = new ArrayList<>();
        for (DurableActorStore.WaitingMessages waiting : store.waitingMessages(tenant, domain, actorType)) {
            String type = "unknown";
            String problem = "unknown message type";
            try {
                Object message = decode(waiting.greatest());
                type = switch (message) {
                    case String text -> "String";
                    case Long number -> "int";
                    case Double number -> "double";
                    default -> "bool";
                };
                problem = version.acceptsMessage(actorType, message) ? null : "not received by this version";
            } catch (RuntimeException unreadable) {
                // Reported as unknown.
            }
            messages.add(new WaitingType(type, waiting.messages(), problem));
        }
        return new UpgradeCheck(List.copyOf(states), List.copyOf(messages));
    }

    /** Saved state outlives the actors it names, so refuse before the first message is accepted. */
    private static void requireSavable(String actorType, ActorRuntime.ActorCodeExecutor version) {
        if (version.upgradeIdentity(actorType).stateDescriptor() == null) return;
        for (String field : version.stateFieldsWithReferences(actorType))
            throw new IllegalArgumentException("actor " + actorType + " cannot be saved: field '" + field + "' holds an ActorRef");
    }

    private static String schema(ActorRuntime.SourceUpgradeIdentity code) { return "state:" + code.stateSchemaSha256(); }

    /**
     * The fields of saved state. Its bytes name them, but not what an enum's
     * cases were. That is in the description that this table stores.
     */
    private static String descriptor(DurableActorStore store, String actorType, String savedSchema, byte[] state,
                                     ActorRuntime.ActorCodeExecutor version) {
        String kept = store.stateDescription(savedSchema);
        if (kept == null) return version.checkpointStateDescriptor(actorType, state);
        if (!savedSchema.equals("state:" + SourceActorCheckpointCodecV1.digest(kept)))
            throw new IllegalStateException("the stored description of the saved state is damaged");
        return kept;
    }

    /** Before the first state of a schema is saved, so that no state lacks its description. */
    private void describe() {
        for (ActorRuntime.ActorCodeExecutor version : versions) {
            if (described.contains(version)) continue;
            ActorRuntime.SourceUpgradeIdentity code = version.upgradeIdentity(actorType);
            if (code.stateDescriptor() != null) store.describeState(schema(code), code.stateDescriptor());
            described.add(version);
            if (!versions.contains(version)) described.remove(version); // its node left meanwhile
        }
    }

    /** Null if {@code version} can read the state as it is. */
    private static Conversion conversion(DurableActorStore store, String actorType, String savedSchema, byte[] state,
                                         ActorRuntime.ActorCodeExecutor version, List<ActorRuntime.ActorCodeExecutor> versions) {
        ActorRuntime.SourceUpgradeIdentity code = version.upgradeIdentity(actorType);
        if (savedSchema.equals(schema(code))) return null;
        ActorRuntime.ActorCodeExecutor saver = null;
        for (ActorRuntime.ActorCodeExecutor known : versions)
            if (savedSchema.equals(schema(known.upgradeIdentity(actorType)))) saver = known;
        ActorRuntime.SourceUpgradeIdentity later = saver == null ? null : saver.upgradeIdentity(actorType);
        String from = descriptor(store, actorType, savedSchema, state, version);
        String problem = ActorRuntime.SourceUpgradeIdentity.stateIncompatibility(
                from, later == null ? Set.of() : later.downgradesTo(), code);
        if (problem != null)
            throw new IllegalStateException("saved by a version with another state schema: " + problem);
        boolean byDowngrade = later != null && !later.upgradesByBlockTo(code) && later.downgradesByBlockTo(code);
        return new Conversion(from, byDowngrade ? saver : null);
    }

    /** The key's shard, the same as in {@link AttoKeyedActorShardsV1}. */
    public int shardOf(String key) {
        return AttoKeyedActorShardsV1.shardOf(domain, actorType, key, shards.length);
    }

    public AttoKeyedActorShardsV1.Placement placement(int shard) { return shards[shard].placement; }

    /**
     * Store a message for the key's actor, starting the actor if necessary.
     * Repeat it with the same {@code deliveryId} when the outcome is unknown. A
     * storage failure completes the result exceptionally. A stopped key still
     * accepts messages.
     *
     * @throws IllegalArgumentException if this version does not receive messages of this type
     */
    public CompletableFuture<Status> tell(String key, String deliveryId, Object message) {
        if (!accepts(message)) throw new IllegalArgumentException(actorType + " does not receive this type of message");
        DurableActorStore.Inbound mail = new DurableActorStore.Inbound(deliveryId, encode(message));
        Shard s = shards[shardOf(key)];
        return onLane(s, Status.CLOSED, () -> {
            if (!s.provisioning.containsKey(key) && (s.active.containsKey(key) || store.exists(address(key))))
                return CompletableFuture.completedFuture(accept(s, key, mail));
            CompletableFuture<Status> done = new CompletableFuture<>();
            boolean first = !s.provisioning.containsKey(key);
            s.provisioning.computeIfAbsent(key, k -> new Provisioning(owner(s), new ArrayList<>())).waiting().add(failure -> complete(done, () -> {
                if (failure != null) throw failure;
                return accept(s, key, mail);
            }));
            if (first) provision(s, key);
            return done;
        });
    }

    private boolean accepts(Object message) {
        return nodes.values().iterator().next().executor().acceptsMessage(actorType, message);
    }

    private Status accept(Shard s, String key, DurableActorStore.Inbound mail) {
        boolean fresh = saves.time(() -> store.enqueue(address(key), mail));
        Active active = s.active.get(key);
        // An activation reads the whole stored inbox, so only a live one is told.
        if (active == null) {
            activate(s, key);
        } else if (fresh) {
            // With other processes it reads each message from there, as one of theirs may come before this one.
            if (sharing == null) active.pending.add(mail);
            next(s, active);
        }
        forgetReceipts();
        return fresh ? Status.OK : Status.DUPLICATE;
    }

    /** Run the initializer and {@code on_start} once in this key's life, and save the result as its first state. */
    private void provision(Shard s, String key) {
        String schema = schemas.get(owner(s).name());
        Provisioner provisioner = new Provisioner(owner(s).executor());
        ActorRuntime.ActorRef<Object> ref;
        try {
            ref = owner(s).actors().spawnKeyedCodeActor(kind, policy, provisioner, actorType);
        } catch (RuntimeException failure) {
            provisioned(s, key, failure);
            return;
        }
        ref.ready().whenCompleteRuntime((ready, failure) -> s.execute(() -> {
            RuntimeException refused = null;
            try {
                if (failure != null) throw new IllegalStateException("cannot start " + key + ": " + failure, failure);
                boolean spoke = ref.outputs().tryNext().isPresent();
                stop(ref);
                if (spoke) throw new IllegalStateException("a durable actor cannot send from on_start");
                describe();
                // If another owner was first, its state stands.
                store.bootstrap(address(key), new DurableActorStore.Snapshot(0, 0, schema, 0, provisioner.initial));
            } catch (RuntimeException caught) {
                refused = caught;
            }
            provisioned(s, key, refused);
        }));
    }

    private void provisioned(Shard s, String key, RuntimeException failure) {
        for (Consumer<RuntimeException> waiting : s.provisioning.remove(key).waiting()) waiting.accept(failure);
    }

    private void activate(Shard s, String key) { activate(s, key, null); }

    /**
     * Send what the last owner left unsent, then start the actor if a message is waiting.
     *
     * @param converting if not null, also start it to convert its state, and say how that ended
     */
    private void activate(Shard s, String key, CompletableFuture<Outcome> converting) {
        if (closed || !s.runs() || s.move != null || s.active.containsKey(key) || s.stopped.containsKey(key)) {
            if (converting != null) converting.complete(s.stopped.containsKey(key) ? Outcome.STOPPED : Outcome.NOTHING_TO_DO);
            else if (s.move != null && s.runs()) s.afterMove.add(key);
            return;
        }
        Active a = new Active(key, owner(s));
        a.converting = converting;
        try {
            describe();
            DurableActorStore.Activation saved = activated(s, key);
            a.epoch = saved.epoch();
            a.state = saved.snapshot();
            a.pending.addAll(saved.inbox());
            s.active.put(key, a);
            s.running = s.active.size();
            for (DurableActorStore.Outbound output : saved.pendingOutbox()) deliver(a, output);
            boolean foreign = !a.state.codeGeneration().equals(schemas.get(a.node.name()));
            if (a.pending.isEmpty() && (converting == null || !foreign)) {
                rest(s, a);
                return;
            }
            if (foreign)
                a.conversion = conversion(store, actorType, a.state.codeGeneration(), a.state.encodedState(), a.node.executor(), versions);
            a.running = converting != null;
            a.ref = a.node.actors().spawnKeyedCodeActor(kind, policy, new Turns(a), actorType);
        } catch (RuntimeException failure) {
            stopKey(s, a, failure.toString());
            return;
        }
        if (converting != null) {
            a.ref.ready().whenCompleteRuntime((ready, failure) -> s.execute(() -> converted(s, a, failure)));
            return;
        }
        pump(s, a);
        next(s, a);
    }

    /** The key has nothing to do. */
    private void rest(Shard s, Active a) {
        retire(s, a);
        store.hibernate(address(a.key), a.epoch);
    }

    /** The actor was started to convert its state. Save that, then run what arrived meanwhile. */
    private void converted(Shard s, Active a, Throwable failure) {
        if (a.retired) return;
        try {
            if (failure != null) {
                stopKey(s, a, endReason(a, failure));
                return;
            }
            if (a.conversion != null) {
                DurableActorStore.Snapshot next = nextSnapshot(a, schemas.get(a.node.name()), a.nextState);
                store.convert(address(a.key), a.epoch, next, a.state.codeGeneration());
                a.state = next;
                counts.get(a.node.name()).converted.incrementAndGet();
            }
            a.converting.complete(a.conversion == null ? Outcome.NOTHING_TO_DO : Outcome.CONVERTED);
            a.running = false;
            refill(a);
            if (a.pending.isEmpty() && s.move == null) {
                rest(s, a);
                return;
            }
        } catch (RuntimeException refused) {
            stopKey(s, a, refused.toString());
            return;
        }
        if (s.move != null) {
            finishMoveIfQuiet(s);
            return;
        }
        pump(s, a);
        next(s, a);
    }

    private static String endReason(Active a, Object failure) {
        return a.startFailure != null ? "the saved state cannot be used: " + a.startFailure
                : "actor ended" + (failure == null ? "" : ": " + failure);
    }

    /** Give the actor its next message, if it is free. */
    private void next(Shard s, Active a) {
        if (a.running || a.retired || s.move != null || !s.runs()) return;
        try {
            refill(a);
            if (a.pending.isEmpty()) return;
            Object message = decode(a.pending.peek().payload());
            if (!accepts(message)) // accepted by another version
                throw new IllegalStateException("message " + a.pending.peek().deliveryId() + " is not of a type this version receives");
            a.running = true;
            a.ref.send(message);
        } catch (RuntimeException failure) {
            stopKey(s, a, failure.toString());
        }
    }

    /** What was accepted meanwhile is only in the store, if others accept messages, too. */
    private void refill(Active a) {
        if (sharing != null && a.pending.isEmpty()) a.pending.addAll(sharing.store.unread(address(a.key)));
    }

    /** Collect the turn's outputs until its end marker, which the actor always emits last. */
    private void pump(Shard s, Active a) {
        a.ref.outputs().next().whenCompleteRuntime((step, failure) -> s.execute(() -> {
            if (a.retired) return;
            if (failure != null || step.done()) {
                stopKey(s, a, endReason(a, failure));
                return;
            }
            collect(s, a, step.value().value());
            while (!a.retired) {
                var ready = a.ref.outputs().tryNext();
                if (ready.isEmpty()) break;
                collect(s, a, ready.get().value());
            }
            if (!a.retired) pump(s, a);
        }));
    }

    private void collect(Shard s, Active a, Object value) {
        if (a.turnEnd.equals(value)) commit(s, a);
        else a.outputs.add(value);
    }

    /** The turn is over. Save it, then let its outputs out, then start the next one. */
    private void commit(Shard s, Active a) {
        DurableActorStore.Inbound mail = a.pending.peek();
        try {
            List<DurableActorStore.Outbound> outgoing = new ArrayList<>();
            for (Object value : a.outputs) {
                String id = mail.deliveryId() + "/" + outgoing.size();
                outgoing.add(new DurableActorStore.Outbound(id, id, encode(value)));
            }
            boolean foreign = !a.state.codeGeneration().equals(schemas.get(a.node.name()));
            save(a, mail, schemas.get(a.node.name()), a.nextState, outgoing);
            Counts done = counts.get(a.node.name());
            done.saved.incrementAndGet();
            if (foreign) done.converted.incrementAndGet();
            a.outputs.clear();
            a.running = false;
            for (DurableActorStore.Outbound output : outgoing) deliver(a, output);
        } catch (RuntimeException failure) {
            // The commit may still have happened. Only a new activation can tell.
            stopKey(s, a, failure.toString());
            return;
        }
        a.used = ++s.messages;
        if (s.move != null) {
            finishMoveIfQuiet(s);
            return;
        }
        next(s, a);
        dropIdle(s);
    }

    private void dropIdle(Shard s) {
        int most = idleKeys, idle = 0;
        if (s.active.size() <= most) return;
        Active oldest = null;
        for (Active a : s.active.values()) {
            if (a.running || !a.pending.isEmpty()) continue;
            idle++;
            if (oldest == null || a.used < oldest.used) oldest = a;
        }
        if (idle > most) retire(s, oldest);
    }

    private void save(
Active a, DurableActorStore.Inbound mail, String stateSchema, byte[] state,
                      List<DurableActorStore.Outbound> outgoing) {
        DurableActorStore.Snapshot next = nextSnapshot(a, stateSchema, state);
        saves.time(() -> store.commitTurn(new DurableActorStore.Turn(
                address(a.key), a.epoch, a.state.stateVersion(), mail.deliveryId(), next, outgoing,
                stateSchema.equals(a.state.codeGeneration()) ? null : a.state.codeGeneration())));
        a.state = next;
        a.pending.remove();
    }

    private static DurableActorStore.Snapshot nextSnapshot(Active a, String stateSchema, byte[] state) {
        return new DurableActorStore.Snapshot(a.state.formatVersion(), a.state.stateSchemaVersion(), stateSchema,
                a.state.stateVersion() + 1, state);
    }

    /** If the sink fails, the output stays in the store for the next activation. */
    private void deliver(Active a, DurableActorStore.Outbound output) {
        sink.accept(a.key, output.intentId(), decode(output.payload()));
        if (!saves.time(() -> store.acknowledge(address(a.key), a.epoch, output.intentId(), "delivered")))
            throw new IllegalStateException("output " + output.intentId() + " was not acknowledged");
    }

    private void stopKey(Shard s, Active a, String reason) {
        if (sharing != null && lost(s)) { // that is why it failed, and nothing is wrong with the key
            retire(s, a);
            lose(s);
            return;
        }
        if (a.converting != null) a.converting.complete(Outcome.STOPPED);
        retire(s, a);
        s.stopped.put(a.key, new Stop(a.node.name(), reason));
        counts.get(a.node.name()).stopped.incrementAndGet();
        if (s.move != null) finishMoveIfQuiet(s);
    }

    private boolean lost(Shard s) {
        try {
            return s.claim == null || !sharing.store.holds(tenant, domain, actorType, s.claim);
        } catch (IllegalStateException failure) {
            return false; // the store fails: the key stops, like in any other failure
        }
    }

    private void retire(Shard s, Active a) {
        a.retired = true;
        if (a.converting != null) a.converting.complete(Outcome.NOTHING_TO_DO); // unless it ended before
        s.active.remove(a.key, a);
        s.running = s.active.size();
        if (a.ref != null) stop(a.ref);
    }

    /**
     * @param last the last key it looked at, to continue after; null if there are no more
     * @param stopped keys whose state cannot be converted, and keys that had stopped before
     */
    public record Converted(String last, int converted, List<String> stopped) { }

    /**
     * Convert the state of up to {@code limit} keys that another version saved
     * and that have no message. Otherwise a key is converted by its first
     * message, which can be years later, and the code needs its migration block
     * until then. The host sets the pace by when it calls this again.
     *
     * <p>It activates the keys, so another table that runs them loses them: call
     * it once the old version has ended. All shards must run one version. Going
     * back then needs its {@code downgrade to} block for every key.</p>
     *
     * @param after the previous call's {@link Converted#last}; null to start
     */
    public CompletableFuture<Converted> convertIdle(String after, int limit) {
        if (limit < 1 || limit > DurableActorStore.MAX_PULL_BATCH) throw new IllegalArgumentException("limit " + limit);
        Set<String> running = new HashSet<>();
        for (Shard s : shards) running.add(schemas.get(s.placement.owner()));
        if (running.size() != 1) throw new IllegalStateException("the shards run different versions");
        CompletableFuture<Converted> done = new CompletableFuture<>();
        storage.execute(() -> {
            try {
                List<String> keys = store.savedByOthers(tenant, domain, actorType, running.iterator().next(),
                        after == null ? "" : after, limit);
                List<CompletableFuture<Outcome>> outcomes = new ArrayList<>();
                for (String key : keys) {
                    CompletableFuture<Outcome> outcome = new CompletableFuture<>();
                    Shard s = shards[shardOf(key)];
                    s.execute(() -> activate(s, key, outcome));
                    outcomes.add(outcome);
                }
                CompletableFuture.allOf(outcomes.toArray(CompletableFuture[]::new)).whenComplete((all, never) -> {
                    int converted = 0;
                    List<String> stopped = new ArrayList<>();
                    for (int i = 0; i < keys.size(); i++) {
                        Outcome outcome = outcomes.get(i).join();
                        if (outcome == Outcome.CONVERTED) converted++;
                        if (outcome == Outcome.STOPPED) stopped.add(keys.get(i));
                    }
                    done.complete(new Converted(keys.size() < limit ? null : keys.getLast(), converted, List.copyOf(stopped)));
                });
            } catch (RuntimeException failure) {
                done.completeExceptionally(failure);
            }
        });
        return done;
    }

    public CompletableFuture<KeyStatus> keyStatus(String key) {
        Shard s = shards[shardOf(key)];
        CompletableFuture<KeyStatus> done = new CompletableFuture<>();
        s.execute(() -> done.complete(s.active.containsKey(key) ? new KeyStatus(KeyState.ACTIVE, "")
                : s.stopped.containsKey(key) ? new KeyStatus(KeyState.STOPPED, s.stopped.get(key).reason())
                : new KeyStatus(KeyState.IDLE, "")));
        return done;
    }

    /**
     * Continue a key from its saved state, also after a restart of the host. OK
     * does nothing if the key is running. DISCARD drops the oldest stored
     * message, and only if the key is stopped.
     */
    public CompletableFuture<Status> resume(String key, Resume how) {
        Objects.requireNonNull(how, "how");
        Shard s = shards[shardOf(key)];
        return onLane(s, Status.CLOSED, () -> {
            if (!s.runs()) return CompletableFuture.completedFuture(Status.NOT_OWNER);
            if (s.move != null) return CompletableFuture.completedFuture(Status.BUSY);
            if (s.stopped.containsKey(key) && how == Resume.DISCARD) {
                Active a = new Active(key, owner(s));
                DurableActorStore.Activation saved = activated(s, key);
                a.epoch = saved.epoch();
                a.state = saved.snapshot();
                a.pending.addAll(saved.inbox());
                if (!a.pending.isEmpty())
                    save(a, a.pending.peek(), a.state.codeGeneration(), a.state.encodedState(), List.of());
            }
            s.stopped.remove(key);
            if (store.exists(address(key))) activate(s, key);
            return CompletableFuture.completedFuture(Status.OK);
        });
    }

    /**
     * Run the stopped keys again that stopped on this node, each on its shard's
     * current owner. Meant for after a move to another version.
     *
     * @return how many there were
     */
    public CompletableFuture<Integer> retryStopped(String node) {
        node(node);
        AtomicLong retried = new AtomicLong();
        List<CompletableFuture<Status>> all = new ArrayList<>();
        for (Shard s : shards) all.add(onLane(s, Status.CLOSED, () -> {
            List<String> keys = new ArrayList<>();
            s.stopped.forEach((key, stop) -> { if (stop.node().equals(node)) keys.add(key); });
            for (String key : keys) {
                s.stopped.remove(key);
                activate(s, key);
            }
            retried.addAndGet(keys.size());
            return CompletableFuture.completedFuture(Status.OK);
        }));
        return CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).thenApply(done -> retried.intValue());
    }

    public int shardCount() { return shards.length; }

    public boolean hasStoppedKeys(int shard) { return !shards[shard].stopped.isEmpty(); }

    public NodeStats stats(String node) {
        Counts c = counts.get(node(node).name());
        return new NodeStats(c.saved.get(), c.stopped.get(), c.converted.get());
    }

    /**
     * How the table is doing. It counts what waits in the store, so ask every few seconds, not for
     * every message.
     *
     * @param keys how many of the stopped keys to name
     */
    public CompletableFuture<AttoDurableReportV1> report(int keys) {
        if (keys < 0) throw new IllegalArgumentException("keys must not be negative");
        return CompletableFuture.supplyAsync(() -> {
            DurableActorStore.Backlog waiting = store.backlog(tenant, domain, actorType);
            long active = 0, stopped = 0;
            List<AttoDurableReportV1.StoppedKey> first = new ArrayList<>();
            for (Shard s : shards) {
                active += s.running;
                Map<String, Stop> those = new java.util.TreeMap<>(s.stopped);
                stopped += those.size();
                those.entrySet().stream().limit(keys - first.size()).forEach(one -> first.add(new AttoDurableReportV1.StoppedKey(
                        one.getKey(), s.index, one.getValue().node(), one.getValue().reason())));
            }
            Map<String, NodeStats> did = new HashMap<>();
            counts.forEach((node, c) -> did.put(node, new NodeStats(c.saved.get(), c.stopped.get(), c.converted.get())));
            return new AttoDurableReportV1(actorType, shards().size(), active, stopped, List.copyOf(first), Map.copyOf(did),
                    waiting.messages(), waiting.outputs(), saves.read(), removalProblem);
        }, storage);
    }

    /**
     * Change the shard's owner once its running messages are saved. Messages are
     * still accepted meanwhile and run on the new owner. A message that never
     * ends holds the move up; {@link #takeOver} replaces it.
     */
    public CompletableFuture<Moved> move(int shard, String target, long expectedEpoch) {
        AttoKeyedActorShardsV1.Node to = node(target);
        Shard s = shards[shard];
        return onLane(s, new Moved(Status.CLOSED, 0), () -> {
            Moved refused = refusal(s, to, expectedEpoch);
            if (refused != null) return CompletableFuture.completedFuture(refused);
            if (s.placement.owner().equals(target))
                return CompletableFuture.completedFuture(new Moved(Status.OK, s.placement.epoch()));
            CompletableFuture<Moved> result = s.move = new CompletableFuture<>();
            s.moveTarget = to;
            s.placement = new AttoKeyedActorShardsV1.Placement(shard, s.placement.owner(), s.placement.epoch(), true);
            finishMoveIfQuiet(s);
            return result;
        });
    }

    private Moved refusal(Shard s, AttoKeyedActorShardsV1.Node to, long expectedEpoch) {
        long epoch = s.placement.epoch();
        if (isLeaving(to)) return new Moved(Status.BUSY, epoch);
        return expectedEpoch != epoch ? new Moved(Status.STALE_EPOCH, epoch)
                : s.move != null ? new Moved(Status.BUSY, epoch) : null;
    }

    /**
     * Whether the node is being removed. Refuses one that is gone. In this order:
     * a removal ends by forgetting the node and then the mark, so the other way
     * round could find the node, and then no mark any more.
     */
    private boolean isLeaving(AttoKeyedActorShardsV1.Node node) {
        if (leaving.contains(node.name())) return true;
        if (nodes.get(node.name()) != node) throw new IllegalArgumentException("unknown node " + node.name());
        return false;
    }

    private void finishMoveIfQuiet(Shard s) {
        for (Active a : s.active.values()) if (a.running) return;
        CompletableFuture<Moved> move = s.move;
        s.move = null;
        move.complete(new Moved(Status.OK, changeOwner(s, s.moveTarget)));
    }

    /**
     * Make {@code target} the owner now. Messages the old owner was running run
     * again on the new one, from the saved state. If the old owner is in fact
     * alive, it can no longer save or publish anything for them.
     */
    public CompletableFuture<Moved> takeOver(int shard, String target, long expectedEpoch) {
        AttoKeyedActorShardsV1.Node to = node(target);
        Shard s = shards[shard];
        return onLane(s, new Moved(Status.CLOSED, 0), () -> {
            if (isLeaving(to)) return CompletableFuture.completedFuture(new Moved(Status.BUSY, s.placement.epoch()));
            if (expectedEpoch != s.placement.epoch())
                return CompletableFuture.completedFuture(new Moved(Status.STALE_EPOCH, s.placement.epoch()));
            CompletableFuture<Moved> move = s.move;
            s.move = null;
            long epoch = changeOwner(s, to);
            if (move != null) move.complete(new Moved(Status.SUPERSEDED, epoch));
            return CompletableFuture.completedFuture(new Moved(Status.OK, epoch));
        });
    }

    /** Keys that have work start on the new owner now, the others with their next message. */
    private long changeOwner(Shard s, AttoKeyedActorShardsV1.Node to) {
        List<String> busy = new ArrayList<>();
        for (Active a : List.copyOf(s.active.values())) {
            retire(s, a);
            if (sharing != null || !a.pending.isEmpty()) busy.add(a.key);
        }
        long epoch = Math.addExact(s.placement.epoch(), 1);
        s.placement = new AttoKeyedActorShardsV1.Placement(s.index, to.name(), epoch, false);
        busy.addAll(s.afterMove);
        s.afterMove.clear();
        for (String key : busy) activate(s, key);
        return epoch;
    }

    /** Stop every actor. Accepted messages stay in the store. */
    @Override public void close() {
        closed = true;
        List<CompletableFuture<Void>> ends = new ArrayList<>();
        for (Shard s : shards) {
            CompletableFuture<Void> end = new CompletableFuture<>();
            s.execute(() -> complete(end, () -> {
                for (Active a : List.copyOf(s.active.values())) retire(s, a);
                if (s.move != null) s.move.complete(new Moved(Status.CLOSED, s.placement.epoch()));
                s.move = null;
                return null;
            }));
            ends.add(end);
        }
        CompletableFuture.allOf(ends.toArray(CompletableFuture[]::new)).join();
        if (sharing == null) return;
        try {
            sharing.store.leave(tenant, domain, actorType, sharing.process);
        } catch (IllegalStateException failure) {
            // the others wait for the end of the lease, then
        }
    }

    private <T> CompletableFuture<T> onLane(Shard s, T whenClosed, Supplier<CompletableFuture<T>> step) {
        CompletableFuture<T> done = new CompletableFuture<>();
        s.execute(() -> {
            if (closed) {
                done.complete(whenClosed);
                return;
            }
            try {
                step.get().whenComplete((value, failure) -> {
                    if (failure == null) done.complete(value);
                    else done.completeExceptionally(failure);
                });
            } catch (RuntimeException failure) {
                done.completeExceptionally(failure);
            }
        });
        return done;
    }

    private static <T> void complete(CompletableFuture<T> done, Supplier<T> step) {
        try {
            done.complete(step.get());
        } catch (RuntimeException failure) {
            done.completeExceptionally(failure);
        }
    }

    private AttoKeyedActorShardsV1.Node node(String name) {
        AttoKeyedActorShardsV1.Node node = nodes.get(Objects.requireNonNull(name, "target"));
        if (node == null) throw new IllegalArgumentException("unknown node " + name);
        return node;
    }

    private AttoKeyedActorShardsV1.Node owner(Shard s) { return nodes.get(s.placement.owner()); }

    private DurableActorStore.Address address(String key) {
        return new DurableActorStore.Address(tenant, domain, actorType, key);
    }

    private static void stop(ActorRuntime.ActorRef<Object> ref) {
        try {
            if (ref.isAlive()) ref.stop();
        } catch (RuntimeException alreadyGone) {
            // The runtime is closed or the actor ended first.
        }
    }

    /** A type letter, then the value: 8 bytes, big-endian, or UTF-8 text. */
    static byte[] encode(Object value) {
        Objects.requireNonNull(value, "message");
        if (value instanceof String text) {
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            return ByteBuffer.allocate(1 + utf8.length).put((byte) 'S').put(utf8).array();
        }
        if (value instanceof Long number) return ByteBuffer.allocate(9).put((byte) 'I').putLong(number).array();
        if (value instanceof Double number) return ByteBuffer.allocate(9).put((byte) 'D').putDouble(number).array();
        if (value instanceof Boolean flag) return new byte[]{'B', (byte) (flag ? 1 : 0)};
        throw new IllegalArgumentException("not a portable message: " + value.getClass().getName());
    }

    private static Object decode(byte[] bytes) {
        ByteBuffer in = ByteBuffer.wrap(bytes);
        byte type = in.get();
        return switch (type) {
            case 'S' -> new String(bytes, 1, bytes.length - 1, StandardCharsets.UTF_8);
            case 'I' -> in.getLong();
            case 'D' -> in.getDouble();
            case 'B' -> in.get() != 0;
            default -> throw new IllegalStateException("unknown stored message type " + type);
        };
    }

    /** Runs the initializer, keeps the state it produced, and handles no message. */
    private static final class Provisioner extends AttoDelegatingActorExecutorV1 {
        volatile byte[] initial;

        Provisioner(ActorRuntime.ActorCodeExecutor delegate) { super(delegate); }

        @Override public boolean lacksStorage(String type) { return false; }

        @Override ActorRuntime.ActorOwnedGuestState begin(
                String type, ActorRuntime.ActorContext<Object> context, Start start) throws Exception {
            var state = super.begin(type, context, start);
            initial = delegate.snapshotActorState(type, state, context);
            return state;
        }
        @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                            ActorRuntime.ActorContext<Object> context) { }
    }

    /** Starts from the saved state and hands the new state over at the end of each message. */
    private final class Turns extends AttoDelegatingActorExecutorV1 {
        private final Active active;

        Turns(Active active) {
            super(active.node.executor());
            this.active = active;
        }

        @Override public boolean lacksStorage(String type) { return false; }

        @Override ActorRuntime.ActorOwnedGuestState begin(
                String type, ActorRuntime.ActorContext<Object> context, Start start) throws Exception {
            byte[] saved = active.state.encodedState();
            try {
                Conversion conversion = active.conversion;
                if (conversion == null) return delegate.restoreActorState(type, saved, context);
                ActorRuntime.ActorOwnedGuestState state;
                if (conversion.downgrade() == null) {
                    state = delegate.migrateActorState(type, conversion.from(), saved, context);
                } else {
                    byte[] restorable = ActorRuntime.underCodeOf(conversion.downgrade(), context, under ->
                            conversion.downgrade().downgradeActorState(type, delegate.upgradeIdentity(type).stateDescriptor(), saved, under));
                    state = delegate.restoreActorState(type, restorable, context);
                }
                if (active.converting != null) active.nextState = delegate.snapshotActorState(type, state, context);
                return state;
            } catch (Exception failure) {
                active.startFailure = failure;
                throw failure;
            }
        }
        @Override public void receiveFinished(String type, ActorRuntime.ActorOwnedGuestState state,
                                              ActorRuntime.ActorContext<Object> context) throws Exception {
            active.nextState = delegate.snapshotActorState(type, state, context);
            context.runtime().emitCurrentActorOutput(active.turnEnd);
        }
        /** Leaving memory is not the end of a durable actor, so its teardown does not run. */
        @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                            ActorRuntime.ActorContext<Object> context) { }
    }
}
