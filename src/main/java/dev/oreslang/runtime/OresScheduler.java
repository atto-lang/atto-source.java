package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Scheduler affinity for ordinary Oreslang tasks.
 *
 * <p>An Oreslang task owns one scheduler for its complete logical lifetime.
 * Physical carrier-thread identity is intentionally not stable: after an
 * {@code await}, the continuation may resume on any carrier owned by the same
 * scheduler.</p>
 *
 * <p>Futures do not own schedulers. A suspended task records the scheduler that
 * was executing it when it reached {@code await}; Future completion only makes
 * that task runnable again. Producer, timer, I/O, JNI, and other completion
 * threads never execute the task continuation directly.</p>
 *
 * <p>The compiler lowers an async callable to {@link Task}: a small resumable
 * state machine. Returning {@link Await} suspends the task. Returning
 * {@link Done} completes it.</p>
 */
public final class OresScheduler implements AutoCloseable {
    private static final AtomicLong NEXT_DISPATCH_ID = new AtomicLong();

    private static long allocatePositiveId(AtomicLong counter, String kind) {
        return ExecutionContext.nextPositive(counter, "OresScheduler " + kind);
    }
    /**
     * All per-thread scheduler state in one object behind one ThreadLocal.
     * Each turn used to set() and remove() about six separate ThreadLocals;
     * remove() deletes the map entry, so the next set() re-probes and
     * re-inserts it. Plain field writes on one holder avoid that churn.
     * A null field means what an absent ThreadLocal value meant before.
     */
    private static final class ThreadState {
        OresScheduler current;
        /** The carrier still belongs to this scheduler during terminal callbacks. */
        OresScheduler carrierScheduler;
        ExecutionContext executionContext;
        ActorSourceTaskFrame actorFrame;
        /** The task whose turn this is. */
        TaskRunner<?> runner;
        Boolean schedulerCarrier;
        Boolean cancellationCleanup;
        ActorTurnWatchdog.Lease watchdogLease;
        long dispatchId;   // 0 outside a dispatch
        long dispatchNext; // [dispatchNext, dispatchLimit) unused ids owned by this thread
        long dispatchLimit;
    }
    private static final ThreadLocal<ThreadState> STATE = new ThreadLocal<>();
    /** Read-only stand-in for threads that never ran a turn. Never written. */
    private static final ThreadState NO_STATE = new ThreadState();

    /** For reads: never allocates (e.g. a virtual thread asking current()). */
    private static ThreadState peek() {
        ThreadState state = STATE.get();
        return state != null ? state : NO_STATE;
    }

    /** For writes: creates this thread's holder on first use. */
    private static ThreadState state() {
        ThreadState state = STATE.get();
        if (state == null) {
            state = new ThreadState();
            STATE.set(state);
        }
        return state;
    }
    /**
     * Dispatch ids only need to be unique and nonzero, so each thread takes a
     * private block from the global counter: one contended atomic per
     * DISPATCH_ID_BLOCK turns instead of one per turn.
     */
    private static final int DISPATCH_ID_BLOCK = 1024;

    private static long nextDispatchId(ThreadState state) {
        if (state.dispatchNext == state.dispatchLimit) {
            long exclusiveLimit = ExecutionContext.reservePositiveRangeExclusive(
                    NEXT_DISPATCH_ID, DISPATCH_ID_BLOCK, "OresScheduler dispatch");
            state.dispatchNext = exclusiveLimit - DISPATCH_ID_BLOCK;
            state.dispatchLimit = exclusiveLimit;
        }
        return state.dispatchNext++;
    }
    private static final int DEFAULT_QUEUE_CAPACITY = 65_536;
    // A timed source task owns one global reservation until its Future's
    // terminal subscriber drain completes, even if its guest resources retired.
    // At capacity we reject new timed task admission, never defer an existing
    // deadline or enqueue an unbounded number of blocked notifier threads.
    static final int MAX_ACTIVE_WALL_DEADLINE_TASKS = 256;
    private static final Semaphore WALL_DEADLINE_ADMISSIONS =
            new Semaphore(MAX_ACTIVE_WALL_DEADLINE_TASKS);

    static int availableWallDeadlineAdmissions() {
        return WALL_DEADLINE_ADMISSIONS.availablePermits();
    }

    /**
     * Host-owned wall-clock expiration. Separate from actor/scheduler carriers:
     * an unresolved await cannot consume a new 250 ms budget on resumption.
     * Timer callbacks never execute guest turns or interrupt active carriers.
     */
    private static final ScheduledThreadPoolExecutor WALL_DEADLINES = createWallDeadlineTimer();

