package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1.Decision;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Runs one event-sourced durable actor. The order of steps is fixed here:
 *
 * <pre>
 * open:    fence older owners, then take the state stored with the last
 *          command, or replay every event if apply_event has changed
 * command: look up the operation, decide, check that the events can be
 *          replayed, store them, publish the new state, reply
 * </pre>
 *
 * One command is in flight at a time, so decide never sees state that a crash
 * could take back. It uses the actor runtime's and the store's threads only.
 */
public final class EventSourcedActorV1 implements AutoCloseable {
    public static final int MAX_WAITING = 256;
    private static final int DIGEST = 32;

    public enum Status {
        /** The events are stored. A retry returns the same state and version. */
        COMMITTED,
        /** decide returned no events. Nothing is stored, so a retry decides again. */
        NO_CHANGE,
        /** Not accepted, and nothing is stored. A retry decides again. */
        REFUSED,
        /** This operation ID already belongs to another command. */
        CONFLICT,
        /** Too many commands are waiting. Nothing is stored. */
        FULL,
        /** A newer owner exists, and this actor has stopped. */
        STALE,
        /** The command may be stored. The actor has stopped; ask the next owner with the same ID. */
        OUTCOME_UNKNOWN,
        /** This attempt stored nothing, and the actor has stopped. */
        UNAVAILABLE
    }

    /**
     * State and version belong to this command's result, not to a later one. The
     * state is null unless the status is COMMITTED. It is also null for a retry of
     * a command stored before the state type changed (STATE_TYPE_CHANGED).
     */
    public record Reply(Status status, Object state, long version, boolean duplicate, String detail) {}

    /** Test hooks around the commit. */
    interface Probe {
        default void beforeAppend(String operation) {}
        default void afterCommit(String operation) {}
    }

    private record Request(String operation, Object command, byte[] bytes, CompletableFuture<Reply> reply) {}

    private final ActorRuntime runtime;
    private final SqliteCommandPersistence store;
    private final EventSourcedProgramV1 program;
    private final Probe probe;
    private final byte[] trailer; // Digests of the state type and the replay rules.
    private final EventSourcedTypeV1 stateType, commandType, eventType;
    private final CompletableFuture<Reply> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();

    private final ArrayDeque<Request> waiting = new ArrayDeque<>(); // Guards the next three fields too.
    private boolean pumping = true; // A turn is queued or a command is in flight.
    private boolean closing;
    private Request inFlight;

    // Used only on this actor's turns.
    private ActorPersistenceBridge.Activation activation;
    private Object state; // Immutable.
    private long version;
    private int schema; // The version of eventType in this stream.
    private boolean schemaStored;
    private ActorRuntime.ActorRef<String> actor;

    private EventSourcedActorV1(ActorRuntime runtime, SqliteCommandPersistence store,
                                EventSourcedProgramV1 program, Probe probe) {
        this.runtime = Objects.requireNonNull(runtime);
        this.store = Objects.requireNonNull(store);
        this.program = Objects.requireNonNull(program);
        this.probe = Objects.requireNonNull(probe);
        this.stateType = program.stateType();
        this.commandType = program.commandType();
        this.eventType = program.eventType();
        byte[] rules = program.replayRules();
        if (rules.length != DIGEST) throw new IllegalArgumentException("replay rules must be a SHA-256 digest");
        this.trailer = ByteBuffer.allocate(2 * DIGEST).put(stateType.digest()).put(rules).array();
    }

    /**
     * Takes ownership with a new epoch and starts replay. The host must have
     * authenticated the tenant and entity, and must choose a higher epoch than
     * any earlier owner. This call writes the fence, so it blocks briefly.
     */
    public static EventSourcedActorV1 open(ActorRuntime runtime, SqliteCommandPersistence store, String tenant,
            String entity, long epoch, EventSourcedProgramV1 program) throws SQLException {
        return open(runtime, store, tenant, entity, epoch, program, new Probe() {});
    }

    static EventSourcedActorV1 open(ActorRuntime runtime, SqliteCommandPersistence store, String tenant,
            String entity, long epoch, EventSourcedProgramV1 program, Probe probe) throws SQLException {
        EventSourcedActorV1 owner = new EventSourcedActorV1(runtime, store, program, probe);
        var identity = new BatchPersistenceSidecar.Identity(tenant, entity, program.stateSlot());
        store.grantEpoch(entity, epoch);
        owner.actor = runtime.spawnPrivateTrusted(context -> {
            owner.activation = ActorPersistenceBridge.bindTrustedCurrentActor(context, identity, epoch);
            return (step, turn) -> {
                if (step.equals("recover")) owner.recover();
                else owner.guarded(owner::next);
            };
        });
        owner.actor.send("recover");
        return owner;
    }

    /** Completes after replay, with the recovered state and version. */
    public CompletionStage<Reply> ready() { return ready.minimalCompletionStage(); }

