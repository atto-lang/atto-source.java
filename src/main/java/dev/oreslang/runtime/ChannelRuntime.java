package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Oreslang-owned channel and atomic select substrate.
 *
 * <p>All pending channel operations are represented as select registrations;
 * direct read/write is simply a one-case SelectSet. One fair runtime lock owns
 * only the short admission/commit critical section. No actor carrier parks on
 * this lock waiting for channel readiness: an unready operation returns an
 * {@link OresFuture} and the owning Ores continuation suspends or keeps it
 * armed.</p>
 *
 * <p>This single commit coordinator deliberately favors semantic strength over
 * premature sharding in the reference runtime. It guarantees that multi-channel
 * selection, rendezvous, cancellation, close, and loser preservation share one
 * atomic arbitration point. A native backend may shard/lock-free this later as
 * long as it preserves the same observable contract.</p>
 */
public final class ChannelRuntime {
    private ChannelRuntime() { }

    /** A finite default prevents an idle producer from retaining unbounded select waiters. */
    public static final int DEFAULT_MAX_PENDING_REGISTRATIONS = 4096;
    /** Bound dynamic select fan-in before allocating waiter registrations. */
    public static final int MAX_SELECT_CASES = 256;

    private static final ReentrantLock COORDINATOR = new ReentrantLock(true);
    private static final Set<SelectRegistration> ACTIVE = new LinkedHashSet<>();
    private static final Set<QuorumReadiness> QUORUM_READINESS = new LinkedHashSet<>();
    /** Global cap on pending selections, independent of per-channel arm limits. */
    private static final int MAX_PENDING_SELECTS = 4_096;
    static final int MAX_PENDING_SELECT_ARM_REGISTRATIONS = 4_096;
    /** Global retained descriptor count. Only accessed under COORDINATOR. */
    private static int activeArmRegistrations;
    private static long nextTicket;

    /** Runtime-only, single-operation, thread-confined publication owner.
     * Commit under the caller's authority lock; close outside that lock.
     * The receipt records the commit outcome before any notification runs.
     */
    static final class DeferredCommit implements AutoCloseable {
        private final ArrayList<Runnable> completions = new ArrayList<>();
        private boolean started;
        private boolean published;
        private SelectResult committedResult;
        private Throwable failure;

        private void begin() {
            if (started || published) throw new IllegalStateException("deferred commit already used");
            started = true;
        }

        @Override public void close() {
            if (published) return;
            published = true;
            try { runCompletions(completions); }
            finally { completions.clear(); }
        }
    }

    /**
     * Trusted, thread-owned immediate read policy activation. No retained
     * registration, timer, guest lowering or actor/task migration support.
     * Policy and the actual channel commit share COORDINATOR; notification
     * publication is deferred until after both effects are committed.
     */
    static final class PolicyReadProbe {
        record Arm(ReadChannel<Long> channel, ReadyPolicyState.Config config, int capacity) { }
        enum Kind { VALUE, EOF, MISS, EXHAUSTED }
        // nextTick == -1 means no policy timer is needed; MISS may still need I/O.
        record Outcome(Kind kind, int index, Long value, long nextTick) { }
        private final Thread owner = Thread.currentThread();
        private final List<Arm> arms;
        private final ReadyPolicyState[] policies;
        private final boolean[] retired;
        private boolean busy;
        private long last = -1;
        private int cursor;

        PolicyReadProbe(List<Arm> input) {
            arms = List.copyOf(input);
            if (arms.isEmpty() || arms.size() > MAX_SELECT_CASES)
                throw new IllegalArgumentException("policy arm count");
            var identities = new java.util.IdentityHashMap<Channel<?>, Boolean>();
            policies = new ReadyPolicyState[arms.size()];
            retired = new boolean[arms.size()];
            for (int i = 0; i < arms.size(); i++) {
                Arm arm = arms.get(i);
                var channel = Objects.requireNonNull(arm.channel()).backingChannel();
                if (identities.put(channel, Boolean.TRUE) != null || channel.runtimePrivateMailbox)
                    throw new IllegalArgumentException("distinct select read channels required");
                policies[i] = new ReadyPolicyState(arm.config(), arm.capacity());
                if (policies[i].probe(0) == ReadyPolicyState.Decision.INVALID)
                    throw new IllegalArgumentException("invalid policy descriptor");
            }
        }

        Outcome tryRead(long now) {
            if (Thread.currentThread() != owner || busy)
                throw new IllegalStateException("policy probe requires serialized owner");
            if (now < 0 || now < last)
                throw new IllegalArgumentException("invalid or backward policy clock");
            busy = true;
            last = now;
            // Must stay busy while publishing notifications, too: callbacks
            // cannot reenter this activation, even on the same owner thread.
            try (var publication = new DeferredCommit()) {
                COORDINATOR.lock();
                try {
                    var eligible = new ArrayList<SelectCase>(arms.size());
                    var indices = new ArrayList<Integer>(arms.size());
                    long earliest = -1;
                    int live = 0;
                    for (int k = 0; k < arms.size(); k++) {
                        int i = (cursor + k) % arms.size();
                        if (retired[i]) continue;
                        var d = policies[i].nextEligible(now);
                        switch (d.kind()) {
                            case INVALID, OUT_OF_RANGE ->
                                throw new IllegalArgumentException("policy deadline " + d.kind());
                            case EXHAUSTED -> { }
                            case FUTURE -> {
                                live++;
                                if (earliest < 0 || d.tick() < earliest) earliest = d.tick();
                            }
                            case READY -> {
                                live++;
                                eligible.add(read(arms.get(i).channel()));
                                indices.add(i);
                            }
                        }
                    }
                    if (live == 0) return new Outcome(Kind.EXHAUSTED, -1, null, -1);
                    if (eligible.isEmpty()) return new Outcome(Kind.MISS, -1, null, earliest);
                    // Only time-eligible arms register, and only transiently.
                    // The ordinary coordinator still arbitrates against all
                    // other channel registrations, including rendezvous.
                    publication.begin();
                    var registration = new SelectRegistration(
                            SelectSet.countedReads(eligible, 0), SelectPolicy.PRIORITY);
                    registration.deferredCommit = publication;
                    registration.commitStart(true, publication.completions);
                    if (publication.failure != null)
                        throw new java.util.concurrent.CompletionException(publication.failure);
                    var result = publication.committedResult;
                    if (result == null) return new Outcome(Kind.MISS, -1, null, earliest);
                    int winner = indices.get(result.index());
                    // No external callback ran and the activation is private.
                    // A charge at the identical tick is now infallible.
                    if (!policies[winner].tryCommit(now, true))
                        throw new IllegalStateException("policy commit invariant");
                    cursor = (winner + 1) % arms.size();
                    if (result.value() == CountedReadEnd.EOF) {
                        retired[winner] = true;
                        return new Outcome(Kind.EOF, winner, null, -1);
                    }
                    return new Outcome(Kind.VALUE, winner, (Long) result.value(), -1);
                } finally {
                    COORDINATOR.unlock();
                }
            } finally {
                busy = false;
            }
        }
    }

    /**
     * Trusted immediate buffered combination. No retained registration,
     * rendezvous or suspension. Trusted opt-in supports serialized carrier
     * migration, not actor authority. All channels share the
     * existing coordinator, not a second lock domain.
     */
    static final class PolicyCombinationProbe {
        enum Kind { VALUE, MISS, EXHAUSTED }
        record Item(int index, long value) { }
        record Outcome(Kind kind, List<Item> values, long nextTick) { }
        private final Thread owner;
        private final List<ReadChannel<Long>> channels;
        private final int quorum;
        private final ReadyPolicyState policy;
        private final java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean();
        private long last = -1;

        PolicyCombinationProbe(List<ReadChannel<Long>> input, int quorum,
                ReadyPolicyState.Config config, int capacity) {
            this(input, quorum, config, capacity, false);
        }

        // Trusted scheduler-only opt-in; caller still owns logical actor authority.
        PolicyCombinationProbe(List<ReadChannel<Long>> input, int quorum,
                ReadyPolicyState.Config config, int capacity, boolean serializedCarrierMigration) {
            owner = serializedCarrierMigration ? null : Thread.currentThread();
            channels = List.copyOf(input);
            if (channels.size() < 2 || channels.size() > 64 || quorum < 1 || quorum > channels.size())
                throw new IllegalArgumentException("invalid combination arity or quorum");
            var identities = new java.util.IdentityHashMap<Channel<?>, Boolean>();
            for (var view : channels) {
                var channel = view.backingChannel();
                if (channel.runtimePrivateMailbox || channel.capacity == 0 ||
                        identities.put(channel, Boolean.TRUE) != null)
                    throw new IllegalArgumentException("distinct buffered select channels required");
            }
            this.quorum = quorum;
            policy = new ReadyPolicyState(config, capacity);
            if (policy.probe(0) == ReadyPolicyState.Decision.INVALID)
                throw new IllegalArgumentException("invalid policy descriptor");
        }

        // Nonconsuming, one-shot advisory readiness. No reservation of a
        // payload; callers must revalidate on a fresh serialized owner turn.
        OresFuture<Void> awaitReadiness() {
            return new QuorumReadiness(channels, quorum).start();
        }

        Outcome tryRead(long now) {
            return tryRead(now, null);
        }

        Outcome tryRead(long now, ActorRuntime.CombinationTurnAuthority authority) {
            if ((owner != null && Thread.currentThread() != owner) || !busy.compareAndSet(false, true))
                throw new IllegalStateException("combination requires serialized owner");
            try (var publication = new DeferredCommit()) {
                return authority == null ? commit(now, publication)
                    : authority.commit(() -> commit(now, publication));
            } finally {
                busy.set(false);
            }
        }

        private Outcome commit(long now, DeferredCommit publication) {
            if (now < 0 || now < last)
                throw new IllegalArgumentException("invalid or backward policy clock");
            last = now;
            COORDINATOR.lock();
                try {
                    var deadline = policy.nextEligible(now);
                    switch (deadline.kind()) {
                        case INVALID, OUT_OF_RANGE ->
                            throw new IllegalArgumentException("policy deadline " + deadline.kind());
                        case EXHAUSTED -> { return new Outcome(Kind.EXHAUSTED, List.of(), -1); }
                        case FUTURE -> { return new Outcome(Kind.MISS, List.of(), deadline.tick()); }
                        case READY -> { }
                    }
                    var values = new ArrayList<Item>(quorum);
                    int possible = 0;
                    for (int i = 0; i < channels.size(); i++) {
                        var channel = channels.get(i).backingChannel();
                        // Exceptional terminal endpoints fail closed before any
                        // mutation; normal closed-empty endpoints supply no value.
                        if (channel.buffer.isEmpty() && channel.closed && channel.closeCause != null)
                            throw channel.closedFailure();
                        if (!channel.buffer.isEmpty() || !channel.closed) possible++;
                        if (!channel.buffer.isEmpty() && values.size() < quorum)
                            values.add(new Item(i, channel.buffer.getFirst()));
                    }
                    if (values.size() != quorum)
                        return new Outcome(possible < quorum ? Kind.EXHAUSTED : Kind.MISS, List.of(), -1);
                    // Construct the result before any endpoint is consumed.
                    var outcome = new Outcome(Kind.VALUE, List.copyOf(values), -1);
                    for (var item : outcome.values())
                        channels.get(item.index()).backingChannel().buffer.removeFirst();
                    // Same private policy and clock, under the coordinator.
                    if (!policy.tryCommit(now, true))
                        throw new IllegalStateException("combination policy invariant");
                    // Newly freed buffer slots may admit already-pending writers.
                    // Existing pump performs admission; publication is outside lock.
                    pumpLocked(publication.completions);
                    return outcome;
            } finally {
                COORDINATOR.unlock();
            }
        }
    }

