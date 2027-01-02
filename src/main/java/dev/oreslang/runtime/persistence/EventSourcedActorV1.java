package dev.oreslang.runtime.persistence;

import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.OresFuture;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Append;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Event;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.JournalError;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Part;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Pending;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Receipt;
import dev.oreslang.runtime.persistence.EventSourcedJournalV2.Snapshot;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1.Decision;
import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Runs one event-sourced durable actor. The order of steps is fixed here:
 *
 * <pre>
 * open:    stop older owners, take the saved state, apply every later event,
 *          send the effects that no receiver has confirmed
 * command: decide, apply the new events in memory, store everything in one
 *          transaction, change the state, reply, send the new effects
 * </pre>
 *
 * One command is in flight at a time, so decide never sees state that a crash
 * could take back. It uses the actor runtime's and the store's threads only.
 */
public final class EventSourcedActorV1 implements AutoCloseable {
    public static final int MAX_WAITING = 256;
    /** A start never applies many more events than this. */
    static final int SNAPSHOT_EVERY = 100;
    private static final int DIGEST = 32;
    private static final byte[] ACCEPTED = {1};
    private static final byte REFUSED = 2;
    /** Another actor of the transaction said no. */
    private static final byte[] OTHER_REFUSED = {3};

    public enum Status {
        /** Stored. */
        COMMITTED,
        /** The actor said no. This answer is stored, so the same operation ID always gets it. */
        REFUSED,
        /** This operation ID already belongs to another command. */
        CONFLICT,
        /** The command is invalid, or the program failed on it. Nothing is stored. */
        FAULT,
        /** Too many commands are waiting. Nothing is stored. */
        FULL,
        /** A newer owner exists, and this actor has stopped. */
        STALE,
        /** The command is stored or not. The actor has stopped; ask the next owner with the same ID. */
        OUTCOME_UNKNOWN,
        /** This attempt stored nothing, and the actor has stopped. */
        UNAVAILABLE
    }

    /**
     * The version is the one after this command, or 0 if nothing is stored. The state
     * after it is null unless the status is COMMITTED, and for a duplicate.
     */
    public record Reply(Status status, Object state, long version, boolean duplicate, String detail) {}

    /**
     * Something to send. It is on disk already. The ID is the same each time it is sent.
     * An actor that receives it must use the ID as its operation ID. The type is the one
     * that the effect was stored with.
     */
    public record Effect(String id, String operation, long position, EventSourcedTypeV1 type, Object value) {}

    /** Test hooks around the commit. */
    interface Probe {
        default void beforeAppend(String operation) {}
        default void afterCommit(String operation) {}
    }

    /** One transaction, as its actors see it. */
    interface Joint {
        /**
         * Called on the actor's turn, with what it would store. The actor does nothing else
         * until `settled` completes: with its receipt, with the error that it has, or with
         * null if nothing was stored and it can go on.
         */
        void proposed(Part part, RuntimeException fault, CompletableFuture<Receipt> settled);
    }

    /**
     * The operation is null for a request to save the state, or, with a joint, to hold it. The
     * joint is null outside transactions and reads. If the actor promises, its change is stored without a saved state.
     */
    private record Request(String operation, Object command, byte[] identity, CompletableFuture<Reply> reply, Joint joint, boolean promises) {
        Request(String operation, Object command, byte[] identity) { this(operation, command, identity, new CompletableFuture<>(), null, false); }
    }
    /** How an actor gets its owner. */
    interface Taking { EventSourcedJournalV2.Taken take(byte[] stream); }
    /** What the actor becomes once a command is stored. */
    private record Candidate(Object state, int declared, boolean saved, List<Effect> effects) {}
    /** What a command would do. With a fault it does nothing. */
    private record Proposal(Candidate candidate, Append append, RuntimeException fault) {}

    private final ActorRuntime runtime;
    private final EventSourcedJournalV2 journal;
    private final Taking taking;
    private final EventSourcedProgramV1 program;
    private final Consumer<Effect> receiver;
    private final Probe probe;
    private final byte[] stream;
    private final byte[] rules; // The replay rules and the digest of the state type.
    private final EventSourcedTypeV1 stateType, commandType, eventType, effectType;
    private final byte[] eventDigest;
    private final CompletableFuture<Reply> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();

