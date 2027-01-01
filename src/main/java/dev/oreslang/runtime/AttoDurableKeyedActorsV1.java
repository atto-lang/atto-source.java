package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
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
 * <p>Not provided: output from {@code on_start}, mail sent straight to another
 * actor (it is not held back or saved), state schema changes, and choosing
 * owners. Host use only.</p>
 */
public final class AttoDurableKeyedActorsV1 implements AutoCloseable {
    public enum Status {
        /** The message is stored and will run. */
        OK,
        /** This delivery ID was already accepted, with the same contents. */
        DUPLICATE,
        /** The caller's placement epoch is not the shard's current one. */
        STALE_EPOCH,
        /** A move of this shard is in progress. */
        BUSY,
        /** The move was replaced by a takeover. */
        SUPERSEDED,
        CLOSED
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
        final Deque<DurableActorStore.Inbound> pending = new ArrayDeque<>();
        final List<Object> outputs = new ArrayList<>();
        ActorRuntime.ActorRef<Object> ref;
        boolean running;
        boolean retired;
        /** Written by the actor before it emits {@link #turnEnd}. */
        volatile byte[] nextState;

        Active(String key, AttoKeyedActorShardsV1.Node node) {
            this.key = key;
            this.node = node;
        }
    }

    /** Everything about a shard happens on its lane, one step at a time, so it needs no lock. */
    private final class Shard {
        final int index;
        volatile AttoKeyedActorShardsV1.Placement placement;
        final Map<String, Active> active = new HashMap<>();
        final Map<String, String> stopped = new HashMap<>();
        /** Messages, in order, that wait for their key's first state. */
        final Map<String, List<Consumer<RuntimeException>>> provisioning = new HashMap<>();
        CompletableFuture<Moved> move;
        AttoKeyedActorShardsV1.Node moveTarget;

        private final Deque<Runnable> steps = new ArrayDeque<>();
        private boolean scheduled;

        Shard(int index, String owner) {
            this.index = index;
            this.placement = new AttoKeyedActorShardsV1.Placement(index, owner, 1, false);
        }

        void execute(Runnable step) {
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
    private final Map<String, AttoKeyedActorShardsV1.Node> nodes = new HashMap<>();
    private final Shard[] shards;
    /** Saved state can be read by any code with the same state schema. */
    private final String schema;
    private volatile boolean closed;

    /**
     * Shards start spread over {@code nodes} in order, at epoch 1. Every node
     * must run the same code for {@code actorType}.
     *
     * @param storage runs blocking storage calls and the sink; it must outlive the table
     */
    public AttoDurableKeyedActorsV1(DurableActorStore store, Executor storage, String tenant, String domain,
                                    String actorType, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                                    int shardCount, List<AttoKeyedActorShardsV1.Node> nodes, OutputSink sink) {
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
        ActorRuntime.SourceUpgradeIdentity code = nodes.get(0).executor().upgradeIdentity(actorType);
        this.schema = "state:" + code.stateSchemaSha256();
        for (AttoKeyedActorShardsV1.Node node : nodes) {
            if (this.nodes.putIfAbsent(node.name(), node) != null)
                throw new IllegalArgumentException("duplicate node " + node.name());
            if (!code.equals(node.executor().upgradeIdentity(actorType)))
                throw new IllegalArgumentException("node " + node.name() + " runs different code for " + actorType);
        }
        this.shards = new Shard[shardCount];
        for (int i = 0; i < shardCount; i++) shards[i] = new Shard(i, nodes.get(i % nodes.size()).name());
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
     */
    public CompletableFuture<Status> tell(String key, String deliveryId, Object message) {
        DurableActorStore.Inbound mail = new DurableActorStore.Inbound(deliveryId, encode(message));
        Shard s = shards[shardOf(key)];
        return onLane(s, Status.CLOSED, () -> {
            if (!s.provisioning.containsKey(key) && (s.active.containsKey(key) || store.exists(address(key))))
                return CompletableFuture.completedFuture(accept(s, key, mail));
            CompletableFuture<Status> done = new CompletableFuture<>();
            boolean first = !s.provisioning.containsKey(key);
            s.provisioning.computeIfAbsent(key, k -> new ArrayList<>()).add(failure -> complete(done, () -> {
                if (failure != null) throw failure;
                return accept(s, key, mail);
            }));
            if (first) provision(s, key);
            return done;
        });
    }

    private Status accept(Shard s, String key, DurableActorStore.Inbound mail) {
        boolean fresh = store.enqueue(address(key), mail);
        Active active = s.active.get(key);
        // An activation reads the whole stored inbox, so only a live one is told.
        if (active == null) {
            activate(s, key);
        } else if (fresh) {
            active.pending.add(mail);
            next(s, active);
        }
        return fresh ? Status.OK : Status.DUPLICATE;
    }

    /** Run the initializer and {@code on_start} once in this key's life, and save the result as its first state. */
    private void provision(Shard s, String key) {
        Provisioner provisioner = new Provisioner(owner(s).executor());
        ActorRuntime.ActorRef<Object> ref;
        try {
            ref = owner(s).actors().spawnCodeActor(kind, policy, provisioner, actorType);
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
                // If another owner was first, its state stands.
                store.bootstrap(address(key), new DurableActorStore.Snapshot(0, 0, schema, 0, provisioner.initial));
            } catch (RuntimeException caught) {
                refused = caught;
            }
            provisioned(s, key, refused);
        }));
    }

    private void provisioned(Shard s, String key, RuntimeException failure) {
        for (Consumer<RuntimeException> waiting : s.provisioning.remove(key)) waiting.accept(failure);
    }