    /**
     * A bounded nonconsuming watch on the same coordinator as real select.
     * Registration and the initial readiness scan are indivisible. A wake
     * is advisory, not an execution lease or a reserved group of values.
     */
    private static final class QuorumReadiness {
        private final List<ReadChannel<Long>> channels;
        private final int quorum;
        private final OresFuture<Void> future;
        private final OresScheduler owner = OresScheduler.current();
        private boolean attached;
        private boolean decided;

        QuorumReadiness(List<ReadChannel<Long>> channels, int quorum) {
            this.channels = channels;
            this.quorum = quorum;
            this.future = new OresFuture<>(this::cancelAdmission, () -> {});
        }

        boolean readyLocked() {
            int ready = 0, possible = 0;
            for (var view : channels) {
                var channel = view.backingChannel();
                if (channel.buffer.isEmpty() && channel.closed && channel.closeCause != null)
                    return true;
                if (!channel.buffer.isEmpty()) ready++;
                if (!channel.buffer.isEmpty() || !channel.closed) possible++;
            }
            return ready >= quorum || possible < quorum;
        }

        OresFuture<Void> start() {
            boolean ready;
            RuntimeException failure = null;
            COORDINATOR.lock();
            try {
                ready = readyLocked();
                if (ready) decided = true;
                else {
                    if (ACTIVE.size() + QUORUM_READINESS.size() >= MAX_PENDING_SELECTS ||
                            channels.size() > MAX_PENDING_SELECT_ARM_REGISTRATIONS - activeArmRegistrations)
                        failure = new SelectAdmissionException("pending quorum readiness quota exceeded");
                    else for (var view : channels) {
                        var channel = view.backingChannel();
                        if (channel.registrations.size() + channel.quorumReadinessArms >= channel.maxPendingRegistrations) {
                            failure = new ChannelBackpressureException("channel pending registration budget exhausted");
                            break;
                        }
                    }
                    if (failure != null) decided = true;
                    else {
                        QUORUM_READINESS.add(this);
                        attached = true;
                        activeArmRegistrations += channels.size();
                        for (var view : channels) view.backingChannel().quorumReadinessArms++;
                    }
                }
            } finally { COORDINATOR.unlock(); }
            if (failure != null) future.failFromRuntime(failure);
            else if (ready) future.completeFromRuntime(null);
            else if (owner != null && owner.isClosed()) retireWithOwner();
            return future;
        }

        private void retireWithOwner() {
            if (cancelAdmission()) future.failFromRuntime(ownerClosed());
        }

        void detachLocked() {
            if (!attached || decided) throw new IllegalStateException("stale quorum readiness");
            decided = true;
            attached = false;
            if (!QUORUM_READINESS.remove(this)) throw new IllegalStateException("missing quorum readiness");
            activeArmRegistrations -= channels.size();
            for (var view : channels) view.backingChannel().quorumReadinessArms--;
        }

        private boolean cancelAdmission() {
            COORDINATOR.lock();
            try {
                if (decided || !attached) return false;
                detachLocked();
                return true;
            } finally { COORDINATOR.unlock(); }
        }
    }

    public enum SelectPolicy {
        /** Deterministic rotating fairness on a reusable SelectSet. */
        FAIR,
        /** Strict source/list order. May intentionally starve later cases. */
        PRIORITY,
        /** Explicit opt-in randomized case order; never the language default. */
        RANDOM
    }

    public enum SelectOperation {
        READ,
        WRITE,
        FUTURE,
        DEFAULT
    }

    // Private-to-runtime marker, never a guest value or a channel payload.
    enum CountedReadEnd { EOF }

    public record SelectResult(
            int index,
            SelectOperation operation,
            Object value) {
        public SelectResult {
            if (index < 0) {
                throw new IllegalArgumentException(
                        "select result index must be non-negative");
            }
            Objects.requireNonNull(operation, "operation");
        }
    }

    /**
     * Compiler-owned selection or mapped read/write retirement receipt. Unlike isDone(), this
     * completes only after notification and cancellation cleanup has drained.
     * No guest callback runs on the settling producer thread.
     */
    public static OresFuture<Void> selectionDrained(OresFuture<?> selection) {
        Objects.requireNonNull(selection, "selection");
        OresFuture<Void> receipt = new OresFuture<>(() -> false, () -> {});
        selection.whenNotificationsDrainedRuntime(() -> {
            Throwable failure = selection.cancellationHookFailureFromRuntime();
            if (failure != null) receipt.failFromRuntime(failure);
            else receipt.completeFromRuntime(null);
        });
        return receipt;
    }

    /** Admission exhaustion is distinct from closure; no waiter is retained. */
    public static final class ChannelBackpressureException extends IllegalStateException {
        public ChannelBackpressureException(String message) {
            super(message);
        }
    }

    public static final class SelectAdmissionException extends IllegalArgumentException {
        public SelectAdmissionException(String message) {
            super(message);
        }
    }

    public static final class ChannelClosedException extends IllegalStateException {
        public ChannelClosedException(String message) {
            super(message);
        }
    }

    /**
     * One immediate owned-send attempt. Only COMMITTED consumes the payload.
     * A rejected attempt returns exactly the supplied object, including when
     * the channel was closed. The result intentionally contains no payload on
     * COMMITTED, so a guest binding can implement affine ownership transfer.
     *
     * <p>Host Java references are not linear: a compiler/guest lowering must
     * reject uses of the original binding after a committed send. This record
     * must not be described as guest-level ownership enforcement.</p>
     */
    public enum OwnedWriteOutcome {
        COMMITTED,
        BACKPRESSURE,
        CLOSED
    }

    public static final class OwnedTryWriteResult<T> {
        // Only this runtime can mint admission receipts. Do not expose a
        // publicly constructible record to a future guest ownership bridge.
        private final OwnedWriteOutcome outcome;
        private final T returnedPayload;

        private OwnedTryWriteResult(
                OwnedWriteOutcome outcome, T returnedPayload) {
            this.outcome = Objects.requireNonNull(outcome, "outcome");
            if (outcome == OwnedWriteOutcome.COMMITTED) {
                if (returnedPayload != null) {
                    throw new IllegalArgumentException(
                            "a committed send cannot return a second payload owner");
                }
            } else {
                Objects.requireNonNull(returnedPayload,
                        "a rejected send must return its original payload");
            }
            this.returnedPayload = returnedPayload;
        }

        public OwnedWriteOutcome outcome() {
            return outcome;
        }

        public T returnedPayload() {
            return returnedPayload;
        }

        public boolean committed() {
            return outcome == OwnedWriteOutcome.COMMITTED;
        }

        private static <T> OwnedTryWriteResult<T> accepted() {
            return new OwnedTryWriteResult<>(OwnedWriteOutcome.COMMITTED, null);
        }

        private static <T> OwnedTryWriteResult<T> rejected(
                OwnedWriteOutcome cause, T payload) {
            if (cause == OwnedWriteOutcome.COMMITTED) {
                throw new IllegalArgumentException(
                        "a committed result cannot carry a rejected payload");
            }
            return new OwnedTryWriteResult<>(cause, payload);
        }
    }

    /**
     * Read-only channel capability. It cannot write, close, or expose the
     * underlying bidirectional channel.
     */
    public static final class ReadChannel<T> {
        private final Channel<T> channel;

        private ReadChannel(Channel<T> channel) {
            this.channel = Objects.requireNonNull(channel, "channel");
        }

        public Optional<T> tryRead() {
            return channel.tryRead();
        }

        public OresFuture<T> readAsync() {
            return channel.readAsync();
        }

        public boolean isClosed() {
            return channel.isClosed();
        }

        private Channel<T> backingChannel() {
            return channel;
        }
    }

    /**
     * Write-only channel capability. It cannot read, close, or expose the
     * underlying bidirectional channel.
     */
    /**
     * Recoverable, non-registering write probe. A rejected payload remains
     * owned by the caller. The compiler must move its ownership into this
     * result only on Full/Closed, and into the channel only on Accepted.
     */
    public sealed interface TryWriteResult<T>
            permits TryWriteResult.Accepted, TryWriteResult.Full, TryWriteResult.Closed {
        record Accepted<T>() implements TryWriteResult<T> { }
        record Full<T>(T value) implements TryWriteResult<T> {
            public Full { Objects.requireNonNull(value, "rejected payload"); }
        }
        record Closed<T>(T value) implements TryWriteResult<T> {
            public Closed { Objects.requireNonNull(value, "rejected payload"); }
        }
    }

    public static final class WriteChannel<T> {
        private final Channel<T> channel;

        private WriteChannel(Channel<T> channel) {
            this.channel = Objects.requireNonNull(channel, "channel");
        }

        public boolean tryWrite(T value) {
            return channel.tryWrite(value);
        }

        /** Directional capability for immediate, recoverable owned attempts. */
        public OwnedTryWriteResult<T> tryWriteOwned(T value) {
            return channel.tryWriteOwned(value);
        }

        /** Guest-facing typed immediate write result (source try writech). */
        public TryWriteResult<T> tryWriteResult(T value) {
            return channel.tryWriteResult(value);
        }

        public OresFuture<Void> writeAsync(T value) {
            return channel.writeAsync(value);
        }

        public boolean isClosed() {
            return channel.isClosed();
        }

        private Channel<T> backingChannel() {
            return channel;
        }
    }

    /**
     * Bounded MPMC channel. Capacity zero is a rendezvous channel.
     *
     * <p>Null is deliberately rejected because Oreslang has no standalone null
     * value. Use Option<T> or an explicit signal/unit value instead.</p>
     */
    public static final class Channel<T> implements AutoCloseable {
        private final int capacity;
        private final int maxPendingRegistrations;
        private final ReadChannel<T> output;
        private final WriteChannel<T> input;
        private final java.util.ArrayDeque<T> buffer = new java.util.ArrayDeque<>();
        private final ArrayList<CaseRegistration> registrations = new ArrayList<>();
        private int quorumReadinessArms;
        /**
         * Actor inbox/continuation channels never participate in guest select.
         * They use one independent monitor per bounded FIFO, avoiding the
         * process-wide fair multi-channel coordinator convoy measured in Spin.
         * This is still Channel<T>, not a Java-owned actor storage bypass.
         */
        private final boolean runtimePrivateMailbox;
        private final Object runtimeMailboxLock = new Object();
        private boolean closed;
        private Throwable closeCause;