    private final ArrayDeque<Request> waiting = new ArrayDeque<>(); // Guards the next three fields too.
    private boolean pumping = true; // A turn is queued or a command is in flight.
    private boolean closing;
    private final int mostWaiting;
    private Request inFlight;

    private volatile long epoch;
    // Used only on this actor's turns.
    private Object state; // Immutable.
    private long version, saved, replayed;
    /** The newest event type that is stored: its number, or 0, and its digest. */
    private int declared;
    private byte[] declaredDigest = {};
    private ActorRuntime.ActorRef<String> actor;

    private EventSourcedActorV1(ActorRuntime runtime, EventSourcedJournalV2 journal, Taking taking, String key,
                                EventSourcedProgramV1 program, Consumer<Effect> receiver, Probe probe, int mostWaiting) {
        this.mostWaiting = mostWaiting;
        this.taking = taking;
        this.runtime = Objects.requireNonNull(runtime);
        this.journal = Objects.requireNonNull(journal);
        this.program = Objects.requireNonNull(program);
        this.receiver = receiver;
        this.probe = Objects.requireNonNull(probe);
        this.stream = journal.stream(program.namespace(), program.actorType(), key);
        this.stateType = program.stateType();
        this.commandType = program.commandType();
        this.eventType = program.eventType();
        this.effectType = program.effectType();
        this.eventDigest = eventType.digest();
        byte[] replay = program.replayRules();
        if (replay.length != DIGEST) throw new IllegalArgumentException("replay rules must be a SHA-256 digest");
        this.rules = ByteBuffer.allocate(2 * DIGEST).put(replay).put(stateType.digest()).array();
    }

    /**
     * Becomes the only owner of an actor and recovers its state. Earlier owners can no
     * longer read or write. The host must have authenticated the key. Effects stay in
     * the store until an owner has a receiver.
     */
    public static EventSourcedActorV1 open(ActorRuntime runtime, EventSourcedJournalV2 journal, String key,
            EventSourcedProgramV1 program) {
        return open(runtime, journal, key, program, null);
    }

    /**
     * Also gives every effect to a receiver, oldest first, until confirm() is called for
     * it. An effect can come again after a restart. The receiver runs on the actor's
     * turn, so it must not block.
     */
    public static EventSourcedActorV1 open(ActorRuntime runtime, EventSourcedJournalV2 journal, String key,
            EventSourcedProgramV1 program, Consumer<Effect> receiver) {
        return open(runtime, journal, key, program, receiver, new Probe() {});
    }

    static EventSourcedActorV1 open(ActorRuntime runtime, EventSourcedJournalV2 journal, String key,
            EventSourcedProgramV1 program, Consumer<Effect> receiver, Probe probe) {
        return open(runtime, journal, journal::take, key, program, receiver, probe, MAX_WAITING);
    }

    /** Any number of commands can wait: each one is a call in the program, and it waits for the answer. */
    static EventSourcedActorV1 openForProgram(ActorRuntime runtime, EventSourcedJournalV2 journal, Taking taking, String key,
            EventSourcedProgramV1 program) {
        return open(runtime, journal, taking, key, program, null, new Probe() {}, Integer.MAX_VALUE);
    }

    private static EventSourcedActorV1 open(ActorRuntime runtime, EventSourcedJournalV2 journal, Taking taking, String key,
            EventSourcedProgramV1 program, Consumer<Effect> receiver, Probe probe, int mostWaiting) {
        EventSourcedActorV1 owner = new EventSourcedActorV1(runtime, journal, taking, key, program, receiver, probe, mostWaiting);
        owner.actor = runtime.spawnPrivateTrusted(context -> (step, turn) ->
            owner.guarded(step.equals("recover") ? owner::recover : owner::next));
        owner.actor.send("recover");
        return owner;
    }

    /** Completes after the start, with the recovered state and version. */
    public CompletionStage<Reply> ready() { return ready.minimalCompletionStage(); }

    /** How many stored events the start read. */
    long replayed() { return replayed; }
    long epoch() { return epoch; }