    /** Send what the last owner left unsent, then start the actor if a message is waiting. */
    private void activate(Shard s, String key) {
        if (closed || s.move != null || s.active.containsKey(key) || s.stopped.containsKey(key)) return;
        Active a = new Active(key, owner(s));
        try {
            DurableActorStore.Activation saved = store.activate(address(key));
            if (!saved.snapshot().codeGeneration().equals(schema))
                throw new IllegalStateException("saved by a version with another state schema");
            a.epoch = saved.epoch();
            a.state = saved.snapshot();
            a.pending.addAll(saved.inbox());
            s.active.put(key, a);
            for (DurableActorStore.Outbound output : saved.pendingOutbox()) deliver(a, output);
            if (a.pending.isEmpty()) {
                retire(s, a);
                store.hibernate(address(key), a.epoch);
                return;
            }
            a.ref = a.node.actors().spawnCodeActor(kind, policy, new Turns(a), actorType);
        } catch (RuntimeException failure) {
            stopKey(s, a, failure.toString());
            return;
        }
        pump(s, a);
        next(s, a);
    }

    /** Give the actor its next message, if it is free. */
    private void next(Shard s, Active a) {
        if (a.running || a.retired || s.move != null || a.pending.isEmpty()) return;
        try {
            a.running = true;
            a.ref.send(decode(a.pending.peek().payload()));
        } catch (RuntimeException failure) {
            stopKey(s, a, failure.toString());
        }
    }

    /** Collect the turn's outputs until its end marker, which the actor always emits last. */
    private void pump(Shard s, Active a) {
        a.ref.outputs().next().whenCompleteRuntime((step, failure) -> s.execute(() -> {
            if (a.retired) return;
            if (failure != null || step.done()) {
                stopKey(s, a, "actor ended" + (failure == null ? "" : ": " + failure));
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
            save(a, mail, a.nextState, outgoing);
            a.outputs.clear();
            a.running = false;
            for (DurableActorStore.Outbound output : outgoing) deliver(a, output);
        } catch (RuntimeException failure) {
            // The commit may still have happened. Only a new activation can tell.
            stopKey(s, a, failure.toString());
            return;
        }
        if (s.move != null) finishMoveIfQuiet(s);
        else next(s, a);
    }

    private void save(Active a, DurableActorStore.Inbound mail, byte[] state, List<DurableActorStore.Outbound> outgoing) {
        DurableActorStore.Snapshot next = new DurableActorStore.Snapshot(a.state.formatVersion(),
                a.state.stateSchemaVersion(), a.state.codeGeneration(), a.state.stateVersion() + 1, state);
        store.commitTurn(new DurableActorStore.Turn(
                address(a.key), a.epoch, a.state.stateVersion(), mail.deliveryId(), next, outgoing));
        a.state = next;
        a.pending.remove();
    }

    /** If the sink fails, the output stays in the store for the next activation. */
    private void deliver(Active a, DurableActorStore.Outbound output) {
        sink.accept(a.key, output.intentId(), decode(output.payload()));
        if (!store.acknowledge(address(a.key), a.epoch, output.intentId(), "delivered"))
            throw new IllegalStateException("output " + output.intentId() + " was not acknowledged");
    }

    private void stopKey(Shard s, Active a, String reason) {
        retire(s, a);
        s.stopped.put(a.key, reason);
        if (s.move != null) finishMoveIfQuiet(s);
    }

    private void retire(Shard s, Active a) {
        a.retired = true;
        s.active.remove(a.key, a);
        if (a.ref != null) stop(a.ref);
    }

    public CompletableFuture<KeyStatus> keyStatus(String key) {
        Shard s = shards[shardOf(key)];
        CompletableFuture<KeyStatus> done = new CompletableFuture<>();
        s.execute(() -> done.complete(s.active.containsKey(key) ? new KeyStatus(KeyState.ACTIVE, "")
                : s.stopped.containsKey(key) ? new KeyStatus(KeyState.STOPPED, s.stopped.get(key))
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
            if (s.move != null) return CompletableFuture.completedFuture(Status.BUSY);
            if (s.stopped.containsKey(key) && how == Resume.DISCARD) {
                Active a = new Active(key, owner(s));
                DurableActorStore.Activation saved = store.activate(address(key));
                a.epoch = saved.epoch();
                a.state = saved.snapshot();
                a.pending.addAll(saved.inbox());
                if (!a.pending.isEmpty()) save(a, a.pending.peek(), a.state.encodedState(), List.of());
            }
            s.stopped.remove(key);
            if (store.exists(address(key))) activate(s, key);
            return CompletableFuture.completedFuture(Status.OK);
        });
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
            Moved refused = refusal(s, expectedEpoch);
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

    private Moved refusal(Shard s, long expectedEpoch) {
        long epoch = s.placement.epoch();
        return expectedEpoch != epoch ? new Moved(Status.STALE_EPOCH, epoch)
                : s.move != null ? new Moved(Status.BUSY, epoch) : null;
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
            if (!a.pending.isEmpty()) busy.add(a.key);
        }
        long epoch = Math.addExact(s.placement.epoch(), 1);
        s.placement = new AttoKeyedActorShardsV1.Placement(s.index, to.name(), epoch, false);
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
    private static byte[] encode(Object value) {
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

        @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context, Map<String, Long> startup) throws Exception {
            var state = delegate.initializeActor(type, context, startup);
            initial = delegate.snapshotActorState(type, state, context);
            return state;
        }
        @Override public void tearDownActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                            ActorRuntime.ActorContext<Object> context) { }
    }

    /** Starts from the saved state and hands the new state over at the end of each message. */
    private static final class Turns extends AttoDelegatingActorExecutorV1 {
        private final Active active;

        Turns(Active active) {
            super(active.node.executor());
            this.active = active;
        }

        @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context, Map<String, Long> startup) throws Exception {
            return delegate.restoreActorState(type, active.state.encodedState(), context);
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