        public Channel(int capacity) {
            this(capacity, DEFAULT_MAX_PENDING_REGISTRATIONS);
        }

        /**
         * Pending operation quota counts registered select arms, not only
         * buffered values. A multi-arm select counts once per referenced arm;
         * it is admitted atomically across every participating channel.
         */
        public Channel(int capacity, int maxPendingRegistrations) {
            this(capacity, maxPendingRegistrations, false);
        }

        /**
         * Only ActorRuntime is authorized to construct a select-ineligible
         * channel. Guest and host general-purpose channels always retain the
         * existing global atomic multi-channel select coordinator.
         */
        static <T> Channel<T> runtimePrivateMailbox(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException(
                    "internal actor mailbox requires positive capacity");
            return new Channel<>(capacity, DEFAULT_MAX_PENDING_REGISTRATIONS, true);
        }

        private Channel(int capacity, int maxPendingRegistrations,
                boolean runtimePrivateMailbox) {
            if (capacity < 0) {
                throw new IllegalArgumentException(
                        "channel capacity cannot be negative");
            }
            if (maxPendingRegistrations < 1) {
                throw new IllegalArgumentException(
                        "max pending channel registrations must be positive");
            }
            this.capacity = capacity;
            this.maxPendingRegistrations = maxPendingRegistrations;
            this.runtimePrivateMailbox = runtimePrivateMailbox;
            this.output = new ReadChannel<>(this);
            this.input = new WriteChannel<>(this);
        }

        public int capacity() {
            return capacity;
        }

        public int maxPendingRegistrations() {
            return maxPendingRegistrations;
        }

        public int pendingRegistrations() {
            if (runtimePrivateMailbox) return 0;
            COORDINATOR.lock();
            try {
                return registrations.size() + quorumReadinessArms;
            } finally {
                COORDINATOR.unlock();
            }
        }

        public int size() {
            if (runtimePrivateMailbox) {
                synchronized (runtimeMailboxLock) { return buffer.size(); }
            }
            COORDINATOR.lock();
            try {
                return buffer.size();
            } finally {
                COORDINATOR.unlock();
            }
        }

        public boolean isEmpty() {
            return size() == 0;
        }

        public boolean isClosed() {
            if (runtimePrivateMailbox) {
                synchronized (runtimeMailboxLock) { return closed; }
            }
            COORDINATOR.lock();
            try {
                return closed;
            } finally {
                COORDINATOR.unlock();
            }
        }

        /** Stable write-only view; the full channel retains close authority. */
        public WriteChannel<T> input() {
            if (runtimePrivateMailbox) throw new IllegalStateException(
                    "runtime-private actor inbox cannot be exposed as a guest channel");
            return input;
        }

        /** Stable read-only view; the full channel retains close authority. */
        public ReadChannel<T> output() {
            if (runtimePrivateMailbox) throw new IllegalStateException(
                    "runtime-private actor inbox cannot be exposed as a guest channel");
            return output;
        }

        /**
         * Immediate receive probe. No waiter remains registered when this
         * method returns empty.
         */
        public Optional<T> tryRead() {
            if (runtimePrivateMailbox) {
                synchronized (runtimeMailboxLock) {
                    if (!buffer.isEmpty()) return Optional.of(buffer.removeFirst());
                    if (closed) throw closedFailure();
                    return Optional.empty();
                }
            }
            Optional<SelectResult> result =
                    SelectSet.of(read(this)).trySelect(SelectPolicy.PRIORITY);
            if (result.isEmpty()) return Optional.empty();
            @SuppressWarnings("unchecked")
            T value = (T) result.get().value();
            return Optional.of(value);
        }

        /** Commit an immediate read without publishing channel notifications under a caller lock. */
        Optional<T> tryReadDeferred(DeferredCommit publication) {
            Objects.requireNonNull(publication, "publication");
            if (runtimePrivateMailbox) throw new IllegalStateException("deferred read requires select channel");
            publication.begin();
            SelectRegistration registration = new SelectRegistration(
                    SelectSet.of(read(this)), SelectPolicy.PRIORITY);
            registration.deferredCommit = publication;
            registration.commitStart(true, publication.completions);
            if (publication.failure != null) {
                throw new java.util.concurrent.CompletionException(publication.failure);
            }
            if (publication.committedResult == null) return Optional.empty();
            @SuppressWarnings("unchecked")
            T value = (T) publication.committedResult.value();
            return Optional.of(value);
        }

        /** The position of the last queued value of an actor mailbox that matches, from 1; 0 if none does. */
        int lastQueued(java.util.function.Predicate<? super T> matches) {
            if (!runtimePrivateMailbox) throw new IllegalStateException("only an actor mailbox can be inspected");
            synchronized (runtimeMailboxLock) {
                int position = 0, last = 0;
                for (T value : buffer) {
                    position++;
                    if (matches.test(value)) last = position;
                }
                return last;
            }
        }

        /** Runtime-only drain of committed mailbox values, including after close. */
        boolean drainOne(java.util.function.Consumer<? super T> consumer) {
            Objects.requireNonNull(consumer, "consumer");
            if (runtimePrivateMailbox) {
                T value;
                synchronized (runtimeMailboxLock) {
                    if (buffer.isEmpty()) return false;
                    value = buffer.removeFirst();
                }
                // Never invoke cleanup or Future/guest callbacks while holding
                // a mailbox monitor; STOP may re-enter actor accounting.
                consumer.accept(value);
                return true;
            }
            ArrayList<Runnable> completions = new ArrayList<>();
            T value;
            COORDINATOR.lock();
            try {
                if (buffer.isEmpty()) return false;
                value = buffer.removeFirst();
                // Draining creates a slot for a pending writer. It must run the
                // same arbitration path as ordinary channel reads; otherwise
                // admitted writers can remain stuck until unrelated channel
                // activity wakes the coordinator.
                pumpLocked(completions);
            } finally {
                COORDINATOR.unlock();
            }
            Throwable consumerFailure = null;
            try {
                // FIFO: deliver the older buffered value before publishing
                // newly admitted writes; retain a failing consumer as primary.
                consumer.accept(value);
            } catch (RuntimeException | Error failure) {
                consumerFailure = failure;
                throw failure;
            } finally {
                // Preserve the consumer's exception as the primary failure,
                // without abandoning any already-committed writer completion.
                final Throwable primary = consumerFailure;
                runAfterPreservingFailure(primary, () -> runCompletions(completions));
            }
            return true;
        }

        /**
         * Immediate send probe. No waiter remains registered when this returns
         * false.
         */
        public boolean tryWrite(T value) {
            requireValue(value);
            if (runtimePrivateMailbox) {
                synchronized (runtimeMailboxLock) {
                    if (closed) throw closedFailure();
                    if (buffer.size() >= capacity) return false;
                    buffer.addLast(value);
                    return true;
                }
            }
            return SelectSet.of(write(this, value))
                    .trySelect(SelectPolicy.PRIORITY)
                    .isPresent();
        }

        /** Commit one normal channel write, leaving notification ownership with the caller. */
        boolean tryWriteDeferred(T value, DeferredCommit publication) {
            requireValue(value);
            Objects.requireNonNull(publication, "publication");
            if (runtimePrivateMailbox) throw new IllegalStateException("deferred write requires select channel");
            publication.begin();
            SelectRegistration registration = new SelectRegistration(
                    SelectSet.of(write(this, value)), SelectPolicy.PRIORITY);
            registration.deferredCommit = publication;
            registration.commitStart(true, publication.completions);
            if (publication.failure != null) {
                throw new java.util.concurrent.CompletionException(publication.failure);
            }
            return publication.committedResult != null;
        }

        /**
         * Immediate, non-parking send with a recoverable rejection result.
         * Reuse tryWrite's select coordinator: a second queue or capacity
         * pre-check would introduce a close/reader admission race.
         *
         * <p>The only recoverable terminal results here are BACKPRESSURE
         * (no value committed) and CLOSED (closure won admission). The
         * asynchronous writeAsync API remains non-recoverable until a
         * separate cancellation-safe escrow and affine guest contract exist.
         * Guest code uses {@link #tryWriteResult(Object)} instead.</p>
         */
        public OwnedTryWriteResult<T> tryWriteOwned(T value) {
            requireValue(value);
            try {
                return tryWrite(value)
                        ? OwnedTryWriteResult.accepted()
                        : OwnedTryWriteResult.rejected(
                                OwnedWriteOutcome.BACKPRESSURE, value);
            } catch (java.util.concurrent.CompletionException failure) {
                if (OresFuture.unwrap(failure) instanceof ChannelClosedException) {
                    return OwnedTryWriteResult.rejected(
                            OwnedWriteOutcome.CLOSED, value);
                }
                throw failure;
            }
        }

        /**
         * Typed immediate send result, sharing the existing linearizable
         * select admission and returning the original payload on rejection.
         * No waiter or pending write survives Full/Closed. Closed is decoded
         * only from ChannelClosedException, not from arbitrary failures.
         *
         * This host primitive is also the guest interpreter's immediate
         * write result path. Only the Java-host tryWrite(T) compatibility API
         * remains Boolean; source try writech returns TryWriteResult<T>.
         */
        public TryWriteResult<T> tryWriteResult(T value) {
            requireValue(value);
            try {
                return tryWrite(value)
                        ? new TryWriteResult.Accepted<>()
                        : new TryWriteResult.Full<>(value);
            } catch (java.util.concurrent.CompletionException failure) {
                if (OresFuture.unwrap(failure) instanceof ChannelClosedException) {
                    return new TryWriteResult.Closed<>(value);
                }
                throw failure;
            }
        }

        /**
         * Scheduler-friendly receive registration.
         */
        public OresFuture<T> readAsync() {
            if (runtimePrivateMailbox) throw new IllegalStateException(
                    "runtime-private actor inbox cannot register async select readers");
            OresFuture<SelectResult> selected =
                    SelectSet.of(read(this)).selectAsync(SelectPolicy.PRIORITY);
            return mapSelection(selected, result -> {
                @SuppressWarnings("unchecked")
                T value = (T) result.value();
                return value;
            });
        }

        /**
         * Scheduler-friendly send registration.
         */
        public OresFuture<Void> writeAsync(T value) {
            requireValue(value);
            if (runtimePrivateMailbox) throw new IllegalStateException(
                    "runtime-private actor inbox cannot register async select writers");
            OresFuture<SelectResult> selected =
                    SelectSet.of(write(this, value))
                            .selectAsync(SelectPolicy.PRIORITY);
            return mapSelection(selected, ignored -> null);
        }