    /**
     * Sends one command. Retry with the same operation ID and the same command.
     * The reply can complete on the actor's turn, so dependent code must not block.
     */
    public CompletionStage<Reply> submit(String operation, Object command) {
        byte[] identity;
        try { identity = identity(operation, command); }
        catch (IllegalArgumentException error) { return CompletableFuture.completedStage(new Reply(Status.FAULT, null, 0, false, error.getMessage())); }
        return enqueue(new Request(operation, command, identity));
    }

    /**
     * Takes part in a transaction when it is this command's turn. The identity comes from
     * identity(). It promises if another actor decides for it, see EventSourcedJournalsV1.
     * The reply comes even if the actor cannot take part.
     */
    void join(String operation, Object command, byte[] identity, boolean promises, CompletableFuture<Reply> reply, Joint joint) {
        enqueue(new Request(operation, command, identity, reply, joint, promises));
    }

    /**
     * Keeps the state as it is from this request's turn until `settled` completes, see Joint.
     * There is no part. The reply has the state if the error is null.
     */
    void hold(CompletableFuture<Reply> reply, Joint joint) { enqueue(new Request(null, null, null, reply, joint, false)); }

    /** Fails if this is not the owner any more. Call it on the store's thread. */
    void checkOwner() { journal.checkOwner(stream, epoch); }

    /** A digest of the command, or an IllegalArgumentException for the caller. */
    byte[] identity(String operation, Object command) {
        try {
            EventSourcedJournalV2.checkName(operation);
            return EventSourcedTypeV1.sha256(commandType.identity(command));
        } catch (IllegalArgumentException | JournalError error) { throw new IllegalArgumentException("INVALID_COMMAND: " + error.getMessage()); }
    }

    EventSourcedJournalV2 journal() { return journal; }
    byte[] stream() { return stream; }
    boolean sendsEffects() { return receiver != null; }
    Probe probe() { return probe; }

    /**
     * Saves the state, so that the next start reads no events. The actor also does this
     * by itself every SNAPSHOT_EVERY events. A state above 64 KiB is not saved.
     */
    public CompletionStage<Reply> save() { return enqueue(new Request(null, null, null)); }

    /**
     * Says that the receiver has stored an effect. It is not sent again after this.
     * Call it again if it fails.
     */
    public CompletionStage<Reply> confirm(Effect effect) {
        return journal.async(() -> {
            if (!effect.id().equals(EventSourcedJournalV2.effectId(stream, effect.operation(), effect.position())))
                throw new JournalError("UNKNOWN_EFFECT");
            journal.confirm(stream, epoch, effect.operation(), effect.position());
            return true;
        }).handle((done, error) -> {
            String code = error == null ? "" : code(error);
            return new Reply(error == null ? Status.COMMITTED : code.equals("STALE_EPOCH") ? Status.STALE : Status.FAULT,
                null, 0, false, code);
        });
    }

    private CompletionStage<Reply> enqueue(Request request) {
        boolean wake;
        synchronized (waiting) {
            if (closing) return done(request, Status.UNAVAILABLE, "CLOSED");
            if (waiting.size() >= mostWaiting) return done(request, Status.FULL, "QUEUE_FULL");
            waiting.add(request);
            wake = !pumping;
            pumping = true;
        }
        if (wake) wake();
        return request.reply().minimalCompletionStage();
    }

    /** As close(), but does not wait for the command in flight. */
    void stop() {
        boolean wake;
        synchronized (waiting) {
            closing = true;
            wake = !pumping;
            pumping = true;
        }
        if (wake) wake();
    }
    /** It answers no more commands, and can be opened again. */
    boolean stopped() { synchronized (waiting) { return closing; } }

    /** Finishes the command in flight and refuses the ones still waiting. Do not call it on an actor's turn. */
    @Override public void close() {
        stop();
        try { stopped.get(30, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); abandon("INTERRUPTED"); }
        catch (Exception error) { abandon("CLOSE_TIMEOUT"); }
    }

    private void wake() {
        try { actor.send("next"); }
        catch (RuntimeException error) { abandon("RUNTIME_CLOSED"); }
    }

    /** Does work on the store's thread and continues on a later turn of this actor. */
    private <T> void request(Callable<T> work, BiConsumer<T, Throwable> then) { resume(journal.async(work), then); }