    /**
     * Sends one command. Retry with the same operation ID and the same command.
     * The reply can complete on the actor's turn, so dependent code must not block.
     * A command that does not have the declared type is refused.
     */
    public CompletionStage<Reply> submit(String operation, Object command) {
        Objects.requireNonNull(operation);
        byte[] bytes;
        try { bytes = commandType.identity(command); }
        catch (IllegalArgumentException error) {
            return done(new Request(operation, null, null, new CompletableFuture<>()), Status.REFUSED,
                "INVALID_COMMAND: " + error.getMessage());
        }
        Request request = new Request(operation, command, bytes, new CompletableFuture<>());
        boolean wake;
        synchronized (waiting) {
            if (closing) return done(request, Status.UNAVAILABLE, "CLOSED");
            if (waiting.size() >= MAX_WAITING) return done(request, Status.FULL, "QUEUE_FULL");
            waiting.add(request);
            wake = !pumping;
            pumping = true;
        }
        if (wake) wake();
        return request.reply().minimalCompletionStage();
    }

    /** Finishes the command in flight and refuses the ones still waiting. Do not call it on an actor's turn. */
    @Override public void close() {
        boolean wake;
        synchronized (waiting) {
            closing = true;
            wake = !pumping;
            pumping = true;
        }
        if (wake) wake();
        try { stopped.get(30, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); abandon("INTERRUPTED"); }
        catch (Exception error) { abandon("CLOSE_TIMEOUT"); }
    }

    private void wake() {
        try { actor.send("next"); }
        catch (RuntimeException error) { abandon("RUNTIME_CLOSED"); }
    }

    private void recover() {
        guarded(() -> ActorPersistenceBridge.onCommandHeadInCurrentActor(activation, store,
            (head, error) -> guarded(() -> {
                if (error != null) { abandon(code(error)); return; }
                chooseSchema(head);
                byte[] result = head.last() == null ? new byte[0] : head.last().resultBytes();
                int size = result.length - trailer.length;
                if (size > 0 && Arrays.equals(result, size, result.length, trailer, 0, trailer.length))
                    recovered(stateType.decode(Arrays.copyOf(result, size)), head.version());
                else replay(program.initialState(), 0);
            })));
    }

    /** Old events must keep their meaning, so an event type can only gain cases at the end. */
    private void chooseSchema(SqliteCommandPersistence.Head head) {
        List<String> types = head.eventTypes();
        // Streams from before types were recorded hold int events with schema 1.
        if (types.isEmpty() && head.version() > 0) types = List.of("int");
        schema = types.indexOf(eventType.text()) + 1;
        schemaStored = schema > 0;
        if (schemaStored) return;
        if (!types.isEmpty() && !eventType.extendsType(EventSourcedTypeV1.parse(types.get(types.size() - 1))))
            throw new IllegalStateException("EVENT_TYPE_CHANGED");
        schema = types.size() + 1;
    }

    /** Folds one page, then asks for the next one, so a stream can be any length. */
    private void replay(Object from, long after) {
        ActorPersistenceBridge.onCommandReplayPageInCurrentActor(activation, store, after,
            (page, error) -> guarded(() -> {
                if (error != null) { abandon(code(error)); return; }
                Object folded = from;
                for (SqliteCommandPersistence.Event event : page.events())
                    folded = program.applyEvent(folded, eventType.decode(event.payload()));
                long reached = after + page.events().size();
                if (reached < page.version()) replay(folded, reached);
                else recovered(folded, reached);
            }));
    }

    private void recovered(Object recovered, long at) {
        state = recovered;
        version = at;
        ready.complete(new Reply(Status.COMMITTED, state, version, false, ""));
        next();
    }

    private void next() {
        Request request;
        synchronized (waiting) {
            inFlight = null;
            request = closing ? null : waiting.poll();
            if (request == null && !closing) { pumping = false; return; }
            inFlight = request;
        }
        if (request == null) { abandon("CLOSED"); return; }
        ActorPersistenceBridge.onCommandProofInCurrentActor(activation, store, request.operation(), request.bytes(),
            (earlier, error) -> guarded(() -> {
                if (error != null) lookupFailed(request, code(error));
                else if (earlier != null) { committed(request, earlier, true); next(); }
                else decide(request);
            }));
    }

    /** The lookup writes nothing, so only a fence or a broken store stops the actor. */
    private void lookupFailed(Request request, String code) {
        switch (code) {
            case "OP_ID_CONFLICT" -> done(request, Status.CONFLICT, code);
            case "INVALID_IDENTITY" -> done(request, Status.REFUSED, "INVALID_OPERATION_ID");
            case "BACKPRESSURE" -> done(request, Status.FULL, code);
            case "STALE_EPOCH" -> { done(request, Status.STALE, code); abandon(code); return; }
            default -> { done(request, Status.UNAVAILABLE, code); abandon(code); return; }
        }
        next();
    }