        /** Single-write registration with notifications drained by the caller after unlocking. */
        OresFuture<Void> writeAsyncDeferred(T value, DeferredCommit publication) {
            requireValue(value);
            Objects.requireNonNull(publication, "publication");
            if (runtimePrivateMailbox) throw new IllegalStateException("deferred write requires select channel");
            publication.begin();
            SelectRegistration registration = new SelectRegistration(
                    SelectSet.of(write(this, value)), SelectPolicy.PRIORITY);
            // A single write has no Future arms to attach. Do not set deferredCommit:
            // that immediate-only receipt belongs to the synchronous probe path.
            registration.commitStart(false, publication.completions);
            publication.completions.add(registration::cancelIfOwnerClosed);
            return mapSelection(registration.future, ignored -> null);
        }

        /** Close and commit drainage before caller-owned notification publication. */
        void closeDeferred(DeferredCommit publication) {
            Objects.requireNonNull(publication, "publication");
            if (runtimePrivateMailbox) throw new IllegalStateException("deferred close requires select channel");
            publication.begin();
            COORDINATOR.lock();
            try {
                if (closed) return;
                closed = true;
                pumpLocked(publication.completions);
            } finally {
                COORDINATOR.unlock();
            }
        }

        private void requireValue(T value) {
            Objects.requireNonNull(
                    value,
                    "Oreslang channels cannot carry null; use Option<T>");
        }

        private ChannelClosedException closedFailure() {
            ChannelClosedException failure =
                    new ChannelClosedException("channel is closed");
            if (closeCause != null) failure.initCause(closeCause);
            return failure;
        }

        @Override
        public void close() {
            close(null);
        }

        /**
         * Close preserves already-buffered values for readers. Once the buffer
         * is drained, reads fail; writes fail immediately. Pending selections
         * re-arbitrate atomically across all of their cases.
         */
        public void close(Throwable cause) {
            if (runtimePrivateMailbox) {
                synchronized (runtimeMailboxLock) {
                    if (closed) return;
                    closed = true;
                    closeCause = cause;
                }
                return;
            }
            ArrayList<Runnable> completions = new ArrayList<>();
            COORDINATOR.lock();
            try {
                if (closed) return;
                closed = true;
                closeCause = cause;
                pumpLocked(completions);
            } finally {
                COORDINATOR.unlock();
            }
            runCompletions(completions);
        }
    }

    /**
     * Runtime-side descriptor protocol for the source-level Selectable<T> trait.
     * One invocation reduces a source to one NEXT event operation. The method
     * must be side-effect-free: no subscriptions, waiting, consumption, guest
     * callbacks, or producer scheduling; only an approved SelectCase descriptor.
     *
     * <p>Java host callers are trusted; the Oreslang compiler must statically
     * enforce pure/effect-safe descriptions before opening this adapter to
     * guest-defined traits. The winner coordinator still only accepts the
     * sealed channel/Future cases below.</p>
     */
    @FunctionalInterface
    public interface Selectable<T> {
        SelectCase selectNext();
    }

    /**
     * Canonical descriptor-only channel next-event source. It stores only a
     * read capability: even a malicious caller cannot use this adapter to
     * introduce producer-side writes or consume a value during description.
     * The select winner coordinator performs the actual read exactly once.
     */
    public record ChannelReadSelectable<T>(ReadChannel<T> channel)
            implements Selectable<T> {
        public ChannelReadSelectable {
            Objects.requireNonNull(channel, "channel");
        }

        @Override
        public SelectCase selectNext() {
            return read(channel);
        }
    }

    public static <T> ChannelReadSelectable<T> selectableRead(ReadChannel<T> channel) {
        return new ChannelReadSelectable<>(channel);
    }

    public static <T> ChannelReadSelectable<T> selectableRead(Channel<T> channel) {
        return selectableRead(Objects.requireNonNull(channel, "channel").output());
    }

    public sealed interface SelectCase permits ReadCase, WriteCase, FutureCase, DefaultCase { }

    /**
     * Public select descriptors expose only their directional endpoint. The
     * coordinator unwraps the shared channel privately for atomic arbitration.
     */
    public record ReadCase<T>(ReadChannel<T> channel) implements SelectCase {
        public ReadCase {
            Objects.requireNonNull(channel, "channel");
        }

        /** Source-compatible constructor for callers that own a full channel. */
        public ReadCase(Channel<T> channel) {
            this(Objects.requireNonNull(channel, "channel").output());
        }
    }

    public record WriteCase<T>(WriteChannel<T> channel, T value)
            implements SelectCase {
        public WriteCase {
            Objects.requireNonNull(channel, "channel");
            Objects.requireNonNull(
                    value,
                    "Oreslang channels cannot carry null; use Option<T>");
        }

        /** Source-compatible constructor for callers that own a full channel. */
        public WriteCase(Channel<T> channel, T value) {
            this(Objects.requireNonNull(channel, "channel").input(), value);
        }
    }

    /** One immutable Future completion, not another concurrently running actor. */
    public record FutureCase<T>(OresFuture<T> future) implements SelectCase {
        public FutureCase {
            Objects.requireNonNull(future, "future");
        }
    }

    public record DefaultCase() implements SelectCase { }

    public static <T> FutureCase<T> await(OresFuture<T> future) {
        return new FutureCase<>(future);
    }

    public static <T> ReadCase<T> read(Channel<T> channel) {
        return new ReadCase<>(channel);
    }

    public static <T> ReadCase<T> read(ReadChannel<T> channel) {
        return new ReadCase<>(channel);
    }

    public static <T> WriteCase<T> write(Channel<T> channel, T value) {
        return new WriteCase<>(channel, value);
    }

    public static <T> WriteCase<T> write(WriteChannel<T> channel, T value) {
        return new WriteCase<>(channel, value);
    }

    public static DefaultCase defaultCase() {
        return new DefaultCase();
    }

    /**
     * Reusable select descriptor. Static and dynamic source select lower to
     * this same primitive.
     */
    /** Opaque host-side site identity; never a guest value or an exposed AtomicLong.
     * A source site has a fixed arm layout and one cursor per actor incarnation
     * (or root evaluator). Fresh descriptors may reference it concurrently.
     */
    public static final class StaticSiteCursor {
        private final AtomicLong position;
        public StaticSiteCursor() { this(0L); }
        StaticSiteCursor(long initial) { position = new AtomicLong(initial); }
        long positionForTesting() { return position.get(); }
        // Compatibility only for older host callers; the compiler never uses this.
        long advanceLegacyTicket() {
            return position.getAndUpdate(value -> Math.addExact(value, 1L));
        }
    }

    public static final class SelectSet {
        private final List<SelectCase> cases;
        private final AtomicLong fairCursor;
        private final boolean countedReadEnd;

        public SelectSet(Collection<? extends SelectCase> cases) {
            this(cases, 0L);
        }

        /**
         * Compiler/runtime hook for static select sites that rebuild evaluated
         * case values each execution but retain one deterministic fairness
         * ticket.
         */
        public SelectSet(
                Collection<? extends SelectCase> cases,
                long initialFairCursor) {
            this(cases, new AtomicLong(initialFairCursor));
        }

        /** Host/compiler-only source-site factory. Fresh registrations and evaluated
         * cases share only the incarnation/site FAIR cursor. Rotation occurs at
         * the existing coordinator commit, never at descriptor construction. */
        public static SelectSet forStaticSite(Collection<? extends SelectCase> cases,
                                              StaticSiteCursor cursor) {
            return new SelectSet(cases, Objects.requireNonNull(cursor, "cursor").position);
        }

        // Dynamic plan generations share a cursor only with their immutable snapshot.
        // Old completions cannot rotate a newer generation's FAIR state.
        private SelectSet(
                Collection<? extends SelectCase> cases,
                AtomicLong sharedFairCursor) {
            this(cases, sharedFairCursor, false);
        }

        // Host-only opt-in. Ordinary selects retain their closed-channel error
        // semantics. A counted read needs an identifiable graceful EOF so it
        // can retire that source without counting an event.
        static SelectSet countedReads(Collection<? extends SelectCase> cases, long cursor) {
            for (var candidate : cases) {
                if (!(candidate instanceof ReadCase<?> || candidate instanceof FutureCase<?>))
                    throw new SelectAdmissionException("counted selection requires read/Future cases");
            }
            return new SelectSet(cases, new AtomicLong(cursor), true);
        }

        private SelectSet(Collection<? extends SelectCase> cases,
                          AtomicLong sharedFairCursor, boolean countedReadEnd) {
            Objects.requireNonNull(cases, "cases");
            this.countedReadEnd = countedReadEnd;
            this.fairCursor = Objects.requireNonNull(sharedFairCursor, "sharedFairCursor");
            if (cases.isEmpty()) {
                throw new IllegalArgumentException(
                        "select requires at least one case");
            }
            if (cases.size() > MAX_SELECT_CASES) {
                throw new SelectAdmissionException(
                        "select case count exceeds maximum " + MAX_SELECT_CASES);
            }
            this.cases = List.copyOf(cases);
            long defaults = this.cases.stream()
                    .filter(DefaultCase.class::isInstance)
                    .count();
            if (defaults > 1) {
                throw new IllegalArgumentException(
                        "select permits at most one default case");
            }
        }

        public static SelectSet of(SelectCase... cases) {
            return new SelectSet(List.of(cases));
        }

        public static SelectSet from(Iterable<? extends SelectCase> cases) {
            ArrayList<SelectCase> copy = new ArrayList<>();
            for (SelectCase selectCase : cases) {
                if (copy.size() == MAX_SELECT_CASES) {
                    throw new IllegalArgumentException(
                            "select case count exceeds maximum " + MAX_SELECT_CASES);
                }
                copy.add(Objects.requireNonNull(selectCase));
            }
            return new SelectSet(copy);
        }

        /**
         * Reduce heterogeneous trusted sources to exactly one operation each
         * BEFORE acquiring the atomic coordinator. Describing a candidate
         * must never await or consume its next event. A default is a select
         * control arm, not a one-event Selectable source.
         */
        public static SelectSet fromSelectables(
                Iterable<? extends Selectable<?>> selectables) {
            Objects.requireNonNull(selectables, "selectables");
            ArrayList<SelectCase> cases = new ArrayList<>();
            for (Selectable<?> selectable : selectables) {
                if (cases.size() >= MAX_SELECT_CASES) {
                    throw new SelectAdmissionException(
                            "selectable source quota exceeded: " + MAX_SELECT_CASES);
                }
                SelectCase operation = Objects.requireNonNull(
                        Objects.requireNonNull(selectable, "selectable source").selectNext(),
                        "selectNext must produce one operation");
                // A Selectable describes consumption of one NEXT event.
                // Producer writes and select-control defaults are never
                // admissible, even when returned by a trusted host adapter.
                // Validate before registering or arbitrating any case.
                if (!(operation instanceof ReadCase<?>)
                        && !(operation instanceof FutureCase<?>)) {
                    throw new IllegalArgumentException(
                            "Selectable<T> must reduce to a read or Future arm");
                }
                cases.add(operation);
            }
            return new SelectSet(cases);
        }