    private <T> void resume(CompletionStage<T> stage, BiConsumer<T, Throwable> then) {
        ActorRuntime.ContinuationTarget target = runtime.captureCurrentContinuationTarget();
        runtime.enqueueOnCompletion(OresFuture.from(stage), target,
            (value, error) -> guarded(() -> then.accept(value, error)));
    }

    /** As request, but an error stops the actor. */
    private <T> void recovering(Callable<T> work, Consumer<T> then) {
        request(work, (value, error) -> {
            if (error != null) abandon(code(error));
            else then.accept(value);
        });
    }

    private void recover() {
        recovering(() -> taking.take(stream), taken -> {
            epoch = taken.epoch();
            if (!restore(taken.snapshot())) state = program.initialState();
            readEvents();
        });
    }

    /** Applies one page, then asks for the next one, so a stream can be any length. */
    private void readEvents() {
        long after = version;
        recovering(() -> journal.read(stream, epoch, after), page -> {
            for (Event event : page.events()) replay(event);
            if (version != page.head()) readEvents();
            else if (receiver == null) recovered();
            else sendPending(0);
        });
    }

    private void sendPending(long after) {
        recovering(() -> journal.pending(stream, epoch, after), effects -> {
            for (Pending effect : effects) receiver.accept(stored(effect));
            if (effects.isEmpty()) recovered();
            else sendPending(effects.get(effects.size() - 1).entry());
        });
    }

    private void recovered() {
        ready.complete(new Reply(Status.COMMITTED, state, version, false, ""));
        next();
    }

    /** Applies one stored event. */
    private void replay(Event event) {
        version++;
        replayed++;
        if (event.kind() == 0) {
            if (event.schema() != declared + 1) throw new JournalError("CORRUPT_JOURNAL");
            // An enum can gain cases at the end, and an older program can come back.
            EventSourcedTypeV1 type = EventSourcedTypeV1.parse(new String(event.payload(), StandardCharsets.UTF_8));
            if (!eventType.extendsType(type) && !type.extendsType(eventType)) throw new JournalError("EVENT_TYPE_CHANGED");
            declared = event.schema();
            declaredDigest = type.digest();
            return;
        }
        if (declared == 0 || event.schema() != declared) throw new JournalError("CORRUPT_JOURNAL");
        byte[] bytes = event.payload();
        if (eventType.isEnum()) bytes = ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(event.kind()).put(bytes).array();
        else if (event.kind() != 1) throw new JournalError("UNKNOWN_CASE");
        state = program.applyEvent(state, eventType.decode(bytes));
    }

    private void next() {
        Request request;
        synchronized (waiting) {
            inFlight = null;
            request = closing ? null : waiting.poll();
            if (request == null && !closing) { pumping = false; return; }
            inFlight = request;
        }
        if (request == null) abandon("CLOSED");
        else if (request.operation() == null && request.joint() != null) hold(request);
        else if (request.operation() == null) save(request);
        else if (request.joint() != null) join(request);
        else decide(request);
    }

    private Proposal propose(Request request) {
        List<Event> events = new ArrayList<>();
        List<byte[]> outbox = new ArrayList<>();
        try {
            Decision decision = program.decide(state, request.command());
            byte[] reply = ACCEPTED;
            Object after = state;
            int schema = declared;
            List<Effect> effects = new ArrayList<>();
            if (decision.refusal() != null) {
                byte[] reason = EventSourcedTypeV1.STRING.encode(decision.refusal());
                reply = ByteBuffer.allocate(1 + reason.length).put(REFUSED).put(reason).array();
            } else if (!decision.events().isEmpty()) {
                if (!Arrays.equals(declaredDigest, eventDigest))
                    events.add(new Event(0, ++schema, eventType.text().getBytes(StandardCharsets.UTF_8)));
                // Apply before storing: an event that overflows here would also
                // overflow on every replay, and the actor could never start again.
                for (Object event : decision.events()) {
                    after = program.applyEvent(after, event);
                    events.add(encoded(event, schema));
                    if (effectType == null) continue;
                    for (Object value : program.effects(after, event)) {
                        effects.add(new Effect(EventSourcedJournalV2.effectId(stream, request.operation(), outbox.size()),
                            request.operation(), outbox.size(), effectType, value));
                        byte[] type = EventSourcedTypeV1.STRING.encode(effectType.text()), bytes = effectType.encode(value);
                        outbox.add(ByteBuffer.allocate(type.length + bytes.length).put(type).put(bytes).array());
                    }
                }
            }
            byte[] snapshot = request.promises() || events.isEmpty() || version + events.size() - saved < SNAPSHOT_EVERY
                ? null : snapshot(after, schema, eventDigest);
            Append append = new Append(request.operation(), request.identity(), version, events, reply, outbox, snapshot);
            if (!append.fits()) throw new IllegalArgumentException("TOO_LARGE");
            return new Proposal(new Candidate(after, schema, snapshot != null, effects), append, null);
        } catch (RuntimeException fault) {
            return new Proposal(null, new Append(request.operation(), request.identity(), version, List.of(), OTHER_REFUSED, List.of(), null), fault);
        }
    }

