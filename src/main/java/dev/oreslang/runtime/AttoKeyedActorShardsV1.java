package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One actor per key, placed by shard, with shards that can move between actor
 * runtimes ("nodes") in this process.
 *
 * <p>A key's shard is fixed: SHA-256 of its canonical
 * {@link VirtualActorAddressV1} address, reduced by {@link TheatreShardIndexV1}
 * (shared contract {@code stdlib/core/shard_route.atto}). A shard has one owner
 * node and a placement epoch, which grows on every change of owner. An actor
 * is started on its shard's owner by the first message to its key.</p>
 *
 * <p><b>Planned move.</b> {@link #move} parks new messages for the shard and
 * drains each actor. The drain is a hot upgrade to a generation that runs no
 * guest code: the runtime checkpoints the state on the actor's own turn and
 * hands back the unread mail in order. The target restores every actor before
 * the owner changes. Then unread mail, then parked messages, are delivered.
 * If any actor cannot drain or be restored, all of them resume on the old owner
 * and the epoch does not change.</p>
 *
 * <p><b>Takeover.</b> {@link #takeOver} is for an owner presumed dead. It does
 * not wait for the old actors, and their in-memory state is gone. Their keys
 * are {@link KeyState#LOST} and refuse messages until {@link #resetKey}, so
 * lost state is never silently replaced by fresh state. The old owner may in
 * fact still be running: anything it emits later carries a superseded epoch and
 * is discarded ({@link #staleOutputs}).</p>
 *
 * <p>Messages are {@code Long}, {@code Double}, {@code Boolean} or
 * {@code String}: other values may be tied to one runtime. Outputs reach the
 * sink in order per key, one at a time and under the shard's monitor, so the
 * epoch check and the delivery are one step. The sink must be short and must
 * not wait for another thread that uses this table.</p>
 *
 * <p><b>Threads.</b> The table has none of its own. Moves and output delivery
 * run as short turns on the VM's CONTROL pool, which may have a single carrier.
 * Each kind keeps its own order, and they take turns, so a busy shard cannot
 * hold up a move.</p>
 *
 * <p>Not provided: owners in other processes, failure detection, consensus on
 * placement, durable state, moving actors that own child actors, and shard
 * moves that also change the actor's code or state schema. Host use only.</p>
 */
public final class AttoKeyedActorShardsV1 implements AutoCloseable {
    public static final int MAX_SHARDS = 65_536;
    /** Outputs of one actor forwarded in one CONTROL turn. */
    private static final int OUTPUT_BATCH = 256;
    private static final Duration DEFAULT_DRAIN_DEADLINE = Duration.ofSeconds(30);

    public enum Status {
        OK,
        /** The caller's placement epoch is not the shard's current one. */
        STALE_EPOCH,
        /** A move of this shard is in progress. */
        BUSY,
        /** The actor's mailbox, or the shard's parking queue, is full. Nothing was accepted. */
        BACKPRESSURE,
        /** The key's actor crashed or its state was lost; see {@link #resetKey}. */
        KEY_UNAVAILABLE,
        /** The move was undone; the old owner still serves the shard. */
        ROLLED_BACK,
        CLOSED
    }

    public enum KeyState { INACTIVE, ACTIVE, CRASHED, LOST }

    /** An actor runtime and this actor type's code linked into it. */
    public record Node(String name, ActorRuntime actors, ActorRuntime.ActorCodeExecutor executor) {
        public Node {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(actors, "actors");
            Objects.requireNonNull(executor, "executor");
        }
    }

    public record Placement(int shard, String owner, long epoch, boolean moving) { }

    /** @param actors actors now on the target; {@code detail} explains a move that was not OK */
    public record Move(Status status, long epoch, int actors, String detail) { }

    @FunctionalInterface
    public interface OutputSink {
        void accept(String key, long epoch, Object value);
    }

    private record Mail(String key, Object value) { }

    /** One incarnation. Mutable fields are guarded by the shard monitor. */
    private static final class Activation {
        final Shard shard;
        final String key;
        final Node node;
        final long epoch;
        ActorRuntime.ActorRef<Object> ref;
        /** How a moved actor began; null for one started by a message. */
        RestoredExecutor restored;
        /** Every output has been passed to the sink or discarded. */
        final CompletableFuture<Void> drained = new CompletableFuture<>();
        /** Set while the table itself is stopping this incarnation. */
        boolean retiring;

        Activation(Shard shard, String key, Node node, long epoch) {
            this.shard = shard;
            this.key = key;
            this.node = node;
            this.epoch = epoch;
        }
    }

    private static final class Shard {
        final int index;
        Node owner;
        long epoch = 1;
        boolean moving;
        final Map<String, Activation> active = new HashMap<>();
        final Map<String, KeyState> unavailable = new HashMap<>();
        /** Accepted messages not yet in a mailbox. While non-empty, new messages queue behind them. */
        final Deque<Mail> parked = new ArrayDeque<>();
        boolean flushScheduled;

        Shard(int index, Node owner) {
            this.index = index;
            this.owner = owner;
        }
    }

    /** What the drained source actor left behind. */
    private static final class Handoff {
        final Activation source;
        final List<Object> unread = Collections.synchronizedList(new ArrayList<>());
        volatile byte[] checkpoint;
        /** Null once the source is drained; otherwise why it is not. */
        String refusal = "not drained";
        boolean terminated;

        Handoff(Activation source) { this.source = source; }
    }

    private final String domain;
    private final String actorType;
    private final ActorRuntime.ActorKind kind;
    private final IsolatePolicy policy;
    private final int parkedCapacity;
    private final Duration drainDeadline;
    private final OutputSink sink;
    private final Map<String, Node> nodes = new HashMap<>();
    private final Shard[] shards;
    private final ActorRuntime.ControlDispatcher dispatcher;
    /** Steps of moves. Separate from outputs, so a busy shard cannot hold up a move. */
    private final Lane moves = new Lane();
    private final Lane outputs = new Lane();
    private final java.util.concurrent.atomic.AtomicLong staleOutputs = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong undeliverable = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean closed;

    /**
     * Shards start spread over {@code nodes} in order, at epoch 1. Every node
     * must run the same code for {@code actorType}.
     *
     * @param control        the host VM's CONTROL pool; it must outlive the table
     * @param domain         namespace of the keys, part of their identity
     * @param parkedCapacity most messages accepted per shard while it moves
     */
    public AttoKeyedActorShardsV1(ActorRuntime.ControlDispatcher control, String domain, String actorType,
                                  ActorRuntime.ActorKind kind, IsolatePolicy policy, int shardCount,
                                  int parkedCapacity, List<Node> nodes, OutputSink sink) {
        this(control, domain, actorType, kind, policy, shardCount, parkedCapacity, nodes, sink,
                DEFAULT_DRAIN_DEADLINE);
    }

    public AttoKeyedActorShardsV1(ActorRuntime.ControlDispatcher control, String domain, String actorType, ActorRuntime.ActorKind kind,
                                  IsolatePolicy policy, int shardCount, int parkedCapacity,
                                  List<Node> nodes, OutputSink sink, Duration drainDeadline) {
        this.dispatcher = Objects.requireNonNull(control, "control");
        this.domain = Objects.requireNonNull(domain, "domain");
        this.actorType = Objects.requireNonNull(actorType, "actorType");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.drainDeadline = Objects.requireNonNull(drainDeadline, "drainDeadline");
        if (shardCount < 1 || shardCount > MAX_SHARDS) throw new IllegalArgumentException("shard count " + shardCount);
        if (parkedCapacity < 1) throw new IllegalArgumentException("parked capacity " + parkedCapacity);
        if (nodes.isEmpty()) throw new IllegalArgumentException("at least one node is required");
        this.parkedCapacity = parkedCapacity;
        ActorRuntime.SourceUpgradeIdentity first = nodes.get(0).executor().upgradeIdentity(actorType);
        for (Node node : nodes) {
            if (this.nodes.putIfAbsent(node.name(), node) != null)
                throw new IllegalArgumentException("duplicate node " + node.name());
            if (!first.equals(node.executor().upgradeIdentity(actorType)))
                throw new IllegalArgumentException("node " + node.name() + " runs different code for " + actorType);
        }
        this.shards = new Shard[shardCount];
        for (int i = 0; i < shardCount; i++) shards[i] = new Shard(i, nodes.get(i % nodes.size()));
    }

    /** Steps run one at a time, in order, each as one turn on the CONTROL pool. */
    private final class Lane {
        private static final long MAX_RETRY_MILLIS = 1000;
        /** Guarded by itself, as is {@link #scheduled}. */
        private final Deque<Runnable> steps = new ArrayDeque<>();
        private boolean scheduled;

        void execute(Runnable step) {
            synchronized (steps) {
                if (closed) return; // placement is final and outputs are no longer forwarded
                steps.add(step);
                if (scheduled) return;
                scheduled = true;
            }
            dispatch(1);
        }

        /** A full CONTROL pool delays the lane; it never loses a step. */
        private void dispatch(long retryMillis) {
            AtomicBoolean entered = new AtomicBoolean();
            OresFuture<Void> admitted;
            try {
                admitted = dispatcher.execute(() -> {
                    if (entered.compareAndSet(false, true)) turn();
                });
            } catch (RejectedExecutionException full) {
                retry(retryMillis);
                return;
            }
            admitted.whenCompleteRuntime((ignored, failure) -> {
                if (failure != null && entered.compareAndSet(false, true)) retry(retryMillis);
            });
        }

        private void retry(long millis) {
            if (!closed) ActorUpgrade.TIMERS.schedule(
                    () -> dispatch(Math.min(millis * 2, MAX_RETRY_MILLIS)), millis, TimeUnit.MILLISECONDS);
        }

        private void turn() {
            Runnable step;
            synchronized (steps) { step = steps.poll(); }
            try {
                if (step != null) step.run();
            } catch (Throwable failure) { // e.g. the host's sink; later steps still run
                Thread thread = Thread.currentThread();
                thread.getUncaughtExceptionHandler().uncaughtException(thread, failure);
            } finally {
                boolean more;
                synchronized (steps) { more = scheduled = !steps.isEmpty(); }
                if (more) dispatch(1);
            }
        }

        void clear() {
            synchronized (steps) { steps.clear(); }
        }
    }

    /** The key's shard. Throws IllegalArgumentException for a key that is not a canonical identity. */
    public int shardOf(String key) { return shardOf(domain, actorType, key, shards.length); }

    static int shardOf(String domain, String actorType, String key, int shardCount) {
        String address = VirtualActorAddressV1.encode(
                new VirtualActorActivationRegistry.Identity(domain, actorType, key));
        try {
            return TheatreShardIndexV1.from_digest(MessageDigest.getInstance("SHA-256")
                    .digest(address.getBytes(StandardCharsets.UTF_8)), shardCount);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public Placement placement(int shard) {
        Shard s = shards[shard];
        synchronized (s) { return new Placement(shard, s.owner.name(), s.epoch, s.moving); }
    }

    public KeyState keyState(String key) {
        Shard s = shards[shardOf(key)];
        synchronized (s) {
            if (s.active.containsKey(key)) return KeyState.ACTIVE;
            return s.unavailable.getOrDefault(key, KeyState.INACTIVE);
        }
    }

    /** Outputs discarded because their actor no longer owned its key. */
    public long staleOutputs() { return staleOutputs.get(); }

    /** Accepted messages dropped because their key became unavailable before delivery. */
    public long undeliverable() { return undeliverable.get(); }

    /** Send to the key's actor wherever it is now, starting it if necessary. OK means accepted once, in order. */
    public Status tell(String key, Object message) { return tell(key, message, 0); }

    /** As {@link #tell(String, Object)}, but only if the caller's cached placement is still current. */
    public Status tellAt(String key, Object message, long placementEpoch) {
        if (placementEpoch < 1) return Status.STALE_EPOCH;
        return tell(key, message, placementEpoch);
    }

    private Status tell(String key, Object message, long expectedEpoch) {
        Objects.requireNonNull(message, "message");
        if (!(message instanceof Long || message instanceof Double
                || message instanceof Boolean || message instanceof String))
            throw new IllegalArgumentException("not a portable message: " + message.getClass().getName());
        Shard s = shards[shardOf(key)];
        synchronized (s) {
            if (closed) return Status.CLOSED;
            if (expectedEpoch != 0 && expectedEpoch != s.epoch) return Status.STALE_EPOCH;
            if (s.unavailable.containsKey(key)) return Status.KEY_UNAVAILABLE;
            if (s.moving || !s.parked.isEmpty()) {
                if (s.parked.size() >= parkedCapacity) return Status.BACKPRESSURE;
                s.parked.add(new Mail(key, message));
                return Status.OK;
            }
            return deliver(s, key, message);
        }
    }

    /** Holds the shard monitor; the shard is not moving. */
    private Status deliver(Shard s, String key, Object message) {
        if (s.unavailable.containsKey(key)) return Status.KEY_UNAVAILABLE;
        Activation activation = s.active.get(key);
        if (activation == null) {
            activation = start(new Activation(s, key, s.owner, s.epoch));
            s.active.put(key, activation);
        }
        try {
            activation.ref.send(message);
            return Status.OK;
        } catch (ActorRuntime.ActorMailboxFullException full) {
            return Status.BACKPRESSURE;
        } catch (IllegalStateException ended) {
            if (activation.ref.isAlive()) throw ended;
            return Status.KEY_UNAVAILABLE; // recorded as CRASHED once its last outputs are out
        }
    }

    /** Spawns; does not run guest code on this thread. */
    private Activation start(Activation activation) {
        activation.ref = activation.node.actors().spawnKeyedCodeActor(
                kind, policy, activation.node.executor(), actorType);
        outputs.execute(() -> pump(activation));
        return activation;
    }

    /**
     * Pass outputs on until the stream ends. Waits
     * asynchronously for one output, then takes what else is ready, since a
     * move cannot finish before the old owner's outputs are through.
     */
    private void pump(Activation activation) {
        ActorRuntime.ActorOutputStream<Object> stream = activation.ref.outputs();
        stream.next().whenCompleteRuntime((step, failure) -> outputs.execute(() -> {
            if (failure != null || step.done()) {
                synchronized (activation.shard) {
                    if (!activation.retiring) crashed(activation.shard, activation);
                }
                activation.drained.complete(null);
                return;
            }
            try {
                forward(activation, step.value());
                for (int i = 1; i < OUTPUT_BATCH; i++) {
                    var ready = stream.tryNext();
                    if (ready.isEmpty()) break;
                    forward(activation, ready.get());
                }
            } finally {
                pump(activation); // also reports a stream that ended with a failure
            }
        }));
    }

    private void forward(Activation activation, ActorRuntime.ActorOutput<Object> output) {
        synchronized (activation.shard) {
            if (activation.epoch == activation.shard.epoch) {
                sink.accept(activation.key, activation.epoch, output.value());
            } else {
                staleOutputs.incrementAndGet();
            }
        }
    }

    /** Holds the shard monitor. */
    private void crashed(Shard s, Activation activation) {
        if (s.active.remove(activation.key, activation)) s.unavailable.put(activation.key, KeyState.CRASHED);
    }

    /**
     * Let a crashed or lost key start again with fresh state. OK also when the
     * key was available already; BUSY while its actor is still ending.
     */
    public Status resetKey(String key) {
        Shard s = shards[shardOf(key)];
        synchronized (s) {
            if (closed) return Status.CLOSED;
            Activation ending = s.active.get(key);
            if (s.moving || ending != null && !ending.ref.isAlive()) return Status.BUSY;
            s.unavailable.remove(key);
            return Status.OK;
        }
    }

    /**
     * Make {@code target} the owner now, without the old owner's cooperation.
     * Every actor the shard had is lost; see the class comment.
     */
    public Move takeOver(int shard, String target, long expectedEpoch) {
        Node to = node(target);
        Shard s = shards[shard];
        List<Activation> abandoned;
        long epoch;
        synchronized (s) {
            if (closed) return new Move(Status.CLOSED, s.epoch, 0, "closed");
            if (expectedEpoch != s.epoch) return new Move(Status.STALE_EPOCH, s.epoch, 0, "current epoch " + s.epoch);
            if (s.moving) return new Move(Status.BUSY, s.epoch, 0, "shard is moving");
            s.epoch = epoch = Math.addExact(s.epoch, 1);
            s.owner = to;
            abandoned = new ArrayList<>(s.active.values());
            for (Activation activation : abandoned) {
                activation.retiring = true;
                s.unavailable.put(activation.key, KeyState.LOST);
            }
            s.active.clear();
        }
        // Best effort: a dead owner cannot hear this, and correctness does not depend on it.
        control(() -> abandoned.forEach(this::stop));
        return new Move(Status.OK, epoch, 0, abandoned.size() + " actors lost");
    }

    /** Move a shard, its live actors, their state and their unread mail to {@code target}. */
    public CompletableFuture<Move> move(int shard, String target, long expectedEpoch) {
        Node to = node(target);
        Shard s = shards[shard];
        List<Handoff> handoffs = new ArrayList<>();
        synchronized (s) {
            Status refused = closed ? Status.CLOSED : expectedEpoch != s.epoch ? Status.STALE_EPOCH
                    : s.moving || !s.parked.isEmpty() ? Status.BUSY : null;
            if (refused != null)
                return CompletableFuture.completedFuture(new Move(refused, s.epoch, 0, "epoch " + s.epoch));
            if (s.owner == to)
                return CompletableFuture.completedFuture(new Move(Status.OK, s.epoch, s.active.size(), "already there"));
            s.moving = true;
            for (Activation activation : s.active.values()) handoffs.add(new Handoff(activation));
        }
        CompletableFuture<Move> result = new CompletableFuture<>();
        control(() -> all(handoffs.stream().map(this::drain).toList())
                .thenRun(() -> control(() -> restore(s, to, handoffs, result))));
        return result;
    }

    private Node node(String name) {
        Node node = nodes.get(Objects.requireNonNull(name, "target"));
        if (node == null) throw new IllegalArgumentException("unknown node " + name);
        return node;
    }

    private static CompletableFuture<Void> all(List<CompletableFuture<Void>> parts) {
        return CompletableFuture.allOf(parts.toArray(CompletableFuture[]::new));
    }

    /** Completes, never exceptionally, once the source is drained or has refused. */
    private CompletableFuture<Void> drain(Handoff handoff) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        try {
            handoff.source.ref.upgrade(ActorUpgrade
                            .source_checkpoint(new HandedOffExecutor(handoff))
                            .drain_deadline(drainDeadline)
                            .handOffQueued(mail -> handoff.unread.add(mail.value())))
                    .whenCompleteRuntime((result, failure) -> control(() -> {
                        if (failure == null && result.outcome() == ActorUpgrade.Outcome.COMMITTED) {
                            handoff.refusal = null;
                            // It runs no guest code now. Stop it and wait for the outputs it sent before.
                            synchronized (handoff.source.shard) { handoff.source.retiring = true; }
                            stop(handoff.source);
                            handoff.source.drained.thenRun(() -> done.complete(null));
                            return;
                        }
                        handoff.terminated = failure == null
                                && result.outcome() == ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED;
                        handoff.refusal = failure != null ? failure.toString()
                                : (result.outcome() + " " + result.failureType()).strip();
                        settleRefusal(handoff, done);
                    }));
        } catch (RuntimeException refused) {
            handoff.terminated = !handoff.source.ref.isAlive();
            handoff.refusal = refused.toString();
            settleRefusal(handoff, done);
        }
        return done;
    }

    /** A crashed source first delivers its last outputs, which also records the crash. */
    private static void settleRefusal(Handoff handoff, CompletableFuture<Void> done) {
        if (handoff.terminated) handoff.source.drained.thenRun(() -> done.complete(null));
        else done.complete(null);
    }

    /** Every source is drained or has refused. Start the drained ones on the target, if all could drain. */
    private void restore(Shard s, Node to, List<Handoff> handoffs, CompletableFuture<Move> result) {
        // An actor that crashed on its own has nothing to move and does not block the others.
        List<Handoff> drained = handoffs.stream().filter(h -> h.refusal == null).toList();
        String refusal = handoffs.stream().filter(h -> h.refusal != null && !h.terminated)
                .map(h -> h.source.key + ": " + h.refusal).findFirst().orElse(null);
        if (refusal != null) {
            resumeOnSource(s, drained, refusal, result);
            return;
        }
        List<Activation> started = new ArrayList<>();
        // The epoch these actors will own, if the move commits.
        long epoch = Math.addExact(placement(s.index).epoch(), 1);
        restoreAll(s, drained, to, epoch, started).whenComplete((ignored, failure) -> control(() -> {
            if (failure != null) {
                for (Activation activation : started) {
                    synchronized (s) { activation.retiring = true; }
                    stop(activation);
                }
                resumeOnSource(s, drained, "restore failed: " + failure, result);
                return;
            }
            finish(s, to, epoch, drained, started);
            result.complete(new Move(Status.OK, epoch, started.size(), ""));
        }));
    }

    /** The old owner never lost the shard, so its epoch stands. */
    private void resumeOnSource(Shard s, List<Handoff> drained, String why, CompletableFuture<Move> result) {
        Placement placement = placement(s.index);
        Node owner = nodes.get(placement.owner());
        List<Activation> started = new ArrayList<>();
        restoreAll(s, drained, owner, placement.epoch(), started).whenComplete((ignored, failure) -> control(() -> {
            // An actor that cannot be restored here either ends as CRASHED through its output stream.
            finish(s, owner, placement.epoch(), drained, started);
            result.complete(new Move(Status.ROLLED_BACK, placement.epoch(), 0, why));
        }));
    }

    /** Fails if any actor could not be restored, after all have settled. */
    private CompletableFuture<Void> restoreAll(Shard s, List<Handoff> drained, Node node, long epoch,
                                               List<Activation> started) {
        List<CompletableFuture<Void>> ready = new ArrayList<>();
        for (Handoff h : drained) {
            Activation activation = new Activation(s, h.source.key, node, epoch);
            activation.restored = new RestoredExecutor(node.executor(), h.checkpoint);
            try {
                activation.ref = node.actors().spawnKeyedCodeActor(kind, policy, activation.restored, actorType);
            } catch (RuntimeException refused) {
                ready.add(CompletableFuture.failedFuture(refused));
                continue;
            }
            started.add(activation);
            CompletableFuture<Void> one = new CompletableFuture<>();
            activation.ref.ready().whenCompleteRuntime((ignored, failure) -> {
                if (failure == null) one.complete(null);
                else one.completeExceptionally(failure);
            });
            ready.add(one);
        }
        return all(ready);
    }

    /** Publish the owner, epoch and actors together, then deliver what waited. */
    private void finish(Shard s, Node owner, long epoch, List<Handoff> drained, List<Activation> started) {
        synchronized (s) {
            Set<String> restored = new HashSet<>();
            for (Handoff h : drained) s.active.remove(h.source.key, h.source);
            for (Activation activation : started) {
                activation.restored.owning = true;
                s.active.put(activation.key, activation);
                restored.add(activation.key);
            }
            for (Handoff h : drained)
                if (!restored.contains(h.source.key)) s.unavailable.put(h.source.key, KeyState.CRASHED);
            s.owner = owner;
            s.epoch = epoch;
            // Unread mail was accepted before anything parked.
            for (int i = drained.size() - 1; i >= 0; i--) {
                Handoff h = drained.get(i);
                for (int m = h.unread.size() - 1; m >= 0; m--) s.parked.addFirst(new Mail(h.source.key, h.unread.get(m)));
            }
            s.moving = false;
            flush(s);
        }
        // Only now: an actor's outputs are judged by the epoch just published.
        for (Activation activation : started) pump(activation);
    }

    /** Holds the shard monitor. A full mailbox delays the rest of the shard, which keeps every key in order. */
    private void flush(Shard s) {
        while (!s.parked.isEmpty()) {
            Mail mail = s.parked.peek();
            Status status;
            try {
                status = deliver(s, mail.key(), mail.value());
            } catch (RuntimeException refused) { // e.g. the node cannot start another actor
                s.unavailable.putIfAbsent(mail.key(), KeyState.CRASHED);
                status = Status.KEY_UNAVAILABLE;
            }
            if (status == Status.BACKPRESSURE) {
                if (!s.flushScheduled && !closed) {
                    s.flushScheduled = true;
                    ActorUpgrade.TIMERS.schedule(() -> control(() -> {
                        synchronized (s) {
                            s.flushScheduled = false;
                            if (!closed && !s.moving) flush(s);
                        }
                    }), 1, TimeUnit.MILLISECONDS);
                }
                return;
            }
            if (status != Status.OK) undeliverable.incrementAndGet();
            s.parked.remove();
        }
    }

    private void stop(Activation activation) {
        try {
            if (activation.ref.isAlive()) activation.ref.stop();
        } catch (RuntimeException alreadyGone) {
            // The runtime is closed or the actor ended first.
        }
    }

    private void control(Runnable step) { moves.execute(step); }

    /**
     * Stop accepting messages and stop every actor. Outputs not yet forwarded
     * are discarded. Refused while a shard is moving.
     */
    @Override public void close() {
        List<Activation> live = new ArrayList<>();
        closed = true; // first, so no move can start behind the check
        for (Shard s : shards) {
            synchronized (s) {
                if (!s.moving) continue;
            }
            closed = false;
            throw new IllegalStateException("shard " + s.index + " is moving");
        }
        for (Shard s : shards) {
            synchronized (s) {
                for (Activation activation : s.active.values()) {
                    activation.retiring = true;
                    live.add(activation);
                }
                s.active.clear();
            }
        }
        moves.clear();
        outputs.clear();
        live.forEach(this::stop);
    }

    /** An actor that begins from a checkpoint instead of its initializer and {@code on_start}. */
    private static final class RestoredExecutor extends AttoDelegatingActorExecutorV1 {
        private byte[] checkpoint;
        /** False until the move commits: an actor that never owned its key must not run guest teardown. */
        volatile boolean owning;

        RestoredExecutor(ActorRuntime.ActorCodeExecutor delegate, byte[] checkpoint) {
            super(delegate);
            this.checkpoint = checkpoint.clone();
        }

        @Override ActorRuntime.ActorOwnedGuestState begin(
                String type, ActorRuntime.ActorContext<Object> context, Start start) throws Exception {
            byte[] once = checkpoint;
            checkpoint = null;
            return delegate.restoreActorState(type, Objects.requireNonNull(once, "checkpoint already used"), context);
        }
        @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                            ActorRuntime.ActorContext<Object> context) throws Exception {
            if (owning) delegate.tearDownActor(type, state, context);
        }
    }

    /**
     * The last generation of a moved actor. Its state now lives elsewhere, so
     * it keeps the checkpoint for the table and runs no guest code, teardown
     * included.
     */
    private static final class HandedOffExecutor extends AttoDelegatingActorExecutorV1 {
        /** Keeps the actor's receive policy: the runtime refuses an upgrade that changes it. */
        private record Moved(ActorRuntime.ActorId ownerActorId, boolean serialReceive, boolean reentrantSourceReceive)
                implements ActorRuntime.ActorOwnedGuestState { }

        private final Handoff handoff;

        HandedOffExecutor(Handoff handoff) {
            super(handoff.source.node.executor());
            this.handoff = handoff;
        }

        @Override public ActorRuntime.ActorOwnedGuestState restoreActorState(
                String type, byte[] snapshot, ActorRuntime.ActorContext<Object> context) throws Exception {
            // The target could not read them, and the source must not stop for nothing.
            if (context.upgradeReferences().map(references -> !references.isEmpty()).orElse(false))
                throw new IllegalArgumentException("an actor that holds an ActorRef cannot move to another shard owner");
            var state = super.restoreActorState(type, snapshot.clone(), context);
            Moved moved;
            try {
                moved = new Moved(state.ownerActorId(), state.serialReceive(), state.reentrantSourceReceive());
            } finally {
                state.releaseState();
            }
            handoff.checkpoint = snapshot;
            return moved;
        }
        @Override ActorRuntime.ActorOwnedGuestState begin(
                String type, ActorRuntime.ActorContext<Object> context, Start start) {
            throw new IllegalStateException("a handed-off actor is never started");
        }
        @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                           ActorRuntime.ActorInboxMail<Object> mail,
                                           ActorRuntime.ActorContext<Object> context) {
            throw new IllegalStateException("actor has moved; the table is its only sender");
        }
        @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                            ActorRuntime.ActorContext<Object> context) { }
        @Override public void onChildFailure(String type, ActorRuntime.ActorOwnedGuestState state,
                                             ActorRuntime.ActorFailureNotice notice,
                                             ActorRuntime.ActorContext<Object> context) {
            throw new IllegalStateException("a handed-off actor has no children");
        }
        @Override public byte[] snapshotActorState(String type, ActorRuntime.ActorOwnedGuestState state,
                                                   ActorRuntime.ActorContext<Object> context) {
            throw new IllegalStateException("a handed-off actor has no state");
        }
    }
}
