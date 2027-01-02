package dev.oreslang.runtime;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Restart strategies for a supervisor actor, built on the parent-only
 * CONTROL callback {@link ActorRuntime.Behavior#onChildFailure}.
 *
 * <p>The supervisor starts its children in declaration order. When a child
 * fails, the strategy decides which children to replace:</p>
 * <ul>
 *   <li>{@link Mode#ONE_FOR_ONE}: only the failed child;</li>
 *   <li>{@link Mode#ONE_FOR_ALL}: every child;</li>
 *   <li>{@link Mode#REST_FOR_ONE}: the failed child and every child declared
 *       after it.</li>
 * </ul>
 *
 * <p>Each replacement is a <b>new incarnation</b> (spec chapter 27, section 4):
 * a new ActorId, a new heap and new stacks. Refs to the old incarnation stay
 * fenced. Siblings being replaced are cancelled (non-blocking, structured)
 * in reverse declaration order. Only after every selected child physically
 * retires are replacements started in declaration order. Notices from
 * incarnations the supervisor already selected for retirement are stale
 * and ignored, so cancelling a sibling never triggers a second restart.</p>
 *
 * <p>Mail that was queued but never started carries over to the replacement in
 * order (spec chapter 18). {@link Children#instance} is the address that stays
 * valid across restarts. When no replacement follows, that mail is dropped and
 * counted in {@link Children#abandonedMail}. The runtime ends every instance
 * when its supervisor stops, so a dying supervisor strands none.</p>
 *
 * <p>Whether a terminated child is replaced at all depends on its
 * {@link Restart} type. A {@link ActorRuntime.ActorFailureKind#HOST_FATAL}
 * failure is never restarted: it escalates immediately.</p>
 *
 * <p>Restart intensity is bounded by a {@link SupervisorRestartWindow}: at most
 * {@code maxRestarts} restart events in a rolling window. A failure that would
 * exceed it is not restarted. The supervisor fails instead with a cause-free
 * {@link RestartIntensityExceededException}, which escalates to its own parent
 * through the same CONTROL lane.</p>
 *
 * <p>All decisions run on the supervisor's own serialized turn; nothing here
 * blocks a carrier or waits for a child to terminate.</p>
 */
public final class SupervisorStrategy {

    public enum Mode { ONE_FOR_ONE, ONE_FOR_ALL, REST_FOR_ONE }

    /** When a terminated child is replaced. */
    public enum Restart {
        /** Replaced after any termination notice. */
        PERMANENT,
        /** Replaced only after an abnormal termination, not after cancellation. */
        TRANSIENT,
        /** Never replaced. */
        TEMPORARY
    }

    /** One declared child: a stable name plus how to start a fresh incarnation. */
    public record ChildSpec<C>(
            String name,
            ActorRuntime.ActorKind kind,
            IsolatePolicy policy,
            Restart restart,
            ActorRuntime.BehaviorFactory<C> factory) {
        public ChildSpec {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(restart, "restart");
            Objects.requireNonNull(factory, "factory");
            if (name.isEmpty() || name.length() > 128) {
                throw new IllegalArgumentException("child name must be 1..128 characters");
            }
        }

        /** Trusted host wiring for an independently linked source actor. */
        public static ChildSpec<Object> source(
                String name, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                Restart restart, ActorRuntime.ActorCodeExecutor executor, String actorType) {
            return source(name, kind, policy, restart, executor, actorType, Map.of());
        }

        /** Snapshot once when the host builds the restart recipe, never from a failed child. */
        public static ChildSpec<Object> source(
                String name, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                Restart restart, ActorRuntime.ActorCodeExecutor executor, String actorType,
                Map<String, Long> startup) {
            return new ChildSpec<>(name, kind, policy, restart,
                    new SourceChild(executor, actorType, ActorRuntime.startupSnapshot(kind, startup), List.of()));
        }

        static ChildSpec<Object> positional(String name, ActorRuntime.ActorKind kind, IsolatePolicy policy,
                Restart restart, ActorRuntime.ActorCodeExecutor executor, String actorType, List<Object> arguments) {
            return new ChildSpec<>(name, kind, policy, restart,
                    new SourceChild(executor, actorType, Map.of(), List.copyOf(arguments)));
        }
    }

    private record SourceChild(ActorRuntime.ActorCodeExecutor executor, String actorType,
                               Map<String, Long> startup, List<Object> arguments)
            implements ActorRuntime.BehaviorFactory<Object> {
        private SourceChild {
            Objects.requireNonNull(executor, "executor");
            if (actorType == null || actorType.isBlank()) {
                throw new IllegalArgumentException("source actor type cannot be blank");
            }
        }

        @Override
        public ActorRuntime.Behavior<Object> create(ActorRuntime.ActorContext<Object> context) {
            throw new IllegalStateException("source child must be started by Director");
        }
    }

    /** One source child declaration in one live Director incarnation. */
    static final class SourceSlot {
        private ActorRuntime.ActorCodeExecutor installed;
        private long incarnation;

        SourceSlot(ActorRuntime.ActorCodeExecutor initial) { installed = initial; }

        synchronized ActorRuntime.ActorCodeExecutor installed() { return installed; }

        synchronized void bind(long generation) { incarnation = generation; }

        synchronized void commit(long generation, ActorRuntime.ActorCodeExecutor candidate) {
            if (generation == incarnation) installed = candidate;
        }
    }

    /** Supervisor failure when the restart budget is exhausted. Cause-free by design. */
    public static final class RestartIntensityExceededException extends RuntimeException {
        private final String child;
        private final int maxRestarts;

        RestartIntensityExceededException(String child, int maxRestarts, Duration window) {
            super("restart intensity exceeded: child '" + child + "' failed after "
                    + maxRestarts + " restarts within " + window, null, false, false);
            this.child = child;
            this.maxRestarts = maxRestarts;
        }

        public String child() { return child; }
        public int maxRestarts() { return maxRestarts; }
    }

    /** Supervisor failure when an old child does not release its resources in time. Cause-free by design. */
    public static final class RetirementTimeoutException extends RuntimeException {
        private final List<String> children;

        RetirementTimeoutException(List<String> children, Duration limit) {
            super("children " + children + " did not retire within " + limit
                    + "; replacements were not started", null, false, false);
            this.children = List.copyOf(children);
        }

        public List<String> children() { return children; }
    }

    /** How long an old child may take to retire unless told otherwise. */
    static final Duration DEFAULT_RETIREMENT_LIMIT = Duration.ofSeconds(5);

    /** Supervisor failure when a child dies HOST_FATAL. Cause-free by design. */
    public static final class FatalChildFailureException extends RuntimeException {
        FatalChildFailureException(String child) {
            super("child '" + child + "' failed HOST_FATAL; escalating without restart",
                    null, false, false);
        }
    }

    /**
     * Host-readable view of a supervisor's current children. Safe to read from
     * any thread; only the supervisor's own turn writes it.
     */
    public static final class Children {
        private final Map<String, ActorRuntime.ActorRef<?>> current = new ConcurrentHashMap<>();
        private final Map<String, AtomicLong> starts = new ConcurrentHashMap<>();
        private final Map<String, Children> nested = new ConcurrentHashMap<>();

        /** Observe the children of a nested supervisor without acquiring management rights. */
        public Optional<Children> nested(String name) {
            return Optional.ofNullable(nested.get(name));
        }

        private final AtomicLong restartEvents = new AtomicLong();
        private final AtomicLong staleNotices = new AtomicLong();
        private final AtomicLong incompleteCleanups = new AtomicLong();
        private final Map<String, ActorRuntime.ActorInstance<?>> instances = new ConcurrentHashMap<>();
        private final AtomicLong abandonedMail = new AtomicLong();

        /** The live incarnation's ref, if the child is currently running. */
        public Optional<ActorRuntime.ActorRef<?>> current(String name) {
            return Optional.ofNullable(current.get(name));
        }

        @SuppressWarnings("unchecked")
        public <C> Optional<ActorRuntime.ActorRef<C>> current(String name, Class<C> ignoredMessageType) {
            return Optional.ofNullable((ActorRuntime.ActorRef<C>) current.get(name));
        }

        /**
         * The address of this child across restarts. Prefer it to
         * {@link #current}: that ref names one incarnation and dies with it.
         * An instance that has ended stays here until the slot starts a new one.
         */
        @SuppressWarnings("unchecked")
        public <C> Optional<ActorRuntime.ActorInstance<C>> instance(String name, Class<C> ignoredMessageType) {
            return Optional.ofNullable((ActorRuntime.ActorInstance<C>) instances.get(name));
        }

        /** Accepted messages that never started and were dropped because their child's instance ended. */
        public long abandonedMail() { return abandonedMail.get(); }

        /** How many incarnations of this child have been started, including the first. */
        public long starts(String name) {
            AtomicLong count = starts.get(name);
            return count == null ? 0L : count.get();
        }

        /** Restart events admitted by the intensity window. */
        public long restartEvents() { return restartEvents.get(); }

        /** Failures reported while the child still held resources. */
        public long incompleteCleanups() { return incompleteCleanups.get(); }

        /** Notices ignored because their incarnation was already replaced. */
        public long staleNotices() { return staleNotices.get(); }
    }

    private SupervisorStrategy() { }

    /** Closed, non-suspending decisions. No guest callback runs in a failure turn. */
    public enum Decision { DEFAULT, STOP, ESCALATE }

    /** Runtime-internal wakeups. A test may deliver a cancelled callback to model a lost race. */
    interface RetryClock {
        long now();
        long arm(long nanos, Runnable wake);
        void cancel(long ticket);
    }

    private static final RetryClock SYSTEM_RETRIES = new RetryClock() {
        public long now() { return System.nanoTime(); }
        public long arm(long nanos, Runnable wake) { return MonotonicTimerDriver.shared().armAfter(nanos, wake); }
        public void cancel(long ticket) { MonotonicTimerDriver.shared().cancel(ticket); }
    };

    record Recovery(Decision failure, Decision quota, long baseNanos, long maxNanos, RetryClock retries, int jitterPct) {
        Recovery(Decision failure, Decision quota, long baseNanos, long maxNanos, RetryClock retries) {
            this(failure, quota, baseNanos, maxNanos, retries, 0);
        }
        Recovery(Decision failure, Decision quota, long baseNanos, long maxNanos, int jitterPct) {
            this(failure, quota, baseNanos, maxNanos, SYSTEM_RETRIES, jitterPct);
        }
        long delay(int ordinal) {
            long ceiling = SupervisorRestartWindow.exponentialBackoffNanos(ordinal, baseNanos, maxNanos);
            long spread = ceiling / 100 * jitterPct + ceiling % 100 * jitterPct / 100;
            if (spread == 0) return ceiling;
            // Subtractive jitter keeps the configured cap absolute.
            return Math.max(1, ceiling - java.util.concurrent.ThreadLocalRandom.current().nextLong(spread + 1));
        }
        Recovery(Decision failure, Decision quota, long baseNanos, long maxNanos) {
            this(failure, quota, baseNanos, maxNanos, SYSTEM_RETRIES);
        }

        Recovery {
            Objects.requireNonNull(failure);
            Objects.requireNonNull(quota);
            Objects.requireNonNull(retries);
            if (jitterPct < 0 || jitterPct > 100 || maxNanos > Duration.ofDays(1).toNanos() || baseNanos < 0 || maxNanos < baseNanos) throw new IllegalArgumentException("backoff bounds");
        }

        Decision decide(ActorRuntime.ActorFailureKind kind) {
            return switch (kind) {
                case FAILURE -> failure;
                case QUOTA_EXCEEDED -> quota;
                case CANCELLED -> Decision.DEFAULT;
                case HOST_FATAL -> Decision.ESCALATE;
            };
        }
    }

    static SupervisorFactory<Object> declarative(Mode mode, int limit, Duration window,
            List<ChildSpec<?>> specs, LongSupplier clock, Children children, Recovery recovery) {
        return new SupervisorFactory<>(mode, limit, window, specs, clock, children,
                DEFAULT_RETIREMENT_LIMIT, Objects.requireNonNull(recovery));
    }

    /**
     * A restart supervisor. Spawn it like any actor ({@code spawnShared},
     * {@code spawnPrivate}) or declare it as a {@link ChildSpec} of another
     * supervisor to build a supervision tree. Its own mail is ignored: a
     * supervisor acts only on CONTROL.
     * Like any actor, it is constructed on its first turn: call
     * {@code ready()} on the spawned ref to start it and its children.
     *
     * <p>Every child factory must be stateless, exactly as for any other
     * actor spawn; this is checked here, eagerly.</p>
     *
     * @param children host-readable directory the supervisor keeps current
     */
    public static <M> SupervisorFactory<M> supervisor(
            Mode mode,
            int maxRestarts,
            Duration window,
            List<ChildSpec<?>> specs,
            Children children) {
        return supervisor(mode, maxRestarts, window, specs, System::nanoTime, children);
    }

    /**
     * As above, with an explicit limit on how long an old child may hold its
     * resources. They stay quarantined and charged until it lets go.
     *
     * <p>A child that failed by itself is reported at the limit, marked
     * {@code cleanupIncomplete}, and may be replaced in a fresh heap beside the
     * old one. A sibling this supervisor stopped for a group restart must let
     * go in time: otherwise the supervisor fails with
     * {@link RetirementTimeoutException} and starts no replacement.</p>
     */
    public static <M> SupervisorFactory<M> supervisor(
            Mode mode,
            int maxRestarts,
            Duration window,
            List<ChildSpec<?>> specs,
            Children children,
            Duration retirementLimit) {
        return new SupervisorFactory<>(mode, maxRestarts, window, specs, System::nanoTime, children,
                retirementLimit);
    }

    /** Test seam: an explicit monotonic clock. */
    static <M> SupervisorFactory<M> supervisor(
            Mode mode,
            int maxRestarts,
            Duration window,
            List<ChildSpec<?>> specs,
            LongSupplier clock,
            Children children) {
        return new SupervisorFactory<>(mode, maxRestarts, window, specs, clock, children,
                DEFAULT_RETIREMENT_LIMIT);
    }

    /**
     * The runtime-owned factory for a restart supervisor. The runtime admits
     * it in place of the stateless-factory rule because what it carries is
     * immutable child specs (each with a stateless factory), not host state.
     */
    public static final class SupervisorFactory<M> implements ActorRuntime.BehaviorFactory<M> {
        private final Recovery recovery;
        private final Mode mode;
        private final int maxRestarts;
        private final Duration window;
        private final List<ChildSpec<?>> specs;
        private final LongSupplier clock;
        private final Children children;
        private final Duration retirementLimit;

        private SupervisorFactory(Mode mode, int maxRestarts, Duration window,
                                  List<ChildSpec<?>> specs, LongSupplier clock, Children children,
                                  Duration retirementLimit) {
            this(mode, maxRestarts, window, specs, clock, children, retirementLimit, null);
        }

        private SupervisorFactory(Mode mode, int maxRestarts, Duration window,
                                  List<ChildSpec<?>> specs, LongSupplier clock, Children children,
                                  Duration retirementLimit, Recovery recovery) {
            this.recovery = recovery;
            this.retirementLimit = Objects.requireNonNull(retirementLimit, "retirementLimit");
            if (retirementLimit.isNegative() || retirementLimit.isZero()) {
                throw new IllegalArgumentException("retirement limit must be positive");
            }
            this.mode = Objects.requireNonNull(mode, "mode");
            this.window = Objects.requireNonNull(window, "window");
            this.clock = Objects.requireNonNull(clock, "clock");
            this.children = Objects.requireNonNull(children, "children");
            this.specs = List.copyOf(specs);
            if (this.specs.isEmpty()) throw new IllegalArgumentException("a supervisor needs at least one child");
            Set<String> names = new HashSet<>();
            for (ChildSpec<?> spec : this.specs) {
                if (!names.add(spec.name())) {
                    throw new IllegalArgumentException("duplicate child name '" + spec.name() + "'");
                }
            }
            new SupervisorRestartWindow(maxRestarts, window.toNanos()); // validates the budget
            this.maxRestarts = maxRestarts;
            requireStatelessChildren();
        }

        long retainedStartupBytes() {
            long bytes = 0;
            for (ChildSpec<?> spec : specs) {
                if (spec.factory() instanceof SourceChild source) {
                    bytes = Math.addExact(bytes, Long.BYTES * (long) source.startup().size());
                    if (!source.arguments().isEmpty())
                        bytes = Math.addExact(bytes, 32L + 24L * source.arguments().size());
                    for (Object arg : source.arguments())
                        if (arg instanceof String text) bytes = Math.addExact(bytes, 40L + 2L * text.length());
                }
            }
            return bytes;
        }

        /** Every child factory obeys the ordinary stateless-factory rule. */
        void requireStatelessChildren() {
            for (ChildSpec<?> spec : specs) {
                if (spec.factory() instanceof SupervisorFactory<?> nested) {
                    nested.requireStatelessChildren();
                } else if (!(spec.factory() instanceof SourceChild)) {
                    ActorRuntime.requireStatelessActorFactory(spec.factory());
                }
            }
        }

        Duration retirementLimit() { return retirementLimit; }

        @Override
        public ActorRuntime.Behavior<M> create(ActorRuntime.ActorContext<M> context) {
            Supervisor<M> supervisor = new Supervisor<>(mode, specs,
                    new SupervisorRestartWindow(maxRestarts, window.toNanos()), window, clock, children,
                    retirementLimit, recovery);
            supervisor.startAll(context);
            return supervisor;
        }
    }

    record ObservedChild(ActorRuntime.ActorRef<?> ref, boolean supervisor) { }

    record Inventory(Mode mode, long epoch, List<ObservedChild> children) { }

    static final class Supervisor<M> implements ActorRuntime.Behavior<M> {
        private final Mode mode;
        private final List<ChildSpec<?>> specs;
        private final SupervisorRestartWindow intensity;
        private final Duration window;
        private final LongSupplier clock;
        private final Children children;
        /** Live handle per declaration index; null when not running. */
        private final ActorRuntime.ActorHandle<?>[] live;
        // At most one old incarnation per declaration. Overlapping REST_FOR_ONE
        // failures extend the pending suffix instead of losing its old pins.
        private final ActorRuntime.ActorRef<?>[] retiring;
        /** When each retiring child must have released its resources, by System.nanoTime. */
        private final long[] retireBy;
        private final Duration retirementLimit;
        /** The runtime reported this child's failure before it had let go of its resources. */
        private final boolean[] quarantined;
        /** Handle on the runtime clock, or 0 when no deadline is armed. */
        private long retirementTimer;
        private int pendingRestarts;
        private final SourceSlot[] sourceSlots;
        /** Per declaration: the address senders keep while its incarnations change. */
        private final ActorRuntime.ActorInstance<?>[] instances;
        private long inventoryEpoch;
        private volatile Inventory inventory;
        private final Recovery recovery;
        private int nextInitial;
        private boolean starting;
        private OresFuture<Void> waiting;
        private int waitingIndex = -1;
        private volatile long retryTimer;
        private long retryAt;
        private int failureOrdinal;
        private long lastFailure;

        Supervisor(Mode mode, List<ChildSpec<?>> specs,
                   SupervisorRestartWindow intensity, Duration window, LongSupplier clock,
                   Children children, Duration retirementLimit, Recovery recovery) {
            this.recovery = recovery;
            this.retirementLimit = retirementLimit;
            this.retireBy = new long[specs.size()];
            this.quarantined = new boolean[specs.size()];
            this.mode = mode;
            this.specs = specs;
            this.intensity = intensity;
            this.window = window;
            this.clock = clock;
            this.children = children;
            this.live = new ActorRuntime.ActorHandle<?>[specs.size()];
            this.retiring = new ActorRuntime.ActorRef<?>[specs.size()];
            this.sourceSlots = new SourceSlot[specs.size()];
            this.instances = new ActorRuntime.ActorInstance<?>[specs.size()];
        }

        void startAll(ActorRuntime.ActorContext<M> context) {
            if (recovery != null) {
                starting = true;
                context.self().done().whenCompleteRuntime((unused, error) -> {
                    if (retryTimer != 0) recovery.retries().cancel(retryTimer);
                    if (retirementTimer != 0) MonotonicTimerDriver.shared().cancel(retirementTimer);
                    children.current.clear();
                    children.nested.clear();
                });
                start(nextInitial++, context);
                return;
            }
            for (int i = 0; i < specs.size(); i++) start(i, context);
            publishInventory();
        }

        Inventory inventory() { return inventory; }

        boolean declarative() { return recovery != null; }
        boolean starting() { return starting; }

        private void publishInventory() {
            if (starting || waiting != null || pendingRestarts != 0) {
                return;
            }
            if (live.length > DirectorInventory.MAX_CHILDREN || inventoryEpoch >= Long.MAX_VALUE - 1) {
                return;
            }
            ArrayList<ObservedChild> ordered = new ArrayList<>(live.length);
            for (int i = 0; i < live.length; i++) {
                if (live[i] != null) {
                    ordered.add(new ObservedChild(live[i].ref(),
                            specs.get(i).factory() instanceof SupervisorFactory<?>));
                }
            }
            inventory = new Inventory(mode, ++inventoryEpoch, List.copyOf(ordered));
        }

        private void start(int index, ActorRuntime.ActorContext<M> context) {
            ChildSpec<?> spec = specs.get(index);
            ActorRuntime.ActorHandle<?> handle;
            if (spec.factory() instanceof SourceChild source) {
                SourceSlot slot = sourceSlots[index];
                if (slot == null) {
                    slot = new SourceSlot(source.executor());
                    sourceSlots[index] = slot;
                }
                handle = context.runtime().spawnDirectorSourceChild(
                        spec.kind(), spec.policy(), slot, source.actorType(), source.startup(), source.arguments());
            } else {
                handle = context.runtime().spawnChild(spec.kind(), spec.policy(), spec.factory());
            }
            if (recovery != null) handle.ref().supervisorSlot(index);
            live[index] = handle;
            bindInstance(index, spec, handle.ref(), context); // carried mail goes in before the ref is known
            children.current.put(spec.name(), handle.ref());
            children.starts.computeIfAbsent(spec.name(), ignored -> new AtomicLong()).incrementAndGet();
            // Construct the child now (a nested supervisor starts its own children),
            // so a child that cannot start fails here rather than on its first mail.
            if (recovery == null) {
                handle.ref().ready();
                return;
            }
            if (spec.factory() instanceof SupervisorFactory<?> nested) {
                children.nested.put(spec.name(), nested.children);
            }
            waitingIndex = index;
            waiting = handle.ref().ready();
            // Completion can run inline or on another carrier. Only wake the
            // owner. The next registration happens on its serialized turn.
            var runtime = context.runtime();
            var owner = context.self();
            waiting.whenCompleteRuntime((v, error) -> runtime.recheckRestarts(owner));
        }

        private <C> void bindInstance(int index, ChildSpec<?> spec, ActorRuntime.ActorRef<C> ref,
                                      ActorRuntime.ActorContext<M> context) {
            @SuppressWarnings("unchecked")
            var instance = (ActorRuntime.ActorInstance<C>) instances[index];
            if (instance == null || instance.ended()) {
                instance = context.runtime().openInstance(
                        spec.kind(), spec.policy(), children.abandonedMail::addAndGet);
                instances[index] = instance;
            }
            instance.bind(ref);
            children.instances.put(spec.name(), instance);
        }

        private void retireSibling(int index) {
            ActorRuntime.ActorHandle<?> handle = live[index];
            if (handle == null) {
                return;
            }
            if (index == waitingIndex) {
                waiting = null;
                waitingIndex = -1;
            }
            live[index] = null; // its notices are stale from here on
            children.current.remove(specs.get(index).name(), handle.ref());
            children.nested.remove(specs.get(index).name());
            retiring[index] = handle.ref();
            quarantined[index] = false;
            retireBy[index] = System.nanoTime() + retirementLimit.toNanos();
            pendingRestarts++;
            if (specs.get(index).restart() == Restart.TEMPORARY) instances[index].end(); // no successor
            handle.cancel();
        }

        private int indexOf(ActorRuntime.ActorFailureNotice notice) {
            for (int i = 0; i < live.length; i++) {
                ActorRuntime.ActorHandle<?> handle = live[i];
                if (handle != null && handle.id().equals(notice.actor())
                        && handle.ref().generation() == notice.generation()) {
                    return i;
                }
            }
            return -1;
        }

        @Override
        public void onMessage(M message, ActorRuntime.ActorContext<M> context) {
            // A supervisor acts only on CONTROL; its own mail carries no authority.
        }

        @Override
        public void onChildFailure(ActorRuntime.ActorFailureNotice notice,
                                   ActorRuntime.ActorContext<M> context) {
            int failed = indexOf(notice);
            if (failed < 0) {
                if (notice.failureKind() == ActorRuntime.ActorFailureKind.HOST_FATAL) {
                    for (int i = 0; i < retiring.length; i++) {
                        var previous = retiring[i];
                        if (previous != null && previous.id().equals(notice.actor())
                                && previous.generation() == notice.generation()) {
                            throw new FatalChildFailureException(specs.get(i).name());
                        }
                    }
                }
                children.staleNotices.incrementAndGet();
                return;
            }
            if (notice.cleanupIncomplete()) children.incompleteCleanups.incrementAndGet();
            ChildSpec<?> spec = specs.get(failed);
            inventory = null; // no snapshot while Director replaces part of its tree
            var previous = live[failed].ref();
            live[failed] = null;
            children.current.remove(spec.name(), previous);
            children.nested.remove(spec.name());
            if (notice.failureKind() == ActorRuntime.ActorFailureKind.HOST_FATAL) {
                throw new FatalChildFailureException(spec.name());
            }
            if (context.self().treeDraining()) {
                instances[failed].end();
                return;
            }
            Decision decision = recovery == null ? Decision.DEFAULT : recovery.decide(notice.failureKind());
            // A terminal notice can beat the failed READY callback to CONTROL.
            // Never charge another restart for an initializer that did not succeed.
            boolean failedStartup = failed == waitingIndex
                    && (!waiting.isDone() || waiting.isCompletedExceptionally());
            if (recovery != null && (starting || failedStartup || notice.cleanupIncomplete()
                    || decision == Decision.ESCALATE)) {
                throw new ActorRuntime.ActorChildFailureException(notice);
            }
            if (failed == waitingIndex) {
                waiting = null;
                waitingIndex = -1;
                context.runtime().recheckRestarts(context.self());
            }
            boolean cancelled = notice.failureKind() == ActorRuntime.ActorFailureKind.CANCELLED;
            boolean replace = switch (spec.restart()) {
                case PERMANENT -> true;
                case TRANSIENT -> !cancelled;
                case TEMPORARY -> false;
            };
            if (!replace || decision == Decision.STOP) {
                instances[failed].end();
                publishInventory();
                return;
            }
            long now = clock.getAsLong();
            if (!intensity.tryAcquireFast(now)) {
                throw new RestartIntensityExceededException(spec.name(), intensity.maxRestarts(), window);
            }
            if (recovery != null && recovery.baseNanos() > 0) {
                if (now - lastFailure >= intensity.windowNanos()) failureOrdinal = 0;
                lastFailure = now;
                long delay = recovery.delay(failureOrdinal);
                failureOrdinal = Math.min(63, failureOrdinal + 1);
                // Overlapping failures coalesce into one pending recovery batch.
                // Old callbacks can only request a recheck of the new deadline.
                if (retryTimer != 0) recovery.retries().cancel(retryTimer);
                retryAt = recovery.retries().now() + delay;
                var owner = context.self();
                var runtime = context.runtime();
                retryTimer = recovery.retries().arm(delay, () -> runtime.recheckRestarts(owner));
            }
            children.restartEvents.incrementAndGet();
            retiring[failed] = previous;
            quarantined[failed] = notice.cleanupIncomplete();
            retireBy[failed] = System.nanoTime() + retirementLimit.toNanos();
            pendingRestarts++;
            int first = mode == Mode.ONE_FOR_ALL ? 0 : failed;
            int last = mode == Mode.ONE_FOR_ONE ? failed : live.length - 1;
            for (int index = last; index >= first; index--) {
                retireSibling(index);
            }
            armRetirementTimer(context);
        }

        /** One timer for the earliest deadline still outstanding, or none. */
        private void armRetirementTimer(ActorRuntime.ActorContext<M> context) {
            MonotonicTimerDriver clock = MonotonicTimerDriver.shared();
            if (retirementTimer != 0) clock.cancel(retirementTimer);
            retirementTimer = 0;
            long now = System.nanoTime();
            long wait = Long.MAX_VALUE;
            for (int i = 0; i < retiring.length; i++) {
                if (retiring[i] == null) continue;
                // A reported child's limit has already passed: only look again later.
                wait = Math.min(wait, quarantined[i] ? retirementLimit.toNanos()
                        : Math.max(0, retireBy[i] - now));
            }
            if (wait == Long.MAX_VALUE) return;
            ActorRuntime runtime = context.runtime();
            ActorRuntime.ActorRef<M> self = context.self();
            // The clock thread only queues a turn; the decision is made on that turn.
            retirementTimer = clock.armAfter(wait,
                    () -> runtime.enqueueOnTurn(self, () -> checkRetirementDeadlines(context)));
        }

        private void checkRetirementDeadlines(ActorRuntime.ActorContext<M> context) {
            long now = System.nanoTime();
            List<String> overdue = new ArrayList<>();
            for (int i = 0; i < retiring.length; i++) {
                if (retiring[i] != null && !quarantined[i]
                        && !retiring[i].releasedForRestart() && now - retireBy[i] >= 0) {
                    overdue.add(specs.get(i).name());
                }
            }
            if (!overdue.isEmpty()) throw new RetirementTimeoutException(overdue, retirementLimit);
            for (int i = 0; i < retiring.length; i++) {
                if (retiring[i] != null && quarantined[i]) {
                    context.runtime().recheckRestarts(context.self()); // a slot may be free by now
                    break;
                }
            }
            // A child released in time is waiting for its restart turn, not for this timer.
            boolean waiting = false;
            for (var previous : retiring) waiting |= previous != null && !previous.releasedForRestart();
            if (waiting) armRetirementTimer(context);
        }

        /**
         * A quarantined child's successor gets a fresh heap beside the old one,
         * which stays charged. The old code must have stopped running. A nested
         * supervisor is replaced only after its whole old subtree has retired.
         */
        private boolean replaceable(int index, ActorRuntime runtime) {
            if (retiring[index].releasedForRestart()) return true;
            return quarantined[index]
                    && !(specs.get(index).factory() instanceof SupervisorFactory<?>)
                    && !runtime.stillExecuting(retiring[index])
                    && runtime.freeActorSlots() > 0;
        }

        /** Only called on a runtime wakeup, never from DATA or a child's finalizer. */
        void resumeRestarts(ActorRuntime.ActorContext<M> context, BooleanSupplier controlPending) {
            if (context.self().treeDraining()) return;
            if (waiting != null) {
                if (!waiting.isDone()) return;
                if (waiting.isCompletedExceptionally()) {
                    throw new IllegalStateException("child startup failed: " + specs.get(waitingIndex).name());
                }
                waiting = null;
                waitingIndex = -1;
                if (starting) {
                    if (nextInitial < specs.size()) {
                        start(nextInitial++, context);
                        return;
                    }
                    starting = false;
                }
                publishInventory();
            }
            if (pendingRestarts == 0) return;
            if (retryTimer != 0) {
                if (recovery.retries().now() - retryAt < 0) return;
                recovery.retries().cancel(retryTimer);
                retryTimer = 0;
            }
            if (mode != Mode.ONE_FOR_ONE) {
                int starts = 0;
                boolean beside = false;
                for (int i = 0; i < retiring.length; i++) {
                    if (retiring[i] == null) continue;
                    if (!replaceable(i, context.runtime())) return;
                    beside |= !retiring[i].releasedForRestart();
                    if (specs.get(i).restart() != Restart.TEMPORARY) starts++;
                }
                if (beside && context.runtime().freeActorSlots() < starts) return;
                // A sibling may have published CONTROL during the scan. Settle
                // its slot and check for HOST_FATAL before starting the group.
                if (controlPending.getAsBoolean()) {
                    return;
                }
            }
            for (int index = 0; index < retiring.length; index++) {
                var previous = retiring[index];
                if (previous == null || !replaceable(index, context.runtime())) {
                    continue;
                }
                retiring[index] = null;
                quarantined[index] = false;
                pendingRestarts--;
                if (specs.get(index).restart() != Restart.TEMPORARY) {
                    start(index, context);
                    if (waiting != null) break;
                }
            }
            armRetirementTimer(context);
            publishInventory();
        }
    }
}