    /** What is stored for an actor that would have said yes, if another one said no. */
    static Append giveWay(Append append) {
        return refused(append.reply()) ? append
            : new Append(append.operation(), append.request(), append.expected(), List.of(), OTHER_REFUSED, List.of(), null);
    }
    static boolean refused(byte[] reply) { return reply.length > 0 && reply[0] == REFUSED; }

    private void decide(Request request) {
        Proposal proposal = propose(request);
        if (proposal.fault() != null) {
            // Nothing is stored, but an earlier attempt of this command can be.
            request(() -> journal.find(stream, epoch, request.operation(), request.identity()), (earlier, error) -> {
                if (error != null) { failed(request, error); return; }
                if (earlier == null) done(request, Status.FAULT, code(proposal.fault()));
                else answer(request, earlier);
                next();
            });
            return;
        }
        probe.beforeAppend(request.operation());
        request(() -> journal.append(stream, epoch, proposal.append()), (receipt, error) -> {
            if (error != null) { failed(request, error); return; }
            probe.afterCommit(request.operation());
            finish(request, proposal.candidate(), receipt);
        });
    }

    private void join(Request request) {
        Proposal proposal = propose(request);
        CompletableFuture<Receipt> settled = new CompletableFuture<>();
        resume(settled, (receipt, error) -> {
            if (error != null) failed(request, error);
            else if (receipt != null) finish(request, proposal.candidate(), receipt);
            else {
                done(request, Status.UNAVAILABLE, "NOT_STORED");
                next();
            }
        });
        request.joint().proposed(new Part(stream, epoch, proposal.append()), proposal.fault(), settled);
    }

    private void hold(Request request) {
        CompletableFuture<Receipt> settled = new CompletableFuture<>();
        resume(settled, (nothing, error) -> {
            if (error != null) { failed(request, error); return; }
            request.reply().complete(new Reply(Status.COMMITTED, state, version, false, ""));
            next();
        });
        request.joint().proposed(null, null, settled);
    }

    /** The command is on disk, now or since an earlier attempt. */
    private void finish(Request request, Candidate candidate, Receipt receipt) {
        boolean changed = !receipt.duplicate() && Arrays.equals(receipt.reply(), ACCEPTED);
        if (changed) {
            version = receipt.version();
            state = candidate.state();
            if (candidate.declared() != declared) declaredDigest = eventDigest;
            declared = candidate.declared();
            if (candidate.saved()) saved = version;
        }
        answer(request, receipt);
        if (changed && receiver != null) candidate.effects().forEach(receiver);
        next();
    }

    private void save(Request request) {
        long at = version;
        byte[] snapshot = at == saved ? null : snapshot(state, declared, declaredDigest);
        if (snapshot == null) {
            request.reply().complete(new Reply(Status.COMMITTED, state, version, false, ""));
            next();
            return;
        }
        request(() -> { journal.saveSnapshot(stream, epoch, at, snapshot); return true; }, (done, error) -> {
            if (error != null) { failed(request, error); return; }
            saved = version;
            request.reply().complete(new Reply(Status.COMMITTED, state, version, false, ""));
            next();
        });
    }