        /**
         * Map insertion/value iteration order defines the case index/order.
         * The language may add keyed SelectResult metadata later without
         * changing selection arbitration.
         */
        public static SelectSet fromMap(Map<?, ? extends SelectCase> cases) {
            Objects.requireNonNull(cases, "cases");
            return new SelectSet(cases.values());
        }

        public List<SelectCase> cases() {
            return cases;
        }

        public OresFuture<SelectResult> selectAsync() {
            return selectAsync(SelectPolicy.FAIR);
        }

        public OresFuture<SelectResult> selectAsync(SelectPolicy policy) {
            SelectRegistration registration =
                    new SelectRegistration(
                            this,
                            Objects.requireNonNull(policy, "policy"));
            registration.start(false);
            return registration.future;
        }

        /**
         * Package-private deterministic race seam for runtime regression tests.
         * Observers run only in explicitly opted-in test selections; the normal
         * select path never executes injected callbacks.
         */
        OresFuture<SelectResult> selectAsyncForTesting(
                SelectPolicy policy,
                java.util.function.Consumer<OresFuture<SelectResult>> onCreated,
                Runnable afterWaiterAttached) {
            return selectAsyncForTesting(policy, onCreated, afterWaiterAttached, null);
        }

        /** Opt-in observer for the critical decision-to-late-detach window. */
        OresFuture<SelectResult> selectAsyncForTesting(
                SelectPolicy policy,
                java.util.function.Consumer<OresFuture<SelectResult>> onCreated,
                Runnable afterWaiterAttached,
                Runnable beforeLateWaiterDetached) {
            SelectRegistration registration =
                    new SelectRegistration(this,
                            Objects.requireNonNull(policy, "policy"),
                            Objects.requireNonNull(afterWaiterAttached, "afterWaiterAttached"),
                            beforeLateWaiterDetached);
            Objects.requireNonNull(onCreated, "onCreated").accept(registration.future);
            registration.start(false);
            return registration.future;
        }

        public Optional<SelectResult> trySelect() {
            return trySelect(SelectPolicy.FAIR);
        }

        public Optional<SelectResult> trySelect(SelectPolicy policy) {
            SelectRegistration registration =
                    new SelectRegistration(
                            this,
                            Objects.requireNonNull(policy, "policy"));
            return registration.tryNow();
        }

        private int[] initialOrder(SelectPolicy policy) {
            int count = cases.size();
            int[] order = new int[count];

            if (policy == SelectPolicy.PRIORITY) {
                for (int i = 0; i < count; i++) order[i] = i;
                return order;
            }

            if (policy == SelectPolicy.FAIR) {
                int start = Math.floorMod(fairCursor.get(), count);
                for (int i = 0; i < count; i++) {
                    order[i] = (start + i) % count;
                }
                return order;
            }

            for (int i = 0; i < count; i++) order[i] = i;
            for (int i = count - 1; i > 0; i--) {
                int j = ThreadLocalRandom.current().nextInt(i + 1);
                int tmp = order[i];
                order[i] = order[j];
                order[j] = tmp;
            }
            return order;
        }

        private void selected(int index, SelectPolicy policy) {
            // Default did not perform I/O and must not rotate FAIR credit.
            if (policy == SelectPolicy.FAIR && !cases.isEmpty()
                    && !(cases.get(index) instanceof DefaultCase)) {
                fairCursor.set((index + 1L) % cases.size());
            }
        }
    }

    /**
     * Optional reusable execution plan for repeated or dynamically assembled
     * selections.
     *
     * <p>A SelectPlan is deliberately a layer over {@link SelectSet}, not a
     * replacement for it. Existing select lowering may continue constructing
     * and executing SelectSet directly. Plans only retain immutable case
     * descriptors plus the SelectSet fairness cursor; every invocation still
     * creates a fresh SelectRegistration and therefore preserves the existing
     * atomic arbitration, cancellation, loser-detachment, close, and Future
     * semantics.</p>
     *
     * <p>This split gives the compiler a safe optimization target for static
     * select sites and gives dynamic select code an explicit reusable value.
     * It intentionally does not keep live channel waiters armed between
     * invocations. Persistent waiter reuse is a separate optimization that
     * would require a stronger generation/winner protocol.</p>
     */
    /**
     * Persistent writes must never retain a mutable guest/host payload.
     * This deliberately conservative Copy gate is not a substitute for
     * compile-time ownership and lifetime checking.
     */
    private static boolean isExactImmutableScalar(Object value) {
        if (value == null) return false;
        Class<?> type = value.getClass();
        return type == String.class || type == Boolean.class
                || type == Character.class || type == Byte.class
                || type == Short.class || type == Integer.class
                || type == Long.class || type == Float.class
                || type == Double.class || type == java.math.BigInteger.class
                || type == java.math.BigDecimal.class || type == OresSymbol.class;
    }

    private static void requireReusableCase(SelectCase selectCase) {
        if (selectCase instanceof WriteCase<?> write
                && !isExactImmutableScalar(write.value())) {
            throw new IllegalArgumentException(
                    "reusable select write requires an immutable Copy payload");
        }
    }

    public static final class SelectPlan {
        private final SelectSet set;

        public SelectPlan(Collection<? extends SelectCase> cases) {
            this(new SelectSet(cases));
        }

        private SelectPlan(SelectSet set) {
            this.set = Objects.requireNonNull(set, "set");
            for (SelectCase selectCase : set.cases()) {
                requireReusableCase(selectCase);
            }
        }

        public static SelectPlan of(SelectCase... cases) {
            return new SelectPlan(SelectSet.of(cases));
        }

        public static SelectPlan from(Iterable<? extends SelectCase> cases) {
            return new SelectPlan(SelectSet.from(cases));
        }

        public static SelectPlan fromMap(Map<?, ? extends SelectCase> cases) {
            return new SelectPlan(SelectSet.fromMap(cases));
        }

        public List<SelectCase> cases() {
            return set.cases();
        }

        /** The descriptor is reusable, but selection registrations never are. */
        public SelectSet selectSetSnapshot() {
            return set;
        }

        public OresFuture<SelectResult> selectAsync() {
            return set.selectAsync();
        }

        public OresFuture<SelectResult> selectAsync(SelectPolicy policy) {
            return set.selectAsync(policy);
        }

        public Optional<SelectResult> trySelect() {
            return set.trySelect();
        }

        public Optional<SelectResult> trySelect(SelectPolicy policy) {
            return set.trySelect(policy);
        }
    }

    /**
     * Mutation-friendly select plan retaining only reusable case descriptors,
     * never armed waiters or completion authority. Insertion order defines
     * index order; keyed selections pin that order to one immutable generation.
     *
     * <p>Each select creates a fresh, bounded SelectRegistration through the
     * underlying SelectSet. This preserves Channel, Future and cancellation
     * semantics (including late Future waiter detachment) from the current
     * runtime rather than implementing a second arbitration path.
     */
    public static final class DynamicSelectPlan<K> {
        private final LinkedHashMap<K, SelectCase> entries = new LinkedHashMap<>();
        // One cursor per structural generation: late old wins never rotate a
        // newer generation. Mutations do not acquire COORDINATOR.
        private AtomicLong fairness = new AtomicLong();
        private long version;
        // The fast path performs one volatile read, not a plan monitor entry.
        private volatile Snapshot<K> cached;

        private record Snapshot<K>(long version, List<K> keys, SelectSet set) { }

        public record PlannedResult<K>(long version, K key, SelectResult selection) {
            public PlannedResult {
                Objects.requireNonNull(key, "key");
                Objects.requireNonNull(selection, "selection");
            }
        }

        public DynamicSelectPlan() { }

        /** Lists become stable zero-based keyed dynamic cases. */
        public static DynamicSelectPlan<Integer> fromList(
                Iterable<? extends SelectCase> initial) {
            Objects.requireNonNull(initial, "initial");
            DynamicSelectPlan<Integer> plan = new DynamicSelectPlan<>();
            int index = 0;
            for (SelectCase selectCase : initial) {
                if (index == MAX_SELECT_CASES) {
                    throw new SelectAdmissionException(
                            "dynamic select case count exceeds maximum " + MAX_SELECT_CASES);
                }
                plan.put(index++, Objects.requireNonNull(selectCase, "selectCase"));
            }
            return plan;
        }

        public DynamicSelectPlan(Map<? extends K, ? extends SelectCase> initial) {
            Objects.requireNonNull(initial, "initial");
            for (Map.Entry<? extends K, ? extends SelectCase> entry : initial.entrySet()) {
                put(entry.getKey(), entry.getValue());
            }
        }

        /**
         * Admit only sealed immutable scalar key implementations. Never invoke
         * user hashCode/equals while holding the plan monitor or retain mutable
         * key identity in a pending snapshot. Exact classes also exclude
         * subclasses of BigInteger/BigDecimal with overridden host behavior.
         */
        private static void requireStableKey(Object key) {
            Objects.requireNonNull(key, "key");
            if (!isExactImmutableScalar(key)) {
                throw new IllegalArgumentException(
                        "dynamic select key requires immutable scalar identity");
            }
        }

        /**
         * Mutations publish a new generation. Replacements retain their key's
         * insertion position; failed duplicates and quota checks are atomic.
         */
        public synchronized void put(K key, SelectCase selectCase) {
            requireStableKey(key);
            requireReusableCase(Objects.requireNonNull(selectCase, "selectCase"));
            if (!entries.containsKey(key) && entries.size() >= MAX_SELECT_CASES) {
                throw new SelectAdmissionException(
                        "dynamic select case count exceeds maximum " + MAX_SELECT_CASES);
            }
            if (selectCase instanceof DefaultCase) {
                for (Map.Entry<K, SelectCase> entry : entries.entrySet()) {
                    if (!entry.getKey().equals(key)
                            && entry.getValue() instanceof DefaultCase) {
                        throw new IllegalArgumentException(
                                "select permits at most one default case");
                    }
                }
            }
            long nextVersion = Math.addExact(version, 1L);
            entries.put(key, selectCase);
            fairness = new AtomicLong(fairness.get());
            version = nextVersion;
            cached = null;
        }

        /** Existing in-flight selections keep their original snapshot. */
        public synchronized boolean remove(K key) {
            requireStableKey(key);
            if (!entries.containsKey(key)) return false;
            long nextVersion = Math.addExact(version, 1L);
            entries.remove(key);
            fairness = new AtomicLong(fairness.get());
            version = nextVersion;
            cached = null;
            return true;
        }