    private void decide(Request request) {
        Decision decision;
        Object candidate = state;
        List<byte[]> events = new ArrayList<>();
        byte[] result = null;
        try {
            decision = program.decide(state, request.command());
            if (decision.refusal() == null) {
                // Fold before storing: an event that overflows here would also
                // overflow on every replay, and the actor could never start again.
                for (Object event : decision.events()) {
                    events.add(eventType.encode(event));
                    candidate = program.applyEvent(candidate, event);
                }
                result = result(candidate);
                long bytes = request.bytes().length + result.length;
                for (byte[] event : events) bytes += event.length;
                if (bytes > EventSourcedTypeV1.MAX_BYTES) throw new IllegalArgumentException("TOO_LARGE");
            }
        } catch (ArithmeticException | IllegalArgumentException error) {
            refuse(request, Status.REFUSED, code(error));
            return;
        }
        if (decision.refusal() != null) refuse(request, Status.REFUSED, decision.refusal());
        else if (events.isEmpty()) refuse(request, Status.NO_CHANGE, "");
        else if (schemaStored) append(request, candidate, events, result);
        else {
            Object next = candidate;
            byte[] stored = result;
            ActorPersistenceBridge.onCommandEventTypeInCurrentActor(activation, store, schema, eventType.text(),
                (added, error) -> guarded(() -> {
                    if (error != null) { abandon(code(error)); return; }
                    schemaStored = true;
                    append(request, next, events, stored);
                }));
        }
    }

    private void refuse(Request request, Status status, String detail) {
        done(request, status, detail);
        next();
    }

    private void append(Request request, Object next, List<byte[]> events, byte[] result) {
        probe.beforeAppend(request.operation());
        ActorPersistenceBridge.onCommandCompletionInCurrentActor(activation, store, request.operation(),
            version, schema, request.bytes(), events, result,
            (receipt, error) -> guarded(() -> {
                // The error can come from the check after a successful commit.
                if (error != null) { abandon(code(error)); return; }
                probe.afterCommit(request.operation());
                state = next;
                version = receipt.lastVersion();
                committed(request, receipt, receipt.duplicate());
                next();
            }));
    }

    private void committed(Request request, SqliteCommandPersistence.Receipt receipt, boolean duplicate) {
        byte[] result = receipt.resultBytes();
        int size = result.length - trailer.length;
        Object then = null;
        if (size > 0 && Arrays.equals(result, size, size + DIGEST, trailer, 0, DIGEST))
            then = stateType.decode(Arrays.copyOf(result, size));
        // Results from before types were recorded hold an int, and later also the rules.
        else if (stateType.equals(EventSourcedTypeV1.INT) && (result.length == Long.BYTES || result.length == Long.BYTES + DIGEST))
            then = stateType.decode(Arrays.copyOf(result, Long.BYTES));
        request.reply().complete(new Reply(Status.COMMITTED, then, receipt.lastVersion(), duplicate,
            then == null ? "STATE_TYPE_CHANGED" : ""));
    }

    /** A command's stored result: the state after it, then what that state depends on. */
    private byte[] result(Object value) {
        byte[] bytes = stateType.encode(value);
        return ByteBuffer.allocate(bytes.length + trailer.length).put(bytes).put(trailer).array();
    }

    /** Replies without a stored result. The state is not part of these replies. */
    private static CompletionStage<Reply> done(Request request, Status status, String detail) {
        request.reply().complete(new Reply(status, null, 0, false, detail));
        return request.reply().minimalCompletionStage();
    }

    private void guarded(Runnable step) {
        try { step.run(); }
        catch (RuntimeException | Error error) {
            abandon(code(error));
            if (error instanceof Error fatal) throw fatal;
        }
    }

    /** Stops for good and answers everyone. A command in flight may be stored. */
    private void abandon(String why) {
        List<Request> refused;
        Request unknown;
        synchronized (waiting) {
            closing = true;
            pumping = true;
            refused = List.copyOf(waiting);
            waiting.clear();
            unknown = inFlight;
            inFlight = null;
        }
        if (unknown != null) done(unknown, Status.OUTCOME_UNKNOWN, why); // No effect if already answered.
        for (Request request : refused) done(request, Status.UNAVAILABLE, why);
        ready.complete(new Reply(Status.UNAVAILABLE, null, 0, false, why));
        if (stopped.complete(null)) {
            // The caller can be another actor, which must not be ended here.
            if (ActorRuntime.currentActorId().filter(actor.id()::equals).isPresent()) runtime.endCurrentActor();
            else actor.stop();
        }
    }

    private static String code(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error instanceof SqliteCommandPersistence.CommandError known ? known.code
            : error instanceof ArithmeticException ? "ArithmeticOverflowError"
            : error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