    /** The store did not do it. The actor can only continue if the command itself is the reason. */
    private void failed(Request request, Throwable error) {
        String code = code(error);
        if (code.equals("OPERATION_CONFLICT")) {
            done(request, Status.CONFLICT, code);
            next();
            return;
        }
        done(request, request.operation() == null && status(error) == Status.OUTCOME_UNKNOWN ? Status.UNAVAILABLE : status(error), code);
        abandon(code);
    }

    /** What the caller of a command gets for an error of the store. */
    static Status status(Throwable error) {
        // Without a code from the store, nobody knows how far it came.
        if (!(cause(error) instanceof JournalError known) || known.unknown) return Status.OUTCOME_UNKNOWN;
        return switch (known.getMessage()) {
            case "OPERATION_CONFLICT" -> Status.CONFLICT;
            case "STALE_EPOCH" -> Status.STALE;
            default -> Status.UNAVAILABLE;
        };
    }

    private void answer(Request request, Receipt receipt) {
        byte[] reply = receipt.reply();
        if (Arrays.equals(reply, ACCEPTED))
            request.reply().complete(new Reply(Status.COMMITTED, receipt.duplicate() ? null : state, receipt.version(), receipt.duplicate(), ""));
        else if (Arrays.equals(reply, OTHER_REFUSED))
            request.reply().complete(new Reply(Status.REFUSED, null, receipt.version(), receipt.duplicate(), ""));
        else if (refused(reply))
            request.reply().complete(new Reply(Status.REFUSED, null, receipt.version(), receipt.duplicate(),
                (String) EventSourcedTypeV1.STRING.decode(Arrays.copyOfRange(reply, 1, reply.length))));
        else throw new JournalError("CORRUPT_JOURNAL");
    }

    /** Without the position of an enum case, because that is the kind. */
    private Event encoded(Object event, int schema) {
        byte[] bytes = eventType.encode(event);
        return eventType.isEnum()
            ? new Event(ByteBuffer.wrap(bytes).getInt(), schema, Arrays.copyOfRange(bytes, Integer.BYTES, bytes.length))
            : new Event(1, schema, bytes);
    }

    private Effect stored(Pending effect) {
        try {
            ByteBuffer in = ByteBuffer.wrap(effect.payload());
            int length = in.getInt();
            if (length < 0 || length > in.remaining()) throw new BufferUnderflowException();
            byte[] type = new byte[length], value = new byte[in.remaining() - length];
            in.get(type).get(value);
            EventSourcedTypeV1 was = EventSourcedTypeV1.parse(new String(type, StandardCharsets.UTF_8));
            return new Effect(EventSourcedJournalV2.effectId(stream, effect.operation(), effect.position()),
                effect.operation(), effect.position(), was, was.decode(value));
        } catch (BufferUnderflowException error) { throw new JournalError("CORRUPT_JOURNAL", error); }
    }

    /** The replay rules, the state type, the newest event type and the state. Null if that is too much. */
    private byte[] snapshot(Object value, int schema, byte[] type) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(rules);
        out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(schema).array());
        out.writeBytes(type);
        out.writeBytes(stateType.encode(value));
        return out.size() > EventSourcedJournalV2.MAX_ITEM ? null : out.toByteArray();
    }

    /** Uses a saved state if this program would compute the same one. */
    private boolean restore(Snapshot found) {
        int start = rules.length + Integer.BYTES + DIGEST;
        if (found == null || found.schema() != EventSourcedJournalV2.SNAPSHOT_SCHEMA || found.state().length < start
                || !Arrays.equals(found.state(), 0, rules.length, rules, 0, rules.length)) return false;
        declared = ByteBuffer.wrap(found.state()).getInt(rules.length);
        declaredDigest = Arrays.copyOfRange(found.state(), start - DIGEST, start);
        state = stateType.decode(Arrays.copyOfRange(found.state(), start, found.state().length));
        version = saved = found.version();
        return true;
    }

    /** A reply about a command that is not stored. */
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

    static Throwable cause(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) error = error.getCause();
        return error;
    }
    static String code(Throwable thrown) {
        Throwable error = cause(thrown);
        return error instanceof ArithmeticException ? "ArithmeticOverflowError"
            : error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
}