        public synchronized long version() {
            return version;
        }

        public synchronized int size() {
            return entries.size();
        }

        public synchronized List<K> keys() {
            return List.copyOf(entries.keySet());
        }

        /**
         * Snapshot capture is the select's plan-version linearization point.
         * Concurrent mutations may complete after the capture but before
         * registration; the in-flight operation still owns the old generation.
         */
        private Snapshot<K> snapshot() {
            Snapshot<K> result = cached;
            if (result != null) return result;
            synchronized (this) {
                result = cached;
                if (result != null) return result;
                if (entries.isEmpty()) {
                    throw new IllegalStateException("cannot select from an empty dynamic plan");
                }
                result = new Snapshot<>(
                        version, List.copyOf(entries.keySet()),
                        new SelectSet(entries.values(), fairness));
                cached = result;
                return result;
            }
        }

        public SelectSet selectSetSnapshot() {
            return snapshot().set();
        }

        public OresFuture<SelectResult> selectAsync() {
            return selectAsync(SelectPolicy.FAIR);
        }

        public OresFuture<SelectResult> selectAsync(SelectPolicy policy) {
            return snapshot().set().selectAsync(policy);
        }

        public Optional<SelectResult> trySelect() {
            return trySelect(SelectPolicy.FAIR);
        }

        public Optional<SelectResult> trySelect(SelectPolicy policy) {
            return snapshot().set().trySelect(policy);
        }

        public OresFuture<PlannedResult<K>> selectKeyedAsync(SelectPolicy policy) {
            Snapshot<K> selected = snapshot();
            return mapSelection(
                    selected.set().selectAsync(policy),
                    result -> new PlannedResult<>(
                            selected.version(), selected.keys().get(result.index()), result));
        }

        public Optional<PlannedResult<K>> trySelectKeyed(SelectPolicy policy) {
            Snapshot<K> selected = snapshot();
            return selected.set().trySelect(policy)
                    .map(result -> new PlannedResult<>(
                            selected.version(), selected.keys().get(result.index()), result));
        }
    }

    private static final class CaseRegistration {
        private final SelectRegistration selection;
        private final int index;
        private final SelectCase selectCase;
        private final long ticket;

        private CaseRegistration(
                SelectRegistration selection,
                int index,
                SelectCase selectCase) {
            this.selection = selection;
            this.index = index;
            this.selectCase = selectCase;
            this.ticket = nextTicket++;
        }

        private Channel<?> channel() {
            if (selectCase instanceof ReadCase<?> read) return read.channel().backingChannel();
            if (selectCase instanceof WriteCase<?> write) return write.channel().backingChannel();
            throw new IllegalStateException(
                    "only channel cases have channel registrations");
        }

        private SelectOperation operation() {
            if (selectCase instanceof ReadCase<?>) return SelectOperation.READ;
            if (selectCase instanceof WriteCase<?>) return SelectOperation.WRITE;
            if (selectCase instanceof FutureCase<?>) return SelectOperation.FUTURE;
            return SelectOperation.DEFAULT;
        }

        private Object writeValue() {
            return ((WriteCase<?>) selectCase).value();
        }
    }

    private static final class SelectRegistration {
        private final SelectSet set;
        private final SelectPolicy policy;
        /** Registration ticket order and fixed RANDOM/PRIORITY scan order. */
        private int[] order;
        private final ArrayList<CaseRegistration> registrations =
                new ArrayList<>();
        /**
         * Direct lookup by source arm index. Arbitration repeatedly checks
         * up to MAX_SELECT_CASES arms under the global coordinator; scanning
         * the registration list for every arm would make each probe quadratic.
         * Indexed slots are populated/cleared only under COORDINATOR.
         */
        private final CaseRegistration[] registeredByIndex;
        /** Detached on any winner/cancellation; never cancels a shared producer Future. */
        private final ArrayList<OresFuture.RuntimeWaiterRegistration<?>> futureWaiters =
                new ArrayList<>();
        private final int defaultIndex;
        private final OresFuture<SelectResult> future;
        private final Runnable afterWaiterAttachedForTesting;
        private final Runnable beforeLateWaiterDetachedForTesting;
        private boolean decided;
        private boolean registered;
        private DeferredCommit deferredCommit;
        /** Scheduler whose turn started this operation; null for host callers. */
        private final OresScheduler owner = OresScheduler.current();
        /** Registrations that can still return after a selection was committed. */
        private int attachingFutureWaiters;
        /** Completion publication is held until in-flight listener attachments detach. */
        private final ArrayList<Runnable> deferredPublication = new ArrayList<>();

        private SelectRegistration(SelectSet set, SelectPolicy policy) {
            this(set, policy, null, null);
        }

        private SelectRegistration(SelectSet set, SelectPolicy policy,
                Runnable afterWaiterAttachedForTesting,
                Runnable beforeLateWaiterDetachedForTesting) {
            this.set = set;
            this.policy = policy;
            this.afterWaiterAttachedForTesting = afterWaiterAttachedForTesting;
            this.beforeLateWaiterDetachedForTesting = beforeLateWaiterDetachedForTesting;
            this.registeredByIndex = new CaseRegistration[set.cases.size()];

            int foundDefault = -1;
            for (int i = 0; i < set.cases.size(); i++) {
                if (set.cases.get(i) instanceof DefaultCase) {
                    foundDefault = i;
                    break;
                }
            }
            this.defaultIndex = foundDefault;
            this.future = new OresFuture<>(
                    this::cancelAdmission,
                    () -> { });
        }

        /** A turn still running during its scheduler's close may register after the sweep. */
        private void cancelIfOwnerClosed() {
            if (owner != null && owner.isClosed()) retireWithOwner();
        }

        /**
         * Withdraw the operation and settle it as a CancellationException failure.
         * Not future.cancel(): mapSelection leaves its outer Future to whoever
         * cancelled that one, so it would stay pending.
         */
        private void retireWithOwner() {
            if (cancelAdmission()) {
                publishAfterAttachment(() -> future.failFromRuntime(ownerClosed()));
            }
        }

        private boolean cancelAdmission() {
            ArrayList<Runnable> cleanups = new ArrayList<>();
            COORDINATOR.lock();
            try {
                if (decided) return false;
                decided = true;
                unregisterLocked(this, cleanups);
                return true;
            } finally {
                COORDINATOR.unlock();
                // Producer queues may be large even when this select is bounded.
                // Never scan/remove their waiters under the channel coordinator.
                runCompletions(cleanups);
            }
        }

        private void commitStart(boolean immediateOnly, ArrayList<Runnable> completions) {
            COORDINATOR.lock();
            try {
                // Even when the retained-waiter quota is full, a ready
                // rendezvous or immediate probe must be able to make progress.
                // A transient registration is held only while under the lock.
                registerLocked(this);
                pumpLocked(completions);

                if (!decided && defaultIndex >= 0) {
                    commitSingleLocked(
                            caseOrDefault(defaultIndex),
                            new SelectResult(
                                    defaultIndex,
                                    SelectOperation.DEFAULT,
                                    null),
                            completions);
                }

                if (!decided && !immediateOnly
                        && exceedsPendingBudgetLocked(this)) {
                    decided = true;
                    unregisterLocked(this, completions);
                    completions.add(() -> future.failFromRuntime(
                            new ChannelBackpressureException(
                                    "channel pending registration budget exhausted")));
                }

                if (!decided && !immediateOnly && activeArmRegistrations > MAX_PENDING_SELECT_ARM_REGISTRATIONS) {
                    // Ready operations have already been given a chance to commit.
                    decided = true;
                    unregisterLocked(this, completions);
                    completions.add(() -> future.failFromRuntime(
                            new SelectAdmissionException(
                                    "pending select arm registration quota exceeded")));
                }

                if (!decided && !immediateOnly && ACTIVE.size() + QUORUM_READINESS.size() > MAX_PENDING_SELECTS) {
                    decided = true;
                    unregisterLocked(this, completions);
                    completions.add(() -> future.failFromRuntime(
                            new SelectAdmissionException(
                                    "pending select registration quota exceeded")));
                }

                if (!decided && immediateOnly) {
                    decided = true;
                    unregisterLocked(this, completions);
                }
            } finally {
                COORDINATOR.unlock();
            }
        }

        private void start(boolean immediateOnly) {
            ArrayList<Runnable> completions = new ArrayList<>();
            commitStart(immediateOnly, completions);
            Throwable publicationFailure = null;
            try {
                runCompletions(completions);
            } catch (RuntimeException | Error failure) {
                publicationFailure = failure;
                throw failure;
            } finally {
                // A failure in an unrelated committed completion must not
                // leave this registered selection without Future wakeups.
                if (!immediateOnly) {
                    final Throwable primary = publicationFailure;
                    runAfterPreservingFailure(primary, this::attachFutureWaiters);
                    cancelIfOwnerClosed();
                }
            }
        }

        private void attachFutureWaiters() {
            List<CaseRegistration> pending;
            COORDINATOR.lock();
            try {
                if (decided) return;
                pending = List.copyOf(registrations);
            } finally {
                COORDINATOR.unlock();
            }
            for (CaseRegistration registration : pending) {
                if (!(registration.selectCase instanceof FutureCase<?> candidate)) continue;
                // Claim the attachment lifetime before leaving the coordinator.
                // Committed results cannot be published while this claim lives.
                COORDINATOR.lock();
                try {
                    if (decided) return;
                    attachingFutureWaiters++;
                } finally {
                    COORDINATOR.unlock();
                }
                OresFuture.RuntimeWaiterRegistration<?> waiter = null;
                // Ordinary pending listeners never need a drain snapshot.
                List<Runnable> readyToPublish = null;
                try {
                    waiter = candidate.future().whenCompleteRuntimeCancellable(
                            (ignored, failure) -> futureBecameReady());
                    if (afterWaiterAttachedForTesting != null) {
                        afterWaiterAttachedForTesting.run();
                    }
                } finally {
                    boolean lost;
                    COORDINATOR.lock();
                    try {
                        lost = decided;
                        if (!lost && waiter != null) futureWaiters.add(waiter);
                    } finally {
                        COORDINATOR.unlock();
                    }
                    try {
                        // Detachment can scan a large producer waiter queue.
                        // Leave the attachment claim live until AFTER removal:
                        // a concurrent publisher must not observe count == 0
                        // while this losing registration remains linked.
                        if (lost && waiter != null) {
                            try {
                                if (beforeLateWaiterDetachedForTesting != null) {
                                    beforeLateWaiterDetachedForTesting.run();
                                }
                            } finally {
                                // Even a throwing test hook cannot retain a late handle.
                                waiter.detach();
                            }
                        }
                    } finally {
                        COORDINATOR.lock();
                        try {
                            attachingFutureWaiters--;
                            if (attachingFutureWaiters == 0
                                    && !deferredPublication.isEmpty()) {
                                readyToPublish = List.copyOf(deferredPublication);
                                deferredPublication.clear();
                            }
                        } finally {
                            COORDINATOR.unlock();
                        }
                        if (readyToPublish != null) runCompletions(readyToPublish);
                    }
                }
            }
        }