    private static ScheduledThreadPoolExecutor createWallDeadlineTimer() {
        AtomicInteger threadId = new AtomicInteger();
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2,
                runnable -> Thread.ofPlatform().daemon(true)
                        .name("ores-source-wall-deadline-" + threadId.incrementAndGet())
                        .unstarted(runnable));
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }

    @FunctionalInterface
    interface TurnExecutor {
        void execute(Runnable turn);
    }

    /** One compiler-generated async state-machine turn. */
    @FunctionalInterface
    public interface Task<T> {
        Step<T> resume(Resume resume) throws Exception;
    }

    /**
     * Internal source task with heap-owned lexical unwind frames. Cancellation
     * is delivered to its owning scheduler as an authenticated terminal
     * resume, NOT as an ordinary producer failure or a foreign-thread callback.
     * It must bypass source catch and finish its defers/guards before Done.
     */
    public interface CleanupAwareTask<T> extends Task<T> {
        /**
         * True while the task waits in a cleanup that its own code came to. A
         * cancellation then waits too: the cleanup ends first, and the task is
         * cancelled at its next wait after it. Called between its turns.
         */
        default boolean cleanupRunning() { return false; }

        /** A task whose turns are {@code turns}, and whose cleanups are those of {@code source}. */
        static <T> CleanupAwareTask<T> around(CleanupAwareTask<?> source, Task<T> turns) {
            return new CleanupAwareTask<>() {
                @Override public Step<T> resume(Resume resume) throws Exception { return turns.resume(resume); }
                @Override public boolean cleanupRunning() { return source.cleanupRunning(); }
            };
        }
    }

    /** Fatal failure of the physical cleanup witness; do not reclaim loans. */
    public static final class CleanupIncompleteError extends Error {
        public CleanupIncompleteError(String message) { super(message); }
        public CleanupIncompleteError(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Result of one resumable task turn. */
    public sealed interface Step<T> permits Done, Await, Cooperate, Sleep, StdioAdmission {
        /**
         * Potential scheduler boundary, not evidence that a task actually parked.
         * A settled Future or immediately admitted stdio operation can complete
         * without an observed wait interval.
         */
        default SuspensionReason potentialSuspensionReason() {
            if (this instanceof Done<?>) return SuspensionReason.NONE;
            if (this instanceof Await<?>) return SuspensionReason.FUTURE_WAIT;
            if (this instanceof Sleep<?>) return SuspensionReason.TIMER_WAIT;
            if (this instanceof StdioAdmission<?>) return SuspensionReason.BACKPRESSURE;
            if (this instanceof Cooperate<?>) return SuspensionReason.COOPERATIVE_YIELD;
            throw new IllegalStateException("unclassified scheduler step");
        }
    }

    /** Candidate semantic IDs from atto-spec#429, not profiler wire tags.
     * Explicit IDs rather than enum ordinals preserve schema stability. */
    public enum SuspensionReason {
        NONE(0), FUTURE_WAIT(1), CHANNEL_WAIT(2), IO_WAIT(3), TIMER_WAIT(4),
        ACTOR_WAIT(5), LOCK_WAIT(6), RESOURCE_WAIT(7), BACKPRESSURE(8),
        COOPERATIVE_YIELD(9), DEBUGGER_PAUSE(10), TASK_JOIN(11),
        SELECT_WAIT(12), UNKNOWN_WAIT(13);

        private final int id;
        SuspensionReason(int id) { this.id = id; }
        public int id() { return id; }
    }

    /** The async task has produced its final value. */
    public record Done<T>(T value) implements Step<T> { }

    /**
     * The async task is suspended on a Future. The scheduler, not the Future,
     * owns the continuation placement.
     */
    public record Await<T>(OresFuture<?> future, WaitStop stop) implements Step<T> {
        public Await {
            Objects.requireNonNull(future, "future");
        }

        public Await(OresFuture<?> future) {
            this(future, null);
        }
    }

    /**
     * Lets a task's owner end the task's current wait early. The awaited
     * Future is left alone. The task resumes with a failure that
     * {@link #isStoppedWait} recognises. It may also be resumed that way after
     * the reason has gone, so it must check and, if need be, wait again.
     */
    public static final class WaitStop {
        private final java.util.function.BooleanSupplier requested;
        private volatile Runnable wake;

        /** @param requested read on the task's own carrier when a wait begins */
        public WaitStop(java.util.function.BooleanSupplier requested) {
            this.requested = Objects.requireNonNull(requested, "requested");
        }

        /** Call from any thread, after {@code requested} has become true. */
        public void signal() {
            Runnable current = wake;
            if (current != null) current.run();
        }
    }

    private static final class StoppedWait extends RuntimeException {
        private StoppedWait() { super("wait stopped", null, false, false); }
    }

    private static final StoppedWait STOPPED_WAIT = new StoppedWait();

    public static boolean isStoppedWait(Throwable failure) {
        return failure == STOPPED_WAIT;
    }

    /**
     * Cooperative scheduler handoff. This produces no language value and
     * resumes the same task only after the current carrier turn has unwound.
     */
    public record Cooperate<T>() implements Step<T> { }

    /**
     * Compiler-lowered nonparking sleep. Like Await, this is a single logical
     * suspension of the EXISTING execution, not a child Task or a physical
     * thread sleep. The timer is owned by the current TaskRunner (unlike an
     * arbitrary shared Future), so cancellation/STOP revokes its registration.
     *
     * A synchronous-looking source sleep_blocking must lower through this
     * Step in a suspending context; calling Thread.sleep on a carrier is NOT
     * an implementation of this operation.
     */
    public record Sleep<T>(OresTimers timers, long delayNanos) implements Step<T> {
        public Sleep {
            Objects.requireNonNull(timers, "timers");
            if (delayNanos < 0) {
                throw new IllegalArgumentException("negative sleep duration");
            }
        }
    }

    // Runtime-private owned operation. Never expose arbitrary Future cancellation
    // as a guest or compiler-controlled option on shared Await.
    private record StdioAdmission<T>(AsyncStdioLogs descriptor, String text) implements Step<T> { }

    static <T> Step<T> stdioAdmission(AsyncStdioLogs descriptor, String text) {
        requireCurrent();
        if (currentExecutionContext() == null) throw new IllegalStateException("stdio admission requires an admitted execution");
        return new StdioAdmission<>(Objects.requireNonNull(descriptor), Objects.requireNonNull(text));
    }

    /** Trusted lowering boundary. Null means committed on this dispatch;
     * a nonnull Step transfers admission to the existing scheduler owner.
     * The caller must return that Step and retain its post-call continuation;
     * it must never retry an already accepted record. No Future on the fast path.
     */
    static <T> Step<T> stdioAdmissionOrImmediate(AsyncStdioLogs descriptor, String text) {
        requireCurrent();
        if (currentExecutionContext() == null)
            throw new IllegalStateException("stdio admission requires an admitted execution");
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(text, "text");
        return descriptor.tryAdmitImmediate(text) ? null : stdioAdmission(descriptor, text);
    }

    /**
     * Input delivered to a compiler-generated state machine when it starts or
     * resumes after an await.
     */
    public record Resume(boolean initial, Object value, Throwable failure) {
        private static Resume initialResume() {
            return new Resume(true, null, null);
        }

        private static Resume completed(Object value, Throwable failure) {
            return new Resume(false, value, failure);
        }
    }

    // Await dependencies are VM-wide, not scheduler-local: tasks on distinct
    // schedulers may await each other. Identity is essential for Future tokens.
    // Entries exist only while a task is suspended on a pending Future.
    private static final Object AWAIT_GRAPH_LOCK = new Object();
    private static final IdentityHashMap<OresFuture<?>, OresFuture<?>> AWAIT_GRAPH =
            new IdentityHashMap<>();

    private static boolean registerAwaitDependency(TaskRunner<?> runner,
            OresFuture<?> awaited) {
        OresFuture<?> owner = runner.completion;
        synchronized (AWAIT_GRAPH_LOCK) {
            if (AWAIT_GRAPH.containsKey(owner)) {
                throw new IllegalStateException("task already has an active Future await");
            }
            OresFuture<?> cursor = awaited;
            int remaining = AWAIT_GRAPH.size() + 1;
            while (cursor != null && remaining-- > 0) {
                if (cursor == owner) return false;
                cursor = AWAIT_GRAPH.get(cursor);
            }
            if (cursor != null) {
                // A pre-existing cyclic graph is a runtime invariant violation.
                throw new IllegalStateException("Future await graph contains a cycle");
            }
            AWAIT_GRAPH.put(owner, awaited);
            runner.awaitEdgeRegistered = true;
            return true;
        }
    }

    /**
     * Runs at the start and end of every turn, so the common case (no edge)
     * must not take the VM-wide graph lock. The flag is written only under
     * the lock together with the map, so reading false here is equivalent to
     * having acquired the lock before any concurrent registration.
     */
    private static void removeAwaitDependency(TaskRunner<?> runner) {
        if (!runner.awaitEdgeRegistered) return;
        synchronized (AWAIT_GRAPH_LOCK) {
            if (runner.awaitEdgeRegistered) {
                AWAIT_GRAPH.remove(runner.completion);
                runner.awaitEdgeRegistered = false;
            }
        }
    }

    static boolean hasAwaitDependency(OresFuture<?> owner) {
        synchronized (AWAIT_GRAPH_LOCK) {
            return AWAIT_GRAPH.containsKey(owner);
        }
    }

    private final String name;
    private final long schedulerDomain;
    private final ActorFrameArena sourceActorFrameArena;
    private boolean observeActorResumes;
    void observeActorResumes() { observeActorResumes = true; }
    private final AtomicLong nextExecution = new AtomicLong();
    private final int parallelism;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    /** Non-null when carriers honor a preferred-carrier hint. */
    private final LocalityCarrierPool localityPool;
    private final TurnExecutor turnExecutor;
    private final Set<TaskRunner<?>> tasks = ConcurrentHashMap.newKeySet();
    /**
     * Tasks that have physically stopped executing but whose cleanup or
     * retirement failed. They are held strongly here (never reclaimed) and
     * keep {@link #hasIncompleteCleanup()} true, but they no longer count as
     * live work. Otherwise an actor STOP waiting for physical quiescence would
     * hang forever instead of reaching its quarantine/report path.
     */
    private final Set<TaskRunner<?>> quarantined = ConcurrentHashMap.newKeySet();
    /** Linearizes new task admission with scheduler shutdown. */
    private final Object taskAdmissionLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    /** Actor STOP seals task admission without closing the cleanup executor. */
    private final AtomicBoolean actorStopSealed = new AtomicBoolean();
    private final AtomicInteger retiringPhysicalCallbacks = new AtomicInteger();
    /** Tracks terminal subscriber drains even after a Task leaves the live set. */
    private final AtomicInteger pendingTerminalNotifications = new AtomicInteger();
    private final AtomicReference<Throwable> physicalRetirementFailure = new AtomicReference<>();
    private volatile Runnable actorStopQuiescenceListener;
    private volatile Runnable actorRestartQuiescenceListener;
    /** After a panic in an actor, a cleanup that already runs does not go on. */
    private volatile boolean runningCleanupsEnd;
    private final AtomicLong watchdogOverruns = new AtomicLong();
    // Fixed-size scheduler-local host counters. No callbacks or per-event objects.
    // Counts are cumulative modulo 2^64; readers must detect wrap independently.
    private final java.util.concurrent.atomic.AtomicLongArray pendingWaitAttempts =
            new java.util.concurrent.atomic.AtomicLongArray(14);
    private final java.util.concurrent.atomic.AtomicLongArray readyWaitFastPaths =
            new java.util.concurrent.atomic.AtomicLongArray(14);
    private final AtomicLong admittedCooperativeYields = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicLongArray pendingAtLeaseRelease =
            new java.util.concurrent.atomic.AtomicLongArray(14);
    private final java.util.concurrent.atomic.AtomicLongArray publishedAtLeaseRelease =
            new java.util.concurrent.atomic.AtomicLongArray(14);

    /** A pending Future was observed immediately before registration was attempted.
     * Completion or STOP may win before carrier release; this is not park duration. */
    public long pendingWaitAttempts(SuspensionReason reason) {
        return pendingWaitAttempts.get(Objects.requireNonNull(reason).id());
    }

    /** A terminal Future was observed on the no-registration path. */
    public long readyWaitFastPaths(SuspensionReason reason) {
        return readyWaitFastPaths.get(Objects.requireNonNull(reason).id());
    }

    /** Admitted epoch with no scheduler payload at physical lease release.
     * Not a producer-settlement observation or a complete timing receipt. */
    public long pendingAtLeaseRelease(SuspensionReason reason) {
        return pendingAtLeaseRelease.get(Objects.requireNonNull(reason).id());
    }

    /** An admitted wait already had a scheduler resume payload at lease release. */
    public long publishedAtLeaseRelease(SuspensionReason reason) {
        return publishedAtLeaseRelease.get(Objects.requireNonNull(reason).id());
    }

    /** Successful RUNNING-to-WAITING transition for runnable cooperate handoffs. */
    public long admittedCooperativeYields() {
        return admittedCooperativeYields.get();
    }
    /** Built once: a per-turn lambda here allocated on every dispatch. */
    private final java.util.function.Consumer<ActorTurnWatchdog.Lease> onWatchdogOverrun =
            ignored -> watchdogOverruns.incrementAndGet();

    /**
     * Create a user-owned scheduler with exactly {@code parallelism} carrier
     * threads and a bounded ready queue.
     */
    public OresScheduler(int parallelism) {
        this(parallelism, DEFAULT_QUEUE_CAPACITY, Runnable::run);
    }

    public OresScheduler(int parallelism, int queueCapacity) {
        this(parallelism, queueCapacity, Runnable::run);
    }

    private OresScheduler(
            int parallelism,
            int queueCapacity,
            TurnExecutor turnExecutor) {
        if (parallelism <= 0) {
            throw new IllegalArgumentException("scheduler parallelism must be positive");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("scheduler queue capacity must be positive");
        }

        this.schedulerDomain = ExecutionContext.allocateRuntimeDomain();
        this.sourceActorFrameArena = null;
        this.name = "ores-user-scheduler-" + schedulerDomain;
        this.parallelism = parallelism;
        this.turnExecutor = Objects.requireNonNull(turnExecutor, "turnExecutor");

        AtomicInteger carrierId = new AtomicInteger();
        ThreadFactory factory = task -> Thread.ofPlatform()
                .daemon(true)
                .name(name + "-carrier-" + carrierId.getAndIncrement())
                .stackSize(LogicalStackQuota.CARRIER_STACK_BYTES)
                .unstarted(LogicalStackQuota.carrierBody(LogicalStackQuota.CARRIER_STACK_BYTES, () -> {
                    state().schedulerCarrier = Boolean.TRUE;
                    try {
                        task.run();
                    } finally {
                        state().schedulerCarrier = null;
                    }
                }));
        // Continuations prefer the carrier that last ran their task
        // (CONTINUATION_LOCALITY_V1 rule 5); see LocalityCarrierPool.
        LocalityCarrierPool pool = new LocalityCarrierPool(parallelism, queueCapacity, factory);
        pool.prestartAll();
        this.executor = pool;
        this.ownedExecutor = pool;
        this.localityPool = pool;
    }

    private OresScheduler(
            String name,
            int parallelism,
            Executor executor,
            ExecutorService ownedExecutor,
            TurnExecutor turnExecutor,
            ActorFrameArena actorFrameArena) {
        if (actorFrameArena != null && parallelism != 1)
            throw new IllegalArgumentException("actor frame scheduler requires one logical carrier");
        this.sourceActorFrameArena = actorFrameArena;
        this.name = Objects.requireNonNull(name, "name");
        this.schedulerDomain = ExecutionContext.allocateRuntimeDomain();
        if (parallelism <= 0) {
            throw new IllegalArgumentException("scheduler parallelism must be positive");
        }
        this.parallelism = parallelism;
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ownedExecutor = ownedExecutor;
        this.turnExecutor = Objects.requireNonNull(turnExecutor, "turnExecutor");
        this.localityPool = executor instanceof LocalityCarrierPool pool ? pool : null;
    }

    /**
     * Runtime-owned scheduler facade over an existing VM executor. Closing the
     * facade cancels its tasks but does not shut down the shared VM executor.
     */
    static OresScheduler runtimeOwned(
            String name,
            int parallelism,
            Executor executor) {
        return runtimeOwned(name, parallelism, executor, Runnable::run);
    }

    /**
     * Runtime-owned scheduler whose physical carrier dispatch is distinct from
     * guest-turn admission. The carrier executor owns only where the task runs;
     * the turn executor owns the entered language/context boundary.
     *
     * <p>This separation is critical for await completion publication:
     * {@link TaskRunner#afterCarrierTurn()} runs after {@code turnExecutor}
     * returns, so a terminal Future cannot become externally visible until the
     * guest turn has completely left its Truffle context.</p>
     */
    static OresScheduler runtimeOwned(
            String name,
            int parallelism,
            Executor executor,
            TurnExecutor turnExecutor) {
        return runtimeOwned(name, parallelism, executor, turnExecutor, null);
    }

    static OresScheduler runtimeOwned(String name, int parallelism, Executor executor,
            TurnExecutor turnExecutor, ActorFrameArena actorFrameArena) {
        return new OresScheduler(name, parallelism, executor, null, turnExecutor, actorFrameArena);
    }

    /**
     * Context-owned scheduler with private carriers. Each guest turn is wrapped
     * by the owning language context before scheduler binding is installed.
     */
    static OresScheduler managed(
            int parallelism,
            TurnExecutor turnExecutor) {
        return new OresScheduler(
                parallelism,
                DEFAULT_QUEUE_CAPACITY,
                turnExecutor);
    }

    /** True only on private carriers owned by user-created OresSchedulers. */
    public static boolean isSchedulerCarrierThread() {
        return Boolean.TRUE.equals(peek().schedulerCarrier);
    }

    public String name() {
        return name;
    }

    public int parallelism() {
        return parallelism;
    }

    /** Number of physical dispatch turns flagged by the independent watchdog. */
    public long watchdogOverruns() {
        return watchdogOverruns.get();
    }

    /** Poll records forward progress without claiming a physical carrier handoff. */
    static void checkpointCurrentTurn() {
        ActorTurnWatchdog.Lease lease = peek().watchdogLease;
        if (lease != null) lease.checkpoint();
    }

    /** Advisory request; only a compiler-lowered continuation may actually yield. */
    public static boolean preemptionRequested() {
        ActorTurnWatchdog.Lease lease = peek().watchdogLease;
        return lease != null && lease.preemptionRequested();
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** Scheduler currently executing this Ores task turn, if any. */
    public static OresScheduler current() {
        return peek().current;
    }

    public static OresScheduler requireCurrent() {
        OresScheduler scheduler = peek().current;
        if (scheduler == null) {
            throw new IllegalStateException(
                    "operation requires an executing OresScheduler task");
        }
        return scheduler;
    }

    /**
     * Stable logical execution-domain token for the currently running
     * scheduler task, or {@code null} outside a scheduler task.
     *
     * <p>The token survives await/resume carrier migration and is intentionally
     * distinct for concurrent tasks sharing the same OresScheduler.</p>
     */
    public static Object currentTaskDomain() {
        return peek().executionContext;
    }

    /**
     * Stable logical execution context for the current Oreslang task.
     *
     * <p>This identity survives await/cooperate carrier migration. It is
     * deliberately distinct from {@link #currentDispatchId()} and from any
     * actor heap/allocation domain.</p>
     */
    public static ExecutionContext currentExecutionContext() {
        return peek().executionContext;
    }

    static ActorSourceTaskFrame currentActorSourceTaskFrame() {
        ThreadState s = peek();
        ActorSourceTaskFrame frame = s.actorFrame;
        if (frame != null && (s.current == null || s.current.sourceActorFrameArena != frame.arena()
                || s.executionContext != frame.executionContext()
                || ActorRuntime.currentActorFrameArena() != frame.arena()))
            throw new SecurityException("foreign actor SourceTask frame");
        return frame;
    }

    /** Bind supported compiler-admitted scalar arguments for the current actor SourceTask. */
    public static List<?> bindActorSourceParameters(List<?> arguments) {
        ActorSourceTaskFrame frame = currentActorSourceTaskFrame();
        if (frame == null) return arguments;
        List<Object> decoded = frame.bindSourceParameters(arguments);
        return decoded == null ? arguments : decoded;
    }

    /** Validate the same parameter slots after a fresh scheduler dispatch. */
    public static void verifyActorSourceParameters(List<?> arguments) {
        ActorSourceTaskFrame frame = currentActorSourceTaskFrame();
        if (frame != null) frame.verifySourceParameters(arguments);
    }

    /**
     * Identifier for the current scheduler dispatch turn, or {@code 0} outside
     * an OresScheduler dispatch. A continuation resumed after {@code await}
     * always observes a different dispatch id, even when the scheduler chooses
     * the same physical carrier thread immediately.
     */
    public static long currentDispatchId() {
        return peek().dispatchId;
    }

    /**
     * Thrown by a derived Future (map, flat_map) whose awaited Future was itself
     * cancelled by the runtime: the derived Future then ends cancelled too, as
     * race and first already do. The Future's own state is the proof. A
     * CancellationException that was merely thrown does not qualify.
     */
    public static RuntimeException awaitedCancellation(OresFuture<?> awaited) {
        if (!awaited.isCancelled()) {
            throw new IllegalStateException("the awaited Future was not cancelled");
        }
        return new TaskCancelled();
    }

    /**
     * What guest code is told if it awaits a task that was cancelled. Unlike its own
     * cancellation, it can catch this. Uncaught, it cancels the awaiting task too.
     */
    public static RuntimeException taskCancelled() { return new TaskCancelled(); }

    public static boolean isTaskCancelled(Throwable failure) { return failure instanceof TaskCancelled; }

    private static final class TaskCancelled extends RuntimeException {
        private TaskCancelled() { super("the task was cancelled", null, false, false); }
    }

    public static <T> Step<T> done(T value) {
        return new Done<>(value);
    }

    public static <T> Step<T> await(OresFuture<?> future) {
        return new Await<>(Objects.requireNonNull(future, "future"));
    }

    /** As {@link #await(OresFuture)}, for a wait that {@code stop} can end early. */
    public static <T> Step<T> await(OresFuture<?> future, WaitStop stop) {
        return new Await<>(future, Objects.requireNonNull(stop, "stop"));
    }

    /** Lowering target for source-level `rt cooperate`. */
    public static <T> Step<T> cooperate() {
        return new Cooperate<>();
    }

    /**
     * One scheduler-authenticated sleep suspension with no new task, no
     * physical carrier wait and no inline producer callback. Legal only
     * within a compiler-generated susp frame on an admitted scheduler turn.
     *
     * Timer expiry is merely readiness, like an NIO Future completing on
     * its reactor. Both resume on this execution's OWN scheduler, with the
     * same ExecutionContext and a fresh physical dispatch ID.
     */
    public static <T> Step<T> sleepNanos(OresTimers timers, long delayNanos) {
        requireCurrent();
        if (currentExecutionContext() == null) {
            throw new IllegalStateException("sleep requires an admitted execution context");
        }
        return new Sleep<>(timers, delayNanos);
    }

    /**
     * Read-only cooperative cancellation poll for a compiler-generated safe
     * point inside the CURRENT tracked Task turn. It grants no cancellation
     * authority and never interrupts a physical carrier.
     *
     * Ordinary scheduler tasks without a tracked cancellation owner report
     * false; nested inline Task turns restore the previous owner's token.
     */
    public static boolean cancellationRequested() {
        return TaskHandle.currentCancellationRequested();
    }

    /**
     * Source interpreter only: true during every scheduler-authenticated
     * terminal-cleanup turn, including subsequent awaited defer/iterator-close
     * resumptions. Cancellation is injected exactly once, but its cleanup
     * authority persists until the Task physically retires. This is NOT a
     * caller-provided CancellationException classifier or general guest right.
     */
    public static boolean cancellationCleanupTurn() {
        return Boolean.TRUE.equals(peek().cancellationCleanup);
    }

    /**
     * Explicit cancellation checkpoint for compiler-lowered loops and
     * carefully selected synchronous boundaries. A pending cancellation
     * raises a private runtime marker, unwinding ordinary Java finally blocks
     * before the Task reaches its terminal quiescence barrier.
     *
     * Never lower this inside an ownership-critical or non-reentrant section;
     * do not insert it automatically into every ordinary watchdog poll.
     * Async finally/defer lowering requires a separate cleanup state machine.
     */
    public static void cancellationCheckpoint() {
        TaskHandle.checkCurrentCancellationCheckpoint();
    }

    /**
     * Start one compiler-lowered async task on this scheduler.
     *
     * <p>The returned Future represents the whole task. Awaiting it from another
     * scheduler does not move the waiter onto this scheduler.</p>
     */
    public <T> OresFuture<T> start(Task<T> task) {
        return start(task, () -> { });
    }

    /**
     * Host-runtime opt-in for a cancellable Task with a distinct physical
     * quiescence barrier. This does not change existing Future semantics.
     * Source Task syntax and structured actor scopes require separate lowering.
     */
    public <T> TaskHandle<T> startTracked(Task<T> task) {
        return TaskHandle.start(this, task);
    }

    /**
     * Create an explicit host/runtime Task scope. The caller must seal or
     * close it and await its getDone() barrier when physical quiescence matters.
     * Guest actor/tenant authority is not exposed by this staging API.
     */
    public TaskScope newTaskScope() {
        synchronized (taskAdmissionLock) {
            ensureTaskAdmissionOpen();
            return new TaskScope(this);
        }
    }

    /**
     * Trusted runtime lifecycle hook. A cancelled Future can settle before
     * the current guest carrier has physically exited; this callback fires
     * only after task execution is quiescent (or before it ever started).
     * Never use Future settlement alone to reclaim guest-owned resources.
     */
    <T> OresFuture<T> start(Task<T> task, Runnable onQuiescent) {
        return startAdmitted(task, onQuiescent, null, 0L, () -> { });
    }

    /**
     * Trusted runtime-only admission with an independently enforced remaining
     * wall budget. Used for UNTRUSTED source continuations, including children
     * sharing one logical quota. Do not expose this to guest code.
     */
    <T> OresFuture<T> startWithWallDeadline(
            Task<T> task, Runnable onQuiescent, long remainingNanos,
            Throwable deadlineFailure) {
        Objects.requireNonNull(deadlineFailure, "deadlineFailure");
        return startWithWallDeadline(task, onQuiescent, remainingNanos,
                deadlineFailure, () -> { });
    }

    /**
     * Conservative physical reclamation gate for runtime-owned actor schedulers.
     * A Task stays in this live set until its physical onQuiescent callback
     * has returned successfully. This also covers the interval when a Task
     * has already reached TERMINAL but a host/FFI retirement callback is
     * still running, and covers an ordinary Task's live carrier. A failed
     * cleanup/retirement callback remains retained indefinitely for quarantine.
     * The actor must never interpret Future.isDone() as a heap release proof.
     */
    public boolean hasIncompleteCleanup() {
        return physicalRetirementFailure.get() != null
                || !quarantined.isEmpty()
                || !tasks.isEmpty()
                || retiringPhysicalCallbacks.get() != 0
                || pendingTerminalNotifications.get() != 0;
    }
    boolean actorStopPhysicallyQuiescent() {
        return tasks.isEmpty() && retiringPhysicalCallbacks.get() == 0
                && pendingTerminalNotifications.get() == 0;
    }

    Runnable sealActorStopAdmission(Runnable onPhysicallyQuiescent) {
        Objects.requireNonNull(onPhysicallyQuiescent, "onPhysicallyQuiescent");
        final List<TaskRunner<?>> snapshot;
        synchronized (taskAdmissionLock) {
            if (!actorStopSealed.compareAndSet(false, true)) return () -> { };
            actorStopQuiescenceListener = onPhysicallyQuiescent;
            snapshot = oldestFirst();
        }
        AtomicBoolean cancellationPublished = new AtomicBoolean();
        return () -> {
            if (!cancellationPublished.compareAndSet(false, true)) return;
            Throwable firstFailure = null;
            try {
                for (TaskRunner<?> runner : snapshot) {
                    if (runner.partOfCleanup && !runningCleanupsEnd) continue;
                    try { runner.completion.cancel(false); }
                    catch (RuntimeException | Error failure) {
                        if (firstFailure == null) firstFailure = failure;
                        else if (firstFailure != failure) firstFailure.addSuppressed(failure);
                    }
                }
            } finally {
                notifyActorStopQuiescent();
            }
            if (firstFailure instanceof RuntimeException runtime) throw runtime;
            if (firstFailure instanceof Error fatal) throw fatal;
        };
    }

    /**
     * An actor restarts: cancel what its failed incarnation still runs. The
     * actor then drops this scheduler, which stays open until then because the
     * cleanup of a cancelled task may itself start one.
     */
    void cancelActorTasks(Runnable onPhysicallyQuiescent) {
        final List<TaskRunner<?>> snapshot;
        synchronized (taskAdmissionLock) {
            if (actorStopSealed.get()) return;
            actorRestartQuiescenceListener = onPhysicallyQuiescent;
            snapshot = oldestFirst();
        }
        for (TaskRunner<?> runner : snapshot) {
            if (!runner.partOfCleanup || runningCleanupsEnd) runner.completion.cancel(false);
        }
        notifyActorStopQuiescent();
    }

    /**
     * A task is cancelled before the tasks that it started. They run on while this goes on,
     * and a scope whose tasks were all cancelled ends normally: its owner would go on after it.
     */
    private List<TaskRunner<?>> oldestFirst() {
        List<TaskRunner<?>> oldestFirst = new ArrayList<>(tasks);
        oldestFirst.sort(java.util.Comparator.comparingLong(runner -> runner.executionContext.id().execution()));
        return oldestFirst;
    }

    /**
     * The program has to stop: cancel every task, except what a running cleanup waits for.
     */
    void cancelProgramTasks() {
        for (TaskRunner<?> runner : oldestFirst()) {
            if (!runner.partOfCleanup) runner.completion.cancel(false);
        }
    }

    /** Waits until no task is left, also none that is cancelled and still cleans up. */
    boolean awaitNoTasks(long deadline) throws InterruptedException {
        while (!tasks.isEmpty()) {
            if (System.nanoTime() - deadline >= 0) return false;
            Thread.sleep(1);
        }
        return true;
    }

    /**
     * What the cleanups that already run wait for, and the tasks they started. A
     * restart or a stop of the actor does not cancel these.
     */
    Set<OresFuture<?>> futuresOfRunningCleanups() {
        if (runningCleanupsEnd) return Set.of();
        Set<OresFuture<?>> found = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (TaskRunner<?> runner : tasks) {
            if (runner.partOfCleanup) found.add(runner.completion);
            else if (!runner.cleanupRunning()) continue;
            OresFuture.RuntimeWaiterRegistration<?> waits = runner.activeAwaitRegistration.get();
            if (waits != null) found.add(waits.awaited());
        }
        return found;
    }

    /**
     * A panic: the cleanups of this actor that already run end at their next wait.
     * A task that was cancelled before, and was left to end its cleanup, is told now.
     */
    void endRunningCleanups() {
        runningCleanupsEnd = true;
        for (TaskRunner<?> runner : Set.copyOf(tasks)) {
            if (runner.partOfCleanup) runner.completion.cancel(false);
            else if (runner.task instanceof CleanupAwareTask<?>) runner.requestCleanupCancellation();
        }
    }

    /**
     * The cleanup before a restart took too long. What still waits is dropped: its
     * code does not run again, and its memory goes with the actor's old heap. Called
     * on the actor's own turn, so none of its tasks runs now.
     */
    void dropActorTasks(Throwable reason) {
        for (TaskRunner<?> runner : Set.copyOf(tasks)) runner.failTerminal(reason);
        notifyActorStopQuiescent();
    }

    private void notifyActorStopQuiescent() {
        Runnable listener = actorStopSealed.get() ? actorStopQuiescenceListener : actorRestartQuiescenceListener;
        if (listener != null && actorStopPhysicallyQuiescent()) {
            listener.run();
        }
    }


    /** Called only after the winning Future's terminal callbacks have drained. */
    <T> OresFuture<T> startWithWallDeadline(
            Task<T> task, Runnable onQuiescent, long remainingNanos,
            Throwable deadlineFailure, Runnable onNotificationDrained) {
        Objects.requireNonNull(deadlineFailure, "deadlineFailure");
        Objects.requireNonNull(onNotificationDrained, "onNotificationDrained");
        return startAdmitted(task, onQuiescent, deadlineFailure,
                Math.max(0L, remainingNanos), onNotificationDrained);
    }

    /**
     * Trusted host entry for explicitly independent DATA frames. The caller
     * supplies state-loan checks and any actor-level carrier serialization.
     * A full gate returns null without scheduling the task or taking ownership.
     * A successful admission retains its permit across every TaskRunner await,
     * including cancellation until both cleanup and notification drain return.
     */
    <T> OresFuture<T> tryStartReceive(ActorReceiveAdmission gate, long incarnation,
                                      Task<T> task, Runnable cleanup) {
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(cleanup, "cleanup");
        ReceiveRetirement debt = new ReceiveRetirement(gate, incarnation);
        return startAdmitted(task, () -> {
            cleanup.run(); // failure deliberately retains debt for quarantine
            debt.retirePhysical();
        }, null, 0L, debt::drainObservers, null, debt);
    }

    private static final class ReceiveRetirement {
        private final ActorReceiveAdmission gate;
        private final long incarnation;
        private ActorReceiveAdmission.Permit permit;
        private boolean physical, drained;

        ReceiveRetirement(ActorReceiveAdmission gate, long incarnation) {
            this.gate = gate;
            this.incarnation = incarnation;
        }

        synchronized boolean enter() {
            permit = gate.tryEnter(incarnation);
            return permit != null;
        }

        synchronized void retirePhysical() {
            physical = true;
            if (drained) permit.close();
        }

        synchronized void drainObservers() {
            drained = true;
            if (physical) permit.close();
        }
    }

    /**
     * Trusted host adapter only. The check captures a specific authorized
     * incarnation, placement and artifact. It must read local, nonblocking
     * authority state and deny stale or unavailable evidence. No guest calls.
     * A successful check admits this turn only. Revoke before draining all
     * in-flight work. Future completion alone does not permit heap reuse.
     */
    <T> OresFuture<T> startTenantTask(Task<T> task, Runnable onQuiescent,
            long remainingNanos, Throwable deadlineFailure, Runnable onNotificationDrained,
            java.util.function.BooleanSupplier turnAuthorized) {
        return startAdmitted(task, onQuiescent,
                Objects.requireNonNull(deadlineFailure, "deadlineFailure"),
                Math.max(0L, remainingNanos), onNotificationDrained,
                Objects.requireNonNull(turnAuthorized, "turnAuthorized"), null);
    }

    private <T> OresFuture<T> startAdmitted(
            Task<T> task, Runnable onQuiescent, Throwable deadlineFailure,
            long remainingNanos, Runnable onNotificationDrained) {
        return startAdmitted(task, onQuiescent, deadlineFailure, remainingNanos,
                onNotificationDrained, null, null);
    }

    private <T> OresFuture<T> startAdmitted(
            Task<T> task, Runnable onQuiescent,
            Throwable deadlineFailure, long remainingNanos,
            Runnable onNotificationDrained, java.util.function.BooleanSupplier turnAuthorized,
            ReceiveRetirement receive) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(onQuiescent, "onQuiescent");
        Objects.requireNonNull(onNotificationDrained, "onNotificationDrained");
        // Linearize open-check + live-set registration with close(), but do
        // NOT hold the lock while handing work to an arbitrary executor.
        // Shutdown must still cancel this task if enqueue blocks or rejects.
        TaskRunner<T> runner = new TaskRunner<>(task, onQuiescent,
                deadlineFailure != null, onNotificationDrained, turnAuthorized);
        boolean registered = false;
        try {
            synchronized (taskAdmissionLock) {
                ensureTaskAdmissionOpen();
                if (deadlineFailure != null) {
                    if (!WALL_DEADLINE_ADMISSIONS.tryAcquire()) {
                        throw new RejectedExecutionException(
                                "global source wall-deadline admission is full");
                    }
                    runner.reserveDeadlineSlot();
                }
                // A receive has no wall-deadline slot. Return its provisional
                // actor frame if the gate is full, before live-set publication.
                if (receive != null && !receive.enter()) {
                    return null;
                }
                try {
                    tasks.add(runner);
                    pendingTerminalNotifications.incrementAndGet();
                    registered = true;
                } catch (RuntimeException | Error failure) {
                    tasks.remove(runner);
                    if (receive != null) receive.permit.close();
                    runner.releaseUnusedDeadlineSlot();
                    throw failure;
                }
            }
        } finally {
            if (!registered) runner.retireUnregisteredFrame();
        }
        try {
            if (deadlineFailure != null) {
                runner.armWallDeadline(remainingNanos, deadlineFailure);
            }
            runner.scheduleInitial();
        } catch (RuntimeException | Error failure) {
            // A concurrent close may already have cancelled and retired the
            // NEW runner. failBeforeStart is idempotent in that case.
            runner.failBeforeStart(failure);
        }
        return runner.completion;
    }

    /**
     * Runtime/host bridge for non-suspending work. Source-level synchronous
     * lambdas may lower to this path.
     */
    public <T> OresFuture<T> startSync(Callable<? extends T> task) {
        Objects.requireNonNull(task, "task");
        AtomicBoolean entered = new AtomicBoolean();
        return start(resume -> {
            if (!resume.initial() || !entered.compareAndSet(false, true)) {
                throw new IllegalStateException(
                        "synchronous scheduler task was resumed more than once");
            }
            return done(task.call());
        });
    }

    /**
     * Bind an already-admitted VM CONTROL/root turn to this scheduler without
     * hopping threads. Used by the legacy root-task bridge while source-level
     * main/async lowering moves to {@link #start(Task)}.
     */
    void runBound(Runnable turn) {
        Objects.requireNonNull(turn, "turn");
        ensureOpen();
        ThreadState state = state();
        OresScheduler prior = state.current;
        long priorDispatch = state.dispatchId;
        ActorSourceTaskFrame priorFrame = state.actorFrame;
        ExecutionContext priorExecution = state.executionContext;
        long id = nextDispatchId(state);
        state.actorFrame = null;
        state.executionContext = null;
        state.current = this;
        state.dispatchId = id;
        try {
            turn.run();
        } finally {
            state.actorFrame = priorFrame;
            state.executionContext = priorExecution;
            state.dispatchId = priorDispatch;
            state.current = prior;
        }
    }

    private void executeTurn(Runnable turn, Runnable afterTurn,
            java.util.function.Consumer<Throwable> admissionFailure, int preferredCarrier) {
        Objects.requireNonNull(turn, "turn");
        Objects.requireNonNull(afterTurn, "afterTurn");
        ensureOpen();
        LocalityCarrierPool.DiscardableTurn carrierTurn = new LocalityCarrierPool.DiscardableTurn() {
            private final AtomicBoolean claimed = new AtomicBoolean();

            @Override
            public void discard() {
                if (!claimed.compareAndSet(false, true)) return;
                // No guest/context admission occurred. The removed wrapper
                // still owns exactly one accepted-dispatch reservation.
                try {
                    admissionFailure.accept(new RejectedExecutionException(
                            "scheduler carrier discarded before admission"));
                } finally {
                    afterTurn.run();
                }
            }

            @Override
            public void run() {
                if (!claimed.compareAndSet(false, true)) return;
                ThreadState state = state();
                boolean priorCarrier = Boolean.TRUE.equals(state.schedulerCarrier);
                OresScheduler previousCarrierScheduler = state.carrierScheduler;
                state.schedulerCarrier = Boolean.TRUE;
                state.carrierScheduler = OresScheduler.this;
                try {
                    turnExecutor.execute(() -> runBound(turn));
                } catch (RuntimeException | Error failure) {
                    // Context admission can fail before runTurn starts. Settle the
                    // owning task instead of leaving the host waiting forever.
                    admissionFailure.accept(failure);
                    if (failure instanceof VirtualMachineError fatal) throw fatal;
                    if (failure instanceof ThreadDeath fatal) throw fatal;
                    if (failure instanceof LinkageError fatal) throw fatal;
                } finally {
                    try {
                        afterTurn.run();
                    } finally {
                        state.carrierScheduler = previousCarrierScheduler;
                        state.schedulerCarrier = priorCarrier ? Boolean.TRUE : null;
                    }
                }
            }
        };
        if (localityPool != null) localityPool.executeNear(carrierTurn, preferredCarrier);
        else executor.execute(carrierTurn);
    }

    /** Authenticated refusal of a new Task from a scheduler's own live
     * actor turn. Ordinary executor/quota denials do not carry this witness. */
    private static final class ActorStopAdmissionRejected extends RejectedExecutionException {
        private final OresScheduler scheduler;
        private ActorStopAdmissionRejected(OresScheduler scheduler) {
            super("OresScheduler " + scheduler.name + " sealed for actor cleanup");
            this.scheduler = scheduler;
        }
    }

    public static boolean currentActorStopAdmissionRejected(Throwable failure) {
        return failure instanceof ActorStopAdmissionRejected stopped
                && current() == stopped.scheduler && stopped.scheduler.actorStopSealed.get()
                && currentExecutionContext() != null && ActorRuntime.inActorExecution()
                && !cancellationCleanupTurn();
    }

    private void ensureTaskAdmissionOpen() {
        ensureOpen();
        if (actorStopSealed.get()) {
            if (current() == this && ActorRuntime.inActorExecution() && !cancellationCleanupTurn())
                throw new ActorStopAdmissionRejected(this);
            throw new RejectedExecutionException(
                    "OresScheduler " + name + " sealed for actor cleanup");
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new RejectedExecutionException(
                    "OresScheduler " + name + " is closed");
        }
    }

    @Override
    public void close() {
        if (peek().current == this) {
            throw new IllegalStateException(
                    "OresScheduler cannot be closed from one of its own task turns; "
                            + "close it from an outside/root scheduler task");
        }
        final Set<TaskRunner<?>> admitted;
        synchronized (taskAdmissionLock) {
            if (!closed.compareAndSet(false, true)) return;
            admitted = Set.copyOf(tasks);
        }

        // Revoke *all* task state before notifying any Future subscriber.
        // Future.cancel() synchronously invokes completion waiters, and an
        // arbitrary waiter may block. A blocked subscriber for task A must
        // not prevent task B's await registration from being detached, or
        // prevent B from retaining only live physical execution resources.
        for (TaskRunner<?> task : admitted) {
            task.revokeFromSchedulerClose();
        }
        for (TaskRunner<?> task : admitted) {
            task.publishCancelledFromSchedulerClose();
        }
        // Do not clear tasks here: cancelled Futures may settle while guest
        // carriers still execute. Each TaskRunner removes itself only after
        // scheduler-confirmed quiescence, including during shutdown.

        try {
            // Awaits are detached above, but the channel operations these turns
            // started still hold process-wide admission slots.
            ChannelRuntime.cancelOwnedBy(this);
        } finally {
            retireOwnedExecutor();
        }
    }

    private void retireOwnedExecutor() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
            // A terminal Future listener runs after CURRENT has been cleared
            // but may still be executing on this executor's physical carrier.
            // Waiting for our own thread to terminate would deadlock/time out.
            if (peek().carrierScheduler != this) {
                try {
                    if (!ownedExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "OresScheduler " + name + " carriers did not terminate");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.util.concurrent.CancellationException(
                            "interrupted while closing OresScheduler " + name);
                }
            }
        }
    }

    private final class TaskRunner<T> implements OresFuture.RuntimeEpochCallback<Object> {
        private static final int NEW = 0;
        private static final int QUEUED = 1;
        private static final int RUNNING = 2;
        private static final int WAITING = 3;
        private static final int TERMINAL = 4;
        private static final int MAX_CLEANUP_DISPATCHES = 4_096;

        private final Task<T> task;
        private final java.util.function.BooleanSupplier turnAuthorized;
        private final ExecutionContext executionContext;
        private final ActorSourceTaskFrame actorFrame;
        /** Started by a cleanup: a restart or a stop of the actor lets it run to its end. */
        private final boolean partOfCleanup;
        /** Carrier slot that ran the previous turn; a soft placement hint only. */
        private volatile int preferredCarrier = LocalityCarrierPool.NO_PREFERENCE;
        /** A cooperate yield requeues behind runnable work, so it forfeits locality. */
        private volatile boolean cooperateYield;
        /** Immutable logical trace identity persists across await/cooperate turns. */
        private volatile TraceContext traceContext;
        private final Runnable onQuiescent;
        // 0=unclaimed, 1=retirement callback executing, 2=retired,
        // 3=callback failed. The publication path cannot overtake state 1.
        private final AtomicInteger quiescenceState = new AtomicInteger();
        private final AtomicReference<Throwable> quiescenceFailure = new AtomicReference<>();
        private final java.util.Map<String, dev.oreslang.interop.MixedInteropBridge.Invoker>
                interopScope = dev.oreslang.interop.MixedInteropBridge.capture();
        private final AtomicInteger phase = new AtomicInteger(NEW);
        private final AtomicBoolean executing = new AtomicBoolean();
        /**
         * Accepted dispatches include queued carrier wrappers that have not
         * entered the guest context yet, plus the bounded cancellation
         * preparation reservation. Cancellation cannot publish physical
         * quiescence while a wrapper or captured producer revoker is live.
         */
        private final AtomicInteger acceptedDispatches = new AtomicInteger();
        /**
         * Guest cancellation checkpoints are observed during the turn, but
         * host Future subscribers must be notified after the guest execution
         * boundary unwinds. Only the RUNNING -> TERMINAL winner owns this.
         */
        private final AtomicBoolean checkpointCancellationPending = new AtomicBoolean();
        private final AtomicBoolean cleanupCancellationInjected = new AtomicBoolean();
        private final AtomicBoolean cleanupIncomplete = new AtomicBoolean();
        private final AtomicInteger cleanupDispatches = new AtomicInteger();
        private final AtomicReference<Resume> pendingResume =
                new AtomicReference<>(Resume.initialResume());
        // The existing pendingResume object is the short per-task publication gate.
        // Wait epoch, payload publication, dependency removal and release decisions
        // use this monitor; no producer hooks, dispatch, or guest code under it.
        private long lastWaitEpoch, activeWaitEpoch;
        private SuspensionReason activeWaitReason;
        // Guarded by pendingResume. A WAITING cancellation reserves an
        // accepted-dispatch retirement debt until its producer revocation ends.
        private boolean cleanupResumePreparing, cleanupResumePrepared;
        private final AtomicReference<TerminalOutcome<T>> terminalOutcome =
                new AtomicReference<>();
        private final AtomicReference<OresFuture.RuntimeWaiterRegistration<?>>
                activeAwaitRegistration = new AtomicReference<>();
        /** A timer or stdio admission is OWNED by this execution, unlike shared awaits. */
        private final AtomicReference<OresFuture<Void>> activeOwnedProducer =
                new AtomicReference<>();
        /** True iff AWAIT_GRAPH holds an edge for completion; written only
         *  under AWAIT_GRAPH_LOCK. Lets turns skip that VM-wide lock. */
        private volatile boolean awaitEdgeRegistered;
        private final OresFuture<T> completion;
        private final boolean timedAdmission;
        private final Runnable onNotificationDrained;
        private final AtomicBoolean deadlineSlotReserved = new AtomicBoolean();
        private final AtomicBoolean deadlineSlotReleased = new AtomicBoolean();
        private final AtomicBoolean deadlineNotificationDrained = new AtomicBoolean();
        private final AtomicBoolean terminalNotificationRetired = new AtomicBoolean();
        private final AtomicBoolean deadlineQuiescenceRetired = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> wallDeadline =
                new AtomicReference<>();
        private volatile ActorTurnWatchdog.Lease watchdogLease;

        private TaskRunner(Task<T> task, Runnable onQuiescent,
                boolean timedAdmission, Runnable onNotificationDrained,
                java.util.function.BooleanSupplier turnAuthorized) {
            this.turnAuthorized = turnAuthorized;
            this.task = task;
            // Capture ancestry ONLY from this scheduler's active guest turn.
            // A foreign Future completion, timer, or raw host thread may
            // enqueue work, but cannot impersonate an admitted Task parent.
            // Parentage is causal metadata, not actor/allocation authority.
            ThreadState admitting = peek();
            ExecutionContext active = admitting.current == OresScheduler.this
                    ? admitting.executionContext : null;
            long parentExecution = active != null
                    && active.id().runtimeDomain() == schedulerDomain
                    ? active.id().execution() : 0L;
            // Capture from the creating logical task, not its transient carrier identity.
            this.traceContext = TraceContext.current();
            TaskRunner<?> starter = admitting.current == OresScheduler.this ? admitting.runner : null;
            this.partOfCleanup = starter != null && (starter.partOfCleanup || starter.cleanupRunning()
                    || starter.cleanupCancellationInjected.get());
            this.onQuiescent = onQuiescent;
            this.timedAdmission = timedAdmission;
            this.onNotificationDrained = onNotificationDrained;
            this.completion = new OresFuture<>(
                    () -> true, this::cancelFromFuture, this::notificationDrained,
                    task instanceof CleanupAwareTask<?>);
            if (sourceActorFrameArena == null) {
                long execution = allocatePositiveId(nextExecution, "execution");
                this.executionContext = ExecutionContext.task(schedulerDomain, execution, parentExecution);
                this.actorFrame = null;
            } else {
                if (ActorRuntime.currentActorFrameArena() != sourceActorFrameArena)
                    throw new SecurityException("source task admission requires owning actor carrier");
                ExecutionContext parent = parentExecution == 0 ? null : active;
                if (parent != null && (admitting.actorFrame == null
                        || admitting.actorFrame.executionContext() != parent
                        || admitting.actorFrame.arena() != sourceActorFrameArena))
                    throw new SecurityException("parent SourceTask is not bound to this dispatch");
                ExecutionContext issued = sourceActorFrameArena.newActorTaskExecution(schedulerDomain, parent);
                try {
                    this.actorFrame = new ActorSourceTaskFrame(sourceActorFrameArena, issued);
                } catch (RuntimeException | Error failure) {
                    sourceActorFrameArena.cancel(issued);
                    throw failure;
                }
                this.executionContext = issued;
            }
        }

        private void retireUnregisteredFrame() {
            if (actorFrame != null) actorFrame.retireAfterQuiescence();
        }

        private void reserveDeadlineSlot() {
            if (!timedAdmission || !deadlineSlotReserved.compareAndSet(false, true)) {
                throw new IllegalStateException("wall deadline slot reserved twice");
            }
        }

        private void notificationDrained() {
            try {
                // Terminal is visible before synchronous callbacks finish.
                // An actor's memory must never be reclaimed while one such
                // subscriber still owns host/FFI retirement references.
                onNotificationDrained.run();
            } catch (RuntimeException | Error failure) {
                physicalRetirementFailure.compareAndSet(null, failure);
                throw failure;
            } finally {
                deadlineNotificationDrained.set(true);
                try {
                    releaseDeadlineSlotIfRetired();
                } finally {
                    if (terminalNotificationRetired.compareAndSet(false, true)) {
                        int remaining = pendingTerminalNotifications.decrementAndGet();
                        if (remaining < 0) {
                            physicalRetirementFailure.compareAndSet(null,
                                    new IllegalStateException(
                                            "scheduler terminal notification receipt underflow"));
                        }
                        notifyActorStopQuiescent();
                    }
                }
            }
        }

        private void releaseDeadlineSlotIfRetired() {
            // Both subscriber notification and physical guest quiescence must
            // have finished. Cancellation alone is not a memory-release event.
            if (deadlineSlotReserved.get() && deadlineNotificationDrained.get()
                    && deadlineQuiescenceRetired.get()
                    && deadlineSlotReleased.compareAndSet(false, true)) {
                WALL_DEADLINE_ADMISSIONS.release();
            }
        }

        private void releaseUnusedDeadlineSlot() {
            // Only for a failed admission before task publication to the
            // scheduler live set. No external Future could have been observed.
            if (deadlineSlotReserved.get()
                    && deadlineSlotReleased.compareAndSet(false, true)) {
                WALL_DEADLINE_ADMISSIONS.release();
            }
        }

        private void armWallDeadline(long delayNanos, Throwable failure) {
            ScheduledFuture<?> timer = WALL_DEADLINES.schedule(
                    () -> expireFromWallDeadline(failure),
                    delayNanos, TimeUnit.NANOSECONDS);
            if (!wallDeadline.compareAndSet(null, timer)) {
                timer.cancel(false);
                throw new IllegalStateException("task wall deadline already armed");
            }
            // A concurrent close may have retired this task while the timer
            // was being submitted. Never retain a stale queued deadline.
            if (phase.get() == TERMINAL) cancelWallDeadline();
        }

        private void cancelWallDeadline() {
            ScheduledFuture<?> timer = wallDeadline.getAndSet(null);
            if (timer != null) timer.cancel(false);
        }

        private void scheduleInitial() {
            final boolean admitted;
            synchronized (pendingResume) {
                if (phase.get() != NEW)
                    throw new IllegalStateException("scheduler task was already started");
                acceptedDispatches.incrementAndGet();
                admitted = phase.compareAndSet(NEW, QUEUED);
            }
            if (!admitted) {
                releaseAcceptedDispatch();
                throw new IllegalStateException("scheduler task was already started");
            }
            enqueueTurn();
        }

        /** An accepted queued wrapper is still a physical lease until it exits. */
        private void releaseAcceptedDispatch() {
            int remaining = acceptedDispatches.decrementAndGet();
            if (remaining < 0) {
                physicalRetirementFailure.compareAndSet(null,
                        new IllegalStateException("scheduler accepted dispatch underflow"));
                throw new IllegalStateException("scheduler accepted dispatch underflow");
            }
            retireWhenQuiescent();
            publishTerminalIfReady();
        }

        private void enqueueTurn() {
            // Each scheduled dispatch owns its own carrier-lease bit. A stale
            // or duplicate dispatch must never clear another running dispatch's
            // executing flag, watchdog identity or quota-retirement barrier.
            AtomicBoolean ownsExecution = new AtomicBoolean();
            AtomicBoolean reservationReleased = new AtomicBoolean();
            Runnable release = () -> {
                if (reservationReleased.compareAndSet(false, true)) {
                    releaseAcceptedDispatch();
                }
            };
            try {
                executeTurn(() -> {
                    // Remember this carrier so the next turn (a resumed
                    // continuation) prefers it. A hint never grants authority.
                    if (localityPool != null) preferredCarrier = localityPool.currentSlot();
                    try (var scope = dev.oreslang.interop.MixedInteropBridge.open(interopScope)) {
                        runTurn(ownsExecution);
                    }
                }, () -> {
                    try {
                        afterCarrierTurn(ownsExecution.get());
                    } finally {
                        // Preserve the actual-carrier locality hint above.
                        // Retire only after the executor has exited Truffle.
                        release.run();
                    }
                }, this::failTerminal, nextCarrierHint());
            } catch (RuntimeException | Error rejected) {
                release.run();
                failTerminal(rejected);
                throw rejected;
            }
        }

        /**
         * A continuation prefers the carrier that ran its previous turn. A new
         * task started from one of this pool's carriers prefers that carrier,
         * which keeps a parent and its child warm in one cache. Either way an
         * idle carrier takes the turn if it waits longer than the pool grace.
         * A cooperate yield has no preference: it must queue behind work that
         * is already runnable.
         */
        private int nextCarrierHint() {
            if (localityPool == null) return LocalityCarrierPool.NO_PREFERENCE;
            if (cooperateYield) {
                cooperateYield = false;
                return LocalityCarrierPool.NO_PREFERENCE;
            }
            int hint = preferredCarrier;
            return hint != LocalityCarrierPool.NO_PREFERENCE ? hint : localityPool.currentSlot();
        }

        private void runTurn(AtomicBoolean ownsExecution) {
            // Claim the physical guest execution lease BEFORE transitioning to
            // RUNNING. Otherwise cancellation can observe RUNNING with
            // executing=false, announce quiescence and release actor memory
            // while this carrier is about to begin task.resume().
            if (!executing.compareAndSet(false, true)) {
                // A stale/duplicate dispatch lost the physical lease. It
                // does not own the current turn and MUST NOT fail, retire or
                // publish any outcome for the legitimate running dispatch.
                // Its afterTurn callback also receives ownsExecution=false.
                return;
            }
            ownsExecution.set(true);
            if (!phase.compareAndSet(QUEUED, RUNNING)) return;

            ActorTurnWatchdog.Lease lease = ActorTurnWatchdog.enter(onWatchdogOverrun);
            watchdogLease = lease;
            final ThreadState state = state();
            ActorTurnWatchdog.Lease previousWatchdog = state.watchdogLease;
            state.watchdogLease = lease;
            ExecutionContext priorExecutionContext = state.executionContext;
            ActorSourceTaskFrame priorFrame = state.actorFrame;
            TaskRunner<?> priorRunner = state.runner;
            state.runner = this;
            state.executionContext = executionContext;
            state.actorFrame = actorFrame;
            // Only this physical turn may observe the task's active span. The
            // suspended owner retains the updated context after this turn exits.
            TraceContext previousTraceContext = TraceContext.install(traceContext);
            try {
                ConcurrencyTestProbe.checkpoint("task-turn");
                detachActiveAwaitRegistration();
                Resume resume = pendingResume.getAndSet(null);
                if (resume == null) {
                    failTerminal(new IllegalStateException(
                            "scheduler resumed a task without an await result"));
                    return;
                }

                // Cancellation of a cleanup-aware SourceTask MUST reenter its
                // saved lexical continuation rather than clearing it. Only
                // one resume is injected; later awaits belong to shielded
                // cleanup, and must be allowed to complete normally.
                java.util.concurrent.CancellationException requested =
                        completion.deferredCancellationCause();
                if (requested != null && !cleanupCancellationInjected.get()
                        && task instanceof CleanupAwareTask<?> && !(cleanupRunning() && !resume.initial())) {
                    if (resume.initial()) {
                        failTerminal(requested); // no guest frames to unwind
                        return;
                    }
                    cleanupCancellationInjected.set(true);
                    resume = Resume.completed(null, requested);
                }

                if (cleanupCancellationInjected.get()
                        && task instanceof CleanupAwareTask<?>
                        && cleanupDispatches.incrementAndGet()
                                > MAX_CLEANUP_DISPATCHES) {
                    cleanupIncomplete.set(true);
                    failTerminal(new CleanupIncompleteError(
                            "source cancellation cleanup exceeded dispatch budget"));
                    return;
                }

                if (actorFrame != null) {
                    try { actorFrame.beforeResume(); }
                    catch (RuntimeException failedAdmission) {
                        if (!resume.initial()) cleanupIncomplete.set(true);
                        failTerminal(failedAdmission);
                        return;
                    }
                }
                final Step<T> step;
                Boolean priorCleanup = state.cancellationCleanup;
                // A source defer may itself suspend repeatedly. Every one of
                // those resumes is still a cleanup-only Task turn.
                state.cancellationCleanup = cleanupCancellationInjected.get() ? Boolean.TRUE : null;
                try {
                    if (turnAuthorized != null) {
                        boolean allowed = false;
                        try {
                            allowed = turnAuthorized.getAsBoolean();
                        } finally {
                            // A failed authority lookup must also quarantine
                            // suspended frames, including cancellation cleanup.
                            if (!allowed && !resume.initial() && task instanceof CleanupAwareTask<?>) {
                                cleanupIncomplete.set(true);
                            }
                        }
                        if (!allowed) {
                            throw new SecurityException("tenant turn denied");
                        }
                    }
                    if (observeActorResumes && !resume.initial()) JavaPoolReceipt.actorResume();
                    step = Objects.requireNonNull(
                            task.resume(resume),
                            "OresScheduler task returned null Step");
                } catch (Throwable failure) {
                    if (TaskHandle.isAuthenticatedCheckpointCancellation(failure)
                            || failure instanceof TaskCancelled
                                && !(task instanceof CleanupAwareTask<?>)) {
                        // Only the winning checkpoint may change RUNNING to
                        // TERMINAL. A wall deadline or forced cancellation
                        // that already won keeps its existing terminal cause.
                        if (phase.compareAndSet(RUNNING, TERMINAL)) {
                            // A cleanup-aware Future is in deferred-cancellation
                            // mode: cancel() only records the request, so the
                            // publish step needs a recorded outcome or the
                            // Future never settles (observed as a lost wakeup).
                            if (task instanceof CleanupAwareTask<?>) {
                                terminalOutcome.compareAndSet(null, new TerminalFailure<>(failure));
                            }
                            checkpointCancellationPending.set(true);
                        }
                        // Never invoke arbitrary synchronous Future listeners
                        // while the guest turn/Truffle context is still bound.
                        // afterCarrierTurn() will publish cancellation.
                        return;
                    }
                    failTerminal(failure);
                    if (failure instanceof VirtualMachineError fatal) throw fatal;
                    if (failure instanceof ThreadDeath fatal) throw fatal;
                    if (failure instanceof LinkageError fatal) throw fatal;
                    return;
                } finally {
                    state.cancellationCleanup = priorCleanup;
                }

                if (step instanceof Done<?> done) {
                    @SuppressWarnings("unchecked")
                    T value = (T) done.value();
                    finish(value);
                    return;
                }

                // Every nonterminal scheduler step resumes on a fresh dispatch,
                // including ready futures and shielded cancellation cleanup.
                if (actorFrame != null && (step instanceof Await<?> || step instanceof Sleep<?>
                        || step instanceof StdioAdmission<?> || step instanceof Cooperate<?>)) {
                    try { actorFrame.suspend(); }
                    catch (RuntimeException failedSuspension) {
                        cleanupIncomplete.set(true);
                        failTerminal(failedSuspension);
                        return;
                    }
                }
                if (step instanceof Await<?> await) {
                    armAwait(await.future(), SuspensionReason.FUTURE_WAIT);
                    if (await.stop() != null) armStop(await.stop());
                    return;
                }

                if (step instanceof Sleep<?> sleep) {
                    armSleep(sleep);
                    return;
                }

                if (step instanceof StdioAdmission<?> output) {
                    armStdioAdmission(output);
                    return;
                }

                if (step instanceof Cooperate<?>) {
                    armCooperate();
                    return;
                }

                failTerminal(new IllegalStateException(
                        "unknown OresScheduler task step " + step.getClass().getName()));
            } finally {
                // A compiler-inserted span may have started or ended inside
                // task.resume(). Save that logical scope across suspension, then
                // clear the carrier before any unrelated task can reuse it.
                traceContext = TraceContext.current();
                TraceContext.install(previousTraceContext);
                state.watchdogLease = previousWatchdog;
                state.actorFrame = priorFrame;
                state.runner = priorRunner;
                state.executionContext = priorExecutionContext;
            }
        }

        /**
         * Runs only after the scheduler binding has been removed and the
         * carrier has completely unwound the logical guest turn. Publishing a
         * task Future earlier can let a host close its Polyglot Context while
         * this carrier is still executing guest continuation code.
         */
        private void afterCarrierTurn(boolean ownsExecution) {
            if (!ownsExecution) {
                // This carrier never owned the physical lease; another
                // dispatch may still be inside guest code. Never clear it.
                retireWhenQuiescent();
                return;
            }
            ActorTurnWatchdog.Lease lease = watchdogLease;
            watchdogLease = null;
            if (lease != null) lease.close();
            synchronized (pendingResume) {
                // Classify relative to scheduler payload publication, not the
                // producer Future's earlier settlement CAS. Revoked epochs
                // have no observation; neither counter is a duration receipt.
                if (activeWaitEpoch != 0 && phase.get() == WAITING
                        && (!(task instanceof CleanupAwareTask<?>)
                            || !cancellationDue())) {
                    if (pendingResume.get() == null)
                        pendingAtLeaseRelease.incrementAndGet(activeWaitReason.id());
                    else publishedAtLeaseRelease.incrementAndGet(activeWaitReason.id());
                }
                executing.set(false);
            }
            if (task instanceof CleanupAwareTask<?> && cancellationDue()) {
                requestCleanupCancellation();
            }
            // After the guest turn has unwound, release its lifecycle
            // resources before notifying arbitrary Future subscribers.
            // Completion callbacks are synchronous and can block indefinitely;
            // they must not hold a retired actor quota or scheduler task live.
            try {
                retireWhenQuiescent();
            } finally {
                // runBound() and the guest turn have fully unwound. At this
                // point Future subscribers may run without observing a live
                // guest context. A competing wall deadline retains precedence
                // because only the RUNNING -> TERMINAL winner set this bit.
                if (checkpointCancellationPending.getAndSet(false)) {
                    completion.cancel(false);
                }
                publishTerminalIfReady();
                scheduleReadyResume();
            }
        }

        private void armCooperate() {
            cooperateYield = true;
            Resume resume = Resume.completed(null, null);
            if (!pendingResume.compareAndSet(null, resume)) {
                failTerminal(new IllegalStateException(
                        "cooperate attempted to publish more than one resume"));
                return;
            }
            if (!phase.compareAndSet(RUNNING, WAITING)) {
                pendingResume.compareAndSet(resume, null);
            } else {
                admittedCooperativeYields.incrementAndGet();
            }
            // afterCarrierTurn() owns requeueing so this dispatch fully
            // unwinds before the continuation becomes runnable again.
        }

        private void armSleep(Sleep<?> sleep) {
            OresFuture<Void> timer = null;
            try {
                // This is the same bounded, monotonic timer owner used by
                // Future/await. Arming happens while the scheduler still owns
                // the current logical execution; the clock never enters guest.
                timer = sleep.timers().sleepNanos(sleep.delayNanos());
                if (!activeOwnedProducer.compareAndSet(null, timer)) {
                    timer.cancel(false);
                    failTerminal(new IllegalStateException(
                            "previous execution-owned sleep was not retired"));
                    return;
                }
                // Cancellation/STOP may have beaten registration, including
                // before activeOwnedProducer was published. Fail closed; never
                // leave a timer alive after its execution lost admission.
                if (phase.get() != RUNNING) {
                    revokeOwnedProducer();
                    return;
                }
                armAwait(timer, SuspensionReason.TIMER_WAIT);
                if (phase.get() == TERMINAL) revokeOwnedProducer();
            } catch (RuntimeException | Error failure) {
                if (timer != null) timer.cancel(false);
                failTerminal(failure);
            }
        }

        private void armStdioAdmission(StdioAdmission<?> output) {
            OresFuture<Void> admission = null;
            try {
                // The trusted scheduler owns this operation. The guest
                // cannot obtain/cancel another execution's pending producer.
                if (phase.get() != RUNNING || cancellationDue()) {
                    phase.compareAndSet(RUNNING, WAITING);
                    return;
                }
                admission = output.descriptor().admitBuffered(output.text());
                if (!activeOwnedProducer.compareAndSet(null, admission)) {
                    admission.cancel(false);
                    failTerminal(new IllegalStateException("previous execution-owned producer was not retired"));
                    return;
                }
                if (phase.get() != RUNNING || cancellationDue()) {
                    revokeOwnedProducer();
                    // Let afterCarrierTurn inject cleanup cancellation through
                    // the saved continuation; establish a WAITING boundary.
                    phase.compareAndSet(RUNNING, WAITING);
                    return;
                }
                armAwait(admission, SuspensionReason.BACKPRESSURE);
                if (phase.get() == TERMINAL) revokeOwnedProducer();
            } catch (RuntimeException | Error failure) {
                if (admission != null) admission.cancel(false);
                failTerminal(failure);
            }
        }

        private void revokeOwnedProducer() {
            OresFuture<Void> owned = activeOwnedProducer.getAndSet(null);
            if (owned != null) owned.cancel(false);
        }

        private void armAwait(OresFuture<?> awaited, SuspensionReason reason) {
            // Awaiting the task's own completion creates an unresolvable
            // dependency (including Future.flatten() cycles). Reject before
            // publishing a waiter, rather than retaining the task forever.
            if (awaited == completion) {
                failTerminal(new IllegalStateException(
                        "scheduler task cannot await its own completion Future"));
                return;
            }
            final long epoch;
            synchronized (pendingResume) {
                if (lastWaitEpoch == Long.MAX_VALUE) epoch = 0;
                else if (!phase.compareAndSet(RUNNING, WAITING)) return;
                else {
                    epoch = ++lastWaitEpoch;
                    activeWaitEpoch = epoch;
                    activeWaitReason = reason;
                }
            }
            if (epoch == 0) {
                failTerminal(new IllegalStateException("wait epoch exhausted"));
                return;
            }

            try {
                // Settled futures need no dependency edge and cannot take
                // part in a *pending* cycle. Skip the VM-wide graph lock;
                // payload and release still use the per-task publication gate.
                Object alreadyTerminal = awaited.runtimeTerminalStateOrNull();
                if (alreadyTerminal != null) {
                    readyWaitFastPaths.incrementAndGet(reason.id());
                    deliverAwaitCompletion(epoch,
                            OresFuture.runtimeTerminalValue(alreadyTerminal),
                            OresFuture.runtimeTerminalFailure(alreadyTerminal));
                    return;
                }
                // Register before callback publication. Detect A -> B -> ... -> A
                // under one lock, including cycles crossing scheduler instances.
                // No user code executes while the graph lock is held.
                final boolean registered;
                synchronized (pendingResume) {
                    if (activeWaitEpoch != epoch || phase.get() != WAITING) return;
                    registered = registerAwaitDependency(this, awaited);
                }
                if (!registered) {
                    // The producer may have settled while another task
                    // published a dependency. Prefer the terminal outcome
                    // over a now-obsolete await graph.
                    Object terminal = awaited.runtimeTerminalStateOrNull();
                    if (terminal != null) {
                        readyWaitFastPaths.incrementAndGet(reason.id());
                        deliverAwaitCompletion(epoch,
                                OresFuture.runtimeTerminalValue(terminal),
                                OresFuture.runtimeTerminalFailure(terminal));
                        return;
                    }
                    ConcurrencyTestProbe.deadlock("future-cycle");
                    failTerminal(new IllegalStateException(
                            "cyclic Future await dependency detected"));
                    return;
                }
                // Cancellation might have revoked this task before the graph
                // edge was installed. Recheck admission before fast-path
                // observation so terminal results cannot strand an edge.
                if (phase.get() != WAITING) {
                    removeAwaitDependency(this);
                    return;
                }
                // Hot path: terminal Futures are immutable. Observe their
                // already-published terminal state directly and enqueue the
                // continuation for a fresh dispatch without allocating a
                // waiter, queue node, registration, or capturing callback.
                //
                // This deliberately does NOT resume inline. executing is still
                // true until afterCarrierTurn(), so deliverAwaitCompletion()
                // can only make the task ready; the scheduler re-enters it
                // through a later dispatch after the current stack unwinds.
                Object terminal = awaited.runtimeTerminalStateOrNull();
                if (terminal != null) {
                    readyWaitFastPaths.incrementAndGet(reason.id());
                    deliverAwaitCompletion(epoch,
                            OresFuture.runtimeTerminalValue(terminal),
                            OresFuture.runtimeTerminalFailure(terminal));
                    return;
                }

                // Pending path: TaskRunner itself is the reusable callback
                // target, avoiding a new captured lambda for every await. The
                // detachable registration remains per suspension so scheduler
                // close/task cancellation can sever retention safely.
                pendingWaitAttempts.incrementAndGet(reason.id());
                OresFuture.RuntimeWaiterRegistration<?> registration =
                        awaited.whenCompleteRuntimeCancellable(epoch, this);

                OresFuture.RuntimeWaiterRegistration<?> previous = null;
                boolean installed = false;
                synchronized (pendingResume) {
                    // The callback may already have delivered synchronously,
                    // or cancellation may have revoked this epoch during
                    // registration. Do not install a stale producer waiter.
                    if (activeWaitEpoch == epoch && phase.get() == WAITING
                            && pendingResume.get() == null) {
                        previous = activeAwaitRegistration.getAndSet(registration);
                        installed = true;
                    }
                }
                if (previous != null) previous.detach();
                if (!installed) registration.detach();
            } catch (RuntimeException | Error registrationFailure) {
                failTerminal(registrationFailure);
            }
        }

        /**
         * Publishes the wake-up before it reads the request. A request made
         * before this point is seen here, and a later one finds the wake-up.
         * The epoch keeps an old wake-up from ending a later wait.
         */
        private void armStop(WaitStop stop) {
            final long epoch;
            synchronized (pendingResume) {
                if (phase.get() != WAITING) return;
                epoch = activeWaitEpoch;
            }
            stop.wake = () -> deliverAwaitCompletion(epoch, null, STOPPED_WAIT);
            if (stop.requested.getAsBoolean()) stop.signal();
        }

        @Override
        public void accept(long epoch, Object value, Throwable failure) {
            deliverAwaitCompletion(epoch, value, failure);
        }

        private void deliverAwaitCompletion(long epoch, Object value, Throwable failure) {
            // Throwable.getCause() can be overridden by host code. Normalize
            // before acquiring the publication gate, then authenticate the epoch
            // inside it. No user-controlled exception traversal under the gate.
            Throwable normalized = failure == null ? null : OresFuture.unwrap(failure);
            boolean duplicate;
            synchronized (pendingResume) {
                if (epoch != activeWaitEpoch || phase.get() != WAITING
                        || (task instanceof CleanupAwareTask<?> && cancellationDue())) return;
                Resume resume = Resume.completed(value, normalized);
                duplicate = !pendingResume.compareAndSet(null, resume);
                // No newer epoch can install a graph edge while this gate is held.
                if (!duplicate) removeAwaitDependency(this);
            }
            // No arbitrary Future callbacks, failure handling or dispatch under the gate.
            // Reject repeated payload publication without failing a newer epoch.
            if (duplicate) return;
            scheduleReadyResume(epoch);
        }

        private void scheduleReadyResume() {
            scheduleReadyResume(0);
        }

        /** An epoch-bound producer must not claim a later wait's dispatch. */
        private void scheduleReadyResume(long epoch) {
            final boolean admitted;
            synchronized (pendingResume) {
                if ((epoch != 0 && epoch != activeWaitEpoch)
                        || cleanupResumePreparing || executing.get() || pendingResume.get() == null
                        || phase.get() != WAITING) return;
                // Preserve the existing reservation-before-claim retirement fence.
                acceptedDispatches.incrementAndGet();
                admitted = phase.compareAndSet(WAITING, QUEUED);
            }
            if (!admitted) {
                releaseAcceptedDispatch();
                return;
            }
            try {
                enqueueTurn();
            } catch (RejectedExecutionException rejected) {
                // enqueueTurn already failed the task and released admission.
            }
        }

        private void detachActiveAwaitRegistration() {
            final OresFuture.RuntimeWaiterRegistration<?> registration;
            final OresFuture<Void> producer;
            synchronized (pendingResume) {
                activeWaitEpoch = 0;
                activeWaitReason = null;
                removeAwaitDependency(this);
                if (activeAwaitRegistration.get() == null
                        && activeOwnedProducer.get() == null) return;
                // Reserve before making the captured authority invisible to a
                // competing close/deadline/terminal transition. A cleared
                // slot does not mean the external revoker has returned.
                acceptedDispatches.incrementAndGet();
                registration = activeAwaitRegistration.getAndSet(null);
                producer = activeOwnedProducer.getAndSet(null);
            }
            try {
                if (registration != null) registration.detach();
                // Only dedicated execution-owned operations can be revoked.
                // Shared caller-supplied Futures are never cancelled here.
                if (producer != null) producer.cancel(false);
            } finally {
                releaseAcceptedDispatch();
            }
        }

        private void finish(T value) {
            detachActiveAwaitRegistration();
            if (!phase.compareAndSet(RUNNING, TERMINAL)) {
                return;
            }
            terminalOutcome.set(new TerminalSuccess<>(value));
            // afterCarrierTurn() publishes only after the carrier has fully
            // unwound runBound(...).
        }

        /**
         * The shared timer arbitrates terminal authority only. Neither a
         * producer revoker nor retirement/notification may run on its workers.
         */
        private void expireFromWallDeadline(Throwable failure) {
            Objects.requireNonNull(failure, "failure");
            boolean won = false;
            synchronized (pendingResume) {
                if (phase.get() == TERMINAL) return;
                // Reserve before arbitration, under the same short gate as
                // physical retirement. A losing timer cannot resurrect debt
                // after retirement has already claimed the task.
                acceptedDispatches.incrementAndGet();
                int observed;
                do {
                    observed = phase.get();
                    if (observed == TERMINAL) break;
                    won = phase.compareAndSet(observed, TERMINAL);
                } while (!won);
                if (won) {
                    Resume queued = pendingResume.get();
                    // A wall timer cannot execute a source defer/finally. A
                    // running, suspended or resumed task may still own lexical
                    // resources even if cancellation has never been injected.
                    // Only the winning terminal transition may classify this
                    // deadline, under the same gate that admits retirement.
                    boolean lexicalFramesPossible = observed == RUNNING || observed == WAITING
                            || (observed == QUEUED && (queued == null || !queued.initial()));
                    if (task instanceof CleanupAwareTask<?> && lexicalFramesPossible) {
                        cleanupIncomplete.set(true);
                        failure = new CleanupIncompleteError(
                                "deadline terminated live source continuation; quarantine loans",
                                failure);
                    }
                }
            }
            if (won) {
                pendingResume.set(null);
                terminalOutcome.compareAndSet(null, new TerminalFailure<>(failure));
            }
            final boolean expired = won;
            try {
                // Even a losing reservation may be the final physical receipt.
                // Its release can run arbitrary host retirement/notification.
                Thread.ofVirtual().name("ores-source-wall-expiry-finalize")
                        .start(() -> {
                            try {
                                if (expired) detachActiveAwaitRegistration();
                            } finally {
                                releaseAcceptedDispatch();
                            }
                        });
            } catch (RuntimeException | Error launchFailure) {
                // Cannot safely issue a receipt for work we never dispatched.
                physicalRetirementFailure.compareAndSet(null, launchFailure);
                throw launchFailure;
            }
        }

        private void failTerminal(Throwable failure) {
            Objects.requireNonNull(failure, "failure");
            if (task instanceof CleanupAwareTask<?>
                    && (failure instanceof CleanupIncompleteError
                        || failure instanceof ActorRuntime.UntrustedActorQuotaExceededException
                        // An untrappable panic while unwinding may leave a
                        // later defer/guard/FFI loan unexecuted. Preserve the
                        // original panic identity, but quarantine its owner.
                        || (cleanupCancellationInjected.get()
                            && failure instanceof Error)
                        || (completion.deferredCancellationCause() != null
                            && failure instanceof RejectedExecutionException))) {
                // Quota rejection can occur BEFORE a cancellation resume even
                // reaches SourceTask. Treat it as incomplete lexical cleanup
                // and never issue a false heap/guard retirement receipt.
                cleanupIncomplete.set(true);
                if (!(failure instanceof CleanupIncompleteError)
                        && !(cleanupCancellationInjected.get()
                            && failure instanceof Error)) {
                    failure = new CleanupIncompleteError(
                            "source cleanup denied or quota exhausted; quarantine loans",
                            failure);
                }
            }
            detachActiveAwaitRegistration();
            int observed;
            do {
                observed = phase.get();
                if (observed == TERMINAL) return;
            } while (!phase.compareAndSet(observed, TERMINAL));

            terminalOutcome.compareAndSet(null, new TerminalFailure<>(failure));
            if (!executing.get()) {
                try {
                    retireWhenQuiescent();
                } finally {
                    publishTerminalIfReady();
                }
            }
        }

        /**
         * The Task has stopped executing but its cleanup did not finish.
         * Hold it in quarantine: never reclaimed, still reported by
         * hasIncompleteCleanup(), but no longer blocking physical quiescence.
         */
        private void quarantineIfStopped() {
            // Quarantine denies reclamation but is not a physical dispatch
            // receipt. A queued wrapper or captured revoker can still own
            // host resources, and a retirement callback can still be active.
            synchronized (pendingResume) {
                if (!cleanupIncomplete.get() || phase.get() != TERMINAL
                        || executing.get() || acceptedDispatches.get() != 0
                        || quiescenceState.get() == 1) return;
                if (!quarantined.add(this)) return;
            }
            Throwable reason = quiescenceFailure.get();
            physicalRetirementFailure.compareAndSet(null, reason != null
                    ? reason : new CleanupIncompleteError(
                            "task cleanup incomplete; quarantined"));
            tasks.remove(this);
            cancelWallDeadline();
            notifyActorStopQuiescent();
        }

        private void retireWhenQuiescent() {
            // Never run physical retirement while a source defer/finally/FFI
            // obligation remains incomplete, or while a guest carrier runs.
            final boolean quarantine;
            synchronized (pendingResume) {
                quarantine = cleanupIncomplete.get();
                if (!quarantine && (phase.get() != TERMINAL
                        || executing.get() || acceptedDispatches.get() != 0
                        || !quiescenceState.compareAndSet(0, 1))) return;
            }
            if (quarantine) {
                quarantineIfStopped();
                return;
            }
            // Also retire a producer published concurrently with terminal phase
            // arbitration, after the last physical turn has fully unwound.
            detachActiveAwaitRegistration();
            cancelWallDeadline();
            try {
                // Keep the Task registered until the callback has actually
                // finished: it may revoke actor-owned loans and can fail.
                if (cleanupIncomplete.get()) return;
                onQuiescent.run();
                if (!cleanupIncomplete.get()) {
                    if (actorFrame != null) actorFrame.retireAfterQuiescence();
                    tasks.remove(this);
                }
            } catch (Throwable retirementFailure) {
                // Do not publish a preceding successful guest result when
                // physical owner/FFI loan retirement failed. The callback is
                // at-most-once; the Task moves to quarantine below.
                quiescenceFailure.compareAndSet(null, retirementFailure);
                cleanupIncomplete.set(true);
                if (retirementFailure instanceof VirtualMachineError fatal) throw fatal;
                if (retirementFailure instanceof ThreadDeath fatal) throw fatal;
                if (retirementFailure instanceof LinkageError fatal) throw fatal;
            } finally {
                deadlineQuiescenceRetired.set(true);
                releaseDeadlineSlotIfRetired();
                quiescenceState.set(cleanupIncomplete.get() ? 3 : 2);
                quarantineIfStopped();
                // A cancelled Future may have been published before this last dispatch
                // let go. An actor that is ending then still waits for this task.
                notifyActorStopQuiescent();
            }
        }

        private void publishTerminalIfReady() {
            if (phase.get() != TERMINAL || completion.isDone()) return;
            // Scheduler.close() can invoke publication from an external thread
            // while a cleanup Task still executes on its owning carrier. The
            // TERMINAL phase is merely logical arbitration, never proof that
            // the physical guest turn has left the actor/Truffle boundary.
            if (executing.get()) return;
            // State 1 denotes an in-flight physical release callback.
            // Scheduler.close() may race it but cannot issue a terminal Future.
            int retirement = quiescenceState.get();
            if (retirement == 1) return;
            if (!cleanupIncomplete.get()
                    && (retirement != 2 || !deadlineQuiescenceRetired.get()))
                return;
            TerminalOutcome<T> outcome = terminalOutcome.get();
            // Terminal phase CAS can precede the outcome write. Never
            // synthesize a clean cancellation receipt without an outcome.
            if (outcome == null) return;
            java.util.concurrent.CancellationException pendingCancellation =
                    completion.deferredCancellationCause();
            if (cleanupIncomplete.get() && task instanceof CleanupAwareTask<?>) {
                // A terminal outcome can race denied cleanup dispatch or a
                // fatal defer. Neither a winning Done nor logical Cancelled
                // proves physical release after quarantine has been latched.
                Throwable retirementFailure = quiescenceFailure.get();
                Throwable incomplete = outcome instanceof TerminalFailure<?> failed
                        ? failed.failure() : retirementFailure != null
                            ? retirementFailure : new CleanupIncompleteError(
                                "physical source cleanup incomplete; quarantine actor loans");
                if (!(incomplete instanceof Error)) {
                    incomplete = new CleanupIncompleteError(
                            "physical source cleanup incomplete; quarantine actor loans",
                            incomplete);
                }
                if (pendingCancellation != null) {
                    completion.failDeferredCleanupFromRuntime(incomplete);
                } else {
                    completion.failFromRuntime(incomplete);
                }
                return;
            }
            Throwable retirementFailure = quiescenceFailure.get();
            if (retirementFailure != null) {
                // Ordinary Tasks also require the physical onQuiescent lease
                // before their result is observable. Preserve the callback
                // failure identity rather than converting it into success.
                completion.failFromRuntime(retirementFailure);
                return;
            }
            if (pendingCancellation != null
                    && task instanceof CleanupAwareTask<?>
                    && !(outcome instanceof TerminalFailure<?> failure
                            && dominatesSourceCleanupCancellation(failure.failure()))) {
                completion.completeDeferredCancellationFromRuntime();
            } else if (outcome instanceof TerminalSuccess<?> success) {
                @SuppressWarnings("unchecked")
                T value = (T) success.value();
                completion.completeFromRuntime(value);
            } else if (outcome instanceof TerminalFailure<?> failure) {
                if (pendingCancellation != null && task instanceof CleanupAwareTask<?>) {
                    // Fatal cleanup error or unavailable cleanup carrier:
                    // cancellation cannot serve as a successful release proof.
                    completion.failDeferredCleanupFromRuntime(failure.failure());
                } else {
                    completion.failFromRuntime(failure.failure());
                }
            }
        }

        private void failBeforeStart(Throwable failure) {
            failTerminal(failure);
        }

        private boolean cleanupRunning() {
            return !runningCleanupsEnd && task instanceof CleanupAwareTask<?> source && source.cleanupRunning();
        }

        /** Was it asked to cancel, and may its code be told now? */
        private boolean cancellationDue() {
            return completion.deferredCancellationCause() != null
                    && !cleanupCancellationInjected.get() && !cleanupRunning();
        }

        private boolean dominatesSourceCleanupCancellation(Throwable failure) {
            // Fatal panic/host failure in a cleanup frame must not be hidden
            // behind cancellation. The source compiler's typed effect system
            // will strengthen this staging classifier.
            Throwable cause = OresFuture.unwrap(failure);
            return cause instanceof Error
                    || cause instanceof UntrappableTaskFailure;
        }

        private void requestCleanupCancellation() {
            java.util.concurrent.CancellationException cause =
                    completion.deferredCancellationCause();
            if (cause == null) return;
            final OresFuture.RuntimeWaiterRegistration<?> registration;
            final OresFuture<Void> producer;
            boolean reserved = false;
            boolean prepare = false;
            synchronized (pendingResume) {
                if (!cancellationDue() || cleanupResumePreparing || cleanupResumePrepared) return;
                // A queued turn already owns a reservation and will revoke its
                // old registration before selecting the authenticated cleanup
                // payload. A RUNNING turn must finish; afterCarrierTurn retries.
                // Do not detach from either: it may already be starting a
                // shielded cleanup await on a newer epoch.
                int current = phase.get();
                if (current != WAITING) {
                    if (current != NEW) return;
                    registration = null;
                    producer = null;
                } else {
                    // Reserve BEFORE the second phase observation, like normal
                    // dispatch admission. A competing terminal transition must
                    // not retire the actor while an external revoker runs.
                    acceptedDispatches.incrementAndGet();
                    reserved = true;
                    if (phase.get() == WAITING) {
                        cleanupResumePreparing = true;
                        prepare = true;
                        activeWaitEpoch = 0;
                        activeWaitReason = null;
                        removeAwaitDependency(this);
                        registration = activeAwaitRegistration.getAndSet(null);
                        producer = activeOwnedProducer.getAndSet(null);
                        pendingResume.set(null);
                    } else {
                        registration = null;
                        producer = null;
                    }
                }
            }
            if (!reserved) {
                // No guest frames exist before initial admission.
                failTerminal(cause);
                return;
            }
            if (!prepare) {
                releaseAcceptedDispatch();
                return;
            }
            boolean publish = false;
            try {
                // Revoke only the captured generation's resources. Neither
                // user hooks nor producer cancellation may run under the gate.
                if (registration != null) registration.detach();
                if (producer != null) producer.cancel(false);
                synchronized (pendingResume) {
                    if (phase.get() == WAITING && !cleanupCancellationInjected.get()) {
                        pendingResume.set(Resume.completed(null, cause));
                        cleanupResumePrepared = true;
                        publish = true;
                    }
                }
            } catch (RuntimeException | Error failure) {
                failTerminal(failure);
                throw failure;
            } finally {
                synchronized (pendingResume) {
                    cleanupResumePreparing = false;
                }
                releaseAcceptedDispatch();
            }
            if (publish) scheduleReadyResume();
        }

        private void cancelFromFuture() {
            if (task instanceof CleanupAwareTask<?>) {
                requestCleanupCancellation();
                // A deferred cancellation can win Future admission after a
                // terminal publisher sampled the cancellation cause, but before
                // its ordinary settlement CAS. The latter then fails closed.
                // Retry publication from the cancellation side as well; the
                // normal physical retirement and terminal-outcome gates still
                // apply, and the Future CAS admits only one settlement.
                publishTerminalIfReady();
                return;
            }
            detachActiveAwaitRegistration();
            int observed;
            do {
                observed = phase.get();
                if (observed == TERMINAL) return;
            } while (!phase.compareAndSet(observed, TERMINAL));
            pendingResume.set(null);
            retireWhenQuiescent();
        }

        private void revokeFromSchedulerClose() {
            // Scheduler CLOSE is not a runnable cleanup lane. A queued or
            // suspended guest cleanup cannot truthfully be reported as done.
            // Fail closed; retire physical resources only once a running
            // carrier has actually exited. Do NOT publish fake cancellation
            // while lexical guards may still remain.
            if (task instanceof CleanupAwareTask<?>) {
                if (phase.get() == TERMINAL) return;
                completion.cancel(false);
                // Cancellation BEFORE initial guest execution has no lexical
                // frames; failTerminal() inside requestCleanupCancellation
                // already handled that case without a quarantine.
                if (phase.get() != TERMINAL) {
                    cleanupIncomplete.set(true);
                    failTerminal(new CleanupIncompleteError(
                            "scheduler closed before source Task unwind completed"));
                }
            } else {
                cancelFromFuture();
            }
        }

        private void publishCancelledFromSchedulerClose() {
            if (task instanceof CleanupAwareTask<?>) {
                publishTerminalIfReady();
                return;
            }
            // Ordinary tasks may publish immediate cancellation after their
            // await revokers have been detached.
            completion.cancel(false);
        }
    }

    private sealed interface TerminalOutcome<T>
            permits TerminalSuccess, TerminalFailure { }

    private record TerminalSuccess<T>(T value) implements TerminalOutcome<T> { }

    private record TerminalFailure<T>(Throwable failure)
            implements TerminalOutcome<T> {
        private TerminalFailure {
            Objects.requireNonNull(failure, "failure");
        }
    }
}