        /** Publish a selected result only after every in-flight attachment has settled. */
        private void publishAfterAttachment(Runnable action) {
            COORDINATOR.lock();
            try {
                if (attachingFutureWaiters > 0) {
                    deferredPublication.add(action);
                    return;
                }
            } finally {
                COORDINATOR.unlock();
            }
            action.run();
        }

        private void futureBecameReady() {
            ArrayList<Runnable> completions = new ArrayList<>();
            COORDINATOR.lock();
            try {
                if (!decided) pumpLocked(completions);
            } finally {
                COORDINATOR.unlock();
            }
            runCompletions(completions);
        }

        private Optional<SelectResult> tryNow() {
            start(true);
            if (!future.isDone()) return Optional.empty();
            return Optional.of(future.join());
        }

        private CaseRegistration caseOrDefault(int index) {
            for (CaseRegistration registration : registrations) {
                if (registration.index == index) return registration;
            }
            return new CaseRegistration(this, index, set.cases.get(index));
        }
    }

    private static boolean exceedsPendingBudgetLocked(
            SelectRegistration selection) {
        for (CaseRegistration registration : selection.registrations) {
            // FutureCase has no Channel and consumes no per-channel credits.
            if (registration.selectCase instanceof ReadCase<?>
                    || registration.selectCase instanceof WriteCase<?>) {
                Channel<?> channel = registration.channel();
                if (channel.registrations.size() + channel.quorumReadinessArms > channel.maxPendingRegistrations) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Cancel every pending channel operation started by a turn of a scheduler
     * that has closed. Nothing can resume its waiting tasks, while the shared
     * admission quota would otherwise stay charged for the process lifetime.
     * The scheduler is already marked closed, so a later registration cancels itself.
     */
    static void cancelOwnedBy(OresScheduler closed) {
        ArrayList<Runnable> pending = new ArrayList<>();
        COORDINATOR.lock();
        try {
            for (SelectRegistration selection : ACTIVE) {
                if (selection.owner == closed) pending.add(selection::retireWithOwner);
            }
            for (QuorumReadiness readiness : QUORUM_READINESS) {
                if (readiness.owner == closed) pending.add(readiness::retireWithOwner);
            }
        } finally {
            COORDINATOR.unlock();
        }
        // Settlement publishes to subscribers, so never under COORDINATOR,
        // and one failing subscriber must not strand the rest.
        Throwable failure = null;
        for (Runnable retire : pending) {
            try {
                retire.run();
            } catch (RuntimeException | Error thrown) {
                if (failure == null) failure = thrown;
                else if (failure != thrown) failure.addSuppressed(thrown);
            }
        }
        if (failure instanceof Error fatal) throw fatal;
        if (failure != null) throw (RuntimeException) failure;
    }

    private static java.util.concurrent.CancellationException ownerClosed() {
        return new java.util.concurrent.CancellationException(
                "channel operation retired: its scheduler closed");
    }

    /** Charged select arms across the process. */
    static int activeArmRegistrationsForTesting() {
        COORDINATOR.lock();
        try {
            return activeArmRegistrations;
        } finally {
            COORDINATOR.unlock();
        }
    }

    private static void registerLocked(SelectRegistration selection) {
        if (selection.decided || selection.registered) return;

        // A reusable SelectSet may have had another selection commit after
        // this registration object was constructed. Capture the fairness
        // cursor at atomic admission, not at construction, so overlapping
        // invocations observe all earlier committed rotations.
        selection.order = selection.set.initialOrder(selection.policy);
        selection.registered = true;
        ACTIVE.add(selection);

        for (int index : selection.order) {
            SelectCase selectCase = selection.set.cases.get(index);
            if (selectCase instanceof DefaultCase) continue;

            CaseRegistration registration =
                    new CaseRegistration(selection, index, selectCase);
            selection.registrations.add(registration);
            selection.registeredByIndex[index] = registration;
            activeArmRegistrations++;
            if (selectCase instanceof ReadCase<?> || selectCase instanceof WriteCase<?>) {
                channelOf(selectCase).registrations.add(registration);
            }
        }
    }

    private static void unregisterLocked(
            SelectRegistration selection, List<Runnable> completions) {
        if (!selection.registered) return;
        selection.registered = false;
        ACTIVE.remove(selection);
        if (activeArmRegistrations < selection.registrations.size()) {
            throw new IllegalStateException("select arm registration accounting underflow");
        }
        activeArmRegistrations -= selection.registrations.size();
        for (CaseRegistration registration :
                List.copyOf(selection.registrations)) {
            selection.registeredByIndex[registration.index] = null;
            if (registration.selectCase instanceof ReadCase<?>
                    || registration.selectCase instanceof WriteCase<?>) {
                registration.channel().registrations.remove(registration);
            }
        }
        selection.registrations.clear();
        if (!selection.futureWaiters.isEmpty()) {
            // Once decided=true, callbacks cannot commit another arm. Queue
            // removals can be linear in shared producer waiters; schedule all
            // detaches after releasing COORDINATOR, before publishing the winner.
            List<OresFuture.RuntimeWaiterRegistration<?>> detached =
                    List.copyOf(selection.futureWaiters);
            selection.futureWaiters.clear();
            completions.add(() -> {
                for (OresFuture.RuntimeWaiterRegistration<?> waiter : detached) {
                    waiter.detach();
                }
            });
        }
    }

    /**
     * Drive all registrations until no further atomic commit is possible.
     * Completion callbacks are queued and run only after COORDINATOR is
     * released, preventing channel-lock -> actor-mailbox lock inversion.
     */
    private static void pumpLocked(List<Runnable> completions) {
        boolean progressed;
        do {
            progressed = false;

            for (SelectRegistration selection : List.copyOf(ACTIVE)) {
                if (selection.decided) continue;

                CaseRegistration chosen =
                        preferredCommittableCaseLocked(selection);
                if (chosen == null) continue;

                if (chosen.selectCase instanceof FutureCase<?> awaiting) {
                    Object settled = awaiting.future().runtimeSelectReadyStateOrNull();
                    if (settled == null) continue;
                    Throwable failure = OresFuture.runtimeTerminalFailure(settled);
                    try {
                        if (awaiting.future().isSourceTaskPrincipal())
                            throw new IllegalStateException("E_TASK_CONTROL_TARGET: select requires TaskFuture.get_ready() receipt");
                        awaiting.future().claimSourceResultObservation();
                    } catch (IllegalStateException invalidReceipt) {
                        failure = invalidReceipt;
                    }
                    if (failure != null) {
                        commitFailureLocked(chosen, failure, completions);
                    } else {
                        commitSingleLocked(chosen,
                                new SelectResult(chosen.index, SelectOperation.FUTURE,
                                        OresFuture.runtimeTerminalValue(settled)),
                                completions);
                    }
                    progressed = true;
                    break;
                }

                Channel<?> channel = chosen.channel();

                if (chosen.operation() == SelectOperation.READ) {
                    if (!channel.buffer.isEmpty()) {
                        Object value = channel.buffer.removeFirst();
                        commitSingleLocked(
                                chosen,
                                new SelectResult(
                                        chosen.index,
                                        SelectOperation.READ,
                                        value),
                                completions);
                        progressed = true;
                        break;
                    }

                    if (channel.closed) {
                        if (selection.set.countedReadEnd && channel.closeCause == null) {
                            commitSingleLocked(chosen, new SelectResult(chosen.index,
                                    SelectOperation.READ, CountedReadEnd.EOF), completions);
                        } else {
                            commitFailureLocked(chosen, channel.closedFailure(), completions);
                        }
                        progressed = true;
                        break;
                    }

                    CaseRegistration writer =
                            findMutualPeerLocked(
                                    chosen,
                                    SelectOperation.WRITE);
                    if (writer != null) {
                        commitPairLocked(chosen, writer, completions);
                        progressed = true;
                        break;
                    }
                } else {
                    if (channel.closed) {
                        commitFailureLocked(
                                chosen,
                                channel.closedFailure(),
                                completions);
                        progressed = true;
                        break;
                    }

                    CaseRegistration reader =
                            findMutualPeerLocked(
                                    chosen,
                                    SelectOperation.READ);
                    if (reader != null) {
                        commitPairLocked(reader, chosen, completions);
                        progressed = true;
                        break;
                    }

                    if (channel.capacity > channel.buffer.size()) {
                        @SuppressWarnings("unchecked")
                        Channel<Object> writable =
                                (Channel<Object>) channel;
                        writable.buffer.addLast(chosen.writeValue());
                        commitSingleLocked(
                                chosen,
                                new SelectResult(
                                        chosen.index,
                                        SelectOperation.WRITE,
                                        null),
                                completions);
                        progressed = true;
                        break;
                    }
                }
            }
        } while (progressed);
        // Observe only the final buffered state, after ordinary commitments.
        // No callback or guest continuation runs under COORDINATOR.
        if (!QUORUM_READINESS.isEmpty()) {
            for (var watch : List.copyOf(QUORUM_READINESS)) {
                if (watch.readyLocked()) {
                    watch.detachLocked();
                    completions.add(() -> watch.future.completeFromRuntime(null));
                }
            }
        }
    }

    // COORDINATOR guards commits and each preference scan. FAIR must read
    // the generation's current cursor on every scan, including rendezvous
    // peer checks. RANDOM retains its original per-invocation permutation.
    private static int fairStartLocked(SelectRegistration selection) {
        return selection.policy == SelectPolicy.FAIR
                ? Math.floorMod(selection.set.fairCursor.get(), selection.order.length)
                : 0;
    }

    private static int scanIndex(SelectRegistration selection, int start, int offset) {
        return selection.policy == SelectPolicy.FAIR
                ? (start + offset) % selection.order.length
                : selection.order[offset];
    }

    private static CaseRegistration preferredCommittableCaseLocked(
            SelectRegistration selection) {
        if (selection.decided) return null;

        // A producer Future can settle midway through this priority scan.
        // Multiple arms awaiting that SAME Future must use one readiness
        // observation for the entire arbitration pass; otherwise an earlier
        // arm may be sampled PENDING while a later duplicate observes SUCCESS
        // and spuriously wins PRIORITY over the identical earlier source.
        // Identity comparison is intentional: distinct Futures are distinct
        // completion authorities, even when their values compare equal.
        // IdentityHashMap accepts null values so PENDING is cached too.
        java.util.IdentityHashMap<OresFuture<?>, Object> observedFutureStates = null;
        int start = fairStartLocked(selection);
        for (int offset = 0; offset < selection.order.length; offset++) {
            int index = scanIndex(selection, start, offset);
            SelectCase selectCase = selection.set.cases.get(index);
            if (selectCase instanceof DefaultCase) continue;

            CaseRegistration registration =
                    findRegistration(selection, index);
            if (registration == null) continue;

            if (registration.selectCase instanceof FutureCase<?> awaiting) {
                if (observedFutureStates == null) {
                    observedFutureStates = new java.util.IdentityHashMap<>();
                }
                OresFuture<?> producer = awaiting.future();
                Object observed;
                if (observedFutureStates.containsKey(producer)) {
                    observed = observedFutureStates.get(producer);
                } else {
                    observed = producer.runtimeSelectReadyStateOrNull();
                    observedFutureStates.put(producer, observed);
                }
                if (observed != null) return registration;
                continue;
            }
            Channel<?> channel = registration.channel();
            if (registration.operation() == SelectOperation.READ) {
                if (!channel.buffer.isEmpty() || channel.closed) {
                    return registration;
                }
                if (findMutualPeerLocked(
                        registration,
                        SelectOperation.WRITE) != null) {
                    return registration;
                }
            } else {
                if (channel.closed
                        || channel.capacity > channel.buffer.size()) {
                    return registration;
                }
                if (findMutualPeerLocked(
                        registration,
                        SelectOperation.READ) != null) {
                    return registration;
                }
            }
        }
        return null;
    }

    private static CaseRegistration preferredReadyCaseLocked(
            SelectRegistration selection) {
        if (selection.decided) return null;

        // Peer preference must make the same stable observation of repeated
        // Future arms as primary arbitration. A producer can settle outside
        // COORDINATOR while we probe aliases of that producer: without an
        // identity snapshot, an earlier alias can see PENDING while a later
        // alias sees READY in the very same PRIORITY/FAIR preference pass.
        // Channel-only rendezvous probes need no Future observation map.
        java.util.IdentityHashMap<OresFuture<?>, Boolean> observedFutureReadiness = null;

        int start = fairStartLocked(selection);
        for (int offset = 0; offset < selection.order.length; offset++) {
            int index = scanIndex(selection, start, offset);
            SelectCase selectCase = selection.set.cases.get(index);
            if (selectCase instanceof DefaultCase) continue;

            CaseRegistration registration =
                    findRegistration(selection, index);
            if (registration == null) continue;

            if (selectCase instanceof FutureCase<?> futureCase) {
                if (observedFutureReadiness == null) {
                    observedFutureReadiness = new java.util.IdentityHashMap<>();
                }
                OresFuture<?> producer = futureCase.future();
                Boolean ready = observedFutureReadiness.get(producer);
                if (ready == null) {
                    ready = producer.runtimeSelectReadyStateOrNull() != null;
                    observedFutureReadiness.put(producer, ready);
                }
                if (ready) return registration;
            } else if (basicReadyLocked(registration)) {
                return registration;
            }
        }
        return null;
    }

    private static boolean basicReadyLocked(CaseRegistration registration) {
        if (registration.selectCase instanceof FutureCase<?> awaiting) {
            return awaiting.future().runtimeSelectReadyStateOrNull() != null;
        }
        Channel<?> channel = registration.channel();

        if (registration.operation() == SelectOperation.READ) {
            if (!channel.buffer.isEmpty()) return true;
            if (channel.closed) return true;
            return hasOppositePeerLocked(
                    registration,
                    SelectOperation.WRITE);
        }

        if (channel.closed) return true;
        if (hasOppositePeerLocked(registration, SelectOperation.READ)) {
            return true;
        }
        return channel.capacity > channel.buffer.size();
    }

    private static boolean hasOppositePeerLocked(
            CaseRegistration registration,
            SelectOperation operation) {
        for (CaseRegistration candidate :
                registration.channel().registrations) {
            if (candidate.selection == registration.selection
                    || candidate.selection.decided
                    || candidate.operation() != operation) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * A rendezvous commits only when each selection currently prefers the
     * matching case under its own FAIR/PRIORITY/RANDOM order. This prevents a
     * peer's lower-priority arm from being stolen merely because it is present
     * on the same rendezvous channel.
     */
    private static CaseRegistration findMutualPeerLocked(
            CaseRegistration registration,
            SelectOperation opposite) {
        // Buffered values precede pending writers. Pairing a writer directly
        // with a reader here would let a newer value overtake committed data.
        if (!registration.channel().buffer.isEmpty()) return null;
        CaseRegistration best = null;

        for (CaseRegistration candidate :
                registration.channel().registrations) {
            if (candidate.selection == registration.selection
                    || candidate.selection.decided
                    || candidate.operation() != opposite) {
                continue;
            }

            CaseRegistration peerPreferred =
                    preferredReadyCaseLocked(candidate.selection);
            if (peerPreferred != candidate) continue;

            if (best == null || candidate.ticket < best.ticket) {
                best = candidate;
            }
        }
        return best;
    }

    private static CaseRegistration findRegistration(
            SelectRegistration selection,
            int index) {
        return selection.registeredByIndex[index];
    }

    private static void commitPairLocked(
            CaseRegistration reader,
            CaseRegistration writer,
            List<Runnable> completions) {
        if (reader.selection == writer.selection
                || reader.selection.decided
                || writer.selection.decided) {
            return;
        }

        Object value = writer.writeValue();

        reader.selection.decided = true;
        writer.selection.decided = true;
        reader.selection.set.selected(reader.index, reader.selection.policy);
        writer.selection.set.selected(writer.index, writer.selection.policy);
        unregisterLocked(reader.selection, completions);
        unregisterLocked(writer.selection, completions);

        SelectResult readResult = new SelectResult(
                reader.index,
                SelectOperation.READ,
                value);
        SelectResult writeResult = new SelectResult(
                writer.index,
                SelectOperation.WRITE,
                null);
        if (reader.selection.deferredCommit != null) reader.selection.deferredCommit.committedResult = readResult;
        if (writer.selection.deferredCommit != null) writer.selection.deferredCommit.committedResult = writeResult;

        completions.add(() -> reader.selection.publishAfterAttachment(
                () -> reader.selection.future.completeFromRuntime(readResult)));
        completions.add(() -> writer.selection.publishAfterAttachment(
                () -> writer.selection.future.completeFromRuntime(writeResult)));
    }

    private static void commitSingleLocked(
            CaseRegistration registration,
            SelectResult result,
            List<Runnable> completions) {
        SelectRegistration selection = registration.selection;
        if (selection.decided) return;

        selection.decided = true;
        if (selection.deferredCommit != null) selection.deferredCommit.committedResult = result;
        selection.set.selected(result.index(), selection.policy);
        unregisterLocked(selection, completions);
        completions.add(() -> selection.publishAfterAttachment(
                () -> selection.future.completeFromRuntime(result)));
    }

    private static void commitFailureLocked(
            CaseRegistration registration,
            Throwable failure,
            List<Runnable> completions) {
        SelectRegistration selection = registration.selection;
        if (selection.decided) return;

        // A terminally ready case still wins selection. FAIR reuse must rotate
        // past it exactly as it does after a successful read/write; otherwise a
        // permanently closed arm can monopolize a reusable SelectSet forever.
        selection.decided = true;
        if (selection.deferredCommit != null) selection.deferredCommit.failure = failure;
        selection.set.selected(registration.index, selection.policy);
        unregisterLocked(selection, completions);
        completions.add(() -> selection.publishAfterAttachment(
                () -> selection.future.failFromRuntime(failure)));
    }

    private static Channel<?> channelOf(SelectCase selectCase) {
        if (selectCase instanceof ReadCase<?> read) return read.channel().backingChannel();
        if (selectCase instanceof WriteCase<?> write) return write.channel().backingChannel();
        throw new IllegalArgumentException(
                "default select case has no channel");
    }

    static <T> OresFuture<T> mapSelection(
            OresFuture<SelectResult> source,
            Function<SelectResult, T> mapper) {
        OresFuture<T> result = new OresFuture<>(
                () -> source.cancel(false),
                () -> { });

        source.whenCompleteRuntime((selected, failure) -> {
            if (failure == null) {
                try {
                    result.completeFromRuntime(mapper.apply(selected));
                } catch (Throwable mappingFailure) {
                    result.failFromRuntime(mappingFailure);
                }
            } else if (source.isCancelled()) {
                // source is private to this mapping. Its cancellation was
                // initiated by result.cancel(); allow the outer cancellation
                // call to perform the authoritative Cancelled settlement.
                return;
            } else if (!result.isDone()) {
                result.failFromRuntime(failure);
            }
        });
        return result;
    }

    /**
     * Execute required cleanup/follow-up despite a previous failure. Preserve
     * the original exception as primary rather than masking it with a later
     * listener, cleanup, or notification failure.
     */
    static void runAfterPreservingFailure(
            Throwable primaryFailure, Runnable requiredAction) {
        try {
            requiredAction.run();
        } catch (RuntimeException | Error laterFailure) {
            Throwable merged = mergeCompletionFailure(primaryFailure, laterFailure);
            if (primaryFailure == null || merged != primaryFailure) {
                throwUnchecked(merged);
            }
        }
    }

    private static boolean isVmFatalCompletionFailure(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    /** Select a VM-fatal failure over an ordinary earlier notification failure. */
    private static Throwable mergeCompletionFailure(Throwable current, Throwable next) {
        Objects.requireNonNull(next, "next");
        if (current == null || current == next) return current == null ? next : current;
        if (isVmFatalCompletionFailure(next) && !isVmFatalCompletionFailure(current)) {
            if (!hasSuppressedIdentity(next, current)
                    && !hasSuppressedIdentity(current, next)) {
                next.addSuppressed(current);
            }
            return next;
        }
        if (!hasSuppressedIdentity(current, next)
                && !hasSuppressedIdentity(next, current)) {
            current.addSuppressed(next);
        }
        return current;
    }

    private static boolean hasSuppressedIdentity(Throwable parent, Throwable candidate) {
        for (Throwable suppressed : parent.getSuppressed()) {
            if (suppressed == candidate) return true;
        }
        return false;
    }

    private static void throwUnchecked(Throwable failure) {
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException("unexpected checked completion failure", failure);
    }

    /**
     * Every atomic commit may publish more than one terminal Future (notably
     * rendezvous pairs), and unregistering Future arms queues loser detachments
     * ahead of publication. A failure in any one completion must not prevent
     * the remaining committed operations from being published or detached.
     *
     * <p>Do not execute this drain while holding COORDINATOR. Preserve the
     * original failure after running all remaining callbacks, rather than
     * silently treating a broken internal completion hook as success.</p>
     */
    static void runCompletions(List<Runnable> completions) {
        Throwable firstFailure = null;
        for (Runnable completion : completions) {
            try {
                completion.run();
            } catch (RuntimeException | Error failure) {
                firstFailure = mergeCompletionFailure(firstFailure, failure);
            }
        }
        if (firstFailure != null) throwUnchecked(firstFailure);
    }
}
