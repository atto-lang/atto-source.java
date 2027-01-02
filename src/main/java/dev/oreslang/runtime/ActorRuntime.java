package dev.oreslang.runtime;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Host-side actor substrate used by the first interpreter.
 *
 * Oreslang follows the core Akka-style execution invariant: actors are
 * multiplexed over dispatcher threads, but one actor processes its mailbox
 * serially. Carrier-thread identity is never actor identity.
 *
 * PRIVATE and SHARED actors are deliberately bulkheaded onto different
 * dispatchers. Private actors also receive a confined logical memory slice;
 * shared actors may coordinate through explicitly synchronized shared cells.
 */
public final class ActorRuntime implements AutoCloseable {
    private static final int MAX_MESSAGE_GRAPH_DEPTH = 256;
    private static final int MAX_MESSAGE_GRAPH_NODES = 100_000;
    private static final int MAX_ACTOR_GROUPS_PER_ACTOR = 64;
    private static final int MAX_ACTOR_GROUP_MEMBERSHIPS_PER_ACTOR = 64;
    private static final int MAX_EVENT_TOPICS_PER_GROUP = 1_024;
    private static final int MAX_SUPPRESSED_CLEANUP_FAILURES = 64;
    private static final long CLOSE_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /**
     * How long close() waits for carrier threads once every actor has ended, and
     * stop() for an actor that only needs a thread to end. Nothing holds them any
     * more, but on a busy machine the operating system may take longer than
     * {@link #CLOSE_WAIT_NANOS} to run them.
     */
    private static final long CARRIER_EXIT_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long MAILMAN_MAX_BATCH_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    private static final int INTERNAL_CONTINUATION_SLOTS = 1_024;
    private static final int REENTRANT_SOURCE_RECEIVES = 32;
    /** Bound suspended producer registrations so backpressure cannot become an unbounded waiter queue. */
    private static final int MAX_PENDING_ASYNC_SENDS = 256;
    /**
     * CONTROL always outranks ordinary work, but a bounded burst prevents an
     * endless child-failure storm from starving an otherwise healthy actor.
     * After this many handled notices, one runnable continuation/user message
     * is admitted before CONTROL regains priority.
     */
    private static final int MAX_SUPERVISOR_CONTROL_BURST = 64;
    /** A single UNTRUSTED actor cannot monopolize all global timed slots. */
    private static final int UNTRUSTED_TIMED_SOURCE_ADMISSION_SLOTS = 32;
    private static final long UNTRUSTED_FUEL_PER_MILLI = 256L;
    private static final long UNTRUSTED_MIN_FUEL = 256L;
    private static final ThreadMXBean THREAD_MX_BEAN = ManagementFactory.getThreadMXBean();
    private static final ThreadLocal<Boolean> ACTOR_CARRIER = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<ActorExecutionContext> CURRENT_ACTOR_EXECUTION = new ThreadLocal<>();
    /** Current actor-owned source task's logical quota, never a carrier's quota. */
    private static final ThreadLocal<UntrustedLogicalQuota> CURRENT_UNTRUSTED_QUOTA =
            new ThreadLocal<>();
    private static final ThreadLocal<ActorGroupMailmanExecution> CURRENT_ACTOR_GROUP_MAILMAN =
            new ThreadLocal<>();
    /**
     * Narrow internal escape hatch used only by ActorGroupContext.send().
     * A Mailman callback otherwise has no ambient ActorRuntime authority even
     * though it executes on a CONTROL carrier.
     */
    private static final ThreadLocal<Boolean> ACTOR_GROUP_MAILMAN_CONTEXT_SEND =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private record ActorGroupMailmanExecution(
            ActorRuntime runtime,
            ActorGroupId groupId) { }

    private record ActorExecutionContext(
            ActorRuntime runtime,
            ActorId actorId,
            long actorGeneration,
            ActorKind kind,
            IsolatePolicy policy,
            Object executionDomain,
            SharedCodeImageStore.CodeImage codeImage,
            String sourceActorType,
            /*
             * Pointer-free logical identity of this physical actor dispatch.
             * Its ACTOR allocation domain names the cell's heap/arena owner
             * and is fenced by the incarnation generation. Every incarnation
             * (spawn, STOP-then-respawn, hot reload) is a new cell with a new
             * ordinal and generation, so incarnations never share a domain.
             */
            ExecutionContext logical) {
        ActorExecutionContext withCodeImage(SharedCodeImageStore.CodeImage image) {
            return new ActorExecutionContext(runtime, actorId, actorGeneration, kind, policy,
                    executionDomain, image, sourceActorType, logical);
        }
    }

    /**
     * Executes the actor turn synchronously on the calling scheduler worker.
     * The callback must return before execute returns; off-thread submission
     * or post-return execution is forbidden. ActorRuntime checks the physical
     * execution owner at turn entry/exit and rejects violations.
     */
    @FunctionalInterface
    public interface TurnExecutor {
        void execute(Runnable turn);

        static TurnExecutor direct() {
            return Runnable::run;
        }
    }

    /**
     * Admission boundary for runtime CONTROL work such as ActorGroup Mailmen.
     *
     * Implementations must enqueue onto a VM-owned CONTROL scheduler/pool; they
     * must not create a scheduler or carrier pool per ActorGroup.
     */
    @FunctionalInterface
    public interface ControlDispatcher {
        OresFuture<Void> execute(Runnable turn);

        static ControlDispatcher unavailable() {
            return turn -> {
                throw new RejectedExecutionException(
                        "ActorGroup Mailman CONTROL dispatcher is not configured");
            };
        }
    }

    /**
     * A dispatcher may keep only a weak reference to the Future it returned, as
     * {@link OresFuture#fromCallback} does, and the runtime's callers only add a
     * callback to it. Unless someone holds the Future, a garbage collection before
     * it settles loses that callback, and the caller waits for good.
     */
    private static ControlDispatcher holdingUntilSettled(ControlDispatcher dispatcher) {
        Set<OresFuture<Void>> unsettled = ConcurrentHashMap.newKeySet();
        return turn -> {
            OresFuture<Void> dispatch = dispatcher.execute(turn);
            if (dispatch == null || dispatch.isDone()) return dispatch;
            unsettled.add(dispatch);
            dispatch.whenCompleteRuntime((ignored, failure) -> unsettled.remove(dispatch));
            return dispatch;
        };
    }

    /**
     * Host-injected VM-owned executor for potentially blocking physical child
     * STOP work. Submission must be bounded, prompt, and must not run the task
     * inline or on the zero-thread CONTROL coordinator. Rejection throws.
     *
     * A successfully submitted task must eventually execute once; runtime
     * admission and physical retirement remain separately accounted for.
     * Standalone runtimes without this capability retain synchronous STOP.
     */
    @FunctionalInterface
    public interface PhysicalStopDispatcher {
        /**
         * The executor must call neverStarted exactly once for a task accepted
         * but later removed without ever starting (e.g. shutdownNow). This is
         * a FAILURE receipt, never physical successful retirement.
         *
         * Rejected admission throws synchronously. A started task reports its
         * physical completion through the stopTask's own finally block.
         */
        void execute(Runnable stopTask, Consumer<Throwable> neverStarted);
    }

    public static boolean isActorCarrierThread() {
        return Boolean.TRUE.equals(ACTOR_CARRIER.get());
    }

    public static boolean inActorExecution() {
        return CURRENT_ACTOR_EXECUTION.get() != null;
    }

    public static boolean inActorGroupMailmanExecution() {
        return CURRENT_ACTOR_GROUP_MAILMAN.get() != null;
    }

    public static IsolatePolicy currentActorPolicy() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.policy();
    }

    public static ActorRuntime currentActorRuntime() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.runtime();
    }

    public static ActorKind currentActorKind() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.kind();
    }

    public static Optional<ActorId> currentActorId() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? Optional.empty() : Optional.of(current.actorId());
    }

    /** Runtime-minted actor incarnation for transport/capability receipt checks. */
    public static OptionalLong currentActorGeneration() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? OptionalLong.empty() : OptionalLong.of(current.actorGeneration());
    }

    /**
     * Logical execution context of the current actor dispatch, or null when
     * the caller is not inside an actor mailbox turn.
     */
    public static ExecutionContext currentActorExecutionContext() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.logical();
    }

    /**
     * The innermost logical execution: the actor dispatch when inside an actor
     * turn (even when that turn runs on an OresScheduler carrier), otherwise
     * the OresScheduler task context, otherwise null.
     */
    public static ExecutionContext currentExecutionContext() {
        ExecutionContext actor = currentActorExecutionContext();
        return actor != null ? actor : OresScheduler.currentExecutionContext();
    }

    /** Trusted host/compiler bridge; does not mint authority outside a physical actor turn. */
    static ActorFrameArena currentActorFrameArena() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        if (current == null || current.kind() == ActorKind.UNTRUSTED) return null;
        ActorCell<?> cell = current.runtime().currentActor.get();
        if (cell == null || !cell.ref.id().equals(current.actorId())
                || cell.ref.generation() != current.actorGeneration()
                || cell.executionDomain != current.executionDomain()) return null;
        synchronized (cell.lifecycleLock) {
            if (cell.finalized || cell.forceKillFenced || cell.activeTurns != 1
                    || !cell.carrierActive || cell.carrierOwnerThread != Thread.currentThread()
                    || !cell.scheduled.get()) return null;
            // Cleanup may access an existing arena after STOP; never create a new one.
            if (cell.frameArena == null && !cell.stopped.get() && !current.runtime().closed.get()) {
                cell.frameArena = new ActorFrameArena(current.logical().allocationDomain(),
                        ActorFrameArena.DEFAULT_MAX_FRAMES, ActorFrameArena.DEFAULT_MAX_BYTES,
                        // Suspended frames live in the private heap, which charges the actor.
                        new ActorNativeFrameStorage(() -> cell.heap),
                        INTERNAL_CONTINUATION_SLOTS + 1);
            }
            return cell.frameArena;
        }
    }
    /**
     * Authenticated actor incarnation of the currently executing mailbox
     * turn. In contrast to a caller-provided ActorAddress or ActorId, this
     * is resolved from the actual actor cell installed on this carrier.
     */
    public static Optional<ActorAddress> currentActorAddress() {
        ActorExecutionContext execution = CURRENT_ACTOR_EXECUTION.get();
        if (execution == null) return Optional.empty();
        ActorCell<?> cell = execution.runtime().currentActor.get();
        if (cell == null || !cell.ref.id().equals(execution.actorId())
                || cell.kind != execution.kind() || cell.stopped.get()) {
            return Optional.empty();
        }
        return Optional.of(cell.ref.address());
    }

    /** Compiler bridge for synchronous, statically typed int/bool function arguments. */
    public static <T> T withScalarCallArguments(List<?> arguments, Function<List<?>, T> body) {
        if (arguments.isEmpty() || arguments.size() > GuestScalarFrameCodec.MAX_SCALAR_ARGUMENTS
                || arguments.stream().anyMatch(value -> !(value instanceof Long || value instanceof Boolean))) {
            return body.apply(arguments);
        }
        ActorFrameArena arena = currentActorFrameArena();
        if (arena == null) return body.apply(arguments);

        ActorSourceTaskFrame task = OresScheduler.currentActorSourceTaskFrame();
        if (task != null) {
            // Synchronous evaluator calls borrow the current SourceTask's activation chain.
            // Zero denotes this evaluator entry; machine dispatch uses its own code IDs.
            ActorCallContinuation chain = task.callContinuation();
            chain.pushFrame(0, 0, arguments.size(), 0);
            try {
                for (int i = 0; i < arguments.size(); i++) chain.writeLocal(i, arguments.get(i));
                List<Object> decoded = new ArrayList<>(arguments.size());
                for (int i = 0; i < arguments.size(); i++) decoded.add(chain.readLocal(i));
                return body.apply(decoded);
            } finally {
                chain.popFrame();
            }
        }

        byte[] encoded = GuestScalarFrameCodec.encode(arguments);
        ExecutionContext execution = arena.newSynchronousExecution();
        try {
            // The legacy evaluator has a bounded 16-byte activation header.
            byte[] image = ByteBuffer.allocate(16 + encoded.length)
                    .putInt(0x41524731).putInt(encoded.length).putLong(execution.id().execution())
                    .put(encoded).array();
            ActorFrameArena.FrameRef frame = arena.pushInitialized(execution, image.length, image);
            return body.apply(GuestScalarFrameCodec.decode(arena.read(execution, frame, 16, encoded.length)));
        } finally {
            arena.cancel(execution);
        }
    }

    public static Object currentExecutionDomain() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? Thread.currentThread() : current.executionDomain();
    }

    /**
     * Opaque identity for the currently executing physical actor dispatch.
     * Distinct simultaneous carriers in one actor domain MUST have distinct
     * segment identities. Unlike {@link #currentExecutionDomain()}, this is
     * never an actor-wide ownership key. Host callers use their Thread.
     *
     * <p>Use identity comparison, not equals(): ActorExecutionContext is a
     * record whose value equality is intentionally not a lease identity.</p>
     */
    static Object currentMutexExecutionSegment() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? Thread.currentThread() : current;
    }

    /**
     * Stable actor execution domain for actor-local runtime services, or null
     * when the caller is not currently inside an actor mailbox turn.
     */
    public static Object currentActorExecutionDomain() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.executionDomain();
    }

    /**
     * VM-internal source-code identity for a physically admitted actor turn.
     * Only the runtime's installed execution frame can supply this image:
     * callers cannot choose a different actor declaration or a lookalike AST.
     */
    static SharedCodeImageStore.CodeImage currentActorCodeImage() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.codeImage();
    }

    /** The private heap of the actor whose turn this thread is running, or null outside a turn. */
    static ActorNativeArena currentActorHeap() {
        ActorRuntime runtime = currentActorRuntime();
        ActorCell<?> cell = runtime == null ? null : runtime.currentActor.get();
        return cell == null ? null : cell.heap;
    }

    /** Compiler-only actor declaration name admitted for this source turn. */
    static String currentSourceActorType() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        return current == null ? null : current.sourceActorType();
    }

    /**
     * Non-guest-transferable, runtime-minted actor-incarnation witness for WAL
     * admission. It does NOT grant a tenant, a file path or a physical FD.
     * This package-private type is never a bearer token accepted from DATA.
     */
    static final class StorageActorProof {
        private final ActorRuntime runtime;
        private final ActorRef<?> actor;
        private final Object executionDomain;
        private final long storageActorOrdinal;

        private StorageActorProof(ActorRuntime runtime, ActorRef<?> actor,
                                  Object executionDomain, long storageActorOrdinal) {
            this.runtime = runtime;
            this.actor = actor;
            this.executionDomain = executionDomain;
            if (storageActorOrdinal <= 0) throw new IllegalArgumentException("invalid actor storage slot");
            this.storageActorOrdinal = storageActorOrdinal;
        }

        ActorRuntime runtime() { return runtime; }
        ActorRef<?> actor() { return actor; }
        long storageActorOrdinal() { return storageActorOrdinal; }

        boolean actorStillAlive() {
            ActorCell<?> cell = runtime.actors.get(actor.id());
            if (cell == null || cell.ref != actor || runtime.closed.get()) return false;
            synchronized (cell.lifecycleLock) {
                return cell.ref == actor && !cell.stopped.get() && !cell.finalized
                        && !cell.forceKillFenced && !runtime.closed.get();
            }
        }

        /** Called ONLY on a re-entered physical actor turn, not an I/O worker. */
        boolean validOnCurrentTurn() {
            ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
            if (current == null || current.runtime() != runtime
                    || !current.actorId().equals(actor.id())
                    || current.kind() == ActorKind.UNTRUSTED
                    || current.executionDomain() != executionDomain) return false;
            ActorCell<?> cell = runtime.currentActor.get();
            if (cell == null || cell.ref != actor
                    || cell.executionDomain != executionDomain) return false;
            synchronized (cell.lifecycleLock) {
                return !cell.stopped.get() && !cell.finalized
                        && !cell.forceKillFenced && !runtime.closed.get()
                        && cell.activeTurns == 1 && cell.carrierActive
                        && cell.carrierOwnerThread == Thread.currentThread()
                        && cell.scheduled.get();
            }
        }
    }

    /**
     * Mint from the exact admitted ActorCell and its carrier-held single-writer
     * lease. A caller-selected ActorRef/UUID cannot substitute for this owner.
     */
    static StorageActorProof mintStorageActorProof() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        if (current == null || current.kind() == ActorKind.UNTRUSTED) {
            throw new SecurityException("WAL proof requires a trusted executing actor turn");
        }
        ActorCell<?> cell = current.runtime().currentActor.get();
        if (cell == null) throw new SecurityException("WAL proof missing physical ActorCell");
        StorageActorProof proof = new StorageActorProof(
                current.runtime(), cell.ref, cell.executionDomain, cell.storageActorOrdinal);
        if (!proof.validOnCurrentTurn()) {
            throw new SecurityException("WAL proof requires an admitted live physical actor turn");
        }
        return proof;
    }

    private ExecutionContext mintActorExecutionContext(long storageActorOrdinal, long generation) {
        long execution = ExecutionContext.nextPositive(
                nextActorExecution, "actor execution");
        // Owner 0 is the actor's root allocation owner inside its domain.
        // parentExecution/continuation stay 0 until compiler-lowered
        // continuation storage is allocated in the actor's arena.
        return ExecutionContext.actor(executionRuntimeDomain, execution,
                storageActorOrdinal, 0L, generation, 0L, 0L);
    }

    public enum ActorKind { PRIVATE, SHARED, UNTRUSTED }

    /**
     * Semantic allocation domains used by compiler/runtime lowering.
     *
     * <p>These are logical ownership/allocation identities, never carrier-thread
     * identities. Backends may map them to JVM accounting domains, native
     * arenas, or hard isolates without changing source semantics.</p>
     */
    public enum AllocationDomainKind {
        ROOT,
        ACTOR_LOCAL,
        ACTOR_PRIVATE,
        UNTRUSTED_ISOLATE,
        RUNTIME_SHARED
    }

    /**
     * Opaque logical allocation-domain identity.
     *
     * <p>Actor-owned domains are keyed by ActorId so carrier migration does not
     * change ownership. ROOT and RUNTIME_SHARED belong to the ActorRuntime as a
     * whole and therefore have no actor id.</p>
     */
    public static final class AllocationDomain {
        private final UUID runtimeId;
        private final AllocationDomainKind kind;
        private final ActorId actorId;

        private AllocationDomain(
                UUID runtimeId,
                AllocationDomainKind kind,
                ActorId actorId) {
            this.runtimeId = Objects.requireNonNull(runtimeId, "runtimeId");
            this.kind = Objects.requireNonNull(kind, "kind");
            boolean actorOwned = switch (kind) {
                case ACTOR_LOCAL, ACTOR_PRIVATE, UNTRUSTED_ISOLATE -> true;
                case ROOT, RUNTIME_SHARED -> false;
            };
            if (actorOwned && actorId == null) {
                throw new IllegalArgumentException(
                        kind + " allocation domain requires an ActorId");
            }
            if (!actorOwned && actorId != null) {
                throw new IllegalArgumentException(
                        kind + " allocation domain cannot carry an ActorId");
            }
            this.actorId = actorId;
        }

        public UUID runtimeId() { return runtimeId; }
        public AllocationDomainKind kind() { return kind; }
        public ActorId actorId() { return actorId; }

        public boolean actorOwned() {
            return actorId != null;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof AllocationDomain domain)) return false;
            return runtimeId.equals(domain.runtimeId)
                    && kind == domain.kind
                    && Objects.equals(actorId, domain.actorId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(runtimeId, kind, actorId);
        }

        @Override
        public String toString() {
            return actorId == null
                    ? "AllocationDomain[" + kind + ", runtime=" + runtimeId + "]"
                    : "AllocationDomain[" + kind + ", runtime=" + runtimeId
                            + ", actor=" + actorId + "]";
        }
    }

    /**
     * Requested physical heap placement is a requirement, not an assertion of
     * physical isolation. VM_ISOLATE needs a verified external Graal supervisor.
     */
    public enum ActorHeapPlacement { ACTOR_ARENA, VM_ISOLATE, PROCESS_ISOLATE }

    public static ActorHeapPlacement defaultHeapPlacement(ActorKind kind) {
        return Objects.requireNonNull(kind, "kind") == ActorKind.UNTRUSTED
                ? ActorHeapPlacement.VM_ISOLATE : ActorHeapPlacement.ACTOR_ARENA;
    }


    /** Host-visible notice; it does not grant permission to interrupt a carrier. */
    public record WatchdogNotice(
            ActorId actorId,
            ActorKind kind,
            long elapsedNanos,
            long sinceCheckpointNanos) { }

    public static final class UntrustedActorQuotaExceededException extends SecurityException {
        public enum Resource { FUEL, WALL_TIME, CPU_TIME }
        private final Resource resource;
        private UntrustedActorQuotaExceededException(Resource resource, String message) {
            super(message);
            this.resource = resource;
        }
        public Resource resource() { return resource; }
    }

    private static Throwable accumulateCleanupFailure(
            Throwable primary,
            Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        if (primary == null) return failure;
        if (primary != failure
                && primary.getSuppressed().length < MAX_SUPPRESSED_CLEANUP_FAILURES) {
            primary.addSuppressed(failure);
        }
        return primary;
    }

    private static <E extends Error> E preservePriorCleanupFailure(
            Throwable prior,
            E fatal) {
        Objects.requireNonNull(fatal, "fatal");
        if (prior != null && prior != fatal
                && fatal.getSuppressed().length < MAX_SUPPRESSED_CLEANUP_FAILURES) {
            fatal.addSuppressed(prior);
        }
        return fatal;
    }

    private static boolean isPrivateKind(ActorKind kind) {
        return kind == ActorKind.PRIVATE || kind == ActorKind.UNTRUSTED;
    }

    /**
     * Structured cancellation requests actor shutdown and cascades through the
     * actor's child tree. FORCE_ISOLATED additionally requires a host-owned
     * isolation revoker that can make non-cooperating guest execution
     * impossible before the call returns.
     */
    public enum CancellationMode { STRUCTURED, FORCE_ISOLATED }

    public record IsolationTarget(
            ActorId actorId,
            Object executionDomain) {
        public IsolationTarget {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(executionDomain, "executionDomain");
        }
    }

    public record ForceCancellationRequest(
            ActorId rootActorId,
            List<IsolationTarget> targets) {
        public ForceCancellationRequest {
            Objects.requireNonNull(rootActorId, "rootActorId");
            targets = List.copyOf(
                    Objects.requireNonNull(targets, "targets"));
            if (targets.isEmpty()) {
                throw new IllegalArgumentException(
                        "force-cancellation target set cannot be empty");
            }
        }
    }

    @FunctionalInterface
    public interface ForceCancellationHook {
        /**
         * Returning true means every target was atomically revoked and is no
         * longer capable of executing guest code. Returning false or throwing
         * means no logical force-cancellation is published.
         */
        boolean revoke(ForceCancellationRequest request);
    }

    private final class ForceCancellationAttempt {
        private final ActorCell<?> root;
        private final List<ActorCell<?>> cells;
        private final ForceCancellationRequest request;

        private ForceCancellationAttempt(
                ActorCell<?> root,
                List<ActorCell<?>> cells,
                ForceCancellationRequest request) {
            this.root = root;
            this.cells = List.copyOf(cells);
            this.request = request;
        }
    }


    public static final class ActorCancelledException extends CancellationException {
        private final ActorId actorId;

        private ActorCancelledException(ActorId actorId, String message) {
            super(message);
            this.actorId = actorId;
        }

        public ActorId actorId() { return actorId; }
    }

    /**
     * Internal control-plane unwind used at actor scheduler safepoints.
     * It is an Error intentionally: Oreslang source catch handles ordinary
     * runtime failures, but cancellation must not be absorbable by guest code.
     * Evaluator finally/defer unwinding still runs before the actor turn exits.
     */
    public static final class ActorCancellationSignal extends Error {
        private ActorCancellationSignal(String message) {
            super(message, null, false, false);
        }
    }

    /** Stable cause class for cross-actor CONTROL without exporting Throwable graphs. */
    public enum ActorFailureKind {
        FAILURE,
        CANCELLED,
        QUOTA_EXCEEDED,
        HOST_FATAL
    }

    /**
     * Immutable terminal child metadata delivered on the supervisor CONTROL
     * plane. It intentionally contains no Throwable, stack, message string or
     * actor-owned object.
     *
     * @param cleanupIncomplete the supervisor's limit passed while the child still
     *     held resources. They stay charged and quarantined until released, and
     *     the child must not be treated as retired.
     * @param abandonedMail accepted messages that never started and were dropped
     *     because this actor ended. For a supervisor it includes mail held for
     *     its children. Mail held for a child that may be replaced is not
     *     counted. A cleanupIncomplete notice counts only what is known so far.
     */
    public record ActorFailureNotice(
            ActorId actor,
            long generation,
            Optional<ActorId> parent,
            ActorKind actorKind,
            ActorFailureKind failureKind,
            long sequence,
            String diagnosticType,
            boolean cleanupIncomplete,
            long abandonedMail) {
        public ActorFailureNotice(ActorId actor, long generation, Optional<ActorId> parent,
                ActorKind actorKind, ActorFailureKind failureKind, long sequence, String diagnosticType,
                boolean cleanupIncomplete) {
            this(actor, generation, parent, actorKind, failureKind, sequence, diagnosticType,
                    cleanupIncomplete, 0L);
        }

        /** A notice published after the child released everything it held. */
        public ActorFailureNotice(ActorId actor, long generation, Optional<ActorId> parent,
                ActorKind actorKind, ActorFailureKind failureKind, long sequence, String diagnosticType) {
            this(actor, generation, parent, actorKind, failureKind, sequence, diagnosticType, false);
        }

        public ActorFailureNotice {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(actorKind, "actorKind");
            Objects.requireNonNull(failureKind, "failureKind");
            Objects.requireNonNull(diagnosticType, "diagnosticType");
            if (abandonedMail < 0) {
                throw new IllegalArgumentException("abandoned mail count cannot be negative");
            }
            if (generation <= 0) {
                throw new IllegalArgumentException("CONTROL generation must be positive");
            }
            if (sequence <= 0) {
                throw new IllegalArgumentException("CONTROL sequence must be positive");
            }
            if (diagnosticType.isEmpty() || diagnosticType.length() > 128
                    || diagnosticType.chars().anyMatch(ch -> ch < 0x20 || ch > 0x7e)) {
                throw new IllegalArgumentException(
                        "CONTROL diagnostic type must be printable ASCII and at most 128 bytes");
            }
        }
    }

    /**
     * Default fail-closed supervisor escalation. The wrapper is deliberately
     * cause-free so a child's mutable exception graph never crosses actor
     * isolation merely because no explicit supervisor policy was installed.
     */
    public static final class ActorChildFailureException extends RuntimeException {
        private final ActorFailureNotice notice;

        private ActorChildFailureException(ActorFailureNotice notice) {
            super("unhandled child actor failure: " + notice.actor()
                    + "#" + notice.generation() + " " + notice.failureKind(),
                    null, false, false);
            this.notice = Objects.requireNonNull(notice, "notice");
        }

        public ActorFailureNotice notice() {
            return notice;
        }
    }

    /**
     * Cause-free lifecycle failure exposed by ready/done/output observation.
     * Raw host exceptions remain available only through ActorRef.failure(). For an
     * actor of a program the message names the actor and quotes the program's own error.
     */
    public static final class ActorFailureSnapshotException extends RuntimeException {
        private final ActorFailureNotice notice;

        private ActorFailureSnapshotException(ActorFailureNotice notice, String message) {
            super(message != null ? message : "actor " + notice.actor() + "#" + notice.generation()
                    + " terminated: " + notice.failureKind()
                    + " [" + notice.diagnosticType() + "]",
                    // No stack or cause, but suppression stays on so an awaiting
                    // task can attach its own bounded SourceBoundaryTrace frames.
                    null, true, false);
            this.notice = Objects.requireNonNull(notice, "notice");
        }

        public ActorFailureNotice notice() {
            return notice;
        }
    }

    private static String boundedDiagnosticType(Throwable failure) {
        String raw = failure.getClass().getName();
        StringBuilder out = new StringBuilder(Math.min(raw.length(), 128));
        for (int i = 0; i < raw.length() && out.length() < 128; ++i) {
            char ch = raw.charAt(i);
            out.append(ch >= 0x20 && ch <= 0x7e ? ch : '?');
        }
        if (out.length() == 0) return "unknown";
        return out.toString();
    }

    /** Why one actor is ending, which decides whether guest tear_down may run. */
    private enum Ending {
        /** It stopped, failed or was cancelled itself. */
        OWN,
        /** Its parent ended, while this actor's own state is intact. */
        WITH_PARENT,
        /** Its parent was force-killed, hit a fatal host error, or the runtime closed. */
        WITH_REVOKED_PARENT
    }

    private static ActorFailureKind actorFailureKind(Throwable failure) {
        if (failure instanceof ActorCancelledException
                || failure instanceof CancellationException) {
            return ActorFailureKind.CANCELLED;
        }
        if (failure instanceof UntrustedActorQuotaExceededException) {
            return ActorFailureKind.QUOTA_EXCEEDED;
        }
        if (failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError) {
            return ActorFailureKind.HOST_FATAL;
        }
        return ActorFailureKind.FAILURE;
    }

    public record ActorControlStats(
            int capacity,
            int reserved,
            int pending,
            int inFlight,
            long published,
            long acknowledged,
            long retried,
            long transferred,
            long reservationRejected,
            long duplicatePublishRejected,
            long fairnessYields) { }

    public enum ActorLifecycleState {
        STARTING,
        IDLE,
        RUNNABLE,
        RUNNING,
        SUSPENDED,
        STOPPING
    }

    /**
     * Payload-free host diagnostics for one actor. No mailbox value, actor
     * state, exception message, stack or raw Throwable is exposed.
     */
    public record ActorDiagnostics(
            ActorId actorId,
            long generation,
            ActorKind kind,
            Optional<ActorId> parent,
            int childCount,
            ActorLifecycleState lifecycle,
            int userMailboxCapacity,
            int queuedUserMessages,
            int queuedContinuations,
            long nextUserMessageSequence,
            long lastProcessedUserMessageSequence,
            int pendingDrainWaiters,
            int pendingOperations,
            long sharedMailboxBytes,
            long outputBytes,
            boolean sourceReceiveSuspended,
            boolean scheduled,
            boolean carrierActive,
            int activeTurns,
            ActorControlStats supervisorControl) {
        public ActorDiagnostics {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(parent, "parent");
            Objects.requireNonNull(lifecycle, "lifecycle");
            Objects.requireNonNull(supervisorControl, "supervisorControl");
        }
    }

    /**
     * Host-only per-actor memory accounting. Private heap values are absent for
     * SHARED actors, whose memory is represented by the separate mailbox/output
     * and shard counters. These are charged runtime bytes, not an estimate of
     * JVM object headers, stacks, carrier stacks, or un-attributable native state.
     */
    public record ActorMemoryDiagnostics(
            ActorId actorId,
            long generation,
            OptionalLong privateHeapUsedBytes,
            OptionalLong privateHeapLimitBytes,
            long shardReservedBytes,
            long sharedMailboxBytes,
            long outputBytes) {
        public ActorMemoryDiagnostics {
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(privateHeapUsedBytes, "privateHeapUsedBytes");
            Objects.requireNonNull(privateHeapLimitBytes, "privateHeapLimitBytes");
            if (privateHeapUsedBytes.isPresent() != privateHeapLimitBytes.isPresent()) {
                throw new IllegalArgumentException("private heap usage and limit availability must agree");
            }
            if (privateHeapUsedBytes.isPresent()
                    && (privateHeapUsedBytes.getAsLong() < 0
                            || privateHeapLimitBytes.getAsLong() < privateHeapUsedBytes.getAsLong())) {
                throw new IllegalArgumentException("invalid private heap accounting");
            }
            if (shardReservedBytes < 0 || sharedMailboxBytes < 0 || outputBytes < 0) {
                throw new IllegalArgumentException("actor memory accounting cannot be negative");
            }
        }

        /**
         * Canonical v1 metrics only, not a process/actor observation envelope.
         * The trusted host must separately bind process identity and sample time.
         * No aggregate, allocation ledger, or shard split is inferred.
         */
        public java.util.Map<String, java.util.Map<String, String>> canonicalMetricsV1() {
            return ActorMemoryMetricsV1.fromCharges(privateHeapUsedBytes, privateHeapLimitBytes,
                    shardReservedBytes, sharedMailboxBytes, outputBytes);
        }
    }

    /** Bounded process/runtime-level actor diagnostics. */
    public record ActorRuntimeDiagnostics(
            int activeActors,
            int maxActors,
            long privateMemoryBytes,
            long sharedMemoryBytes,
            long watchdogOverruns,
            long watchdogNoticesDropped,
            CarrierBackend carrierBackend,
            ActorControlStats rootSupervisorControl) {
        public ActorRuntimeDiagnostics {
            Objects.requireNonNull(carrierBackend, "carrierBackend");
            Objects.requireNonNull(rootSupervisorControl, "rootSupervisorControl");
        }
    }

    public enum CarrierBackend { NATIVE_PTHREAD, JVM_THREAD_POOL }

    private static final String CARRIER_BACKEND_PROPERTY = "ores.runtime.carriers";

    public record DispatcherConfig(
            int privateParallelism,
            int sharedParallelism,
            int throughput,
            int maxActors,
            int untrustedParallelism) {
        public DispatcherConfig {
            if (privateParallelism <= 0) throw new IllegalArgumentException("privateParallelism must be > 0");
            if (sharedParallelism <= 0) throw new IllegalArgumentException("sharedParallelism must be > 0");
            if (throughput <= 0) throw new IllegalArgumentException("throughput must be > 0");
            if (maxActors <= 0) throw new IllegalArgumentException("maxActors must be > 0");
            if (untrustedParallelism <= 0) throw new IllegalArgumentException("untrustedParallelism must be > 0");
        }

        public DispatcherConfig(int privateParallelism, int sharedParallelism, int throughput, int maxActors) {
            this(privateParallelism, sharedParallelism, throughput, maxActors, privateParallelism);
        }

        public DispatcherConfig(int privateParallelism, int sharedParallelism, int throughput) {
            this(privateParallelism, sharedParallelism, throughput, 16_384);
        }

        public static DispatcherConfig defaults() {
            // Account for process CPU quotas once at VM construction, not on
            // every actor turn. Independently sized full-core pools multiply
            // runnable pthread carriers and can thrash cpuset-limited hosts.
            // ores.runtime.actor.max-carriers (--actor-carriers-max) replaces
            // the CPU count as the budget the actor pools are sized from.
            int budget = Integer.getInteger("ores.runtime.actor.max-carriers", 0);
            if (budget < 0 || budget > 1024) {
                throw new IllegalArgumentException(
                        "ores.runtime.actor.max-carriers must be in [1,1024]");
            }
            CpuCarrierBudget.PoolSizes pools = CpuCarrierBudget.defaults(
                    budget == 0 ? CpuCarrierBudget.effectiveProcessors() : budget);
            int shared = Integer.getInteger(
                    "ores.runtime.actor.shared.parallelism", pools.sharedWorkers());
            return new DispatcherConfig(pools.privateWorkers(), shared, 64, 16_384);
        }
    }

    public record ActorId(UUID value) {
        public ActorId { Objects.requireNonNull(value); }
        public static ActorId create() { return new ActorId(UUID.randomUUID()); }
    }

    public record ActorGroupId(UUID value) {
        public ActorGroupId { Objects.requireNonNull(value); }
        public static ActorGroupId create() { return new ActorGroupId(UUID.randomUUID()); }
    }

    /** Stable identity, not a bearer capability or guest supervisor authority. */
    public record SupervisorId(UUID value) {
        public SupervisorId { Objects.requireNonNull(value); }
        public static SupervisorId create() { return new SupervisorId(UUID.randomUUID()); }
    }

    /** Immutable CONTROL metadata: no guest exception message, heap or payload. */
    public enum VirtualActorTerminalKind { TERMINAL_FAILURE, CANCELLED }

    /**
     * Host-visible exact-generation terminal receipt, never guest callable.
     * Actual policy authority is granted separately by a one-shot CONTROL
     * decision lease after physical quiescence and supervisor validation.
     */
    public record VirtualActorTerminalNotice(
            SupervisorId supervisorId,
            ActorGroupId groupId,
            VirtualActorActivationRegistry.Identity identity,
            long generation,
            ActorId actorId,
            VirtualActorTerminalKind kind,
            String failureClass) {
        public VirtualActorTerminalNotice {
            Objects.requireNonNull(supervisorId, "supervisorId");
            Objects.requireNonNull(groupId, "groupId");
            VirtualActorRuntimeGenerationFence.validate(identity);
            Objects.requireNonNull(actorId, "actorId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(failureClass, "failureClass");
            if (generation <= 0 || failureClass.isBlank() || failureClass.length() > 256)
                throw new IllegalArgumentException("invalid virtual terminal receipt");
        }
    }

    /** Stable machine-readable causes for synchronous mailbox admission failure. */
    public interface SendError {
        enum Reason {
            TERMINATED, MAILBOX_FULL, INVALID_REFERENCE, SEALED, MESSAGE_CLOSED,
            RESOURCE_EXHAUSTED, TRANSPORT_UNAVAILABLE, WOULD_DEADLOCK, UNHEALTHY
        }
        Reason reason();
    }

    public static final class ActorMailboxFullException
            extends IllegalStateException implements SendError {
        public ActorMailboxFullException(ActorId id) {
            super("actor mailbox limit exceeded for " + id);
        }
        private ActorMailboxFullException(ActorId id, String why) { super("actor " + id + " " + why); }
        @Override public Reason reason() { return Reason.MAILBOX_FULL; }
    }

    /** The code of the actor, or the code it is switching to, does not read this message. */
    public static final class ActorMessageClosedException
            extends IllegalStateException implements SendError {
        private ActorMessageClosedException(ActorId id) {
            super("actor " + id + " no longer reads this message");
        }
        @Override public Reason reason() { return Reason.MESSAGE_CLOSED; }
    }

    /** Awaitable send registration quota exhausted; no producer waiter was retained. */
    public static final class ActorSendBackpressureException
            extends IllegalStateException implements SendError {
        public ActorSendBackpressureException(ActorId id, int limit) {
            super("actor pending send limit exceeded for " + id + ": maximum " + limit);
        }
        @Override public Reason reason() { return Reason.RESOURCE_EXHAUSTED; }
    }

    /** A serial actor cannot await capacity which only its own current turn can release. */
    public static final class ActorSendWouldDeadlockException
            extends IllegalStateException implements SendError {
        public ActorSendWouldDeadlockException(ActorId id) {
            super("awaitable self-send would deadlock actor " + id);
        }
        @Override public Reason reason() { return Reason.WOULD_DEADLOCK; }
    }

    public static final class ActorUnhealthyException
            extends IllegalStateException implements SendError {
        private ActorUnhealthyException(ActorId id) {
            super("actor " + id + " is unhealthy for ordinary messages");
        }
        @Override public Reason reason() { return Reason.UNHEALTHY; }
    }

    /** Trusted runtime policy only. Neither the monitor nor its decisions are guest capabilities. */
    enum DataHealth { UNKNOWN, HEALTHY, DEGRADED, UNHEALTHY }

    private static void requireHealthHost() {
        if (currentActorKind() != null) throw new SecurityException("only the host can change actor health");
    }

    /** Bind to a successfully started incarnation. Do not retain its ActorCell or private heap. */
    final class DataHealthControl {
        private final ActorRef<?> ref;
        private final long fence;

        private DataHealthControl(ActorRef<?> ref, long fence) {
            this.ref = ref;
            this.fence = fence;
        }

        boolean update(DataHealth next) { return change(Objects.requireNonNull(next), false); }
        boolean quarantine() { return change(DataHealth.UNHEALTHY, true); }

        private boolean change(DataHealth next, boolean quarantine) {
            requireHealthHost();
            ActorCell<?> cell = actors.get(ref.id());
            if (cell == null || cell.ref != ref) return false;
            Runnable reject = null;
            synchronized (cell.lifecycleLock) {
                if (cell.turnFence != fence || !cell.canMonitorData() || cell.dataQuarantined) return false;
                cell.dataQuarantined = quarantine;
                cell.dataHealth = next;
                // A suspended producer owns a reservation, never an admission.
                if (next != DataHealth.HEALTHY)
                    reject = cell.detachAsyncSenders(new ActorUnhealthyException(ref.id()), false);
            }
            // An admission predicate can call back into the trusted monitor. In that
            // case the enclosing publication still holds runtime locks here.
            if (reject != null) {
                if (Thread.holdsLock(cell.lifecycleLock) || Thread.holdsLock(runtimeLifecycleLock))
                    ActorUpgrade.TIMERS.execute(reject);
                else reject.run();
            }
            return true;
        }
    }

    DataHealthControl monitorDataHealth(ActorRef<?> ref) {
        requireHealthHost();
        if (!ref.ownedBy(this)) throw new ActorInvalidReferenceException("foreign health monitor");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) throw terminated(ref);
        synchronized (cell.lifecycleLock) {
            if (!cell.canMonitorData()) throw new IllegalStateException("actor is not running");
            return new DataHealthControl(ref, cell.turnFence);
        }
    }

    public static final class ActorSealedException
            extends IllegalStateException implements SendError {
        public ActorSealedException(ActorId id) {
            super("actor " + id + " is sealed against new messages");
        }
        @Override public Reason reason() { return Reason.SEALED; }
    }

    /** A caller has exceeded the bounded number of outstanding drain observers. */
    public static final class ActorResourceExhaustedException
            extends IllegalStateException implements SendError {
        public ActorResourceExhaustedException(ActorId id) {
            super("actor drain observer limit exceeded for " + id);
        }
        @Override public Reason reason() { return Reason.RESOURCE_EXHAUSTED; }
    }

    public static final class ActorInvalidReferenceException
            extends IllegalArgumentException implements SendError {
        public ActorInvalidReferenceException(String message) { super(message); }
        @Override public Reason reason() { return Reason.INVALID_REFERENCE; }
    }

    public static final class ActorTransportException
            extends IllegalStateException implements SendError {
        public ActorTransportException(String message, Throwable cause) {
            super(message, cause);
        }
        @Override public Reason reason() { return Reason.TRANSPORT_UNAVAILABLE; }
    }

    public static final class ActorTerminatedException
            extends IllegalStateException implements SendError {
        private final ActorId actorId;
        private final ActorKind actorKind;

        private ActorTerminatedException(ActorId actorId, ActorKind actorKind, Throwable cause) {
            this(actorId, actorKind, "actor " + actorId + " (" + actorKind + ") is terminated", cause);
        }

        private ActorTerminatedException(ActorId actorId, ActorKind actorKind, String message, Throwable cause) {
            super(message, cause);
            this.actorId = actorId;
            this.actorKind = actorKind;
        }

        public ActorId actorId() { return actorId; }
        public ActorKind actorKind() { return actorKind; }
        @Override public Reason reason() { return Reason.TERMINATED; }
    }

    /**
     * Deeply immutable runtime-owned shared value. The backing graph is frozen
     * once, quota-accounted once, and retained until runtime teardown.
     */
    public final class Shared<T> {
        private final AtomicBoolean sharedClosed = new AtomicBoolean();
        private T value;
        private long reservedBytes;

        private Shared(T value, long reservedBytes) {
            this.value = value;
            this.reservedBytes = reservedBytes;
        }

        public T value() {
            rejectPrivateActorSharedMemoryAccess("Shared.value");
            if (sharedClosed.get() || ActorRuntime.this.closed.get()) {
                throw new IllegalStateException(
                        "Shared value belongs to a closed actor runtime");
            }
            return value;
        }

        /** Allocation provenance for this explicit runtime-shared value. */
        public AllocationDomain allocationDomain() {
            return runtimeSharedAllocationDomain();
        }

        private boolean ownedBy(ActorRuntime runtime) {
            return ActorRuntime.this == runtime;
        }

        private void closeFromRuntime() {
            if (!sharedClosed.compareAndSet(false, true)) return;
            long bytes = reservedBytes;
            reservedBytes = 0L;
            value = null;
            releaseSharedRuntimeBytes(bytes);
            sharedValues.remove(this);
        }
    }

    private final UUID allocationRuntimeId = UUID.randomUUID();
    private final UUID runtimeInstanceId = UUID.randomUUID();
    private final java.security.SecureRandom actorIdRandom = newActorIdGenerator();
    private final AtomicLong nextActorGeneration = new AtomicLong(1);

    // UUID.randomUUID() can refill NativePRNG from a file while the supervisor
    // owns CONTROL and the runtime lifecycle lock. Instantiate the JDK DRBG
    // per runtime and force its first seed during bootstrap. Keep this state
    // out of static initializers and native-image build-time initialization.
    private static java.security.SecureRandom newActorIdGenerator() {
        try {
            var random = java.security.SecureRandom.getInstance("DRBG");
            random.nextBytes(new byte[16]);
            return random;
        } catch (java.security.NoSuchAlgorithmException unsupported) {
            throw new IllegalStateException("actor IDs require a DRBG provider", unsupported);
        }
    }

    private ActorId nextActorId() {
        byte[] bytes = new byte[16];
        actorIdRandom.nextBytes(bytes);
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x40); // UUID version 4
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80); // IETF variant
        var data = ByteBuffer.wrap(bytes);
        return new ActorId(new UUID(data.getLong(), data.getLong()));
    }
    /** Stable *runtime-local* WAL actor slot, never a persistent database identity. */
    private final AtomicLong nextStorageActorOrdinal = new AtomicLong(1);
    /** ExecutionId runtime domain shared by every actor dispatch of this runtime. */
    private final long executionRuntimeDomain = ExecutionContext.allocateRuntimeDomain();
    private final AtomicLong nextActorExecution = new AtomicLong();
    // Observation is host-only, runtime-local and metadata-only. Object identity
    // grants cannot be forged by supplying an ActorRef or a serialized ID.
    private long observationGeneration = 1;
    private final Object observationLock = new Object();
    private final LinkedHashMap<ActorId, ActorObservation> observationRetired = new LinkedHashMap<>();
    public record ActorObservation(String id, String supervisorId, String spawnedBy,
            String kind, String status, long generation, String observedAt,
            int mailboxDepth, int inFlightRequests) { }
    public record SupervisorObservation(String id, String parentId, String status,
            long generation, String observedAt) { }
    public record RuntimeObservation(long generation, boolean partial,
            List<SupervisorObservation> supervisors, List<ActorObservation> actors) { }
    public final class ObservationGrant {
        private final ActorSupervisor root;
        private final long generation;
        private final long deadline;
        private volatile boolean revoked;
        private ObservationGrant(ActorSupervisor root, long ttlMillis) {
            this.root = root;
            this.generation = observationGeneration;
            this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ttlMillis);
        }
        public void revoke() { revoked = true; }
    }
    public ObservationGrant grantObservation(ActorSupervisor root, long ttlMillis) {
        requireSupervisorContext("grant runtime observation");
        requireCallerRuntimeAffinity("grant runtime observation");
        if (root == null || closed.get() || supervisors.get(root.id) != root || ttlMillis < 1 || ttlMillis > 60000)
            throw new SecurityException("observation denied");
        synchronized (observationLock) { return new ObservationGrant(root, ttlMillis); }
    }
    public void advanceObservationGeneration() {
        requireSupervisorContext("advance observation incarnation");
        synchronized (observationLock) { observationGeneration = Math.addExact(observationGeneration, 1); observationRetired.clear(); }
    }
    private boolean withinObservationScope(ActorSupervisor node, ActorSupervisor root) {
        for (ActorSupervisor cursor = node; cursor != null; cursor = cursor.parent)
            if (cursor == root) return true;
        return false;
    }
    private ActorSupervisor observationSupervisor(ActorCell<?> cell) {
        ActorGroupId groupId = cell.managedByGroup.get();
        ActorGroup group = groupId == null ? null : actorGroups.get(groupId);
        return group == null ? rootSupervisor : group.supervisor;
    }
    private ActorObservation observeCell(ActorCell<?> cell, boolean retired) {
        ActorSupervisor owner = observationSupervisor(cell);
        synchronized (cell.lifecycleLock) {
            synchronized (cell.mailboxAccountingLock) {
                return new ActorObservation(cell.ref.id().toString(), owner.id.toString(),
                    cell.parent == null ? null : cell.parent.ref.id().toString(),
                    cell.managedByGroup.get() == null ? "unmanaged-supervision-unknown" : cell.kind.name(),
                    retired ? "terminated" : cell.stopped.get() ? "stopping" :
                        cell.behavior == null && cell.codeActorState == null ? "starting" : "running",
                    cell.ref.generation(), java.time.Instant.now().toString(), cell.queuedUserMessages,
                    cell.receiveAdmission.activeReceives());
            }
        }
    }
    public RuntimeObservation observe(ObservationGrant grant, int maxNodes) {
        requireSupervisorContext("observe runtime");
        if (grant == null || maxNodes < 1 || maxNodes > 10000)
            throw new SecurityException("observation denied");
        synchronized (observationLock) {
            // Non-static inner capabilities still need an explicit runtime-owner check.
            if (grant.revoked || grant.generation != observationGeneration ||
                supervisors.get(grant.root.id) != grant.root || closed.get() ||
                System.nanoTime() - grant.deadline >= 0) throw new SecurityException("observation denied");
        }
        List<SupervisorObservation> ss = new ArrayList<>();
        List<ActorObservation> aa = new ArrayList<>();
        boolean partial = false;
        for (ActorSupervisor supervisor : supervisors.values().stream().sorted(
                java.util.Comparator.comparingInt(x -> { int d = 0; for (ActorSupervisor n = x; n.parent != null; n = n.parent) d++; return d; })).toList()) {
            if (!withinObservationScope(supervisor, grant.root)) continue;
            if (ss.size() + aa.size() >= maxNodes) { partial = true; continue; }
            ss.add(new SupervisorObservation(supervisor.id.toString(), supervisor == grant.root ? null :
                supervisor.parent.id.toString(), "observed", grant.generation, java.time.Instant.now().toString()));
        }
        // Weakly consistent registry: local records are atomic, the whole report is not.
        for (ActorCell<?> cell : List.copyOf(actors.values())) {
            ActorObservation record = observeCell(cell, false);
            ActorSupervisor owner = supervisors.values().stream()
                .filter(x -> x.id.toString().equals(record.supervisorId)).findFirst().orElse(null);
            if (owner == null || !withinObservationScope(owner, grant.root)) continue;
            if (ss.stream().noneMatch(x -> x.id.equals(record.supervisorId)) || ss.size() + aa.size() >= maxNodes) {
                partial = true; continue;
            }
            aa.add(record);
        }
        synchronized (observationLock) {
            for (ActorObservation a : observationRetired.values()) {
                ActorSupervisor owner = supervisors.values().stream()
                    .filter(x -> x.id.toString().equals(a.supervisorId)).findFirst().orElse(null);
                if (owner == null || ss.stream().noneMatch(x -> x.id.equals(owner.id.toString())) || !withinObservationScope(owner, grant.root) ||
                    aa.stream().anyMatch(x -> x.id.equals(a.id))) continue;
                if (ss.size() + aa.size() >= maxNodes) { partial = true; continue; }
                aa.add(a);
            }
            if (grant.revoked || grant.generation != observationGeneration || closed.get() ||
                    System.nanoTime() - grant.deadline >= 0) throw new SecurityException("observation denied");
        }
        // Ancestry is not authority. A parent outside this observation must not
        // leak through an otherwise correctly scoped child record.
        Set<String> visible = new java.util.HashSet<>();
        aa.forEach(a -> visible.add(a.id));
        List<ActorObservation> scoped = new ArrayList<>();
        for (ActorObservation a : aa) {
            if (a.spawnedBy != null && !visible.contains(a.spawnedBy)) {
                partial = true;
                a = new ActorObservation(a.id, a.supervisorId, null, a.kind, a.status,
                    a.generation, a.observedAt, a.mailboxDepth, a.inFlightRequests);
            }
            scoped.add(a);
        }
        // Recheck after projection too. Concurrent revocation/epoch advance
        // linearizes against this final disclosure fence.
        synchronized (observationLock) {
            if (grant.revoked || grant.generation != observationGeneration || closed.get() ||
                    System.nanoTime() - grant.deadline >= 0) throw new SecurityException("observation denied");
        }
        return new RuntimeObservation(grant.generation, partial, List.copyOf(ss), List.copyOf(scoped));
    }

    private final Map<ActorId, ActorCell<?>> actors = new ConcurrentHashMap<>();
    // Guarded by runtimeLifecycleLock. Directory removal precedes logical DONE,
    // but shutdown and admission also join in-flight terminal observers.
    private final Set<ActorCell<?>> retiringActors = new java.util.HashSet<>();
    private final Map<ActorGroupId, ActorGroup> actorGroups = new ConcurrentHashMap<>();
    /** Stable logical virtual-actor ownership; passivation does not release this edge. */
    private final ConcurrentHashMap<VirtualActorActivationRegistry.Identity, SupervisorId> virtualActorOwners =
            new ConcurrentHashMap<>();
    /** One canonical host directory instance per supervisor prevents split local registries. */
    private final ConcurrentHashMap<SupervisorId, Object> virtualActorDirectoryOwners =
            new ConcurrentHashMap<>();
    private record VirtualActorRegistryOwner(
            String domain, int maxIdentities, int mailboxCapacity,
            VirtualActorActivationRegistry registry) { }
    /** Logical identity state outlives a host directory facade, but not its ActorRuntime. */
    private final ConcurrentHashMap<SupervisorId, VirtualActorRegistryOwner> virtualActorRegistries =
            new ConcurrentHashMap<>();
    private final AtomicLong nextVirtualActorGeneration = new AtomicLong();
    /** Exactly one runtime-local generation authority for host virtual bindings. */
    private final VirtualActorRuntimeGenerationFence virtualActorFences;
    /** Runtime-owned opt-in terminal CONTROL receipt transport, no per-actor pool. */
    private final VirtualActorTerminalControl virtualActorTerminalControl;
    // Bound ancestor traversal and descendant lifecycle work in adversarial trees.
    // Root is depth 0; child-supervisor admission permits at most 64 edges.
    private static final int MAX_SUPERVISOR_DEPTH = 64;
    private final ActorSupervisor rootSupervisor = new ActorSupervisor(SupervisorId.create(), null);
    private final Map<SupervisorId, ActorSupervisor> supervisors =
            new ConcurrentHashMap<>(Map.of(rootSupervisor.id(), rootSupervisor));
    /** Partition-exclusive supervisor authorities; guarded by runtimeLifecycleLock. */
    private final Map<String, SupervisorStorageEpochAuthority> storageEpochAuthorities =
            new java.util.HashMap<>();
    /**
     * Reverse cooperation-membership index. All mutations to this map AND an
     * ActorGroup.members set are serialized on groupMembershipLock. This is
     * independent of ActorCell.managedByGroup (exclusive lifecycle ownership).
     * Lock order for join is groupMembershipLock -> group.authorityLock; group
     * close releases authorityLock before taking groupMembershipLock.
     */
    private final Object groupMembershipLock = new Object();
    private final Map<ActorId, Set<ActorGroupId>> groupMemberships = new java.util.HashMap<>();
    /** Actor-created groups remain structurally owned even after creator leaves. */
    private final Map<ActorId, Set<ActorGroupId>> createdGroupsByActor =
            new java.util.HashMap<>();
    private final AtomicInteger actorCount = new AtomicInteger();
    /** An actor here may run another version than the code that sends to it. Never reset. */
    private volatile boolean sourceVersions;
    private final AtomicBoolean closed = new AtomicBoolean();
    // Linked process exit seals new actor admission without revoking dispatch.
    private boolean linkedExitSealed; // guarded by runtimeLifecycleLock
    /** Distinct from admission sealing: dispatcher stop must still occur later. */
    private final AtomicBoolean dispatchersShutdown = new AtomicBoolean();
    /**
     * Deterministic race seam used only by package-local runtime tests. The
     * hook runs after USER credit transfer linearizes, but before the waiter
     * Future is published; production leaves it null.
     */
    volatile Runnable asyncSendCreditTransferHookForTesting;
    private final AtomicLong privateMemoryBytes = new AtomicLong();
    private final AtomicLong sharedMemoryBytes = new AtomicLong();
    private final Object memoryBudgetLock = new Object();
    private final Object runtimeLifecycleLock = new Object();
    private final Set<SyncCell<?>> syncCells = ConcurrentHashMap.newKeySet();
    private final Set<Shared<?>> sharedValues = ConcurrentHashMap.newKeySet();
    /** Runtime-owned ETS tables; table storage is never actor-private heap state. */
    private final Set<EtsTable<?, ?>> etsTables = ConcurrentHashMap.newKeySet();
    /** Owner-linked ETS tables close when their creating actor retires. */
    private final Map<ActorId, Set<EtsTable<?, ?>>> etsTablesByOwner =
            new ConcurrentHashMap<>();
    /** Read-only parent-observable streams retained until drained/runtime close. */
    private final Set<ActorOutputStream<?>> actorOutputStreams =
            ConcurrentHashMap.newKeySet();
    private final IsolatePolicy policyCeiling;
    // Trusted operator control; disabled for all standalone runtimes by
    // default. Context is stored in immutable envelope metadata, not payload.
    private volatile boolean tracePropagationEnabled;
    // Trusted runtime-owned, per-isolate bounded semantic staging only.
    // Never expose to source actors or forward to userland interceptors.
    private volatile SemanticTraceBuffer traceSpanBuffer;
    void configureTraceSpanBuffer(SemanticTraceBuffer collector) {
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        if (collector != null && policyCeiling.adversarial()) {
            throw new SecurityException("untrusted actor runtime cannot own tracing buffer");
        }
        traceSpanBuffer = collector;
    }

    void configureTracePropagation(boolean enabled) {
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        if (enabled && policyCeiling.adversarial()) {
            throw new SecurityException("untrusted runtime cannot propagate trace context");
        }
        tracePropagationEnabled = enabled;
    }

    private final DispatcherConfig dispatcherConfig;
    private final JavaPoolReceipt topologyReceipt;
    private final TurnExecutor turnExecutor;
    private final TenantExecutionLease tenantLease;

    // Host-only. One dedicated runtime per verified TenantVM incarnation.
    static ActorRuntime forTenant(IsolatePolicy ceiling, DispatcherConfig config,
            TurnExecutor turns, ControlDispatcher control, PhysicalStopDispatcher stop,
            TenantExecutionLease lease) {
        Objects.requireNonNull(lease).claim();
        return new ActorRuntime(ceiling, config, turns, control, stop, null, null, lease);
    }

    private void checkTenantEntry() {
        if (tenantLease != null) tenantLease.requireCurrent();
    }
    private final ControlDispatcher controlDispatcher;
    private final PhysicalStopDispatcher physicalStopDispatcher;
    /** Every admitted actor owns one pre-reserved root fallback generation slot. */
    private final ActorSupervisorControlLane rootSupervisionControl;
    private final AtomicLong nextSupervisorControlSequence = new AtomicLong(1L);
    private volatile Consumer<Object> actorExitHook = ignored -> { };
    /** Physical native I/O operation/loan gate for the actor incarnation. */
    private volatile java.util.function.Predicate<ActorId> nativeIoLoanRetired =
            ignored -> true;

    /**
     * Host/isolate boundary hook. Returning true means the execution domain
     * rooted at the supplied actor (including descendants owned by that
     * isolation boundary) has been revoked strongly enough that guest code
     * cannot continue running. The default runtime has no such authority.
     */
    private volatile ForceCancellationHook forceCancellationHook =
            request -> false;

    private final ExecutorService privateDispatcher;
    private final ExecutorService sharedDispatcher;
    private final ExecutorService untrustedDispatcher;
    /** One pool per isolated source actor. Host, HTTP and keyed actors use privateDispatcher. */
    private final IsolatedActorPools isolatedPools;
    private final ActorPhysicalTurnGate physicalTurnGate;
    private final ThreadLocal<ActorCell<?>> currentActor = new ThreadLocal<>();
    private final ThreadLocal<ActorCell<?>> finalizingActor = new ThreadLocal<>();
    private final AtomicLong watchdogOverruns = new AtomicLong();
    private final AtomicLong watchdogNoticesDropped = new AtomicLong();
    private final ArrayBlockingQueue<WatchdogNotice> watchdogNotices =
            new ArrayBlockingQueue<>(1024);
    private final ThreadLocal<SyncCell<?>> currentSyncCell = new ThreadLocal<>();
    private final ThreadLocal<Boolean> forceCancellationCallback = new ThreadLocal<>();

    public ActorRuntime() {
        this(IsolatePolicy.developer(), DispatcherConfig.defaults(), TurnExecutor.direct());
    }

    public ActorRuntime(IsolatePolicy policyCeiling) {
        this(policyCeiling, DispatcherConfig.defaults(), TurnExecutor.direct());
    }

    public ActorRuntime(IsolatePolicy policyCeiling, int maxActors) {
        this(
                policyCeiling,
                new DispatcherConfig(
                        DispatcherConfig.defaults().privateParallelism(),
                        DispatcherConfig.defaults().sharedParallelism(),
                        DispatcherConfig.defaults().throughput(),
                        maxActors),
                TurnExecutor.direct());
    }

    public ActorRuntime(IsolatePolicy policyCeiling, DispatcherConfig dispatcherConfig) {
        this(policyCeiling, dispatcherConfig, TurnExecutor.direct());
    }

    public ActorRuntime(
            IsolatePolicy policyCeiling,
            DispatcherConfig dispatcherConfig,
            TurnExecutor turnExecutor) {
        this(
                policyCeiling,
                dispatcherConfig,
                turnExecutor,
                ControlDispatcher.unavailable());
    }

    public ActorRuntime(
            IsolatePolicy policyCeiling,
            DispatcherConfig dispatcherConfig,
            TurnExecutor turnExecutor,
            ControlDispatcher controlDispatcher) {
        this(policyCeiling, dispatcherConfig, turnExecutor, controlDispatcher, null);
    }

    /** Package-private host-test seam, never a guest scheduler capability. */
    @FunctionalInterface
    interface DispatcherFactoryForTesting {
        ExecutorService create(ActorKind kind, int parallelism, int capacity);
    }

    public ActorRuntime(
            IsolatePolicy policyCeiling,
            DispatcherConfig dispatcherConfig,
            TurnExecutor turnExecutor,
            ControlDispatcher controlDispatcher,
            PhysicalStopDispatcher physicalStopDispatcher) {
        this(policyCeiling, dispatcherConfig, turnExecutor, controlDispatcher,
                physicalStopDispatcher, null);
    }

    ActorRuntime(
            IsolatePolicy policyCeiling,
            DispatcherConfig dispatcherConfig,
            TurnExecutor turnExecutor,
            ControlDispatcher controlDispatcher,
            PhysicalStopDispatcher physicalStopDispatcher,
            DispatcherFactoryForTesting dispatcherFactoryForTesting) {
        this(policyCeiling, dispatcherConfig, turnExecutor, controlDispatcher, physicalStopDispatcher,
                dispatcherFactoryForTesting, null, null);
    }

    ActorRuntime(IsolatePolicy policyCeiling, DispatcherConfig dispatcherConfig, TurnExecutor turnExecutor,
            ControlDispatcher controlDispatcher, PhysicalStopDispatcher physicalStopDispatcher,
            DispatcherFactoryForTesting dispatcherFactoryForTesting, JavaPoolReceipt receipt) {
        this(policyCeiling, dispatcherConfig, turnExecutor, controlDispatcher, physicalStopDispatcher,
                dispatcherFactoryForTesting, receipt, null);
    }

    private ActorRuntime(IsolatePolicy policyCeiling, DispatcherConfig dispatcherConfig,
            TurnExecutor turnExecutor, ControlDispatcher controlDispatcher,
            PhysicalStopDispatcher physicalStopDispatcher,
            DispatcherFactoryForTesting dispatcherFactoryForTesting, JavaPoolReceipt receipt,
            TenantExecutionLease tenantLease) {
        this.tenantLease = tenantLease;
        if (dispatcherFactoryForTesting != null && policyCeiling.adversarial()) {
            throw new SecurityException("controlled dispatcher unavailable to adversarial runtime");
        }
        // Standalone ActorRuntime callers must not bypass OresVM's strict-GC
        // admission gate: the underlying JVM and direct-buffer cleaner still GC.
        ActorHeapAdmission.requireSupportedJvmMode(
                System.getProperty("ores.runtime.gc.mode", "hybrid"));
        ActorHeapAdmission.requireSupportedTenantIsolationMode(
                System.getProperty("ores.runtime.tenant.isolation", "trusted-inprocess"));
        long poolsPerf = CorePerf.start();
        this.policyCeiling = Objects.requireNonNull(policyCeiling);
        this.dispatcherConfig = Objects.requireNonNull(dispatcherConfig);
        this.topologyReceipt = receipt;
        this.virtualActorFences = new VirtualActorRuntimeGenerationFence(dispatcherConfig.maxActors());
        this.turnExecutor = Objects.requireNonNull(turnExecutor);
        this.controlDispatcher = holdingUntilSettled(Objects.requireNonNull(controlDispatcher));
        this.virtualActorTerminalControl = new VirtualActorTerminalControl(
                dispatcherConfig.maxActors(), this.controlDispatcher, this.virtualActorFences);
        this.physicalStopDispatcher = physicalStopDispatcher;
        int physicalLimit = Integer.getInteger("ores.runtime.actor.max-active-turns", 0);
        if (physicalLimit < 0) {
            throw new IllegalArgumentException("ores.runtime.actor.max-active-turns must be >= 0");
        }
        this.physicalTurnGate = physicalLimit == 0
                ? null : new ActorPhysicalTurnGate(physicalLimit, dispatcherConfig.maxActors());
        this.rootSupervisionControl =
                new ActorSupervisorControlLane(dispatcherConfig.maxActors());
        // No thread yet. Read first: a wrong setting must not leave pools behind.
        this.isolatedPools = new IsolatedActorPools(IsolatedActorPools.configuredLimit(
                System.getProperty(IsolatedActorPools.LIMIT_PROPERTY),
                System.getenv(IsolatedActorPools.LIMIT_VARIABLE)), configuredActorCpus(),
                prefix -> newDispatcher(1, IsolatedActorPools.QUEUE_CAPACITY, prefix,
                        receipt == null ? null : receipt.pool(JavaPoolReceipt.PRIVATE)));
        ExecutorService privatePool = null;
        ExecutorService sharedPool = null;
        ExecutorService untrustedPool;
        try {
            privatePool = dispatcherFactoryForTesting == null
                    ? newActorDispatcher(dispatcherConfig.privateParallelism(),
                            dispatcherConfig.maxActors(), "ores-private-actor-dispatcher-", receipt == null ? null : receipt.pool(JavaPoolReceipt.PRIVATE))
                    : Objects.requireNonNull(dispatcherFactoryForTesting.create(
                            ActorKind.PRIVATE, dispatcherConfig.privateParallelism(),
                            dispatcherConfig.maxActors()), "test PRIVATE dispatcher");
            sharedPool = dispatcherFactoryForTesting == null
                    ? newActorDispatcher(dispatcherConfig.sharedParallelism(),
                            dispatcherConfig.maxActors(), "ores-shared-actor-dispatcher-", receipt == null ? null : receipt.pool(JavaPoolReceipt.SHARED))
                    : Objects.requireNonNull(dispatcherFactoryForTesting.create(
                            ActorKind.SHARED, dispatcherConfig.sharedParallelism(),
                            dispatcherConfig.maxActors()), "test SHARED dispatcher");
            // Never inject a test executor into the untrusted carrier lane.
            untrustedPool = newActorDispatcher(dispatcherConfig.untrustedParallelism(),
                    dispatcherConfig.maxActors(), "ores-untrusted-actor-dispatcher-", receipt == null ? null : receipt.pool(JavaPoolReceipt.UNTRUSTED));
        } catch (RuntimeException | Error failure) {
            CoreLog.record(CoreLog.Level.ERROR, CoreLog.ACTOR_DISPATCHER_FAILED, 1L);
            if (privatePool != null) privatePool.shutdownNow();
            if (sharedPool != null) sharedPool.shutdownNow();
            throw failure;
        }
        this.privateDispatcher = privatePool;
        this.sharedDispatcher = sharedPool;
        this.untrustedDispatcher = untrustedPool;
        CorePerf.end(CorePerf.ACTOR_POOLS_STARTUP, poolsPerf);
        if (CoreDebug.enabled()) {
            CoreDebug.event(CoreDebug.ACTOR_POOLS_CREATED, dispatcherConfig.privateParallelism());
        }
        if (poolsPerf != 0L) {
            CorePerf.actorBackend(carrierBackend() == CarrierBackend.NATIVE_PTHREAD,
                    dispatcherConfig.privateParallelism(), dispatcherConfig.sharedParallelism());
        }
    }

    public IsolatePolicy policyCeiling() { return policyCeiling; }

    /** Stable identity for every logical allocation domain owned by this runtime. */
    public UUID allocationRuntimeId() { return allocationRuntimeId; }

    /** Root/task allocation domain for code executing outside an actor turn. */
    public AllocationDomain rootAllocationDomain() {
        return new AllocationDomain(
                allocationRuntimeId,
                AllocationDomainKind.ROOT,
                null);
    }

    /** Explicit process-local shared-memory domain owned by this ActorRuntime. */
    public AllocationDomain runtimeSharedAllocationDomain() {
        return new AllocationDomain(
                allocationRuntimeId,
                AllocationDomainKind.RUNTIME_SHARED,
                null);
    }

    /**
     * Allocation domain for the current semantic execution context.
     *
     * <p>This intentionally keys actor-local ownership by ActorId and never by
     * the current carrier thread. Calling through a different ActorRuntime while
     * an actor is executing fails closed instead of laundering ownership into a
     * root domain. ActorGroup Mailman CONTROL callbacks are runtime plumbing,
     * not guest allocation contexts, and also fail closed here.</p>
     */
    public AllocationDomain currentAllocationDomain() {
        ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
        if (current != null) {
            if (current.runtime() != this) {
                throw new SecurityException(
                        "allocation-domain lookup crossed ActorRuntime boundary");
            }
            AllocationDomainKind kind = switch (current.kind()) {
                case SHARED -> AllocationDomainKind.ACTOR_LOCAL;
                case PRIVATE -> AllocationDomainKind.ACTOR_PRIVATE;
                case UNTRUSTED -> AllocationDomainKind.UNTRUSTED_ISOLATE;
            };
            return new AllocationDomain(
                    allocationRuntimeId,
                    kind,
                    current.actorId());
        }
        ActorGroupMailmanExecution mailman = CURRENT_ACTOR_GROUP_MAILMAN.get();
        if (mailman != null) {
            throw new SecurityException(
                    "ActorGroup Mailman CONTROL execution has no guest allocation domain");
        }
        return rootAllocationDomain();
    }
    public DispatcherConfig dispatcherConfig() { return dispatcherConfig; }
    public int maxActors() { return dispatcherConfig.maxActors(); }

    /** Typed local lifecycle invocation kind; unknown legacy policy is recovery-only. */
    public enum RootControlEffectKind { STOP, RESTART, ESCALATE, LEGACY_POLICY_UNKNOWN }

    /** A policy value, not authority to execute a lifecycle operation. */
    public enum RootControlDecision { ACKNOWLEDGE, STOP, RESTART, ESCALATE }

    /**
     * Opaque process-local invocation identity retained across observation retries.
     * Neither a transport token nor evidence of execution. Never guest-visible.
     */
    public static final class RootControlEffectAttempt {
        private final RootControlEffectKind kind;

        RootControlEffectAttempt(RootControlEffectKind kind) {
            this.kind = Objects.requireNonNull(kind, "kind");
        }

        public RootControlEffectKind kind() { return kind; }
    }

    /**
     * Host-owned root CONTROL lease. Polling never acknowledges implicitly:
     * the supervisor must durably handle then ack, or retry. Closing an
     * unsettled lease retries by default so try-with-resources is lossless.
     */
    public final class RootControlLease implements AutoCloseable {
        private final ActorSupervisorControlLane.Delivery delivery;
        private final ActorFailureNotice notice;
        private final AtomicBoolean settled = new AtomicBoolean();

        private RootControlLease(ActorSupervisorControlLane.Delivery delivery) {
            this.delivery = Objects.requireNonNull(delivery, "delivery");
            this.notice = delivery.notice();
        }

        public ActorFailureNotice notice() {
            return notice;
        }

        /**
         * True if a preceding supervisor's policy callback was admitted but
         * no authoritative settlement was observed before transfer. The
         * notice remains an observation, not permission to repeat a lifecycle
         * effect. Retry redelivers the same uncertainty, not execution authority.
         */
        public boolean requiresReconciliation() {
            requireSupervisorContext("inspect root CONTROL disposition");
            return rootSupervisionControl.requiresReconciliation(delivery);
        }

        /**
         * Strict host-only admission before invoking any lifecycle effect.
         * A duplicate call or unresolved prior effect is rejected. This
         * records uncertainty, not physical execution or a durable receipt.
         */
        public RootControlEffectAttempt beginEffect(RootControlEffectKind kind) {
            requireSupervisorContext("begin root supervisor CONTROL effect");
            return rootSupervisionControl.beginEffect(delivery, kind);
        }

        /**
         * Submit a decision computed outside the ledger. Strict mode only.
         * ACKNOWLEDGE settles the observation; other decisions return a
         * reserved invocation for a trusted executor, without executing it.
         * A decision cannot resolve an earlier uncertain invocation.
         */
        public Optional<RootControlEffectAttempt> submitDecision(RootControlDecision decision) {
            requireSupervisorContext("submit root supervisor CONTROL decision");
            Objects.requireNonNull(decision, "decision");
            if (decision != RootControlDecision.ACKNOWLEDGE) {
                return rootSupervisionControl.submitDecision(delivery, decision);
            }
            if (!settled.compareAndSet(false, true)) {
                throw new IllegalStateException("root CONTROL lease already settled");
            }
            try {
                return rootSupervisionControl.submitDecision(delivery, decision);
            } catch (RuntimeException failure) {
                settled.set(false);
                throw failure;
            }
        }

        /** Exact original invocation identity, including after observation reoffer. */
        public Optional<RootControlEffectAttempt> pendingEffect() {
            requireSupervisorContext("inspect root CONTROL effect");
            return rootSupervisionControl.pendingEffect(delivery);
        }

        /**
         * Trusted host asserts authoritative applied disposition of this
         * exact notice and recovery attempt. Not a network ACK API.
         */
        public void confirmApplied(RootControlEffectAttempt attempt) {
            requireSupervisorContext("confirm applied root CONTROL effect");
            settleReconciliation(attempt, true);
        }

        /**
         * Trusted host asserts nonapplication AND that the old invocation
         * cannot execute or commit later. Timeout is not a fence. The next
         * offer gets a fresh attempt; no physical fencing is implemented here.
         */
        public void confirmFencedNotApplied(RootControlEffectAttempt attempt) {
            requireSupervisorContext("confirm fenced nonapplication of root CONTROL effect");
            settleReconciliation(attempt, false);
        }

        /**
         * Settle STOP using runtime-owned evidence that the exact failed leaf
         * incarnation has already physically retired. Does not initiate STOP,
         * certify a subtree, or attest external resources. The retained ActorRef
         * is authority; a notice/address alone is not. Failed guest turns are
         * allowed, but recorded cleanup failures prevent this proof.
         */
        public void confirmRetiredLeafStop(RootControlEffectAttempt attempt, ActorRef<?> target) {
            requireSupervisorContext("confirm retired leaf STOP");
            requireCallerRuntimeAffinity("confirm retired leaf STOP");
            requireBlockingHostContext("confirm retired leaf STOP");
            Objects.requireNonNull(attempt, "attempt");
            Objects.requireNonNull(target, "target");
            if (attempt.kind() != RootControlEffectKind.STOP
                    || !target.ownedBy(ActorRuntime.this)
                    || target.terminalFailureNotice.get() != notice
                    || target.generation() != notice.generation()
                    || !target.id().equals(notice.actor())) {
                throw new IllegalArgumentException("STOP proof does not match failure incarnation");
            }
            if (target.retirementBarrier.getCount() != 0
                    || !target.physicalLeafRetirementComplete
                    || target.cleanupFailureRecorded.get()) {
                throw new IllegalStateException("no qualified physical leaf retirement");
            }
            // Lane validates the active observation AND original invocation
            // identities atomically; stale settlement cannot consume another.
            settleReconciliation(attempt, true);
        }

        private void settleReconciliation(RootControlEffectAttempt attempt, boolean applied) {
            if (!settled.compareAndSet(false, true)) {
                throw new IllegalStateException("root CONTROL lease already settled");
            }
            try {
                if (applied) rootSupervisionControl.confirmApplied(delivery, attempt);
                else rootSupervisionControl.confirmFencedNotApplied(delivery, attempt);
            } catch (RuntimeException failure) {
                settled.set(false);
                throw failure;
            }
        }

        // Legacy host acknowledgement settles observation delivery only.
        // Strict mode additionally rejects ACK of unresolved effects.
        // It is not evidence of a committed STOP/restart/escalation; no
        // remote execution or acknowledgement adapter may infer it as such.
        public void ack() {
            requireSupervisorContext("ack root supervisor CONTROL");
            if (!settled.compareAndSet(false, true)) {
                throw new IllegalStateException("root CONTROL lease already settled");
            }
            try {
                rootSupervisionControl.ack(delivery);
            } catch (RuntimeException failure) {
                settled.set(false);
                throw failure;
            }
        }

        public void retry() {
            requireSupervisorContext("retry root supervisor CONTROL");
            if (!settled.compareAndSet(false, true)) {
                throw new IllegalStateException("root CONTROL lease already settled");
            }
            try {
                rootSupervisionControl.retry(delivery);
            } catch (RuntimeException failure) {
                settled.set(false);
                throw failure;
            }
        }

        @Override
        public void close() {
            if (settled.get()) return;
            retry();
        }
    }

    /** Host-only nonblocking root supervisor admission with explicit settlement. */
    public Optional<RootControlLease> pollRootSupervisionControl() {
        requireSupervisorContext("poll root supervisor CONTROL events");
        return rootSupervisionControl.pollMapped(RootControlLease::new);
    }

    /**
     * Irreversibly enable strict root settlement on this runtime, even if the
     * ledger is empty. Existing legacy leases must settle before switching.
     * A strict lease must beginEffect before external lifecycle execution;
     * after uncertainty, only explicit trusted reconciliation can clear it.
     * Legacy polling is rejected after the switch.
     */
    public Optional<RootControlLease> pollRootSupervisionControlStrict() {
        requireSupervisorContext("poll strict root supervisor CONTROL events");
        return rootSupervisionControl.pollStrictMapped(RootControlLease::new);
    }

    public ActorControlStats rootSupervisionStats() {
        requireSupervisorContext("inspect root supervisor CONTROL");
        return controlStats(rootSupervisionControl.snapshot(), 0L);
    }

    public ActorRuntimeDiagnostics runtimeDiagnostics() {
        requireSupervisorContext("inspect actor runtime diagnostics");
        return new ActorRuntimeDiagnostics(
                actorCount.get(),
                dispatcherConfig.maxActors(),
                privateMemoryBytes.get(),
                sharedMemoryBytes.get(),
                watchdogOverruns.get(),
                watchdogNoticesDropped.get(),
                carrierBackend(),
                controlStats(rootSupervisionControl.snapshot(), 0L));
    }

    public ActorDiagnostics actorDiagnostics(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor diagnostics");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) throw terminated(ref);
        return actorDiagnostics(cell);
    }

    // Trusted host trace identity permits a payload-free snapshot only.
    Optional<ActorDiagnostics> actorDiagnosticsForTrace(ActorId actorId) {
        requireSupervisorContext("inspect actor diagnostics");
        return Optional.ofNullable(actors.get(Objects.requireNonNull(actorId, "actorId")))
                .map(this::actorDiagnostics);
    }

    private ActorDiagnostics actorDiagnostics(ActorCell<?> cell) {
        ActorRef<?> ref = cell.ref;
        synchronized (cell.lifecycleLock) {
            int queuedUser;
            int queuedContinuations;
            synchronized (cell.mailboxAccountingLock) {
                queuedUser = cell.queuedUserMessages;
                queuedContinuations = cell.queuedContinuations;
            }

            ActorLifecycleState lifecycle;
            if (cell.stopped.get() || cell.sealing || cell.forceKillFenced) {
                lifecycle = ActorLifecycleState.STOPPING;
            } else if (cell.sourceReceiveSuspended) {
                lifecycle = ActorLifecycleState.SUSPENDED;
            } else if (cell.activeTurns != 0 || cell.carrierActive) {
                lifecycle = ActorLifecycleState.RUNNING;
            } else if (cell.scheduled.get()
                    || queuedUser != 0
                    || queuedContinuations != 0
                    || cell.childControl.hasPending()) {
                lifecycle = ActorLifecycleState.RUNNABLE;
            } else if (!ref.readyFuture.isDone()) {
                lifecycle = ActorLifecycleState.STARTING;
            } else {
                lifecycle = ActorLifecycleState.IDLE;
            }

            return new ActorDiagnostics(
                    ref.id(),
                    ref.generation(),
                    cell.kind,
                    cell.parent == null
                            ? Optional.empty()
                            : Optional.of(cell.parent.ref.id()),
                    cell.children.size(),
                    lifecycle,
                    cell.policy.maxMailboxMessages(),
                    queuedUser,
                    queuedContinuations,
                    cell.nextUserMessageSequence,
                    cell.lastProcessedUserMessageSequence,
                    cell.pendingDrains.size(),
                    cell.pendingOperations.size(),
                    cell.sharedMailboxBytes.get(),
                    cell.outputBytes.get(),
                    cell.sourceReceiveSuspended,
                    cell.scheduled.get(),
                    cell.carrierActive,
                    cell.activeTurns,
                    controlStats(
                            cell.childControl.snapshot(),
                            cell.supervisorFairnessYields.get()));
        }
    }

    /**
     * Inspect charged memory for one exact actor incarnation. This method is
     * host/supervisor-only and exposes counters only; it never returns heap
     * handles, payloads, actor state, mailbox values, or native addresses.
     */
    public ActorMemoryDiagnostics actorMemoryDiagnostics(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor memory diagnostics");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) throw terminated(ref);

        synchronized (cell.lifecycleLock) {
            // A lookup before acquiring this lock may race physical retirement.
            // Do not return counters from a finalized or replaced actor cell.
            if (cell.finalized || actors.get(ref.id()) != cell || cell.ref != ref) {
                throw terminated(ref);
            }
            ActorMemorySlice slice = cell.memorySlice;
            return new ActorMemoryDiagnostics(
                    ref.id(),
                    ref.generation(),
                    slice == null ? OptionalLong.empty() : OptionalLong.of(slice.usedBytes()),
                    slice == null ? OptionalLong.empty() : OptionalLong.of(slice.limitBytes()),
                    cell.shardReservedBytes,
                    cell.sharedMailboxBytes.get(),
                    cell.outputBytes.get());
        }
    }

    public ActorControlStats supervisionStatsFor(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor supervisor CONTROL");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) {
            throw new ActorTerminatedException(
                    ref.id(), ref.kind(), null);
        }
        return controlStats(
                cell.childControl.snapshot(),
                cell.supervisorFairnessYields.get());
    }

    private static ActorControlStats controlStats(
            ActorSupervisorControlLane.Snapshot lane,
            long fairnessYields) {
        return new ActorControlStats(
                lane.capacity(),
                lane.reserved(),
                lane.pending(),
                lane.inFlight(),
                lane.published(),
                lane.acknowledged(),
                lane.retried(),
                lane.transferred(),
                lane.reservationRejected(),
                lane.duplicatePublishRejected(),
                fairnessYields);
    }

    private long nextSupervisorControlSequence() {
        long sequence = nextSupervisorControlSequence.getAndIncrement();
        if (sequence <= 0) {
            throw new IllegalStateException(
                    "actor supervisor CONTROL sequence exhausted");
        }
        return sequence;
    }

    /** Total overrun detections, including notices dropped from the bounded queue. */
    public long watchdogOverruns() {
        requireSupervisorContext("inspect actor watchdog overruns");
        return watchdogOverruns.get();
    }

    /** Number of watchdog notices dropped when the bounded host queue was full. */
    public long watchdogNoticesDropped() {
        requireSupervisorContext("inspect dropped actor watchdog notices");
        return watchdogNoticesDropped.get();
    }

    /** Number of recoverable watchdog monitor/observer failures in this JVM. */
    public long watchdogObserverFailures() {
        requireSupervisorContext("inspect watchdog observer failures");
        return ActorTurnWatchdog.observerFailures();
    }

    /** Host-only nonblocking drain: actor code cannot steal another actor's diagnostics. */
    public Optional<WatchdogNotice> pollWatchdogNotice() {
        requireSupervisorContext("drain actor watchdog notices");
        return Optional.ofNullable(watchdogNotices.poll());
    }

    /** Indicates a request, not a safe or completed suspension. */
    public boolean watchdogPreemptionRequested() {
        ActorCell<?> cell = currentActor.get();
        ActorTurnWatchdog.Lease lease = cell == null ? null : cell.watchdogLease;
        return lease != null && lease.preemptionRequested();
    }

    private void recordWatchdogOverrun(ActorCell<?> cell, ActorTurnWatchdog.Lease lease) {
        long now = System.nanoTime();
        watchdogOverruns.incrementAndGet();
        if (!watchdogNotices.offer(new WatchdogNotice(
                cell.ref.id(), cell.kind,
                lease.elapsedNanos(now), lease.sinceCheckpointNanos(now)))) {
            watchdogNoticesDropped.incrementAndGet();
        }
    }

    /**
     * Physical carrier implementation currently backing actor turns.
     *
     * <p>This is diagnostic/control-plane information only. Actor identity is
     * never carrier identity and source semantics do not depend on this value.</p>
     */
    public CarrierBackend carrierBackend() {
        return usesNativeCarriers(privateDispatcher)
                && usesNativeCarriers(sharedDispatcher)
                && usesNativeCarriers(untrustedDispatcher)
                ? CarrierBackend.NATIVE_PTHREAD
                : CarrierBackend.JVM_THREAD_POOL;
    }


    /**
     * A Java memory quota or direct ByteBuffer does NOT provide an independent
     * garbage collector or a separate Graal execution isolate.
     */
    public record ActorHeapStatus(
            ActorKind kind,
            boolean actorOwnedMemorySlice,
            boolean canAllocateOwnerCheckedDirectMemory,
            boolean independentOfParentContextHeap,
            boolean independentlyCollectable) {
        public ActorHeapStatus {
            Objects.requireNonNull(kind, "kind");
            if (independentlyCollectable && !independentOfParentContextHeap) {
                throw new IllegalArgumentException(
                        "independent actor GC requires a physically independent heap");
            }
        }
    }

    /**
     * Production admission cannot route a host ActorRuntime into an independent
     * VM/process. The older spawnUntrusted compatibility API remains available
     * for bootstrap testing but cannot satisfy this placement requirement.
     */
    public <M> ActorRef<M> spawnWithHeapPlacement(
            ActorKind kind,
            IsolatePolicy policy,
            ActorHeapPlacement placement,
            BehaviorFactory<M> factory) {
        requireSupervisorContext("admit actor heap placement");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(placement, "placement");
        Objects.requireNonNull(factory, "factory");
        if (placement != ActorHeapPlacement.ACTOR_ARENA) {
            throw new IllegalStateException(
                    "required " + placement + " backend is not attached to this "
                    + "ActorRuntime; route via a verified Graal isolate or process");
        }
        if (kind == ActorKind.UNTRUSTED) {
            throw new SecurityException(
                    "untrusted actors cannot use host ACTOR_ARENA placement; "
                    + "route to a verified sandboxed VM_ISOLATE or PROCESS_ISOLATE");
        }
        return spawn(kind, policy, factory);
    }

    /** Host-supervisor inspection of actual backing, never inferred from ActorKind. */
    public ActorHeapStatus heapStatusFor(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor heap isolation");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException("ActorRef belongs to another runtime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) {
            throw new IllegalStateException("actor was not found or has finalized");
        }
        boolean ownerCheckedRegion = cell.memorySlice != null;
        return new ActorHeapStatus(
                cell.kind, ownerCheckedRegion, ownerCheckedRegion, false, false);
    }

    public enum ActorHeapBacking {
        OWNER_CHECKED_REGION,
        DETERMINISTIC_NATIVE_ARENA,
        INDEPENDENT_GRAAL_ISOLATE,
        ISOLATED_PROCESS
    }

    /**
     * Reject physical isolation requirements that this actor runtime cannot
     * prove. A future router must check the actual backend at admission.
     */
    public void requireActorHeapBacking(ActorRef<?> ref, ActorHeapBacking backing) {
        Objects.requireNonNull(backing, "backing");
        ActorHeapStatus status = heapStatusFor(ref);
        if (backing == ActorHeapBacking.OWNER_CHECKED_REGION) {
            if (!status.actorOwnedMemorySlice()) {
                throw new IllegalStateException("actor has no owner-checked region");
            }
            return;
        }
        throw new IllegalStateException("actor heap backing " + backing
                + " is not implemented by the bootstrap ActorRuntime: "
                + "native reclamation and physical isolate placement require "
                + "verified backend routing");
    }

    public void requireIndependentGcHeap(ActorRef<?> ref) {
        if (!heapStatusFor(ref).independentlyCollectable()) {
            throw new IllegalStateException(
                    "actor requires an independent physical GC heap; "
                    + "the current JVM ActorRuntime provides only actor-local "
                    + "ownership/quota boundaries, not an independent collector");
        }
    }

    /** Placement is not a separate-heap guarantee. CPU -1 means no hard binding. */
    public record ActorPlacement(int lane, int cpu, String affinity) { }

    public Optional<ActorPlacement> placementFor(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor placement");
        Objects.requireNonNull(ref);
        if (!ref.ownedBy(this)) throw new IllegalArgumentException("ActorRef belongs to another runtime");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) return Optional.empty();
        if (cell.ownPool != null) {
            int cpu = cell.ownPool.cpu();
            return Optional.of(new ActorPlacement(0, cpu, cpu < 0 ? "own" : "cpu"));
        }
        if (dispatcherFor(cell.kind) instanceof ActorAffinityDispatcher lanes) {
            int cpu = lanes.cpuForLane(cell.dispatchLane);
            return Optional.of(new ActorPlacement(cell.dispatchLane, cpu, cpu < 0 ? "lane" : "cpu"));
        }
        return Optional.of(new ActorPlacement(-1, -1, "none"));
    }

    /**
     * Installs a host-owned hook invoked exactly once when an actor execution
     * domain is retired. Guest code cannot mutate this hook.
     */
    public void setActorExitHook(Consumer<Object> actorExitHook) {
        requireSupervisorContext("install actor exit hook");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        this.actorExitHook = Objects.requireNonNull(actorExitHook, "actorExitHook");
    }

    /**
     * Install before admitting actors. This gate executes BEFORE the actor
     * memory slice closes (unlike the best-effort actorExitHook).
     */
    public void setNativeIoLoanRetirementGate(
            java.util.function.Predicate<ActorId> gate) {
        requireSupervisorContext("install native I/O retirement gate");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        nativeIoLoanRetired = Objects.requireNonNull(gate);
    }

    /**
     * Trusted host driver enrollment, before acquiring/publishing a resource.
     * This initial profile deliberately disallows post-STOP enrollment.
     * No guest-facing API exports the receipt authority.
     */
    ActorPhysicalRetirementRegistry.Receipt registerHostPhysicalResource(
            ActorRef<?> owner, ActorPhysicalRetirementRegistry.Kind kind) {
        requireSupervisorContext("register host physical resource");
        requireCallerRuntimeAffinity("register host physical resource");
        requireBlockingHostContext("register host physical resource");
        Objects.requireNonNull(owner);
        Objects.requireNonNull(kind);
        if (!owner.ownedBy(this)) throw new IllegalArgumentException("foreign resource owner");
        ActorCell<?> cell = actors.get(owner.id());
        if (cell == null || cell.ref != owner) throw terminated(owner);
        synchronized (cell.lifecycleLock) {
            if (closed.get() || cell.stopped.get() || cell.finalized
                    || actors.get(owner.id()) != cell) throw terminated(owner);
            if (cell.physicalResources == null)
                cell.physicalResources = new ActorPhysicalRetirementRegistry(
                        ActorPhysicalRetirementRegistry.MAX_PENDING);
            return cell.physicalResources.register(kind);
        }
    }

    /** Preflight before a synchronous driver mutates the physical resource. */
    void requirePhysicalResourceSettlementContext() {
        requireSupervisorContext("settle host physical resource");
        requireCallerRuntimeAffinity("settle host physical resource");
        requireBlockingHostContext("settle host physical resource");
    }

    /**
     * Called by the trusted host observer AFTER the physical close/worker
     * exit, never as a logical cancellation or from the still-live callback.
     * A non-null release failure quarantines the incarnation. No new
     * enrollment is permitted after STOP, but settlement remains possible
     * during runtime shutdown. This is not automatic driver instrumentation.
     */
    boolean settleHostPhysicalResource(ActorRef<?> owner,
            ActorPhysicalRetirementRegistry.Receipt receipt, Throwable releaseFailure) {
        requirePhysicalResourceSettlementContext();
        Objects.requireNonNull(owner);
        Objects.requireNonNull(receipt);
        if (!owner.ownedBy(this)) throw new IllegalArgumentException("foreign resource owner");
        ActorCell<?> cell = actors.get(owner.id());
        if (cell == null || cell.ref != owner) return false;
        final boolean settled;
        synchronized (cell.lifecycleLock) {
            if (cell.finalized || actors.get(owner.id()) != cell || cell.physicalResources == null)
                return false;
            settled = cell.physicalResources.settle(receipt, releaseFailure);
            if (cell.stopped.get()) cell.finalizeStopLocked();
            cell.lifecycleLock.notifyAll();
        }
        cell.completeFinalizationOutsideLock();
        return settled;
    }

    /**
     * Runtime-only ordinary data-I/O admission. Capture the physical ActorCell
     * before publishing work, never recover authority from a numeric ID.
     * Already STOPPED cleanup turns retain the existing native-loan gate;
     * this initial profile does not introduce new post-STOP receipt admission.
     * The returned settlement closure belongs to the native operation only.
     */
    java.util.function.Consumer<Throwable> enrollCurrentNativePhysicalOperation() {
        requireCallerRuntimeAffinity("enroll native physical data operation");
        ActorCell<?> cell = currentActor.get();
        if (cell == null || currentActorRuntime() != this
                || !currentThreadOwnsActorExecutionLease()) {
            throw new IllegalStateException("native data receipt requires the actor carrier");
        }
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get()) return null;
            if (closed.get() || cell.finalized || actors.get(cell.ref.id()) != cell)
                throw terminated(cell.ref);
            if (cell.physicalResources == null)
                cell.physicalResources = new ActorPhysicalRetirementRegistry(
                        ActorPhysicalRetirementRegistry.MAX_PENDING);
            var receipt = cell.physicalResources.register(ActorPhysicalRetirementRegistry.Kind.NATIVE_IO);
            return failure -> {
                synchronized (cell.lifecycleLock) {
                    // The exact cell and receipt are captured at admission.
                    if (cell.finalized || actors.get(cell.ref.id()) != cell)
                        throw new IllegalStateException("native receipt after actor retirement");
                    boolean settled = cell.physicalResources.settle(receipt, failure);
                    if (failure == null && !settled)
                        throw new IllegalStateException("native physical receipt not accepted");
                    if (cell.stopped.get()) cell.finalizeStopLocked();
                    cell.lifecycleLock.notifyAll();
                }
                cell.completeFinalizationOutsideLock();
            };
        }
    }

    /** Wake an already-stopping actor when its final native loan retires. */
    void onNativeIoLoanRetired(ActorId id) {
        ActorCell<?> cell = actors.get(Objects.requireNonNull(id));
        if (cell == null) return;
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get() && !cell.finalized) cell.finalizeStopLocked();
            cell.lifecycleLock.notifyAll();
        }
        cell.completeFinalizationOutsideLock();
    }

    /**
     * Install force-cancellation authority from an outer isolate/sandbox
     * manager. Guest actor code cannot install or replace this hook.
     */
    public void setForceCancellationHook(
            BiPredicate<ActorId, Object> forceCancellationHook) {
        requireNoForceCancellationHookReentry("install force-cancellation authority");
        requireSupervisorContext("install force-cancellation authority");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        BiPredicate<ActorId, Object> leafHook =
                Objects.requireNonNull(
                        forceCancellationHook, "forceCancellationHook");
        this.forceCancellationHook = request -> {
            if (request.targets().size() != 1) return false;
            IsolationTarget target = request.targets().getFirst();
            return leafHook.test(
                    target.actorId(),
                    target.executionDomain());
        };
    }

    /**
     * Install host/VM authority that can revoke a complete structured actor
     * subtree atomically. A false result or exception leaves the subtree fenced
     * only temporarily; all fences are released and queued work may resume.
     */
    public void setForceCancellationTreeHook(
            ForceCancellationHook forceCancellationHook) {
        requireNoForceCancellationHookReentry(
                "install force-cancellation tree authority");
        requireSupervisorContext(
                "install force-cancellation tree authority");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        this.forceCancellationHook =
                Objects.requireNonNull(
                        forceCancellationHook,
                        "forceCancellationHook");
    }

    public int actorCount() { return actorCount.get(); }

    /**
     * Detached, host-only actor observation. Each entry is a bounded, weakly
     * consistent observation, NOT a state snapshot or a scheduler safepoint.
     * No actor-owned guest state, pointer, task, or mutable handle is exported.
     */
    public record DevtoolsActorInfo(
            String actorId, String parentActorId, String kind,
            long generation, String lifecycle, int mailboxPending) { }

    private DevtoolsActorInfo devtoolsActorInfo(ActorCell<?> cell) {
        synchronized (cell.lifecycleLock) {
            if (cell.finalized || actors.get(cell.ref.id()) != cell) return null;
        }
        int pending;
        synchronized (cell.mailboxAccountingLock) {
            pending = cell.queuedUserMessages;
        }
        return new DevtoolsActorInfo(
                cell.ref.id().value().toString(),
                cell.parent == null ? "" : cell.parent.ref.id().value().toString(),
                cell.kind.name(), cell.ref.generation(),
                cell.stopped.get() ? "STOPPING" : "ALIVE", pending);
    }

    /** This returns at most 64 non-sensitive descriptors; no pagination promise. */
    public List<DevtoolsActorInfo> devtoolsListActors(int limit) {
        requireSupervisorContext("inspect actor descriptors");
        if (limit < 1 || limit > 64) {
            throw new IllegalArgumentException("actor inspection limit must be 1..64");
        }
        ArrayList<DevtoolsActorInfo> result = new ArrayList<>(limit);
        for (ActorCell<?> cell : actors.values()) {
            DevtoolsActorInfo info = devtoolsActorInfo(cell);
            if (info != null) result.add(info);
            if (result.size() >= limit) break;
        }
        return List.copyOf(result);
    }

    /** Lookup is by runtime-owned identity, never by guest object reference. */
    public Optional<DevtoolsActorInfo> devtoolsInspectActor(String actorId) {
        requireSupervisorContext("inspect one actor descriptor");
        Objects.requireNonNull(actorId, "actorId");
        final UUID uuid;
        try {
            uuid = UUID.fromString(actorId);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        ActorCell<?> cell = actors.get(new ActorId(uuid));
        return cell == null ? Optional.empty()
                : Optional.ofNullable(devtoolsActorInfo(cell));
    }


    /**
     * Compiler/runtime hook for fair static-select sites.
     *
     * <p>The immutable select-site identity may live in the shared code image,
     * but its mutable fairness cursor is actor-owned. This prevents shared,
     * private, and untrusted actors executing the same AST from mutating one
     * hidden cross-actor scheduler counter.</p>
     */
    public long nextActorLocalSelectTicket(Object selectSite) {
        return actorLocalSelectCursor(selectSite).advanceLegacyTicket();
    }

    /** Host/compiler-only cursor for an admitted actor incarnation. */
    public ChannelRuntime.StaticSiteCursor actorLocalSelectCursor(Object selectSite) {
        Objects.requireNonNull(selectSite, "selectSite");
        requireCallerRuntimeAffinity("access actor-local select fairness");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "actor-local select fairness is only available during an actor turn");
        }
        return cell.staticSelectCursor(selectSite);
    }

    /**
     * Package-private proof hook for the explicitly whitelisted immutable code
     * image attached to one actor. The actor never receives ambient access to
     * the process code store; only this exact handle is exposed through its
     * ActorContext.
     */
    Optional<SharedCodeImageStore.CodeImage> codeImageFor(ActorRef<?> ref) {
        requireSupervisorContext("inspect actor code image");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        return cell == null ? Optional.empty() : Optional.ofNullable(cell.codeImage);
    }

    /** The code that the calling actor turn runs, or null outside one. */
    SharedCodeImageStore.CodeImage currentCodeImage() {
        ActorCell<?> cell = currentActor.get();
        return cell == null ? null : cell.codeImage;
    }

    UUID directorInventoryBoot() {
        requireSupervisorContext("read Director inventory identity");
        return runtimeInstanceId;
    }

    DirectorInventory.Snapshot directorInventory(ActorRef<?> supervisor, ActorId target,
                                                 long generation) {
        requireSupervisorContext("read Director inventory");
        ActorCell<?> parent = supervisor.ownedBy(this) ? actors.get(supervisor.id()) : null;
        ActorCell<?> child = actors.get(target);
        if (parent == null) throw DirectorInventory.Rejected.UNAVAILABLE.failure();
        if (child == null || child.parent != parent) {
            throw DirectorInventory.Rejected.UNKNOWN_CHILD.failure();
        }
        if (child.ref.generation() != generation) {
            throw DirectorInventory.Rejected.STALE_ACTOR.failure();
        }

        SupervisorStrategy.Inventory inventory = directorChildren(parent, supervisor);
        if (inventory.children().stream().noneMatch(entry -> entry.ref() == child.ref)) {
            throw DirectorInventory.Rejected.UNKNOWN_CHILD.failure();
        }
        ActorCodeExecutor executor;
        SharedCodeImageStore.CodeImage image;
        long revision;
        synchronized (child.lifecycleLock) {
            requireDirectorActorReady(child);
            executor = child.codeExecutor;
            image = child.codeImage;
            revision = child.codeGeneration;
            if (executor == null || image == null || !image.identity().isActive()
                    || revision <= 0 || revision == Long.MAX_VALUE) {
                throw DirectorInventory.Rejected.UNAVAILABLE.failure();
            }
        }
        // Artifact description can call into the compiler. Keep it outside
        // lifecycle monitors and verify the observed generation again.
        SourceUpgradeIdentity identity;
        try {
            identity = executor.upgradeIdentity(child.codeActorType);
        } catch (RuntimeException unsupported) {
            throw DirectorInventory.Rejected.UNAVAILABLE.failure();
        }
        DirectorInventory.Image description = DirectorInventory.Image.describe(identity, child.policy);
        synchronized (child.lifecycleLock) {
            requireDirectorActorReady(child);
            if (child.codeGeneration != revision || child.codeExecutor != executor
                    || child.codeImage != image || !image.identity().isActive()) {
                throw DirectorInventory.Rejected.UNAVAILABLE.failure();
            }
        }
        if (directorChildren(parent, supervisor) != inventory) {
            throw DirectorInventory.Rejected.UNAVAILABLE.failure();
        }
        return new DirectorInventory.Snapshot(revision, description, inventory);
    }

    private SupervisorStrategy.Inventory directorChildren(ActorCell<?> cell, ActorRef<?> supervisor) {
        synchronized (cell.lifecycleLock) {
            requireDirectorActorReady(cell);
            if (cell.ref == supervisor && cell.behavior instanceof SupervisorStrategy.Supervisor<?> director) {
                SupervisorStrategy.Inventory inventory = director.inventory();
                if (inventory != null) return inventory;
            }
            throw DirectorInventory.Rejected.UNAVAILABLE.failure();
        }
    }

    private void requireDirectorActorReady(ActorCell<?> cell) {
        if (closed.get() || cell.stopped.get() || cell.finalized || cell.sealing
                || cell.forceKillFenced || actors.get(cell.ref.id()) != cell
                || !cell.ref.readyFuture.isDone() || cell.ref.readyFuture.isCompletedExceptionally()) {
            throw DirectorInventory.Rejected.UNAVAILABLE.failure();
        }
    }

    /** Package-private proof hook: mailbox transport is the runtime Channel<T>. */
    boolean mailboxUsesChannelTransport(ActorRef<?> ref) {
        requireSupervisorContext("inspect mailbox transport");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        return cell != null
                && cell.mailbox instanceof ChannelRuntime.Channel<?>
                && cell.continuationMailbox instanceof ChannelRuntime.Channel<?>;
    }

    public long privateMemoryBytes() { return privateMemoryBytes.get(); }
    public long sharedMemoryBytes() { return sharedMemoryBytes.get(); }
    public long actorMemoryBytes() { return privateMemoryBytes.get() + sharedMemoryBytes.get(); }

    /**
     * Logical actor-confined memory slice for one private actor.
     *
     * This is independent of carrier threads. Mailbox payloads and persistent
     * actor-state allocations share one budget. The current JVM backend uses
     * accounting plus alias isolation; a native/polyglot-isolate backend can map
     * this same contract to a physically separate heap/arena.
     */
    public final class ActorMemorySlice implements AutoCloseable {
        private final ActorId owner;
        private final long limitBytes;
        private final ActorChargeLedger actorChargeLedger;
        private final AtomicLong usedBytes = new AtomicLong();
        private final AtomicBoolean sliceClosed = new AtomicBoolean();
        // Guarded by this monitor. Logical close is irreversible, but a
        // pre-effect ledger refund failure must retain a retryable debt.
        private long bulkRefundDebt;
        private boolean bulkCleanupComplete;
        private final Set<PrivateMemoryBlock> blocks = ConcurrentHashMap.newKeySet();
        /** Closed with the owner slice; outstanding host leases defer payload drops. */
        private final Set<ActorOwnedGraphArena<?>> ownedGraphs = ConcurrentHashMap.newKeySet();
        private final Set<PrivateLinearArena> linearArenas = ConcurrentHashMap.newKeySet();

        private ActorMemorySlice(ActorId owner, long limitBytes, ActorChargeLedger actorChargeLedger) {
            this.owner = Objects.requireNonNull(owner);
            this.limitBytes = limitBytes;
            this.actorChargeLedger = Objects.requireNonNull(actorChargeLedger);
        }

        public ActorId owner() { return owner; }
        public long limitBytes() { return limitBytes; }
        public long usedBytes() { return usedBytes.get(); }
        public long remainingBytes() { return actorChargeLedger.remaining(); }
        public boolean closed() { return sliceClosed.get(); }

        /**
         * Reserve persistent private-actor heap. Compiler/interpreter lowering
         * should retain the reservation for as long as the state allocation is
         * live and close it when that allocation dies.
         */
        public MemoryReservation reserveHeap(long bytes) {
            requireCurrentOwner();
            return reserve(bytes, "private actor heap");
        }

        /**
         * Bounded host-managed graph with owner-checked handles and non-owning
         * links. This is NOT source-heap lowering or physical GC isolation.
         * Initially available only to PRIVATE and UNTRUSTED actors.
         */
        public <T extends AutoCloseable> ActorOwnedGraphArena<T> newGraphArena(
                int maxNodes, int maxEdgesPerNode) {
            requireCurrentOwner();
            long metadataBytes = ActorOwnedGraphArena.estimatedMetadataBytes(
                    maxNodes, maxEdgesPerNode);
            synchronized (this) {
                if (sliceClosed.get()) throw new IllegalStateException("actor heap retired");
                MemoryReservation reservation = reserve(metadataBytes, "actor graph metadata");
                try {
                    ActorOwnedGraphArena<T> graph = new ActorOwnedGraphArena<>(
                            maxNodes, maxEdgesPerNode, this::requireCurrentOwner,
                            retired -> {
                                ownedGraphs.remove(retired);
                                // Once the slice is closed its bulk refund owns
                                // the charge. release() itself is a synchronized
                                // no-op after close; avoid a second refund.
                                reservation.close();
                            });
                    ownedGraphs.add(graph);
                    return graph;
                } catch (RuntimeException | Error failure) {
                    reservation.close();
                    throw failure;
                }
            }
        }

        /**
         * Allocate actor-confined direct memory. The raw ByteBuffer is never
         * exposed; all reads/writes verify the owning ActorId. This gives
         * compiler-lowered private actor state a genuinely unshared backing
         * region while actors remain multiplexed over carrier threads.
         */
        public PrivateMemoryBlock allocatePrivateBytes(int bytes) {
            requireCurrentOwner();
            if (bytes < 0) throw new IllegalArgumentException("private memory block size cannot be negative");
            MemoryReservation reservation = reserve(bytes, "private actor direct heap");
            try {
                PrivateMemoryBlock block = new PrivateMemoryBlock(this, reservation, bytes);
                blocks.add(block);
                return block;
            } catch (RuntimeException | Error failure) {
                reservation.close();
                throw failure;
            }
        }

        /**
         * Allocate one persistent direct arena for compiler-lowered guest
         * objects. Per-object handles are primitive longs and reuse this
         * backing instead of allocating one ByteBuffer per guest object.
         */
        public PrivateLinearArena allocateLinearArena(int bytes, int slots) {
            requireCurrentOwner();
            if (bytes <= 0) throw new IllegalArgumentException("linear arena byte capacity must be positive");
            if (slots <= 0) throw new IllegalArgumentException("linear arena slot capacity must be positive");
            // Charge the slot metadata too: it is JVM heap this actor caused, and
            // uncharged it lets a one-byte arena hold megabytes of metadata.
            long charged = Math.addExact((long) bytes,
                    Math.multiplyExact((long) slots, (long) ActorLinearArena.METADATA_BYTES_PER_SLOT));
            MemoryReservation reservation = reserve(charged, "private actor linear arena");
            try {
                PrivateLinearArena arena = new PrivateLinearArena(this, reservation, bytes, slots);
                linearArenas.add(arena);
                return arena;
            } catch (RuntimeException | Error failure) {
                reservation.close();
                throw failure;
            }
        }

        private MemoryReservation reserveMailbox(Object isolatedMessage) {
            return reserve(estimateFrozenBytes(isolatedMessage), "private actor mailbox");
        }

        private MemoryReservation reserve(long bytes, String purpose) {
            return reserve(bytes, purpose, n -> reservePrivateRuntimeBytes(n, owner, purpose));
        }

        /** {@code charge} takes the bytes from the runtime budget; it does nothing when they already are. */
        private synchronized MemoryReservation reserve(long bytes, String purpose, LongConsumer charge) {
            if (bytes < 0) throw new IllegalArgumentException("memory reservation cannot be negative");
            if (sliceClosed.get()) throw new IllegalStateException("private actor memory slice is closed");
            if (bytes == 0) return new MemoryReservation(this, 0);

            long current = usedBytes.get();
            long next;
            try {
                next = Math.addExact(current, bytes);
            } catch (ArithmeticException overflow) {
                throw new IllegalStateException(purpose + " accounting overflow");
            }
            if (next > limitBytes) {
                throw new IllegalStateException(purpose + " limit exceeded for " + owner
                        + ": requested=" + bytes + " used=" + current + " limit=" + limitBytes);
            }

            MemoryReservation reservation = new MemoryReservation(this, bytes);
            try {
                actorChargeLedger.reserve(ActorChargeLedger.Kind.SLICE, bytes, charge);
            } catch (IllegalStateException exceeded) {
                throw new IllegalStateException(purpose + " limit exceeded for " + owner
                        + ": " + exceeded.getMessage(), exceeded);
            }
            usedBytes.set(next);
            return reservation;
        }

        private void requireCurrentOwner() {
            ActorCell<?> cell = currentActor.get();
            if (sliceClosed.get() || cell == null || !isPrivateKind(cell.kind)
                    || !cell.ref.id().equals(owner)) {
                throw new IllegalStateException(
                        "private actor memory slice may only be accessed by its live owning actor");
            }
        }

        private synchronized void release(long bytes) {
            if (bytes == 0 || sliceClosed.get()) return;
            long remaining = usedBytes.addAndGet(-bytes);
            if (remaining < 0) {
                usedBytes.addAndGet(bytes);
                throw new IllegalStateException("private actor memory accounting underflow for " + owner);
            }
            try {
                actorChargeLedger.release(ActorChargeLedger.Kind.SLICE, bytes,
                        n -> releasePrivateRuntimeBytes(n, owner));
            } catch (RuntimeException failure) {
                usedBytes.addAndGet(bytes);
                throw failure;
            }
        }

        @Override
        public void close() {
            final List<ActorOwnedGraphArena<?>> graphs;
            final List<PrivateMemoryBlock> ownedBlocks;
            final List<PrivateLinearArena> ownedArenas;
            synchronized (this) {
                if (!sliceClosed.compareAndSet(false, true)) {
                    // An overlapping close during cleanup remains a no-op.
                    // A later close may retry the exact outstanding refund.
                    if (bulkCleanupComplete) settleBulkRefund();
                    return;
                }
                graphs = List.copyOf(ownedGraphs);
                ownedGraphs.clear();
                ownedBlocks = List.copyOf(blocks);
                blocks.clear();
                ownedArenas = List.copyOf(linearArenas);
                linearArenas.clear();
                bulkRefundDebt = usedBytes.getAndSet(0);
            }
            // Do not hold the slice monitor while invoking graph drop hooks:
            // graph.close() can invoke a reservation refund through this slice.
            Throwable failure = null;
            for (ActorOwnedGraphArena<?> graph : graphs) {
                try { graph.retireFromActor(); }
                catch (Throwable problem) { failure = recordTeardownFailure(failure, problem); }
            }
            for (PrivateMemoryBlock block : ownedBlocks) {
                try { block.invalidateFromSlice(); }
                catch (Throwable problem) { failure = recordTeardownFailure(failure, problem); }
            }
            for (PrivateLinearArena arena : ownedArenas) {
                try { arena.invalidateFromSlice(); }
                catch (Throwable problem) { failure = recordTeardownFailure(failure, problem); }
            }
            try {
                synchronized (this) {
                    bulkCleanupComplete = true;
                    settleBulkRefund();
                }
            } catch (Throwable problem) {
                failure = recordTeardownFailure(failure, problem);
            }
            if (failure instanceof Error fatal) throw fatal;
            if (failure instanceof RuntimeException problem) throw problem;
            if (failure != null) throw new IllegalStateException("actor slice retirement failed", failure);
        }

        /** Called only under the slice monitor, after the original cleanup pass.
         * The existing ledger callback rejects underflow before mutating balances.
         * A successful return consumes the debt; a pre-effect rejection retains it.
         * This does not retry physical cleanup or promise post-effect recovery.
         */
        private void settleBulkRefund() {
            if (bulkRefundDebt == 0) return;
            actorChargeLedger.release(ActorChargeLedger.Kind.SLICE, bulkRefundDebt,
                    n -> releasePrivateRuntimeBytes(n, owner));
            bulkRefundDebt = 0;
        }

        private static Throwable recordTeardownFailure(Throwable previous, Throwable next) {
            if (previous == null) return next;
            boolean oldFatal = previous instanceof VirtualMachineError
                    || previous instanceof ThreadDeath;
            boolean newFatal = next instanceof VirtualMachineError
                    || next instanceof ThreadDeath;
            if (newFatal && !oldFatal) {
                next.addSuppressed(previous);
                return next;
            }
            if (previous != next) previous.addSuppressed(next);
            return previous;
        }

        private void unregister(PrivateMemoryBlock block) {
            blocks.remove(block);
        }

        private void unregister(PrivateLinearArena arena) {
            linearArenas.remove(arena);
        }
    }

    /**
     * Owner-checked direct memory owned by exactly one private actor.
     *
     * No mutable buffer reference escapes this wrapper. Closing the block or
     * terminating the actor overwrites the entire region before invalidation.
     */
    public final class PrivateMemoryBlock implements AutoCloseable {
        private final ActorMemorySlice slice;
        private final MemoryReservation reservation;
        private final int capacity;
        private volatile ByteBuffer memory;
        private final AtomicBoolean blockClosed = new AtomicBoolean();

        private PrivateMemoryBlock(
                ActorMemorySlice slice,
                MemoryReservation reservation,
                int bytes) {
            this.slice = Objects.requireNonNull(slice);
            this.reservation = Objects.requireNonNull(reservation);
            this.capacity = bytes;
            this.memory = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        public int capacity() { return capacity; }
        public ActorId owner() { return slice.owner(); }
        public boolean closed() { return blockClosed.get(); }

        public byte readByte(int index) {
            return openMemory().get(index);
        }

        public void writeByte(int index, byte value) {
            openMemory().put(index, value);
        }

        public int readInt(int index) {
            return openMemory().getInt(index);
        }

        public void writeInt(int index, int value) {
            openMemory().putInt(index, value);
        }

        public long readLong(int index) {
            return openMemory().getLong(index);
        }

        public void writeLong(int index, long value) {
            openMemory().putLong(index, value);
        }

        public double readDouble(int index) {
            return openMemory().getDouble(index);
        }

        public void writeDouble(int index, double value) {
            openMemory().putDouble(index, value);
        }

        public byte[] copyOut() {
            ByteBuffer live = openMemory();
            byte[] out = new byte[capacity];
            ByteBuffer duplicate = live.duplicate();
            duplicate.clear();
            duplicate.get(out);
            return out;
        }

        public void copyIn(byte[] bytes) {
            Objects.requireNonNull(bytes);
            ByteBuffer live = openMemory();
            if (bytes.length != capacity) {
                throw new IllegalArgumentException(
                        "private memory copy size mismatch: expected " + capacity
                                + " bytes but got " + bytes.length);
            }
            ByteBuffer duplicate = live.duplicate();
            duplicate.clear();
            duplicate.put(bytes);
        }

        private ByteBuffer openMemory() {
            if (blockClosed.get() || slice.closed()) {
                throw new IllegalStateException("private actor memory block is closed");
            }
            slice.requireCurrentOwner();
            ByteBuffer live = memory;
            if (live == null) throw new IllegalStateException("private actor memory block is closed");
            return live;
        }

        private void zeroAndDetachMemory() {
            ByteBuffer live = memory;
            if (live == null) return;
            ByteBuffer duplicate = live.duplicate();
            duplicate.clear();
            while (duplicate.hasRemaining()) duplicate.put((byte) 0);
            memory = null;
        }

        private void invalidateFromSlice() {
            if (!blockClosed.compareAndSet(false, true)) return;
            zeroAndDetachMemory();
        }

        @Override
        public void close() {
            openMemory(); // owner + liveness check before invalidation
            if (!blockClosed.compareAndSet(false, true)) return;
            zeroAndDetachMemory();
            slice.unregister(this);
            reservation.close();
        }
    }

    /**
     * Actor-owner-checked facade over a persistent low-GC linear arena.
     * Retaining this facade after actor finalization cannot retain its direct
     * ByteBuffer: close/invalidation severs the underlying arena reference.
     */
    public final class PrivateLinearArena implements AutoCloseable {
        private final ActorMemorySlice slice;
        private final MemoryReservation reservation;
        private final AtomicBoolean arenaClosed = new AtomicBoolean();
        private volatile ActorLinearArena arena;

        private PrivateLinearArena(
                ActorMemorySlice slice,
                MemoryReservation reservation,
                int bytes,
                int slots) {
            this.slice = Objects.requireNonNull(slice);
            this.reservation = Objects.requireNonNull(reservation);
            this.arena = new ActorLinearArena(bytes, slots);
        }

        public ActorId owner() { return slice.owner(); }
        public boolean closed() { return arenaClosed.get(); }
        public int capacityBytes() { return openArena().capacityBytes(); }
        public int usedBytes() { return openArena().usedBytes(); }
        public int liveAllocations() { return openArena().liveAllocations(); }

        public long allocate(int bytes, int alignment) {
            return openArena().allocate(bytes, alignment);
        }

        public long allocate(int bytes) {
            return openArena().allocate(bytes);
        }

        public long cleanupMark() {
            return openArena().cleanupMark();
        }

        public long allocateOwned(int bytes, int alignment) {
            return openArena().allocateOwned(bytes, alignment);
        }

        public long allocateOwned(int bytes) {
            return openArena().allocateOwned(bytes);
        }

        public boolean releaseOwned(long handle) {
            return openArena().releaseOwned(handle);
        }

        public boolean adoptOwned(long handle) {
            return openArena().adoptOwned(handle);
        }

        public boolean dropOwned(long handle) {
            return openArena().dropOwned(handle);
        }

        public boolean cleanupTo(long mark) {
            return openArena().cleanupTo(mark);
        }

        public boolean remove(long handle) {
            return openArena().remove(handle);
        }

        public boolean putLong(long handle, int offset, long value) {
            return openArena().putLong(handle, offset, value);
        }

        public long getLong(long handle, int offset) {
            return openArena().getLong(handle, offset);
        }

        public boolean putByte(long handle, int offset, byte value) {
            return openArena().putByte(handle, offset, value);
        }

        public byte getByte(long handle, int offset) {
            return openArena().getByte(handle, offset);
        }

        private ActorLinearArena openArena() {
            if (arenaClosed.get() || slice.closed()) {
                throw new IllegalStateException("private actor linear arena is closed");
            }
            slice.requireCurrentOwner();
            ActorLinearArena live = arena;
            if (live == null) throw new IllegalStateException("private actor linear arena is closed");
            return live;
        }

        private void invalidateFromSlice() {
            if (!arenaClosed.compareAndSet(false, true)) return;
            ActorLinearArena live = arena;
            arena = null;
            if (live != null) live.close();
        }

        @Override
        public void close() {
            if (arenaClosed.get()) return;
            slice.requireCurrentOwner();
            if (!arenaClosed.compareAndSet(false, true)) return;
            ActorLinearArena live = arena;
            arena = null;
            if (live != null) live.close();
            slice.unregister(this);
            reservation.close();
        }
    }

    public final class MemoryReservation implements AutoCloseable {
        private final ActorMemorySlice slice;
        private final long bytes;
        private final AtomicBoolean released = new AtomicBoolean();

        private MemoryReservation(ActorMemorySlice slice, long bytes) {
            this.slice = Objects.requireNonNull(slice);
            this.bytes = bytes;
        }

        public ActorId owner() { return slice.owner(); }
        public long bytes() { return bytes; }

        @Override
        public void close() {
            // Use the slice's existing accounting monitor. A pre-effect
            // refund failure leaves this reservation eligible for retry.
            synchronized (slice) {
                if (released.get()) return;
                slice.release(bytes);
                released.set(true);
            }
        }
    }

    /**
     * Host-only shard reservation tied to one actor's physical lifetime.
     * PRIVATE backing is the existing owner-checked direct memory block.
     * SHARED backing is an ordinary Java array charged to the aggregate
     * runtime heap limit. No raw direct buffer or cross-actor permit escapes.
     */
    final class ActorShardLease implements AutoCloseable {
        private final ActorCell<?> cell;
        private final PrivateMemoryBlock privateBlock;
        private final long sharedBytes;
        private final AtomicBoolean revoked = new AtomicBoolean();
        private ActorShardBacking attachedShard;

        private ActorShardLease(ActorCell<?> cell, PrivateMemoryBlock block, long bytes) {
            this.cell = cell;
            this.privateBlock = block;
            this.sharedBytes = block == null ? bytes : 0L;
        }
        boolean privateBacking() { return privateBlock != null; }
        void attach(ActorShardBacking shard) {
            synchronized (cell.lifecycleLock) {
                requireOwner();
                if (attachedShard != null) {
                    throw new IllegalStateException("actor shard already attached");
                }
                attachedShard = Objects.requireNonNull(shard, "shard");
            }
        }
        boolean ownedBy(ActorRuntime runtime, ActorId actor) {
            return runtime == ActorRuntime.this && cell.ref.id().equals(actor);
        }
        void requireOwner() {
            if (currentActor.get() != cell) {
                throw new SecurityException("shard accessible only during its owning actor turn");
            }
            if (revoked.get() || cell.finalized) {
                throw new IllegalStateException("shard region has been revoked");
            }
        }
        double read(int element) {
            requireOwner();
            return privateBlock.readDouble(Math.multiplyExact(element, Double.BYTES));
        }
        void write(int element, double value) {
            requireOwner();
            privateBlock.writeDouble(Math.multiplyExact(element, Double.BYTES), value);
        }
        int readInt(int element) {
            requireOwner();
            return privateBlock.readInt(Math.multiplyExact(element, Integer.BYTES));
        }
        void writeInt(int element, int value) {
            requireOwner();
            privateBlock.writeInt(Math.multiplyExact(element, Integer.BYTES), value);
        }
        private void release(boolean ownerTurn) {
            synchronized (cell.lifecycleLock) {
                // Close/stop, backing detachment, and byte refund must have
                // one lifecycle linearization point. In particular, finalizer
                // and close must not both believe they own the same quota.
                if (!revoked.compareAndSet(false, true)) return;
                ActorShardBacking shard = attachedShard;
                attachedShard = null;
                if (shard != null) shard.revokeBackingFromLease();
                cell.shardLeases.remove(this);
                final long charged = privateBlock != null
                        ? privateBlock.capacity() : sharedBytes;
                if (cell.shardReservedBytes < charged) {
                    throw new IllegalStateException("actor shard reservation underflow");
                }
                if (privateBlock != null) {
                    // On finalization, ActorMemorySlice.close() revokes all
                    // remaining blocks while still holding lifecycleLock.
                    if (ownerTurn) privateBlock.close();
                } else {
                    // Only release the shared quota after its backing array
                    // has been scrubbed and detached from the shard.
                    cell.actorChargeLedger.release(ActorChargeLedger.Kind.SHARD, sharedBytes,
                            ActorRuntime.this::releaseSharedRuntimeBytes);
                }
                cell.shardReservedBytes -= charged;
            }
        }
        @Override public void close() {
            if (currentActor.get() != cell) {
                throw new SecurityException("shard close requires its owning actor turn");
            }
            release(true); // idempotent; no second budget decrement
        }
        private void revokeFromActorStop() { release(false); }
    }

    ActorShardLease reserveActorShard(int bytes) {
        if (bytes < 1) throw new IllegalArgumentException("invalid shard byte count");
        ActorCell<?> cell = currentActor.get();
        if (cell == null || cell.kind == ActorKind.UNTRUSTED) {
            throw new SecurityException("actor shard allocation requires a trusted actor turn");
        }
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get() || cell.finalized || closed.get()) {
                throw terminated(cell.ref);
            }
            long total;
            try {
                total = Math.addExact(cell.shardReservedBytes, bytes);
            } catch (ArithmeticException overflow) {
                throw new IllegalStateException("actor shard reservation overflow", overflow);
            }
            if (total > cell.policy.maxHeapBytes()) {
                throw new IllegalStateException("per-actor shard heap limit exceeded");
            }
            PrivateMemoryBlock block = null;
            if (cell.memorySlice != null) {
                block = cell.memorySlice.allocatePrivateBytes(bytes);
            } else {
                cell.actorChargeLedger.reserve(ActorChargeLedger.Kind.SHARD, bytes,
                        n -> reserveSharedRuntimeBytes(n, "shared actor shard"));
            }
            ActorShardLease lease = new ActorShardLease(cell, block, bytes);
            cell.shardReservedBytes = total;
            cell.shardLeases.add(lease);
            return lease;
        }
    }

    /**
     * Opaque, detached snapshot backed by a JVM array whose full byte length
     * remains charged to its originating actor AND this runtime until closed
     * or the actor's physical finalization. Access never exposes the array.
     */
    final class ActorShardSnapshotLease implements AutoCloseable {
        private final ActorCell<?> cell;
        // Cleared and detached under lifecycleLock on revocation so a
        // retained lease handle does not pin the JVM array after refund.
        private double[] values;
        private final long bytes;
        private boolean revoked; // guarded by cell.lifecycleLock

        private ActorShardSnapshotLease(ActorCell<?> cell, double[] values, long bytes) {
            this.cell = cell;
            this.values = values;
            this.bytes = bytes;
        }

        private void checkCaller() {
            ActorExecutionContext current = CURRENT_ACTOR_EXECUTION.get();
            if (current != null
                    && (current.runtime() != ActorRuntime.this
                            || !current.actorId().equals(cell.ref.id()))) {
                throw new SecurityException("foreign actor cannot access shard snapshot");
            }
        }

        int length() {
            synchronized (cell.lifecycleLock) {
                checkCaller();
                if (revoked || cell.finalized) throw new IllegalStateException("shard snapshot revoked");
                return values.length;
            }
        }

        double read(int index) {
            synchronized (cell.lifecycleLock) {
                checkCaller();
                if (revoked || cell.finalized) {
                    throw new IllegalStateException("shard snapshot revoked");
                }
                return values[index];
            }
        }

        void copyInto(double[] destination, int offset) {
            Objects.requireNonNull(destination, "destination");
            synchronized (cell.lifecycleLock) {
                checkCaller();
                if (revoked || cell.finalized) {
                    throw new IllegalStateException("shard snapshot revoked");
                }
                if (offset < 0 || offset > destination.length
                        || values.length > destination.length - offset) {
                    throw new IndexOutOfBoundsException("snapshot destination span");
                }
                System.arraycopy(values, 0, destination, offset, values.length);
            }
        }

        void writeFromOwner(int index, double value) {
            synchronized (cell.lifecycleLock) {
                if (currentActor.get() != cell || revoked || cell.finalized) {
                    throw new SecurityException("snapshot initialization requires owner turn");
                }
                values[index] = value;
            }
        }

        private void revoke() {
            synchronized (cell.lifecycleLock) {
                if (revoked) return;
                revoked = true;
                double[] old = values;
                java.util.Arrays.fill(old, 0.0);
                values = null; // no reachable mutable buffer retained by this lease
                cell.shardSnapshotLeases.remove(this);
                if (cell.shardReservedBytes < bytes) {
                    throw new IllegalStateException("snapshot accounting underflow");
                }
                cell.actorChargeLedger.release(ActorChargeLedger.Kind.SHARD, bytes,
                        ActorRuntime.this::releaseSharedRuntimeBytes);
                cell.shardReservedBytes -= bytes;
            }
        }

        @Override public void close() {
            checkCaller();
            revoke();
        }
        private void revokeFromActorStop() { revoke(); }
    }

    ActorShardSnapshotLease reserveActorShardSnapshot(int rows) {
        if (rows <= 0) throw new IllegalArgumentException("snapshot must be nonempty");
        final long bytes = Math.multiplyExact((long) rows, Double.BYTES);
        ActorCell<?> cell = currentActor.get();
        if (cell == null || cell.kind == ActorKind.UNTRUSTED) {
            throw new SecurityException("snapshot creation requires trusted owning actor");
        }
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get() || cell.finalized || closed.get()) {
                throw terminated(cell.ref);
            }
            final long total = Math.addExact(cell.shardReservedBytes, bytes);
            if (total > cell.policy.maxHeapBytes()) {
                throw new IllegalStateException("actor snapshot quota exceeded");
            }
            cell.actorChargeLedger.reserve(ActorChargeLedger.Kind.SHARD, bytes,
                    n -> reserveSharedRuntimeBytes(n, "actor column snapshot"));
            final double[] contents;
            try {
                contents = new double[rows];
            } catch (RuntimeException | Error failure) {
                cell.actorChargeLedger.release(ActorChargeLedger.Kind.SHARD, bytes,
                        ActorRuntime.this::releaseSharedRuntimeBytes);
                throw failure;
            }
            ActorShardSnapshotLease lease = new ActorShardSnapshotLease(cell, contents, bytes);
            cell.shardReservedBytes = total;
            cell.shardSnapshotLeases.add(lease);
            return lease;
        }
    }

    private record MessageEnvelope(
            Object value,
            Runnable release,
            Runnable continuation,
            ActorId sender,
            long sequence,
            TraceParent traceParent,
            SourceReplyReceipt sourceReply) implements AutoCloseable {
        private static MessageEnvelope message(
                Object value,
                Runnable release,
                ActorId sender,
                long sequence,
                TraceParent traceParent) {
            return message(value, release, sender, sequence, traceParent, null);
        }

        private static MessageEnvelope message(Object value, Runnable release, ActorId sender,
                long sequence, TraceParent traceParent, SourceReplyReceipt sourceReply) {
            if (sequence < 0) {
                throw new IllegalArgumentException("actor mailbox sequence cannot be negative");
            }
            return new MessageEnvelope(value, release, null, sender, sequence, traceParent, sourceReply);
        }

        private static MessageEnvelope continuation(Runnable continuation) {
            return continuation(continuation, null);
        }

        private static MessageEnvelope continuation(
                Runnable continuation, Runnable onRetire) {
            return new MessageEnvelope(
                    null,
                    onRetire,
                    Objects.requireNonNull(continuation, "continuation"),
                    null,
                    -1L,
                    null, null);
        }

        private boolean isContinuation() {
            return continuation != null;
        }

        @Override
        public void close() {
            releaseResources();
            if (sourceReply != null) sourceReply.retireEnvelope();
        }

        private void releaseResources() {
            // Even a misbehaving external retirement callback cannot strand
            // the actor's own continuation admission/physical turn receipt.
            // An aborted/STOP-drained continuation must release its actor-local
            // receipt, not merely the mailbox slot. A running callback can
            // retire only after its own finally executes.
            try {
                if (release != null) release.run();
            } finally {
                if (continuation instanceof ActorContinuationLedger.Admission receipt) {
                    receipt.close();
                }
            }
        }
    }

    /**
     * A message that a program's actor has sent in a step that has not ended
     * (atto-spec chapter 18, "Commit"): state and outbound mail commit together,
     * or neither does. The receiver has admitted it, and it holds its mailbox
     * slot and its memory, but the receiver cannot see it yet.
     */
    private final class StepMail {
        private final ActorCell<?> target;
        private final Object value;
        private final Runnable release;
        private final ActorId sender;
        private final TraceParent trace;
        private final SourceReplyReceipt reply;
        private List<OresMutex.Shared<?>> mutexes = List.of();
        /** Drains of the receiver that began meanwhile. Guarded, like settled, by its lifecycleLock. */
        private final ArrayList<DrainWaiter> drains = new ArrayList<>(0);
        private boolean settled;
        /** Set if the receiver has gone back to earlier code that cannot read this. Guarded by its lifecycleLock. */
        private Runnable lost;

        private StepMail(ActorCell<?> target, Object value, Runnable release, ActorId sender,
                TraceParent trace, SourceReplyReceipt reply) {
            this.target = target;
            this.value = value;
            this.release = release;
            this.sender = sender;
            this.trace = trace;
            this.reply = reply;
        }

        private void publish() {
            boolean published = false;
            Runnable report;
            synchronized (runtimeLifecycleLock) {
                synchronized (target.lifecycleLock) {
                    if (settled) return;
                    report = lost;
                    if (report == null && !closed.get() && !target.stopped.get() && !target.finalized && !target.forceKillFenced
                            && target.publishHeldLocked(this)) {
                        settleLocked();
                        commitSharedMutexBindings(mutexes);
                        published = true;
                    }
                }
            }
            if (published) target.schedule();
            else discard("Request stopped");
            if (report != null) report.run();
        }

        /** The step failed, or the receiver ended before the step did. */
        private void discard(String why) {
            List<OresFuture<Void>> drained;
            synchronized (target.lifecycleLock) {
                if (settled) return;
                settleLocked();
                drained = target.takeFinishedDrainsLocked();
            }
            try {
                abortSharedMutexBindings(mutexes);
            } finally {
                try {
                    release.run();
                } finally {
                    target.releaseMailboxSlot(false);
                }
            }
            if (reply != null) reply.failSend(why);
            for (OresFuture<Void> waiter : drained) waiter.completeFromRuntime(null);
            target.schedule(); // an upgrade or a stop may have waited only for this message
        }

        private void settleLocked() {
            settled = true;
            target.reservedMail.remove(this);
            for (DrainWaiter waiter : drains) waiter.reserved--;
        }
    }

    /** Waits until an actor has handled every message that it had accepted. Guarded by its lifecycleLock. */
    private static final class DrainWaiter {
        private long sequence;
        /** Accepted messages whose senders have not committed them yet. */
        private int reserved;
        private final OresFuture<Void> completion;

        private DrainWaiter(long sequence, OresFuture<Void> completion) {
            this.sequence = sequence;
            this.completion = completion;
        }
        private OresFuture<Void> completion() { return completion; }
    }

    /** What a sender's message is checked against before it is copied or frozen. */
    private interface MailTarget {
        ActorKind mailKind();
        IsolatePolicy mailPolicy();
    }

    /** Accepted mail between two incarnations: charged to the runtime, owned by the instance. */
    private record HeldMail(Object value, ActorId sender, TraceParent traceParent, long bytes) { }

    /**
     * The address of one supervised child across its restarts (spec chapter 18).
     * An {@link ActorRef} names one incarnation and dies with it.
     *
     * <p>Mail that was accepted but never started waits here while the child is
     * being replaced, and reaches the successor in its original order, before
     * anything newer. The message that was running is not redelivered. Between
     * incarnations a send joins the held mail; a full one fails like a full
     * mailbox, and one that the successor's code cannot read fails as it would
     * on a running actor. Once the supervisor gives up on the child, or stops itself, the
     * instance has ended: sends fail as TERMINATED, also after a later child
     * takes the same slot, and held mail is dropped and counted.</p>
     *
     * <p>Carried mail gets a new sequence number in the successor's mailbox.
     * Lock order: runtimeLifecycleLock, an actor's lifecycleLock, this.</p>
     */
    public final class ActorInstance<M> implements MailTarget {
        private final ActorRef<?> supervisor;
        private final ActorKind kind;
        private final LongConsumer onAbandoned;
        private final ArrayDeque<HeldMail> held = new ArrayDeque<>();
        private long heldBytes;
        /** One slot kept for a message the stopping incarnation has dequeued and will give back. */
        private boolean returning;
        /** The effective policy of the latest incarnation; its limits also bound held mail. */
        private volatile IsolatePolicy policy;
        /** The incarnation that receives mail, or null between incarnations. */
        private ActorRef<M> current;
        private ActorRef<M> latest;
        /** Whether the code the successor starts on reads a message; set when an incarnation stops. */
        private java.util.function.Predicate<Object> successorReads = message -> true;
        private boolean ended;
        private long abandoned;

        private ActorInstance(ActorRef<?> supervisor, ActorKind kind, IsolatePolicy policy,
                              LongConsumer onAbandoned) {
            this.supervisor = supervisor;
            this.kind = kind;
            this.policy = policy;
            this.onAbandoned = onAbandoned;
        }

        @Override public ActorKind mailKind() { return kind; }
        @Override public IsolatePolicy mailPolicy() { return policy; }

        /** The incarnation running now, if any. */
        public synchronized Optional<ActorRef<M>> current() { return Optional.ofNullable(current); }
        public synchronized boolean ended() { return ended; }
        /** Messages waiting for the next incarnation. */
        public synchronized int heldMail() { return held.size(); }
        /** Accepted messages that never started and never will. */
        public synchronized long abandonedMail() { return abandoned; }

        /** As {@link ActorRuntime#send}, to whichever incarnation is current. */
        public void send(M message) {
            while (true) {
                ActorRef<M> to;
                synchronized (this) {
                    if (ended) throw instanceTerminated();
                    to = current;
                }
                if (to == null) {
                    if (holdForSuccessor(message)) return;
                    continue;
                }
                try {
                    ActorRuntime.this.send(to, message);
                    return;
                } catch (ActorTerminatedException | ActorSealedException refused) {
                    // STOP detaches the mailbox in the same critical section that
                    // fences it, so afterwards this incarnation is not current.
                    ActorCell<?> cell = actors.get(to.id());
                    if (cell != null) synchronized (cell.lifecycleLock) { /* let STOP finish */ }
                    synchronized (this) {
                        if (ended) throw instanceTerminated();
                        if (current == to) throw refused;
                    }
                }
            }
        }

        /** False only when the mailbox, or the held mail, is full. */
        public boolean trySend(M message) {
            try {
                send(message);
                return true;
            } catch (ActorMailboxFullException full) {
                return false;
            }
        }

        private ActorTerminatedException instanceTerminated() {
            return terminated(latest == null ? supervisor : latest);
        }

        private boolean full() { return held.size() + (returning ? 1 : 0) >= policy.maxMailboxMessages(); }

        /** Admits mail while no incarnation runs. False when that has changed. */
        private boolean holdForSuccessor(M message) {
            requireCallerRuntimeAffinity("send messages");
            if (currentActorKind() == ActorKind.UNTRUSTED) {
                throw new SecurityException("untrusted actors cannot send actor messages");
            }
            if (closed.get()) throw new IllegalStateException("actor runtime is closed");
            final ActorId id;
            long allowed;
            synchronized (this) {
                if (ended || current != null) return false;
                id = (latest == null ? supervisor : latest).id();
                if (full()) throw new ActorMailboxFullException(id);
                allowed = policy.maxHeapBytes() - heldBytes;
            }
            allowed = Math.max(0L, Math.min(allowed, policyCeiling.maxHeapBytes() - actorMemoryBytes()));
            boolean privateCopy = needsPrivateCopy(currentActorKind(), kind);
            validateMessageGraph(message);
            if (kind == ActorKind.UNTRUSTED) {
                rejectUntrustedInboundCapabilities(message, new IdentityHashMap<>(), 0);
            }
            requireMutexTransport(this, message, new IdentityHashMap<>(), 0);
            requireOwnedActorRefs(message, new IdentityHashMap<>(), 0);
            if (kind == ActorKind.SHARED) requireOwnedSharedHandles(message, new IdentityHashMap<>(), 0);
            // Refuse an oversized graph before paying for its copy.
            if (privateCopy || isPrivateKind(kind)) {
                estimatePrivateTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
            } else {
                estimateSharedTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
            }
            Object prepared = prepareMailboxSnapshot(this, message, privateCopy);
            long bytes = heldMailBytes(prepared);
            if (isPrivateKind(kind)) reservePrivateRuntimeBytes(bytes, id, "held actor mail");
            else reserveSharedRuntimeBytes(bytes, "held actor mail");
            TraceParent trace = tracePropagationEnabled && kind != ActorKind.UNTRUSTED
                    ? TaskContext.traceParent() : null;
            List<OresMutex.Shared<?>> mutexes = List.of();
            boolean admitted = false;
            try {
                synchronized (runtimeLifecycleLock) {
                    if (closed.get()) throw new IllegalStateException("actor runtime is closed");
                    if (kind == ActorKind.SHARED) mutexes = reserveSharedMutexBindings(prepared);
                    synchronized (this) {
                        if (ended || current != null) return false;
                        if (!successorReads.test(prepared)) throw new ActorMessageClosedException(id);
                        if (full()) throw new ActorMailboxFullException(id);
                        if (bytes > policy.maxHeapBytes() - heldBytes) {
                            throw new IllegalStateException("held actor mail memory limit exceeded for " + id);
                        }
                        held.addLast(new HeldMail(prepared, currentActorId().orElse(null), trace, bytes));
                        heldBytes += bytes;
                        commitSharedMutexBindings(mutexes);
                        admitted = true;
                        return true;
                    }
                }
            } finally {
                if (!admitted) {
                    abortSharedMutexBindings(mutexes);
                    refund(bytes);
                }
            }
        }

        private long heldMailBytes(Object prepared) {
            return isPrivateKind(kind) ? estimateFrozenBytes(prepared)
                    : estimateSharedMailboxBytes(prepared, new IdentityHashMap<>(), 0);
        }

        private void refund(long bytes) {
            if (isPrivateKind(kind)) releasePrivateRuntimeBytes(bytes, supervisor.id());
            else releaseSharedRuntimeBytes(bytes);
        }

        /** Admission already accepted these bytes, so moving them here cannot be refused. */
        private HeldMail takeOver(MessageEnvelope envelope) {
            long bytes = heldMailBytes(envelope.value());
            synchronized (memoryBudgetLock) {
                (isPrivateKind(kind) ? privateMemoryBytes : sharedMemoryBytes).addAndGet(bytes);
            }
            heldBytes += bytes;
            return new HeldMail(envelope.value(), envelope.sender(), envelope.traceParent(), bytes);
        }

        private void abandon(long messages) {
            if (messages == 0) return;
            abandoned += messages;
            supervisor.abandonedMail.addAndGet(messages);
            onAbandoned.accept(messages);
        }

        /** STOP of one incarnation. Its caller holds that actor's lifecycleLock. */
        private synchronized void detach(ActorRef<?> from, List<MessageEnvelope> unstarted, int unanswered,
                                         boolean inHand, boolean mayContinue,
                                         java.util.function.Predicate<Object> reads) {
            if (current == from) {
                current = null;
                successorReads = reads;
                returning = inHand;
                if (!mayContinue) end();
            }
            abandon(unanswered);
            if (ended) abandon(unstarted.size());
            else for (MessageEnvelope envelope : unstarted) {
                // An upgrade may have left mail that only the replaced code reads.
                if (reads.test(envelope.value())) held.addLast(takeOver(envelope));
                else abandon(1);
            }
            for (MessageEnvelope envelope : unstarted) envelope.close();
        }

        /** The oldest message of a stopping incarnation, dequeued but never started. */
        private synchronized void giveBack(ActorRef<?> from, MessageEnvelope envelope) {
            if (latest == from) returning = false;
            // A sender that waits for a reply is told instead; see drainOrdinaryMailboxReservations.
            if (ended || current != null || latest != from || envelope.sourceReply() != null
                    || !successorReads.test(envelope.value())) abandon(1);
            else held.addFirst(takeOver(envelope));
        }

        /** Makes {@code ref} current and hands it the held mail before anything newer. */
        void bind(ActorRef<M> ref) {
            @SuppressWarnings("unchecked")
            ActorCell<M> cell = (ActorCell<M>) actors.get(ref.id());
            if (cell == null) return;
            synchronized (cell.lifecycleLock) {
                synchronized (this) {
                    latest = ref;
                    if (ended || cell.stopped.get() || cell.finalized) return;
                    policy = cell.policy;
                    cell.instance = this;
                    current = ref;
                    for (HeldMail mail; (mail = held.pollFirst()) != null; ) {
                        heldBytes -= mail.bytes();
                        if (!cell.adoptHeldMail(mail)) {
                            refund(mail.bytes());
                            abandon(1);
                        }
                    }
                }
            }
            cell.schedule();
        }

        /** No incarnation will follow. */
        synchronized void end() {
            if (ended) return;
            ended = true;
            current = null;
            abandon(held.size());
            for (HeldMail mail : held) refund(mail.bytes());
            held.clear();
            heldBytes = 0;
        }
    }

    /** A new address for a child of the running supervisor turn. It ends no later than that supervisor. */
    <M> ActorInstance<M> openInstance(ActorKind kind, IsolatePolicy policy, LongConsumer onAbandoned) {
        ActorCell<?> parent = currentActor.get();
        if (parent == null) throw new IllegalStateException("a supervised instance requires a parent turn");
        ActorInstance<M> instance = new ActorInstance<>(parent.ref, kind, policy, onAbandoned);
        synchronized (parent.lifecycleLock) {
            parent.childInstances.removeIf(ActorInstance::ended);
            if (parent.stopped.get()) instance.end();
            else parent.childInstances.add(instance);
        }
        return instance;
    }

    /**
     * Explicit synchronized shared-memory cell.
     *
     * Actor fields do not use this: a mailbox turn already provides exclusive
     * mutation of actor-owned state. SyncCell is for state intentionally shared
     * by multiple SHARED actors.
     */
    public final class SyncCell<T> implements AutoCloseable {
        private final ReentrantLock lock = new ReentrantLock(true);
        private final AtomicBoolean cellClosed = new AtomicBoolean();
        /** Protected by lock. Logical STOP is not a physical reclamation receipt. */
        private boolean cellReclaimed;
        private T value;
        private long reservedBytes;

        @SuppressWarnings("unchecked")
        private SyncCell(T initialValue) {
            Object frozen = freeze(initialValue);
            rejectSharedMutableHandles(frozen, new IdentityHashMap<>(), 0);
            long bytes = estimateFrozenBytes(frozen);
            reserveSharedRuntimeBytes(bytes, "shared SyncCell");
            this.value = (T) frozen;
            this.reservedBytes = bytes;
        }

        public boolean closed() {
            return cellClosed.get() || ActorRuntime.this.closed.get();
        }

        /** Allocation provenance for this explicit synchronized shared value. */
        public AllocationDomain allocationDomain() {
            return runtimeSharedAllocationDomain();
        }

        private boolean ownedBy(ActorRuntime runtime) {
            return ActorRuntime.this == runtime;
        }

        public T snapshot() {
            rejectPrivateActorSharedMemoryAccess("SyncCell.snapshot");
            // Do not wait behind a hung user updater after logical runtime STOP.
            requireOpen();
            boolean entered = enterSyncCell(this);
            lock.lock();
            try {
                requireOpen();
                return value;
            } finally {
                lock.unlock();
                exitSyncCell(entered);
            }
        }

        public <R> R read(Function<? super T, ? extends R> reader) {
            Objects.requireNonNull(reader);
            requireSharedActorTurn();
            requireOpen();
            boolean entered = enterSyncCell(this);
            lock.lock();
            try {
                requireOpen();
                Object frozen = freeze(reader.apply(value));
                rejectSharedMutableHandles(frozen, new IdentityHashMap<>(), 0);
                @SuppressWarnings("unchecked")
                R result = (R) frozen;
                return result;
            } finally {
                lock.unlock();
                exitSyncCell(entered);
            }
        }

        @SuppressWarnings("unchecked")
        public T update(UnaryOperator<T> updater) {
            Objects.requireNonNull(updater);
            requireSharedActorTurn();
            requireOpen();
            boolean entered = enterSyncCell(this);
            lock.lock();
            try {
                requireOpen();
                Object frozen = freeze(updater.apply(value));
                rejectSharedMutableHandles(frozen, new IdentityHashMap<>(), 0);
                requireOpen();
                if (closed.get()) throw new IllegalStateException("actor runtime is closed");
                long nextBytes = estimateFrozenBytes(frozen);
                long delta = nextBytes - reservedBytes;
                if (delta > 0) reserveSharedRuntimeBytes(delta, "shared SyncCell update");
                value = (T) frozen;
                if (delta < 0) releaseSharedRuntimeBytes(-delta);
                reservedBytes = nextBytes;
                return value;
            } finally {
                lock.unlock();
                exitSyncCell(entered);
            }
        }

        private void requireOpen() {
            if (cellClosed.get() || ActorRuntime.this.closed.get()) {
                throw new IllegalStateException("SyncCell is closed");
            }
        }

        @Override
        public void close() {
            rejectPrivateActorSharedMemoryAccess("SyncCell.close");
            boolean entered = enterSyncCell(this);
            try {
                closeFromRuntime();
            } finally {
                exitSyncCell(entered);
            }
        }

        private void markClosedFromRuntime() {
            // Revocation is purely logical: an active updater may still be
            // inside its physical actor turn and retain the backing value.
            // Do not block on its user-held lock or refund the memory budget.
            cellClosed.set(true);
        }

        private void closeFromRuntime() {
            lock.lock();
            try {
                if (cellReclaimed) return;
                cellClosed.set(true);
                // Only this lock holder can detach the backing payload. The
                // runtime does not invoke this method until actor quiescence.
                long bytes = reservedBytes;
                reservedBytes = 0L;
                value = null;
                cellReclaimed = true;
                releaseSharedRuntimeBytes(bytes);
                syncCells.remove(this);
            } finally {
                lock.unlock();
            }
        }

        private void reclaimAfterRuntimeQuiescence() {
            closeFromRuntime();
        }
    }

    /**
     * Immutable metadata for one admitted actor mailbox message.
     *
     * <p>The payload has already crossed the runtime transport boundary:
     * private/untrusted actors observe an isolated copy, while shared actors
     * observe a deeply frozen/sendable graph. This envelope is the runtime
     * substrate for the future source-level ActorMail<T> type and is distinct
     * from the ActorGroup Mailman ActorMail record.</p>
     */
    public record SourceRequestError(long code, String message) {
        /** The message did not get into the mailbox. */
        public static final long NOT_ACCEPTED = 1;
        /** The receive gave an answer that cannot be delivered, or a second one. */
        public static final long INVALID_ANSWER = 2;
        /** The receive began, and ended without an answer. */
        public static final long NO_ANSWER = 3;
        /** The actor ended before it began with the message. */
        public static final long ACTOR_ENDED = 5;
        public static final long TIMED_OUT = 6;
    }

    public record SourceRequestOutcome(boolean ok, SourceReplyPacket value, SourceRequestError error) { }

    /** Detached reply data with a runtime-wide quota lease until its caller retires it. */
    public final class SourceReplyPacket implements AutoCloseable {
        private Object data;
        private final long bytes;
        private boolean retired;

        private SourceReplyPacket(Object data, long bytes) { this.data = data; this.bytes = bytes; }

        public synchronized Object data() {
            if (retired) throw new IllegalStateException("source reply packet already retired");
            return data;
        }

        @Override public synchronized void close() {
            if (retired) return;
            retired = true;
            data = null;
            releaseSharedRuntimeBytes(bytes);
        }
    }

    /** Runtime-private correlation retained by the mailbox envelope and exact DATA invocation. */
    public static final class SourceReplyReceipt {
        private static final String NO_REPLY = "The receive ended without an answer";
        private final OresFuture<SourceRequestOutcome> result = new OresFuture<>();
        private boolean settled;
        private boolean retainedReceive;
        private boolean answeredByStop;
        private boolean begun;
        private SourceReplyPacket value;

        /** True also when the caller has given up: then nobody hears this answer. */
        private synchronized boolean stage(SourceReplyPacket reply) {
            if (settled || value != null) return false;
            value = Objects.requireNonNull(reply, "source reply");
            return true;
        }

        private synchronized SourceRequestOutcome claim(boolean commit, long code, String diagnostic) {
            if (settled) return null;
            settled = true;
            SourceRequestOutcome outcome;
            if (commit && value != null) outcome = new SourceRequestOutcome(true, value, null);
            else {
                if (value != null) value.close();
                outcome = new SourceRequestOutcome(false, null, new SourceRequestError(code, diagnostic));
            }
            value = null;
            return outcome;
        }

        private void publish(SourceRequestOutcome outcome) {
            if (outcome != null && !result.completeFromRuntime(outcome) && outcome.value() != null)
                outcome.value().close();
        }
        private synchronized void retainReceive() {
            if (retainedReceive || settled) throw new IllegalStateException("invalid source reply retention");
            retainedReceive = true;
        }
        private void retireEnvelope() {
            SourceRequestOutcome outcome;
            synchronized (this) {
                if (retainedReceive || answeredByStop) return;
                outcome = claim(false, SourceRequestError.ACTOR_ENDED, "The actor dropped the message");
            }
            publish(outcome);
        }
        private void retireContinuation() {
            SourceRequestOutcome outcome;
            synchronized (this) {
                if (answeredByStop) return;
                outcome = claim(false, SourceRequestError.NO_ANSWER, "The receive was cancelled before it answered");
            }
            publish(outcome);
        }
        private synchronized boolean isSettled() { return settled; }
        private synchronized void markBegun() { begun = true; }
        private synchronized boolean leaveToStop() {
            if (settled) return false;
            return answeredByStop = true;
        }
        private void fail(long code, String diagnostic) { publish(claim(false, code, diagnostic)); }
        private void failSend(String diagnostic) { fail(SourceRequestError.NOT_ACCEPTED, diagnostic); }

        /** The actor is gone, or it starts again without this receive. */
        private void failWithActor(String diagnostic) {
            boolean started;
            synchronized (this) { started = begun; }
            fail(started ? SourceRequestError.NO_ANSWER : SourceRequestError.ACTOR_ENDED, diagnostic);
        }

        /** The caller stops waiting. The receive goes on, and may still answer. */
        private void expire() {
            result.completeFromRuntime(new SourceRequestOutcome(false, null, new SourceRequestError(SourceRequestError.TIMED_OUT, "Request timed out")));
        }

        /** Before the message is sent, so that no answer can come first. */
        private void expireAfter(long milliseconds) {
            long timer = MonotonicTimerDriver.shared().armAfter(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(milliseconds), this::expire);
            result.whenCompleteRuntime((ignored, failure) -> MonotonicTimerDriver.shared().cancel(timer));
        }
    }

    public OresFuture<SourceRequestOutcome> sourceRequest(ActorRef<Object> ref, Object packet) {
        return sourceRequest(ref, packet, null);
    }

    /** @param timeoutMs how long the caller waits, or null for no limit */
    public OresFuture<SourceRequestOutcome> sourceRequest(ActorRef<Object> ref, Object packet, Long timeoutMs) {
        SourceReplyReceipt receipt = new SourceReplyReceipt();
        if (timeoutMs != null && timeoutMs <= 0) {
            if (timeoutMs < 0) receipt.failSend("Invalid request timeout_ms");
            else receipt.expire();
            return receipt.result;
        }
        try {
            ActorCell<?> caller = currentActor.get();
            if (caller != null && caller.ref == ref && !caller.reentrantSourceReceives)
                throw new ActorSelfRequestException();
            if (timeoutMs != null) receipt.expireAfter(timeoutMs);
            sendRouted(ref, packet, null, null, receipt);
        } catch (RuntimeException failure) {
            receipt.failSend(refusalText(failure));
        }
        return ownCurrentActorFuture(receipt.result);
    }

    /** Why a mailbox did not take a request. The exception names the actor by its id, which programs do not see. */
    private static String refusalText(RuntimeException failure) {
        if (failure instanceof ActorSelfRequestException) return "A serial actor cannot wait for its own answer";
        return switch (failure instanceof SendError refused ? refused.reason() : null) {
            case TERMINATED -> "The actor has ended";
            case MAILBOX_FULL -> "The mailbox takes no more messages now";
            case MESSAGE_CLOSED -> "The actor no longer reads this message";
            case null, default -> "The message was not accepted";
        };
    }

    private static final class ActorSelfRequestException extends IllegalStateException { }

    public boolean stageSourceReply(ActorInboxMail<?> mail, Object value) {
        requireCallerRuntimeAffinity("stage source typed actor reply");
        ActorCell<?> cell = currentActor.get();
        if (cell == null || mail.sourceReply() == null) return false;
        // A checked data packet uses the same graph verifier and quotas as
        // ordinary shared actor transport. No caller/receiver object identity
        // or FFI capability is stored in the correlation slot.
        validateMessageGraph(value);
        Object detached = freezeForTransport(value);
        long bytes = estimateSharedMailboxBytes(detached, new IdentityHashMap<>(), 0);
        reserveSharedRuntimeBytes(bytes, "source typed actor reply");
        SourceReplyPacket packet = new SourceReplyPacket(detached, bytes);
        boolean accepted = false;
        try {
            synchronized (cell.lifecycleLock) {
                if (cell.stopped.get() || cell.finalized || cell.activeMail == null
                        || cell.activeMail.sourceReply() != mail.sourceReply()
                        || cell.activeMail.sequence() != mail.sequence()
                        || !cell.ref.id().equals(mail.recipient())) return false;
                accepted = mail.sourceReply().stage(packet);
                return accepted;
            }
        } finally { if (!accepted) packet.close(); }
    }

    public record ActorInboxMail<M>(
            ActorId recipient,
            Optional<ActorId> sender,
            long sequence,
            M value,
            SourceReplyReceipt sourceReply) {
        public ActorInboxMail(ActorId recipient, Optional<ActorId> sender, long sequence, M value) {
            this(recipient, sender, sequence, value, null);
        }
        public ActorInboxMail {
            Objects.requireNonNull(recipient, "recipient");
            sender = sender == null ? Optional.empty() : sender;
            Objects.requireNonNull(sender, "sender");
            if (sequence < 0) {
                throw new IllegalArgumentException("actor mailbox sequence cannot be negative");
            }
            Objects.requireNonNull(value, "actor mailbox values cannot be null; use Option<T>");
        }
    }

    /**
     * Immutable parent-facing actor output. Output ordering is FIFO per actor;
     * no global ordering is promised across different actors.
     */
    public record ActorOutput<M>(
            ActorId actorId,
            long sequence,
            M value) {
        public ActorOutput {
            Objects.requireNonNull(actorId, "actorId");
            if (sequence < 0) {
                throw new IllegalArgumentException(
                        "actor output sequence cannot be negative");
            }
            Objects.requireNonNull(
                    value,
                    "actor output values cannot be null; use Option<T>");
        }
    }

    /**
     * Read-only bounded stream for one actor's parent-observable outputs.
     *
     * <p>The raw Channel is deliberately hidden so holders of ActorRef cannot
     * forge actor outputs. Only the executing actor may publish through
     * self.send/emitCurrentActorOutput().</p>
     */
    public final class ActorOutputStream<M> {
        private final ActorId actorId;
        private final ChannelRuntime.Channel<ActorOutputEnvelope> channel;

        private ActorOutputStream(
                ActorId actorId,
                ChannelRuntime.Channel<ActorOutputEnvelope> channel) {
            this.actorId = Objects.requireNonNull(actorId, "actorId");
            this.channel = Objects.requireNonNull(channel, "channel");
        }

        public ActorId actorId() {
            return actorId;
        }

        private boolean physicallyDrained() {
            return channel.isClosed() && channel.isEmpty();
        }

        public boolean isDone() {
            return ActorRuntime.this.closed.get() || physicallyDrained();
        }

        /**
         * Non-parking output poll. Empty means no record is presently queued;
         * isDone() distinguishes an open stream from terminal EOF.
         * Runtime shutdown seals observation under runtimeLifecycleLock.
         */
        public Optional<ActorOutput<M>> tryNext() {
            // The observation decision and channel commit remain under R.
            // Refund and notification publication run after leaving R, so
            // neither a release callback nor the global channel pump's
            // notifications execute while the observation monitor is held.
            try (var publication = new ChannelRuntime.DeferredCommit()) {
                ActorOutputEnvelope envelope = null;
                try {
                    synchronized (runtimeLifecycleLock) {
                        if (ActorRuntime.this.closed.get()) return Optional.empty();
                        Optional<ActorOutputEnvelope> candidate;
                        try {
                            candidate = channel.tryReadDeferred(publication);
                        } catch (java.util.concurrent.CompletionException failure) {
                            Throwable terminal = OresFuture.unwrap(failure);
                            if (terminal instanceof ChannelRuntime.ChannelClosedException closed) {
                                if (closed.getCause() == null) return Optional.empty();
                                throw new java.util.concurrent.CompletionException(closed.getCause());
                            }
                            throw failure;
                        }
                        if (candidate.isEmpty()) return Optional.empty();
                        envelope = candidate.orElseThrow();
                    }
                    // An observation committed before sealing may return after
                    // sealing, just as the asynchronous observation path does.
                    @SuppressWarnings("unchecked")
                    ActorOutput<M> output = (ActorOutput<M>) envelope.output();
                    return Optional.of(output);
                } finally {
                    try {
                        if (envelope != null) envelope.close();
                    } finally {
                        // Logical shutdown is not physical drain. Retain any
                        // unread buffered output for physical runtime teardown.
                        if (physicallyDrained()) actorOutputStreams.remove(this);
                    }
                }
            }
        }

        public OresFuture<GeneratorRuntime.Step<ActorOutput<M>>> next() {
            if (ActorRuntime.this.closed.get()) {
                return OresFuture.completed(GeneratorRuntime.Step.doneStep());
            }
            OresFuture<ActorOutputEnvelope> read = channel.readAsync();
            OresFuture<GeneratorRuntime.Step<ActorOutput<M>>> result =
                    new OresFuture<>(() -> read.cancel(false), () -> { });
            read.whenCompleteRuntime((envelope, failure) -> {
                // The private read's cancellation is initiated by result.cancel().
                // Let that caller publish cancellation only after the channel
                // arbitration wins. If a read was already committed, cancelling
                // the outer Future must fail rather than discard its output.
                if (read.isCancelled()) return;
                final boolean shutdownWon;
                synchronized (runtimeLifecycleLock) {
                    // Linearize output observation against admission sealing.
                    // A read whose channel receipt settles before shutdown may
                    // still publish after this monitor is released. If shutdown
                    // acquires this monitor first, no buffered value or terminal
                    // actor error may escape through a retained output handle.
                    shutdownWon = ActorRuntime.this.closed.get();
                }
                if (shutdownWon) {
                    if (envelope != null) envelope.close();
                    result.completeFromRuntime(
                            GeneratorRuntime.Step.doneStep());
                    if (physicallyDrained()) actorOutputStreams.remove(this);
                    return;
                }

                if (failure != null) {
                    Throwable terminal = OresFuture.unwrap(failure);
                    if (terminal instanceof ChannelRuntime.ChannelClosedException
                            && terminal.getCause() == null) {
                        result.completeFromRuntime(
                                GeneratorRuntime.Step.doneStep());
                    } else if (terminal instanceof java.util.concurrent.CancellationException) {
                        result.cancel(false);
                    } else {
                        result.failFromRuntime(
                                terminal instanceof ChannelRuntime.ChannelClosedException
                                        && terminal.getCause() != null
                                                ? terminal.getCause()
                                                : terminal);
                    }
                    if (physicallyDrained()) actorOutputStreams.remove(this);
                    return;
                }

                @SuppressWarnings("unchecked")
                ActorOutput<M> output = (ActorOutput<M>) envelope.output();
                envelope.close();
                result.completeFromRuntime(
                        GeneratorRuntime.Step.yielded(output));
                if (physicallyDrained()) actorOutputStreams.remove(this);
            });
            return result;
        }

        private void close(Throwable cause) {
            channel.close(cause);
        }

        private void closeAndDrainFromRuntime() {
            channel.close();
            while (channel.drainOne(ActorOutputEnvelope::close)) {
                // release all queued transport reservations on runtime teardown
            }
            actorOutputStreams.remove(this);
        }
    }

    private static final class ActorOutputEnvelope implements AutoCloseable {
        private final ActorOutput<Object> output;
        private final Runnable release;
        private final AtomicBoolean closed = new AtomicBoolean();

        private ActorOutputEnvelope(
                ActorOutput<Object> output,
                Runnable release) {
            this.output = Objects.requireNonNull(output, "output");
            this.release = Objects.requireNonNull(release, "release");
        }

        private ActorOutput<Object> output() {
            return output;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) release.run();
        }
    }

    @FunctionalInterface
    public interface Behavior<M> {
        void onMessage(M message, ActorContext<M> context) throws Exception;

        /**
         * Priority parent-only CONTROL callback. Default behavior escalates the
         * parent fail-closed; explicit supervisors may handle and acknowledge.
         */
        default void onChildFailure(
                ActorFailureNotice notice,
                ActorContext<M> context) throws Exception {
            throw new ActorChildFailureException(notice);
        }
    }

    /**
     * Opt-in host parent policy. Only the implemented local dispositions
     * are selectable. STOP/RESTART require a separate lifecycle executor.
     * No ActorContext or delivery authority is supplied to the policy hook.
     * Host implementations are trusted; this is not a JVM purity sandbox.
     */
    public enum ParentControlDecision { ACKNOWLEDGE, ESCALATE }

    public interface DecisionBehavior<M> extends Behavior<M> {
        ParentControlDecision decideChildFailure(ActorFailureNotice notice) throws Exception;

        @Override
        default void onChildFailure(ActorFailureNotice notice, ActorContext<M> context) {
            throw new IllegalStateException("typed supervisor must use decision admission");
        }
    }

    /**
     * Compiler/interpreter callback for a one-shot source-level actor callable.
     * Guest code never receives this host callback object.
     */
    @FunctionalInterface
    public interface Invocation<M, R> {
        R run(M message, ActorContext<M> context) throws Exception;
    }

    /**
     * Compiler-facing actor constructor. The actor context is available before
     * state initialization, so private actor fields can reserve/allocate in the
     * actor's confined memory slice rather than being captured from the caller.
     */
    @FunctionalInterface
    public interface BehaviorFactory<M> {
        Behavior<M> create(ActorContext<M> context) throws Exception;
    }

    /**
     * Marker for mutable guest state created on an actor's own execution
     * domain. The runtime validates ownership before admitting it as persistent
     * source-actor state.
     */
    public interface ActorOwnedGuestState {
        ActorId ownerActorId();

        /**
         * Compiler-supplied metadata, never a guest-controlled state field.
         * True gates DATA receive invocations, NOT unrelated receiver methods.
         * Legacy host code executors default to non-serial declarations.
         */
        default boolean serialReceive() { return false; }

        /** A failed unary step consumes the only continuation of this actor. */
        default boolean terminalRequestFailure() { return false; }

        /** Only compiler-proven stateless or sealed-state source actors qualify. */
        default boolean reentrantSourceReceive() { return false; }

        /** Compiler-sealed source state, inaccessible to guest objects. */
        default SealedScalarState sealedScalarState() { return null; }
        default CompiledScalarState compiledScalarState() { return null; }
        default SealedOwnedState sealedOwnedState() { return null; }

        /**
         * Frees native storage of a state an upgrade replaced or abandoned. Runs
         * on the owning actor's turn; state still live at retirement goes with
         * the actor heap instead.
         */
        default void releaseState() { }

        /**
         * From now on this state can undo an unfinished step (atto-spec chapter
         * 18, "Commit"). False if it cannot; then its actor is not restarted.
         * All three run on the owning actor's turn.
         */
        default boolean trackSteps() { return false; }
        /** Whether the unfinished step has written to the state. True also if this state cannot tell. */
        default boolean stepChanged() {
            SealedActorStateRegion region = sealedRegion(this);
            return region == null || region.stepChanged();
        }
        default void commitStep() { }
        default void rollbackStep() { }
    }

    private static SealedActorStateRegion sealedRegion(ActorOwnedGuestState state) {
        if (state instanceof SealedActorStateRegion region) return region;
        CompiledScalarState compiled = state == null ? null : state.compiledScalarState();
        if (compiled != null) return compiled.region();
        SealedScalarState scalar = state == null ? null : state.sealedScalarState();
        return scalar == null ? null : scalar.region();
    }

    /**
     * Constrained compiler/interpreter bridge for source actor classes.
     *
     * <p>The executor is shared code, not actor state. It must be bound to one
     * immutable CodeImage identity. Mutable state is created only through
     * initializeActor after the ActorContext is installed, and subsequent
     * mailbox turns receive that actor-owned state explicitly.</p>
     */
    public interface ActorCodeExecutor {
        SharedCodeImageStore.CodeImage codeImage();

        default boolean servesUnaryHttp(String actorTypeName) { return false; }

        /** Declared durable, and this executor has no storage for it. Such an actor may not run in memory only. */
        default boolean lacksStorage(String actorTypeName) { return false; }

        ActorOwnedGuestState initializeActor(
                String actorTypeName,
                ActorContext<Object> context) throws Exception;

        default ActorOwnedGuestState initializeActorWithArgs(String actorTypeName,
                ActorContext<Object> context, List<Object> arguments) throws Exception {
            if (!arguments.isEmpty()) throw new SecurityException("executor does not admit startup arguments");
            return initializeActor(actorTypeName, context);
        }

        default ActorOwnedGuestState initializeActor(
                String actorTypeName, ActorContext<Object> context, Map<String, Long> startup) throws Exception {
            if (!startup.isEmpty()) throw new IllegalArgumentException("executor does not support actor init");
            return initializeActor(actorTypeName, context);
        }

        void receiveActor(
                String actorTypeName,
                ActorOwnedGuestState state,
                ActorInboxMail<Object> mail,
                ActorContext<Object> context) throws Exception;

        /**
         * A message is finished: its receive returned normally, also when it was
         * suspended in between. Runs on the actor's own turn, before drain
         * observers hear of it. A failure here is a failure of the actor.
         */
        default void receiveFinished(
                String actorTypeName,
                ActorOwnedGuestState state,
                ActorContext<Object> context) throws Exception {
        }

        /**
         * Starts the rest of a start whose {@code on_start} waits, as a task of
         * the actor. The actor is ready when it completes, and takes no mail
         * until then. Null if the start is over already, which is the usual case.
         */
        default OresFuture<?> startHook(String actorTypeName, ActorOwnedGuestState state) { return null; }

        /** {@link #startHook} completed: checks what it left. Runs on the actor's own turn. */
        default void startHookDone(String actorTypeName, ActorOwnedGuestState state) { }

        /** Whether {@code tear_down} of this actor can wait. It then runs through {@link #startTearDown}. */
        default boolean tearDownWaits(String actorTypeName) { return false; }

        /** Whether the end of such an actor runs code of the program. */
        default boolean hasTearDown(String actorTypeName) { return false; }

        /** Starts a {@code tear_down} that waits, as a task of the actor, which still has everything it owns. */
        default OresFuture<?> startTearDown(
                String actorTypeName, ActorOwnedGuestState state, ActorContext<Object> context) {
            throw new UnsupportedOperationException("actor executor cannot wait in tear_down");
        }

        /**
         * Once-only, actor-affine teardown before owned state is released, for a
         * {@code tear_down} that does not wait.
         * A default no-op preserves existing host ActorCodeExecutor bridges.
         */
        default void tearDownActor(
                String actorTypeName,
                ActorOwnedGuestState state,
                ActorContext<Object> context) throws Exception {
        }

        /**
         * What the next incarnation of a failed actor starts from: the values of
         * its last committed step, which {@code state} holds again by now. Null
         * if they cannot be handed over, for example because a field holds an
         * object that the failed step may have changed; then the actor ends.
         */
        default Object committedState(String actorTypeName, ActorOwnedGuestState state) { return null; }

        /** The state of the next incarnation, in its new heap. Like a start, except that init does not run again. */
        default ActorOwnedGuestState restartActor(
                String actorTypeName, Object committed, ActorContext<Object> context) throws Exception {
            throw new UnsupportedOperationException("actor executor cannot restart an actor");
        }

        /** Tells the program's operator about a failure, on the actor's own turn. */
        default void reportFailure(String actorTypeName, Throwable failure, boolean restarts) { }

        /** Tells the program's operator that a cleanup before a restart failed, on the actor's own turn. */
        default void reportCleanupFailure(String actorTypeName, Throwable failure) { }

        /**
         * This code is on trial (atto-spec chapter 27 section 3.5): the actor keeps the state that it had under
         * {@code earlier}, and can go back to it. Null: it no longer does. May come from any thread.
         */
        default void trialKeeps(String actorTypeName, ActorCodeExecutor earlier) { }

        /**
         * This code failed for good, so the actor starts again on {@code earlier}, or, if this is that code,
         * with the state it had before its upgrade. On the actor's own turn.
         *
         * @param lostChanges how many steps had changed the state since, if that could not be carried back
         */
        default void wentBack(String actorTypeName, ActorCodeExecutor earlier, Throwable cause, long lostChanges) { }

        /** Memory is short, so the actor keeps no earlier state and cannot go back to it. */
        default void keepsNoState(String actorTypeName) { }

        /** So many messages waited that the code the actor went back to cannot read. They are lost. */
        default void lostMail(String actorTypeName, long messages) { }

        /** A panic, or what counts as one, skips the cleanup of an actor. */
        default boolean isPanic(Throwable failure) { return false; }

        /**
         * Compiler-owned source supervisor hook. Until source lowering exists,
         * the default is the same fail-closed escalation as host Behavior.
         */
        default void onChildFailure(
                String actorTypeName,
                ActorOwnedGuestState state,
                ActorFailureNotice notice,
                ActorContext<Object> context) throws Exception {
            throw new ActorChildFailureException(notice);
        }

        /**
         * Compiler-declared hot-upgrade identities for one actor type. Only
         * {@code codeSha256} may differ between generation N and N+1 of an
         * in-place source upgrade. The default refuses: an executor that
         * declares no state schema cannot be hot-upgraded.
         */
        default SourceUpgradeIdentity upgradeIdentity(String actorTypeName) {
            throw new UnsupportedOperationException(
                    "actor executor declares no hot-upgrade identity");
        }

        /** Whether the message has the type that this version's receive declares. */
        default boolean acceptsMessage(String actorTypeName, Object message) {
            throw new UnsupportedOperationException(
                    "actor executor declares no message type");
        }

        /**
         * A message as this version's receive reads it, or null if it cannot
         * read it. Another version of the code may have made the message; then
         * this version reads it if both define it the same way.
         */
        default Object messageFor(String actorTypeName, Object message) { return message; }

        /** Whether this code answers a typed request: it has the same class, with the same answer type. */
        default boolean readsRequest(String actorTypeName, Object packet) { return true; }

        /**
         * LLVM-equal image ids (FNV-1a-64 over the canonical state, DATA
         * protocol and CONTROL contract strings of AttoActorCodeImageV1.hpp),
         * for deploy records and telemetry that compare across backends. The
         * CONTROL id uses the shared v1 string without Java-only suffixes.
         */
        default CrossBackendImageIds crossBackendImageIds(String actorTypeName) {
            throw new UnsupportedOperationException(
                    "actor executor declares no cross-backend image ids");
        }

        /**
         * Bounded, deterministic checkpoint of actor-owned state. Runs on the
         * actor's own turn with generation N drained; must not perform I/O,
         * suspend, or serialize identities, capabilities, refs or handles.
         */
        default byte[] snapshotActorState(
                String actorTypeName,
                ActorOwnedGuestState state,
                ActorContext<Object> context) throws Exception {
            throw new UnsupportedOperationException(
                    "actor executor does not support state snapshot");
        }

        /**
         * The canonical state descriptor of the version that wrote a checkpoint,
         * read from the checkpoint itself, which names its fields and their
         * types. It does not say which were {@code val}, so all are given as {@code let};
         * no migration rule depends on that.
         */
        default String checkpointStateDescriptor(String actorTypeName, byte[] snapshot) {
            throw new UnsupportedOperationException(
                    "actor executor does not describe checkpoints");
        }

        /** The state fields that can hold an {@code ActorRef}, also inside an enum. Such state cannot be stored. */
        default List<String> stateFieldsWithReferences(String actorTypeName) { return List.of(); }

        /**
         * Rebuild actor-owned state from a checkpoint produced under the same
         * state schema, instead of running the candidate's initializer. The
         * context reports the candidate code image.
         */
        default ActorOwnedGuestState restoreActorState(
                String actorTypeName,
                byte[] snapshot,
                ActorContext<Object> context) throws Exception {
            throw new UnsupportedOperationException(
                    "actor executor does not support state restore");
        }

        /**
         * Rebuild actor-owned state from a checkpoint produced under an older
         * state schema ({@code fromStateDescriptor}, the installed executor's
         * canonical descriptor). The candidate applies the derived migration
         * of {@link AttoActorStateMigratorV1}: carry same name and type,
         * initialize new fields from compile-time constant initializers, and
         * refuse everything else. It must not run {@code on_start}.
         */
        default ActorOwnedGuestState migrateActorState(
                String actorTypeName,
                String fromStateDescriptor,
                byte[] snapshot,
                ActorContext<Object> context) throws Exception {
            throw new UnsupportedOperationException(
                    "actor executor does not support state migration");
        }

        /**
         * Rebuild a checkpoint of this executor's own schema as one of an older
         * schema, with this version's {@code downgrade to} block for it. Runs
         * under this executor's code image; the older executor then restores the
         * result like its own checkpoint.
         */
        default byte[] downgradeActorState(
                String actorTypeName,
                String toStateDescriptor,
                byte[] snapshot,
                ActorContext<Object> context) throws Exception {
            throw new UnsupportedOperationException(
                    "actor executor does not support state downgrade");
        }
    }

    /**
     * Identities a compiled source actor declares for hot upgrade: its code,
     * its persistent state schema, its DATA message ABI, and its CONTROL
     * contract with its supervisor (child-failure and teardown hooks). Each is
     * a lowercase SHA-256 hex string.
     *
     * <p>An executor that supports schema-changing upgrades also declares its
     * canonical state descriptor ({@code atto.actor.state.v1|T|i:name:type:mut|let|},
     * byte-identical to LLVM's {@code state_schema_canonical}) and the new-field
     * names whose initializer is a compile-time constant. Without them, any
     * schema change is refused.</p>
     *
     * <p>{@code upgradesFrom} and {@code downgradesTo} hold the fields, by name
     * and type, that each {@code upgrade from} and {@code downgrade to} block of
     * this version names. A block that names exactly the other version's fields
     * replaces the derived migration.</p>
     *
     * <p>{@code messageAbi} is the text behind {@code messageAbiSha256}. Without
     * it, or if it names a type that only this very code knows, the message type
     * cannot change in an upgrade.</p>
     */
    public record SourceUpgradeIdentity(
            String codeSha256,
            String stateSchemaSha256,
            String messageAbiSha256,
            String controlContractSha256,
            String stateDescriptor,
            Set<String> constantInitializedFields,
            Set<Map<String, String>> upgradesFrom,
            Set<Map<String, String>> downgradesTo,
            String messageAbi) {
        public SourceUpgradeIdentity {
            if (messageAbi != null && !SourceActorCheckpointCodecV1.digest(messageAbi).equals(messageAbiSha256))
                throw new IllegalArgumentException("message ABI text does not match its digest");
            upgradesFrom = Set.copyOf(upgradesFrom);
            downgradesTo = Set.copyOf(downgradesTo);
            for (String digest : new String[]{
                    codeSha256, stateSchemaSha256, messageAbiSha256, controlContractSha256}) {
                if (digest == null || !digest.matches("[0-9a-f]{64}")) {
                    throw new IllegalArgumentException(
                            "hot-upgrade identity requires lowercase SHA-256 hex digests");
                }
            }
            if (stateDescriptor != null) AttoActorStateMigratorV1.Descriptor.parse(stateDescriptor);
            constantInitializedFields = constantInitializedFields == null
                    ? Set.of() : Set.copyOf(constantInitializedFields);
        }

        /** Identity of a version without migration blocks. */
        public SourceUpgradeIdentity(String codeSha256, String stateSchemaSha256,
                                     String messageAbiSha256, String controlContractSha256,
                                     String stateDescriptor, Set<String> constantInitializedFields) {
            this(codeSha256, stateSchemaSha256, messageAbiSha256, controlContractSha256,
                    stateDescriptor, constantInitializedFields, Set.of(), Set.of(), null);
        }

        /** Whether two message types can be told apart message by message, so that one may replace the other. */
        public boolean comparesMessagesWith(String otherAbi) {
            return messageAbi != null && otherAbi != null && !messageAbi.contains("?") && !otherAbi.contains("?");
        }

        /** The declared state fields, name to type; empty without a descriptor. */
        private Map<String, String> stateFields() {
            return stateDescriptor == null ? Map.of()
                    : AttoActorStateMigratorV1.Descriptor.parse(stateDescriptor).types();
        }

        /** Whether the candidate has an {@code upgrade from} block for this version's state. */
        boolean upgradesByBlockTo(SourceUpgradeIdentity candidate) {
            return stateDescriptor != null && candidate.upgradesFrom.contains(stateFields());
        }

        /** Whether this version has a {@code downgrade to} block for the candidate's state. */
        boolean downgradesByBlockTo(SourceUpgradeIdentity candidate) {
            return candidate.stateDescriptor != null && downgradesTo.contains(candidate.stateFields());
        }

        /** Same-schema-only identity: no descriptor, so schema changes are refused. */
        public SourceUpgradeIdentity(String codeSha256, String stateSchemaSha256,
                                     String messageAbiSha256, String controlContractSha256) {
            this(codeSha256, stateSchemaSha256, messageAbiSha256, controlContractSha256, null, Set.of());
        }

        /**
         * LLVM-equal {@code state_schema_id}: FNV-1a-64 over the canonical state
         * descriptor, as in AttoActorCodeImageV1.hpp. For deploy records and
         * cohort telemetry that compare images across backends; empty when
         * this executor declares no descriptor.
         */
        public java.util.OptionalLong stateSchemaId() {
            return stateDescriptor == null
                    ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(fnv1a64(stateDescriptor));
        }

        /** FNV-1a-64 (offset 0xcbf29ce484222325, prime 0x100000001b3) over UTF-8 bytes. */
        public static long fnv1a64(String canonical) {
            long hash = 0xcbf29ce484222325L;
            for (byte b : canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                hash ^= (b & 0xffL);
                hash *= 0x100000001b3L;
            }
            return hash;
        }

        /** True when the candidate's state needs a migration rather than a plain restore. */
        boolean migratesStateTo(SourceUpgradeIdentity candidate) {
            return !stateSchemaSha256.equals(candidate.stateSchemaSha256);
        }

        /** Null when compatible, else the first mismatching identity, with a reason. */
        String incompatibilityWith(SourceUpgradeIdentity candidate) {
            if (!messageAbiSha256.equals(candidate.messageAbiSha256)
                    && !comparesMessagesWith(candidate.messageAbi))
                return "DATA message ABI, and the two message types cannot be compared";
            if (!controlContractSha256.equals(candidate.controlContractSha256)) return "CONTROL contract";
            return migratesStateTo(candidate) ? stateIncompatibility(stateDescriptor, downgradesTo, candidate) : null;
        }

        /**
         * Null if state of the schema {@code fromDescriptor} can become the
         * candidate's, else the reason.
         *
         * @param fromDowngradesTo the {@code downgrade to} blocks of the version that has this state
         */
        static String stateIncompatibility(String fromDescriptor, Set<Map<String, String>> fromDowngradesTo,
                                           SourceUpgradeIdentity candidate) {
            if (fromDescriptor == null || candidate.stateDescriptor == null) {
                return "state schema (no canonical state descriptor for a derived migration)";
            }
            var from = AttoActorStateMigratorV1.Descriptor.parse(fromDescriptor);
            var to = AttoActorStateMigratorV1.Descriptor.parse(candidate.stateDescriptor);
            if (!from.actorType().equals(to.actorType())) return "state schema (actor type changed)";
            if (candidate.upgradesFrom.contains(from.types()) || fromDowngradesTo.contains(to.types())) return null;
            List<AttoActorStateMigratorV1.Step> steps = AttoActorStateMigratorV1.plan(from, to).steps();
            // Removal and retype first: a rename is a removal plus a new field,
            // and the removal is the real reason it cannot be derived.
            for (AttoActorStateMigratorV1.Step step : steps) {
                if (step instanceof AttoActorStateMigratorV1.Drop drop) {
                    return "state schema (removed field " + drop.name() + " needs an explicit drop)";
                }
                if (step instanceof AttoActorStateMigratorV1.NeedsHandler retype) {
                    return "state schema (field " + retype.name() + " retyped "
                            + retype.oldType() + " -> " + retype.newType() + " needs a handler)";
                }
            }
            for (AttoActorStateMigratorV1.Step step : steps) {
                if (step instanceof AttoActorStateMigratorV1.Initialize init
                        && !candidate.constantInitializedFields.contains(init.name())) {
                    return "state schema (new field " + init.name()
                            + " has no compile-time constant initializer, or on_start assigns it)";
                }
            }
            return null;
        }
    }

    /** LLVM-equal {@code state_schema_id}, {@code protocol_id} and CONTROL contract id. */
    public record CrossBackendImageIds(long stateSchemaId, long protocolId, long controlId) {
        public static CrossBackendImageIds of(String stateCanonical, String protocolCanonical,
                                              String controlCanonical) {
            return new CrossBackendImageIds(SourceUpgradeIdentity.fnv1a64(stateCanonical),
                    SourceUpgradeIdentity.fnv1a64(protocolCanonical),
                    SourceUpgradeIdentity.fnv1a64(controlCanonical));
        }
    }

    @FunctionalInterface
    interface UnderCode<T> {
        T run(ActorContext<Object> context) throws Exception;
    }

    /**
     * Run one step of an actor's turn under another version of its code. A
     * compiled image may allocate state only under its own turn identity, so
     * the turn names that version for exactly this call.
     */
    static <T> T underCodeOf(ActorCodeExecutor version, ActorContext<Object> actor, UnderCode<T> step)
            throws Exception {
        return underCodeOf(version, actor, null, step);
    }

    /** @param references the actors named by the state of a live upgrade, or null for saved state */
    static <T> T underCodeOf(ActorCodeExecutor version, ActorContext<Object> actor,
            ActorUpgradeReferences references, UnderCode<T> step) throws Exception {
        SharedCodeImageStore.CodeImage image = version.codeImage();
        ActorContext<Object> context = ActorCell.upgradeContext(actor, Optional.of(image), references);
        ActorExecutionContext installed = CURRENT_ACTOR_EXECUTION.get();
        CURRENT_ACTOR_EXECUTION.set(installed.withCodeImage(image));
        try {
            return step.run(context);
        } finally {
            CURRENT_ACTOR_EXECUTION.set(installed);
        }
    }

    /** Runtime bound on the state that one live upgrade moves. A stored checkpoint has at most 1 MiB. */
    static final int MAX_SOURCE_CHECKPOINT_BYTES = 1 << 26;

    public interface ActorContext<M> {
        ActorRef<M> self();
        ActorRuntime runtime();
        IsolatePolicy policy();
        ActorKind kind();
        Optional<ActorMemorySlice> privateMemory();

        /**
         * Semantic allocation domain for this actor. The result is stable across
         * carrier migration and scheduler suspension/resume.
         */
        default AllocationDomain allocationDomain() {
            return runtime().currentAllocationDomain();
        }

        /**
         * This actor incarnation's private 32-bit heap (spec chapter 27).
         * Usable only during this actor's own turn.
         */
        default ActorNativeArena heap() {
            throw new UnsupportedOperationException("this ActorContext has no actor heap");
        }

        /**
         * Current admitted mailbox envelope, present only while onMessage is
         * executing. Startup/factory code has no current mail.
         */
        default Optional<ActorInboxMail<M>> currentMail() {
            return Optional.empty();
        }

        /**
         * The one immutable code image explicitly whitelisted for this actor.
         *
         * <p>This is intentionally not a store/lookup API. Untrusted and
         * private actors cannot enumerate or resolve adjacent code units; the
         * supervisor/compiler must attach the exact image at spawn time.</p>
         */
        default Optional<SharedCodeImageStore.CodeImage> codeImage() {
            return Optional.empty();
        }

        /** Where a live upgrade keeps the actor references it moves; empty at any other time. */
        default Optional<ActorUpgradeReferences> upgradeReferences() {
            return Optional.empty();
        }

        /**
         * Resolve a group the current actor has already joined. ActorGroupId is
         * an immutable scalar and is safe to retain in private actor state.
         */
        default ActorGroup actorGroup(ActorGroupId id) {
            return runtime().actorGroup(id);
        }
    }

    /**
     * Opaque runtime handle used by Future/channel completion plumbing to
     * re-enter one actor through its serialized mailbox lane.
     *
     * <p>The handle carries no guest-callable callback surface. Completion
     * threads may only enqueue a runtime continuation; they never execute guest
     * code directly.</p>
     */
    /** One requested hot upgrade: its plan, its outcome Future and its deadline. */
    private static final class PendingUpgrade<M> {
        final ActorUpgrade<M> plan;
        final OresFuture<ActorUpgrade.Result> result = new OresFuture<>();
        volatile java.util.concurrent.ScheduledFuture<?> deadline;
        // Guarded by the cell's lifecycleLock.
        boolean cancelIssued;
        private long cancelledWork;
        /** Queued messages that generation N still takes: up to the last one that only it can read. */
        long oldMail;
        /** What CANCEL left of it, at the head of the queue. Under ROLL_BACK there is none at the switch. */
        long leftMail;
        /** Source actors: both generations declare the same message type. */
        boolean sameMessages;
        // Written on the actor's own turn only.
        long rejected;
        long lostChanges;
        boolean heapMigrated;
        long generation;

        PendingUpgrade(ActorUpgrade<M> plan) {
            this.plan = plan;
        }

        void settle(ActorUpgrade.Outcome outcome, long installedGeneration, boolean migrated, String failureType) {
            result.completeFromRuntime(new ActorUpgrade.Result(
                    outcome, installedGeneration, rejected, migrated, failureType, cancelledWork, lostChanges));
        }

        void settleCommitted() {
            settle(ActorUpgrade.Outcome.COMMITTED, generation, heapMigrated, "");
        }
    }

    public static final class ContinuationTarget {
        private final ActorId actorId;
        // A non-static inner target implicitly retains its ActorRuntime even
        // if the actor cell is weakly captured. A foreign pending Future must
        // not pin an entire closed runtime through this completion capability.
        private final java.lang.ref.WeakReference<ActorRuntime> originatingRuntime;
        // Identity, not merely ActorId, fences a reused hot-reload incarnation.
        private final java.lang.ref.WeakReference<ActorCell<?>> capturedCell;
        // A continuation resumes only on the code generation that captured it
        // (spec ch. 27 rule 11): after a hot upgrade it is refused, fail closed.
        private final long turnFence;

        private ContinuationTarget(ActorRuntime runtime, ActorCell<?> cell) {
            this.originatingRuntime = new java.lang.ref.WeakReference<>(
                    Objects.requireNonNull(runtime, "runtime"));
            this.actorId = cell.ref.id();
            this.capturedCell = new java.lang.ref.WeakReference<>(cell);
            this.turnFence = cell.turnFence;
        }

        public ActorId actorId() {
            return actorId;
        }

        private ActorCell<?> currentCell(ActorRuntime runtime) {
            ActorCell<?> cell = capturedCell.get();
            return cell != null && runtime.actors.get(actorId) == cell ? cell : null;
        }

        private ActorCell<?> currentCell() {
            ActorRuntime runtime = originatingRuntime.get();
            return runtime == null ? null : currentCell(runtime);
        }

        private boolean enqueue(Runnable continuation) {
            ActorRuntime runtime = originatingRuntime.get();
            ActorCell<?> cell = runtime == null ? null : currentCell(runtime);
            return cell != null && cell.turnFence == turnFence
                    && runtime.enqueueContinuation(cell, turnFence, continuation);
        }
    }

    /**
     * Package-private runtime proof hook, not exposed to Oreslang source:
     * actor methods, continuation callbacks and lifecycle cleanup must all
     * execute with the same temporary physical owner and active turn lease.
     */
    boolean currentThreadOwnsActorExecutionLease() {
        ActorCell<?> cell = currentActor.get();
        if (cell == null) return false;
        synchronized (cell.lifecycleLock) {
            return cell.carrierActive && cell.scheduled.get()
                    && cell.carrierOwnerThread == Thread.currentThread()
                    && cell.activeTurns == 1;
        }
    }

    // Runtime-only owner proof for state that survives carrier migration.
    // The cell identity, code generation and active lease all must match.
    boolean ownsCountedCursorTurn(ContinuationTarget target) {
        ActorCell<?> cell = target.currentCell(this);
        if (target.originatingRuntime.get() != this || cell == null
                || currentActor.get() != cell) return false;
        synchronized (cell.lifecycleLock) {
            return !cell.stopped.get() && !cell.finalized
                    && cell.turnFence == target.turnFence
                    && cell.carrierActive && cell.scheduled.get()
                    && cell.carrierOwnerThread == Thread.currentThread()
                    && cell.activeTurns == 1;
        }
    }

    /**
     * Host-only authority for one exact DATA receive, not merely the actor
     * incarnation. It may migrate carriers only while the same receive is
     * still admitted. No guest callback executes under the lifecycle monitor.
     */
    static final class CombinationTurnAuthority {
        private final ContinuationTarget target;
        private final long mailSequence;
        private CombinationTurnAuthority(ContinuationTarget target, long mailSequence) {
            this.target = target;
            this.mailSequence = mailSequence;
        }

        private ActorCell<?> cell() {
            var runtime = target.originatingRuntime.get();
            var cell = runtime == null ? null : target.currentCell(runtime);
            if (cell == null || runtime.currentActor.get() != cell)
                throw new IllegalStateException("foreign combination receive");
            return cell;
        }

        private void checkLocked(ActorCell<?> cell) {
            if (cell.stopped.get() || cell.finalized || cell.sealing || cell.endRequested)
                throw new java.util.concurrent.CancellationException("combination receive stopped");
            if (cell.turnFence != target.turnFence
                    || cell.activeMail == null || cell.activeMail.sequence() != mailSequence
                    || cell.activeReceivePermit == null
                    || !cell.carrierActive || !cell.scheduled.get()
                    || cell.carrierOwnerThread != Thread.currentThread() || cell.activeTurns != 1)
                throw new IllegalStateException("stale combination receive");
        }

        void check() {
            var cell = cell();
            synchronized (cell.lifecycleLock) { checkLocked(cell); }
        }

        // Exactly one host channel/policy commit; publication remains the
        // caller's responsibility after this monitor has been released.
        ChannelRuntime.PolicyCombinationProbe.Outcome commit(
                java.util.function.Supplier<ChannelRuntime.PolicyCombinationProbe.Outcome> operation) {
            var cell = cell();
            synchronized (cell.lifecycleLock) {
                checkLocked(cell);
                return operation.get();
            }
        }
    }

    CombinationTurnAuthority captureCombinationTurnAuthority() {
        var target = captureCurrentContinuationTarget();
        var cell = target.currentCell(this);
        if (cell == null) throw new IllegalStateException("missing combination actor");
        synchronized (cell.lifecycleLock) {
            if (cell.activeMail == null) throw new IllegalStateException("combination requires DATA receive");
            var authority = new CombinationTurnAuthority(target, cell.activeMail.sequence());
            authority.checkLocked(cell);
            return authority;
        }
    }

    // Register the active round as an actor-owned Future and queue a
    // continuation only after its physical notification-drain receipt.
    // The callback itself carries the receipt. Receipt listeners may run
    // out of order when added after notificationDrainComplete is published;
    // do not depend on one listener setting a flag before another enqueues.
    void ownTrackedCountedRound(ContinuationTarget target, OresFuture<?> round) {
        Objects.requireNonNull(round);
        if (!ownsCountedCursorTurn(target)) {
            round.cancel(false);
            throw new IllegalStateException("tracked counted round lost its actor turn");
        }
        ActorCell<?> cell = target.currentCell(this);
        if (cell == null || !ownFuture(cell, round, false)) {
            round.cancel(false);
            throw new IllegalStateException("tracked counted round denied by actor lifecycle");
        }
    }

    void enqueueCountedRoundRetirement(OresFuture<?> round,
            ContinuationTarget target, Runnable continuation) {
        Objects.requireNonNull(round);
        Objects.requireNonNull(continuation);
        if (!ownsCountedCursorTurn(target)) {
            round.cancel(false);
            throw new IllegalStateException("counted cursor requires its owning actor turn");
        }
        ActorCell<?> cell = target.currentCell(this);
        if (cell == null || !ownFuture(cell, round, false)) return;
        round.whenNotificationsDrainedRuntime(() -> target.enqueue(continuation));
    }

    public ContinuationTarget captureCurrentContinuationTarget() {
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "deferred actor continuation requires an executing actor turn");
        }
        return new ContinuationTarget(this, cell);
    }

    /**
     * Bind a runtime Future to the current actor lifetime. Outside an actor
     * turn the Future remains independently owned by its caller.
     */
    public <T> OresFuture<T> ownCurrentActorFuture(OresFuture<T> future) {
        Objects.requireNonNull(future, "future");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) return future;

        if (!ownFuture(cell, future, true)) {
            return future;
        }
        return future;
    }


    /**
     * Gracefully terminate the actor whose source turn is currently executing.
     * This is the lowering target for actor-local `self.end()`; it carries no
     * authority to stop siblings or unrelated actors.
     */
    public void endCurrentActor() {
        requireCallerRuntimeAffinity("end current actor");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "self.end is only valid during an actor execution turn");
        }
        cell.requestEnd(null);
    }

    /**
     * Gracefully terminate the current actor and register one final synchronous
     * cleanup action. This is the lowering target for self.end_with_cleanup(...).
     * The mailbox is sealed immediately, so no later receive turn can begin.
     * Cleanup runs exactly once after the current turn body returns, while
     * actor-local state is still alive, and before outputs close or done settles.
     */
    public void endCurrentActorWithCleanup(Runnable finalCleanup) {
        Objects.requireNonNull(finalCleanup, "finalCleanup");
        requireCallerRuntimeAffinity("end current actor with cleanup");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "self.end_with_cleanup is only valid during an actor execution turn");
        }
        cell.requestEnd(finalCleanup);
    }

    /**
     * Publish one data-only value from the currently executing actor to its
     * read-only parent-observable output stream.
     *
     * <p>This is bounded and non-blocking: a full stream fails the actor turn
     * rather than parking a carrier or growing an unbounded waiter queue.</p>
     */
    public void emitCurrentActorOutput(Object value) {
        requireCallerRuntimeAffinity("emit actor output");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "self.send is only valid during an actor execution turn");
        }
        Objects.requireNonNull(
                value,
                "actor output values cannot be null; use Option<T>");

        validateMessageGraph(value);
        // Output streams are data-only. Do not let ActorRef/shared-memory/mutex
        // capabilities escape through a surface that looks like serialized data.
        rejectDataFreezeCapabilities(
                value,
                new IdentityHashMap<>(),
                0);
        if (cell.kind == ActorKind.UNTRUSTED) {
            rejectUntrustedInboundCapabilities(
                    value,
                    new IdentityHashMap<>(),
                    0);
        }

        Object prepared = isPrivateKind(cell.kind)
                ? isolateCopy(value)
                : freezeForTransport(value);
        long bytes = estimateFrozenBytes(
                prepared,
                new IdentityHashMap<>(),
                0);
        cell.reserveOutput(bytes);

        ActorOutputEnvelope envelope = null;
        boolean admitted = false;
        // Publication must outlive the authority critical section. A committed
        // reader may need runtimeLifecycleLock, which host sends take before
        // the actor lock. The resource also preserves a primary failure.
        try (var publication = new ChannelRuntime.DeferredCommit()) {
            try {
                synchronized (cell.lifecycleLock) {
                    if (!cell.acceptsActorOutputLocked()) {
                        throw terminated(cell.ref);
                    }
                    if (cell.forceKillFenced) {
                        throw new IllegalStateException(
                                "actor " + cell.ref.id()
                                        + " is fenced while force cancellation is pending");
                    }

                    long sequence = cell.nextOutputSequence;
                    long nextSequence;
                    try {
                        nextSequence = Math.addExact(sequence, 1L);
                    } catch (ArithmeticException exhausted) {
                        throw new IllegalStateException(
                                "actor output sequence exhausted for "
                                        + cell.ref.id(),
                                exhausted);
                    }

                    envelope = new ActorOutputEnvelope(
                            new ActorOutput<>(
                                    cell.ref.id(),
                                    sequence,
                                    prepared),
                            () -> cell.releaseOutput(bytes));
                    if (!cell.outputChannel.tryWriteDeferred(envelope, publication)) {
                        throw new IllegalStateException(
                                "actor output stream limit exceeded for "
                                        + cell.ref.id());
                    }
                    cell.nextOutputSequence = nextSequence;
                    admitted = true;
                }
            } finally {
                if (!admitted) {
                    if (envelope != null) envelope.close();
                    else cell.releaseOutput(bytes);
                }
            }
        }
    }

    /**
     * Start a cancellable source `task { }` with the current actor as its
     * physical scheduler and lifetime owner. This is the actor equivalent of
     * OresScheduler.startTracked: no guest Task is submitted to the VM root
     * (supervisor CONTROL) executor, nor to a freshly allocated task pool.
     *
     * Captures must already have passed compiler COPY/MOVE/Send admission.
     * Untrusted actors fail closed here until their quota-aware tracked Task
     * handle integration is available; startActorTask remains their existing
     * budgeted source async-call entry.
     */
    public <T> TaskHandle<T> startTrackedActorTask(OresScheduler.Task<T> task) {
        return startTrackedActorTask(null, task);
    }

    /**
     * The same for a child of a task scope that this actor opened. The scope
     * and the actor both own the child: whichever ends first cancels it.
     */
    public <T> TaskHandle<T> startScopedActorTask(TaskScope scope, OresScheduler.Task<T> task) {
        return startTrackedActorTask(Objects.requireNonNull(scope, "scope"), task);
    }

    /** The next source task would overflow the running actor's continuation queue. */
    public boolean currentActorTaskQuotaExhausted() {
        ActorCell<?> cell = currentActor.get();
        return cell != null && cell.sourceContinuationQuotaExhausted();
    }

    private <T> TaskHandle<T> startTrackedActorTask(TaskScope scope, OresScheduler.Task<T> task) {
        Objects.requireNonNull(task, "task");
        ActorCell<?> cell = currentActor.get();
        if (cell == null || !currentThreadOwnsActorExecutionLease()
                || CURRENT_ACTOR_EXECUTION.get() == null
                || CURRENT_ACTOR_EXECUTION.get().runtime() != this
                || !CURRENT_ACTOR_EXECUTION.get().actorId().equals(cell.ref.id())) {
            throw new SecurityException(
                    "tracked actor Task requires the authenticated actor carrier turn");
        }
        if (cell.kind == ActorKind.UNTRUSTED) {
            throw new SecurityException(
                    "untrusted tracked actor Tasks require actor-cohort quota admission");
        }
        OresScheduler scheduler = cell.sourceScheduler();
        if (scope != null && !scope.runsOn(scheduler))
            throw new SecurityException("a task scope belongs to the actor that opened it");
        TaskHandle<T> handle = scope == null ? scheduler.startTracked(task) : scope.startTask(task);
        // Task result completion is not physical retirement; the scheduler's
        // STOP/quiescence barrier retains actor resources through the last turn.
        ownCurrentActorFuture(handle.result());
        return handle;
    }

    /**
     * Start one stackless source continuation in the current actor's logical
     * scheduler. The scheduler's executor is mailbox-backed, so every resume
     * is serialized with ordinary actor messages and uses no second concurrency
     * identity or carrier pool.
     */
    public <T> OresFuture<T> startActorTask(OresScheduler.Task<T> task) {
        return startActorTask(task, false);
    }

    /** Why the current actor is ending or being restarted, or null. */
    public Throwable currentActorFailure() {
        ActorCell<?> cell = currentActor.get();
        if (cell == null) return null;
        synchronized (cell.lifecycleLock) {
            PendingRestart restart = cell.restart;
            if (restart == null) return cell.ref.terminationCause.get();
            return restart.cleanupPanic != null ? restart.cleanupPanic : restart.cause;
        }
    }

    /**
     * A cleanup of the current actor failed while the actor waits to restart. What
     * the cleanup wrote since its last {@code await} is undone. After a panic the
     * actor's other cleanups do not run.
     */
    public void noteCurrentActorCleanupFailure(Throwable failure, boolean panic) {
        ActorCell<?> cell = currentActor.get();
        if (cell != null) cell.cleanupFailed(failure, panic);
    }

    /** A receive or task of the current actor reached an {@code await}, which commits its step. */
    public void commitCurrentActorStep() {
        ActorCell<?> cell = currentActor.get();
        if (cell != null) cell.commitStep();
    }

    /** Compiler entry for the stackless DATA receive itself, not a detached task. */
    public <T> OresFuture<T> startActorReceiveTask(OresScheduler.Task<T> task) {
        return startActorTask(task, true);
    }

    private <T> OresFuture<T> startActorTask(OresScheduler.Task<T> task, boolean receive) {
        Objects.requireNonNull(task, "task");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "source actor task requires an executing actor turn");
        }
        if (cell.kind != ActorKind.UNTRUSTED) {
            // Initial actor-task admission runs under the actor's single-writer
            // mailbox turn. When the reserved continuation lane is already
            // exhausted, settle THIS task with the precise capacity failure
            // before fail-stop cancels the existing admitted scheduler tasks.
            // Otherwise termination can race scheduler admission and replace
            // the rejected Future's outcome with generic cancellation.
            if (cell.sourceContinuationQuotaExhausted()) {
                RejectedExecutionException rejected = new RejectedExecutionException(
                        "actor source continuation mailbox capacity exhausted for "
                                + cell.ref.id());
                OresFuture<T> refusal = OresFuture.failed(rejected);
                cell.fail(new IllegalStateException(
                        "actor internal continuation queue overflow (source task cleanup) for "
                                + cell.ref.id(), rejected));
                return refusal;
            }
            return cell.sourceScheduler().start(receive ? cell.bindReceiveTask(task) : task);
        }
        checkTenantEntry();
        // Do not mint multiple independent root budgets from one physical
        // mailbox turn. While one source-task cohort is live, its nested
        // tasks share the same quota; a second top-level task fails closed.
        // Separate actor messages cannot defeat this rule while a source task
        // is still suspended.
        UntrustedLogicalQuota inheritedQuota = CURRENT_UNTRUSTED_QUOTA.get();
        synchronized (cell.lifecycleLock) {
            // Unlike the physical-cohort count, this remains charged while a
            // terminal Future subscriber is blocked AFTER guest quiescence.
            if (cell.activeUntrustedTimedAdmissions >=
                    UNTRUSTED_TIMED_SOURCE_ADMISSION_SLOTS) {
                throw new RejectedExecutionException(
                        "untrusted actor timed source-task admission is full");
            }
            if (inheritedQuota == null) {
                if (cell.activeUntrustedSourceQuota != null) {
                    throw new SecurityException(
                            "untrusted actor already has an active logical source-task quota");
                }
                long nowCpu = currentThreadCpuNanos();
                long alreadyCpu = nowCpu >= 0 && cell.turnStartedCpuNanos >= 0
                        ? Math.max(0L, nowCpu - cell.turnStartedCpuNanos) : 0L;
                inheritedQuota = new UntrustedLogicalQuota(
                        ActorRuntime.this,
                        cell.ref.id(),
                        cell.policy.maxWallTime().toNanos(),
                        cell.untrustedFuelRemaining,
                        cell.turnStartedWallNanos,
                        alreadyCpu,
                        System::nanoTime,
                        ActorRuntime::currentThreadCpuNanos);
                cell.activeUntrustedSourceQuota = inheritedQuota;
            } else if (inheritedQuota != cell.activeUntrustedSourceQuota
                    || !inheritedQuota.ownedBy(ActorRuntime.this, cell.ref.id())) {
                throw new SecurityException(
                        "untrusted source-task quota belongs to a different actor or runtime");
            }
            // Task creation is not itself a source loop backedge. Without a
            // count cap, nested spawn can retain arbitrarily many queued
            // tasks (and eventually overflow the signed reference counter)
            // before hitting a fuel safepoint.
            if (cell.activeUntrustedSourceTaskCount >= INTERNAL_CONTINUATION_SLOTS) {
                throw new RejectedExecutionException(
                        "untrusted actor logical source-task cohort is full");
            }
            cell.activeUntrustedSourceTaskCount++;
            cell.activeUntrustedTimedAdmissions++;
        }

        UntrustedLogicalQuota quota = inheritedQuota;
        AtomicBoolean physicalQuiescenceConfirmed = new AtomicBoolean();
        AtomicBoolean terminalSubscribersDrained = new AtomicBoolean();
        AtomicBoolean releasedTimedAdmission = new AtomicBoolean();
        Runnable releaseTimedAdmissionOnce = () -> {
            if (releasedTimedAdmission.compareAndSet(false, true)) {
                synchronized (cell.lifecycleLock) {
                    if (cell.activeUntrustedTimedAdmissions <= 0) {
                        throw new IllegalStateException(
                                "untrusted timed source-task admission underflow");
                    }
                    cell.activeUntrustedTimedAdmissions--;
                }
                // Last subscriber drain can happen after the final physical
                // SourceTask receipt. Recheck STOP without a nested monitor.
                cell.sourceTaskCleanupQuiesced();
            }
        };
        Runnable releaseTimedWhenSafe = () -> {
            if (physicalQuiescenceConfirmed.get()
                    && terminalSubscribersDrained.get()) {
                releaseTimedAdmissionOnce.run();
            }
        };
        AtomicBoolean released = new AtomicBoolean();
        Runnable retireOnce = () -> {
            if (released.compareAndSet(false, true)) {
                try {
                    releaseUntrustedSourceTask(cell, quota);
                } finally {
                    // A completed Future is not proof that an untrusted
                    // physical carrier has exited the actor boundary.
                    physicalQuiescenceConfirmed.set(true);
                    releaseTimedWhenSafe.run();
                }
            }
        };
        Runnable notificationsDrained = () -> {
            terminalSubscribersDrained.set(true);
            releaseTimedWhenSafe.run();
        };
        // Preserve the source's verified terminal-unwind contract through
        // budget wrappers: a plain lambda erases CleanupAwareTask and would
        // bypass defer/finally when an untrusted actor Task is cancelled.
        OresScheduler.Task<T> quotaTurn = resume -> {
                UntrustedLogicalQuota previous = CURRENT_UNTRUSTED_QUOTA.get();
                CURRENT_UNTRUSTED_QUOTA.set(quota);
                boolean entered = false;
                try {
                    quota.enter();
                    entered = true;
                    quota.check();
                    OresScheduler.Step<T> result = task.resume(resume);
                    quota.check();
                    return result;
                } finally {
                    try {
                        if (entered) quota.leave();
                    } finally {
                        if (previous == null) CURRENT_UNTRUSTED_QUOTA.remove();
                        else CURRENT_UNTRUSTED_QUOTA.set(previous);
                    }
                }
            };
        OresScheduler.Task<T> quotaChecked =
                task instanceof OresScheduler.CleanupAwareTask<?> source
                        ? OresScheduler.CleanupAwareTask.around(source, quotaTurn)
                        : quotaTurn;
        OresFuture<T> future;
        try {
            // Preserve the original deadline and retirement callbacks. Legacy
            // direct runtimes have no tenant authority and remain quota-only.
            future = cell.sourceScheduler().startTenantTask(
                    quotaChecked, retireOnce, quota.remainingWallNanos(),
                    new UntrustedActorQuotaExceededException(
                            UntrustedActorQuotaExceededException.Resource.WALL_TIME,
                            "untrusted logical task exceeded wall-time budget while suspended"),
                    notificationsDrained,
                    () -> cell.activeUntrustedSourceQuota == quota
                            && (tenantLease == null || tenantLease.permits()));
        } catch (RuntimeException | Error failure) {
            // No task was admitted. Release the pre-reserved quota slot.
            // The scheduler's own retirement callback also claims this
            // once, including a failure published before start() returns.
            try {
                retireOnce.run();
            } finally {
                releaseTimedAdmissionOnce.run();
            }
            throw failure;
        }
        // A caller may cancel the Future while the source turn is still
        // executing. The scheduler invokes retireOnce ONLY after guest
        // carrier quiescence, not merely when the Future settles.
        return future;
    }

    private void releaseUntrustedSourceTask(
            ActorCell<?> cell, UntrustedLogicalQuota quota) {
        synchronized (cell.lifecycleLock) {
            if (cell.activeUntrustedSourceQuota != quota) return;
            if (cell.activeUntrustedSourceTaskCount <= 0) {
                throw new IllegalStateException(
                        "untrusted logical source-task quota retirement underflow");
            }
            if (--cell.activeUntrustedSourceTaskCount == 0) {
                cell.activeUntrustedSourceQuota = null;
            }
        }
    }

    private boolean ownFuture(
            ActorCell<?> cell,
            OresFuture<?> future,
            boolean allowSourceCleanup) {
        return ownFuture(cell, future, allowSourceCleanup, 0L);
    }

    private boolean ownFuture(
            ActorCell<?> cell,
            OresFuture<?> future,
            boolean allowSourceCleanup,
            long expectedFence) {
        // Only an executing scheduler-minted cleanup continuation may create
        // bounded post-STOP resource-close Futures. Captured generic Future
        // callbacks never gain this authority, even for the same ActorId.
        boolean cleanupTurn = allowSourceCleanup
                && currentActor.get() == cell
                && OresScheduler.cancellationCleanupTurn();
        boolean accepted = false;
        boolean cleanupOwned = false;
        synchronized (cell.lifecycleLock) {
            // A stale continuation target has no authority to transfer or
            // cancel a Future on behalf of a successor code generation.
            if (expectedFence != 0L && cell.turnFence != expectedFence)
                return false;
            // Re-registering the same owned Future must not cancel it or
            // charge the bounded cleanup receipts a second time.
            if (cell.pendingOperations.contains(future)) return true;
            if (!cell.finalized && !closed.get()
                    && (!cell.stopped.get()
                            || (cleanupTurn && cell.sourceStopCleanupActive))) {
                cleanupOwned = cell.stopped.get();
                if (!cleanupOwned
                        || cell.pendingCleanupFutures < INTERNAL_CONTINUATION_SLOTS) {
                    accepted = cell.pendingOperations.add(future);
                    if (accepted && cleanupOwned) cell.pendingCleanupFutures++;
                }
            }
            if (!accepted && cleanupTurn && cell.stopped.get()) {
                // Cleanup may not silently swallow a capacity or lifecycle
                // denial and proceed to publish a false clean arena receipt.
                cell.sourceStopCleanupAborted = true;
            }
        }
        if (!accepted) {
            // Cancellation callbacks can reenter actor control: always settle
            // outside lifecycleLock, including capacity-denial failures.
            // A refused continuation (it names a generation) never took the
            // Future over: its producer may still have another consumer.
            if (expectedFence == 0L && !future.isDone()) future.cancel(false);
            return false;
        }

        final boolean cleanupReceipt = cleanupOwned;
        // Do NOT retire actor ownership from this Future's first terminal
        // waiter. Another synchronous subscriber may still hold a reference
        // into this actor's arena, even after isDone() is already visible.
        // The Future's physical notification-drain receipt includes the
        // internal revoker and ALL terminal waiters of the winning settlement.
        future.whenNotificationsDrainedRuntime(() -> {
            boolean notify = false;
            boolean wakeForUpgrade = false;
            synchronized (cell.lifecycleLock) {
                Throwable physicalFailure = future.cancellationHookFailureFromRuntime();
                if (physicalFailure != null) {
                    // A thrown native/I/O revoker cannot become a successful
                    // physical loan receipt merely because cancel() completed.
                    cell.sourceStopCleanupAborted = true;
                    if (cell.stopped.get()) {
                        cell.ref.terminationCause.compareAndSet(null,
                                new OresScheduler.CleanupIncompleteError(
                                        "actor owned Future cancellation hook failed",
                                        physicalFailure));
                    }
                }
                if (cell.pendingOperations.remove(future)) {
                    if (cell.pendingUpgrade != null || cell.restart != null) wakeForUpgrade = true;
                    if (cleanupReceipt) {
                        if (cell.pendingCleanupFutures <= 0) {
                            cell.sourceStopCleanupAborted = true;
                            cell.ref.terminationCause.compareAndSet(null,
                                    new OresScheduler.CleanupIncompleteError(
                                            "actor cleanup Future receipt underflow"));
                        } else {
                            cell.pendingCleanupFutures--;
                        }
                    }
                    notify = cell.stopped.get();
                }
            }
            if (wakeForUpgrade) cell.schedule();
            if (notify) cell.sourceTaskCleanupQuiesced();
        });
        return true;
    }

    /**
     * Register scheduler plumbing only. Future completion enqueues the supplied
     * continuation back to the captured actor; the callback body itself is not
     * run on the producer/completion thread.
     */
    public <T> void enqueueOnCompletion(
            OresFuture<T> future,
            ContinuationTarget target,
            BiConsumer<? super T, ? super Throwable> continuation) {
        Objects.requireNonNull(future, "future");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(continuation, "continuation");
        if (target.originatingRuntime.get() != this) {
            throw new SecurityException("actor continuation target belongs to another runtime");
        }

        ActorCell<?> cell = target.currentCell();
        if (cell == null || !ownFuture(cell, future, false, target.turnFence)) return;

        future.whenCompleteRuntime((value, failure) -> {
            try {
                target.enqueue(() -> continuation.accept(value, failure));
            } catch (RuntimeException | Error admissionFailure) {
                // OresFuture isolates waiter exceptions, so throwing here would
                // lose the continuation silently. A broken mailbox invariant is
                // fatal to the actor; its callback never runs on this thread.
                cell.fail(admissionFailure);
            }
        });
    }

    /**
     * Minted solely by this actor's runtime-owned SourceTask scheduler.
     * It is separate from the public Future continuation target: after STOP,
     * only already-admitted scheduler tasks may cross the cleanup lane.
     * The cell identity check also fences any previous actor incarnation.
     */
    private boolean enqueueSourceTaskContinuation(
            ActorCell<?> cell, Runnable continuation) {
        Objects.requireNonNull(continuation, "continuation");
        if (actors.get(cell.ref.id()) != cell || closed.get()) return false;
        if (!cell.reserveContinuationSlot()) {
            cell.fail(new IllegalStateException(
                    "actor internal continuation queue overflow (source task cleanup) for "
                            + cell.ref.id()));
            return false;
        }
        boolean admitted = false;
        try {
            synchronized (cell.lifecycleLock) {
                if (cell.finalized || cell.forceKillFenced || closed.get()
                        || actors.get(cell.ref.id()) != cell
                        || (cell.stopped.get()
                                && !cell.sourceStopCleanupPending
                                && !cell.sourceStopCleanupActive)) return false;
                ActorContinuationLedger.Admission receipt = cell.continuationLedger.admit(
                        ActorContinuationLedger.Lane.SOURCE_TASK, continuation);
                boolean published = false;
                try {
                    if (!cell.sourceTaskMailbox.tryWrite(
                            MessageEnvelope.continuation(receipt))) {
                        throw new IllegalStateException(
                                "actor source continuation mailbox capacity invariant violated for "
                                        + cell.ref.id());
                    }
                    published = true;
                } finally {
                    if (!published) receipt.close();
                }
                admitted = true;
                if (currentActor.get() == cell) cell.sourceHandoffRequested = true;
            }
            cell.schedule();
            return true;
        } finally {
            if (!admitted) cell.releaseMailboxSlot(true);
        }
    }

    /**
     * Run a task on this actor's own serialized turn. False if the actor is no
     * longer running. A task that throws fails the actor, like any other turn.
     */
    boolean enqueueOnTurn(ActorRef<?> ref, Runnable task) {
        ActorCell<?> cell = actors.get(ref.id());
        return cell != null && cell.ref == ref && enqueueContinuation(cell, task);
    }

    /**
     * Host-owned external event admitted onto an actual actor turn. The event
     * still passes through the CURRENT mainline continuation ledger, including
     * its hard budget, STOP draining and generation fencing. No guest code or
     * native socket operation executes in the submitting host's context.
     *
     * A successful admission transfers onRetire to the mailbox. A rejected
     * admission leaves it with the caller. In both cases, no callback runs
     * while holding actor lifecycle locks.
     */
    boolean enqueueHostActorDelivery(ActorRef<?> target,
            Runnable deliverOnTurn, Runnable onRetire) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(deliverOnTurn, "external actor event");
        Objects.requireNonNull(onRetire, "external event retirement");
        if (inActorExecution() || inActorGroupMailmanExecution()) {
            throw new SecurityException(
                    "host actor delivery cannot originate on a guest or CONTROL carrier");
        }
        if (closed.get() || !target.ownedBy(this)) return false;
        ActorCell<?> cell = actors.get(target.id());
        if (cell == null || cell.ref != target || cell.stopped.get()) return false;
        if (!cell.reserveContinuationSlot()) return false;
        boolean admitted = false;
        try {
            synchronized (cell.lifecycleLock) {
                if (closed.get() || cell.stopped.get() || cell.finalized
                        || cell.forceKillFenced
                        || actors.get(target.id()) != cell || cell.ref != target) {
                    return false;
                }
                ActorContinuationLedger.Admission receipt = cell.continuationLedger.admit(
                        ActorContinuationLedger.Lane.ORDINARY, deliverOnTurn);
                boolean published = false;
                try {
                    java.util.concurrent.atomic.AtomicBoolean retired =
                            new java.util.concurrent.atomic.AtomicBoolean();
                    Runnable releaseOnce = () -> {
                        if (retired.compareAndSet(false, true)) onRetire.run();
                    };
                    if (!cell.continuationMailbox.tryWrite(
                            MessageEnvelope.continuation(receipt, releaseOnce))) {
                        return false;
                    }
                    published = true;
                    admitted = true;
                } finally {
                    if (!published) receipt.close();
                }
            }
            // The admitted envelope owns its cleanup, including if the
            // scheduling executor rejects this turn. Never return a false
            // admission after the physical cleanup ownership has transferred.
            try {
                cell.schedule();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw fatal;
            } catch (RuntimeException | Error dispatchFailure) {
                try {
                    cell.fail(dispatchFailure);
                } catch (RuntimeException | Error cleanupFailure) {
                    if (dispatchFailure != cleanupFailure) {
                        dispatchFailure.addSuppressed(cleanupFailure);
                    }
                }
            }
            return true;
        } finally {
            if (!admitted) cell.releaseMailboxSlot(true);
        }
    }

    private boolean enqueueContinuation(ActorCell<?> cell, Runnable continuation) {
        return enqueueContinuation(cell, cell.turnFence, continuation);
    }

    private boolean enqueueContinuation(ActorCell<?> cell, long expectedFence,
            Runnable continuation) {
        Objects.requireNonNull(cell, "cell");
        Objects.requireNonNull(continuation, "continuation");
        ActorId actorId = cell.ref.id();
        if (actors.get(actorId) != cell || cell.stopped.get() || closed.get()
                || cell.turnFence != expectedFence) return false;
        if (!cell.reserveContinuationSlot()) {
            cell.fail(new IllegalStateException(
                    "actor internal continuation queue overflow for " + actorId));
            return false;
        }

        boolean admitted = false;
        try {
            synchronized (cell.lifecycleLock) {
                if (cell.stopped.get() || cell.finalized || closed.get()
                        || actors.get(actorId) != cell
                        || cell.turnFence != expectedFence) return false;
                ActorContinuationLedger.Admission receipt = cell.continuationLedger.admit(
                        ActorContinuationLedger.Lane.ORDINARY, () -> {
                            // Migration can finish after queue publication. Only
                            // the owning carrier may invoke captured guest code.
                            if (cell.turnFence == expectedFence)
                                continuation.run();
                        });
                boolean published = false;
                try {
                    if (!cell.continuationMailbox.tryWrite(
                            MessageEnvelope.continuation(receipt))) {
                        throw new IllegalStateException(
                                "actor continuation mailbox capacity invariant violated for " + actorId);
                    }
                    published = true;
                } finally {
                    if (!published) receipt.close();
                }
                admitted = true;

                // If this continuation was published by the actor envelope that
                // is executing right now, force the enclosing actor batch to
                // leave its TurnExecutor boundary before the continuation can
                // run. That makes scheduler cooperation a real carrier handoff
                // rather than a same-batch queue rotation.
                if (currentActor.get() == cell) {
                    cell.sourceHandoffRequested = true;
                }
            }
            cell.schedule();
            return true;
        } finally {
            if (!admitted) cell.releaseMailboxSlot(true);
        }
    }

    /**
     * Keep one source receive logically active across stackless suspension.
     * Until the Future settles, later user mail remains queued and only the
     * actor's bounded runtime-continuation lane may execute.
     */
    public void suspendCurrentUserMailboxUntil(OresFuture<?> future) {
        Objects.requireNonNull(future, "future");
        requireCallerRuntimeAffinity("suspend current actor mailbox turn");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new IllegalStateException(
                    "suspended source receive requires an executing actor turn");
        }

        long retainedSequence;
        long fence = cell.turnFence;
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get() || cell.finalized) throw terminated(cell.ref);
            if (cell.reentrantSourceReceives) {
                retainedSequence = cell.retainCurrentReceiveLocked();
                if (cell.activeMail.sourceReply() != null) cell.activeMail.sourceReply().retainReceive();
            } else {
                if (cell.sourceReceiveSuspended) {
                    throw new IllegalStateException(
                            "actor " + cell.ref.id()
                                    + " already has a suspended source receive");
                }
                if (cell.activeMail == null) {
                    throw new IllegalStateException(
                            "only an active user-mail receive may suspend the actor mailbox");
                }
                if (cell.activeMail.sourceReply() != null) cell.activeMail.sourceReply().retainReceive();
                cell.sourceReceiveSuspended = true;
                if (cell.boundary != null) cell.boundary.suspend();
                retainedSequence = -1L;
            }
        }

        // This may observe a borrowed Future that never settles. Do not let
        // its retained callback strongly pin the actor's heap or the runtime
        // after STOP/hot reload. Live actors are rooted by the runtime's actor
        // table until physical retirement; a producer only resolves weak
        // identities and enqueues scheduler work, never guest code.
        java.lang.ref.WeakReference<ActorRuntime> runtimeRef =
                new java.lang.ref.WeakReference<>(this);
        java.lang.ref.WeakReference<ActorCell<?>> cellRef =
                new java.lang.ref.WeakReference<>(cell);
        future.whenCompleteRuntime((ignored, failure) -> {
            ActorRuntime runtime = runtimeRef.get();
            ActorCell<?> admittedCell = cellRef.get();
            if (runtime == null || admittedCell == null) return;
            runtime.resumeSuspendedReceiveFromFuture(admittedCell, retainedSequence, fence, failure);
        });
    }

    /** A borrowed producer completion never runs source receive code inline. */
    private void resumeSuspendedReceiveFromFuture(
            ActorCell<?> cell, long retainedSequence, long fence, Throwable failure) {
        if (retainedSequence >= 0) {
            if (!enqueueContinuation(cell, fence, () -> cell.settleRetainedReceive(retainedSequence, failure))) {
                if (cell.turnFence == fence && !cell.stopped.get() && !cell.finalized) {
                    cell.fail(new IllegalStateException(
                            "actor source receive completion could not re-enter its continuation lane"));
                }
            }
            return;
        }
        if (!enqueueContinuation(cell, fence, () -> {
            long completedSequence;
            SourceReplyReceipt reply;
            boolean live; // finishReceive() may be what a graceful stop waits for, and the answer counts
            synchronized (cell.lifecycleLock) {
                live = !cell.stopped.get() && !cell.finalized;
                completedSequence = cell.activeMail == null ? -1L : cell.activeMail.sequence();
                reply = cell.activeMail == null ? null : cell.activeMail.sourceReply();
                // Keep the serial permit until terminal guest continuation and accounting succeed.
                cell.sourceReceiveSuspended = false;
                cell.activeMail = null;
                cell.lifecycleLock.notifyAll();
            }
            try {
                boolean cancelled = failure != null && cell.cancelledByUpgrade(failure);
                if (failure != null && !cancelled) {
                    Throwable terminal = OresFuture.unwrap(failure);
                    if (terminal instanceof java.util.concurrent.CancellationException && cell.endRequested) return;
                    if (terminal instanceof RuntimeException runtime) throw runtime;
                    if (terminal instanceof Error error) throw error;
                    throw new RuntimeException(terminal);
                }
                if (completedSequence < 0) throw new IllegalStateException("source receive lost pending mail sequence");
                cell.finishReceive(completedSequence);
                SourceRequestOutcome outcome = null;
                synchronized (cell.lifecycleLock) {
                    cell.completeReceivePermitLocked();
                    if (reply != null) {
                        boolean commit = !cancelled && live;
                        outcome = reply.claim(commit, SourceRequestError.NO_ANSWER, commit ? SourceReplyReceipt.NO_REPLY
                                : cancelled ? "An upgrade cancelled the receive" : "The actor stopped before it answered");
                    }
                }
                if (reply != null) reply.publish(outcome);
            } catch (RuntimeException | Error crash) {
                cell.answerAfterStop(reply, crash);
                throw crash;
            } finally {
                if (reply != null) reply.retireContinuation();
            }
        })) {
            boolean failActor = false;
            SourceReplyReceipt reply = null;
            synchronized (cell.lifecycleLock) {
                if (cell.turnFence == fence && !cell.stopped.get() && !cell.finalized) {
                    cell.sourceReceiveSuspended = false;
                    reply = cell.activeMail == null ? null : cell.activeMail.sourceReply();
                    cell.activeMail = null;
                    failActor = true;
                }
            }
            if (failActor) cell.fail(new IllegalStateException(
                    "actor source receive completion could not re-enter its continuation lane"));
            if (reply != null) reply.fail(SourceRequestError.NO_ANSWER, "The receive could not go on");
        }
    }

    /** An actor handle is an opaque typed local capability, never a direct actor-state pointer. */
    public record ActorAddress(UUID runtimeId, ActorId actorId, long generation,
                               ActorKind kind, String transport) {
        public ActorAddress {
            Objects.requireNonNull(runtimeId);
            Objects.requireNonNull(actorId);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(transport);
            if (generation <= 0) throw new IllegalArgumentException("generation must be positive");
        }
    }

    public final class ActorRef<M> {
        private final ActorId id;
        private final ActorKind kind;
        private final long generation;
        private final SharedCodeImageStore.CodeImage initialSourceImage;
        private final String initialSourceType;
        private final AtomicReference<Throwable> terminationCause = new AtomicReference<>();
        /** Cause-free immutable cross-actor failure metadata retained after finalization. */
        private final AtomicReference<ActorFailureNotice> terminalFailureNotice =
                new AtomicReference<>();
        // Observer Futures are runtime-owned: awaiting is allowed, cancelling
        // either observer cannot cancel the actor or fabricate its lifecycle.
        private final OresFuture<Void> readyFuture =
                new OresFuture<>(() -> false, () -> { });
        // Non-cancellable observer: cancelling a waiter never cancels its actor.
        // Unlike readyFuture, this projects the successfully initialized ref.
        private final OresFuture<ActorRef<M>> readyRefFuture =
                new OresFuture<>(() -> false, () -> { });
        private final OresFuture<Void> doneFuture =
                new OresFuture<>(() -> false, () -> { });
        // Unlike ActorCell.finalized, this is signaled only after group
        // deregistration, mailbox/accounting cleanup, and done notification.
        // It belongs to the ref so lookup removal cannot race host waiters.
        private final CountDownLatch retirementBarrier = new CountDownLatch(1);
        // An abnormal exit can still release its resources successfully. This is
        // independent of the one-shot clean-retirement claim used by hosts.
        private volatile boolean releasedForRestart;
        /** Accepted mail dropped unstarted because this actor ended. */
        private final AtomicLong abandonedMail = new AtomicLong();
        // Conservative host-only one-shot acknowledgement. Never inferred from done().
        private final AtomicBoolean cleanRetirementAvailable = new AtomicBoolean();
        // Failed turns can retire physically; failed cleanup must not mint proof.
        private final AtomicBoolean cleanupFailureRecorded = new AtomicBoolean();
        private volatile boolean physicalLeafRetirementComplete;
        // Outlives ActorCell registry retirement and doneFuture publication.
        // An HTTP shutdown observer must not treat a removed ActorCell as
        // physically absent while its TurnExecutor wrapper still owns the
        // RuntimeBlockingGuard/ACTOR_CARRIER exit boundary.
        // A count, not a flag: once a turn has released carrierActive, mail can
        // start the next turn on another lane while the first carrier is still
        // clearing its ThreadLocals. carrierActive alone keeps turns apart.
        private final AtomicInteger physicalCarrierExitsPending = new AtomicInteger();
        private volatile ActorOutputStream<Object> outputStream;

        private ActorRef(ActorId id, ActorKind kind, long generation,
                         SharedCodeImageStore.CodeImage sourceImage, String sourceType) {
            this.id = id;
            this.kind = kind;
            this.generation = generation;
            this.initialSourceImage = sourceImage;
            this.initialSourceType = sourceType;
            readyFuture.whenCompleteRuntime((ignored, failure) -> {
                if (failure != null) {
                    readyRefFuture.failFromRuntime(OresFuture.unwrap(failure));
                } else {
                    readyRefFuture.completeFromRuntime(this);
                }
            });
        }

        public ActorId id() { return id; }
        public ActorKind kind() { return kind; }
        public long generation() { return generation; }
        public ActorAddress address() {
            return new ActorAddress(runtimeInstanceId, id, generation, kind, "local-process");
        }
        private boolean ownedBy(ActorRuntime runtime) { return ActorRuntime.this == runtime; }
        /** Compiler-owned check of the immutable source declaration identity
         * even after the referenced incarnation has physically terminated. */
        public boolean matchesSourceActor(ActorRuntime runtime, SharedCodeImageStore.CodeImage image, String type) {
            return ownedBy(runtime) && initialSourceImage == image && image != null
                    && Objects.equals(initialSourceType, type);
        }

        boolean releasedForRestart() {
            return releasedForRestart;
        }

        /**
         * Accepted messages that never started and were dropped because this
         * actor ended, including mail held for the children of a supervisor.
         * Final once {@link #done()} has settled.
         */
        public long abandonedMail() { return abandonedMail.get(); }

        public boolean isAlive() { return ActorRuntime.this.isAlive(this); }

        /**
         * Trusted-host diagnostic only. Actor/scheduler code must use
         * terminalFailureNotice() or supervisor CONTROL instead of importing a
         * foreign mutable Throwable graph.
         */
        public Optional<Throwable> failure() {
            requireRawFailureHostAccess("inspect raw actor failure");
            return Optional.ofNullable(terminationCause.get());
        }

        public Optional<ActorFailureNotice> terminalFailureNotice() {
            return Optional.ofNullable(terminalFailureNotice.get());
        }

        /**
         * Actor initialization barrier. Accessing ready starts an unstarted
         * actor on its own dispatcher, even if no first message was sent.
         * Constructor/factory failures complete this Future exceptionally.
         */
        public OresFuture<Void> ready() {
            ActorCell<?> cell = actors.get(id);
            if (cell != null && !cell.stopped.get()) cell.schedule();
            return readyFuture;
        }

        /**
         * Java host accessor corresponding to Oreslang's get_ready().
         * Kept separate from await-spawn's ref-valued readiness barrier.
         */
        public OresFuture<Void> getReady() {
            return ready();
        }

        /**
         * An actor-ref-valued initialization barrier for `await spawn Actor()`.
         * Neither awaiting nor attempting to cancel this observer owns or
         * cancels the actor. Completion means on_start succeeded, not done.
         */
        public OresFuture<ActorRef<M>> readyRef() {
            ready();
            return readyRefFuture;
        }

        /**
         * Settles only after actor finalization and the TurnExecutor exit.
         * Exceptional termination is reported as a failed Future.
         */
        public OresFuture<Void> done() {
            return doneFuture;
        }

        /** Java host accessor corresponding to Oreslang's get_done(). */
        public OresFuture<Void> getDone() {
            return done();
        }

        /** get_done() and get_ready() in a program. A cancelled actor is an error there, which trap! can catch:
         * the one who waits was not cancelled. The host sees the cancellation itself. */
        public OresFuture<Void> getDoneForProgram() { return forProgram(getDone()); }
        public OresFuture<Void> getReadyForProgram() { return forProgram(getReady()); }

        private OresFuture<Void> forProgram(OresFuture<Void> observed) {
            if (initialSourceType == null || observed.isDone() && !observed.isCompletedExceptionally()) return observed;
            var seen = new OresFuture<Void>(() -> false, () -> { });
            observed.whenCompleteRuntime((ignored, failure) -> {
                if (failure == null) seen.completeFromRuntime(null);
                else seen.failFromRuntime(OresFuture.unwrap(failure) instanceof ActorCancelledException
                        ? new ActorTerminatedException(id, kind, "actor " + initialSourceType + " was cancelled", null)
                        : OresFuture.unwrap(failure));
            });
            return seen;
        }

        /** Read-only outputs emitted by actor-local self.send(...). */
        public ActorOutputStream<Object> outputs() {
            ActorOutputStream<Object> stream = outputStream;
            if (stream == null) {
                throw new IllegalStateException(
                        "actor output stream has not been attached");
            }
            return stream;
        }

        /** Whether {@link #awaitTermination} would return true now. Never waits, so any thread may ask. */
        boolean retired() { return retirementBarrier.getCount() == 0; }

        public boolean awaitTermination(long timeout, TimeUnit unit)
                throws InterruptedException {
            requireBlockingHostContext(
                    "synchronously wait for actor termination");
            Objects.requireNonNull(unit);
            if (timeout < 0) throw new IllegalArgumentException("timeout must be non-negative");
            if (timeout != 0 && finalizingActor.get() != null) {
                throw new IllegalStateException("actor retirement callback cannot block on physical retirement");
            }
            // ActorCell.finalized becomes true at the START of teardown and
            // the cell leaves actors before doneFuture is signaled. Neither
            // observation is a complete host-visible retirement barrier.
            return retirementBarrier.await(timeout, unit);
        }

        /**
         * Host-only, one-shot claim of successful runtime-managed retirement
         * for this exact physical handle. The expected address is correlation,
         * not authority: the caller must already possess the ActorRef.
         * No claim on incomplete cleanup, failed termination, or before the
         * final host barrier. Does not attest JVM GC, external application
         * resources, or virtual actor CONTROL settlement.
         */
        public boolean tryClaimCleanRetirement(ActorAddress expected) {
            requireSupervisorContext("claim clean actor retirement");
            requireCallerRuntimeAffinity("claim clean actor retirement");
            requireBlockingHostContext("claim clean actor retirement");
            Objects.requireNonNull(expected, "expected");
            return address().equals(expected)
                    && retirementBarrier.getCount() == 0
                    && cleanRetirementAvailable.compareAndSet(true, false);
        }

        public void send(M message) {
            ActorRuntime.this.send(this, message);
        }

        /** Hot-upgrade this incarnation; see {@link ActorRuntime#upgrade}. */
        public OresFuture<ActorUpgrade.Result> upgrade(ActorUpgrade<M> plan) {
            return ActorRuntime.this.upgrade(this, plan);
        }

        /**
         * Immediate mailbox admission without registering a producer waiter.
         * A full USER mailbox returns false. All other send errors propagate.
         */
        public boolean trySend(M message) {
            return ActorRuntime.this.trySend(this, message);
        }

        /**
         * Await mailbox admission without parking an actor carrier. Completion
         * means the immutable message envelope owns a mailbox slot; it is not a
         * handler-processing acknowledgement. Cancellation before admission
         * detaches the bounded producer waiter.
         */
        public OresFuture<Void> sendAsync(M message) {
            return ActorRuntime.this.sendAsync(this, message);
        }

        /** Successful completion covers messages admitted before this call.
         * Processing failures, cancellation or stop-before-processing fail it.
         * If the caller is this actor and has unprocessed accepted messages,
         * the returned Future fails instead of waiting for its own execution
         * lease to complete. Use gracefulStop() for self-shutdown.
         * No carrier thread blocks awaiting the barrier. */
        public OresFuture<Void> drain() {
            return ActorRuntime.this.drain(this);
        }

        /** Seal admission and finish previously admitted messages before stopping.
         * An actor failure still fails getDone(); this is NOT a restart policy. */
        public OresFuture<Void> gracefulStop() {
            return ActorRuntime.this.gracefulStop(this);
        }

        public void stop() {
            ActorRuntime.this.stop(this);
        }

        /**
         * Structured cancellation is non-blocking: it revokes future mailbox
         * work immediately and cascades to descendants. Running trusted actor
         * code observes cancellation at the next scheduler boundary.
         */
        public boolean cancel() {
            return ActorRuntime.this.cancel(this, CancellationMode.STRUCTURED);
        }

        /** Whoever began the conversation with this actor has ended. Any thread, as part of that end. */
        void endConversation() { stopGracefully(this); }

        /**
         * Force cancellation is valid only when the host configured an
         * isolation revoker (for example, an untrusted secondary Graal/native
         * isolate). It never relies on guest cooperation.
         */
        public boolean forceCancel() {
            return ActorRuntime.this.cancel(
                    this,
                    CancellationMode.FORCE_ISOLATED);
        }

        public boolean kill() {
            return forceCancel();
        }

        public Optional<ActorId> parentId() {
            ActorCell<?> cell = actors.get(id);
            return cell == null || cell.parent == null
                    ? Optional.empty()
                    : Optional.of(cell.parent.ref.id());
        }

        public List<ActorId> childIds() {
            ActorCell<?> cell = actors.get(id);
            if (cell == null) return List.of();
            return cell.children.stream().map(child -> child.ref.id()).toList();
        }

        @Override
        public String toString() {
            return "ActorRef[" + kind + ":" + id.value() + "]";
        }
    }

    /**
     * CONTROL-minted, physical-actor-only delivery capability. Once the owning
     * ActorCell has been claimed, ordinary ActorRef.send/sendAsync and Mailman
     * deliveries to the physical ref are denied permanently, including after
     * route retirement. Only an exact coordinator PhysicalCompletion can
     * authorize one physical transport attempt. Not a guest/source capability.
     *
     * This is NOT the stable logical ActorRef and never grants actor state or
     * physical reclamation authority.
     */
    final class HotRoutePhysical<M>
            implements ActorRouteCoordinatorV1.PhysicalRouteWitness {
        private final ActorRef<M> ref;
        private ActorPhysicalHotRouteIngressFence.Permit permit;
        private final AtomicReference<Object> logicalOwner = new AtomicReference<>();
        /** Captures every already-accepted raw physical message at route claim. */
        private volatile OresFuture<Void> preclaimDirectDrain;

        private HotRoutePhysical(ActorRef<M> ref) {
            this.ref = Objects.requireNonNull(ref, "physical ActorRef");
        }

        private void bind(ActorPhysicalHotRouteIngressFence.Permit minted) {
            if (permit != null) throw new IllegalStateException("physical route already bound");
            permit = Objects.requireNonNull(minted, "runtime-minted permit");
        }

        void sendTracked(
                M message,
                ActorRouteCoordinatorV1<HotRoutePhysical<M>>.PhysicalCompletion receipt) {
            requireSupervisorContext("dispatch a managed physical actor route");
            // A missing receipt is an attempt to mint physical admission without
            // the coordinator: deny it as an authority failure, not a bug.
            if (receipt == null) {
                throw new SecurityException(
                        "managed physical route dispatch requires the exact coordinator completion receipt");
            }
            receipt.claimPhysicalAdmission(this);
            sendRouted(ref, message, permit, null, null);
        }

        OresFuture<Void> processedDrain() {
            return ref.drain();
        }

        @Override
        public boolean preclaimDirectMailDrained() {
            OresFuture<Void> drain = preclaimDirectDrain;
            return drain != null && drain.isDone()
                    && !drain.isCompletedExceptionally();
        }

        @Override
        public boolean readyForPublication() {
            ActorCell<?> cell = actors.get(ref.id());
            if (cell == null || cell.ref != ref) return false;
            synchronized (cell.lifecycleLock) {
                return cell.ref == ref && cell.hotRouteIngress.claimed()
                        && !permit.retired() && !cell.stopped.get()
                        && !cell.finalized && !cell.forceKillFenced
                        && ref.readyFuture.isDone()
                        && !ref.readyFuture.isCompletedExceptionally()
                        && preclaimDirectMailDrained();
            }
        }

        @Override
        public boolean sameAuthorityDomain(
                ActorRouteCoordinatorV1.PhysicalRouteWitness candidate) {
            return candidate instanceof ActorRuntime.HotRoutePhysical<?> other
                    && ActorRuntime.this == other.owningRuntime();
        }

        private ActorRuntime owningRuntime() { return ActorRuntime.this; }

        @Override
        public void bindToCoordinator(Object coordinator) {
            Objects.requireNonNull(coordinator, "logical coordinator identity");
            if (!logicalOwner.compareAndSet(null, coordinator)) {
                throw new SecurityException(
                        "physical actor route was already bound to a different logical ActorRef");
            }
        }

        @Override
        public void retireFromLogicalRoute() {
            permit.retire(); // monotonic and non-blocking; no physical teardown
        }

        ActorRef<M> physicalRefForHostOnly() { return ref; }
    }

    /** Internal graph authority, never a guest DATA value. */
    public final class SourcePipeIngress {
        private final List<ActorCell<Object>> stages;
        private final List<ActorPhysicalHotRouteIngressFence.Permit> permits = new ArrayList<>();
        private final AtomicBoolean retired = new AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicLong outputCount = new java.util.concurrent.atomic.AtomicLong();

        private SourcePipeIngress(List<ActorCell<Object>> stages) { this.stages = stages; }

        public OresFuture<Void> sendRoot(String line) {
            if (currentActor.get() != null) throw new SecurityException("actor cannot impersonate pipe source");
            return send(0, line);
        }

        private OresFuture<Void> send(int index, Object packet) {
            if (retired.get()) return OresFuture.failed(new IllegalStateException("actor pipe closed"));
            return sendAsyncWithPermit(stages.get(index).ref, packet, permits.get(index));
        }

        public boolean terminalCurrentStage() {
            ActorCell<?> cell = currentActor.get();
            if (cell == null || cell.sourcePipe != this || retired.get())
                throw new SecurityException("emit requires active source pipe stage");
            return cell == stages.getLast();
        }

        public OresFuture<Void> emit(Object packet) {
            ActorCell<?> cell = currentActor.get();
            if (cell == null || cell.sourcePipe != this || retired.get())
                throw new SecurityException("emit requires active source pipe stage");
            int index = stages.indexOf(cell);
            if (index < 0 || index + 1 >= stages.size())
                throw new SecurityException("invalid actor pipe successor");
            return send(index + 1, packet);
        }

        public void recordTerminalOutput() {
            if (currentActor.get() != stages.getLast())
                throw new SecurityException("only terminal stage records an admitted output");
            outputCount.incrementAndGet();
        }

        public long outputCount() { return outputCount.get(); }

        public void retire(boolean abort) {
            if (retired.compareAndSet(false, true)) {
                permits.forEach(ActorPhysicalHotRouteIngressFence.Permit::retire);
                if (abort) for (ActorCell<?> stage : stages) stage.stop();
            }
        }
    }

    /** Read the immutable code identity before validating a proposed source port graph. */
    public record SourcePipeStageIdentity(ActorCodeExecutor executor, String actorType) {}
    public SourcePipeStageIdentity sourcePipeStageIdentity(ActorRef<?> ref) {
        requireCallerRuntimeAffinity("inspect source pipe stage");
        if (currentActor.get() != null || !ref.ownedBy(this))
            throw new SecurityException("root source pipe requires local actor");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) throw terminated(ref);
        synchronized (cell.lifecycleLock) {
            if (cell.codeExecutor == null || cell.codeImage != ref.initialSourceImage)
                throw new SecurityException("actor pipe requires original checked source image");
            return new SourcePipeStageIdentity(cell.codeExecutor, ref.initialSourceType);
        }
    }

    @SuppressWarnings("unchecked")
    public SourcePipeIngress claimSourcePipe(List<ActorRef<Object>> refs, List<Boolean> buffered) {
        requireCallerRuntimeAffinity("claim source actor pipe");
        if (currentActor.get() != null || refs.isEmpty() || refs.size() > 16 || refs.size() != buffered.size())
            throw new SecurityException("invalid root source pipe topology");
        List<ActorCell<Object>> stages = new ArrayList<>();
        synchronized (runtimeLifecycleLock) {
            for (ActorRef<Object> ref : refs) {
                if (!ref.ownedBy(this)) throw new SecurityException("foreign actor pipe stage");
                requireActorLifecycleAuthority(ref, "claim source actor pipe");
                ActorCell<Object> cell = (ActorCell<Object>) actors.get(ref.id());
                if (cell == null || cell.ref != ref || stages.contains(cell))
                    throw new IllegalArgumentException("actor pipe requires distinct live incarnations");
                stages.add(cell);
            }
            SourcePipeIngress ingress = new SourcePipeIngress(List.copyOf(stages));
            // The runtime monitor serializes graph claims; all cell monitors
            // remain held until every stage passes admission checks.
            claimSourcePipeCells(ingress, buffered, 0);
            return ingress;
        }
    }

    private void claimSourcePipeCells(SourcePipeIngress ingress, List<Boolean> buffered, int index) {
        if (index == ingress.stages.size()) {
            for (ActorCell<Object> cell : ingress.stages) {
                ingress.permits.add(cell.hotRouteIngress.claim());
                cell.sourcePipe = ingress;
            }
            return;
        }
        ActorCell<Object> cell = ingress.stages.get(index);
        synchronized (cell.lifecycleLock) {
            if (closed.get() || cell.stopped.get() || cell.finalized || cell.sealing || cell.forceKillFenced
                    || cell.kind != ActorKind.SHARED || cell.ref.initialSourceImage == null
                    || cell.codeImage != cell.ref.initialSourceImage
                    || cell.pendingUpgrade != null || cell.runningUpgrade != null || cell.filteringUpgrade != null
                    || cell.reentrantSourceReceives || cell.nextUserMessageSequence != 0
                    || cell.hotRouteIngress.claimed()
                    || (buffered.get(index) && cell.policy.maxMailboxMessages() != 1))
                throw new IllegalArgumentException("actor pipe requires unused trusted serial source stages with exact bounded edges");
            claimSourcePipeCells(ingress, buffered, index + 1);
        }
    }

    public SourcePipeIngress currentSourcePipe() {
        ActorCell<?> cell = currentActor.get();
        return cell == null ? null : cell.sourcePipe;
    }

    /**
     * One-way physical ingress claim. This method is package-private and
     * requires host/CONTROL context. The minted endpoint cannot be recreated
     * by a second coordinator or a stale actor. The caller MUST use it only
     * after the physical actor is ready and MUST account for pre-claim mail
     * through an independent physical processing/quiescence receipt.
     */
    <M> HotRoutePhysical<M> claimPhysicalForHotRoute(ActorRef<M> ref) {
        requireSupervisorContext("claim physical actor for hot route");
        requireCallerRuntimeAffinity("claim physical actor for hot route");
        Objects.requireNonNull(ref, "physical ActorRef");
        if (!ref.ownedBy(this)) {
            throw new SecurityException("cannot claim another runtime's physical ActorRef");
        }
        if (ref.kind() != ActorKind.SHARED) {
            throw new SecurityException("v1 physical hot routes require SHARED actors");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) {
            throw terminated(ref);
        }
        // Allocate the endpoint BEFORE making the one-way claim, so an
        // allocation failure does not strand a sealed ActorCell.
        HotRoutePhysical<M> endpoint = new HotRoutePhysical<>(ref);
        synchronized (cell.lifecycleLock) {
            if (closed.get() || cell.stopped.get() || cell.finalized
                    || cell.sealing || cell.forceKillFenced) throw terminated(ref);
            if (!ref.readyFuture.isDone() || ref.readyFuture.isCompletedExceptionally()) {
                throw new IllegalStateException("physical actor must be successfully ready before route claim");
            }
            endpoint.bind(cell.hotRouteIngress.claim());
        }
        // The ingress seal linearized under the actor cell monitor above;
        // no new raw send can enter. Capture the already-admitted physical
        // mailbox watermark AFTER claim, outside that monitor to avoid
        // guest/user Future callbacks under a lifecycle lock. A failed
        // barrier leaves the actor permanently sealed, never falsely safe.
        endpoint.preclaimDirectDrain = ref.drain();
        return endpoint;
    }

    /**
     * Parent-bound structured child capability. It can send to the child, but
     * lifecycle authority is valid only in the spawning parent actor turn.
     */
    public final class ActorHandle<M> {
        private final ActorRef<M> ref;
        private final ActorId ownerActorId;

        private ActorHandle(ActorRef<M> ref, ActorId ownerActorId) {
            this.ref = Objects.requireNonNull(ref, "ref");
            this.ownerActorId = Objects.requireNonNull(ownerActorId, "ownerActorId");
        }

        public ActorRef<M> ref() { return ref; }
        public ActorId id() { return ref.id(); }
        public ActorKind kind() { return ref.kind(); }
        public boolean isAlive() { return ref.isAlive(); }
        public Optional<Throwable> failure() { return ref.failure(); }
        public Optional<ActorFailureNotice> terminalFailureNotice() {
            return ref.terminalFailureNotice();
        }

        public boolean awaitTermination(long timeout, TimeUnit unit)
                throws InterruptedException {
            return ref.awaitTermination(timeout, unit);
        }

        public void send(M message) { ref.send(message); }

        public boolean trySend(M message) { return ref.trySend(message); }

        public OresFuture<Void> sendAsync(M message) { return ref.sendAsync(message); }

        public void stop() {
            requireOwnedChildHandle(this, "stop");
            ActorRuntime.this.stop(ref);
        }

        public boolean cancel() {
            requireOwnedChildHandle(this, "cancel");
            return ActorRuntime.this.cancel(
                    ref,
                    CancellationMode.STRUCTURED);
        }

        public boolean kill() {
            requireOwnedChildHandle(this, "kill");
            return forceCancelInternal(ref);
        }

        private boolean ownedBy(ActorRuntime runtime) {
            return ActorRuntime.this == runtime;
        }
    }

    /**
     * Host/supervisor-only lifecycle capability. It intentionally exposes no
     * message-send surface.
     */
    public final class ActorControlHandle {
        private final ActorRef<?> ref;

        private ActorControlHandle(ActorRef<?> ref) {
            this.ref = Objects.requireNonNull(ref, "ref");
        }

        public ActorId id() { return ref.id(); }
        public ActorKind kind() { return ref.kind(); }
        public boolean isAlive() { return ref.isAlive(); }
        public Optional<Throwable> failure() { return ref.failure(); }
        public Optional<ActorFailureNotice> terminalFailureNotice() {
            return ref.terminalFailureNotice();
        }

        public Optional<ActorId> parentId() {
            ActorCell<?> cell = actors.get(ref.id());
            return cell == null || cell.parent == null
                    ? Optional.empty()
                    : Optional.of(cell.parent.ref.id());
        }

        public List<ActorId> childIds() {
            ActorCell<?> cell = actors.get(ref.id());
            return cell == null
                    ? List.of()
                    : cell.children.stream()
                            .map(child -> child.ref.id())
                            .toList();
        }

        public boolean awaitTermination(long timeout, TimeUnit unit)
                throws InterruptedException {
            return ref.awaitTermination(timeout, unit);
        }

        public void stop() {
            requireSupervisorContext("stop actors through a control handle");
            ActorRuntime.this.stop(ref);
        }

        public boolean cancel() {
            requireSupervisorContext("cancel actors through a control handle");
            return ActorRuntime.this.cancel(
                    ref,
                    CancellationMode.STRUCTURED);
        }

        public boolean kill() {
            requireSupervisorContext("kill actors through a control handle");
            return forceCancelInternal(ref);
        }
    }

    public ActorControlHandle controlHandle(ActorId actorId) {
        requireSupervisorContext("acquire an actor control handle");
        Objects.requireNonNull(actorId, "actorId");
        ActorCell<?> cell = actors.get(actorId);
        if (cell == null) {
            throw new IllegalArgumentException(
                    "unknown or finalized actor " + actorId);
        }
        return new ActorControlHandle(cell.ref);
    }

    public ActorControlHandle controlHandle(ActorRef<?> ref) {
        requireSupervisorContext("acquire an actor control handle");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        return new ActorControlHandle(ref);
    }

    private void requireOwnedChildHandle(
            ActorHandle<?> handle,
            String operation) {
        if (!handle.ownedBy(this)) {
            throw new IllegalArgumentException(
                    "ActorHandle belongs to a different ActorRuntime");
        }
        ActorCell<?> caller = currentActor.get();
        if (caller == null || !caller.ref.id().equals(handle.ownerActorId)) {
            throw new SecurityException(
                    "ActorHandle lifecycle authority is bound to spawning parent "
                            + handle.ownerActorId + "; cannot " + operation
                            + " from this execution context");
        }
        ActorCell<?> target = actors.get(handle.ref.id());
        if (target != null && target.parent != caller) {
            throw new SecurityException(
                    "ActorHandle no longer names a direct structured child");
        }
    }

    private void requireNoForceCancellationHookReentry(String operation) {
        if (Boolean.TRUE.equals(forceCancellationCallback.get())) {
            throw new IllegalStateException(
                    "force-cancellation revoker must not re-enter ActorRuntime while attempting to "
                            + operation);
        }
    }

    /**
     * Unforgeable join authority for one ActorGroup. Raw capabilities are
     * runtime-affine manager/CONTROL authority and are deliberately NOT
     * Sendable through ordinary actor DATA mailboxes. A future target-bound,
     * one-use invitation must use a distinct CONTROL-lane capability type.
     */
    public final class ActorGroupJoinCapability {
        private final ActorGroupId groupId;
        private final UUID secret;

        private ActorGroupJoinCapability(ActorGroupId groupId, UUID secret) {
            this.groupId = Objects.requireNonNull(groupId, "groupId");
            this.secret = Objects.requireNonNull(secret, "secret");
        }

        public ActorGroupId groupId() { return groupId; }

        private boolean ownedBy(ActorRuntime runtime) {
            return ActorRuntime.this == runtime;
        }

        /**
         * Resolve this capability in its owning runtime. Possessing the
         * capability does not itself grant event access until the actor joins.
         */
        public ActorGroup group() {
            requireCallerRuntimeAffinity("resolve an ActorGroup capability");
            ActorGroup group = actorGroups.get(groupId);
            if (group == null || group.closed()) {
                throw new IllegalStateException("ActorGroup is closed: " + groupId);
            }
            group.requireCapability(this);
            return group;
        }

        /**
         * Join the current actor and return the group handle for immediate use.
         */
        public ActorGroup join() {
            ActorGroup group = group();
            group.joinCurrent(this);
            return group;
        }

        @Override
        public String toString() {
            return "ActorGroupJoinCapability[" + groupId.value() + "]";
        }
    }

    /**
     * Host/runtime registration of a supervisor's advisory scope. Registration
     * alone confers no guest actor control capabilities, and membership in an
     * advised ActorGroup never confers supervision authority.
     *
     * The source-level 'define supervisor' entity and its CONTROL handlers
     * require separate checked compiler lowering. This immutable association
     * is the substrate for that work.
     */
    public final class ActorSupervisor {
        private final SupervisorId id;
        // Immutable parent prevents cycles and prevents a hot-policy upgrade
        // from silently reparenting an existing supervisory domain.
        private final ActorSupervisor parent;
        private volatile SupervisorCodeSlot<?> codeSlot;

        private ActorSupervisor(SupervisorId id, ActorSupervisor parent) {
            this.id = Objects.requireNonNull(id, "id");
            this.parent = parent;
        }

        public SupervisorId id() { return id; }

        /**
         * Acquire this supervisor's host-only virtual-actor directory.
         * Actor turns and ActorGroup Mailmen are explicitly denied by the
         * existing supervisor-context checks. A supervisor has one active
         * directory facade; its logical registry remains runtime-owned.
         */
        public VirtualActorSupervisorDirectory virtualActorDirectory(
                String tenant, int maxIdentities, int mailboxCapacity) {
            requireSupervisorContext("open a virtual actor directory");
            requireCallerRuntimeAffinity("open a virtual actor directory");
            return new VirtualActorSupervisorDirectory(
                    ActorRuntime.this, this, tenant, maxIdentities, mailboxCapacity);
        }

        /**
         * Register one durable partition under this actual runtime supervisor.
         * No other supervisor in the same runtime can claim the same partition.
         * Called only by a trusted host during bootstrap; activation itself
         * requires an independently fsynced durable-generation store.
         *
         * This does not expose partition I/O or an ACK method to guest code.
         */
        public SupervisorStorageEpochAuthority registerStoragePartition(
                String partitionId,
                SupervisorStorageEpochAuthority.DurableGenerationStore durableStore) {
            requireStorageEpochHostContext(this);
            Objects.requireNonNull(partitionId, "partitionId");
            Objects.requireNonNull(durableStore, "durableStore");
            if (partitionId.isEmpty() || partitionId.length() > 128
                    || !partitionId.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]*")) {
                throw new IllegalArgumentException("invalid canonical durable partition id");
            }
            synchronized (runtimeLifecycleLock) {
                if (closed.get() || supervisors.get(id) != this)
                    throw new IllegalStateException("supervisor no longer registered");
                if (storageEpochAuthorities.containsKey(partitionId))
                    throw new IllegalStateException("durable partition already has a supervisor");
                SupervisorStorageEpochAuthority gate = new SupervisorStorageEpochAuthority(
                        ActorRuntime.this, this, partitionId, durableStore);
                storageEpochAuthorities.put(partitionId, gate);
                return gate;
            }
        }

        /**
         * Associate exactly one owner CONTROL code slot with this stable
         * supervisor. Source-level guest policy loading remains compiler-gated.
         */
        public void installPolicyCode(SupervisorCodeSlot<?> slot) {
            requireSupervisorContext("install supervisor policy code");
            requireCallerRuntimeAffinity("install supervisor policy code");
            Objects.requireNonNull(slot, "slot");
            synchronized (runtimeLifecycleLock) {
                if (closed.get()) throw new IllegalStateException("actor runtime is closed");
                if (supervisors.get(id) != this)
                    throw new IllegalArgumentException("foreign supervisor runtime");
                if (codeSlot != null)
                    throw new IllegalStateException("supervisor policy code already installed");
                slot.current();
                slot.bindToSupervisor(this);
                codeSlot = slot;
            }
        }

        /**
         * Explicit host/CONTROL bridge to start a worker owned by this
         * supervisor's existing ActorGroup. The caller receives an ordinary
         * ActorRef, not a supervisor capability. Source-level start_child,
         * transactional readiness, panic dispatch and restart policy require
         * separate compiler/runtime lowering; this method does not provide them.
         */
        public <M> ActorRef<M> startChildHost(
                ActorGroup group,
                ActorKind kind,
                IsolatePolicy policy,
                BehaviorFactory<M> behaviorFactory) {
            requireSupervisorContext("start a supervised child");
            requireCallerRuntimeAffinity("start a supervised child");
            Objects.requireNonNull(group, "group");
            if (supervisors.get(id) != this) {
                throw new IllegalArgumentException("foreign supervisor runtime");
            }
            // Closing removes a group from the live registry. Check closure
            // first so a stale same-runtime group is reported as terminated,
            // not misleadingly as an unauthorized supervisor reassignment.
            if (group.closed()) {
                throw new IllegalStateException("ActorGroup is closed");
            }
            if (actorGroups.get(group.id()) != group || group.supervisor != this) {
                // The group may have closed and left the registry after the
                // check above. That is a lost race, not a foreign group.
                if (group.supervisor == this && group.closed()) {
                    throw new IllegalStateException("ActorGroup is closed");
                }
                throw new IllegalArgumentException(
                        "ActorGroup is not directly bound to this supervisor");
            }
            // spawnWorker retains structured lifecycle authority before B can
            // become ready; close racing this call fails admission/tears down B.
            return group.spawnWorker(kind, policy, behaviorFactory);
        }

        public Optional<SupervisorCodeSlot.Descriptor> policyRevision() {
            requireSupervisorContext("inspect supervisor policy revision");
            requireCallerRuntimeAffinity("inspect supervisor policy revision");
            SupervisorCodeSlot<?> slot = codeSlot;
            return slot == null ? Optional.empty() : Optional.of(slot.current());
        }

        private void retireCodeFromRuntime() {
            // Physical runtime teardown revokes all supervisor-issued storage
            // tickets before code policy reclamation. No guest callback here.
            for (SupervisorStorageEpochAuthority gate : storageEpochAuthorities.values()) {
                if (gate.supervisorId().equals(id)) gate.retireFromRuntime();
            }
            SupervisorCodeSlot<?> slot = codeSlot;
            if (slot != null) slot.close();
        }

        public Optional<SupervisorId> parentId() {
            requireSupervisorContext("inspect supervisor parent");
            requireCallerRuntimeAffinity("inspect supervisor parent");
            return Optional.ofNullable(parent).map(ActorSupervisor::id);
        }

        /** Directly supervised child supervisors. */
        public Set<SupervisorId> childSupervisorIds() {
            requireSupervisorContext("inspect child supervisors");
            requireCallerRuntimeAffinity("inspect child supervisors");
            return Set.copyOf(supervisors.values().stream()
                    .filter(candidate -> candidate.parent == this)
                    .map(ActorSupervisor::id)
                    .toList());
        }

        private boolean isDescendantOf(ActorSupervisor ancestor) {
            for (ActorSupervisor cursor = this; cursor != null; cursor = cursor.parent) {
                if (cursor == ancestor) return true;
            }
            return false;
        }

        /** Read-only snapshot; closed groups disappear from the association. */
        public Set<ActorGroupId> advisedGroupIds() {
            requireSupervisorContext("inspect supervisor ActorGroups");
            requireCallerRuntimeAffinity("inspect supervisor ActorGroups");
            return Set.copyOf(actorGroups.values().stream()
                    .filter(group -> group.supervisor == this && !group.closed())
                    .map(ActorGroup::id)
                    .toList());
        }

        /** Groups directly or transitively supervised by this node. */
        public Set<ActorGroupId> subtreeGroupIds() {
            requireSupervisorContext("inspect supervisor subtree ActorGroups");
            requireCallerRuntimeAffinity("inspect supervisor subtree ActorGroups");
            return Set.copyOf(actorGroups.values().stream()
                    .filter(group -> !group.closed()
                            && group.supervisor.isDescendantOf(this))
                    .map(ActorGroup::id)
                    .toList());
        }
    }

    /**
     * Host-only, bounded-observation substrate: make an immutable copy of the
     * registered supervisor identities. This is NOT CONTROL admission, a
     * globally atomic actor-health snapshot, or a guest-callable API.
     *
     * The returned handles remain runtime-local. In particular, this method
     * never exposes actor heaps, mailbox payloads or foreign runtime state.
     */
    Map<SupervisorId, ActorSupervisor> supervisorRegistryForObservation() {
        requireSupervisorContext("observe supervisor registry");
        requireCallerRuntimeAffinity("observe supervisor registry");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        return Map.copyOf(supervisors);
    }

    /**
     * Submit a host-owned observation turn through the existing VM-provided
     * CONTROL dispatcher. Standalone runtimes without a configured dispatcher
     * fail admission: observation must not create an independent thread pool
     * or steal ordinary actor/mailbox resources.
     *
     * This is a host substrate, not a guest capability or evidence that
     * full supervisor CONTROL snapshot fanout is implemented.
     */
    OresFuture<Void> dispatchSupervisorObservationControl(Runnable turn) {
        requireSupervisorContext("dispatch supervisor observation CONTROL");
        requireCallerRuntimeAffinity("dispatch supervisor observation CONTROL");
        Objects.requireNonNull(turn, "turn");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        return Objects.requireNonNull(
                controlDispatcher.execute(turn),
                "configured CONTROL dispatcher returned null Future");
    }

    /**
     * Verify exact direct-supervisor lifecycle ownership for a host virtual-actor
     * activation binding. Merely belonging to an ActorGroup is insufficient:
     * the worker must be registered as its managed child and the group must
     * belong to this exact supervisor.
     */
    boolean actorManagedBySupervisor(ActorRef<?> ref, ActorSupervisor supervisor) {
        requireSupervisorContext("verify virtual actor supervisor ownership");
        requireCallerRuntimeAffinity("verify virtual actor supervisor ownership");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(supervisor, "supervisor");
        if (!ref.ownedBy(this) || supervisors.get(supervisor.id()) != supervisor)
            return false;
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref || cell.stopped.get() || cell.finalized)
            return false;
        ActorGroupId owner = cell.managedByGroup.get();
        if (owner == null) return false;
        ActorGroup group = actorGroups.get(owner);
        return group != null && !group.closed()
                && group.supervisor == supervisor
                && group.managedWorkers.get(ref.id()) == ref
                && !cell.stopped.get();
    }

    /**
     * Atomically bind one stable virtual identity to exactly one supervisor for
     * this runtime lifetime. The directory identity deliberately excludes the
     * supervisor ID; management ownership is a separate authority edge.
     */
    void claimVirtualActorOwner(VirtualActorActivationRegistry.Identity identity,
                                ActorSupervisor supervisor) {
        requireSupervisorContext("claim virtual actor ownership");
        requireCallerRuntimeAffinity("claim virtual actor ownership");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(supervisor, "supervisor");
        if (supervisors.get(supervisor.id()) != supervisor)
            throw new SecurityException("foreign virtual actor supervisor");
        synchronized (runtimeLifecycleLock) {
            if (closed.get()) throw new IllegalStateException("actor runtime is closed");
            SupervisorId existing = virtualActorOwners.get(identity);
            if (existing != null) {
                if (!existing.equals(supervisor.id()))
                    throw new SecurityException("virtual actor identity already belongs to another supervisor");
                return;
            }
            if (virtualActorOwners.size() >= dispatcherConfig.maxActors())
                throw new IllegalStateException("virtual actor logical identity limit exceeded");
            SupervisorId raced = virtualActorOwners.putIfAbsent(identity, supervisor.id());
            if (raced != null && !raced.equals(supervisor.id()))
                throw new SecurityException("virtual actor identity already belongs to another supervisor");
        }
    }

    VirtualActorActivationRegistry virtualActorRegistry(
            ActorSupervisor supervisor, String domain, int maxIdentities, int mailboxCapacity) {
        requireSupervisorContext("obtain virtual actor registry");
        requireCallerRuntimeAffinity("obtain virtual actor registry");
        Objects.requireNonNull(supervisor, "supervisor");
        Objects.requireNonNull(domain, "domain");
        if (supervisors.get(supervisor.id()) != supervisor)
            throw new SecurityException("foreign virtual actor supervisor");
        if (maxIdentities <= 0 || mailboxCapacity <= 0)
            throw new IllegalArgumentException("virtual actor registry limits must be positive");
        synchronized (runtimeLifecycleLock) {
            if (closed.get()) throw new IllegalStateException("actor runtime is closed");
            VirtualActorRegistryOwner existing = virtualActorRegistries.get(supervisor.id());
            if (existing != null) {
                if (!existing.domain().equals(domain)
                        || existing.maxIdentities() != maxIdentities
                        || existing.mailboxCapacity() != mailboxCapacity)
                    throw new IllegalStateException("virtual actor registry configuration cannot change during runtime lifetime");
                return existing.registry();
            }
            VirtualActorActivationRegistry registry = new VirtualActorActivationRegistry(
                    domain, maxIdentities, mailboxCapacity, this::allocateVirtualActorGeneration);
            virtualActorRegistries.put(supervisor.id(), new VirtualActorRegistryOwner(
                    domain, maxIdentities, mailboxCapacity, registry));
            return registry;
        }
    }

    void claimVirtualActorDirectory(Object directory, ActorSupervisor supervisor) {
        requireSupervisorContext("claim virtual actor directory");
        requireCallerRuntimeAffinity("claim virtual actor directory");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(supervisor, "supervisor");
        if (supervisors.get(supervisor.id()) != supervisor)
            throw new SecurityException("foreign virtual actor supervisor");
        Object prior = virtualActorDirectoryOwners.putIfAbsent(supervisor.id(), directory);
        if (prior != null && prior != directory)
            throw new IllegalStateException("a virtual actor directory is already registered for this supervisor");
    }

    void releaseVirtualActorDirectory(Object directory, ActorSupervisor supervisor) {
        requireSupervisorContext("release virtual actor directory");
        requireCallerRuntimeAffinity("release virtual actor directory");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(supervisor, "supervisor");
        if (!virtualActorDirectoryOwners.remove(supervisor.id(), directory))
            throw new IllegalStateException("virtual actor directory ownership changed");
    }

    long allocateVirtualActorGeneration() {
        requireSupervisorContext("allocate virtual actor generation");
        requireCallerRuntimeAffinity("allocate virtual actor generation");
        while (true) {
            long current = nextVirtualActorGeneration.get();
            if (current == Long.MAX_VALUE)
                throw new IllegalStateException("runtime virtual actor generation budget exhausted");
            long next = current + 1L;
            if (nextVirtualActorGeneration.compareAndSet(current, next)) return next;
        }
    }

    boolean ownsVirtualActor(VirtualActorActivationRegistry.Identity identity,
                             ActorSupervisor supervisor) {
        requireSupervisorContext("inspect virtual actor ownership");
        requireCallerRuntimeAffinity("inspect virtual actor ownership");
        return supervisors.get(supervisor.id()) == supervisor
                && supervisor.id().equals(virtualActorOwners.get(identity));
    }

    /** The runtime's non-null fallback supervisor for legacy group creation. */
    public ActorSupervisor rootSupervisor() {
        requireSupervisorContext("inspect the root ActorSupervisor");
        return rootSupervisor;
    }

    /** Register a supervisor immediately below the runtime root. */
    public ActorSupervisor createSupervisor() {
        return createChildSupervisor(rootSupervisor);
    }

    /**
     * Create a supervisor whose parent is another same-runtime supervisor.
     * Parentage is fixed for the lifetime of this supervisor identity.
     * A logical supervisor will eventually execute as a CONTROL-lane actor,
     * not as a dedicated thread or mandatory OS process.
     */
    public ActorSupervisor createChildSupervisor(ActorSupervisor parent) {
        requireSupervisorContext("create a child ActorSupervisor");
        requireCallerRuntimeAffinity("create a child ActorSupervisor");
        Objects.requireNonNull(parent, "parent");
        synchronized (runtimeLifecycleLock) {
            if (closed.get() || linkedExitSealed) throw new IllegalStateException("actor runtime admission sealed");
            if (supervisors.get(parent.id()) != parent)
                throw new IllegalArgumentException(
                        "parent ActorSupervisor belongs to another ActorRuntime");
            // Every link is immutable, but a client could otherwise construct a
            // very deep chain up to maxActors. Check BEFORE publishing any new
            // identity, so subtree enumeration/shutdown stays bounded by depth.
            int prospectiveDepth = 0;
            for (ActorSupervisor ancestor = parent; ancestor != null; ancestor = ancestor.parent) {
                if (++prospectiveDepth > MAX_SUPERVISOR_DEPTH)
                    throw new IllegalStateException(
                            "ActorSupervisor hierarchy depth limit exceeded: maximum "
                                    + MAX_SUPERVISOR_DEPTH);
            }
            if (supervisors.size() >= dispatcherConfig.maxActors())
                throw new IllegalStateException(
                        "ActorSupervisor runtime limit exceeded: maximum "
                                + dispatcherConfig.maxActors());
            while (true) {
                ActorSupervisor child = new ActorSupervisor(SupervisorId.create(), parent);
                if (supervisors.putIfAbsent(child.id(), child) == null)
                    return child;
            }
        }
    }

    /**
     * Cooperation domain orthogonal to the supervision tree.
     *
     * <p>An ActorGroup owns membership/capability state and one runtime event
     * bus. It does not own a dispatcher and is not itself an actor, so group
     * communication never serializes through a central mailbox.</p>
     */
    public final class ActorGroup implements AutoCloseable {
        private final ActorGroupId id;
        private final ActorId creator;
        private final ActorSupervisor supervisor;
        private final int memberLimit;
        private final int eventTopicLimit;
        private final Set<ActorId> members = ConcurrentHashMap.newKeySet();
        // Explicitly lifecycle-managed workers, distinct from cooperating
        // members: membership never grants cancellation authority.
        private final Map<ActorId, ActorRef<?>> managedWorkers = new ConcurrentHashMap<>();
        // Guarded by authorityLock: a stop-admitted actor cannot be released
        // into a different supervisor before stop actually dispatches.
        private final Set<ActorId> stoppingWorkers = new java.util.HashSet<>();
        private final AtomicBoolean groupClosed = new AtomicBoolean();
        // Manager-owned shutdown admission fence; mailbox work already admitted may drain.
        private boolean workerAdmissionFenced; // guarded by authorityLock
        // A group has precisely one supervisor shutdown owner across ALL
        // coordinators in this ActorRuntime; cannot be rebound after closing.
        private SupervisorShutdownTree shutdownTreeOwner; // guarded by authorityLock
        // Runtime-owned, non-cancellable observer; actor retirement may outlive
        // group admission revocation and clearing managed-worker references.
        private final OresFuture<Void> closedWorkersDone =
                new OresFuture<>(() -> false, () -> { });
        // Protected by authorityLock. Cardinality of the workers captured at
        // close admission, after their public ActorRefs have been revoked.
        private int closedWorkerCount;
        // Group completion requires BOTH worker finalization and transport
        // teardown. A zero-worker group must not complete before its Mailman,
        // event bus and membership state have actually been closed.
        private final AtomicInteger closePendingWorkers = new AtomicInteger(-1);
        private final AtomicBoolean closeTransportTeardownDone = new AtomicBoolean();
        private final AtomicReference<Throwable> closeTerminalFailure = new AtomicReference<>();
        private final Object authorityLock = new Object();
        /** Optional host CONTROL callback; copied into each physical binding. */
        private Function<VirtualActorTerminalNotice, CompletionStage<Void>>
                virtualActorTerminalHandler;
        /** No late subscription after a physical virtual actor has bound. */
        private boolean virtualActorBindingEverStarted;
        // Trusted runtime resource closures, not guest callbacks. Invoked
        // outside authorityLock after the group is fenced but before worker
        // cancellation and event-bus teardown.
        private final Set<Runnable> infrastructureCloseHooks = new LinkedHashSet<>();
        private final ActorEventBus eventBus;
        private final AtomicReference<GroupMailmanState<?>> mailmanState = new AtomicReference<>();
        // One in-flight field-major collection per cooperation group. Epochs
        // never expose raw actor-owned memory to other group members.
        private final AtomicReference<ActorGroupColumnarEpoch> activeColumnarEpoch =
                new AtomicReference<>();
        private final AtomicLong nextColumnarEpochId = new AtomicLong();
        private UUID joinSecret = UUID.randomUUID();

        private ActorGroup(
                ActorGroupId id,
                ActorId creator,
                IsolatePolicy creatorPolicy,
                ActorSupervisor supervisor) {
            this.id = Objects.requireNonNull(id, "id");
            this.creator = creator;
            this.supervisor = Objects.requireNonNull(supervisor, "supervisor");
            Objects.requireNonNull(creatorPolicy, "creatorPolicy");
            this.memberLimit = Math.max(
                    1,
                    Math.min(
                            dispatcherConfig.maxActors(),
                            creatorPolicy.maxMailboxMessages()));
            this.eventTopicLimit = Math.max(
                    1,
                    Math.min(
                            MAX_EVENT_TOPICS_PER_GROUP,
                            creatorPolicy.maxMailboxMessages()));
            this.eventBus = new ActorEventBus(ActorRuntime.this, this);
            if (creator != null) members.add(creator);
        }

        public ActorGroupId id() { return id; }

        /** Public identity only; this does not expose the supervisor capability. */
        public SupervisorId supervisorId() {
            requireObserver("inspect ActorGroup supervisor");
            return supervisor.id();
        }

        /**
         * Host-only reservation. A logical reference is not a live actor:
         * reservation burns N even if initialization aborts. The matching
         * bind must occur before exposing the physical actor to guest code.
         */
        /** Prefer this host-minted generation for ordinary local activation. */
        public long reserveNextVirtualActorGeneration(
                VirtualActorActivationRegistry.Identity identity) {
            requireSupervisor("reserve next virtual actor generation");
            requireCallerRuntimeAffinity("reserve next virtual actor generation");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor owner group");
                return virtualActorFences.reserveNext(supervisor.id(), id, identity);
            }
        }

        public void reserveVirtualActorGeneration(
                VirtualActorActivationRegistry.Identity identity, long generation) {
            requireSupervisor("reserve virtual actor generation");
            requireCallerRuntimeAffinity("reserve virtual actor generation");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor owner group");
                virtualActorFences.reserve(supervisor.id(), id, identity, generation);
            }
        }

        public void abortVirtualActorGeneration(
                VirtualActorActivationRegistry.Identity identity, long generation) {
            requireSupervisor("abort virtual actor generation");
            requireCallerRuntimeAffinity("abort virtual actor generation");
            synchronized (authorityLock) {
                virtualActorFences.abort(supervisor.id(), id, identity, generation);
            }
        }

        /**
         * Bind a real managed worker to one reserved generation. The cell
         * lifecycle lock fences STOP and physical finalization; the group
         * authority lock fences releaseWorker and close. In this path,
         * lifecycleLock -> authorityLock matches termination ordering.
         */
        /**
         * Enable one bounded terminal CONTROL receipt callback per group.
         * The dispatcher is VM-provided; callbacks must return a completion
         * stage and remain fenced across asynchronous policy side effects.
         * This is host-only, never callable from actor guest code.
         */
        public void installVirtualActorTerminalHandler(
                Function<VirtualActorTerminalNotice, CompletionStage<Void>> handler) {
            requireSupervisor("install virtual actor terminal CONTROL handler");
            requireCallerRuntimeAffinity("install virtual actor terminal CONTROL handler");
            Objects.requireNonNull(handler, "handler");
            synchronized (authorityLock) {
                requireOpen();
                if (virtualActorTerminalHandler != null)
                    throw new IllegalStateException("virtual terminal CONTROL handler already installed");
                if (virtualActorBindingEverStarted)
                    throw new IllegalStateException(
                            "install virtual terminal CONTROL before the first activation bind");
                virtualActorTerminalHandler = handler;
            }
        }

        public void bindVirtualActorIdentity(
                ActorRef<?> worker,
                VirtualActorActivationRegistry.Identity identity,
                long generation) {
            requireSupervisor("bind virtual actor identity");
            requireCallerRuntimeAffinity("bind virtual actor identity");
            Objects.requireNonNull(worker, "worker");
            if (!worker.ownedBy(ActorRuntime.this))
                throw new IllegalArgumentException("foreign virtual actor worker");
            ActorCell<?> cell = actors.get(worker.id());
            if (cell == null || cell.ref != worker)
                throw new IllegalStateException("unknown virtual actor worker");
            synchronized (cell.lifecycleLock) {
                synchronized (authorityLock) {
                    requireOpen();
                    if (actors.get(worker.id()) != cell || cell.stopped.get()
                            || cell.finalized || cell.forceKillFenced
                            || stoppingWorkers.contains(worker.id())
                            || managedWorkers.get(worker.id()) != worker
                            || !id.equals(cell.managedByGroup.get())
                            || !worker.isAlive()) {
                        throw new IllegalStateException(
                                "virtual worker is not live under this exact ActorGroup");
                    }
                    var terminalHandler = virtualActorTerminalHandler;
                    if (terminalHandler != null) {
                        virtualActorTerminalControl.admit(
                                this, supervisor.id(), id, identity, generation,
                                worker.id(), terminalHandler);
                    }
                    try {
                        virtualActorFences.bind(supervisor.id(), id, identity, generation, worker.id());
                        virtualActorBindingEverStarted = true;
                    } catch (RuntimeException | Error failure) {
                        if (terminalHandler != null)
                            virtualActorTerminalControl.discardUnbound(worker.id());
                        throw failure;
                    }
                }
            }
        }

        /**
         * Host-only inspection bridge. Directory state is a projection of the
         * same generation/physical/terminal authority used by activation and
         * CONTROL: no directory-owned generation counters or mutable mirrors.
         */
        void requireVirtualActorDirectoryHost() {
            requireSupervisor("inspect current-main virtual actor directory");
            requireCallerRuntimeAffinity("inspect current-main virtual actor directory");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor directory group");
            }
        }

        Optional<VirtualActorRuntimeGenerationFence.DirectoryEntry>
        inspectVirtualActorDirectory(VirtualActorActivationRegistry.Identity identity) {
            requireSupervisor("inspect current-main virtual actor identity");
            requireCallerRuntimeAffinity("inspect current-main virtual actor identity");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor directory group");
                return virtualActorFences.inspectDirectory(supervisor.id(), identity);
            }
        }

        VirtualActorRuntimeGenerationFence.DirectoryPage
        pageVirtualActorDirectory(String tenant, int limit, long revision,
                                  VirtualActorActivationRegistry.Identity after) {
            requireSupervisor("list current-main virtual actor directory");
            requireCallerRuntimeAffinity("list current-main virtual actor directory");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor directory group");
                return virtualActorFences.listDirectory(
                        supervisor.id(), tenant, limit, revision, after);
            }
        }

        /** A generation watermark check; not sufficient to trust a terminal notice. */
        public boolean isCurrentVirtualActorGeneration(
                VirtualActorActivationRegistry.Identity identity, long generation) {
            requireSupervisor("check virtual actor generation");
            requireCallerRuntimeAffinity("check virtual actor generation");
            if (groupClosed.get() || closed.get()) return false;
            return virtualActorFences.isCurrent(supervisor.id(), id, identity, generation);
        }

        /**
         * Read-only host diagnostic: is this exact retired ActorId still the
         * unclaimed current terminal receipt? This check is NOT an atomic
         * policy authorization. CONTROL must claim and hold the one-shot
         * beginVirtualActorTerminalDecision lease through the policy effect.
         */
        public boolean isCurrentVirtualActorTerminal(
                VirtualActorActivationRegistry.Identity identity,
                long generation,
                ActorId physical) {
            requireSupervisor("check virtual actor terminal identity");
            requireCallerRuntimeAffinity("check virtual actor terminal identity");
            if (groupClosed.get() || closed.get()) return false;
            return virtualActorFences.isCurrentTerminal(
                    supervisor.id(), id, identity, generation, physical);
        }

        /**
         * Internal supervisor CONTROL admission, not a guest-callable API.
         * The one-shot lease blocks replacement reservation until a trusted
         * terminal policy decision has finished outside the ledger lock.
         */
        VirtualActorRuntimeGenerationFence.TerminalDecisionLease
        beginVirtualActorTerminalDecision(
                VirtualActorActivationRegistry.Identity identity,
                long generation, ActorId physical) {
            requireSupervisor("begin virtual actor terminal CONTROL decision");
            requireCallerRuntimeAffinity("begin virtual actor terminal CONTROL decision");
            synchronized (authorityLock) {
                requireOpen();
                if (actorGroups.get(id) != this)
                    throw new IllegalStateException("unregistered virtual actor group");
                return virtualActorFences.beginTerminalDecision(
                        supervisor.id(), id, identity, generation, physical);
            }
        }

        boolean ownedBy(ActorRuntime runtime) { return ActorRuntime.this == runtime; }

        /** Trusted-host exclusive supervisor assignment, before CONTROL publication. */
        void bindSupervisorShutdownTree(SupervisorShutdownTree owner) {
            Objects.requireNonNull(owner, "owner");
            requireSupervisorContext("bind an ActorGroup to a shutdown supervisor");
            synchronized (authorityLock) {
                requireOpen();
                if (workerAdmissionFenced || shutdownTreeOwner != null) {
                    throw new IllegalStateException("ActorGroup already fenced or supervised: " + id);
                }
                shutdownTreeOwner = owner;
            }
        }

        public Optional<ActorId> creatorId() {
            requireObserver("inspect ActorGroup creator");
            return Optional.ofNullable(creator);
        }

        public boolean closed() {
            return groupClosed.get() || ActorRuntime.this.closed.get();
        }

        void registerInfrastructureClose(Runnable hook) {
            Objects.requireNonNull(hook, "hook");
            synchronized (authorityLock) {
                requireOpen();
                infrastructureCloseHooks.add(hook);
            }
        }

        public int memberCount() {
            requireObserver("inspect ActorGroup membership");
            return closed() ? 0 : members.size();
        }

        public Set<ActorId> memberIds() {
            requireObserver("inspect ActorGroup membership");
            return closed() ? Set.of() : Set.copyOf(members);
        }

        /**
         * Opt a worker into lifecycle management without automatically joining
         * it to the group's event bus. Cooperating membership and structured
         * lifecycle ownership are separate capabilities.
         *
         * Host/supervisors may manage runtime-local actors. Inside an actor,
         * only the group's creator may register a structured descendant.
         */
        public <M> ActorRef<M> manageWorker(ActorRef<M> worker) {
            Objects.requireNonNull(worker, "worker");
            requireManager("manage an ActorGroup worker");
            if (!worker.ownedBy(ActorRuntime.this)) {
                throw new IllegalArgumentException("worker belongs to a different ActorRuntime");
            }
            requireActorLifecycleAuthority(worker, "manage an ActorGroup worker");
            synchronized (authorityLock) {
                requireOpen();
                requireWorkerAdmissionOpen();
                ActorCell<?> cell = actors.get(worker.id());
                if (cell == null || cell.stopped.get() || stoppingWorkers.contains(worker.id())) {
                    throw new IllegalStateException("cannot manage a stopped, stopping or unknown worker");
                }
                if (!managedWorkers.containsKey(worker.id()) && managedWorkers.size() >= memberLimit) {
                    throw new IllegalStateException(
                            "ActorGroup managed worker limit exceeded: maximum " + memberLimit);
                }
                // A worker has exactly one structured ActorGroup owner.
                // Other cooperation groups may still admit it as a member,
                // but no second manager may acquire independent stop rights.
                ActorGroupId owningGroup = cell.managedByGroup.get();
                if (owningGroup == null) {
                    if (cell.managedByGroup.compareAndSet(null, id)) {
                        owningGroup = id;
                    } else {
                        owningGroup = cell.managedByGroup.get();
                    }
                }
                if (!id.equals(owningGroup)) {
                    throw new IllegalStateException(
                            "actor is already managed by a different ActorGroup");
                }
                managedWorkers.putIfAbsent(worker.id(), worker);
                if (cell.stopped.get()) {
                    managedWorkers.remove(worker.id(), worker);
                    throw new IllegalStateException("worker stopped during group admission");
                }
            }
            return worker;
        }

        /**
         * Spawn and install lifecycle ownership in one group admission turn.
         * The authority lock serializes with closeFromRuntime, so close never
         * snapshots managedWorkers between a spawn and its registration.
         * No user behavior factory executes during spawnInternal: actor
         * initialization is deferred until its dispatcher is scheduled.
         *
         * Invariant: successful return has an owner, or concurrent close has
         * already revoked it and requested cancellation. A failed admission
         * must cancel the unexposed actor before propagating the error.
         */
        public <M> ActorRef<M> spawnWorker(
                ActorKind kind,
                IsolatePolicy policy,
                BehaviorFactory<M> behaviorFactory) {
            requireManager("spawn an ActorGroup worker");
            synchronized (authorityLock) {
                requireOpen();
                requireWorkerAdmissionOpen();
                ActorRef<M> worker = ActorRuntime.this.spawn(kind, policy, behaviorFactory);
                try {
                    return manageWorker(worker);
                } catch (RuntimeException | Error failure) {
                    try {
                        worker.cancel();
                    } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                        throw preservePriorCleanupFailure(failure, fatal);
                    } catch (RuntimeException | Error cleanup) {
                        accumulateCleanupFailure(failure, cleanup);
                    }
                    throw failure;
                }
            }
        }

        /** Non-blocking readiness barrier retaining the worker reference. */
        public <M> OresFuture<ActorRef<M>> spawnReadyWorker(
                ActorKind kind,
                IsolatePolicy policy,
                BehaviorFactory<M> behaviorFactory) {
            return spawnWorker(kind, policy, behaviorFactory).readyRef();
        }

        /**
         * Transfer one live actor out of the group's lifecycle authority
         * without stopping it or changing cooperative group membership.
         * A second group can adopt only after the old cell ownership token
         * has been atomically cleared under the same admission lock.
         */
        public boolean releaseWorker(ActorRef<?> worker) {
            requireManager("release an ActorGroup worker");
            Objects.requireNonNull(worker, "worker");
            if (!worker.ownedBy(ActorRuntime.this)) {
                throw new IllegalArgumentException("worker belongs to a different ActorRuntime");
            }
            synchronized (authorityLock) {
                requireOpen();
                requireWorkerAdmissionOpen();
                if (stoppingWorkers.contains(worker.id())) {
                    throw new IllegalStateException(
                            "cannot transfer worker after stop/cancellation was admitted");
                }
                if (!managedWorkers.containsKey(worker.id())) return false;
                if (virtualActorFences.bound(worker.id()))
                    throw new IllegalStateException(
                            "cannot transfer a worker while it owns a virtual actor activation");
                ActorCell<?> cell = actors.get(worker.id());
                if (cell == null || cell.stopped.get()) {
                    throw new IllegalStateException("cannot transfer a stopped worker");
                }
                if (!cell.managedByGroup.compareAndSet(id, null)) {
                    throw new IllegalStateException("worker lifecycle owner changed unexpectedly");
                }
                managedWorkers.remove(worker.id(), worker);
                return true;
            }
        }

        /**
         * Begin a bounded scalar SoA collection of the CURRENT cooperating
         * members. The caller coordinates mailbox requests separately.
         * Member departure/termination and group close fail the entire epoch.
         * This is a host/runtime API, not yet an Oreslang guest-language builtin.
         */
        public ActorGroupColumnarEpoch beginDoubleEpoch(List<String> fields) {
            requireManager("begin an ActorGroup columnar epoch");
            ActorGroupColumnarEpoch epoch;
            ActorGroupColumnarEpoch.Snapshot empty;
            synchronized (groupMembershipLock) {
                synchronized (authorityLock) {
                    requireOpen();
                    epoch = installColumnarEpochLocked(new ArrayList<>(members), fields);
                    empty = epoch.emptySnapshot();
                }
            }
            if (empty != null) epoch.succeed(empty);
            return epoch;
        }

        /**
         * One group-level request to typed ActorRefs, using ordinary mailbox
         * transport (including private/untrusted isolation checks). The
         * factory receives the new epoch ID and creates ONE command; each
         * target receives it through ActorRef.send. There is no atomic
         * multi-recipient delivery: failed admission fails the collection,
         * but earlier mailbox sends may already have succeeded.
         */
        public <M> ActorGroupColumnarEpoch requestDoubleEpoch(
                List<ActorRef<M>> recipients,
                Function<Long, M> commandFactory,
                List<String> fields) {
            requireManager("request an ActorGroup columnar epoch");
            Objects.requireNonNull(commandFactory, "commandFactory");
            List<ActorRef<M>> targets = List.copyOf(recipients);
            ActorGroupColumnarEpoch epoch;
            ActorGroupColumnarEpoch.Snapshot empty;
            synchronized (groupMembershipLock) {
                synchronized (authorityLock) {
                    requireOpen();
                    List<ActorId> selected = new ArrayList<>(targets.size());
                    Set<ActorId> unique = new java.util.HashSet<>();
                    for (ActorRef<M> ref : targets) {
                        if (!ref.ownedBy(ActorRuntime.this)) {
                            throw new IllegalArgumentException("cross-runtime ActorRef in batch");
                        }
                        ActorCell<?> cell = actors.get(ref.id());
                        if (cell == null || cell.ref != ref || cell.stopped.get()
                                || !members.contains(ref.id())) {
                            throw new IllegalStateException(
                                    "batch recipient is not a live group member");
                        }
                        if (!unique.add(ref.id())) {
                            throw new IllegalArgumentException("duplicate batch recipient");
                        }
                        selected.add(ref.id());
                    }
                    epoch = installColumnarEpochLocked(selected, fields);
                    empty = epoch.emptySnapshot();
                }
            }
            if (empty != null) {
                epoch.succeed(empty);
                return epoch;
            }
            try {
                M command = Objects.requireNonNull(
                        commandFactory.apply(epoch.epochId()), "batch command");
                for (ActorRef<M> ref : targets) {
                    if (groupClosed.get() || epoch.terminal()) {
                        throw new IllegalStateException("columnar epoch revoked during dispatch");
                    }
                    ref.send(command);
                }
            } catch (RuntimeException dispatchFailure) {
                // Recipients accepted before this failure may still run. Give
                // the caller the failed Future rather than losing its only
                // observable result handle after partial fanout.
                if (epoch.abort()) epoch.fail(dispatchFailure);
                return epoch;
            } catch (Error fatal) {
                if (epoch.abort()) epoch.fail(fatal);
                throw fatal;
            }
            return epoch;
        }

        private ActorGroupColumnarEpoch installColumnarEpochLocked(
                List<ActorId> selected, List<String> fields) {
            ActorGroupColumnarEpoch prior = activeColumnarEpoch.get();
            if (prior != null && !prior.terminal()) {
                throw new IllegalStateException("ActorGroup already has an active columnar epoch");
            }
            selected.sort((left, right) -> left.value().compareTo(right.value()));
            long epochId = nextColumnarEpochId.incrementAndGet();
            if (epochId <= 0) throw new IllegalStateException("columnar epoch ID exhausted");
            ActorGroupColumnarEpoch next =
                    new ActorGroupColumnarEpoch(epochId, selected, fields);
            activeColumnarEpoch.set(next);
            return next;
        }

        /** Called ONLY by a participating actor from its own scheduled turn. */
        public void publishDoubleEpoch(long epochId, double... row) {
            ActorGroupColumnarEpoch active;
            ActorGroupColumnarEpoch.Snapshot result;
            synchronized (groupMembershipLock) {
                ActorId publisher = requireCurrentMember("publish ActorGroup epoch data");
                active = activeColumnarEpoch.get();
                if (active == null || active.epochId() != epochId) {
                    throw new IllegalStateException("stale or unknown columnar epoch");
                }
                result = active.publish(publisher, row);
            }
            // Future notification is outside all group/membership locks.
            if (result != null) active.succeed(result);
        }

        /** Live managed workers at a point in time; never exposes cancellation authority. */
        public List<ActorRef<?>> workers() {
            requireObserver("inspect ActorGroup workers");
            return closed() ? List.of() : List.copyOf(managedWorkers.values());
        }

        public int workerCount() {
            requireObserver("inspect ActorGroup workers");
            return closed() ? 0 : managedWorkers.size();
        }

        private List<ActorRef<?>> barrierWorkerSnapshot() {
            synchronized (authorityLock) {
                // Runtime shutdown seals admission before physical actor
                // retirement. Do not route lifecycle barriers through workers(),
                // which intentionally hides retained ActorRefs as soon as the
                // enclosing runtime is closed. Until this group itself closes,
                // its managed-worker snapshot remains the barrier authority.
                return groupClosed.get()
                        ? List.of()
                        : List.copyOf(managedWorkers.values());
            }
        }

        /** The snapshot can be awaited without blocking an OresVM carrier. */
        public OresFuture<List<Void>> workersReady() {
            requireObserver("await ActorGroup workers readiness");
            return OresFutures.all(
                    barrierWorkerSnapshot().stream().map(ActorRef::ready).toList());
        }

        /**
         * Completion snapshot; new worker admissions are not included.
         *
         * After group close, managedWorkers is intentionally cleared to revoke
         * observation/cancellation authority. Its emptiness is not evidence
         * that already-admitted workers have retired. Reuse the runtime-owned
         * close barrier instead of completing an empty worker snapshot.
         */
        public OresFuture<List<Void>> workersDone() {
            requireObserver("await ActorGroup workers completion");
            final List<ActorRef<?>> snapshot;
            final boolean groupWasClosed;
            final int closeCount;
            synchronized (authorityLock) {
                groupWasClosed = groupClosed.get();
                closeCount = closedWorkerCount;
                snapshot = groupWasClosed
                        ? List.of()
                        : List.copyOf(managedWorkers.values());
            }
            if (groupWasClosed) {
                // Preserve the completion-result shape (one Void slot per
                // worker owned at close), including an empty closed group.
                // Every slot observes the same noncancellable close fence;
                // no actor references are retained or re-exposed.
                return OresFutures.all(
                        Collections.nCopies(closeCount, closedWorkersDone));
            }
            return OresFutures.all(
                    snapshot.stream().map(ActorRef::done).toList());
        }

        /**
         * Await all workers owned at group-close admission, not merely the
         * empty managed-worker registry after close has revoked admission.
         * This observes logical actor retirement, not loan-gated physical
         * FFM/native heap release.
         */
        public OresFuture<Void> closedDone() {
            requireObserver("observe ActorGroup close completion");
            return closedWorkersDone;
        }

        /**
         * Fence new managed-worker admissions without sealing actor mailboxes.
         * An in-flight spawn that loses this fence cancels its unpublished worker.
         * This is a CONTROL/manager operation, not a cooperation-membership right.
         */
        public void fenceWorkerAdmissions() {
            requireManager("fence ActorGroup worker admissions");
            synchronized (authorityLock) {
                if (!groupClosed.get()) workerAdmissionFenced = true;
            }
        }

        private void requireWorkerAdmissionOpen() {
            if (workerAdmissionFenced) {
                throw new IllegalStateException("ActorGroup worker admission is sealed: " + id);
            }
        }

        /**
         * Gracefully close the managed group: atomically revoke new admissions,
         * preserve accepted mailbox work and await each actor's done barrier.
         * Cancellation/timeout escalation belongs to the supervisor CONTROL
         * coordinator and must never forge successful physical finalization.
         */
        public OresFuture<Void> gracefulCloseAsync() {
            requireManager("gracefully close ActorGroup");
            closeFromRuntime(true);
            return closedWorkersDone;
        }

        /** Request group shutdown and obtain its noncancellable drain barrier. */
        public OresFuture<Void> closeAsync() {
            requireManager("close ActorGroup asynchronously");
            closeFromRuntime();
            return closedWorkersDone;
        }

        /** Manager-only graceful stop. Never acts on membership-only actors. */
        public void stopWorkers() {
            requireManager("stop ActorGroup workers");
            final List<ActorRef<?>> stopRequests;
            synchronized (authorityLock) {
                requireOpen();
                stopRequests = List.copyOf(managedWorkers.values());
                for (ActorRef<?> ref : stopRequests) stoppingWorkers.add(ref.id());
            }
            // Do not acquire actor lifecycle locks while group authority is
            // held: actor finalization takes its own lock before group cleanup.
            for (ActorRef<?> ref : stopRequests) {
                if (ref.isAlive()) ref.stop();
            }
        }

        /** Manager-only structured cancellation, not force-kill. */
        public int cancelWorkers() {
            requireManager("cancel ActorGroup workers");
            final List<ActorRef<?>> stopRequests;
            synchronized (authorityLock) {
                requireOpen();
                stopRequests = List.copyOf(managedWorkers.values());
                for (ActorRef<?> ref : stopRequests) stoppingWorkers.add(ref.id());
            }
            int cancelled = 0;
            for (ActorRef<?> ref : stopRequests) {
                if (ref.cancel()) cancelled++;
            }
            return cancelled;
        }

        int eventTopicLimit() { return eventTopicLimit; }

        public ActorEventBus events() {
            requireObserver("access ActorGroup events");
            requireOpen();
            return eventBus;
        }

        /**
         * Install the group's one logical serialized Mailman and bounded MPSC
         * outbox. The Mailman executes on the VM CONTROL scheduler supplied to
         * this ActorRuntime; it never owns a carrier thread or scheduler.
         */
        public <Out> void installMailman(
                int outboxCapacity,
                ActorMailman<Out> mailman) {
            requireManager("install an ActorGroup Mailman");
            requireOpen();
            if (outboxCapacity <= 0) {
                throw new IllegalArgumentException("ActorGroup Mailman outbox capacity must be > 0");
            }
            GroupMailmanState<Out> next =
                    new GroupMailmanState<>(this, outboxCapacity, mailman);
            installMailmanState(next);
        }

        /**
         * Install a resumable Mailman whose waits cooperatively release the
         * physical CONTROL carrier and resume through the runtime dispatcher.
         */
        public <Out> void installCooperativeMailman(
                int outboxCapacity,
                CooperativeActorMailman<Out> mailman) {
            requireManager("install a cooperative ActorGroup Mailman");
            requireOpen();
            if (outboxCapacity <= 0) {
                throw new IllegalArgumentException("ActorGroup Mailman outbox capacity must be > 0");
            }
            GroupMailmanState<Out> next =
                    new GroupMailmanState<>(this, outboxCapacity, mailman);
            installMailmanState(next);
        }

        private void installMailmanState(GroupMailmanState<?> next) {
            if (!mailmanState.compareAndSet(null, next)) {
                throw new IllegalStateException("ActorGroup already has a Mailman: " + id);
            }
            if (groupClosed.get() || closed.get()) {
                if (mailmanState.compareAndSet(next, null)) next.close();
                throw new IllegalStateException("ActorGroup closed while installing Mailman: " + id);
            }
        }

        public boolean hasMailman() {
            requireObserver("inspect ActorGroup Mailman");
            if (closed()) return false;
            GroupMailmanState<?> state = mailmanState.get();
            return state != null && !state.stopped();
        }

        /**
         * Emit one data-only value to this group's bounded Mailman outbox.
         * Actor identity is captured as metadata; the immutable payload is
         * quota-accounted until the Mailman consumes or teardown drains it.
         */
        public void emit(Object output) {
            ActorId sender = requireCurrentMember("emit to an ActorGroup Mailman");
            GroupMailmanState<?> state = mailmanState.get();
            if (state == null) {
                throw new IllegalStateException("ActorGroup has no configured Mailman: " + id);
            }
            state.emitUntyped(sender, output);
        }

        int mailmanOutboxSize() {
            GroupMailmanState<?> state = mailmanState.get();
            return state == null ? 0 : state.outboxSize();
        }

        public ActorGroupJoinCapability joinCapability() {
            requireManager("issue ActorGroup join capabilities");
            synchronized (authorityLock) {
                requireOpen();
                return new ActorGroupJoinCapability(id, joinSecret);
            }
        }

        /**
         * Runtime-internal join authority for runtime-owned named groups such as
         * otp/pg. Package-private on purpose: guest actors must receive an
         * explicit capability rather than minting one from a group id.
         */
        ActorGroupJoinCapability runtimeJoinCapability() {
            synchronized (authorityLock) {
                requireOpen();
                return new ActorGroupJoinCapability(id, joinSecret);
            }
        }

        /**
         * Invalidates previously issued join capabilities without disturbing
         * actors that are already members. Rotation and join admission are
         * linearized on authorityLock so a stale capability cannot validate
         * immediately before rotation and join immediately after it.
         */
        public ActorGroupJoinCapability rotateJoinCapability() {
            requireManager("rotate ActorGroup join capabilities");
            synchronized (authorityLock) {
                requireOpen();
                joinSecret = UUID.randomUUID();
                return new ActorGroupJoinCapability(id, joinSecret);
            }
        }

        public void joinCurrent(ActorGroupJoinCapability capability) {
            ActorId actorId = currentActorId().orElseThrow(() ->
                    new SecurityException("joinCurrent requires an actor execution context"));
            joinId(actorId, capability);
        }

        public void join(ActorRef<?> ref, ActorGroupJoinCapability capability) {
            Objects.requireNonNull(ref, "ref");
            requireCallerRuntimeAffinity("join an ActorGroup");
            if (!ref.ownedBy(ActorRuntime.this)) {
                throw new ActorInvalidReferenceException("ActorRef belongs to a different ActorRuntime");
            }
            ActorId caller = currentActorId().orElse(null);
            if (caller != null && !caller.equals(ref.id())) {
                throw new SecurityException("actor code may only join itself to an ActorGroup");
            }
            joinId(ref.id(), capability);
        }

        private void joinId(ActorId actorId, ActorGroupJoinCapability capability) {
            // One admission boundary across ALL groups, including creator
            // auto-memberships. Never reserve a slot on duplicate join.
            synchronized (groupMembershipLock) {
                synchronized (authorityLock) {
                    requireOpen();
                    requireCapabilityLocked(capability);
                    ActorCell<?> cell = actors.get(actorId);
                    if (cell == null || cell.stopped.get()) {
                        throw new IllegalStateException("actor is not alive: " + actorId);
                    }
                    if (members.contains(actorId)) return;
                    if (members.size() >= memberLimit) {
                        throw new IllegalStateException(
                                "ActorGroup member limit exceeded: maximum " + memberLimit);
                    }
                    Set<ActorGroupId> joined = groupMemberships.computeIfAbsent(
                            actorId, ignored -> new java.util.HashSet<>());
                    int limit = Math.max(1, Math.min(
                            MAX_ACTOR_GROUP_MEMBERSHIPS_PER_ACTOR,
                            cell.policy.maxMailboxMessages()));
                    if (joined.size() >= limit) {
                        throw new IllegalStateException(
                                "actor ActorGroup membership limit exceeded: maximum " + limit);
                    }
                    members.add(actorId);
                    joined.add(id);
                    if (groupClosed.get() || cell.stopped.get()) {
                        members.remove(actorId);
                        joined.remove(id);
                        if (joined.isEmpty()) groupMemberships.remove(actorId);
                        throw new IllegalStateException("ActorGroup or actor closed during join");
                    }
                }
            }
        }

        public void leaveCurrent() {
            ActorId actorId = requireCurrentMember("leave an ActorGroup");
            leaveId(actorId);
        }

        /**
         * Explicit membership revocation for a same-runtime ActorRef.
         * Host/supervisor code may remove a member; actor code may remove only
         * itself. Lifecycle ownership remains completely independent.
         */
        public void leave(ActorRef<?> ref) {
            Objects.requireNonNull(ref, "ref");
            requireCallerRuntimeAffinity("leave an ActorGroup");
            if (!ref.ownedBy(ActorRuntime.this)) {
                throw new ActorInvalidReferenceException(
                        "ActorRef belongs to a different ActorRuntime");
            }
            ActorId caller = currentActorId().orElse(null);
            if (caller != null && !caller.equals(ref.id())) {
                throw new SecurityException(
                        "actor code may only remove itself from an ActorGroup");
            }
            if (caller == null) requireManager("remove an ActorGroup member");
            leaveId(ref.id());
        }

        public boolean contains(ActorRef<?> ref) {
            Objects.requireNonNull(ref, "ref");
            requireObserver("inspect ActorGroup membership");
            if (closed() || !ref.ownedBy(ActorRuntime.this)) return false;
            return members.contains(ref.id());
        }

        private void requireObserver(String operation) {
            requireCallerRuntimeAffinity(operation);
            ActorId caller = currentActorId().orElse(null);
            if (caller != null && !isMember(caller)) {
                throw new SecurityException(
                        operation + " requires ActorGroup membership");
            }
        }

        boolean isMember(ActorId actorId) {
            return !groupClosed.get()
                    && !ActorRuntime.this.closed.get()
                    && members.contains(actorId);
        }

        /** Trusted runtime-facade observation without guest membership authority. */
        int runtimeMemberCount() {
            return groupClosed.get() ? 0 : members.size();
        }

        /** Trusted runtime-facade membership test without guest observer authority. */
        boolean runtimeContains(ActorId actorId) {
            return !groupClosed.get() && members.contains(actorId);
        }

        /** Trusted runtime-facade teardown for runtime-owned groups. */
        void runtimeClose() {
            closeFromRuntime();
        }

        ActorId requireCurrentMember(String operation) {
            requireCallerRuntimeAffinity(operation);
            ActorId actorId = currentActorId().orElseThrow(() ->
                    new SecurityException(operation + " requires an actor execution context"));
            if (!isMember(actorId)) {
                throw new SecurityException("actor " + actorId + " is not a member of ActorGroup " + id);
            }
            return actorId;
        }

        ActorId currentMemberOrSystem(String operation) {
            requireCallerRuntimeAffinity(operation);
            requireNotActorGroupMailman(operation);
            ActorId actorId = currentActorId().orElse(null);
            if (actorId != null && !isMember(actorId)) {
                throw new SecurityException("actor " + actorId + " is not a member of ActorGroup " + id);
            }
            return actorId;
        }

        void requireManager(String operation) {
            requireCallerRuntimeAffinity(operation);
            requireNotActorGroupMailman(operation);
            ActorId caller = currentActorId().orElse(null);
            if (caller != null && !Objects.equals(caller, creator)) {
                throw new SecurityException(
                        operation + " requires the ActorGroup creator or host/supervisor");
            }
        }

        void requireSupervisor(String operation) {
            requireSupervisorContext(operation);
        }

        private void requireCapability(ActorGroupJoinCapability capability) {
            synchronized (authorityLock) {
                requireCapabilityLocked(capability);
            }
        }

        private void requireCapabilityLocked(ActorGroupJoinCapability capability) {
            Objects.requireNonNull(capability, "capability");
            if (!capability.ownedBy(ActorRuntime.this)
                    || !id.equals(capability.groupId)
                    || !joinSecret.equals(capability.secret)) {
                throw new SecurityException("invalid or revoked ActorGroup join capability");
            }
        }

        /**
         * Logical membership revocation is serialized with join admission.
         * This is also used by the runtime-owned pg facade while its registry
         * lock is held: returning a cleanup instead of running it allows pg to
         * revoke the handle epoch and member together before another join.
         *
         * The returned action may settle Channel/Future callbacks. The caller
         * MUST run it only after dropping all registry and membership locks.
         */
        Runnable runtimeDetachCurrentMembership() {
            ActorId actorId = requireCurrentMember("leave an ActorGroup");
            return detachMemberWithoutFinalizing(actorId);
        }

        private Runnable detachMemberWithoutFinalizing(ActorId actorId) {
            final ActorGroupColumnarEpoch revoked;
            final Runnable subscriptionCleanup;
            synchronized (groupMembershipLock) {
                if (!members.remove(actorId)) return () -> { };
                Set<ActorGroupId> joined = groupMemberships.get(actorId);
                if (joined != null) {
                    joined.remove(id);
                    if (joined.isEmpty()) groupMemberships.remove(actorId);
                }
                ActorGroupColumnarEpoch epoch = activeColumnarEpoch.get();
                revoked = epoch != null && epoch.expects(actorId) && epoch.abort() ? epoch : null;
                // Detach under the membership fence; callbacks run after unlock.
                subscriptionCleanup = eventBus.detachActorSubscriptions(actorId);
            }
            return () -> finishMemberDetach(subscriptionCleanup, revoked);
        }

        /** Runs completion callbacks, so the caller must hold no group or registry lock. */
        private void finishMemberDetach(Runnable subscriptionCleanup, ActorGroupColumnarEpoch revoked) {
            Throwable cleanupFailure = null;
            try { subscriptionCleanup.run(); }
            catch (Throwable failure) { cleanupFailure = failure; }
            if (revoked != null) {
                try { revoked.fail(new IllegalStateException(
                        "ActorGroup member left or terminated during columnar epoch")); }
                catch (Throwable failure) {
                    if (cleanupFailure == null) cleanupFailure = failure;
                    else if (cleanupFailure != failure) cleanupFailure.addSuppressed(failure);
                }
            }
            if (cleanupFailure instanceof RuntimeException failure) throw failure;
            if (cleanupFailure instanceof Error failure) throw failure;
            if (cleanupFailure != null) throw new IllegalStateException("ActorGroup leave cleanup failed", cleanupFailure);
        }

        private void leaveId(ActorId actorId) {
            detachMemberWithoutFinalizing(actorId).run();
        }

        private void actorTerminated(ActorId actorId) {
            // Fenced against concurrent worker admission so stale actor refs
            // cannot be resurrected after finalization.
            final boolean creatorMustClose;
            synchronized (authorityLock) {
                managedWorkers.remove(actorId);
                stoppingWorkers.remove(actorId);
                // Both fields are guarded by authorityLock. A creator exit
                // racing supervisor fencing must observe one linearization
                // order, not an unfenced volatile/stale read.
                creatorMustClose = Objects.equals(creator, actorId)
                        && (!workerAdmissionFenced || shutdownTreeOwner == null);
            }
            leaveId(actorId);
            if (creatorMustClose) {
                // During supervised tree shutdown, CONTROL owns graceful
                // drain; creator exit must not replace it with cancellation.
                closeFromRuntime();
            }
        }

        private void requireOpen() {
            if (groupClosed.get() || closed.get()) {
                throw new IllegalStateException("ActorGroup is closed: " + id);
            }
        }

        @Override
        public void close() {
            requireManager("close an ActorGroup");
            closeFromRuntime();
        }

        private void closeFromRuntime() {
            closeFromRuntime(false);
        }

        private void closeFromRuntime(boolean graceful) {
            List<ActorRef<?>> owned;
            List<Runnable> infrastructureClosures;
            synchronized (authorityLock) {
                if (!groupClosed.compareAndSet(false, true)) return;
                // Pending generations are burned; live bindings remain
                // quarantined until the final physical retirement gate.
                virtualActorFences.abortPendingForGroup(id);
                workerAdmissionFenced = true;
                // Revocation is part of close: even a capability held by code
                // racing teardown can no longer pass validation.
                joinSecret = UUID.randomUUID();
                owned = List.copyOf(managedWorkers.values());
                closedWorkerCount = owned.size();
                infrastructureClosures = List.copyOf(infrastructureCloseHooks);
                infrastructureCloseHooks.clear();
                closePendingWorkers.set(owned.size());
                managedWorkers.clear();
                stoppingWorkers.clear();
            }
            // Revoke authority/membership metadata before invoking any
            // fallible cleanup hook. A fail-fast fatal JVM error may stop
            // subsequent cleanup, but must not leave a closed group published
            // as live or allow stale membership authority to survive.
            synchronized (groupMembershipLock) {
                for (ActorId member : members) {
                    Set<ActorGroupId> joined = groupMemberships.get(member);
                    if (joined != null) {
                        joined.remove(id);
                        if (joined.isEmpty()) groupMemberships.remove(member);
                    }
                }
                members.clear();
                if (creator != null) {
                    Set<ActorGroupId> created = createdGroupsByActor.get(creator);
                    if (created != null) {
                        created.remove(id);
                        if (created.isEmpty()) createdGroupsByActor.remove(creator);
                    }
                }
            }
            ActorGroupColumnarEpoch epoch = activeColumnarEpoch.get();
            if (epoch != null && epoch.abort()) {
                epoch.fail(new IllegalStateException("ActorGroup closed during columnar epoch"));
            }
            // Attach completion handlers before requesting cancellation: an
            // actor might finalize synchronously during the first stop call.
            // Keep only a future, not strong actor heap/arena references.
            for (ActorRef<?> worker : owned) {
                worker.done().whenCompleteRuntime((ignored, failure) -> {
                    if (failure != null) recordCloseFailure(failure);
                    if (closePendingWorkers.decrementAndGet() == 0) {
                        completeCloseIfReady();
                    }
                });
            }

            Throwable closeFailure = null;
            try {
                // Runtime resources are fenced after authority metadata has
                // retired. Ordinary unchecked failures aggregate; fatal JVM
                // errors remain fail-fast.
                for (Runnable closure : infrastructureClosures) {
                    try {
                        closure.run();
                    } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                        throw preservePriorCleanupFailure(closeFailure, fatal);
                    } catch (RuntimeException | Error failure) {
                        closeFailure = accumulateCleanupFailure(closeFailure, failure);
                    }
                }

                // Closing a cooperating group never cancels ordinary members.
                // Only explicitly managed workers are structurally cancelled.
                // Never abort event-bus and Mailman teardown because one worker's
                // ordinary cancellation hook failed. Preserve the failure for
                // the manager.
                for (ActorRef<?> worker : owned) {
                    try {
                        if (graceful) worker.gracefulStop();
                        else worker.cancel();
                    } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                        throw preservePriorCleanupFailure(closeFailure, fatal);
                    } catch (RuntimeException | Error failure) {
                        // The registry no longer holds this worker, so a refused
                        // graceful stop must still end it. This only requests
                        // cancellation; done() reports the physical exit.
                        if (graceful && worker.isAlive()) {
                            try {
                                worker.cancel();
                            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                                throw preservePriorCleanupFailure(failure, fatal);
                            } catch (RuntimeException | Error cancellation) {
                                accumulateCleanupFailure(failure, cancellation);
                            }
                        }
                        if (worker.isAlive()) {
                            closeFailure = accumulateCleanupFailure(closeFailure, failure);
                        }
                    }
                }
                try {
                    GroupMailmanState<?> mailman = mailmanState.getAndSet(null);
                    if (mailman != null) mailman.close();
                } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                    throw preservePriorCleanupFailure(closeFailure, fatal);
                } catch (RuntimeException | Error failure) {
                    closeFailure = accumulateCleanupFailure(closeFailure, failure);
                }
                try {
                    eventBus.closeFromGroup();
                } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                    throw preservePriorCleanupFailure(closeFailure, fatal);
                } catch (RuntimeException | Error failure) {
                    closeFailure = accumulateCleanupFailure(closeFailure, failure);
                }
            } finally {
                // Publication retirement is structural, not best-effort
                // cleanup. It must happen even when a fatal JVM error escapes.
                actorGroups.remove(id, this);
                // closeAsync() settles only after this teardown and every
                // worker's exit, and reports the first failure of either.
                recordCloseFailure(closeFailure);
                closeTransportTeardownDone.set(true);
                completeCloseIfReady();
            }
            if (closeFailure != null) {
                if (closeFailure instanceof RuntimeException runtimeFailure)
                    throw runtimeFailure;
                throw (Error) closeFailure;
            }
        }

        /**
         * Preserve secondary cleanup failures without allowing concurrent
         * terminal worker callbacks to overwrite the first authoritative
         * failure. Throwable.addSuppressed is synchronized by the JDK.
         */
        private void recordCloseFailure(Throwable failure) {
            if (failure == null) return;
            for (;;) {
                Throwable first = closeTerminalFailure.get();
                if (first != null) {
                    if (first != failure) first.addSuppressed(failure);
                    return;
                }
                if (closeTerminalFailure.compareAndSet(null, failure)) return;
            }
        }

        private void completeCloseIfReady() {
            if (!closeTransportTeardownDone.get() || closePendingWorkers.get() != 0) return;
            Throwable failure = closeTerminalFailure.get();
            if (failure == null) closedWorkersDone.completeFromRuntime(null);
            else closedWorkersDone.failFromRuntime(failure);
        }

        @Override
        public String toString() {
            return "ActorGroup[" + id.value() + ",closed=" + groupClosed.get() + "]";
        }
    }

    private static final class GroupMailmanEnvelope<Out> {
        private final ActorMail<Out> mail;
        private final ActorGroupEventReservation reservation;

        private GroupMailmanEnvelope(
                ActorMail<Out> mail,
                ActorGroupEventReservation reservation) {
            this.mail = Objects.requireNonNull(mail, "mail");
            this.reservation = Objects.requireNonNull(reservation, "reservation");
        }

        private void release() {
            reservation.close();
        }
    }

    private final class GroupMailmanState<Out> implements AutoCloseable {
        private final ActorGroup group;
        private final ActorMailman<Out> mailman;
        private final CooperativeActorMailman<Out> cooperativeMailman;
        private final ChannelRuntime.Channel<GroupMailmanEnvelope<Out>> outbox;
        private final Object admissionLock = new Object();
        private final AtomicLong nextSequence = new AtomicLong();
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private final AtomicBoolean stopped = new AtomicBoolean();
        private final AtomicReference<Thread> executionLease = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicReference<PendingMailmanTask> suspended = new AtomicReference<>();

        private GroupMailmanState(
                ActorGroup group,
                int outboxCapacity,
                ActorMailman<Out> mailman) {
            this(group, outboxCapacity, Objects.requireNonNull(mailman, "mailman"), null);
        }

        private GroupMailmanState(
                ActorGroup group,
                int outboxCapacity,
                CooperativeActorMailman<Out> mailman) {
            this(group, outboxCapacity, null, Objects.requireNonNull(mailman, "mailman"));
        }

        private GroupMailmanState(
                ActorGroup group,
                int outboxCapacity,
                ActorMailman<Out> mailman,
                CooperativeActorMailman<Out> cooperativeMailman) {
            this.group = Objects.requireNonNull(group, "group");
            if ((mailman == null) == (cooperativeMailman == null)) {
                throw new IllegalArgumentException(
                        "exactly one Mailman implementation must be configured");
            }
            this.mailman = mailman;
            this.cooperativeMailman = cooperativeMailman;
            this.outbox = new ChannelRuntime.Channel<>(outboxCapacity);
        }

        private final class PendingMailmanTask {
            private final GroupMailmanEnvelope<Out> envelope;
            private final AtomicBoolean active;
            private final ActorGroupContext context;
            private final OresScheduler.Task<Void> task;
            private final AtomicReference<OresFuture.RuntimeWaiterRegistration<?>> waiter =
                    new AtomicReference<>();
            private final AtomicBoolean released = new AtomicBoolean();
            /**
             * Producer completion may race the tail of the current CONTROL turn.
             * Record readiness separately from dispatch so another CONTROL carrier
             * cannot resume this logical Mailman before executionLease is released.
             */
            private final AtomicReference<OresScheduler.Resume> readyResume =
                    new AtomicReference<>();
            private final AtomicBoolean resumeDispatchScheduled = new AtomicBoolean();

            private PendingMailmanTask(
                    GroupMailmanEnvelope<Out> envelope,
                    AtomicBoolean active,
                    ActorGroupContext context,
                    OresScheduler.Task<Void> task) {
                this.envelope = Objects.requireNonNull(envelope, "envelope");
                this.active = Objects.requireNonNull(active, "active");
                this.context = Objects.requireNonNull(context, "context");
                this.task = Objects.requireNonNull(task, "task");
            }

            private void detachWaiter() {
                OresFuture.RuntimeWaiterRegistration<?> registration =
                        waiter.getAndSet(null);
                if (registration != null) registration.detach();
            }

            private void release() {
                detachWaiter();
                if (released.compareAndSet(false, true)) envelope.release();
            }
        }

        private boolean stopped() {
            return stopped.get();
        }

        @SuppressWarnings("unchecked")
        private void emitUntyped(ActorId sender, Object output) {
            emit(sender, (Out) output);
        }

        private void emit(ActorId sender, Out output) {
            Objects.requireNonNull(sender, "sender");
            Throwable priorFailure = failure.get();
            if (priorFailure != null) {
                throw new IllegalStateException(
                        "ActorGroup Mailman has failed for " + group.id,
                        priorFailure);
            }
            if (stopped.get() || group.closed() || closed.get()) {
                throw new IllegalStateException("ActorGroup Mailman is stopped for " + group.id);
            }

            FrozenActorGroupEventPayload frozen = freezeActorGroupEventPayload(output);
            GroupMailmanEnvelope<Out> envelope;
            synchronized (admissionLock) {
                if (stopped.get() || group.closed() || closed.get()) {
                    frozen.reservation().close();
                    throw new IllegalStateException(
                            "ActorGroup Mailman stopped during admission for " + group.id);
                }
                long sequence = nextSequence.getAndIncrement();
                envelope =
                        new GroupMailmanEnvelope<>(
                                new ActorMail<>(
                                        sender,
                                        group.id,
                                        sequence,
                                        (Out) frozen.value()),
                                frozen.reservation());

                if (!outbox.tryWrite(envelope)) {
                    envelope.release();
                    throw new IllegalStateException(
                            "ActorGroup Mailman outbox capacity exceeded for " + group.id);
                }
            }

            try {
                schedule();
            } catch (RuntimeException | Error admissionFailure) {
                failAndDrain(admissionFailure);
                throw admissionFailure;
            }
        }

        private void schedule() {
            if (stopped.get() || suspended.get() != null || outbox.size() == 0) return;
            if (!scheduled.compareAndSet(false, true)) return;

            final OresFuture<Void> dispatch;
            try {
                dispatch = Objects.requireNonNull(
                        controlDispatcher.execute(this::runQuantum),
                        "ActorGroup Mailman CONTROL dispatcher returned null Future");
            } catch (RuntimeException | Error submissionFailure) {
                scheduled.set(false);
                throw submissionFailure;
            }

            dispatch.whenCompleteRuntime((ignored, dispatchFailure) -> {
                if (dispatchFailure != null) {
                    failAndDrain(OresFuture.unwrap(dispatchFailure));
                }
            });
        }

        private ActorGroupContext newMailmanContext(AtomicBoolean active) {
            return new ActorGroupContext() {
                private void requireActive() {
                    if (!active.get() || executionLease.get() != Thread.currentThread()) {
                        throw new SecurityException(
                                "ActorGroupContext requires an active Mailman CONTROL turn");
                    }
                    ActorGroupMailmanExecution execution = CURRENT_ACTOR_GROUP_MAILMAN.get();
                    if (execution == null || execution.runtime() != ActorRuntime.this
                            || !execution.groupId().equals(group.id)) {
                        throw new SecurityException("ActorGroupContext belongs to another execution");
                    }
                }

                @Override
                public ActorGroupId groupId() {
                    requireActive();
                    return group.id;
                }

                @Override
                public int memberCount() {
                    requireActive();
                    if (stopped.get() || group.closed() || closed.get()) {
                        throw new IllegalStateException(
                                "ActorGroup Mailman is stopped for " + group.id);
                    }
                    return group.members.size();
                }

                @Override
                public <M> void send(ActorRef<M> target, M message) {
                    requireActive();
                    Objects.requireNonNull(target, "target");
                    synchronized (admissionLock) {
                        if (stopped.get() || group.closed() || closed.get()) {
                            throw new IllegalStateException(
                                    "ActorGroup Mailman is stopped for " + group.id);
                        }
                        sendFromActorGroupMailman(group, target, message);
                    }
                }
            };
        }

        private boolean enterExecutionLease() {
            Thread carrier = Thread.currentThread();
            if (!executionLease.compareAndSet(null, carrier)) {
                throw new IllegalStateException(
                        "single-Mailman execution lease violated for ActorGroup " + group.id);
            }
            ActorGroupMailmanExecution prior = CURRENT_ACTOR_GROUP_MAILMAN.get();
            if (prior != null) {
                executionLease.compareAndSet(carrier, null);
                throw new IllegalStateException(
                        "nested ActorGroup Mailman execution is not permitted");
            }
            CURRENT_ACTOR_GROUP_MAILMAN.set(
                    new ActorGroupMailmanExecution(ActorRuntime.this, group.id));
            return true;
        }

        private void leaveExecutionLease() {
            Thread carrier = Thread.currentThread();
            CURRENT_ACTOR_GROUP_MAILMAN.remove();
            if (!executionLease.compareAndSet(carrier, null)) {
                failure.compareAndSet(
                        null,
                        new IllegalStateException(
                                "ActorGroup Mailman execution lease ownership changed for "
                                        + group.id));
                stopped.set(true);
            }
        }

        private void runQuantum() {
            if (stopped.get()) {
                scheduled.set(false);
                return;
            }

            enterExecutionLease();
            try {
                int handled = 0;
                long startedAt = System.nanoTime();
                while (!stopped.get()
                        && handled < dispatcherConfig.throughput()
                        && (handled == 0
                                || System.nanoTime() - startedAt < MAILMAN_MAX_BATCH_NANOS)) {
                    GroupMailmanEnvelope<Out> envelope;
                    try {
                        envelope = outbox.tryRead().orElse(null);
                    } catch (ChannelRuntime.ChannelClosedException closedOutbox) {
                        if (stopped.get()) break;
                        throw closedOutbox;
                    }
                    if (envelope == null) break;

                    try {
                        if (cooperativeMailman != null) {
                            if (!startCooperativeEnvelope(envelope)) {
                                break;
                            }
                        } else {
                            runSynchronousEnvelope(envelope);
                        }
                    } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                        failure.compareAndSet(null, fatal);
                        stopped.set(true);
                        throw fatal;
                    } catch (Throwable mailmanFailure) {
                        failure.compareAndSet(null, mailmanFailure);
                        stopped.set(true);
                    }
                    handled++;
                }
            } finally {
                leaveExecutionLease();
                finishControlTurn();
            }
        }

        private void runSynchronousEnvelope(GroupMailmanEnvelope<Out> envelope)
                throws Exception {
            AtomicBoolean active = new AtomicBoolean(true);
            ActorGroupContext context = newMailmanContext(active);
            try {
                mailman.receiveMail(envelope.mail, context);
            } finally {
                active.set(false);
                envelope.release();
            }
        }

        private boolean startCooperativeEnvelope(GroupMailmanEnvelope<Out> envelope)
                throws Exception {
            AtomicBoolean active = new AtomicBoolean();
            ActorGroupContext context = newMailmanContext(active);
            OresScheduler.Task<Void> task;
            active.set(true);
            try {
                task = Objects.requireNonNull(
                        cooperativeMailman.createTask(envelope.mail, context),
                        "cooperative Mailman returned null task");
            } catch (Throwable factoryFailure) {
                // The envelope has already left the bounded outbox, so generic
                // drain logic can no longer see its reservation. Release it
                // here before propagating the factory failure.
                envelope.release();
                throw factoryFailure;
            } finally {
                active.set(false);
            }

            PendingMailmanTask pending =
                    new PendingMailmanTask(envelope, active, context, task);
            try {
                boolean done = advancePending(
                        pending,
                        new OresScheduler.Resume(true, null, null));
                if (done) pending.release();
                return done;
            } catch (Throwable failure) {
                pending.release();
                throw failure;
            }
        }

        private boolean advancePending(
                PendingMailmanTask pending,
                OresScheduler.Resume resume) throws Exception {
            if (stopped.get() || group.closed() || closed.get()) {
                throw new java.util.concurrent.CancellationException(
                        "ActorGroup Mailman stopped before cooperative resume");
            }

            final OresScheduler.Step<Void> step;
            pending.active.set(true);
            try {
                step = Objects.requireNonNull(
                        pending.task.resume(resume),
                        "cooperative Mailman task returned null Step");
            } finally {
                pending.active.set(false);
            }

            if (step instanceof OresScheduler.Done<?>) {
                return true;
            }
            if (step instanceof OresScheduler.Await<?> awaiting) {
                armPending(pending, awaiting.future());
                return false;
            }
            throw new IllegalStateException(
                    "unknown cooperative Mailman step " + step.getClass().getName());
        }

        private void armPending(
                PendingMailmanTask pending,
                OresFuture<?> awaited) {
            Objects.requireNonNull(awaited, "awaited");
            if (!suspended.compareAndSet(null, pending)) {
                throw new IllegalStateException(
                        "ActorGroup Mailman attempted overlapping cooperative suspension");
            }
            pending.readyResume.set(null);
            pending.resumeDispatchScheduled.set(false);

            Object terminal = awaited.runtimeTerminalStateOrNull();
            if (terminal != null) {
                queuePendingResume(
                        pending,
                        new OresScheduler.Resume(
                                false,
                                OresFuture.runtimeTerminalValue(terminal),
                                OresFuture.runtimeTerminalFailure(terminal)));
                return;
            }

            OresFuture.RuntimeWaiterRegistration<?> registration =
                    awaited.whenCompleteRuntimeCancellable((value, waitFailure) ->
                            queuePendingResume(
                                    pending,
                                    new OresScheduler.Resume(
                                            false,
                                            value,
                                            waitFailure == null
                                                    ? null
                                                    : OresFuture.unwrap(waitFailure))));
            pending.waiter.set(registration);

            if (stopped.get() || suspended.get() != pending) {
                pending.detachWaiter();
            }
        }

        private void queuePendingResume(
                PendingMailmanTask pending,
                OresScheduler.Resume resume) {
            if (stopped.get() || suspended.get() != pending) return;
            if (!pending.readyResume.compareAndSet(null, resume)) {
                failAndDrain(new IllegalStateException(
                        "cooperative Mailman await queued more than one resume"));
                return;
            }

            /*
             * Future completion may happen before the current CONTROL turn has
             * finished unwinding. Never submit a resumable turn while this
             * logical Mailman still owns a physical carrier: with CONTROL
             * parallelism > 1 that could violate the single-Mailman lease.
             * finishControlTurn() retries after leaveExecutionLease().
             */
            schedulePendingResumeIfReady(pending);
        }

        private void schedulePendingResumeIfReady(PendingMailmanTask pending) {
            if (stopped.get() || suspended.get() != pending) return;
            if (pending.readyResume.get() == null) return;
            if (executionLease.get() != null) return;
            if (!pending.resumeDispatchScheduled.compareAndSet(false, true)) return;

            final OresFuture<Void> dispatch;
            try {
                dispatch = Objects.requireNonNull(
                        controlDispatcher.execute(
                                () -> resumePending(pending)),
                        "ActorGroup Mailman CONTROL dispatcher returned null Future");
            } catch (RuntimeException | Error submissionFailure) {
                pending.resumeDispatchScheduled.set(false);
                failAndDrain(submissionFailure);
                return;
            }

            dispatch.whenCompleteRuntime((ignored, dispatchFailure) -> {
                if (dispatchFailure != null) {
                    failAndDrain(OresFuture.unwrap(dispatchFailure));
                }
            });
        }

        private void resumePending(PendingMailmanTask pending) {
            if (stopped.get() || suspended.get() != pending) return;

            enterExecutionLease();
            try {
                pending.detachWaiter();
                if (!suspended.compareAndSet(pending, null)) return;

                OresScheduler.Resume resume = pending.readyResume.getAndSet(null);
                pending.resumeDispatchScheduled.set(false);
                if (resume == null) {
                    pending.release();
                    failure.compareAndSet(
                            null,
                            new IllegalStateException(
                                    "cooperative Mailman resumed without an await result"));
                    stopped.set(true);
                    return;
                }

                try {
                    boolean done = advancePending(pending, resume);
                    if (done) pending.release();
                } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                    pending.release();
                    failure.compareAndSet(null, fatal);
                    stopped.set(true);
                    throw fatal;
                } catch (Throwable mailmanFailure) {
                    pending.release();
                    failure.compareAndSet(null, mailmanFailure);
                    stopped.set(true);
                }
            } finally {
                leaveExecutionLease();
                finishControlTurn();
            }
        }

        private void finishControlTurn() {
            if (stopped.get()) {
                scheduled.set(false);
                cancelSuspended();
                drainOutbox();
                return;
            }
            PendingMailmanTask pending = suspended.get();
            if (pending != null) {
                // The logical Mailman lease remains held, but no physical
                // carrier is retained while its awaited Future is pending.
                // If completion raced the tail of the prior turn, this is the
                // first point at which a new CONTROL dispatch is permitted.
                schedulePendingResumeIfReady(pending);
                return;
            }

            scheduled.set(false);
            if (outbox.size() != 0) {
                try {
                    schedule();
                } catch (RuntimeException | Error rescheduleFailure) {
                    failAndDrain(rescheduleFailure);
                }
            }
        }

        private void cancelSuspended() {
            PendingMailmanTask pending = suspended.getAndSet(null);
            if (pending != null) pending.release();
        }

        private void failAndDrain(Throwable cause) {
            synchronized (admissionLock) {
                failure.compareAndSet(
                        null,
                        cause == null
                                ? new IllegalStateException(
                                        "ActorGroup Mailman CONTROL dispatch failed")
                                : cause);
                stopped.set(true);
                scheduled.set(false);
                cancelSuspended();
                drainOutboxLocked();
            }
        }

        private void drainOutbox() {
            synchronized (admissionLock) {
                drainOutboxLocked();
            }
        }

        private void drainOutboxLocked() {
            outbox.close();
            while (outbox.drainOne(GroupMailmanEnvelope::release)) {
                // Closing the channel preserves buffered envelopes; teardown owns their release.
            }
        }

        private int outboxSize() {
            return outbox.size();
        }

        @Override
        public void close() {
            synchronized (admissionLock) {
                stopped.set(true);
                scheduled.set(false);
                cancelSuspended();
                drainOutboxLocked();
            }
        }
    }

    /**
     * Create a cooperation domain. An actor-created group is structurally owned
     * by that actor and closes when its creator terminates. Host-created groups
     * live until explicitly closed or the ActorRuntime closes.
     */
    public int actorGroupCount() {
        return actorGroups.size();
    }

    /**
     * Resolve a live group by id. Actor callers must already be members; the
     * host/supervisor may inspect any group in its runtime.
     */
    public ActorGroup actorGroup(ActorGroupId id) {
        Objects.requireNonNull(id, "id");
        requireCallerRuntimeAffinity("access an ActorGroup");
        ActorGroup group = actorGroups.get(id);
        if (group == null || group.closed()) {
            throw new IllegalArgumentException("unknown or closed ActorGroup: " + id);
        }
        group.currentMemberOrSystem("access ActorGroup " + id);
        return group;
    }

    /**
     * Create a runtime-owned cooperation group even when invoked from an actor
     * turn. Used by trusted runtime facilities (not guest code) that must
     * outlive whichever actor first discovers or joins the group.
     */
    ActorGroup createRuntimeOwnedActorGroup() {
        requireCallerRuntimeAffinity("create a runtime-owned ActorGroup");
        requireNotActorGroupMailman("create a runtime-owned ActorGroup");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");

        synchronized (runtimeLifecycleLock) {
            if (closed.get() || linkedExitSealed) throw new IllegalStateException("actor runtime is closed");
            if (actorGroups.size() >= dispatcherConfig.maxActors()) {
                throw new IllegalStateException(
                        "ActorGroup runtime limit exceeded: maximum "
                                + dispatcherConfig.maxActors());
            }
            while (true) {
                ActorGroupId id = ActorGroupId.create();
                ActorGroup group = new ActorGroup(id, null, policyCeiling, rootSupervisor);
                if (actorGroups.putIfAbsent(id, group) == null) {
                    if (closed.get()) {
                        group.closeFromRuntime();
                        throw new IllegalStateException("actor runtime closed during group creation");
                    }
                    return group;
                }
            }
        }
    }

    /** Resolve one live runtime-local ActorRef for trusted runtime facades. */
    ActorRef<?> resolveLocalActorRef(ActorId id) {
        Objects.requireNonNull(id, "id");
        ActorCell<?> cell = actors.get(id);
        return cell == null || cell.stopped.get() ? null : cell.ref;
    }

    public ActorGroup createActorGroup() {
        return createActorGroupInternal(rootSupervisor);
    }

    /**
     * Bind an ActorGroup to an explicit registered supervisor at construction.
     * An ordinary actor may still create a group through the root-supervised
     * overload; it may not impersonate or choose a host supervisor.
     */
    public ActorGroup createActorGroup(ActorSupervisor supervisor) {
        requireSupervisorContext("assign an ActorGroup supervisor");
        Objects.requireNonNull(supervisor, "supervisor");
        if (supervisors.get(supervisor.id()) != supervisor)
            throw new IllegalArgumentException("ActorSupervisor belongs to another ActorRuntime");
        return createActorGroupInternal(supervisor);
    }

    private ActorGroup createActorGroupInternal(ActorSupervisor supervisor) {
        requireCallerRuntimeAffinity("create an ActorGroup");
        requireNotActorGroupMailman("create an ActorGroup");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");

        ActorId creator = currentActorId().orElse(null);
        IsolatePolicy creatorPolicy =
                currentActorPolicy() == null ? policyCeiling : currentActorPolicy();
        if (creator != null && !actors.containsKey(creator)) {
            throw new IllegalStateException("current actor is no longer registered");
        }

        synchronized (runtimeLifecycleLock) {
            if (closed.get() || linkedExitSealed) throw new IllegalStateException("actor runtime admission sealed");
            if (actorGroups.size() >= dispatcherConfig.maxActors()) {
                throw new IllegalStateException(
                        "ActorGroup runtime limit exceeded: maximum "
                                + dispatcherConfig.maxActors());
            }
            if (creator != null) {
                long ownedGroups = actorGroups.values().stream()
                        .filter(group -> creator.equals(group.creator))
                        .filter(group -> !group.closed())
                        .count();
                int ownerLimit = Math.max(
                        1,
                        Math.min(
                                MAX_ACTOR_GROUPS_PER_ACTOR,
                                creatorPolicy.maxMailboxMessages()));
                if (ownedGroups >= ownerLimit) {
                    throw new IllegalStateException(
                            "actor-owned ActorGroup limit exceeded for "
                                    + creator + ": maximum " + ownerLimit);
                }
            }
            synchronized (groupMembershipLock) {
                ActorCell<?> creatorCell = creator == null ? null : actors.get(creator);
                if (creator != null && (creatorCell == null || creatorCell.stopped.get())) {
                    throw new IllegalStateException("group creator is no longer alive");
                }
                Set<ActorGroupId> joined = creator == null
                        ? null : groupMemberships.computeIfAbsent(
                                creator, ignored -> new java.util.HashSet<>());
                int limit = creatorCell == null ? 0 : Math.max(1, Math.min(
                        MAX_ACTOR_GROUP_MEMBERSHIPS_PER_ACTOR,
                        creatorCell.policy.maxMailboxMessages()));
                if (joined != null && joined.size() >= limit) {
                    throw new IllegalStateException(
                            "actor ActorGroup membership limit exceeded: maximum " + limit);
                }
                while (true) {
                    ActorGroupId id = ActorGroupId.create();
                    ActorGroup group = new ActorGroup(id, creator, creatorPolicy, supervisor);
                    if (actorGroups.putIfAbsent(id, group) == null) {
                        if (joined != null) {
                            joined.add(id);
                            createdGroupsByActor.computeIfAbsent(
                                    creator, ignored -> new java.util.HashSet<>()).add(id);
                        }
                        // Never acquire ActorCell.lifecycleLock here. Recheck
                        // the stop flag after group publication instead. If
                        // retirement beat group creation's registration, the
                        // group is closed before it can escape to the caller.
                        if (creatorCell != null && creatorCell.stopped.get()) {
                            group.closeFromRuntime();
                            throw new IllegalStateException("group creator stopped during creation");
                        }
                        return group;
                    }
                }
            }
        }
    }

    private <M> void sendFromActorGroupMailman(
            ActorGroup group,
            ActorRef<M> target,
            M message) {
        ActorGroupMailmanExecution mailman = CURRENT_ACTOR_GROUP_MAILMAN.get();
        if (mailman == null
                || mailman.runtime() != this
                || !mailman.groupId().equals(group.id)) {
            throw new SecurityException(
                    "ActorGroupContext.send requires the owning Mailman execution context");
        }

        boolean priorPermit =
                Boolean.TRUE.equals(ACTOR_GROUP_MAILMAN_CONTEXT_SEND.get());
        ACTOR_GROUP_MAILMAN_CONTEXT_SEND.set(Boolean.TRUE);
        try {
            send(target, message);
        } finally {
            if (priorPermit) {
                ACTOR_GROUP_MAILMAN_CONTEXT_SEND.set(Boolean.TRUE);
            } else {
                ACTOR_GROUP_MAILMAN_CONTEXT_SEND.remove();
            }
        }
    }

    private void requireCallerRuntimeAffinity(String operation) {
        requireNoForceCancellationHookReentry(operation);
        ActorRuntime caller = currentActorRuntime();
        if (caller != null && caller != this) {
            throw new SecurityException(
                    "actor cannot " + operation + " through another ActorRuntime");
        }
        ActorGroupMailmanExecution mailman = CURRENT_ACTOR_GROUP_MAILMAN.get();
        if (mailman != null) {
            if (mailman.runtime() != this) {
                throw new SecurityException(
                        "ActorGroup Mailman cannot " + operation + " through another ActorRuntime");
            }
            if (!Boolean.TRUE.equals(ACTOR_GROUP_MAILMAN_CONTEXT_SEND.get())) {
                throw new SecurityException(
                        "ActorGroup Mailman cannot " + operation
                                + " through ambient ActorRuntime authority; use ActorGroupContext");
            }
        }
    }

    private void requireNotActorGroupMailman(String operation) {
        ActorGroupMailmanExecution mailman = CURRENT_ACTOR_GROUP_MAILMAN.get();
        if (mailman != null) {
            throw new SecurityException(
                    "ActorGroup Mailman cannot " + operation
                            + "; CONTROL carrier identity does not confer host/supervisor authority");
        }
    }

    private void requireSupervisorContext(String operation) {
        requireNoForceCancellationHookReentry(operation);
        requireNotActorGroupMailman(operation);
        if (inActorExecution()) {
            throw new SecurityException(
                    "actor code cannot " + operation + "; this operation belongs to the host/supervisor");
        }
    }

    /** Host-only admission boundary for a registered supervisor storage gate. */
    void requireStorageEpochHostContext(ActorSupervisor owner) {
        requireSupervisorContext("issue a durable supervisor generation");
        requireCallerRuntimeAffinity("issue a durable supervisor generation");
        requireBlockingHostContext("issue a durable supervisor generation");
        if (closed.get() || owner == null || supervisors.get(owner.id()) != owner)
            throw new IllegalStateException("stale or foreign supervisor runtime");
    }

    boolean storageEpochRuntimeClosed() { return closed.get(); }

    private void requireRawFailureHostAccess(String operation) {
        requireSupervisorContext(operation);
        if (OresScheduler.current() != null) {
            throw new SecurityException(
                    "scheduler/source tasks cannot " + operation
                            + "; use immutable actor failure metadata");
        }
    }

    // Package-scoped host authority check for the dedicated supervisor tree
    // coordinator. ActorGroup creator privileges are not supervisor authority.
    void requireSupervisorShutdownAuthority(String operation) {
        requireSupervisorContext(operation);
    }

    /**
     * Sealed pipeline routing admission requires a currently executing user
     * DATA receive, not merely an actor identity from on_start, cleanup,
     * timer or a deferred callback. Compiler lowering must use this same
     * scheduler-owned active-mail fence.
     */
    void requireCurrentPipelineReceiveTurn() {
        requireCallerRuntimeAffinity("route a pipeline message");
        ActorCell<?> cell = currentActor.get();
        if (cell == null) {
            throw new SecurityException(
                    "pipeline routing requires the current actor receive turn");
        }
        synchronized (cell.lifecycleLock) {
            // STOP clears the active mail, so it is reported first.
            if (cell.stopped.get() || cell.finalized || cell.endRequested
                    || cell.forceKillFenced || closed.get()) {
                throw new IllegalStateException(
                        "pipeline routing is fenced by actor termination");
            }
            if (cell.activeMail == null) {
                throw new SecurityException(
                        "pipeline routing requires an admitted DATA receive");
            }
        }
    }

    ActorPipelineRouteSession.MailFrame currentPipelineRouteFrame() {
        requireCurrentPipelineReceiveTurn();
        if (currentActorKind() != ActorKind.SHARED) {
            throw new SecurityException(
                    "correlated host actor routing requires a SHARED actor receive");
        }
        ActorCell<?> cell = currentActor.get();
        synchronized (cell.lifecycleLock) {
            var frame = cell.activeMail == null || cell.pipelineFrames == null ? null
                    : cell.pipelineFrames.get(cell.activeMail.sequence());
            if (frame == null) {
                throw new SecurityException(
                        "current DATA receive has no authenticated pipeline route frame");
            }
            return frame;
        }
    }

    /**
     * A narrow host-only grant used to register the immutable graph-to-actor
     * bindings. Never expose an equivalent guest or ActorGroup capability.
     * It also denies force-cancellation hook reentry and closed runtimes.
     */
    void requirePipelineRegistrationHostAuthority() {
        requireSupervisorContext("register actor pipeline routing");
        if (OresScheduler.current() != null) {
            throw new SecurityException(
                    "actor pipeline registration cannot occur on scheduler continuations");
        }
        if (closed.get()) {
            throw new IllegalStateException("actor runtime is closed");
        }
    }

    /** Correlated host frames must never enter a PRIVATE/UNTRUSTED isolate.
     * Reject that binding before the supervisor publishes a graph. */
    void requireSharedPipelineBinding(ActorRef<?> ref) {
        requirePipelineRegistrationHostAuthority();
        Objects.requireNonNull(ref, "pipeline actor");
        if (!ref.ownedBy(this))
            throw new ActorInvalidReferenceException(
                    "pipeline actor belongs to a different runtime");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.kind != ActorKind.SHARED || cell.stopped.get()
                || cell.finalized)
            throw new IllegalArgumentException(
                    "correlated host routing requires a live SHARED actor binding");
    }
    private void requireBlockingHostContext(String operation) {
        if (inActorExecution()
                || inActorGroupMailmanExecution()
                || OresScheduler.current() != null) {
            throw new SecurityException(
                    operation
                            + " is a host/embedder blocking operation; actor, Mailman CONTROL, "
                            + "and scheduler turns must use nonblocking cancellation plus "
                            + "Future/Awaitable suspension");
        }
    }

    // Only the reserved final turn may access a fenced owned slot.
    // Ordinary turns, forced retirement and revoked callbacks stay fenced.
    boolean ownsGracefulTeardown(SealedOwnedState state) {
        ActorOwnedGuestState owner = gracefulTeardownState();
        return owner != null && owner.sealedOwnedState() == state;
    }

    /** The same rule for numbers, text and bools. */
    boolean ownsGracefulTeardown(SealedActorStateRegion region) {
        ActorOwnedGuestState owner = gracefulTeardownState();
        return owner != null && sealedRegion(owner) == region;
    }

    private ActorOwnedGuestState gracefulTeardownState() {
        ActorCell<?> cell = currentActor.get();
        if (cell == null || currentActorRuntime() != this) return null;
        synchronized (cell.lifecycleLock) {
            return cell.gracefulTeardownActive && !cell.gracefulTeardownRevoked
                    && !cell.forceKillFenced && !cell.finalized ? cell.codeActorState : null;
        }
    }

    private void requireActorLifecycleAuthority(
            ActorRef<?> target,
            String operation) {
        ActorCell<?> caller = currentActor.get();
        if (caller == null) return;

        ActorCell<?> targetCell = actors.get(target.id());
        if (targetCell == null) return;
        if (caller == targetCell) return;

        for (ActorCell<?> ancestor = targetCell.parent;
                ancestor != null;
                ancestor = ancestor.parent) {
            if (ancestor == caller) return;
        }

        throw new SecurityException(
                "actor " + caller.ref.id() + " cannot " + operation
                        + " unrelated actor " + target.id()
                        + "; actor lifecycle authority is limited to self and structured descendants");
    }

    public <M> ActorHandle<M> spawnChild(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(behaviorFactory, "behaviorFactory");

        ActorCell<?> parent = currentActor.get();
        if (parent == null) {
            throw new IllegalStateException(
                    "spawnChild requires an executing parent actor");
        }

        parent.policy.require(
                IsolatePolicy.Capability.ACTOR_SPAWN,
                "child actor spawn");

        ActorRef<M> ref = spawnInternal(
                kind,
                policy,
                behaviorFactory,
                false);
        return new ActorHandle<>(ref, parent.ref.id());
    }

    ActorHandle<Object> spawnDirectorSourceChild(ActorKind kind, IsolatePolicy policy,
                                                SupervisorStrategy.SourceSlot slot, String actorType,
                                                Map<String, Long> startup) {
        ActorCell<?> parent = currentActor.get();
        if (parent == null) throw new IllegalStateException("Director source child requires a parent turn");
        ActorRef<Object> ref = spawnCodeActor(kind, policy, slot.installed(), actorType, slot, startup);
        slot.bind(ref.generation());
        return new ActorHandle<>(ref, parent.ref.id());
    }

    public <M> ActorHandle<M> spawnChildPrivate(
            BehaviorFactory<M> behaviorFactory) {
        return spawnChild(
                ActorKind.PRIVATE,
                defaultSpawnPolicy(),
                behaviorFactory);
    }

    public <M> ActorHandle<M> spawnChildShared(
            BehaviorFactory<M> behaviorFactory) {
        return spawnChild(
                ActorKind.SHARED,
                defaultSpawnPolicy(),
                behaviorFactory);
    }

    public <M> ActorHandle<M> spawnChildUntrusted(
            BehaviorFactory<M> behaviorFactory) {
        return spawnChild(
                ActorKind.UNTRUSTED,
                IsolatePolicy.untrustedActor(),
                behaviorFactory);
    }

    private IsolatePolicy defaultSpawnPolicy() {
        IsolatePolicy caller = currentActorPolicy();
        return caller == null ? policyCeiling : caller;
    }

    private void requireWithinCallerPolicy(IsolatePolicy child) {
        IsolatePolicy caller = currentActorPolicy();
        if (caller == null) return;

        if (!caller.capabilities().containsAll(child.capabilities())) {
            java.util.Set<IsolatePolicy.Capability> excess = child.capabilities().isEmpty()
                    ? java.util.EnumSet.noneOf(IsolatePolicy.Capability.class)
                    : java.util.EnumSet.copyOf(child.capabilities());
            excess.removeAll(caller.capabilities());
            throw new SecurityException("child actor policy exceeds caller actor capabilities: " + excess);
        }
        if (child.maxHeapBytes() > caller.maxHeapBytes()) {
            throw new SecurityException("child actor maxHeapBytes exceeds caller actor policy");
        }
        if (child.maxMailboxMessages() > caller.maxMailboxMessages()) {
            throw new SecurityException("child actor mailbox limit exceeds caller actor policy");
        }
        if (child.maxWallTime().compareTo(caller.maxWallTime()) > 0) {
            throw new SecurityException("child actor wall-time limit exceeds caller actor policy");
        }
        if (caller.adversarial() && !child.adversarial()) {
            throw new SecurityException("child actor cannot weaken an adversarial caller policy");
        }
    }

    /** Backward-compatible default: an unqualified runtime actor is private. */
    public <M> ActorRef<M> spawn(Supplier<? extends Behavior<M>> behaviorFactory) {
        return spawnPrivate(defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawn(
            IsolatePolicy policy,
            Supplier<? extends Behavior<M>> behaviorFactory) {
        return spawnPrivate(policy, behaviorFactory);
    }

    public <M> ActorRef<M> spawnPrivate(Supplier<? extends Behavior<M>> behaviorFactory) {
        return spawnPrivate(policyCeiling, behaviorFactory);
    }

    /**
     * Trusted-host compatibility path. Compiler-generated actors should prefer
     * the context-aware BehaviorFactory overload.
     */
    public <M> ActorRef<M> spawnPrivate(
            IsolatePolicy policy,
            Supplier<? extends Behavior<M>> behaviorFactory) {
        requireSupervisorContext("use trusted Supplier private actor construction");
        Objects.requireNonNull(behaviorFactory);
        requireTrustedSupplierPolicy(policy);
        return spawnInternal(ActorKind.PRIVATE, policy, context -> behaviorFactory.get(), true);
    }

    /**
     * Isolation-safe private actor construction. The factory itself must be
     * stateless/capture-free; mutable actor state must be created after the
     * actor context is installed and stored in actor-owned memory.
     */
    public <M> ActorRef<M> spawnPrivate(BehaviorFactory<M> behaviorFactory) {
        return spawn(ActorKind.PRIVATE, defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawnPrivate(
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        return spawn(ActorKind.PRIVATE, policy, behaviorFactory);
    }

    /**
     * Explicit host-only escape hatch for tests/embedding code that needs a
     * context-aware factory with captured Java objects. Never used by Oreslang
     * compiler lowering and forbidden for adversarial policies.
     */
    public <M> ActorRef<M> spawnPrivateTrusted(BehaviorFactory<M> behaviorFactory) {
        return spawnPrivateTrusted(defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawnPrivateTrusted(
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        requireSupervisorContext("use trusted captured private actor construction");
        Objects.requireNonNull(behaviorFactory);
        requireTrustedSupplierPolicy(policy);
        return spawnInternal(ActorKind.PRIVATE, policy, behaviorFactory, true);
    }

    public <M> ActorRef<M> spawnShared(Supplier<? extends Behavior<M>> behaviorFactory) {
        return spawnShared(defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawnShared(
            IsolatePolicy policy,
            Supplier<? extends Behavior<M>> behaviorFactory) {
        requireSupervisorContext("use trusted Supplier shared actor construction");
        Objects.requireNonNull(behaviorFactory);
        requireTrustedSupplierPolicy(policy);
        return spawnInternal(ActorKind.SHARED, policy, context -> behaviorFactory.get(), true);
    }

    /**
     * Explicit hostile-code entrypoint. The runtime pins this actor to the
     * fixed adversarial baseline and never grants ambient capabilities.
     */
    public <M> ActorRef<M> spawnUntrusted(
            BehaviorFactory<M> behaviorFactory) {
        return spawn(
                ActorKind.UNTRUSTED,
                IsolatePolicy.untrustedActor(),
                behaviorFactory);
    }

    public <M> ActorRef<M> spawnUntrusted(
            IsolatePolicy requestedLimits,
            BehaviorFactory<M> behaviorFactory) {
        return spawn(
                ActorKind.UNTRUSTED,
                requestedLimits,
                behaviorFactory);
    }

    public <M> ActorRef<M> spawnShared(BehaviorFactory<M> behaviorFactory) {
        return spawn(ActorKind.SHARED, defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawnShared(
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        return spawn(ActorKind.SHARED, policy, behaviorFactory);
    }

    /**
     * Explicit host-only escape hatch for context-aware shared actor factories
     * that intentionally capture host objects. Compiler lowering must never use
     * this path. Adversarial policies reject it.
     */
    public <M> ActorRef<M> spawnSharedTrusted(BehaviorFactory<M> behaviorFactory) {
        return spawnSharedTrusted(defaultSpawnPolicy(), behaviorFactory);
    }

    public <M> ActorRef<M> spawnSharedTrusted(
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        requireSupervisorContext("use trusted captured shared actor construction");
        Objects.requireNonNull(behaviorFactory);
        requireTrustedSupplierPolicy(policy);
        return spawnInternal(ActorKind.SHARED, policy, behaviorFactory, true);
    }

    /** Compatibility path for trusted host callers. */
    public <M> ActorRef<M> spawn(
            ActorKind kind,
            IsolatePolicy policy,
            Supplier<? extends Behavior<M>> behaviorFactory) {
        requireSupervisorContext("use trusted Supplier actor construction");
        Objects.requireNonNull(behaviorFactory);
        requireTrustedSupplierPolicy(policy);
        return spawnInternal(kind, policy, context -> behaviorFactory.get(), true);
    }

    static void requireStatelessActorFactory(Object factory) {
        for (Class<?> type = factory.getClass();
             type != null && type != Object.class;
             type = type.getSuperclass()) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                boolean isStatic = java.lang.reflect.Modifier.isStatic(modifiers);
                boolean isFinal = java.lang.reflect.Modifier.isFinal(modifiers);

                if (!isStatic) {
                    throw new SecurityException(
                            "actor BehaviorFactory must be stateless; captured host state must enter through explicit actor messages/capabilities");
                }
                if (!isFinal) {
                    throw new SecurityException(
                            "actor BehaviorFactory declares mutable static JVM state '"
                                    + field.getName() + "'; actor construction cannot share static state");
                }
                if (!field.trySetAccessible()) {
                    throw new SecurityException(
                            "actor BehaviorFactory contains inaccessible static state: " + field.getName());
                }
                final Object value;
                try {
                    value = field.get(null);
                } catch (IllegalAccessException impossible) {
                    throw new SecurityException(
                            "cannot inspect actor BehaviorFactory static state: " + field.getName(),
                            impossible);
                }
                if (!isPrivateStaticConstant(value)) {
                    throw new SecurityException(
                            "actor BehaviorFactory declares shared static object '"
                                    + field.getName()
                                    + "'; only immutable scalar constants are allowed");
                }
            }
        }
    }

    private void validatePrivateBehaviorState(ActorId owner, Behavior<?> behavior) {
        for (Class<?> type = behavior.getClass();
             type != null && type != Object.class;
             type = type.getSuperclass()) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                boolean isStatic = java.lang.reflect.Modifier.isStatic(modifiers);
                boolean isFinal = java.lang.reflect.Modifier.isFinal(modifiers);

                if (isStatic) {
                    if (!isFinal) {
                        throw new SecurityException(
                                "private actor behavior class declares mutable static JVM state '"
                                        + field.getName() + "'; private actors cannot share static state");
                    }
                    if (!field.trySetAccessible()) {
                        throw new SecurityException(
                                "private actor behavior contains inaccessible static state: " + field.getName());
                    }
                    final Object staticValue;
                    try {
                        staticValue = field.get(null);
                    } catch (IllegalAccessException impossible) {
                        throw new SecurityException(
                                "cannot inspect private actor static state: " + field.getName(),
                                impossible);
                    }
                    if (!isPrivateStaticConstant(staticValue)) {
                        throw new SecurityException(
                                "private actor behavior class declares shared static object '"
                                        + field.getName()
                                        + "'; only immutable scalar constants are allowed");
                    }
                    continue;
                }

                if (!isFinal) {
                    throw new SecurityException(
                            "private actor behavior field '" + field.getName()
                                    + "' is mutable JVM state; persistent mutable state must use context.privateMemory()");
                }
                if (!field.trySetAccessible()) {
                    throw new SecurityException(
                            "private actor behavior contains inaccessible captured state: " + field.getName());
                }
                final Object value;
                try {
                    value = field.get(behavior);
                } catch (IllegalAccessException impossible) {
                    throw new SecurityException(
                            "cannot inspect private actor behavior capture: " + field.getName(),
                            impossible);
                }
                validatePrivateBehaviorCapture(owner, field.getName(), value);
            }
        }
    }

    private static boolean isPrivateStaticConstant(Object value) {
        return value == null
                || isScalar(value)
                || value instanceof Class<?>;
    }

    private void validatePrivateBehaviorCapture(ActorId owner, String fieldName, Object value) {
        if (value == null || isScalar(value) || value instanceof Class<?>) return;

        if (value instanceof ActorShardBacking shard) {
            if (!shard.ownedBy(this, owner) || !shard.isPrivateBacked()) {
                throw new SecurityException(
                        "private actor behavior cannot capture a foreign or shared shard in " + fieldName);
            }
            return;
        }
        if (value instanceof PrivateMemoryBlock block) {
            if (!block.owner().equals(owner)) {
                throw new SecurityException(
                        "private actor behavior captured another actor's memory block in " + fieldName);
            }
            return;
        }
        if (value instanceof ActorMemorySlice slice) {
            if (!slice.owner().equals(owner)) {
                throw new SecurityException(
                        "private actor behavior captured another actor's memory slice in " + fieldName);
            }
            return;
        }
        if (value instanceof MemoryReservation reservation) {
            if (!reservation.owner().equals(owner)) {
                throw new SecurityException(
                        "private actor behavior captured another actor's memory reservation in " + fieldName);
            }
            return;
        }
        if (value instanceof ActorRef<?> ref) {
            if (!ref.ownedBy(this)) {
                throw new SecurityException(
                        "private actor behavior captured an ActorRef from another runtime in " + fieldName);
            }
            return;
        }
        if (value instanceof ActorContext<?> actorContext) {
            if (!actorContext.self().id().equals(owner) || actorContext.runtime() != this) {
                throw new SecurityException(
                        "private actor behavior captured a foreign actor context in " + fieldName);
            }
            return;
        }

        throw new SecurityException(
                "private actor behavior captured mutable/non-private JVM state in "
                        + fieldName + " (" + value.getClass().getName()
                        + "); allocate persistent state through context.privateMemory()");
    }

    private void requireTrustedSupplierPolicy(IsolatePolicy policy) {
        Objects.requireNonNull(policy);
        if (policy.adversarial()) {
            throw new SecurityException(
                    "adversarial actors require the context-aware BehaviorFactory path; "
                            + "Supplier factories can capture host/shared mutable references");
        }
    }

    /**
     * Creates the actor identity and private memory slice immediately. Behavior
     * initialization later runs on that actor's dispatcher with the actor
     * context already installed.
     */
    public <M> ActorRef<M> spawn(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory) {
        return spawnInternal(kind, policy, behaviorFactory, false);
    }

    /**
     * Spawn an actor with exactly one immutable process-local code image
     * whitelisted into its ActorContext. The factory remains subject to the
     * ordinary capture-free admission rules; code is supplied out-of-band
     * through the actor cell rather than captured in the factory.
     */
    public <M> ActorRef<M> spawnWithCodeImage(
            ActorKind kind,
            SharedCodeImageStore.CodeImage codeImage,
            BehaviorFactory<M> behaviorFactory) {
        return spawnWithCodeImage(
                kind,
                defaultSpawnPolicy(),
                codeImage,
                behaviorFactory);
    }

    public <M> ActorRef<M> spawnWithCodeImage(
            ActorKind kind,
            IsolatePolicy policy,
            SharedCodeImageStore.CodeImage codeImage,
            BehaviorFactory<M> behaviorFactory) {
        Objects.requireNonNull(codeImage, "codeImage");
        return spawnInternal(kind, policy, behaviorFactory, false, codeImage);
    }

    /**
     * Compiler-only source actor entry point. Unlike the trusted host factory
     * escape hatches, this does not capture arbitrary JVM state: the shared
     * executor is identity-bound to its CodeImage and the actor's mutable guest
     * state is created later on the actor dispatcher.
     */
    public ActorRef<Object> spawnCodeActor(
            ActorKind kind,
            ActorCodeExecutor executor,
            String actorTypeName) {
        return spawnCodeActor(
                kind,
                defaultSpawnPolicy(),
                executor,
                actorTypeName);
    }

    /** Compiler-only positional startup. Capture immutable Copy values in a
     * bounded, charged packet before registering a new actor incarnation. */
    public ActorRef<Object> spawnCodeActor(ActorKind kind, ActorCodeExecutor executor,
            String actorTypeName, List<Object> arguments) {
        StartupArguments packet = captureStartupArguments(arguments);
        return spawnCodeActor(kind, defaultSpawnPolicy(), executor, actorTypeName, null, false, false, packet);
    }

    // A single runtime-minted identity under root. No separate dispatcher.
    private ActorGroup sourceWorkers;
    private int sourceWorkersLimit;
    // This non-actor supervisor retains terminal receipts independently
    // of the actor registry. No dispatcher or mailbox thread is needed.
    private volatile ActorSupervisorControlLane workersControl;
    private boolean automaticWorkersControl;
    private final Object workersTurnLock = new Object();
    private OresFuture<Void> workersTurn;
    private volatile boolean unhandledWorkerFailure;

    /** The VM selects a STOP-only policy before publishing the runtime.
     * Standalone embedders instead supply their own host observer. */
    void enableWorkersControl() {
        synchronized (runtimeLifecycleLock) {
            if (workersControl != null || closed.get())
                throw new IllegalStateException("workers authority already fixed");
            automaticWorkersControl = true;
        }
    }

    boolean workerFailed() { return unhandledWorkerFailure; }

    // Every caller is a publisher or the host drain. Never run the policy
    // inline on a publishing actor, and retain the receipt on failed dispatch.
    private OresFuture<Void> scheduleWorkersControl() {
        final OresFuture<Void> barrier;
        synchronized (workersTurnLock) {
            if (workersTurn != null) return workersTurn;
            if (!workersControl.hasPending()) return null;
            workersTurn = barrier = new OresFuture<>();
        }
        try {
            controlDispatcher.execute(() -> {
                for (int i = 0; i < 64; i++) {
                    var delivery = workersControl.pollStrictMapped(d -> d).orElse(null);
                    if (delivery == null) break;
                    ActorFailureNotice notice = delivery.notice();
                    if (notice.failureKind() != ActorFailureKind.CANCELLED)
                        unhandledWorkerFailure = true;
                    workersControl.ack(delivery);
                    rootSupervisionControl.retireGracefully(notice.actor(), notice.generation());
                }
            }).whenCompleteRuntime((ignored, failure) -> {
                if (failure != null) {
                    barrier.failFromRuntime(OresFuture.unwrap(failure));
                    return;
                }
                synchronized (workersTurnLock) { workersTurn = null; }
                barrier.completeFromRuntime(null);
                if (workersControl.hasPending()) scheduleWorkersControl();
            });
        } catch (RuntimeException rejected) {
            barrier.failFromRuntime(rejected);
        }
        return barrier;
    }

    /** STOP-only observation. The host runs outside the ledger lock. A
     * failed observer leaves the exact notice queued for another attempt. */
    public boolean handleWorkersFailure(java.util.function.Consumer<ActorFailureNotice> observer) {
        requireRawFailureHostAccess("observe workers CONTROL");
        if (automaticWorkersControl)
            throw new IllegalStateException("workers CONTROL is VM-owned");
        Objects.requireNonNull(observer, "observer");
        var lane = workersControl;
        if (lane == null) return false;
        var delivery = lane.pollStrictMapped(d -> d).orElse(null);
        if (delivery == null) return false;
        var notice = delivery.notice();
        try {
            observer.accept(notice);
        } catch (RuntimeException | Error failure) {
            lane.retry(delivery);
            throw failure;
        }
        lane.ack(delivery);
        rootSupervisionControl.retireGracefully(notice.actor(), notice.generation());
        return true;
    }

    public Optional<ActorControlStats> workersSupervisionStats() {
        requireRawFailureHostAccess("inspect workers CONTROL");
        var lane = workersControl;
        return lane == null ? Optional.empty() : Optional.of(controlStats(lane.snapshot(), 0L));
    }

    /** Called with runtimeLifecycleLock held. */
    private ActorGroup sourceWorkers() {
        if (sourceWorkers != null) return sourceWorkers;
        int limit = ActorStartupProfile.workerLimit(
                System.getenv("ATTO_WORKERS_MAX_CHILDREN"), dispatcherConfig.maxActors());
        ActorSupervisor supervisor = createSupervisor();
        try {
            ActorGroup group = createActorGroup(supervisor);
            sourceWorkersLimit = Math.min(limit, group.memberLimit);
            workersControl = new ActorSupervisorControlLane(sourceWorkersLimit);
            sourceWorkers = group;
            return group;
        } catch (RuntimeException | Error failure) {
            supervisors.remove(supervisor.id(), supervisor);
            throw failure;
        }
    }

    /** Only accept an explicit selection in this runtime's root context.
     * A resource option may narrow, never expand, host policy. */
    public ActorRef<Object> spawnWorkersCodeActor(ActorKind kind, ActorCodeExecutor executor,
            String actorTypeName, List<Object> arguments, Integer mailboxCapacity) {
        return spawnWorkersCodeActor(kind, executor, actorTypeName, arguments, Map.of(), mailboxCapacity);
    }

    /**
     * An actor starts with positional arguments or named fields, never both.
     * It restarts after a failure, as every actor that a program spawns.
     */
    public ActorRef<Object> spawnWorkersCodeActor(ActorKind kind, ActorCodeExecutor executor,
            String actorTypeName, List<Object> arguments, Map<String, Long> named, Integer mailboxCapacity) {
        if (!arguments.isEmpty() && !named.isEmpty())
            throw new IllegalArgumentException("E_INIT_SCHEMA: positional and named startup data");
        requireSupervisorContext("spawn under workers");
        requireCallerRuntimeAffinity("spawn under workers");
        IsolatePolicy policy = defaultSpawnPolicy();
        if (mailboxCapacity != null) {
            if (mailboxCapacity < 1 || mailboxCapacity > policy.maxMailboxMessages()
                    || kind == ActorKind.UNTRUSTED && mailboxCapacity > IsolatePolicy.untrustedActor().maxMailboxMessages())
                throw new IllegalArgumentException("E_SPAWN_QUOTA: invalid mailbox capacity");
            policy = new IsolatePolicy(policy.capabilities(), policy.maxHeapBytes(), mailboxCapacity,
                    policy.maxWallTime(), policy.adversarial());
        }
        StartupArguments packet = captureStartupArguments(arguments);
        return started(spawnCodeActor(kind, policy, executor, actorTypeName, null, false, false,
                new StartupArguments(packet.values(), packet.bytes(), true, startupSnapshot(kind, named), true)));
    }

    /**
     * {@code spawn} in a program. Such an actor restarts after a failure, from
     * its last committed state (atto-spec chapter 18). An actor that a host
     * starts directly still ends, and its supervisor decides.
     */
    public ActorRef<Object> spawnProgramActor(ActorKind kind, ActorCodeExecutor executor,
            String actorTypeName, List<Object> arguments, Map<String, Long> named) {
        if (!arguments.isEmpty() && !named.isEmpty())
            throw new IllegalArgumentException("E_INIT_SCHEMA: positional and named startup data");
        StartupArguments packet = captureStartupArguments(arguments);
        return started(spawnCodeActor(kind, defaultSpawnPolicy(), executor, actorTypeName, null, false, false,
                new StartupArguments(packet.values(), packet.bytes(), false, startupSnapshot(kind, named), true)));
    }

    /** An actor of a program runs its on_start also when nothing is sent to it or waits for it. */
    private ActorRef<Object> started(ActorRef<Object> ref) {
        ref.ready();
        return ref;
    }

    /** {@code bytes} charges the positional values; the cell charges the named fields itself. */
    private record StartupArguments(List<Object> values, long bytes, boolean workers, Map<String, Long> named,
            boolean program) {
        private static final StartupArguments EMPTY = new StartupArguments(List.of(), 0, false, Map.of(), false);
        private static StartupArguments named(Map<String, Long> named) {
            return named.isEmpty() ? EMPTY : new StartupArguments(List.of(), 0, false, named, false);
        }
    }

    private StartupArguments captureStartupArguments(List<Object> arguments) {
        Objects.requireNonNull(arguments, "startup arguments");
        if (arguments.isEmpty()) return StartupArguments.EMPTY;
        if (arguments.size() > 64) throw new IllegalArgumentException("actor startup argument count exceeds 64");
        List<Object> values = List.copyOf(arguments);
        long bytes = 32L + 8L * values.size();
        for (Object value : values) {
            if (value instanceof String text) {
                if (text.length() > 65536) throw new IllegalArgumentException("actor startup String exceeds bound");
                bytes = Math.addExact(bytes, 32L + 2L * text.length());
            } else if (value instanceof ActorRuntime.ActorRef<?> ref) {
                if (!ref.ownedBy(this)) throw new SecurityException("foreign runtime ActorRef startup argument");
                bytes = Math.addExact(bytes, 32L);
            } else if (value instanceof Long || value instanceof Boolean) {
                bytes = Math.addExact(bytes, 16L);
            } else if (value instanceof NominalEnumValue nominal && nominal.isPlainData()) {
                for (ActorRuntime.ActorRef<?> ref : nominal.actorRefs())
                    if (!ref.ownedBy(this)) throw new SecurityException("foreign runtime ActorRef startup argument");
                // A saturated size must fail the bound below, not overflow.
                bytes = Math.addExact(bytes, Math.min(nominal.transportLogicalBytes(), Integer.MAX_VALUE));
            } else {
                throw new IllegalArgumentException(
                        "actor startup argument must be an immutable scalar, a local ActorRef or an enum of plain data");
            }
        }
        if (bytes > 1024L * 1024L) throw new IllegalArgumentException("actor startup packet exceeds byte bound");
        return new StartupArguments(values, bytes, false, Map.of(), false);
    }

    public ActorRef<Object> spawnCodeActor(
            ActorKind kind,
            IsolatePolicy policy,
            ActorCodeExecutor executor,
            String actorTypeName) {
        return spawnCodeActor(kind, policy, executor, actorTypeName, null, Map.of());
    }

    public ActorRef<Object> spawnInitializedActor(
            ActorKind kind, ActorCodeExecutor executor, String actorTypeName, Map<String, Long> startup) {
        return spawnCodeActor(kind, defaultSpawnPolicy(), executor, actorTypeName, null,
                startupSnapshot(kind, startup));
    }

    static Map<String, Long> startupSnapshot(ActorKind kind, Map<String, Long> startup) {
        if (startup.isEmpty()) return Map.of();
        if (kind == ActorKind.UNTRUSTED || startup.size() > 256)
            throw new IllegalArgumentException("unsupported actor startup profile");
        var snapshot = Map.copyOf(startup);
        // Force runtime casts even if a host supplied an erased map.
        snapshot.forEach((key, value) -> Objects.requireNonNull(value));
        return snapshot;
    }

    private ActorRef<Object> spawnCodeActor(
            ActorKind kind,
            IsolatePolicy policy,
            ActorCodeExecutor executor,
            String actorTypeName,
            SupervisorStrategy.SourceSlot directorSourceSlot, Map<String, Long> startup) {
        return spawnCodeActor(kind, policy, executor, actorTypeName, directorSourceSlot, false, false, StartupArguments.named(startup));
    }

    ActorRef<Object> spawnHttpCodeActor(ActorKind kind, ActorCodeExecutor executor, String actorTypeName) {
        return spawnCodeActor(kind, defaultSpawnPolicy(), executor, actorTypeName, null, true, true, StartupArguments.EMPTY);
    }

    /** Keyed actors come and go with their keys, so isolated ones share the private pool. */
    ActorRef<Object> spawnKeyedCodeActor(ActorKind kind, IsolatePolicy policy, ActorCodeExecutor executor,
            String actorTypeName) {
        return spawnCodeActor(kind, policy, executor, actorTypeName, null, false, true, StartupArguments.EMPTY);
    }

    private ActorRef<Object> spawnCodeActor(ActorKind kind, IsolatePolicy policy,
            ActorCodeExecutor executor, String actorTypeName,
            SupervisorStrategy.SourceSlot directorSourceSlot, boolean httpBinding, boolean pooled,
            StartupArguments startup) {
        Objects.requireNonNull(executor, "executor");
        if (actorTypeName == null || actorTypeName.isBlank()) {
            throw new IllegalArgumentException(
                    "source actor type name cannot be blank");
        }
        if (!httpBinding && executor.servesUnaryHttp(actorTypeName)) {
            throw new SecurityException("unary HTTP actors require a transport-owned handler binding");
        }
        SharedCodeImageStore.CodeImage image =
                Objects.requireNonNull(executor.codeImage(), "executor codeImage");
        return spawnInternal(
                kind,
                policy,
                null,
                false,
                image,
                executor,
                actorTypeName,
                directorSourceSlot, startup, kind == ActorKind.PRIVATE && !pooled);
    }

    private <M> ActorRef<M> spawnInternal(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory,
            boolean trustedFactory) {
        return spawnInternal(
                kind, policy, behaviorFactory, trustedFactory,
                null, null, null);
    }

    private <M> ActorRef<M> spawnInternal(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory,
            boolean trustedFactory,
            SharedCodeImageStore.CodeImage codeImage) {
        return spawnInternal(
                kind, policy, behaviorFactory, trustedFactory,
                codeImage, null, null);
    }

    private <M> ActorRef<M> spawnInternal(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory,
            boolean trustedFactory,
            SharedCodeImageStore.CodeImage codeImage,
            ActorCodeExecutor codeExecutor,
            String codeActorType) {
        return spawnInternal(kind, policy, behaviorFactory, trustedFactory, codeImage, codeExecutor,
                codeActorType, null, StartupArguments.EMPTY, false);
    }

    private <M> ActorRef<M> spawnInternal(
            ActorKind kind,
            IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory,
            boolean trustedFactory,
            SharedCodeImageStore.CodeImage codeImage,
            ActorCodeExecutor codeExecutor,
            String codeActorType,
            SupervisorStrategy.SourceSlot directorSourceSlot) {
        return spawnInternal(kind, policy, behaviorFactory, trustedFactory, codeImage, codeExecutor,
                codeActorType, directorSourceSlot, StartupArguments.EMPTY, false);
    }

    private <M> ActorRef<M> spawnInternal(ActorKind kind, IsolatePolicy policy,
            BehaviorFactory<M> behaviorFactory, boolean trustedFactory,
            SharedCodeImageStore.CodeImage codeImage, ActorCodeExecutor codeExecutor,
            String codeActorType, SupervisorStrategy.SourceSlot directorSourceSlot, StartupArguments startup,
            boolean dedicatedPool) {
        NativeThreads.refuseOnGuestThread("actors");
        checkTenantEntry();
        if (tenantLease != null && kind != ActorKind.UNTRUSTED) {
            throw new SecurityException("tenant runtime requires untrusted actor placement");
        }
        requireCallerRuntimeAffinity("spawn actors");
        requireNotActorGroupMailman("spawn actors");
        Objects.requireNonNull(kind);
        Objects.requireNonNull(policy);
        if ((behaviorFactory == null) == (codeExecutor == null)) {
            throw new IllegalArgumentException(
                    "actor spawn requires exactly one behavior factory or source-code executor");
        }
        if (codeExecutor != null) {
            if (codeImage == null || codeExecutor.codeImage() != codeImage) {
                throw new SecurityException(
                        "source actor executor must be identity-bound to its exact whitelisted CodeImage");
            }
            if (codeActorType == null || codeActorType.isBlank()) {
                throw new IllegalArgumentException(
                        "source actor type name cannot be blank");
            }
            if (codeExecutor.lacksStorage(codeActorType)) {
                throw new IllegalArgumentException("E_PERSISTENCE_IO: actor " + codeActorType
                        + " is durable; start it with AttoDurableKeyedActorsV1, which stores it");
            }
        } else {
            Objects.requireNonNull(behaviorFactory, "behaviorFactory");
        }

        ActorCell<?> parentForPolicy = currentActor.get();
        if (parentForPolicy != null) {
            parentForPolicy.policy.require(
                    IsolatePolicy.Capability.ACTOR_SPAWN,
                    "actor spawn");
        }

        IsolatePolicy effectivePolicy;
        if (kind == ActorKind.UNTRUSTED) {
            IsolatePolicy baseline = IsolatePolicy.untrustedActor();
            long heap = Math.min(policy.maxHeapBytes(), baseline.maxHeapBytes());
            int mailbox = Math.min(policy.maxMailboxMessages(), baseline.maxMailboxMessages());
            java.time.Duration wall =
                    policy.maxWallTime().compareTo(baseline.maxWallTime()) < 0
                            ? policy.maxWallTime()
                            : baseline.maxWallTime();
            effectivePolicy = new IsolatePolicy(Set.of(), heap, mailbox, wall, true);
        } else if (kind == ActorKind.PRIVATE) {
            effectivePolicy = policy.withoutCapabilities(
                    IsolatePolicy.Capability.SHARED_MEMORY,
                    IsolatePolicy.Capability.ACTOR_SHARE_READONLY,
                    IsolatePolicy.Capability.JAVA_INTEROP,
                    IsolatePolicy.Capability.JAVA_SOURCE_INTEROP);
        } else {
            effectivePolicy = policy;
        }
        requireWithinCeiling(effectivePolicy);
        requireWithinCallerPolicy(effectivePolicy);
        if (kind == ActorKind.SHARED) {
            effectivePolicy.require(IsolatePolicy.Capability.SHARED_MEMORY, "shared actor spawn");
        }
        policy = effectivePolicy;
        if (behaviorFactory != null && !trustedFactory) {
            if (behaviorFactory instanceof SupervisorStrategy.SupervisorFactory<?> supervisor) {
                // A runtime-owned restart supervisor carries its child specs, not
                // host state. Every child factory was proven stateless when the
                // supervisor was built; adversarial policies still get none of it.
                if (effectivePolicy.adversarial()) {
                    throw new SecurityException(
                            "adversarial actors cannot host a restart supervisor");
                }
                supervisor.requireStatelessChildren();
            } else {
                requireStatelessActorFactory(behaviorFactory);
            }
        }

        ActorCell<?> parent = currentActor.get();
        synchronized (runtimeLifecycleLock) {
            // After linked exit is sealed only a draining actor's own turn may spawn
            // (its child is drained in a later round); root spawns stay rejected.
            if (closed.get() || (linkedExitSealed && parent == null))
                throw new IllegalStateException("actor runtime is closed");
            ActorGroup explicit = startup.workers() ? sourceWorkers() : null;
            if (explicit != null && (parent != null || explicit.closed()
                    || supervisors.get(explicit.supervisor.id()) != explicit.supervisor
                    || actorGroups.get(explicit.id) != explicit))
                throw new SecurityException("E_SUPERVISOR_SELECTION: stale or foreign supervisor");
            reserveActorSlot();

            ActorCell<M> cell = null;
            IsolatedActorPools.Pool ownPool = null;
            boolean linkedToParent = false;
            boolean rootControlReserved = false;
            ActorSupervisorControlLane selectedControl = explicit == null ? null : workersControl;
            boolean selectedControlReserved = false;
            boolean parentControlReserved = false;
            ActorId id = null;
            long generation = 0L;
            try {
                // All potentially throwing incarnation construction belongs
                // inside the same rollback boundary as actor registration.
                // Otherwise generation/control reservation leaks are possible.
                id = nextActorId();
                generation = nextActorGeneration.getAndIncrement();
                if (generation <= 0) {
                    throw new IllegalStateException("actor generation sequence exhausted");
                }
                ActorRef<M> ref = new ActorRef<>(id, kind, generation, codeImage, codeActorType);
                rootSupervisionControl.reserve(id, generation);
                rootControlReserved = true;
                if (selectedControl != null) {
                    if (!selectedControl.tryReserve(id, generation))
                        throw new IllegalStateException("E_SPAWN_QUOTA: workers CONTROL full");
                    selectedControlReserved = true;
                }
                if (dedicatedPool) ownPool = isolatedPools.open(codeActorType);
                cell = new ActorCell<>(
                        ref,
                        kind,
                        effectivePolicy,
                        behaviorFactory,
                        trustedFactory,
                        codeImage,
                        codeExecutor,
                        codeActorType,
                        directorSourceSlot,
                        parent, selectedControl, ownPool);
                cell.programActor = startup.program();
                cell.observeBoundary();
                cell.installStartup(startup);
                cell.reserveStartup(startup.named());
                // Lazy pools: the first actor of a kind creates its carrier here.
                startCarrierForAdmission(cell);

                if (parent != null) {
                    synchronized (parent.lifecycleLock) {
                        if (parent.stopped.get()
                                // A linked-exit drain retires the children of draining actors too.
                                // So does the stop that follows a `stop!`, once the accepted mail is handled.
                                || (parent.sealing && !parent.draining && !linkedExitSealed)
                                || parent.finalized
                                || parent.forceKillFenced) {
                            throw new CancellationException(
                                    "cannot spawn a child from a stopping or force-fenced actor "
                                            + parent.ref.id());
                        }
                        // A nested spawn inherits its parent's structured
                        // lifecycle group. The spawn lineage is not a new
                        // supervisor or a new group. Event-bus membership
                        // remains opt-in and is never inherited here.
                        ActorGroupId inheritedId = parent.managedByGroup.get();
                        ActorGroup inherited = inheritedId == null
                                ? null : actorGroups.get(inheritedId);
                        if (inheritedId != null && inherited == null) {
                            throw new IllegalStateException(
                                    "parent's lifecycle ActorGroup no longer exists");
                        }
                        parent.childControl.reserve(id, generation);
                        parentControlReserved = true;
                        if (inherited != null) {
                            // Publish ownership, lineage and actor identity
                            // atomically against group close/worker transfer.
                            synchronized (inherited.authorityLock) {
                                inherited.requireOpen();
                                // Exactly the same shutdown fence used by
                                // manageWorker/spawnWorker. Parent lineage
                                // cannot silently reopen a supervised group.
                                inherited.requireWorkerAdmissionOpen();
                                if (!inheritedId.equals(parent.managedByGroup.get())) {
                                    throw new IllegalStateException(
                                            "parent's lifecycle ActorGroup changed during spawn");
                                }
                                if (inherited == sourceWorkers && inherited.managedWorkers.size() >= sourceWorkersLimit)
                                    throw new IllegalStateException("E_SPAWN_QUOTA");
                                if (inherited.managedWorkers.size() >= inherited.memberLimit) {
                                    throw new IllegalStateException(
                                            "ActorGroup managed worker limit exceeded: maximum "
                                                    + inherited.memberLimit);
                                }
                                cell.managedByGroup.set(inheritedId);
                                inherited.managedWorkers.put(id, ref);
                                parent.everAdmittedChild = true;
                                parent.children.add(cell);
                                linkedToParent = true;
                                actors.put(id, cell);
                            }
                        } else {
                            parent.everAdmittedChild = true;
                            parent.children.add(cell);
                            linkedToParent = true;
                            actors.put(id, cell);
                        }
                    }
                } else if (explicit != null) {
                    // Quota, CONTROL and startup charges precede publication.
                    synchronized (explicit.authorityLock) {
                        explicit.requireOpen();
                        if (explicit.managedWorkers.size() >= sourceWorkersLimit)
                            throw new IllegalStateException("E_SPAWN_QUOTA");
                        cell.managedByGroup.set(explicit.id);
                        explicit.managedWorkers.put(id, ref);
                        actors.put(id, cell);
                    }
                } else {
                    actors.put(id, cell);
                }
                return ref;
            } catch (RuntimeException | Error failure) {
                // Roll back every registry when spawn admission fails. In
                // particular, never strand an inherited group ownership ref.
                if (ownPool != null) ownPool.end();
                if (cell != null) {
                    actors.remove(cell.ref.id(), cell);
                    cell.releaseStartup(cell.takeStartup());
                    cell.releaseStartup();
                    // No guest turn was admitted, so no startup or output
                    // remains reachable. Release the constructor's empty
                    // output registration if packet budget admission failed.
                    cell.outputStream.closeAndDrainFromRuntime();
                }
                if (linkedToParent && cell != null) parent.children.remove(cell);
                if (parentControlReserved && parent != null && id != null) {
                    try {
                        parent.childControl.retireGracefully(id, generation);
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                if (selectedControlReserved) {
                    try {
                        selectedControl.retireGracefully(id, generation);
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                if (rootControlReserved && id != null) {
                    try {
                        rootSupervisionControl.retireGracefully(id, generation);
                    } catch (RuntimeException cleanupFailure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                if (cell != null) {
                    ActorGroupId inheritedId = cell.managedByGroup.get();
                    ActorGroup inherited = inheritedId == null
                            ? null : actorGroups.get(inheritedId);
                    if (inherited != null) {
                        synchronized (inherited.authorityLock) {
                            inherited.managedWorkers.remove(cell.ref.id(), cell.ref);
                        }
                    }
                }
                actorCount.decrementAndGet();
                throw failure;
            }
        }
    }

    /**
     * Compiler-only lowering target for source-level actor/isoactor callables.
     *
     * A fresh actor receives exactly one transported message, computes one
     * data-only result, then terminates. Synchronous nesting from an actor turn
     * is rejected so a bounded dispatcher cannot be starved by callers waiting
     * on actors scheduled onto the same runtime.
     */
    public <M, R> R invoke(
            ActorKind kind,
            M message,
            Invocation<M, R> invocation) {
        Objects.requireNonNull(kind, "kind");
        if (OresScheduler.current() != null) {
            @SuppressWarnings("unchecked")
            R futureSurface = (R) (Object) invokeAsync(kind, message, invocation);
            return futureSurface;
        }
        Objects.requireNonNull(invocation, "invocation");
        requireCallerRuntimeAffinity("invoke actor callables");
        if (inActorExecution()) {
            throw new IllegalStateException(
                    "synchronous actor-callable invocation from an actor turn is forbidden; "
                            + "use mailbox-oriented actor composition");
        }

        IsolatePolicy policy = defaultSpawnPolicy();
        CompletableFuture<R> completion = new CompletableFuture<>();
        ActorRef<M> ref = spawnInternal(
                kind,
                policy,
                factoryContext -> (delivered, turnContext) -> {
                    try {
                        @SuppressWarnings("unchecked")
                        R frozen = (R) freeze(invocation.run(delivered, turnContext));
                        completion.complete(frozen);
                    } catch (VirtualMachineError fatal) {
                        completion.completeExceptionally(fatal);
                        throw fatal;
                    } catch (ThreadDeath fatal) {
                        completion.completeExceptionally(fatal);
                        throw fatal;
                    } catch (LinkageError fatal) {
                        completion.completeExceptionally(fatal);
                        throw fatal;
                    } catch (Throwable failure) {
                        completion.completeExceptionally(failure);
                    } finally {
                        turnContext.self().stop();
                    }
                },
                true);

        try {
            try {
                send(ref, message);
            } catch (ActorTerminatedException terminatedBeforeDelivery) {
                Throwable startupFailure = ref.terminationCause.get();
                if (startupFailure instanceof RuntimeException runtime) throw runtime;
                if (startupFailure instanceof Error error) throw error;
                if (startupFailure != null) throw new RuntimeException(startupFailure);
                throw terminatedBeforeDelivery;
            }
            long timeoutNanos;
            try {
                timeoutNanos = policy.maxWallTime().toNanos();
            } catch (ArithmeticException overflow) {
                timeoutNanos = Long.MAX_VALUE;
            }
            if (timeoutNanos <= 0) timeoutNanos = 1;

            long startedAt = System.nanoTime();
            R result = null;
            ExecutionException executionFailure = null;
            try {
                result = completion.get(timeoutNanos, TimeUnit.NANOSECONDS);
            } catch (ExecutionException failed) {
                // The guest result/failure is not externally complete until
                // the one-shot actor has unwound and its carrier has crossed
                // back out of TurnExecutor (TruffleContext.leave in OresVM).
                executionFailure = failed;
            }

            long elapsed = Math.max(0L, System.nanoTime() - startedAt);
            long remaining = timeoutNanos == Long.MAX_VALUE
                    ? Long.MAX_VALUE
                    : Math.max(0L, timeoutNanos - elapsed);
            if (!ref.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                throw new TimeoutException(
                        "actor callable completed its guest result but did not leave its carrier before the wall-time deadline");
            }

            if (executionFailure != null) throw executionFailure;
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("actor callable invocation interrupted");
        } catch (TimeoutException timedOut) {
            throw new IllegalStateException(
                    "actor callable exceeded max wall time " + policy.maxWallTime(),
                    timedOut);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new RuntimeException(cause);
        } finally {
            if (ref.isAlive()) {
                try {
                    stop(ref);
                } catch (IllegalStateException alreadyStopping) {
                    if (ref.isAlive()) throw alreadyStopping;
                }
            }
        }
    }

    /**
     * Nonblocking actor-call bridge for scheduler-owned language execution.
     * The returned Future completes from the actor mailbox continuation when a
     * suspendable source body finishes. Host callers that require synchronous
     * actor invocation should continue to use invoke(...).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <M, R> OresFuture<R> invokeAsync(
            ActorKind kind,
            M message,
            Invocation<M, R> invocation) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(invocation, "invocation");
        requireCallerRuntimeAffinity("invoke actor callables");
        if (inActorExecution()) {
            throw new IllegalStateException(
                    "actor callable invocation from an actor turn is forbidden; "
                            + "use mailbox-oriented actor composition");
        }

        IsolatePolicy policy = defaultSpawnPolicy();

        /*
         * The guest result is deliberately staged separately from the Future
         * exposed to the caller. A one-shot actor may compute its result while
         * its carrier still owns a TruffleContext. Publishing that result here
         * would let an awaiting root frame resume, return from Context.eval(),
         * and close the Polyglot Context before TurnExecutor.execute(...) has
         * crossed its leave boundary.
         *
         * ActorCell.finalizedFuture is settled only after carrierActive is
         * false, scheduled is clear, actor teardown is complete, and the
         * TurnExecutor has returned. The externally visible Future therefore
         * becomes terminal only after that barrier.
         */
        OresFuture<R> staged = new OresFuture<>();
        OresFuture<R> completion = new OresFuture<>();

        ActorRef<M> ref = spawnInternal(
                kind,
                policy,
                factoryContext -> (delivered, turnContext) -> {
                    try {
                        Object result = invocation.run(delivered, turnContext);
                        if (result instanceof OresFuture<?> future) {
                            OresFuture<?> owned =
                                    ownCurrentActorFuture((OresFuture) future);
                            ContinuationTarget target =
                                    captureCurrentContinuationTarget();

                            enqueueOnCompletion(
                                    (OresFuture) owned,
                                    target,
                                    (value, failure) -> {
                                        try {
                                            if (failure != null) {
                                                staged.failFromRuntime(
                                                        OresFuture.unwrap(failure));
                                            } else {
                                                R frozen = (R) freeze(value);
                                                staged.completeFromRuntime(frozen);
                                            }
                                        } catch (Throwable callbackFailure) {
                                            staged.failFromRuntime(callbackFailure);
                                        } finally {
                                            turnContext.self().stop();
                                        }
                                    });
                            return;
                        }

                        R frozen = (R) freeze(result);
                        staged.completeFromRuntime(frozen);
                        turnContext.self().stop();
                    } catch (VirtualMachineError fatal) {
                        staged.failFromRuntime(fatal);
                        throw fatal;
                    } catch (ThreadDeath fatal) {
                        staged.failFromRuntime(fatal);
                        throw fatal;
                    } catch (LinkageError fatal) {
                        staged.failFromRuntime(fatal);
                        throw fatal;
                    } catch (Throwable failure) {
                        staged.failFromRuntime(failure);
                        turnContext.self().stop();
                    }
                },
                true);

        @SuppressWarnings("unchecked")
        ActorCell<M> cell = (ActorCell<M>) actors.get(ref.id());
        if (cell == null) {
            completion.failFromRuntime(
                    new IllegalStateException(
                            "one-shot actor disappeared before finalization barrier registration"));
            return completion;
        }

        cell.finalizedFuture.whenCompleteRuntime((ignored, barrierFailure) -> {
            if (completion.isDone()) return;

            Object terminal = staged.runtimeTerminalStateOrNull();
            if (terminal != null) {
                Throwable failure = OresFuture.runtimeTerminalFailure(terminal);
                if (failure == null) {
                    completion.completeFromRuntime(
                            (R) OresFuture.runtimeTerminalValue(terminal));
                } else if (failure instanceof CancellationException) {
                    completion.cancel(false);
                } else {
                    completion.failFromRuntime(failure);
                }
                return;
            }

            Throwable termination = ref.terminationCause.get();
            if (termination instanceof CancellationException) {
                completion.cancel(false);
            } else if (termination != null) {
                completion.failFromRuntime(termination);
            } else if (barrierFailure != null) {
                completion.failFromRuntime(OresFuture.unwrap(barrierFailure));
            } else {
                completion.failFromRuntime(
                        new IllegalStateException(
                                "one-shot actor finalized before producing a result"));
            }
        });

        try {
            send(ref, message);
        } catch (Throwable failure) {
            staged.failFromRuntime(failure);
            try {
                if (ref.isAlive()) stop(ref);
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(failure, fatal);
            } catch (RuntimeException | Error cleanup) {
                accumulateCleanupFailure(failure, cleanup);
            }
        }
        return completion;
    }

    private void reserveActorSlot() {
        while (true) {
            int current = actorCount.get();
            // Admission and the live-to-retiring transfer both hold R.
            if ((long) current + retiringActors.size() >= dispatcherConfig.maxActors()) {
                throw new IllegalStateException(
                        "actor runtime limit exceeded: maximum " + dispatcherConfig.maxActors());
            }
            if (actorCount.compareAndSet(current, current + 1)) return;
        }
    }

    /** Actor slots free now. Retiring and quarantined actors still hold theirs. */
    int freeActorSlots() {
        synchronized (runtimeLifecycleLock) {
            return dispatcherConfig.maxActors() - actorCount.get() - retiringActors.size();
        }
    }

    /** Whether a stopped actor's own code, or its task cleanup, may still be running. */
    boolean stillExecuting(ActorRef<?> ref) {
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) return false;
        synchronized (cell.lifecycleLock) {
            return cell.activeTurns != 0 || cell.sourceStopCleanupPending;
        }
    }

    /** Ask a supervisor to look at its pending restarts again on its own turn. */
    void recheckRestarts(ActorRef<?> supervisor) {
        ActorCell<?> cell = actors.get(supervisor.id());
        if (cell == null || cell.ref != supervisor) return;
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get()) return;
            cell.directorRetirementPending = true;
        }
        cell.schedule();
    }

    private boolean unregisterActor(ActorCell<?> cell) {
        // Keep the actor discoverable through creator-owned ActorGroup cleanup.
        // The subsequent directory removal is not a physical notification receipt.
        Throwable deregistrationFailure = null;
        Set<ActorGroupId> affected = new java.util.HashSet<>();
        synchronized (groupMembershipLock) {
            Set<ActorGroupId> memberships = groupMemberships.get(cell.ref.id());
            if (memberships != null) affected.addAll(memberships);
            Set<ActorGroupId> created = createdGroupsByActor.get(cell.ref.id());
            if (created != null) affected.addAll(created);
            // An explicitly managed worker is not necessarily a cooperating
            // member. The owner needs its independent termination callback.
            ActorGroupId managedBy = cell.managedByGroup.get();
            if (managedBy != null) affected.add(managedBy);
        }
        for (ActorGroupId groupId : affected) {
            ActorGroup group = actorGroups.get(groupId);
            try {
                if (group != null) group.actorTerminated(cell.ref.id());
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                // One broken ActorGroup must not prevent removal from every
                // other group, actor count retirement or done notification.
                deregistrationFailure =
                        accumulateCleanupFailure(deregistrationFailure, failure);
            }
        }
        try {
            closeOwnedEtsTables(cell.ref.id());
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable failure) {
            deregistrationFailure =
                    accumulateCleanupFailure(deregistrationFailure, failure);
        }
        ActorObservation retiredObservation = observeCell(cell, true);
        synchronized (observationLock) {
            observationRetired.put(cell.ref.id(), retiredObservation);
            while (observationRetired.size() > 512)
                observationRetired.remove(observationRetired.keySet().iterator().next());
        }
        final boolean physicallyRemoved;
        synchronized (runtimeLifecycleLock) {
            physicallyRemoved = actors.remove(cell.ref.id(), cell);
            if (physicallyRemoved) {
                if (!retiringActors.add(cell)) {
                    throw new IllegalStateException("duplicate actor retirement notification owner");
                }
                if (cell.ownPool != null) cell.ownPool.releasePlace();
                int remaining = actorCount.decrementAndGet();
                if (remaining < 0) {
                    actorCount.incrementAndGet();
                    throw new IllegalStateException("actor count accounting underflow");
                }
            }
        }
        if (deregistrationFailure != null) {
            if (deregistrationFailure instanceof RuntimeException runtime) throw runtime;
            if (deregistrationFailure instanceof Error error) throw error;
            throw new IllegalStateException(
                    "ActorGroup deregistration failed during actor retirement",
                    deregistrationFailure);
        }
        // Physical retirement authority must wait for parent child-finalization
        // as well; this method reports only group and actor-map cleanup.
        return physicallyRemoved;
    }

    /**
     * Create a bounded runtime-owned ETS-style SET table. Source-level otp/ets
     * decides the generic K/V types and table kind; this first substrate
     * intentionally implements SET only and fails closed for future kinds.
     */
    public <K, V> EtsTable<K, V> createEtsTable(
            int capacity,
            EtsTable.Access access) {
        requireCallerRuntimeAffinity("create an ETS table");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");

        ActorId owner = currentActorId().orElse(null);
        ActorCell<?> ownerCell = owner == null ? null : actors.get(owner);
        if (owner != null && (ownerCell == null || ownerCell.stopped.get())) {
            throw new IllegalStateException("ETS owner actor is no longer alive");
        }

        EtsTable<K, V> table = new EtsTable<>(this, owner, capacity, access);
        etsTables.add(table);
        if (owner != null) {
            etsTablesByOwner.computeIfAbsent(
                    owner, ignored -> ConcurrentHashMap.newKeySet()).add(table);
            // If retirement won the race before owner indexing completed,
            // unregisterActor either observed the set or this recheck closes it.
            if (ownerCell.stopped.get() || !actors.containsKey(owner)) {
                table.closeFromRuntime();
                throw new IllegalStateException("ETS owner stopped during table creation");
            }
        }
        if (closed.get()) {
            table.closeFromRuntime();
            throw new IllegalStateException("actor runtime closed during ETS creation");
        }
        return table;
    }

    void unregisterEtsTable(EtsTable<?, ?> table) {
        etsTables.remove(table);
        table.ownerId().ifPresent(owner -> {
            Set<EtsTable<?, ?>> owned = etsTablesByOwner.get(owner);
            if (owned == null) return;
            owned.remove(table);
            if (owned.isEmpty()) etsTablesByOwner.remove(owner, owned);
        });
    }

    private void closeOwnedEtsTables(ActorId owner) {
        Set<EtsTable<?, ?>> owned = etsTablesByOwner.remove(owner);
        if (owned == null) return;
        for (EtsTable<?, ?> table : List.copyOf(owned)) {
            table.closeFromRuntime();
        }
    }

    /**
     * Materialize a table value for the current caller. Private/untrusted
     * actors get an isolated immutable copy; shared actors and host code may
     * reuse the already-deeply-frozen representation.
     */
    Object materializeEtsValue(Object frozen) {
        ActorKind kind = currentActorKind();
        return isPrivateKind(kind) ? isolateCopy(frozen) : frozen;
    }

    public <T> SyncCell<T> syncCell(T initialValue) {
        requireCallerRuntimeAffinity("create shared SyncCell values");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        IsolatePolicy callerPolicy = currentActorPolicy();
        if (callerPolicy != null) {
            callerPolicy.require(IsolatePolicy.Capability.SHARED_MEMORY, "SyncCell");
        } else {
            policyCeiling.require(IsolatePolicy.Capability.SHARED_MEMORY, "SyncCell");
        }
        rejectPrivateActorSharedMemoryAccess("SyncCell creation");
        SyncCell<T> cell = new SyncCell<>(initialValue);
        syncCells.add(cell);
        if (closed.get()) {
            cell.close();
            throw new IllegalStateException("actor runtime is closed");
        }
        return cell;
    }

    private boolean enterSyncCell(SyncCell<?> cell) {
        SyncCell<?> held = currentSyncCell.get();
        if (held == null) {
            currentSyncCell.set(cell);
            return true;
        }
        if (held != cell) {
            throw new IllegalStateException(
                    "nested synchronization across different SyncCell values is forbidden; "
                            + "snapshot values first or use one shared cell");
        }
        return false;
    }

    private void exitSyncCell(boolean entered) {
        if (entered) currentSyncCell.remove();
    }

    private void rejectPrivateActorSharedMemoryAccess(String operation) {
        ActorCell<?> current = currentActor.get();
        if (current != null && isPrivateKind(current.kind)) {
            throw new IllegalStateException("private actors cannot access synchronized shared memory via " + operation);
        }
    }

    private void requireSharedActorTurn() {
        ActorCell<?> cell = currentActor.get();
        if (cell == null || cell.kind != ActorKind.SHARED) {
            throw new IllegalStateException("shared state mutation requires a shared actor mailbox turn");
        }
    }

    /** States kept for a trial, oldest first. Guarded by memoryBudgetLock, and charged for as long as they are in here. */
    private final java.util.LinkedHashSet<UpgradeTrial> keptStates = new java.util.LinkedHashSet<>();

    /**
     * Takes back kept states, the oldest first, until {@code missing} bytes are free (atto-spec chapter 27 rule 26).
     * Takes none if all of them would not be enough. Their actors hear of it on another thread, because the
     * caller may hold the locks of an actor.
     */
    private boolean makeRoomLocked(long missing) {
        if (missing <= 0) return true;
        long kept = 0;
        for (UpgradeTrial trial : keptStates) kept += trial.state.bytes().length;
        if (kept < missing) return false;
        for (var oldest = keptStates.iterator(); missing > 0; ) {
            UpgradeTrial trial = oldest.next();
            oldest.remove();
            long bytes = trial.state.bytes().length;
            sharedMemoryBytes.addAndGet(-bytes);
            missing -= bytes;
            trial.taken = true;
            ActorUpgrade.TIMERS.execute(trial.owner::presentTrial);
        }
        return true;
    }

    private void reservePrivateRuntimeBytes(long bytes, ActorId owner, String purpose) {
        synchronized (memoryBudgetLock) {
            long privateBytes = privateMemoryBytes.get();
            long sharedBytes = sharedMemoryBytes.get();
            long total;
            try {
                total = Math.addExact(Math.addExact(privateBytes, sharedBytes), bytes);
            } catch (ArithmeticException overflow) {
                throw new IllegalStateException(purpose + " aggregate accounting overflow");
            }
            if (!makeRoomLocked(total - policyCeiling.maxHeapBytes())) {
                throw new IllegalStateException(purpose + " aggregate runtime limit exceeded for " + owner
                        + ": requested=" + bytes + " privateUsed=" + privateBytes
                        + " sharedUsed=" + sharedBytes + " runtimeLimit=" + policyCeiling.maxHeapBytes());
            }
            privateMemoryBytes.addAndGet(bytes);
        }
    }

    private void releasePrivateRuntimeBytes(long bytes, ActorId owner) {
        if (bytes == 0) return;
        synchronized (memoryBudgetLock) {
            long current = privateMemoryBytes.get();
            if (bytes > current) {
                throw new IllegalStateException(
                        "private actor aggregate memory accounting underflow for " + owner
                                + ": release=" + bytes + " privateUsed=" + current);
            }
            privateMemoryBytes.set(current - bytes);
        }
    }

    private void reserveSharedRuntimeBytes(long bytes, String purpose) {
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        if (bytes < 0) throw new IllegalArgumentException("shared memory reservation cannot be negative");
        if (bytes == 0) return;
        synchronized (memoryBudgetLock) {
            long privateBytes = privateMemoryBytes.get();
            long sharedBytes = sharedMemoryBytes.get();
            long total;
            try {
                total = Math.addExact(Math.addExact(privateBytes, sharedBytes), bytes);
            } catch (ArithmeticException overflow) {
                throw new IllegalStateException(purpose + " aggregate accounting overflow");
            }
            if (!makeRoomLocked(total - policyCeiling.maxHeapBytes())) {
                throw new IllegalStateException(purpose + " aggregate runtime limit exceeded"
                        + ": requested=" + bytes + " privateUsed=" + privateBytes
                        + " sharedUsed=" + sharedBytes + " runtimeLimit=" + policyCeiling.maxHeapBytes());
            }
            sharedMemoryBytes.addAndGet(bytes);
        }
    }

    private void releaseSharedRuntimeBytes(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("shared memory release cannot be negative");
        if (bytes == 0 || closed.get()) return;
        synchronized (memoryBudgetLock) {
            if (closed.get()) return;
            long current = sharedMemoryBytes.get();
            if (bytes > current) {
                throw new IllegalStateException(
                        "shared actor memory accounting underflow: release=" + bytes
                                + " sharedUsed=" + current);
            }
            sharedMemoryBytes.set(current - bytes);
        }
    }

    private void requireWithinCeiling(IsolatePolicy child) {
        if (!policyCeiling.capabilities().containsAll(child.capabilities())) {
            java.util.Set<IsolatePolicy.Capability> excess = java.util.EnumSet.copyOf(child.capabilities());
            excess.removeAll(policyCeiling.capabilities());
            throw new SecurityException("child actor policy exceeds parent capabilities: " + excess);
        }
        if (child.maxHeapBytes() > policyCeiling.maxHeapBytes()) {
            throw new SecurityException("child actor maxHeapBytes exceeds parent policy");
        }
        if (child.maxMailboxMessages() > policyCeiling.maxMailboxMessages()) {
            throw new SecurityException("child actor mailbox limit exceeds parent policy");
        }
        if (child.maxWallTime().compareTo(policyCeiling.maxWallTime()) > 0) {
            throw new SecurityException("child actor wall-time limit exceeds parent policy");
        }
        if (policyCeiling.adversarial() && !child.adversarial()) {
            throw new SecurityException("child actor cannot weaken an adversarial parent policy");
        }
    }

    /**
     * Validate an incarnation-scoped actor address at the admission fence.
     * ActorId alone is diagnostic identity; a stale generation is never
     * observation authority, even if an id is reused by a future backend.
     */
    boolean isLiveActorAddress(ActorAddress address) {
        Objects.requireNonNull(address, "address");
        if (!runtimeInstanceId.equals(address.runtimeId())) return false;
        ActorCell<?> cell = actors.get(address.actorId());
        return cell != null
                && !cell.stopped.get()
                && cell.ref.address().equals(address);
    }

    /**
     * Host/compile-time source actor admission check; an ActorId or a
     * host BehaviorFactory is not proof of compiler-lowered receive.
     */
    boolean isSourceCodeActor(ActorRef<?> ref) {
        requireSupervisorContext("bind a source actor to WebSocket transport");
        Objects.requireNonNull(ref, "source actor");
        if (!ref.ownedBy(this) || closed.get()) return false;
        ActorCell<?> cell = actors.get(ref.id());
        return cell != null && cell.ref == ref && !cell.stopped.get()
                && !cell.finalized && cell.codeExecutor != null
                && cell.codeImage != null;
    }

    public boolean isAlive(ActorRef<?> ref) {
        Objects.requireNonNull(ref);
        if (!ref.ownedBy(this)) return false;
        ActorCell<?> cell = actors.get(ref.id());
        return cell != null && cell.ref == ref && !cell.stopped.get();
    }

    /**
     * Internal actor-connection capability fence: unlike isAlive(id), this
     * requires the exact ActorRef incarnation still registered in this
     * runtime. Old references may never authorize a new generation.
     * No actor mutable state is exposed.
     */
    boolean isLiveIncarnation(ActorRef<?> ref) {
        if (ref == null || !ref.ownedBy(this)) return false;
        ActorCell<?> cell = actors.get(ref.id());
        // DO NOT take cell.lifecycleLock here. Actor finalization settles
        // done() callbacks while holding that lock, and a WebSocket claim's
        // short admission monitor may be held by a concurrent sender.
        // stopped is an atomic, irrevocable gate set before finalization.
        // Inspecting finalized() here would invert the lock order and deadlock.
        return cell != null && cell.ref == ref
                && cell.ref.generation() == ref.generation()
                && !cell.stopped.get();
    }

    public void stop(ActorRef<?> ref) {
        requireCallerRuntimeAffinity("stop actors");
        Objects.requireNonNull(ref);
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException("ActorRef belongs to a different ActorRuntime");
        }
        requireActorLifecycleAuthority(ref, "stop");
        ActorCell<?> caller = currentActor.get();
        if (caller != null
                && caller.kind == ActorKind.UNTRUSTED
                && !caller.ref.id().equals(ref.id())) {
            throw new SecurityException("untrusted actors cannot stop other actors");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) {
            if (currentActor.get() == null && finalizingActor.get() == null) {
                try {
                    if (!ref.retirementBarrier.await(CLOSE_WAIT_NANOS, TimeUnit.NANOSECONDS)) {
                        throw new IllegalStateException("actor retirement notification did not finish within the stop deadline");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while waiting for actor retirement", interrupted);
                }
            }
            return;
        }

        cell.stop();

        // Only a host/supervisor stop is a synchronization point. Actor turns
        // may stop self/descendants but must never park a bounded carrier while
        // waiting for another actor to finalize.
        if (currentActor.get() != null || finalizingActor.get() != null) return;
        if (cell.tearsDown()) return; // get_done() is how to wait for that

        try {
            cell.awaitFinalizedUnlessHeld();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "interrupted while waiting for actor " + ref.id() + " to finalize",
                    interrupted);
        }
        if (!cell.retirementFinished()) {
            throw new IllegalStateException(
                    "actor " + ref.id()
                            + " or one of its child actors did not finalize within the stop deadline");
        }
    }

    public boolean cancel(ActorRef<?> ref) {
        return cancel(ref, CancellationMode.STRUCTURED);
    }

    public boolean cancel(ActorRef<?> ref, CancellationMode mode) {
        requireCallerRuntimeAffinity("cancel actors");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(mode, "mode");
        if (mode == CancellationMode.FORCE_ISOLATED) {
            requireSupervisorContext("force-cancel isolated actors");
        }
        if (!ref.ownedBy(this)) {
            throw new IllegalArgumentException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        requireActorLifecycleAuthority(ref, "cancel");

        if (mode == CancellationMode.FORCE_ISOLATED) {
            requireSupervisorContext("force-cancel isolated actors");
            return forceCancelInternal(ref);
        }

        requireActorLifecycleAuthority(ref, "cancel");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.finalized()) return false;

        cell.cancel(new ActorCancelledException(
                ref.id(),
                "actor " + ref.id() + " was cancelled"));
        return true;
    }

    private boolean forceCancelInternal(ActorRef<?> ref) {
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.finalized()) return false;

        ForceCancellationAttempt attempt =
                fenceForceCancellationSubtree(cell);
        if (attempt == null) return false;

        final boolean revoked;
        try {
            if (Boolean.TRUE.equals(forceCancellationCallback.get())) {
                throw new IllegalStateException(
                        "nested force-cancellation revocation is forbidden");
            }

            forceCancellationCallback.set(Boolean.TRUE);
            try {
                revoked = forceCancellationHook.revoke(attempt.request);
            } finally {
                forceCancellationCallback.remove();
            }
        } catch (VirtualMachineError | ThreadDeath fatal) {
            clearForceKillFence(attempt, true);
            throw fatal;
        } catch (LinkageError fatal) {
            clearForceKillFence(attempt, true);
            throw fatal;
        } catch (RuntimeException revocationFailure) {
            clearForceKillFence(attempt, true);
            throw new IllegalStateException(
                    "force-cancellation revoker failed before logical actor teardown; "
                            + "revokers must be atomic and side-effect-free on false/throw",
                    revocationFailure);
        }

        if (!revoked) {
            clearForceKillFence(attempt, true);
            throw new IllegalStateException(
                    "force cancellation requires VM-owned atomic revocation of the complete actor subtree; "
                            + "no logical cancellation/teardown was published");
        }

        try {
            attempt.root.cancel(new ActorCancelledException(
                    ref.id(),
                    "actor " + ref.id() + " was force-cancelled"));
            return true;
        } finally {
            clearForceKillFence(attempt, false);
        }
    }

    private ForceCancellationAttempt fenceForceCancellationSubtree(
            ActorCell<?> root) {
        synchronized (runtimeLifecycleLock) {
            ActorCell<?> current = actors.get(root.ref.id());
            if (current != root || root.finalized()) return null;

            List<ActorCell<?>> cells = new ArrayList<>();
            List<ActorCell<?>> pending = new ArrayList<>();
            Set<ActorId> seen = new LinkedHashSet<>();
            pending.add(root);

            for (int i = 0; i < pending.size(); i++) {
                ActorCell<?> cell = pending.get(i);
                if (!seen.add(cell.ref.id())) continue;
                if (cell.forceKillFenced) {
                    throw new IllegalStateException(
                            "force cancellation is already in progress for actor "
                                    + cell.ref.id());
                }
                cells.add(cell);
                pending.addAll(List.copyOf(cell.children));
            }

            for (ActorCell<?> cell : cells) {
                cell.forceKillFenced = true;
            }

            List<IsolationTarget> targets = cells.stream()
                    .map(cell -> new IsolationTarget(
                            cell.ref.id(),
                            cell.executionDomain))
                    .toList();

            return new ForceCancellationAttempt(
                    root,
                    cells,
                    new ForceCancellationRequest(
                            root.ref.id(),
                            targets));
        }
    }

    private void clearForceKillFence(
            ForceCancellationAttempt attempt,
            boolean resume) {
        List<ActorCell<?>> resumeCells = new ArrayList<>();

        synchronized (runtimeLifecycleLock) {
            for (ActorCell<?> cell : attempt.cells) {
                cell.forceKillFenced = false;
                // A turn that met the fence was dropped, including a pending tear_down.
                if (resume
                        && !cell.finalized()
                        && (cell.stopped.get()
                                ? cell.gracefulTeardownPending || cell.sourceStopCleanupActive
                                : cell.hasQueuedWork())) {
                    resumeCells.add(cell);
                }
            }
        }

        for (ActorCell<?> cell : resumeCells) {
            cell.schedule();
        }
    }

    private ActorTerminatedException terminated(ActorRef<?> ref) {
        // Never attach the actor's raw terminal Throwable to an exception that
        // may cross into another actor/scheduler. Trusted hosts can inspect
        // ActorRef.failure() explicitly.
        return new ActorTerminatedException(ref.id(), ref.kind(), null);
    }

    /** Non-cancellable observer over all mail accepted before this call.
     * This is a processed-message barrier, not an actor termination barrier.
     * Self-drain of unprocessed mail fails closed to prevent a scheduling
     * cycle; the admission snapshot and self-caller guard are atomic. */
    /**
     * Host-side end-of-program barrier: wait until every live actor has
     * processed all mail accepted so far, repeating rounds because draining
     * actors may send more mail. Called on the launching host thread after
     * root main completes and before the guest context closes, so a mailbox
     * that is still draining is never torn down mid-turn. Returns false on timeout.
     */
    public boolean awaitAllAcceptedMailProcessed(long timeoutMillis) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            boolean idle = true;
            for (ActorCell<?> cell : List.copyOf(actors.values())) {
                OresFuture<Void> drained;
                try {
                    drained = cell.drainAcceptedMessages(true);
                } catch (RuntimeException stopping) {
                    continue;
                }
                if (drained.isDone()) continue;
                idle = false;
                try {
                    drained.join();
                } catch (RuntimeException failedActor) {
                    // A failed actor is handled by supervision; it no longer holds mail.
                }
            }
            if (idle) return true;
        }
        return false;
    }

    public OresFuture<Void> drain(ActorRef<?> ref) {
        requireCallerRuntimeAffinity("drain actor messages");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) return OresFuture.failed(terminated(ref));
        return cell.drainAcceptedMessages();
    }

    /**
     * Host-only, point-in-time HTTP carrier quiescence observation.
     * This is NOT an actor termination receipt or a future admission seal:
     * NativeHttp must stop this listener's dispatches and retain its own
     * accepted-exchange/worker tracking before sampling. The observation
     * cannot be made by a guest actor or for a foreign-runtime ActorRef.
     *
     * The per-actor lifecycle lock makes the mailbox watermark and physical
     * TurnExecutor exit check atomic with the actor scheduler. It never runs
     * guest code, parks an actor, or publishes callbacks under that lock.
     */
    boolean httpCarrierQuiescent(ActorRef<?> ref) {
        requireCallerRuntimeAffinity("observe HTTP actor carrier quiescence");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        if (currentActor.get() != null) {
            throw new IllegalStateException(
                    "HTTP carrier quiescence can only be inspected from host context");
        }
        // ActorCell may already be removed, and doneFuture may have been
        // published under finalizeStopLocked before the carrier wrapper has
        // cleared its ThreadLocal execution authority.
        if (ref.physicalCarrierExitsPending.get() != 0) return false;
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref) {
            return ref.physicalCarrierExitsPending.get() == 0;
        }
        synchronized (cell.lifecycleLock) {
            if (ref.physicalCarrierExitsPending.get() != 0) return false;
            if (cell.finalized) return true;
            // A stopped actor may still own source cleanup or child leases
            // even when no guest turn is currently executing.
            if (cell.stopped.get()) return false;
            return !cell.carrierActive
                    && cell.carrierOwnerThread == null
                    && cell.activeTurns == 0
                    && !cell.scheduled.get()
                    && !cell.hasQueuedWorkLocked()
                    && !cell.sourceReceiveSuspended
                    && cell.activeAsyncSendAdmissions == 0
                    && cell.pendingOperations.isEmpty()
                    && cell.lastProcessedUserMessageSequence
                            >= cell.nextUserMessageSequence - 1L
                    && cell.reservedMail.isEmpty();
        }
    }

    /** Graceful stop seals new mail, drains prior admissions, then terminates.
     * Never blocks a carrier: done is resolved after physical finalization. */
    public OresFuture<Void> gracefulStop(ActorRef<?> ref) {
        requireCallerRuntimeAffinity("gracefully stop actors");
        Objects.requireNonNull(ref, "ref");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        requireActorLifecycleAuthority(ref, "gracefulStop");
        ActorCell<?> caller = currentActor.get();
        if (caller != null && caller.kind == ActorKind.UNTRUSTED && !caller.ref.id().equals(ref.id())) {
            throw new SecurityException("untrusted actors cannot stop other actors");
        }
        return stopGracefully(ref);
    }

    private OresFuture<Void> stopGracefully(ActorRef<?> ref) {
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null) return ref.done();
        final OresFuture<Void> barrier;
        final ActorSealedException sealedFailure = new ActorSealedException(ref.id());
        final Runnable failRejectedAsyncSends;
        synchronized (cell.lifecycleLock) {
            if (cell.stopped.get() || cell.finalized || cell.sealing) return ref.done();
            cell.sealLocked();
            cell.draining = true;
            // Fence pending/unborn producers before taking the drain target.
            // They were never admitted and are not part of that watermark.
            failRejectedAsyncSends = cell.sealAsyncSendAdmission(sealedFailure);
            // Reserve a single shutdown waiter even when public observers hit
            // their per-actor quota. Repeated gracefulStop calls reuse ref.done().
            barrier = cell.drainAcceptedMessages(true);
        }
        failRejectedAsyncSends.run();
        barrier.whenCompleteRuntime((ignored, failure) -> {
            if (failure == null) cell.stopWhenStarted();
        });
        cell.schedule();
        return ref.done();
    }

    /** The operator accepts the actor's present code: it is no longer on trial, and keeps no earlier state. */
    void acceptUpgrade(ActorRef<?> ref) {
        requireSupervisorContext("accept an upgrade");
        ActorCell<?> cell = actors.get(ref.id());
        if (cell != null && (cell.ref == ref || cell.ref.generation() == ref.generation())) cell.endTrial(cell.trial);
    }

    /** How many steps have changed the actor's state since its upgrade went on trial, or -1 if it keeps no earlier state. */
    long changesOnTrial(ActorRef<?> ref) {
        ActorCell<?> cell = actors.get(ref.id());
        if (cell == null || cell.ref != ref && cell.ref.generation() != ref.generation()) return -1;
        var onTrial = cell.trial;
        return onTrial == null || onTrial.taken ? -1 : onTrial.changes;
    }

    /**
     * Hot-upgrade one actor incarnation (spec chapter 27, section 3): keep its
     * identity and refs, drain generation N, then switch code, and optionally
     * migrate the heap, on the actor's own turn. Host/supervisor only. The
     * returned Future settles with the outcome; it never fails for a rollback.
     */
    public <M> OresFuture<ActorUpgrade.Result> upgrade(ActorRef<M> ref, ActorUpgrade<M> plan) {
        requireSupervisorContext("hot-upgrade an actor");
        requireCallerRuntimeAffinity("hot-upgrade an actor");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(plan, "plan");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException("ActorRef belongs to a different ActorRuntime");
        }
        @SuppressWarnings("unchecked")
        ActorCell<M> cell = (ActorCell<M>) actors.get(ref.id());
        if (cell == null || cell.ref != ref && cell.ref.generation() != ref.generation()) {
            throw terminated(ref);
        }
        return cell.requestUpgrade(plan);
    }

    @SuppressWarnings("unchecked")
    public <M> void send(ActorRef<M> ref, M message) {
        sendRouted(ref, message, null, null, null);
    }

    /** Whether a message may have been made by another version of the receiving code. */
    public boolean hasSourceVersions() { return sourceVersions; }

    void expectSourceVersions() { sourceVersions = true; }

    /** Package-owned metadata lane: route frames never enter guest payloads.
     * Only a validated host graph may install a frame on an actual mailbox. */
    <M> void sendWithPipelineFrame(
            ActorRef<M> ref, M message,
            ActorPipelineRouteSession.MailFrame pipelineFrame) {
        sendRouted(ref, message, null, pipelineFrame, null);
    }

    // Host calls have no actor kind. A private endpoint in either direction
    // requires an independent snapshot, regardless of the receiver's ledger.
    private static boolean needsPrivateCopy(ActorKind sender, ActorKind receiver) {
        return isPrivateKind(sender) || isPrivateKind(receiver);
    }

    private Object prepareMailboxSnapshot(MailTarget target, Object message, boolean privateCopy) {
        Object prepared = privateCopy ? isolateCopy(message) : freezeForTransport(message);
        // Validate what will actually be delivered, including after backpressure.
        validateMessageGraph(prepared);
        if (target.mailKind() == ActorKind.UNTRUSTED) {
            rejectUntrustedInboundCapabilities(prepared, new IdentityHashMap<>(), 0);
        }
        requireMutexTransport(target, prepared, new IdentityHashMap<>(), 0);
        requireOwnedActorRefs(prepared, new IdentityHashMap<>(), 0);
        if (target.mailKind() == ActorKind.SHARED) {
            requireOwnedSharedHandles(prepared, new IdentityHashMap<>(), 0);
        }
        return prepared;
    }

    @SuppressWarnings("unchecked")
    private <M> void sendRouted(
            ActorRef<M> ref, M message,
            ActorPhysicalHotRouteIngressFence.Permit routePermit,
            ActorPipelineRouteSession.MailFrame pipelineFrame,
            SourceReplyReceipt sourceReply) {
        requireCallerRuntimeAffinity("send messages");
        if (currentActorKind() == ActorKind.UNTRUSTED) {
            throw new SecurityException("untrusted actors cannot send actor messages");
        }
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        Objects.requireNonNull(ref);
        if (!ref.ownedBy(this)) {
            throw new ActorInvalidReferenceException(
                    "ActorRef belongs to a different ActorRuntime");
        }
        ActorCell<M> cell = (ActorCell<M>) actors.get(ref.id());
        if (cell == null || cell.ref != ref || cell.stopped.get()) throw terminated(ref);
        if (pipelineFrame != null) {
            // Independent of the high-level router: no internal caller may
            // attach a valid frame to the wrong mailbox or to a private heap.
            if (cell.kind != ActorKind.SHARED)
                throw new SecurityException(
                        "correlated actor DATA requires a SHARED receiver");
            ActorPipelineRouteSession.verifyMailboxRecipient(pipelineFrame, ref.id());
        }
        synchronized (cell.lifecycleLock) {
            if (sourceReply != null && (cell.kind != ActorKind.SHARED || cell.codeExecutor == null))
                throw new IllegalArgumentException("source request requires a trusted source actor");
            cell.hotRouteIngress.require(routePermit);
            if (cell.stopped.get() || cell.finalized) throw terminated(ref);
            if (cell.sealing) throw new ActorSealedException(ref.id());
            cell.requireHealthyData();
            if (!cell.reserveMailboxSlot()) {
                throw new ActorMailboxFullException(ref.id());
            }
        }
        final boolean privateCopy = needsPrivateCopy(currentActorKind(), cell.kind);
        boolean mailboxSlotTransferred = false;
        try {
        validateMessageGraph(message);
        if (cell.kind == ActorKind.UNTRUSTED) {
            rejectUntrustedInboundCapabilities(message, new IdentityHashMap<>(), 0);
        }
        requireMutexTransport(cell, message, new IdentityHashMap<>(), 0);
        requireOwnedActorRefs(message, new IdentityHashMap<>(), 0);
        long runtimeRemaining = Math.max(0L, policyCeiling.maxHeapBytes() - actorMemoryBytes());
        if (cell.kind == ActorKind.SHARED) {
            requireOwnedSharedHandles(message, new IdentityHashMap<>(), 0);
            long actorRemaining = cell.actorChargeLedger.remaining();
            long allowed = Math.min(actorRemaining, runtimeRemaining);
            try {
                if (privateCopy) {
                    estimatePrivateTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
                } else {
                    estimateSharedTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
                }
            } catch (IllegalStateException tooLarge) {
                throw new IllegalStateException(
                        "shared actor mailbox memory limit exceeded for " + ref.id() + ": " + tooLarge.getMessage(),
                        tooLarge);
            }
        } else {
            long actorRemaining = cell.memorySlice.remainingBytes();
            try {
                estimatePrivateTransportBytes(message, new IdentityHashMap<>(), 0, actorRemaining);
            } catch (IllegalStateException tooLarge) {
                if (cell.stopped.get()) throw terminated(ref); // STOP closed the memory slice meanwhile
                throw new IllegalStateException(
                        "private actor mailbox limit exceeded for " + ref.id() + ": " + tooLarge.getMessage(),
                        tooLarge);
            }
            try {
                estimatePrivateTransportBytes(message, new IdentityHashMap<>(), 0, runtimeRemaining);
            } catch (IllegalStateException aggregateExceeded) {
                throw new IllegalStateException(
                        "private actor aggregate runtime limit exceeded for " + ref.id()
                                + ": " + aggregateExceeded.getMessage(),
                        aggregateExceeded);
            }
        }

        if (closed.get()) throw new IllegalStateException("actor runtime is closed");

        Object prepared = prepareMailboxSnapshot(cell, message, privateCopy);
        Runnable release;
        if (isPrivateKind(cell.kind)) {
            MemoryReservation reservation;
            try {
                reservation = cell.memorySlice.reserveMailbox(prepared);
            } catch (IllegalStateException exceeded) {
                if (cell.stopped.get()) throw terminated(ref);
                throw new IllegalStateException(
                        "private actor mailbox limit exceeded for " + ref.id() + ": " + exceeded.getMessage(),
                        exceeded);
            }
            release = reservation::close;
        } else {
            long bytes = estimateSharedMailboxBytes(prepared, new IdentityHashMap<>(), 0);
            cell.reserveSharedMailbox(bytes);
            release = () -> cell.releaseSharedMailbox(bytes);
        }

        ActorId sender = currentActorId().orElse(null);
        // Mail metadata is outside the transported user object, never frozen,
        // serialized as a guest capability, or given to the actor handler.
        TraceParent mailTrace = tracePropagationEnabled && cell.kind != ActorKind.UNTRUSTED
                ? TaskContext.traceParent() : null;
        ActorCell<?> sending = currentActor.get();
        StepMail held = sending != null && sending.programActor && routePermit == null && pipelineFrame == null
                ? new StepMail(cell, prepared, release, sender, mailTrace, sourceReply) : null;
        MessageEnvelope envelope = null;
        List<OresMutex.Shared<?>> sharedMutexReservations = List.of();
        boolean admitted = false;
        try {
            synchronized (runtimeLifecycleLock) {
                if (closed.get()) throw new IllegalStateException("actor runtime is closed");
                if (cell.kind == ActorKind.SHARED) {
                    sharedMutexReservations = reserveSharedMutexBindings(prepared);
                }
                synchronized (cell.lifecycleLock) {
                    // Revalidate under the publication lock. A host may have
                    // claimed the actor while message transport was freezing
                    // its graph. Such a racing raw send must not publish.
                    cell.hotRouteIngress.require(routePermit);
                    if (cell.stopped.get() || cell.finalized) {
                        throw terminated(ref);
                    }
                    if (cell.sealing) {
                        throw new ActorSealedException(ref.id());
                    }
                    if (cell.forceKillFenced) {
                        throw new IllegalStateException(
                                "actor " + ref.id()
                                        + " is fenced while force cancellation is pending");
                    }
                    cell.requireReadable(prepared, sourceReply);
                    cell.requireHealthyData();
                    if (held != null) {
                        held.mutexes = sharedMutexReservations;
                        cell.reservedMail.add(held);
                        sending.heldMail.add(held);
                        mailboxSlotTransferred = true;
                        admitted = true;
                        return;
                    }
                    long sequence = cell.nextUserMessageSequence;
                    long nextSequence;
                    try {
                        nextSequence = Math.addExact(sequence, 1L);
                    } catch (ArithmeticException exhausted) {
                        throw new IllegalStateException(
                                "actor mailbox sequence exhausted for " + ref.id(),
                                exhausted);
                    }
                    envelope = MessageEnvelope.message(
                            prepared, release, sender, sequence, mailTrace, sourceReply);
                    if (!cell.mailbox.tryWrite(envelope)) {
                        throw new IllegalStateException(
                                "actor mailbox credit/capacity invariant violated for " + ref.id());
                    }
                    cell.nextUserMessageSequence = nextSequence;
                    acceptedWhileEnding();
                    if (pipelineFrame != null) cell.recordPipelineFrameLocked(sequence, pipelineFrame);
                    mailboxSlotTransferred = true;
                    admitted = true;
                    commitSharedMutexBindings(sharedMutexReservations);
                }
            }
        } finally {
            if (!admitted) {
                abortSharedMutexBindings(sharedMutexReservations);
                if (envelope != null) envelope.close();
                else release.run();
            }
        }
        try {
            cell.schedule();
        } catch (RejectedExecutionException postPublicationFailure) {
            if (pipelineFrame == null || !mailboxSlotTransferred) {
                // Preserve ordinary ActorRuntime.send failure behavior.
                throw postPublicationFailure;
            }
            // The routed DATA envelope was ALREADY published before
            // dispatch failed. ActorCell.schedule() seals/stops the actor
            // on rejection, and mailbox cleanup retires its VM-owned
            // correlation frame. Reporting a failed *admission* here would
            // let a supervisor retry and duplicate an already accepted
            // branch. Admission does not promise eventual processing.
        }
        } finally {
            if (!mailboxSlotTransferred) cell.releaseMailboxSlot(false);
        }
    }


    /**
     * Immediate admission probe. Only a full mailbox returns false.
     * No pending writer is registered, no actor carrier is parked, and other
     * errors retain the same typed diagnostics as send().
     */
    public <M> boolean trySend(ActorRef<M> ref, M message) {
        try {
            send(ref, message);
            return true;
        } catch (ActorMailboxFullException full) {
            return false;
        }
    }

    /**
     * Awaitable actor-message admission with bounded producer retention.
     *
     * <p>The fast path is the existing fail-fast send. When the USER mailbox is
     * full, the message is validated and frozen immediately, then at most a
     * bounded number of producer descriptors may wait in actor-owned scheduler
     * state (never in a second message queue). Waiting never parks an Ores
     * scheduler carrier. A released slot is
     * transferred directly to exactly one waiter and remains counted throughout
     * the handoff, preventing a racing synchronous sender from stealing it.</p>
     *
     * <p>Completion acknowledges mailbox admission only. Handler completion is
     * observed with drain/request-reply APIs. Cancelling before slot transfer
     * detaches the waiter and releases all retained payload accounting. Once a
     * slot transfer wins, cancellation cannot roll back an accepted ownership
     * transfer.</p>
     */
    @SuppressWarnings("unchecked")
    public <M> OresFuture<Void> sendAsync(ActorRef<M> ref, M message) {
        return sendAsyncWithPermit(ref, message, null);
    }

    @SuppressWarnings("unchecked")
    private <M> OresFuture<Void> sendAsyncWithPermit(ActorRef<M> ref, M message,
            ActorPhysicalHotRouteIngressFence.Permit routePermit) {
        try {
            sendRouted(ref, message, routePermit, null, null);
            return OresFuture.completed(null);
        } catch (ActorMailboxFullException full) {
            // Full is the only synchronous send failure converted into
            // cooperative backpressure. All authority/type/lifecycle failures
            // retain their existing synchronous diagnostics.
        }

        ActorCell<M> cell = (ActorCell<M>) actors.get(ref.id());
        if (cell == null || cell.ref != ref || cell.stopped.get())
            return OresFuture.failed(terminated(ref));
        // Fast-fail before expensive transport graph snapshot; async waiters
        // which predated route claim are checked again at final publication.
        synchronized (cell.lifecycleLock) {
            cell.hotRouteIngress.require(routePermit);
        }
        if (currentActor.get() == cell) {
            return OresFuture.failed(new ActorSendWouldDeadlockException(ref.id()));
        }

        // Bound the entire pre-publication cohort before any potentially
        // expensive graph validation/estimation or transport copy. Otherwise
        // arbitrarily many callers could consume CPU traversing large graphs
        // before the advertised producer-admission cap took effect.
        final ActorCell<M>.AsyncSendAdmissionLoan sendLoan;
        try {
            sendLoan = cell.acquireAsyncSendAdmissionLoan();
        } catch (Throwable failure) {
            return OresFuture.failed(failure);
        }

        final boolean privateCopy = needsPrivateCopy(currentActorKind(), cell.kind);
        // Snapshot ownership at call time. A producer must not mutate an object
        // graph after requesting an async send and thereby change what is
        // eventually admitted.
        try {
            validateMessageGraph(message);
            if (cell.kind == ActorKind.UNTRUSTED) {
                rejectUntrustedInboundCapabilities(message, new IdentityHashMap<>(), 0);
            }
            requireMutexTransport(cell, message, new IdentityHashMap<>(), 0);
            requireOwnedActorRefs(message, new IdentityHashMap<>(), 0);
            long runtimeRemaining =
                    Math.max(0L, policyCeiling.maxHeapBytes() - actorMemoryBytes());
            if (cell.kind == ActorKind.SHARED) {
                requireOwnedSharedHandles(message, new IdentityHashMap<>(), 0);
                long actorRemaining = cell.actorChargeLedger.remaining();
                long allowed = Math.min(actorRemaining, runtimeRemaining);
                try {
                    if (privateCopy) {
                        estimatePrivateTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
                    } else {
                        estimateSharedTransportBytes(message, new IdentityHashMap<>(), 0, allowed);
                    }
                } catch (IllegalStateException tooLarge) {
                    sendLoan.close();
                    return OresFuture.failed(new IllegalStateException(
                            "shared actor mailbox memory limit exceeded for " + ref.id()
                                    + ": " + tooLarge.getMessage(),
                            tooLarge));
                }
            } else {
                long actorRemaining = cell.memorySlice.remainingBytes();
                try {
                    estimatePrivateTransportBytes(
                            message, new IdentityHashMap<>(), 0, actorRemaining);
                    estimatePrivateTransportBytes(
                            message, new IdentityHashMap<>(), 0, runtimeRemaining);
                } catch (IllegalStateException tooLarge) {
                    sendLoan.close();
                    if (cell.stopped.get()) return OresFuture.failed(terminated(ref));
                    return OresFuture.failed(new IllegalStateException(
                            "private actor mailbox memory limit exceeded for " + ref.id()
                                    + ": " + tooLarge.getMessage(),
                            tooLarge));
                }
            }
        } catch (RuntimeException | Error failure) {
            sendLoan.close();
            throw failure;
        }

        final Object prepared;
        try {
            prepared = prepareMailboxSnapshot(cell, message, privateCopy);
        } catch (Throwable failure) {
            sendLoan.close();
            return OresFuture.failed(failure);
        }

        final Runnable rawRelease;
        try {
            if (isPrivateKind(cell.kind)) {
                MemoryReservation reservation = cell.memorySlice.reserveMailbox(prepared);
                rawRelease = reservation::close;
            } else {
                long bytes = estimateSharedMailboxBytes(
                        prepared, new IdentityHashMap<>(), 0);
                cell.reserveSharedMailbox(bytes);
                rawRelease = () -> cell.releaseSharedMailbox(bytes);
            }
        } catch (Throwable failure) {
            sendLoan.close();
            return OresFuture.failed(failure instanceof IllegalStateException && cell.stopped.get()
                    ? terminated(ref) : failure);
        }

        AtomicBoolean payloadReleased = new AtomicBoolean();
        Runnable releaseOnce = () -> {
            if (payloadReleased.compareAndSet(false, true)) rawRelease.run();
        };
        ActorId sender = currentActorId().orElse(null);
        // Capture before the asynchronous mailbox credit waiter. A callback
        // may run on another thread long after the sender's context changes.
        final TraceParent mailTrace =
                tracePropagationEnabled && cell.kind != ActorKind.UNTRUSTED
                        ? TaskContext.traceParent() : null;

        final OresFuture<Boolean> slot;
        try {
            slot = cell.reserveOrAwaitMailboxSlot();
        } catch (Throwable registrationFailure) {
            releaseOnce.run();
            sendLoan.close();
            return OresFuture.failed(registrationFailure);
        }

        // WAITING -> COMMITTING makes admission irrevocable.
        // WAITING -> TERMINAL is cancellation/failure before slot transfer.
        final int WAITING = 0;
        final int COMMITTING = 1;
        final int TERMINAL = 2;
        AtomicInteger state = new AtomicInteger(WAITING);

        AtomicBoolean slotCancellationInProgress = new AtomicBoolean();
        Object cancellationLinearizationLock = new Object();
        OresFuture<Void> result = new OresFuture<>(
                () -> {
                    synchronized (cancellationLinearizationLock) {
                        if (state.get() != WAITING) return false;
                        slotCancellationInProgress.set(true);
                        final boolean waiterWithdrawn;
                        try {
                            waiterWithdrawn = slot.cancel(false);
                        } finally {
                            slotCancellationInProgress.set(false);
                        }
                        if (!waiterWithdrawn) return false;
                        if (!state.compareAndSet(WAITING, TERMINAL)) {
                            throw new IllegalStateException(
                                    "async-send cancellation withdrew waiter after wrapper state advanced");
                        }
                        releaseOnce.run();
                        sendLoan.close();
                        return true;
                    }
                },
                () -> { });

        slot.whenCompleteRuntime((ignored, slotFailure) -> {
            // slot.cancel(false) invokes runtime waiters synchronously after
            // revoking the waiter. The wrapper-cancellation path owns cleanup
            // in that one case; every other settlement is handled below.
            if (slotCancellationInProgress.get() && slot.isCancelled()) return;

            if (slotFailure != null) {
                if (!state.compareAndSet(WAITING, TERMINAL)) {
                    releaseOnce.run();
                    sendLoan.close();
                    return;
                }
                releaseOnce.run();
                sendLoan.close();
                result.failFromRuntime(OresFuture.unwrap(slotFailure));
                return;
            }

            if (!state.compareAndSet(WAITING, COMMITTING)) {
                // Cancellation won after the rendezvous consumed a transferred
                // slot but before this callback claimed it. Return that slot.
                cell.releaseMailboxSlot(false);
                sendLoan.close();
                return;
            }

            MessageEnvelope envelope = null;
            List<OresMutex.Shared<?>> sharedMutexReservations = List.of();
            boolean admitted = false;
            try {
                synchronized (runtimeLifecycleLock) {
                    if (closed.get()) {
                        throw new IllegalStateException("actor runtime is closed");
                    }
                    if (cell.kind == ActorKind.SHARED) {
                        sharedMutexReservations = reserveSharedMutexBindings(prepared);
                    }
                    synchronized (cell.lifecycleLock) {
                        // Async producers may have waited before the physical
                        // actor was enrolled; never bypass the new route.
                        cell.hotRouteIngress.require(routePermit);
                        if (cell.stopped.get() || cell.finalized) throw terminated(ref);
                        if (cell.sealing) throw new ActorSealedException(ref.id());
                        if (cell.forceKillFenced) {
                            throw new IllegalStateException(
                                    "actor " + ref.id()
                                            + " is fenced while force cancellation is pending");
                        }
                        cell.requireReadable(prepared, null);
                        cell.requireHealthyData();
                        cell.validateTransferredMailboxSlot();
                        long sequence = cell.nextUserMessageSequence;
                        long nextSequence;
                        try {
                            nextSequence = Math.addExact(sequence, 1L);
                        } catch (ArithmeticException exhausted) {
                            throw new IllegalStateException(
                                    "actor mailbox sequence exhausted for " + ref.id(),
                                    exhausted);
                        }
                        envelope = MessageEnvelope.message(
                                prepared, releaseOnce, sender, sequence, mailTrace);
                        if (!cell.mailbox.tryWrite(envelope)) {
                            throw new IllegalStateException(
                                    "transferred actor mailbox slot was not physically writable for "
                                            + ref.id());
                        }
                        cell.nextUserMessageSequence = nextSequence;
                    acceptedWhileEnding();
                        admitted = true;
                        commitSharedMutexBindings(sharedMutexReservations);
                    }
                }
                cell.schedule();
                sendLoan.close();
                result.completeFromRuntime(null);
            } catch (Throwable failure) {
                if (!admitted) {
                    abortSharedMutexBindings(sharedMutexReservations);
                    if (envelope != null) envelope.close();
                    else releaseOnce.run();
                    // The transferred slot remained counted for this producer.
                    // Failure before mailbox admission must release or hand it
                    // to the next bounded producer.
                    cell.releaseMailboxSlot(false);
                }
                sendLoan.close();
                result.failFromRuntime(failure);
            } finally {
                state.set(TERMINAL);
            }
        });

        return result;
    }

    /**
     * Actor cancellation/quota checkpoint used at compiler-injected VM
     * safepoints.
     *
     * <p>This method deliberately does <strong>not</strong> call
     * {@link Thread#yield()} and does not claim to suspend the actor. An OS
     * thread scheduling hint cannot preserve an Ores continuation and does not
     * release the actor's logical turn. Resumable preemption is represented
     * explicitly by {@link OresScheduler.Cooperate} from a heap-owned
     * {@link OresScheduler.Task} state machine.</p>
     *
     * <p>Therefore a source line is never a preemption boundary. A caller that
     * is not continuation-lowered may only observe cancellation/quota checks at
     * this point; it must keep running until a real resumable boundary.</p>
     */
    public void schedulerSafepoint() {
        if (closed.get()) throw new ActorCancellationSignal("actor runtime is closing");
        ActorCell<?> cell = currentActor.get();
        if (cell != null && cell.watchdogLease != null) {
            cell.watchdogLease.checkpoint();
        }
        if (cell != null && cell.stopped.get() && !cell.endRequested
                // tear_down may loop too, until something ends it by force.
                && !(cell.gracefulTeardownActive && !cell.gracefulTeardownRevoked)
                && !(cell.sourceStopCleanupActive
                        && OresScheduler.cancellationCleanupTurn())) {
            // An authenticated SourceTask unwind continues to need the
            // compiler's ordinary safepoints, but STOP may never resurrect
            // user mail, fresh tasks, or an arbitrary guest continuation.
            throw new ActorCancellationSignal("actor execution stopped");
        }
        if (cell != null && cell.kind == ActorKind.UNTRUSTED) {
            UntrustedLogicalQuota logicalQuota = CURRENT_UNTRUSTED_QUOTA.get();
            if (logicalQuota != null) {
                if (!logicalQuota.ownedBy(this, cell.ref.id())) {
                    throw new SecurityException(
                            "untrusted source-task quota escaped its actor");
                }
                logicalQuota.chargeSafepoint();
                return;
            }
            // Once a logical cohort exists, an unrelated synchronous mailbox
            // turn cannot consume a fresh physical quota in parallel. The
            // compiler must run its continuation within the owning task or
            // wait until that cohort is fully retired.
            if (cell.activeUntrustedSourceQuota != null) {
                throw new SecurityException(
                        "untrusted actor safepoint outside active logical source-task quota");
            }
            cell.untrustedSafepoints++;
            if (--cell.untrustedFuelRemaining < 0) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.FUEL,
                        "untrusted actor exhausted its execution fuel");
            }
            long wallBudget = cell.policy.maxWallTime().toNanos();
            if (System.nanoTime() - cell.turnStartedWallNanos > wallBudget) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.WALL_TIME,
                        "untrusted actor exceeded its wall-time budget");
            }
            long cpuNow = currentThreadCpuNanos();
            if (cpuNow >= 0 && cell.turnStartedCpuNanos >= 0
                    && cpuNow - cell.turnStartedCpuNanos > wallBudget) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.CPU_TIME,
                        "untrusted actor exceeded its CPU-time budget");
            }
        }

        // Carrier identity is not actor identity. Carrier interruption/yield is
        // never actor cancellation or actor preemption. Structured cancellation
        // is represented by ActorCell/runtime state above. Non-cooperative
        // untrusted termination belongs to the host-owned revocable isolate
        // boundary used by FORCE_ISOLATED.
    }

    private static long currentThreadCpuNanos() {
        if (!THREAD_MX_BEAN.isCurrentThreadCpuTimeSupported()
                || !THREAD_MX_BEAN.isThreadCpuTimeEnabled()) {
            return -1L;
        }
        return THREAD_MX_BEAN.getCurrentThreadCpuTime();
    }

    /**
     * Resource debt belongs to one logical UNTRUSTED source task tree.
     * No physical carrier identity, await, or cooperate may reinitialize it.
     *
     * <p>All segments run under the owning actor's single-writer mailbox lease.
     * A second simultaneous segment is rejected rather than racing accounting.
     * CPU use is accumulated per carrier segment; comparing CPU readings from
     * two different carrier threads directly is invalid.</p>
     */
    static final class UntrustedLogicalQuota {
        private final ActorRuntime ownerRuntime;
        private final ActorId ownerActor;
        private final long wallBudgetNanos;
        private final long startedNanos;
        private final LongSupplier wallClock;
        private final LongSupplier cpuClock;
        private long fuelRemaining;
        private final LogicalCpuBudget cpuDebt;
        private long segmentCpuStarted = -1L;
        // Identity, not just an active bit: a foreign carrier must not
        // sample its unrelated CPU clock or release the current segment.
        private Thread segmentCarrier;

        // Test-only deterministic constructor; production always binds owner.
        UntrustedLogicalQuota(
                long wallBudgetNanos,
                long fuelRemaining,
                long startedNanos,
                long initialCpuNanos,
                LongSupplier wallClock,
                LongSupplier cpuClock) {
            this(null, null, wallBudgetNanos, fuelRemaining, startedNanos,
                    initialCpuNanos, wallClock, cpuClock);
        }

        UntrustedLogicalQuota(
                ActorRuntime ownerRuntime,
                ActorId ownerActor,
                long wallBudgetNanos,
                long fuelRemaining,
                long startedNanos,
                long initialCpuNanos,
                LongSupplier wallClock,
                LongSupplier cpuClock) {
            if (wallBudgetNanos <= 0 || fuelRemaining < 0 || initialCpuNanos < 0) {
                throw new IllegalArgumentException("invalid untrusted logical quota");
            }
            this.ownerRuntime = ownerRuntime;
            this.ownerActor = ownerActor;
            this.wallBudgetNanos = wallBudgetNanos;
            this.fuelRemaining = fuelRemaining;
            this.startedNanos = startedNanos;
            this.cpuDebt = new LogicalCpuBudget(wallBudgetNanos, initialCpuNanos);
            this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
            this.cpuClock = Objects.requireNonNull(cpuClock, "cpuClock");
        }

        boolean ownedBy(ActorRuntime runtime, ActorId actor) {
            return ownerRuntime == runtime && Objects.equals(ownerActor, actor);
        }

        /** Remaining cohort wall time, including elapsed suspended time. */
        synchronized long remainingWallNanos() {
            long elapsed = wallClock.getAsLong() - startedNanos;
            // Overflow, an already-expired quota or a late child all expire
            // immediately. Never create another full budget for a child.
            if (elapsed < 0 || elapsed >= wallBudgetNanos) return 0L;
            return wallBudgetNanos - elapsed;
        }

        synchronized void enter() {
            if (ownerRuntime != null) {
                ActorExecutionContext context = CURRENT_ACTOR_EXECUTION.get();
                if (context == null || context.runtime() != ownerRuntime
                        || !context.actorId().equals(ownerActor)) {
                    throw new SecurityException(
                            "untrusted source-task quota entered outside its actor");
                }
            }
            if (segmentCarrier != null) {
                throw new IllegalStateException(
                        "untrusted task tried overlapping carrier segments");
            }
            segmentCpuStarted = cpuClock.getAsLong();
            segmentCarrier = Thread.currentThread();
        }

        synchronized void chargeSafepoint() {
            requireActive();
            if (fuelRemaining == 0L) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.FUEL,
                        "untrusted logical task exhausted execution fuel");
            }
            fuelRemaining--;
            check();
        }

        synchronized void check() {
            requireActive();
            long elapsed = wallClock.getAsLong() - startedNanos;
            // Fail closed on a monotonic clock overflow instead of treating
            // overflow as a new unspent deadline.
            if (elapsed < 0 || elapsed > wallBudgetNanos) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.WALL_TIME,
                        "untrusted logical task exceeded wall-time budget");
            }
            if (cpuBudgetExceeded()) {
                throw new UntrustedActorQuotaExceededException(
                        UntrustedActorQuotaExceededException.Resource.CPU_TIME,
                        "untrusted logical task exceeded CPU-time budget");
            }
        }

        synchronized void leave() {
            requireActive();
            try {
                long now = cpuClock.getAsLong();
                if (segmentCpuStarted >= 0 && now >= segmentCpuStarted) {
                    cpuDebt.charge(now - segmentCpuStarted);
                }
            } finally {
                // Even an unexpected JVM CPU-counter failure must not strand
                // the quota's execution lease on the old carrier.
                segmentCpuStarted = -1L;
                segmentCarrier = null;
            }
        }

        private boolean cpuBudgetExceeded() {
            long current = cpuClock.getAsLong();
            if (segmentCpuStarted < 0 || current < segmentCpuStarted) {
                // CPU clock unavailable: preserve settled debt; fuel/wall still enforced.
                return cpuDebt.exceedsWithPending(0);
            }
            return cpuDebt.exceedsWithPending(current - segmentCpuStarted);
        }

        private void requireActive() {
            if (segmentCarrier != Thread.currentThread()) {
                throw new IllegalStateException(
                        "untrusted logical quota used outside its owning carrier segment");
            }
        }

    }

    private static long untrustedFuelBudget(IsolatePolicy policy) {
        long millis = Math.max(1L, policy.maxWallTime().toMillis());
        try {
            return Math.max(
                    UNTRUSTED_MIN_FUEL,
                    Math.multiplyExact(millis, UNTRUSTED_FUEL_PER_MILLI));
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    static final class ActorGroupEventReservation implements AutoCloseable {
        private final AtomicReference<ActorRuntime> owner;
        private final long bytes;

        private ActorGroupEventReservation(ActorRuntime owner, long bytes) {
            this.owner = new AtomicReference<>(Objects.requireNonNull(owner, "owner"));
            if (bytes < 0) throw new IllegalArgumentException("bytes cannot be negative");
            this.bytes = bytes;
        }

        long bytes() { return bytes; }

        @Override
        public void close() {
            ActorRuntime runtime = owner.getAndSet(null);
            if (runtime != null) runtime.releaseSharedRuntimeBytes(bytes);
        }
    }

    record FrozenActorGroupEventPayload(
            Object value,
            ActorGroupEventReservation reservation) {
        FrozenActorGroupEventPayload {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(reservation, "reservation");
        }
    }

    /**
     * Freeze a data-only ActorGroup event payload once and reserve its retained
     * bus memory against the same OresVM aggregate budget used by actor
     * mailboxes/shared runtime state. A bounded preflight runs before the deep
     * copy so an oversized publication cannot allocate its full immutable copy
     * before policy admission.
     */
    FrozenActorGroupEventPayload freezeActorGroupEventPayload(Object value) {
        requireCallerRuntimeAffinity("publish ActorGroup event payloads");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        Objects.requireNonNull(value, "Oreslang events cannot carry null; use Option<T>");

        validateMessageGraph(value);
        rejectDataFreezeCapabilities(value, new IdentityHashMap<>(), 0);

        IsolatePolicy caller = currentActorPolicy();
        long senderLimit =
                caller == null ? policyCeiling.maxHeapBytes() : caller.maxHeapBytes();
        long runtimeRemaining =
                Math.max(0L, policyCeiling.maxHeapBytes() - actorMemoryBytes());
        long preflightLimit = Math.min(senderLimit, runtimeRemaining);
        long estimatedBytes = estimateFrozenBytes(value);
        if (estimatedBytes > preflightLimit) {
            throw new IllegalStateException(
                    "ActorGroup event payload exceeds available memory policy: estimated="
                            + estimatedBytes + " senderLimit=" + senderLimit
                            + " runtimeRemaining=" + runtimeRemaining);
        }

        Object frozen = freeze(value);
        long bytes = estimateFrozenBytes(frozen);
        if (bytes > senderLimit) {
            throw new IllegalStateException(
                    "ActorGroup event payload exceeds sender memory policy: bytes="
                            + bytes + " limit=" + senderLimit);
        }

        reserveSharedRuntimeBytes(bytes, "ActorGroup event payload");
        return new FrozenActorGroupEventPayload(
                frozen,
                new ActorGroupEventReservation(this, bytes));
    }

    @SuppressWarnings("unchecked")
    public <T> Shared<T> shareReadonly(T value) {
        requireCallerRuntimeAffinity("share readonly values");
        if (closed.get()) throw new IllegalStateException("actor runtime is closed");
        IsolatePolicy callerPolicy = currentActorPolicy();
        if (callerPolicy != null) {
            callerPolicy.require(IsolatePolicy.Capability.ACTOR_SHARE_READONLY, "shareReadonly");
        } else {
            policyCeiling.require(IsolatePolicy.Capability.ACTOR_SHARE_READONLY, "shareReadonly");
        }
        rejectPrivateActorSharedMemoryAccess("shareReadonly");
        requireOwnedSharedHandles(value, new IdentityHashMap<>(), 0);
        Object frozen = freeze(value);
        rejectSharedMutableHandles(frozen, new IdentityHashMap<>(), 0);
        long bytes = estimateFrozenBytes(frozen);
        reserveSharedRuntimeBytes(bytes, "shared readonly value");
        Shared<T> shared = new Shared<>((T) frozen, bytes);
        sharedValues.add(shared);
        if (closed.get()) {
            shared.closeFromRuntime();
            throw new IllegalStateException("actor runtime is closed");
        }
        return shared;
    }

    private void requireMutexTransport(
            MailTarget target,
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)
                || value instanceof ActorRuntime.ActorRef<?> || holdsActorRefs(value)) return;
        // Raw ActorGroup join authority belongs to the CONTROL plane. Keep
        // this transport-specific walker fail-closed on its own so a future
        // validation-order refactor cannot reopen DATA capability transport.
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof ChannelRuntime.Channel<?>
                || value instanceof ChannelRuntime.ReadChannel<?>
                || value instanceof ChannelRuntime.WriteChannel<?>
                || value instanceof ChannelRuntime.SelectCase
                || value instanceof ChannelRuntime.SelectSet
                || value instanceof ChannelRuntime.SelectPlan
                || value instanceof ChannelRuntime.DynamicSelectPlan<?>) {
            throw new IllegalArgumentException(
                    "Channel/SelectSet capabilities are execution-domain local and cannot cross actor mailboxes; "
                            + "send data through ActorRef/mailbox transport instead");
        }
        if (value instanceof OresMutex.Local<?>) {
            throw new IllegalArgumentException("Mutex<T> is actor-local state and cannot cross actor mailboxes");
        }
        if (value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("MutexGuard<T> is lexical and cannot cross actor mailboxes");
        }
        if (value instanceof OresMutex.Shared<?> sharedMutex) {
            if (target.mailKind() != ActorKind.SHARED) {
                throw new SecurityException("private actors cannot receive SharedMutex<T>");
            }
            ActorKind senderKind = currentActorKind();
            if (senderKind != null && isPrivateKind(senderKind)) {
                throw new SecurityException("private actors cannot send SharedMutex<T>");
            }
            IsolatePolicy senderPolicy = currentActorPolicy();
            if (senderPolicy != null) {
                senderPolicy.require(IsolatePolicy.Capability.SHARED_MEMORY, "SharedMutex actor send");
            } else {
                policyCeiling.require(IsolatePolicy.Capability.SHARED_MEMORY, "SharedMutex host send");
            }
            target.mailPolicy().require(IsolatePolicy.Capability.SHARED_MEMORY, "SharedMutex actor receive");
            sharedMutex.inspectForTransport(payload ->
                    requireSharedMutexPayloadSafe(
                            payload,
                            new IdentityHashMap<>(),
                            depth + 1));
            return;
        }
        if (value instanceof Shared<?> shared) {
            requireMutexTransport(target, shared.value(), visiting, depth + 1);
            return;
        }
        if (value instanceof SyncCell<?>) return;
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) requireMutexTransport(target, item, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) requireMutexTransport(target, item, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    requireMutexTransport(target, entry.getKey(), visiting, depth + 1);
                    requireMutexTransport(target, entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    requireMutexTransport(target, Array.get(value, i), visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private void requireSharedMutexPayloadSafe(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)) return;
        if (holdsActorRefs(value)) {
            for (ActorRuntime.ActorRef<?> ref : ((NominalEnumValue) value).actorRefs())
                requireSharedMutexPayloadSafe(ref, visiting, depth + 1);
            return;
        }

        // SharedMutex payload inspection is an independent DATA authorization
        // boundary. Do not rely on requireOwnedActorRefs() running later.
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }

        if (value instanceof ActorRuntime.ActorRef<?> ref) {
            if (!ref.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "SharedMutex payload contains ActorRef from another ActorRuntime");
            }
            return;
        }
        if (value instanceof Shared<?> shared) {
            if (!shared.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "SharedMutex payload contains Shared value from another ActorRuntime");
            }
            requireSharedMutexPayloadSafe(shared.value(), visiting, depth + 1);
            return;
        }
        if (value instanceof OresMutex.Shared<?>) {
            throw new IllegalArgumentException(
                    "SharedMutex payload cannot contain another SharedMutex; nested shared locks are not transport-safe until recursive lock-order semantics are defined");
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException(
                    "SharedMutex payload cannot contain actor-local mutex state");
        }
        if (value instanceof SyncCell<?>) {
            throw new IllegalArgumentException(
                    "SharedMutex payload cannot contain SyncCell writable shared state");
        }
        if (value instanceof java.util.concurrent.CompletionStage<?>) {
            throw new IllegalArgumentException(
                    "SharedMutex payload cannot contain pending/asynchronous computation state");
        }

        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic SharedMutex payload is not runtime-shared-safe");
        }
        try {
            if (value instanceof OresMutex.SharedState aggregate) {
                for (Object child : aggregate.sharedStateChildren()) {
                    requireSharedMutexPayloadSafe(child, visiting, depth + 1);
                }
                return;
            }
            if (value instanceof List<?> list) {
                for (Object item : list) requireSharedMutexPayloadSafe(item, visiting, depth + 1);
                return;
            }
            if (value instanceof Set<?> set) {
                for (Object item : set) requireSharedMutexPayloadSafe(item, visiting, depth + 1);
                return;
            }
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    requireSharedMutexPayloadSafe(entry.getKey(), visiting, depth + 1);
                    requireSharedMutexPayloadSafe(entry.getValue(), visiting, depth + 1);
                }
                return;
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    requireSharedMutexPayloadSafe(Array.get(value, i), visiting, depth + 1);
                }
                return;
            }
            throw new IllegalArgumentException(
                    "SharedMutex payload contains opaque host value of type "
                            + value.getClass().getName());
        } finally {
            visiting.remove(value);
        }
    }

    private void requireOwnedActorRefs(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)) return;
        if (holdsActorRefs(value)) {
            for (ActorRuntime.ActorRef<?> ref : ((NominalEnumValue) value).actorRefs())
                requireOwnedActorRefs(ref, visiting, depth + 1);
            return;
        }
        if (value instanceof ActorRuntime.ActorRef<?> ref) {
            if (!ref.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "ActorRef belongs to a different ActorRuntime; cross-runtime actor channels require an explicit bridge");
            }
            return;
        }
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof Shared<?> shared) {
            requireOwnedActorRefs(shared.value(), visiting, depth + 1);
            return;
        }
        if (value instanceof SyncCell<?>) return;
        if (value instanceof OresMutex.Shared<?> sharedMutex) {
            requireOwnedActorRefs(sharedMutex.transportValue(), visiting, depth + 1);
            return;
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross actor boundaries");
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) requireOwnedActorRefs(item, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) requireOwnedActorRefs(item, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    requireOwnedActorRefs(entry.getKey(), visiting, depth + 1);
                    requireOwnedActorRefs(entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    requireOwnedActorRefs(Array.get(value, i), visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private void requireOwnedSharedHandles(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)) return;
        if (holdsActorRefs(value)) {
            for (ActorRuntime.ActorRef<?> ref : ((NominalEnumValue) value).actorRefs())
                requireOwnedSharedHandles(ref, visiting, depth + 1);
            return;
        }
        if (value instanceof ActorRuntime.ActorRef<?> ref) {
            if (!ref.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "ActorRef belongs to a different ActorRuntime; cross-runtime actor channels require an explicit bridge");
            }
            return;
        }
        // Defense in depth: this walker is used only for SHARED transport,
        // and must reject raw manager/CONTROL authority even if an upstream
        // sender-ownership validation is later reordered or refactored.
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof Shared<?> shared) {
            if (!shared.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "Shared value belongs to a different ActorRuntime; copy/freeze it into the destination runtime");
            }
            shared.value();
            return;
        }
        if (value instanceof SyncCell<?> cell) {
            if (!cell.ownedBy(this)) {
                throw new IllegalArgumentException(
                        "SyncCell belongs to a different ActorRuntime and cannot cross shared-memory domains");
            }
            if (cell.closed()) throw new IllegalArgumentException("SyncCell is closed");
            return;
        }
        if (value instanceof OresMutex.Shared<?>) {
            // Runtime affinity is reserved atomically immediately before mailbox admission.
            return;
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross shared-memory domains");
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) requireOwnedSharedHandles(item, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) requireOwnedSharedHandles(item, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    requireOwnedSharedHandles(entry.getKey(), visiting, depth + 1);
                    requireOwnedSharedHandles(entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    requireOwnedSharedHandles(Array.get(value, i), visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private List<OresMutex.Shared<?>> reserveSharedMutexBindings(Object value) {
        Set<OresMutex.Shared<?>> unique = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        collectSharedMutexes(value, unique, new IdentityHashMap<>(), 0);

        List<OresMutex.Shared<?>> reserved = new ArrayList<>(unique.size());
        try {
            for (OresMutex.Shared<?> mutex : unique) {
                if (!mutex.reserveRuntimePublication(this)) {
                    throw new IllegalArgumentException(
                            "SharedMutex may cross actor mailboxes only within its owning ActorRuntime");
                }
                reserved.add(mutex);
            }
            return List.copyOf(reserved);
        } catch (RuntimeException | Error failure) {
            abortSharedMutexBindings(reserved);
            throw failure;
        }
    }

    private static void collectSharedMutexes(
            Object value,
            Set<OresMutex.Shared<?>> out,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)
                || value instanceof ActorRuntime.ActorRef<?> || holdsActorRefs(value)
                || value instanceof SyncCell<?>) return;
        if (value instanceof OresMutex.Shared<?> sharedMutex) {
            if (!out.add(sharedMutex)) return;
            if (visiting.put(value, Boolean.TRUE) != null) return;
            try {
                collectSharedMutexes(
                        sharedMutex.transportValue(),
                        out,
                        visiting,
                        depth + 1);
            } finally {
                visiting.remove(value);
            }
            return;
        }
        if (value instanceof Shared<?> shared) {
            collectSharedMutexes(shared.value(), out, visiting, depth + 1);
            return;
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) return;
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) collectSharedMutexes(item, out, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) collectSharedMutexes(item, out, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    collectSharedMutexes(entry.getKey(), out, visiting, depth + 1);
                    collectSharedMutexes(entry.getValue(), out, visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    collectSharedMutexes(Array.get(value, i), out, visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private void commitSharedMutexBindings(List<OresMutex.Shared<?>> reservations) {
        for (OresMutex.Shared<?> mutex : reservations) {
            mutex.commitRuntimePublication(this);
        }
    }

    private void abortSharedMutexBindings(List<OresMutex.Shared<?>> reservations) {
        for (int i = reservations.size() - 1; i >= 0; i--) {
            reservations.get(i).abortRuntimePublication(this);
        }
    }

    private static void rejectUntrustedInboundCapabilities(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value instanceof OresEnumSymbol || value instanceof NominalEnumValue) {
            // A nominal declaration is data, not tenant-scoped export authority.
            throw new SecurityException("enum Symbol has no untrusted export authorization");
        }
        if (value instanceof OresSymbol symbol && !symbol.publicToUntrustedCoreV1()) {
            // Check every nested key and value before admitting untrusted mailbox data.
            throw new SecurityException("Symbol is not visible to untrusted actor");
        }
        if (value instanceof OresKeyedMap<?, ?>) {
            throw new SecurityException(
                    "typed Map values are mutable runtime objects and cannot cross an untrusted actor boundary");
        }
        if (value == null || isScalar(value)) return;
        if (value instanceof ActorRuntime.ActorRef<?>
                || value instanceof ActorRuntime.ActorGroupJoinCapability
                || value instanceof Shared<?>
                || value instanceof SyncCell<?>
                || value instanceof OresMutex.Lock<?>
                || value instanceof OresMutex.Guard<?>) {
            throw new SecurityException(
                    "untrusted actors accept data-only messages; live capabilities are forbidden");
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException(
                    "cyclic values cannot cross an untrusted actor boundary");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    rejectUntrustedInboundCapabilities(item, visiting, depth + 1);
                }
            } else if (value instanceof Set<?> set) {
                for (Object item : set) {
                    rejectUntrustedInboundCapabilities(item, visiting, depth + 1);
                }
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    rejectUntrustedInboundCapabilities(entry.getKey(), visiting, depth + 1);
                    rejectUntrustedInboundCapabilities(entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = java.lang.reflect.Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    rejectUntrustedInboundCapabilities(
                            java.lang.reflect.Array.get(value, i), visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private static void rejectSharedMutableHandles(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value) || value instanceof ActorRuntime.ActorRef<?>
                || holdsActorRefs(value)) return;
        if (value instanceof ActorRuntime.ActorHandle<?>
                || value instanceof ActorRuntime.ActorControlHandle
                || value instanceof ActorRuntime.ContinuationTarget
                || value instanceof ChannelRuntime.Channel<?>
                || value instanceof ChannelRuntime.ReadChannel<?>
                || value instanceof ChannelRuntime.WriteChannel<?>) {
            throw new SecurityException(
                    "execution-domain local capabilities cannot be wrapped as Shared");
        }
        if (value instanceof ActorRuntime.SyncCell<?>) {
            throw new IllegalArgumentException("SyncCell is mutable shared state and cannot be wrapped as Shared");
        }
        if (value instanceof OresMutex.Shared<?>) {
            throw new IllegalArgumentException("SharedMutex is mutable shared state and cannot be wrapped as Shared");
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot be wrapped as Shared");
        }
        if (value instanceof Shared<?> shared) {
            shared.value();
            return;
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot be shared read-only");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) rejectSharedMutableHandles(item, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) rejectSharedMutableHandles(item, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    rejectSharedMutableHandles(entry.getKey(), visiting, depth + 1);
                    rejectSharedMutableHandles(entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    rejectSharedMutableHandles(Array.get(value, i), visiting, depth + 1);
                }
            } else {
                throw new IllegalArgumentException("value of type " + value.getClass().getName()
                        + " is not a runtime-owned immutable actor value");
            }
        } finally {
            visiting.remove(value);
        }
    }

    private static void validateMessageGraph(Object value) {
        validateMessageGraph(value, new IdentityHashMap<>(), 0, new long[]{0L});
    }

    private static void validateMessageGraph(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth,
            long[] nodes) {
        requireGraphDepth(depth);
        if (++nodes[0] > MAX_MESSAGE_GRAPH_NODES) {
            throw new IllegalArgumentException(
                    "actor message graph exceeds maximum node count " + MAX_MESSAGE_GRAPH_NODES);
        }
        if (value instanceof ActorRuntime.ActorHandle<?>
                || value instanceof ActorRuntime.ActorControlHandle
                || value instanceof ActorRuntime.ContinuationTarget) {
            throw new SecurityException(
                    "actor lifecycle capabilities are execution-domain local and cannot cross actor mailboxes");
        }
        if (value instanceof ActorRuntime.ActorGroup
                || value instanceof ActorEventBus
                || value instanceof ActorEventBus.Subscription<?>
                || value instanceof ChannelRuntime.SelectSet
                || value instanceof ChannelRuntime.SelectCase
                || value instanceof ChannelRuntime.SelectPlan
                || value instanceof ChannelRuntime.DynamicSelectPlan<?>) {
            throw new SecurityException(
                    "runtime coordination handles are execution-domain local and cannot cross actor mailboxes");
        }
        if (value instanceof ChannelRuntime.Channel<?>
                || value instanceof ChannelRuntime.ReadChannel<?>
                || value instanceof ChannelRuntime.WriteChannel<?>) {
            throw new IllegalArgumentException(
                    "channel capability is execution-domain local and cannot cross actor mailboxes");
        }
        if (value instanceof OresKeyedMap<?, ?>) {
            throw new IllegalArgumentException(
                    "typed Map values cannot cross actor boundaries until isolated transport is supported");
        }
        if (value instanceof HttpResponseDraft || value instanceof NativeHttp.HttpRequestView) {
            throw new SecurityException(
                    "HTTP request views and response drafts are request-scoped capabilities; "
                    + "they cannot cross actor mailboxes");
        }
        if (value == null || isScalar(value)
                || value instanceof ActorRuntime.ActorRef<?> || holdsActorRefs(value)
                || value instanceof Shared<?>
                || value instanceof SyncCell<?>
                || value instanceof OresMutex.Shared<?>) {
            return;
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            return; // transport-specific validation produces the semantic error.
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                requireGraphNodeCapacity(nodes[0], list.size());
                for (Object item : list) validateMessageGraph(item, visiting, depth + 1, nodes);
            } else if (value instanceof Set<?> set) {
                requireGraphNodeCapacity(nodes[0], set.size());
                for (Object item : set) validateMessageGraph(item, visiting, depth + 1, nodes);
            } else if (value instanceof Map<?, ?> map) {
                requireGraphNodeCapacity(nodes[0], Math.multiplyExact((long) map.size(), 2L));
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    validateMessageGraph(entry.getKey(), visiting, depth + 1, nodes);
                    validateMessageGraph(entry.getValue(), visiting, depth + 1, nodes);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                requireGraphNodeCapacity(nodes[0], length);
                for (int i = 0; i < length; i++) {
                    validateMessageGraph(Array.get(value, i), visiting, depth + 1, nodes);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private static void requireGraphNodeCapacity(long alreadyVisited, long additionalNodes) {
        if (additionalNodes < 0
                || additionalNodes > (long) MAX_MESSAGE_GRAPH_NODES - alreadyVisited) {
            throw new IllegalArgumentException(
                    "actor message graph exceeds maximum node count " + MAX_MESSAGE_GRAPH_NODES);
        }
    }

    private static void requireGraphDepth(int depth) {
        if (depth > MAX_MESSAGE_GRAPH_DEPTH) {
            throw new IllegalArgumentException(
                    "actor message graph exceeds maximum nesting depth " + MAX_MESSAGE_GRAPH_DEPTH);
        }
    }

    /**
     * Converts supported values into a deeply immutable/sendable graph.
     * Unknown host objects are rejected instead of being passed by reference.
     */
    public static Object freeze(Object value) {
        validateMessageGraph(value);
        rejectDataFreezeCapabilities(value, new IdentityHashMap<>(), 0);
        Object detached = freeze(value, new IdentityHashMap<>(), 0);
        validateMessageGraph(detached);
        rejectDataFreezeCapabilities(detached, new IdentityHashMap<>(), 0);
        return detached;
    }

    private static Object freezeForTransport(Object value) {
        validateMessageGraph(value);
        return freeze(value, new IdentityHashMap<>(), 0);
    }

    private static void rejectDataFreezeCapabilities(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        requireGraphDepth(depth);
        if (value == null || isScalar(value)) return;
        if (value instanceof ActorRuntime.ActorRef<?> || holdsActorRefs(value)
                || value instanceof ActorRuntime.ActorGroupJoinCapability
                || value instanceof Shared<?>
                || value instanceof SyncCell<?>
                || value instanceof OresMutex.Lock<?>
                || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException(
                    "freeze() accepts data values only; live actor/shared capabilities require explicit actor transport");
        }
        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot be frozen");
        }
        try {
            if (value instanceof List<?> list) {
                for (Object item : list) rejectDataFreezeCapabilities(item, visiting, depth + 1);
            } else if (value instanceof Set<?> set) {
                for (Object item : set) rejectDataFreezeCapabilities(item, visiting, depth + 1);
            } else if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    rejectDataFreezeCapabilities(entry.getKey(), visiting, depth + 1);
                    rejectDataFreezeCapabilities(entry.getValue(), visiting, depth + 1);
                }
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                for (int i = 0; i < length; i++) {
                    rejectDataFreezeCapabilities(Array.get(value, i), visiting, depth + 1);
                }
            }
        } finally {
            visiting.remove(value);
        }
    }

    private static Object freeze(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth) {
        return freeze(value, visiting, depth, new long[]{0L});
    }

    private static Object freeze(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth,
            long[] budget) {
        requireGraphDepth(depth);
        requireGraphNodeCapacity(budget[0], 1L);
        budget[0]++;
        if (isScalar(value) || holdsActorRefs(value)) return value;
        // This concrete HAMT accepts only runtime-verified immutable values.
        // Shared transport may retain its root; PRIVATE/UNTRUSTED still
        // descend through Map in isolateCopy and obtain fresh containers.
        if (value instanceof PersistentActorMap) return value;
        if (value instanceof Shared<?> shared) {
            shared.value();
            return shared;
        }
        if (value instanceof ActorRuntime.ActorRef<?> ref) return ref;
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof ActorRuntime.SyncCell<?> cell) return cell;
        if (value instanceof OresMutex.Shared<?> sharedMutex) return sharedMutex;
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross actor boundaries");
        }

        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                List<Object> frozen = new ArrayList<>();
                for (Object item : list) frozen.add(freeze(item, visiting, depth + 1, budget));
                return List.copyOf(frozen);
            }
            if (value instanceof Set<?> set) {
                LinkedHashSet<Object> frozen = new LinkedHashSet<>();
                for (Object item : set) {
                    Object detached = freeze(item, visiting, depth + 1, budget);
                    if (!frozen.add(detached)) {
                        throw new IllegalArgumentException(
                                "duplicate logical Set element during actor freeze");
                    }
                }
                return Collections.unmodifiableSet(frozen);
            }
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> frozen = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object detachedKey = freeze(entry.getKey(), visiting, depth + 1, budget);
                    Object detachedValue = freeze(entry.getValue(), visiting, depth + 1, budget);
                    if (frozen.containsKey(detachedKey)) {
                        throw new IllegalArgumentException(
                                "duplicate logical Map key during actor freeze");
                    }
                    frozen.put(detachedKey, detachedValue);
                }
                return Collections.unmodifiableMap(frozen);
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                List<Object> frozen = new ArrayList<>(length);
                for (int i = 0; i < length; i++) {
                    frozen.add(freeze(Array.get(value, i), visiting, depth + 1, budget));
                }
                return List.copyOf(frozen);
            }
            throw new IllegalArgumentException("value of type " + value.getClass().getName()
                    + " is not Sendable; mutable host objects cannot cross actor boundaries");
        } finally {
            visiting.remove(value);
        }
    }

    /**
     * Private transport never retains a shared mutable reference. Immutable
     * shared wrappers are unwrapped and copied into the private message graph.
     */
    private static Object isolateCopy(Object value) {
        return isolateCopy(value, new PrivateCopyState(), 0);
    }

    // Per delivery only. Count expanded paths even when reusing a completed
    // immutable copy, so aliases cannot weaken the depth or node limits.
    private record PrivateCopyEntry(Object copy, long nodes, int height) {}

    private static final class PrivateCopyState {
        final IdentityHashMap<Object, Boolean> active = new IdentityHashMap<>();
        final IdentityHashMap<Object, PrivateCopyEntry> completed = new IdentityHashMap<>();
        long visited;
        int deepest;
    }

    private static Object isolateCopy(Object value, PrivateCopyState state, int depth) {
        requireGraphDepth(depth);
        requireGraphNodeCapacity(state.visited, 1L);
        state.visited++;
        state.deepest = Math.max(state.deepest, depth);
        if (isScalar(value) || holdsActorRefs(value)) return value;
        if (value instanceof ActorRuntime.SyncCell<?>) {
            throw new IllegalArgumentException("private actors cannot receive shared SyncCell values");
        }
        if (value instanceof OresMutex.Shared<?>) {
            throw new IllegalArgumentException("private actors cannot receive SharedMutex<T>");
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross actor boundaries");
        }
        if (value instanceof Shared<?> shared) return isolateCopy(shared.value(), state, depth + 1);
        if (value instanceof ActorRuntime.ActorRef<?> ref) return ref;
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }

        PrivateCopyEntry prior = state.completed.get(value);
        if (prior != null) {
            requireGraphDepth(depth + prior.height());
            requireGraphNodeCapacity(state.visited, prior.nodes() - 1L);
            state.visited += prior.nodes() - 1L;
            state.deepest = Math.max(state.deepest, depth + prior.height());
            return prior.copy();
        }
        if (state.active.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross private actor boundaries");
        }
        long start = state.visited;
        int outerDepth = state.deepest;
        state.deepest = depth;
        try {
            Object result;
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>();
                for (Object item : list) copy.add(isolateCopy(item, state, depth + 1));
                result = Collections.unmodifiableList(copy);
            } else if (value instanceof Set<?> set) {
                LinkedHashSet<Object> copy = new LinkedHashSet<>();
                for (Object item : set) {
                    Object detached = isolateCopy(item, state, depth + 1);
                    if (!copy.add(detached)) {
                        throw new IllegalArgumentException(
                                "duplicate logical Set element during private actor copy");
                    }
                }
                result = Collections.unmodifiableSet(copy);
            } else if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object detachedKey = isolateCopy(entry.getKey(), state, depth + 1);
                    Object detachedValue = isolateCopy(entry.getValue(), state, depth + 1);
                    if (copy.containsKey(detachedKey)) {
                        throw new IllegalArgumentException(
                                "duplicate logical Map key during private actor copy");
                    }
                    copy.put(detachedKey, detachedValue);
                }
                result = Collections.unmodifiableMap(copy);
            } else if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                List<Object> copy = new ArrayList<>(length);
                for (int i = 0; i < length; i++) {
                    copy.add(isolateCopy(Array.get(value, i), state, depth + 1));
                }
                result = Collections.unmodifiableList(copy);
            } else {
                throw new IllegalArgumentException("value of type " + value.getClass().getName()
                        + " is not Sendable; mutable host objects cannot cross actor boundaries");
            }
            state.completed.put(value, new PrivateCopyEntry(
                    result, state.visited - start + 1L, state.deepest - depth));
            return result;
        } finally {
            state.active.remove(value);
            state.deepest = Math.max(outerDepth, state.deepest);
        }
    }

    private static long estimateSharedTransportBytes(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth,
            long limit) {
        requireGraphDepth(depth);
        if (limit < 0) throw new IllegalStateException("message exceeds remaining actor memory");

        long scalar = scalarLogicalBytes(value);
        if (scalar >= 0) return requireWithinLimit(scalar, limit);
        if (value instanceof Shared<?>) return requireWithinLimit(48L, limit);
        if (value instanceof ActorRuntime.SyncCell<?>) return requireWithinLimit(64L, limit);
        if (value instanceof OresMutex.Shared<?>) return requireWithinLimit(64L, limit);
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross actor boundaries");
        }
        if (value instanceof ActorRuntime.ActorRef<?>) return requireWithinLimit(48L, limit);

        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                long total = requireWithinLimit(containerBase(24L, 8L, list.size()), limit);
                for (Object item : list) {
                    total = addWithinLimit(total,
                            estimateSharedTransportBytes(item, visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value instanceof Set<?> set) {
                long total = requireWithinLimit(containerBase(24L, 16L, set.size()), limit);
                for (Object item : set) {
                    total = addWithinLimit(total,
                            estimateSharedTransportBytes(item, visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value instanceof Map<?, ?> map) {
                long total = requireWithinLimit(containerBase(24L, 32L, map.size()), limit);
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    total = addWithinLimit(total,
                            estimateSharedTransportBytes(entry.getKey(), visiting, depth + 1, limit - total),
                            limit);
                    total = addWithinLimit(total,
                            estimateSharedTransportBytes(entry.getValue(), visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                long total = requireWithinLimit(containerBase(24L, 8L, length), limit);
                for (int i = 0; i < length; i++) {
                    total = addWithinLimit(total,
                            estimateSharedTransportBytes(
                                    Array.get(value, i), visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            throw new IllegalArgumentException("value of type " + value.getClass().getName()
                    + " is not Sendable; mutable host objects cannot cross actor boundaries");
        } finally {
            visiting.remove(value);
        }
    }

    private static long estimateSharedMailboxBytes(
            Object value,
            IdentityHashMap<Object, Boolean> seen,
            int depth) {
        requireGraphDepth(depth);
        long scalar = scalarLogicalBytes(value);
        if (scalar >= 0) return scalar;
        if (value instanceof Shared<?>) return 48L;
        if (value instanceof ActorRuntime.SyncCell<?>) return 64L;
        if (value instanceof OresMutex.Shared<?>) return 64L;
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot cross actor boundaries");
        }
        if (value instanceof ActorRuntime.ActorRef<?>) return 48L;
        if (seen.put(value, Boolean.TRUE) != null) return 0L;

        long bytes = 24L;
        if (value instanceof List<?> list) {
            bytes = Math.addExact(bytes, 8L * list.size());
            for (Object item : list) {
                bytes = Math.addExact(bytes, estimateSharedMailboxBytes(item, seen, depth + 1));
            }
            return bytes;
        }
        if (value instanceof Set<?> set) {
            bytes = Math.addExact(bytes, 16L * set.size());
            for (Object item : set) {
                bytes = Math.addExact(bytes, estimateSharedMailboxBytes(item, seen, depth + 1));
            }
            return bytes;
        }
        if (value instanceof Map<?, ?> map) {
            bytes = Math.addExact(bytes, 32L * map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                bytes = Math.addExact(bytes, estimateSharedMailboxBytes(entry.getKey(), seen, depth + 1));
                bytes = Math.addExact(bytes, estimateSharedMailboxBytes(entry.getValue(), seen, depth + 1));
            }
            return bytes;
        }
        return 64L;
    }

    /**
     * Validates and estimates a private-actor message before allocating its
     * isolation copy. The walk short-circuits as soon as the destination or
     * parent-runtime budget cannot admit the logical graph.
     */
    private static long estimatePrivateTransportBytes(
            Object value,
            IdentityHashMap<Object, Boolean> visiting,
            int depth,
            long limit) {
        requireGraphDepth(depth);
        if (limit < 0) throw new IllegalStateException("message exceeds remaining actor memory");

        long scalar = scalarLogicalBytes(value);
        if (scalar >= 0) return requireWithinLimit(scalar, limit);

        if (value instanceof ActorRuntime.SyncCell<?>) {
            throw new IllegalArgumentException("private actors cannot receive shared SyncCell values");
        }
        if (value instanceof Shared<?> shared) {
            return estimatePrivateTransportBytes(shared.value(), visiting, depth + 1, limit);
        }
        if (value instanceof ActorRuntime.ActorRef<?>) return requireWithinLimit(48L, limit);
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot cross ordinary actor DATA mailboxes; "
                            + "use a target-bound CONTROL invitation");
        }

        if (visiting.put(value, Boolean.TRUE) != null) {
            throw new IllegalArgumentException("cyclic values cannot cross private actor boundaries");
        }
        try {
            if (value instanceof List<?> list) {
                long total = requireWithinLimit(containerBase(24L, 8L, list.size()), limit);
                for (Object item : list) {
                    total = addWithinLimit(total,
                            estimatePrivateTransportBytes(item, visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value instanceof Set<?> set) {
                long total = requireWithinLimit(containerBase(24L, 16L, set.size()), limit);
                for (Object item : set) {
                    total = addWithinLimit(total,
                            estimatePrivateTransportBytes(item, visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value instanceof Map<?, ?> map) {
                long total = requireWithinLimit(containerBase(24L, 32L, map.size()), limit);
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    total = addWithinLimit(total,
                            estimatePrivateTransportBytes(entry.getKey(), visiting, depth + 1, limit - total),
                            limit);
                    total = addWithinLimit(total,
                            estimatePrivateTransportBytes(entry.getValue(), visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            if (value.getClass().isArray()) {
                int length = Array.getLength(value);
                long total = requireWithinLimit(containerBase(24L, 8L, length), limit);
                for (int i = 0; i < length; i++) {
                    total = addWithinLimit(total,
                            estimatePrivateTransportBytes(
                                    Array.get(value, i), visiting, depth + 1, limit - total),
                            limit);
                }
                return total;
            }
            throw new IllegalArgumentException("value of type " + value.getClass().getName()
                    + " is not Sendable; mutable host objects cannot cross actor boundaries");
        } finally {
            visiting.remove(value);
        }
    }

    private static long scalarLogicalBytes(Object value) {
        if (value == null) return 8L;
        if (value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Character || value instanceof Integer || value instanceof Float) return 16L;
        if (value instanceof Long || value instanceof Double) return 24L;
        if (value instanceof BigInteger integer) return 32L + integer.toByteArray().length;
        if (value instanceof BigDecimal decimal) return 48L + decimal.unscaledValue().toByteArray().length;
        if (value instanceof String string) return 40L + (long) string.length() * 2L;
        if (value instanceof OresSymbol symbol) return 56L + symbol.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (value instanceof OresEnumSymbol symbol) return enumSymbolLogicalBytes(symbol);
        if (value instanceof NominalEnumValue nominal) return nominal.transportLogicalBytes();
        if (value instanceof UUID || value instanceof ActorId || value instanceof ActorGroupId) return 40L;
        if (value instanceof Enum<?>) return 24L;
        return -1L;
    }

    private static long enumSymbolLogicalBytes(OresEnumSymbol symbol) {
        // Charge the entire closed declaration graph per mail, not just the
        // selected case. Reused immutable schema memory does not grant free
        // mailbox retention, and cached accounting stays O(1) per send.
        return symbol.declaration().transportLogicalBytes();
    }

    private static long containerBase(long header, long perEntry, int count) {
        try {
            return Math.addExact(header, Math.multiplyExact(perEntry, (long) count));
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("actor message size accounting overflow");
        }
    }

    private static long requireWithinLimit(long bytes, long limit) {
        if (bytes > limit) {
            throw new IllegalStateException(
                    "message requires at least " + bytes + " bytes but only " + limit + " remain");
        }
        return bytes;
    }

    private static long addWithinLimit(long left, long right, long limit) {
        long total;
        try {
            total = Math.addExact(left, right);
        } catch (ArithmeticException overflow) {
            throw new IllegalStateException("actor message size accounting overflow");
        }
        return requireWithinLimit(total, limit);
    }

    /**
     * Conservative language-level footprint estimate. This is a quota metric,
     * not a promise about HotSpot/Graal object layout.
     */
    private static long estimateFrozenBytes(Object value) {
        return estimateFrozenBytes(value, new IdentityHashMap<>(), 0);
    }

    private static long estimateFrozenBytes(
            Object value,
            IdentityHashMap<Object, Boolean> seen,
            int depth) {
        requireGraphDepth(depth);
        if (value == null) return 8L;
        if (value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Character || value instanceof Integer || value instanceof Float) return 16L;
        if (value instanceof Long || value instanceof Double) return 24L;
        if (value instanceof BigInteger integer) return 32L + integer.toByteArray().length;
        if (value instanceof BigDecimal decimal) return 48L + decimal.unscaledValue().toByteArray().length;
        if (value instanceof String string) return 40L + (long) string.length() * 2L;
        if (value instanceof OresSymbol symbol) return 56L + symbol.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (value instanceof OresEnumSymbol symbol) return enumSymbolLogicalBytes(symbol);
        if (value instanceof NominalEnumValue nominal) return nominal.transportLogicalBytes();
        if (value instanceof UUID || value instanceof ActorId) return 40L;
        if (value instanceof Enum<?>) return 24L;
        if (value instanceof ActorRuntime.ActorRef<?>) return 48L;
        if (value instanceof ActorRuntime.ActorGroupJoinCapability) {
            throw new IllegalArgumentException(
                    "ActorGroupJoinCapability cannot be frozen as data; "
                            + "use a target-bound CONTROL invitation");
        }
        if (value instanceof ActorRuntime.SyncCell<?>) return 64L;
        if (value instanceof OresMutex.Shared<?>) return 64L;
        if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>) {
            throw new IllegalArgumentException("actor-local mutex state cannot be frozen");
        }
        if (value instanceof Shared<?> shared) return estimateFrozenBytes(shared.value(), seen, depth + 1);

        if (seen.put(value, Boolean.TRUE) != null) return 0L;

        long bytes = 24L;
        if (value instanceof List<?> list) {
            bytes = Math.addExact(bytes, 8L * list.size());
            for (Object item : list) bytes = Math.addExact(bytes, estimateFrozenBytes(item, seen, depth + 1));
            return bytes;
        }
        if (value instanceof Set<?> set) {
            bytes = Math.addExact(bytes, 16L * set.size());
            for (Object item : set) bytes = Math.addExact(bytes, estimateFrozenBytes(item, seen, depth + 1));
            return bytes;
        }
        if (value instanceof Map<?, ?> map) {
            bytes = Math.addExact(bytes, 32L * map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                bytes = Math.addExact(bytes, estimateFrozenBytes(entry.getKey(), seen, depth + 1));
                bytes = Math.addExact(bytes, estimateFrozenBytes(entry.getValue(), seen, depth + 1));
            }
            return bytes;
        }
        if (value.getClass().isArray()) {
            int length = Array.getLength(value);
            bytes = Math.addExact(bytes, 8L * length);
            for (int i = 0; i < length; i++) {
                bytes = Math.addExact(bytes, estimateFrozenBytes(Array.get(value, i), seen, depth + 1));
            }
            return bytes;
        }
        return 64L;
    }

    /**
     * An enum of plain data with an ActorRef in it. Like an ActorRef it is
     * shared and never copied, and each check of an ActorRef applies to its refs.
     */
    private static boolean holdsActorRefs(Object value) {
        return value instanceof NominalEnumValue nominal && !nominal.actorRefs().isEmpty();
    }

    private static boolean isScalar(Object value) {
        return value == null || value instanceof String || value instanceof OresSymbol
                || value instanceof OresEnumSymbol
                || value instanceof NominalEnumValue nominal && nominal.isTrustedLocalActorScalar()
                || value instanceof Boolean || value instanceof Character
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double || value instanceof BigInteger || value instanceof BigDecimal
                || value instanceof Enum<?> || value instanceof UUID || value instanceof ActorId
                || value instanceof ActorGroupId;
    }

    /**
     * Shutdown closes new mail, then drains within a bound. A closed runtime admits
     * no more turns, so a receive that has answered but still has its last step to
     * run, or a stopped actor that is still unwinding, could not finish any more.
     * What does not finish in time is revoked by the close.
     */
    private void awaitSourceWork() {
        if (closed.get() || finalizingActor.get() != null) return;
        final List<ActorCell<?>> snapshot;
        synchronized (runtimeLifecycleLock) {
            snapshot = new ArrayList<>(actors.values());
            snapshot.addAll(retiringActors);
        }
        for (ActorCell<?> cell : snapshot) {
            synchronized (cell.lifecycleLock) {
                if (!cell.finalized) cell.sealLocked();
                cell.draining = false;
            }
        }
        long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
        try {
            for (ActorCell<?> cell : snapshot) cell.awaitSourceWork(deadline);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Phase one of context shutdown. Reject actor creation, new messages and
     * child spawns without executing cancellation callbacks or waiting for
     * worker/guest cleanup. Every live ActorCell is pre-sealed before I/O
     * transport wakeup begins. Subsequent close() still owns carrier teardown.
     * The one wait is {@link #awaitSourceWork()}, which is short and bounded.
     */
    void sealShutdownAdmission() {
        requireSupervisorContext("seal ActorRuntime admission");
        awaitSourceWork();
        final List<ActorCell<?>> snapshot;
        synchronized (runtimeLifecycleLock) {
            closed.set(true);
            snapshot = List.copyOf(actors.values());
        }
        for (ActorCell<?> cell : snapshot) {
            synchronized (cell.lifecycleLock) {
                if (!cell.finalized) cell.sealLocked();
                cell.draining = false;
            }
        }
    }

    /**
     * Returns once every actor has handled all its messages and none was sent
     * meanwhile, so that no actor has anything left to do. Actors may still
     * send and start others during this. There is no time limit.
     *
     * @param meanwhile called every few milliseconds by this thread, or null
     */
    void awaitProgramQuiet(Runnable meanwhile) throws InterruptedException {
        requireSupervisorContext("wait for program actors");
        requireBlockingHostContext("wait for program actors");
        while (true) {
            List<ActorCell<?>> cells;
            synchronized (runtimeLifecycleLock) { cells = List.copyOf(actors.values()); }
            long before = acceptedMessages(cells);
            for (ActorCell<?> cell : cells) {
                awaitQuiet(cell.ref.ready(), meanwhile);
                awaitQuiet(cell.drainAcceptedMessages(true), meanwhile);
            }
            // All were idle at the same moment if nothing was accepted and no actor appeared since the start.
            synchronized (runtimeLifecycleLock) {
                if (cells.containsAll(actors.values()) && acceptedMessages(cells) == before) return;
            }
        }
    }

    private static long acceptedMessages(List<ActorCell<?>> cells) {
        long accepted = 0;
        for (ActorCell<?> cell : cells) synchronized (cell.lifecycleLock) { accepted += cell.nextUserMessageSequence; }
        return accepted;
    }

    private static void awaitQuiet(OresFuture<?> settled, Runnable meanwhile) throws InterruptedException {
        while (!settled.isDone()) {
            try {
                if (meanwhile == null) settled.get();
                else settled.get(20, TimeUnit.MILLISECONDS);
            } catch (TimeoutException running) {
                // Below.
            } catch (ExecutionException | java.util.concurrent.CancellationException ended) {
                return; // it ended by itself, and its failure is reported elsewhere
            }
            if (meanwhile != null) meanwhile.run();
        }
    }

    /** Set while actors stop one at a time, and then whether one of them has sent something. */
    private volatile boolean endingInOrder;
    private volatile boolean sentWhileEnding;

    private void acceptedWhileEnding() {
        if (endingInOrder) sentWhileEnding = true;
    }

    /**
     * {@code main} has returned and no work is left. The actors with a
     * {@code tear_down} stop one at a time, the newest first, so a child stops
     * before the actor that created it (atto-spec S-68). What a tear_down sends
     * to an actor that is still open is handled before the next one stops. The
     * others run no code when they stop, and {@link #drainLinkedExit} ends them.
     */
    void stopNewestFirst() throws InterruptedException {
        requireSupervisorContext("stop program actors");
        requireBlockingHostContext("stop program actors");
        endingInOrder = true;
        try {
            long seen = -1;
            ArrayDeque<ActorCell<?>> order = new ArrayDeque<>();
            while (true) {
                while (sentWhileEnding) {
                    sentWhileEnding = false;
                    awaitProgramQuiet(null);
                }
                if (actorsCreated.get() != seen) { // at first, and when a tear_down has started an actor
                    seen = actorsCreated.get();
                    List<ActorCell<?>> open;
                    synchronized (runtimeLifecycleLock) { open = new ArrayList<>(actors.values()); }
                    open.removeIf(cell -> !cell.hasTearDown());
                    open.sort(NEWEST_FIRST);
                    order = new ArrayDeque<>(open);
                }
                ActorCell<?> next = order.poll();
                if (next == null) return;
                next.stop();
                next.awaitFinalized(ProgramStop.LIMIT_NANOS);
                if (!next.retirementFinished())
                    throw new IllegalStateException("an actor did not stop in time: " + next.ref.id());
            }
        } finally {
            endingInOrder = false;
        }
    }

    private static final java.util.Comparator<ActorCell<?>> NEWEST_FIRST =
            java.util.Comparator.comparingLong((ActorCell<?> cell) -> cell.created).reversed();

    /**
     * Finite linked-process mailbox drain, not the embedder's general close.
     * All callbacks/waits run outside admission locks. One deadline bounds
     * the cohort. A failed drain must not become a successful process exit.
     */
    void drainLinkedExit() throws InterruptedException {
        requireSupervisorContext("drain linked process actors");
        requireBlockingHostContext("drain linked process actors");
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        final List<ActorCell<?>> snapshot = new ArrayList<>();
        final Set<ActorCell<?>> handled = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean firstRound = true;
        // Drain to quiescence: a draining actor may spawn and message children;
        // each later round seals and drains the actors that appeared meanwhile.
        while (true) {
            final List<ActorCell<?>> round = new ArrayList<>();
            final List<OresFuture<Void>> drains = new ArrayList<>();
            final List<ActorCell<?>> draining = new ArrayList<>();
            final List<Runnable> rejected = new ArrayList<>();
            synchronized (runtimeLifecycleLock) {
                if (firstRound) {
                    if (closed.get() || linkedExitSealed)
                        throw new IllegalStateException("linked exit already sealed");
                    // The linked image owns the workers domain. No other
                    // host supervisor or group may be retired by this exit.
                    boolean ownsWorkers = sourceWorkers != null
                            && actorGroups.get(sourceWorkers.id) == sourceWorkers
                            && supervisors.get(sourceWorkers.supervisor.id()) == sourceWorkers.supervisor;
                    if (actorGroups.size() != (ownsWorkers ? 1 : 0)
                            || supervisors.size() != (ownsWorkers ? 2 : 1))
                        throw new IllegalStateException(
                                "linked actor drain requires explicit group/supervisor retirement");
                    linkedExitSealed = true;
                }
                List<ActorCell<?>> physicalOwners = new ArrayList<>(actors.values());
                physicalOwners.addAll(retiringActors);
                for (ActorCell<?> cell : physicalOwners) {
                    if (!handled.add(cell)) continue;
                    round.add(cell);
                    synchronized (cell.lifecycleLock) {
                        if (cell.finalized || cell.stopped.get()) continue;
                        cell.sealLocked();
                        rejected.add(cell.sealAsyncSendAdmission(
                                new ActorSealedException(cell.ref.id())));
                        drains.add(cell.drainAcceptedMessages(true));
                        draining.add(cell);
                    }
                }
            }
            firstRound = false;
            if (round.isEmpty()) break;
            snapshot.addAll(round);
            for (Runnable reject : rejected) reject.run();
            for (ActorCell<?> cell : round) cell.schedule();
            try {
                for (int i = 0; i < drains.size(); i++) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new TimeoutException("linked mailbox drain deadline");
                    try {
                        drains.get(i).get(remaining, TimeUnit.NANOSECONDS);
                    } catch (ExecutionException failure) {
                        if (!draining.get(i).endedByItself()) throw failure;
                    }
                }
            } catch (ExecutionException | TimeoutException failure) {
                throw new IllegalStateException("linked mailbox drain incomplete: " + (failure.getCause() != null ? failure.getCause() : failure), failure);
            }
        }
        // Stop only after EVERY watermark has processed, so structured
        // parent retirement cannot discard an accepted child message.
        for (ActorCell<?> cell : snapshot) cell.stop();
        for (ActorCell<?> cell : snapshot) {
            cell.awaitFinalized(Math.max(0L, deadline - System.nanoTime()));
            if (!cell.retirementFinished())
                throw new IllegalStateException("linked actor carrier retirement incomplete: " + cell.ref.id());
        }
        // Keep identity and ownership live until the last physical receipt.
        if (sourceWorkers != null) {
            if (automaticWorkersControl) {
                for (OresFuture<Void> turn; (turn = scheduleWorkersControl()) != null; ) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new IllegalStateException("workers CONTROL deadline");
                    try {
                        turn.get(remaining, TimeUnit.NANOSECONDS);
                    } catch (ExecutionException | TimeoutException failure) {
                        throw new IllegalStateException("workers CONTROL incomplete", failure);
                    }
                }
            }
            if (workersControl.snapshot().reserved() != 0)
                throw new IllegalStateException("linked workers CONTROL settlement incomplete");
            sourceWorkers.closeFromRuntime();
            synchronized (runtimeLifecycleLock) {
                supervisors.remove(sourceWorkers.supervisor.id(), sourceWorkers.supervisor);
                sourceWorkers = null;
            }
        }
    }

    /**
     * {@code main} failed, or the process was told to stop. Every receive that
     * waits runs its cleanup. When all have ended, the actors tear down, the
     * newest first. What is not done at the deadline is dropped by {@link #close}.
     *
     * @return how many accepted messages no receive has begun to handle
     */
    int endFailedProgram(long deadline) throws InterruptedException {
        requireSupervisorContext("end the actors of a program");
        requireBlockingHostContext("end the actors of a program");
        Set<ActorCell<?>> handled = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ActorCell<?>> ending = new ArrayList<>();
        // A cleanup may still create a child, so look until nothing new is there.
        while (true) {
            List<CompletableFuture<Void>> held = new ArrayList<>();
            List<ActorCell<?>> round = new ArrayList<>();
            synchronized (runtimeLifecycleLock) {
                if (closed.get()) return 0;
                linkedExitSealed = true;
                for (ActorCell<?> cell : actors.values()) if (handled.add(cell)) round.add(cell);
            }
            if (round.isEmpty()) break;
            ending.addAll(round);
            for (ActorCell<?> cell : round) held.add(cell.holdForProgramEnd(deadline));
            for (CompletableFuture<Void> one : held) {
                try {
                    one.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (ExecutionException | TimeoutException unfinished) {
                    return waitingMessages(ending);
                }
            }
        }
        ending.sort(NEWEST_FIRST);
        int dropped = 0;
        for (int i = 0; i < ending.size(); i++) {
            ActorCell<?> cell = ending.get(i);
            // A cleanup that used up the time was dropped at the deadline. No tear_down starts after it.
            if (System.nanoTime() >= deadline) return dropped + waitingMessages(ending.subList(i, ending.size()));
            dropped += waitingMessages(List.of(cell));
            cell.stop();
            cell.awaitFinalized(deadline - System.nanoTime());
            if (!cell.retirementFinished()) return dropped + waitingMessages(ending.subList(i + 1, ending.size()));
        }
        return dropped;
    }

    private static int waitingMessages(List<ActorCell<?>> cells) {
        int waiting = 0;
        for (ActorCell<?> cell : cells) synchronized (cell.lifecycleLock) { waiting += cell.queuedUserMessages; }
        return waiting;
    }

    private final AtomicLong actorsCreated = new AtomicLong();

    @Override
    public void close() {
        requireSupervisorContext("close an ActorRuntime");
        if (finalizingActor.get() != null) {
            throw new IllegalStateException("runtime close cannot join its own actor retirement callback");
        }
        sealShutdownAdmission();
        // Seal SyncCell handles immediately, even if physical actor execution
        // cannot retire within CLOSE_WAIT_NANOS. This is an atomic flag only:
        // resource deallocation remains behind the actor/carrier exit gate.
        for (SyncCell<?> cell : List.copyOf(syncCells)) cell.markClosedFromRuntime();

        final List<ActorCell<?>> snapshot;
        synchronized (runtimeLifecycleLock) {
            snapshot = new ArrayList<>(actors.values());
            snapshot.addAll(retiringActors);
        }
        for (ActorCell<?> cell : snapshot) cell.stop();
        // Distinct from closed CAS: admission may have been sealed before
        // the physical STOP and dispatcher shutdown sequence began.
        final boolean firstDispatcherShutdown =
                dispatchersShutdown.compareAndSet(false, true);
        if (firstDispatcherShutdown && physicalTurnGate != null) physicalTurnGate.close();

        if (firstDispatcherShutdown) {
            // Stop executor carriers so queued work is rejected/removed and
            // blocked host-side executor operations can wake. This interrupt is
            // backend shutdown mechanics only; it is never an actor
            // cancellation identity. Every ActorCell above was already marked
            // stopped through the structured runtime lifecycle.
            privateDispatcher.shutdownNow();
            isolatedPools.shutdownNow();
            sharedDispatcher.shutdownNow();
            untrustedDispatcher.shutdownNow();

            // shutdownNow() removes queued tasks without invoking runBatch().
            // Clear those cells' scheduled bits only when no carrier actually
            // entered the TurnExecutor boundary. Active carriers retain the bit
            // until their executor finally exits.
            for (ActorCell<?> cell : snapshot) cell.cancelQueuedScheduleOnShutdown();
        }
        for (ActorCell<?> cell : snapshot) cell.discardSourceTurnsAfterClose();
        // A nested retirement handoff may have been queued before shutdownNow.
        // Claim publication here if no carrier won it; every actor stays rooted.
        for (ActorCell<?> cell : snapshot) cell.completeFinalizationOutsideLock();

        long deadline = System.nanoTime() + CLOSE_WAIT_NANOS;
        boolean interrupted = false;
        List<ActorId> stillRunning = new ArrayList<>();
        for (ActorCell<?> cell : snapshot) {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                try {
                    cell.awaitFinalized(remaining);
                } catch (InterruptedException waitInterrupted) {
                    interrupted = true;
                    break;
                }
            }
            if (!cell.retirementFinished()) stillRunning.add(cell.ref.id());
        }
        // An actor that is still running may never end, so that is reported
        // within the short limit. Carriers without actors only have to exit.
        if (stillRunning.isEmpty() && !interrupted) {
            deadline = System.nanoTime() + CARRIER_EXIT_WAIT_NANOS;
        }

        boolean dispatchersTerminated = true;
        for (ExecutorService dispatcher : List.of(privateDispatcher, sharedDispatcher, untrustedDispatcher)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                dispatchersTerminated = false;
                break;
            }
            try {
                if (!dispatcher.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    dispatchersTerminated = false;
                    break;
                }
            } catch (InterruptedException waitInterrupted) {
                interrupted = true;
                dispatchersTerminated = false;
                break;
            }
        }

        if (dispatchersTerminated) {
            try {
                dispatchersTerminated = isolatedPools.awaitTermination(deadline);
            } catch (InterruptedException waitInterrupted) {
                interrupted = true;
                dispatchersTerminated = false;
            }
        }

        if (interrupted) Thread.currentThread().interrupt();
        if (!stillRunning.isEmpty() || !dispatchersTerminated || interrupted) {
            if (interrupted) {
                for (ActorCell<?> cell : snapshot) {
                    if (!cell.retirementFinished() && !stillRunning.contains(cell.ref.id())) {
                        stillRunning.add(cell.ref.id());
                    }
                }
            }
            throw new IllegalStateException(
                    "ActorRuntime close did not observe full actor termination/carrier exit: "
                            + stillRunning.size() + " actor(s) still running, dispatchersTerminated="
                            + dispatchersTerminated);
        }
        // Only after physical actor and carrier retirement may we invalidate
        // shared/actor-group registries or erase their resource ownership.
        // Once shutdown is committed, one trusted cleanup failure must not
        // strand unrelated runtime-owned resources.
        Throwable cleanupFailure = null;
        for (ActorGroup group : List.copyOf(actorGroups.values())) {
            try {
                group.closeFromRuntime();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        actorGroups.clear();
        // Supervisor policy images retire only AFTER physical actor/carrier exit
        // and actor-group shutdown, so outstanding CONTROL turns keep their leases.
        for (ActorSupervisor supervisor : List.copyOf(supervisors.values())) {
            try {
                supervisor.retireCodeFromRuntime();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        for (ActorOutputStream<?> stream : List.copyOf(actorOutputStreams)) {
            try {
                stream.closeAndDrainFromRuntime();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        actorOutputStreams.clear();
        for (SyncCell<?> cell : List.copyOf(syncCells)) {
            try {
                cell.reclaimAfterRuntimeQuiescence();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        syncCells.clear();
        for (EtsTable<?, ?> table : List.copyOf(etsTables)) {
            try {
                table.closeFromRuntime();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        etsTables.clear();
        etsTablesByOwner.clear();
        for (Shared<?> shared : List.copyOf(sharedValues)) {
            try {
                shared.closeFromRuntime();
            } catch (VirtualMachineError | ThreadDeath | LinkageError fatal) {
                throw preservePriorCleanupFailure(cleanupFailure, fatal);
            } catch (RuntimeException | Error failure) {
                cleanupFailure = accumulateCleanupFailure(cleanupFailure, failure);
            }
        }
        sharedValues.clear();
        synchronized (memoryBudgetLock) {
            keptStates.clear();
            sharedMemoryBytes.set(0L);
        }
        actors.clear();
        actorCount.set(0);
        if (cleanupFailure != null) {
            if (cleanupFailure instanceof RuntimeException runtimeFailure)
                throw runtimeFailure;
            throw (Error) cleanupFailure;
        }
    }

    private ExecutorService dispatcherFor(ActorKind kind) {
        return switch (kind) {
            case PRIVATE -> privateDispatcher;
            case SHARED -> sharedDispatcher;
            case UNTRUSTED -> untrustedDispatcher;
        };
    }

    private static boolean usesNativeCarriers(ExecutorService executor) {
        return executor instanceof NativeCarrierExecutor
                || executor instanceof ActorAffinityDispatcher lanes && lanes.nativeCarriers();
    }

    private static String actorAffinityMode() {
        String mode = System.getProperty("ores.actor.affinity", "lane").trim();
        if (!mode.equals("none") && !mode.equals("lane") && !mode.equals("cpu")) {
            throw new IllegalArgumentException("ores.actor.affinity must be lane, cpu, or none");
        }
        return mode;
    }

    /** Empty unless actor carriers are bound to CPUs. */
    private static int[] configuredActorCpus() {
        if (!actorAffinityMode().equals("cpu")) return new int[0];
        String configured = System.getProperty("ores.actor.cpus", "").trim();
        if (configured.isEmpty()) throw new IllegalArgumentException("CPU affinity requires ores.actor.cpus");
        return java.util.Arrays.stream(configured.split(",", -1))
                .map(String::trim).mapToInt(Integer::parseInt).toArray();
    }

    private static ExecutorService newActorDispatcher(int parallelism, int capacity, String prefix, JavaPoolReceipt.Pool receipt) {
        if (actorAffinityMode().equals("none")) return newDispatcher(parallelism, capacity, prefix, receipt);
        int[] cpus = configuredActorCpus();
        // Lane carriers start lazily: the first admitted actor starts one,
        // and further lanes start only for runnable work (see dispatcher doc).
        // Turns are bounded by capacity permits. The extra place is for the one
        // steal probe a lane can hold, which has no permit.
        return new ActorAffinityDispatcher(parallelism, capacity, cpus,
                lane -> newDispatcher(1, capacity + 1, prefix + "lane-" + lane + "-", receipt),
                true);
    }

    /**
     * Make sure the pool and lane that will run this actor have a live
     * carrier. Called during spawn, before the actor is published, so a failed pthread_create rejects the spawn instead of
     * leaving an actor that can never run.
     */
    private void startCarrierForAdmission(ActorCell<?> cell) {
        if (cell.ownPool != null) {
            cell.ownPool.start();
            return;
        }
        ExecutorService dispatcher = dispatcherFor(cell.kind);
        if (dispatcher instanceof ActorAffinityDispatcher lanes) {
            lanes.ensureLaneStarted(cell.dispatchLane);
        } else if (dispatcher instanceof NativeCarrierExecutor carriers) {
            carriers.ensureStarted();
        } else if (dispatcher instanceof ThreadPoolExecutor pool) {
            startUnlanedJvmCarrier(pool);
        }
    }

    /** Require a live JVM carrier before publishing a non-affinity actor. */
    static void startUnlanedJvmCarrier(ThreadPoolExecutor pool) {
        Objects.requireNonNull(pool, "pool");
        if (pool.isShutdown()) {
            throw new RejectedExecutionException("actor pool already shut down");
        }
        if (pool.getPoolSize() == 0) {
            boolean created = pool.prestartCoreThread();
            if (!created && pool.getPoolSize() == 0) {
                throw new RejectedExecutionException(
                        "actor pool could not start its first JVM carrier");
            }
        }
        if (pool.isShutdown() || pool.getPoolSize() == 0) {
            throw new RejectedExecutionException(
                    "actor pool unavailable for first-actor admission");
        }
    }

    /**
     * Started actor carriers per pool, for diagnostics and startup tests.
     * A pool that has admitted no actor reports 0.
     */
    public record ActorCarrierCounts(int privateCarriers, int sharedCarriers, int untrustedCarriers) {
        public int total() { return privateCarriers + sharedCarriers + untrustedCarriers; }
    }

    public ActorCarrierCounts startedActorCarriers() {
        return new ActorCarrierCounts(
                startedCarriers(privateDispatcher) + isolatedPools.startedCarriers(),
                startedCarriers(sharedDispatcher),
                startedCarriers(untrustedDispatcher));
    }

    private static int startedCarriers(ExecutorService dispatcher) {
        if (dispatcher instanceof ActorAffinityDispatcher lanes) {
            return lanes.startedCarriers();
        }
        if (dispatcher instanceof NativeCarrierExecutor carriers) {
            return carriers.isStarted() ? carriers.getMaximumPoolSize() : 0;
        }
        if (dispatcher instanceof ThreadPoolExecutor pool) return pool.getPoolSize();
        return 0;
    }

    private static ExecutorService newDispatcher(
            int parallelism,
            int readyQueueCapacity,
            String threadPrefix, JavaPoolReceipt.Pool receipt) {
        String requested = System.getProperty(CARRIER_BACKEND_PROPERTY, "auto")
                .trim()
                .toLowerCase(java.util.Locale.ROOT);
        if (!requested.equals("auto")
                && !requested.equals("native")
                && !requested.equals("java")) {
            throw new IllegalArgumentException(
                    CARRIER_BACKEND_PROPERTY + " must be one of auto, native, java");
        }

        boolean unix = isNativeCarrierPlatform();
        if (!requested.equals("java") && (requested.equals("native") || unix)) {
            if (!unix) {
                throw new IllegalStateException(
                        "native Oreslang carriers currently require Linux or macOS");
            }
            try {
                var executor = new NativeCarrierExecutor(parallelism, parallelism, readyQueueCapacity, threadPrefix);
                executor.receipt = receipt;
                return executor;
            } catch (UnsatisfiedLinkError | SecurityException unavailable) {
                if (requested.equals("native")) {
                    throw new IllegalStateException(
                            "native Oreslang carrier backend was required but liboresthread could not be loaded",
                            unavailable);
                }
                // Development portability fallback only. CI and production can
                // set -Dores.runtime.carriers=native to make this fail closed.
            }
        }

        ThreadFactory baseFactory = namedFactory(threadPrefix);
        if (receipt == null) return new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(readyQueueCapacity), baseFactory, new ThreadPoolExecutor.AbortPolicy());
        return new ReceiptActorExecutor(parallelism, readyQueueCapacity, baseFactory, receipt);
    }

    /** Receipt-enabled JVM fallback. Affinity may classify a physically removed
     * wrapper using its exact claim; ordinary shutdown retains abandonment. */
    static final class ReceiptActorExecutor extends ThreadPoolExecutor {
        private final JavaPoolReceipt.Pool receipt;

        ReceiptActorExecutor(int parallelism, int capacity, ThreadFactory factory,
                JavaPoolReceipt.Pool receipt) {
            super(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(capacity), task -> factory.newThread(() -> {
                        receipt.register();
                        try { task.run(); } finally { receipt.retire(); }
                    }), new ThreadPoolExecutor.AbortPolicy());
            this.receipt = Objects.requireNonNull(receipt);
        }
        @Override public void execute(Runnable task) {
            try { super.execute(task); receipt.admit(); }
            catch (RejectedExecutionException rejected) { receipt.reject(); throw rejected; }
        }
        /**
         * Take back a queued entry whose turn another lane has run. Not an
         * override of {@code remove}: the pool calls that itself for an entry
         * it then rejects, and a rejected entry was never admitted.
         */
        boolean withdrawQueued(Runnable task) {
            boolean removed = super.remove(task);
            if (removed) receipt.withdraw();
            return removed;
        }
        @Override public List<Runnable> shutdownNow() {
            return JavaPoolReceipt.settleDiscarded(super.shutdownNow(), receipt, null);
        }
        List<Runnable> shutdownAffinityLane(java.util.function.Predicate<Runnable> provenWithdrawal) {
            return JavaPoolReceipt.settleDiscarded(super.shutdownNow(), receipt,
                    Objects.requireNonNull(provenWithdrawal));
        }
        @Override protected void beforeExecute(Thread thread, Runnable task) { receipt.enter(); }
        @Override protected void afterExecute(Runnable task, Throwable failure) {
            if (failure != null) receipt.fault();
            receipt.leave();
        }
    }

    private static boolean isNativeCarrierPlatform() {
        String os = System.getProperty("os.name", "")
                .toLowerCase(java.util.Locale.ROOT);
        return os.contains("linux") || os.contains("mac") || os.contains("darwin");
    }

    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger next = new AtomicInteger();
        return task -> {
            // Explicit stack size: guest frames are bounded against it (LogicalStackQuota).
            Thread thread = new Thread(
                    null,
                    LogicalStackQuota.carrierBody(LogicalStackQuota.CARRIER_STACK_BYTES, task),
                    prefix + next.incrementAndGet(),
                    LogicalStackQuota.CARRIER_STACK_BYTES);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Atto-spec chapter 18, "Restart limits and identity". */
    private static final int MAX_RESTARTS = 3;
    private static final long RESTART_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(10);
    /** How long the cleanup of a failed incarnation may take, all of it together. */
    private static final long RESTART_CLEANUP_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long RESTART_BACKOFF_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

    /** From the failure of one incarnation to the start of the next. The flags are guarded by lifecycleLock. */
    private static final class PendingRestart {
        private final Throwable cause;
        private boolean cancelled;
        private boolean delayPassed;
        /** The next incarnation is being made. A failure now ends the actor. */
        private boolean starting;
        /** A panic in a cleanup of the failed incarnation: the rest of its cleanup is skipped. */
        private Throwable cleanupPanic;
        /** The cleanup took longer than RESTART_CLEANUP_NANOS: what still waits is dropped, once. */
        private boolean overdue;
        private boolean dropped;
        private volatile long cleanupTimer;
        /**
         * Set when the program ends. There is no next incarnation then: the actor
         * keeps its state, takes no turns and waits for its tear_down.
         */
        private CompletableFuture<Void> held;
        private boolean holding;
        /** The cause is null for an actor that did not fail and only ends with the program. */
        /** The code has failed for good, and the actor goes back to what it had before its upgrade. */
        private boolean back;
        /** Then: only the kept state will do. The present one is damaged, or has failed under the earlier code too. */
        private boolean keptOnly;
        /** The present state, taken while the actor is on trial. */
        private CarriedState present;
        /** Set with {@link #back}: what the actor goes back to, even if it has been given up for memory since. */
        private UpgradeTrial trial;
        private PendingRestart(Throwable cause) { this.cause = cause; }
    }

    /**
     * An {@code on_start} or {@code tear_down} that waits. It runs as a task of
     * its actor. Until it is done the actor takes no mail, no child failure and
     * no upgrade; its other tasks go on.
     */
    private static final class WaitingHook {
        /** True for on_start, false for tear_down. */
        private final boolean start;
        /** How the actor ends after tear_down. */
        private final Throwable cause;
        private final Ending ending;
        /** Null until tear_down begins. */
        private OresFuture<?> task;
        private WaitingHook(boolean start, Throwable cause, Ending ending, OresFuture<?> task) {
            this.start = start;
            this.cause = cause;
            this.ending = ending;
            this.task = task;
        }
    }

    /** @param migratesFrom the schema these bytes have, or null if it is that of the code that will read them */
    private record CarriedState(byte[] bytes, String migratesFrom, ActorUpgradeReferences references) { }

    /** Atto-spec chapter 27 section 3.5: new code is on trial until it has proven itself. */
    private static final class UpgradeTrial {
        private final ActorCell<?> owner;
        /** The last code that had proven itself, its last state, and what it read. */
        private final ActorCodeExecutor code;
        private final CarriedState state;
        private final Predicate<Object> reads;
        /** Steps that have changed the state since. Written in the actor's own turn only. */
        private volatile long changes;
        // Since the present code was installed or last failed. Guarded by lifecycleLock.
        private int receives;
        private long since = System.nanoTime();
        private long timer;
        private boolean timed;
        /** The runtime needed the memory. Its owner settles that in {@link ActorCell#presentTrial}. */
        private volatile boolean taken;

        private UpgradeTrial(ActorCell<?> owner, ActorCodeExecutor code, CarriedState state, Predicate<Object> reads) {
            this.owner = owner;
            this.code = code;
            this.state = state;
            this.reads = reads;
        }
    }

    private volatile int trialReceives = 100;
    private volatile long trialNanos = TimeUnit.SECONDS.toNanos(60);

    /**
     * When new code of a program's actor counts as proven: after so many receives and so much time without a
     * failure. Until then the actor keeps its earlier state and can go back to it. Both 0: it keeps nothing.
     */
    void upgradeTrial(int receives, java.time.Duration time) {
        if (receives < 0 || time.isNegative()) throw new IllegalArgumentException("a trial is not negative");
        trialReceives = receives;
        trialNanos = time.toNanos();
    }

    public static String wentBackText(boolean earlierCode, long lostChanges) {
        return (earlierCode ? " went back to its earlier code" : " went back to the state it had before its upgrade")
                + (lostChanges == 0 ? "" : ", and " + lostChanges + (lostChanges == 1 ? " change" : " changes") + " of its state since then "
                + (lostChanges == 1 ? "is" : "are") + " lost");
    }

    public static final String NO_KEPT_STATE = " has no memory to keep its state from before the upgrade, so it cannot go back by itself";

    public static String lostMailText(long messages) {
        return " lost " + messages + (messages == 1 ? " message" : " messages") + " that its earlier code cannot read";
    }

    private final class ActorCell<M> implements MailTarget {
        /** A program's end tears actors down in the opposite order. */
        private final long created = actorsCreated.incrementAndGet();
        /** Null unless this is an isolated source actor with a pool of its own. */
        private final IsolatedActorPools.Pool ownPool;
        /** The supervised instance this incarnation belongs to, or null. Guarded by lifecycleLock. */
        private ActorInstance<M> instance;
        /** Set by STOP: the supervisor may still start a successor. Guarded by lifecycleLock. */
        private boolean instanceMayContinue;
        /** A user message was dequeued and has not started. It keeps its slot. Guarded by lifecycleLock. */
        private boolean mailInHand;
        /** What a supervisor's children are addressed by. Guarded by lifecycleLock. */
        private final List<ActorInstance<?>> childInstances = new ArrayList<>();

        @Override public ActorKind mailKind() { return kind; }
        @Override public IsolatePolicy mailPolicy() { return policy; }

        private final ActorRef<M> ref;
        /** One-way physical DATA seal; normal ActorRefs remain unaffected. */
        private volatile SourcePipeIngress sourcePipe;
        private final ActorPhysicalHotRouteIngressFence hotRouteIngress =
                new ActorPhysicalHotRouteIngressFence();
        /** Minted by this runtime, not supplied by a WAL frame or guest DATA. */
        private final long storageActorOrdinal;
        /** Lazily allocated trusted frame storage; guarded by lifecycleLock. */
        private ActorFrameArena frameArena;
        private final ActorKind kind;
        /** Home lane; under demand growth it follows the lane a busy turn moved to. */
        private volatile int dispatchLane;
        private final IsolatePolicy policy;
        private final BehaviorFactory<M> behaviorFactory;
        private final boolean trustedFactory;
        /**
         * Exact immutable source image whitelisted for this actor, if any.
         * Replaced only by a committed source upgrade, on this actor's turn
         * under lifecycleLock, together with codeExecutor and codeActorState.
         */
        private volatile SharedCodeImageStore.CodeImage codeImage;
        /** Shared compiler/interpreter code executor; never exposed to guest source. */
        private volatile ActorCodeExecutor codeExecutor;
        /** Closed-world source actor declaration selected for this actor. */
        private final String codeActorType;
        private final SupervisorStrategy.SourceSlot directorSourceSlot;
        private Map<String, Long> startup = Map.of();
        private long startupBytes;

        // Logical scalar payload bytes. Schema names belong to the shared code image.
        private void reserveStartup(Map<String, Long> inputs) {
            long bytes = behaviorFactory instanceof SupervisorStrategy.SupervisorFactory<?> factory
                    ? factory.retainedStartupBytes() : Long.BYTES * (long) inputs.size();
            if (bytes == 0) return;
            actorChargeLedger.reserve(ActorChargeLedger.Kind.HEAP, bytes,
                    n -> reserveSharedRuntimeBytes(n, "actor startup"));
            startupBytes = bytes;
            startup = inputs;
        }

        private void releaseStartup() {
            startup = Map.of();
            if (startupBytes == 0) return;
            actorChargeLedger.release(ActorChargeLedger.Kind.HEAP, startupBytes,
                    ActorRuntime.this::releaseSharedRuntimeBytes);
            startupBytes = 0;
        }

        /** Mutable source actor state, created on this actor's dispatcher. */
        private ActorOwnedGuestState codeActorState;
        /** Retained only until the physical startup turn claims the packet. */
        private StartupArguments pendingStartup = StartupArguments.EMPTY;
        /** The context of the turn now running; used only on that turn. */
        private ActorContext<M> turnContext;
        private final ActorCell<?> parent;
        // Exact owner captured before publication. Group membership can change.
        private final ActorSupervisorControlLane selectedControl;
        private final Set<ActorCell<?>> children = ConcurrentHashMap.newKeySet();
        /** Separate pre-reserved child terminal CONTROL plane. */
        private final ActorSupervisorControlLane childControl =
                new ActorSupervisorControlLane(dispatcherConfig.maxActors());
        // Coalesced wakeup only. Restart authority stays with the parent's
        // serialized turn and its exact set of retiring child refs.
        private boolean directorRetirementPending;
        // A nested supervisor may itself be stopping while its children drain
        // done callbacks. Removing a child edge cannot release that subtree.
        private int pendingDirectorRetirements;
        private volatile boolean finalizationFailed;
        /** Limit on this child's retirement, on the runtime clock; 0 when its parent sets none. */
        private volatile long cleanupDeadline;
        /** Guarded by the parent's lifecycleLock: the parent already has this child's failure. */
        private boolean cleanupReported;
        private final AtomicLong supervisorFairnessYields = new AtomicLong();
        private int consecutiveSupervisorControls;
        private final Set<OresFuture<?>> pendingOperations = ConcurrentHashMap.newKeySet();
        /** Bounded async-close Future receipts admitted only by cleanup Tasks. */
        private int pendingCleanupFutures;
        /**
         * Mutable scheduler metadata belongs to this actor, never to the shared
         * AST/evaluator. Keys are immutable shared code-site identities.
         */
        private final IdentityHashMap<Object, ChannelRuntime.StaticSiteCursor> staticSelectCursors =
                new IdentityHashMap<>();
        /** Settles only after the actor has fully crossed its TurnExecutor boundary. */
        private final OresFuture<Void> finalizedFuture = new OresFuture<>();
        /** Mailbox transport for ordinary user messages. */
        private final ChannelRuntime.Channel<MessageEnvelope> mailbox;
        /**
         * Bounded producer registrations for awaitable USER-mail admission.
         * This is scheduler state, not a second dispatchable message queue:
         * entries are admission Futures, while their producer continuation may
         * retain a prepared payload only under the explicit target-side byte
         * reservation and AsyncSendAdmissionLoan. Registration, cancellation
         * and slot transfer linearize under mailboxAccountingLock; Future
         * publication always occurs after that lock is released.
         */
        private final ArrayDeque<MailboxAdmissionWaiter> pendingAsyncSends =
                new ArrayDeque<>();
        private final int maxPendingAsyncSends;
        private boolean asyncSendAdmissionSealed;
        private Throwable asyncSendAdmissionFailure;
        private final ChannelRuntime.Channel<ActorOutputEnvelope> outputChannel;
        private final ActorOutputStream<Object> outputStream;
        private final ActorMemorySlice memorySlice;
        /**
         * This incarnation's private 32-bit heap: actor-relative unsigned
         * 32-bit offsets over explicitly freed native slabs, never Java
         * references or host addresses. Every actor kind has one, SHARED
         * included (SHARED changes dispatch eligibility, never heap aliasing).
         * Accessible only during this actor's own turn; closed only after
         * physical quiescence. A restart creates a new incarnation and a new
         * heap; code upgrade keeps it (spec chapter 27).
         */
        // Replaced only by a committed hot upgrade, on this actor's own turn.
        private volatile ActorNativeArena heap;
        /** Code generation of this incarnation (spec ch. 27); bumped by a committed upgrade. */
        private volatile long codeGeneration = 1;
        /** Changes with every code generation and every restart: older continuations no longer run. */
        private volatile long turnFence = 1;
        // The existing spawn contract allows queued mail before readiness. A
        // health monitor can only attach after startup. Degraded defaults to deny.
        private volatile DataHealth dataHealth = DataHealth.HEALTHY;
        private boolean dataQuarantined;

        private boolean canMonitorData() {
            return !closed.get() && !stopped.get() && !finalized && !sealing && !forceKillFenced
                    && !endRequested && restart == null
                    && ref.readyFuture.isDone() && !ref.readyFuture.isCompletedExceptionally();
        }

        private void requireHealthyData() {
            if (dataHealth != DataHealth.HEALTHY) throw new ActorUnhealthyException(ref.id());
        }

        /** A program's own actor: its failure stays its own. Set before publication. */
        private boolean programActor;
        /** Only in tests, see {@link AttoActorBoundaryCheckV1}. Told what happens under lifecycleLock. */
        private AttoActorBoundaryCheckV1 boundary;
        /** Its state can undo a failed step, so that it can restart. Own turn only. */
        private boolean restartable;
        /** What {@link #restartable} is once the start is over. */
        private boolean mayRestart;
        /** A failed incarnation that is being replaced. Guarded by lifecycleLock. */
        private PendingRestart restart;
        /** The program ends: this actor cancels its receives on its next turn. Guarded by lifecycleLock. */
        private PendingRestart programEnd;
        /** The on_start or tear_down that waits now. Guarded by lifecycleLock. */
        private WaitingHook hook;
        /** When this actor failed within the last {@link #RESTART_WINDOW_NANOS}. Own turn only. */
        private final ArrayDeque<Long> failures = new ArrayDeque<>();
        /** Null unless the installed code is on trial. Set on this actor's own turn, cleared by {@link #endTrial} only. */
        private volatile UpgradeTrial trial;
        /** The message whose receive last began, until it is settled, or -1. Own turn only. */
        private long startedReceive = -1L;
        /** Guarded by lifecycleLock: a requested upgrade waiting for generation N to drain. */
        private PendingUpgrade<M> pendingUpgrade;
        // Reserved from scheduler selection through migration and publication.
        // Guarded by lifecycleLock, including host admission and finalization.
        private PendingUpgrade<M> runningUpgrade;
        /** Guarded by lifecycleLock: a committed upgrade still filtering mail queued under N. */
        private PendingUpgrade<M> filteringUpgrade;
        private long upgradeFilterRemaining;
        /** What the installed code reads, as its upgrade declared it; null before the first. Guarded by lifecycleLock. */
        private Predicate<? super M> installedReads;
        private final Set<ActorShardLease> shardLeases = ConcurrentHashMap.newKeySet();
        private final Set<ActorShardSnapshotLease> shardSnapshotLeases = ConcurrentHashMap.newKeySet();
        /** Guarded by lifecycleLock; private and shared shard bytes both counted. */
        private long shardReservedBytes;
        private final AtomicBoolean scheduled = new AtomicBoolean();
        /** Per-dispatch identity, guarded by lifecycleLock. A stale queued
         * runnable can never consume a newer scheduled=false->true claim. */
        private Object scheduledDispatchToken;
        private final AtomicBoolean stopped = new AtomicBoolean();
        /** Set under lifecycleLock by gracefulStop; no further user admissions. */
        private boolean sealing;
        // After `stop!`, while the mail that was accepted before it is handled. Such a
        // receive may still start actors. Guarded by lifecycleLock, like sealing.
        private boolean draining;
        /** Guarded by lifecycleLock: a graceful stop came while the actor was starting. */
        private boolean stopsWhenStarted;
        // Lifetime-affine structured owner: never transferred before physical
        // finalization, even if the original group closes during cancellation.
        private final AtomicReference<ActorGroupId> managedByGroup = new AtomicReference<>();
        private volatile boolean forceKillFenced;
        private final ActorChargeLedger actorChargeLedger;
        private final AtomicLong sharedMailboxBytes = new AtomicLong();
        private final AtomicLong outputBytes = new AtomicLong();
        private long nextOutputSequence;
        private final Object mailboxAccountingLock = new Object();
        private int queuedMessages;
        private int queuedUserMessages;
        /** Separate control-lane quota; never borrow user mailbox headroom. */
        private int queuedContinuations;
        private long nextUserMessageSequence;
        private long lastProcessedUserMessageSequence = -1L;
        /** Accepted here, and published when its sender's step commits. Guarded by lifecycleLock. */
        private final java.util.LinkedHashSet<StepMail> reservedMail = new java.util.LinkedHashSet<>();
        /** What this actor's running step has sent, in order. Own turn only. */
        private final ArrayList<StepMail> heldMail = new ArrayList<>();
        private static final int MAX_PENDING_DRAIN_WAITERS = 1_024;
        private final ArrayList<DrainWaiter> pendingDrains = new ArrayList<>();
        private ActorInboxMail<M> activeMail;
        /** The sender of a receive that crashed; the stop that follows answers it. */
        private SourceReplyReceipt crashedReply;
        /**
         * Route frames of accepted pipeline mail by mailbox sequence; null until
         * the first. A frame leaves when its receive is complete, or when this
         * actor has ended. Retirement takes the route session's lock, which is
         * held while that session sends, so it never runs under lifecycleLock.
         */
        private HashMap<Long, ActorPipelineRouteSession.MailFrame> pipelineFrames;
        /** Receive-only permit persists across logical source suspension. */
        private ActorReceiveAdmission receiveAdmission;
        /** One live permit in the currently single-writer physical scheduler. */
        private ActorReceiveAdmission.Permit activeReceivePermit;
        private boolean reentrantSourceReceives;
        private record RetainedReceive<T>(ActorInboxMail<T> mail,
                                           ActorReceiveAdmission.Permit permit) { }
        private final HashMap<Long, RetainedReceive<M>> retainedReceives = new HashMap<>();
        // A bounded out-of-order window prevents unbounded settlement history
        // while the first receive in the window is awaiting external work.
        private final HashSet<Long> completedReceiveSequences = new HashSet<>();
        /**
         * Separate actor-owned receipts: the currently RUNNING callback may
         * coexist with a fully reserved continuation mailbox.
         */
        private final ActorContinuationLedger continuationLedger =
                new ActorContinuationLedger(INTERNAL_CONTINUATION_SLOTS + 1);
        /** Bounded control channel: completion threads enqueue, never invoke guest code. */
        private final ChannelRuntime.Channel<MessageEnvelope> continuationMailbox =
                ChannelRuntime.Channel.runtimePrivateMailbox(INTERNAL_CONTINUATION_SLOTS);
        /**
         * Runtime-minted SourceTask commands, isolated from ordinary Future
         * continuations so actor STOP can discard the latter while retaining
         * the former for authenticated lexical cleanup.
         */
        private final ChannelRuntime.Channel<MessageEnvelope> sourceTaskMailbox =
                ChannelRuntime.Channel.runtimePrivateMailbox(INTERNAL_CONTINUATION_SLOTS);
        /** True while one source receive owns actor state across suspension. */
        private boolean sourceReceiveSuspended;
        private final Object lifecycleLock = new Object();
        // Lazy, actor-incarnation-local physical resource receipts; guarded by lifecycleLock.
        private ActorPhysicalRetirementRegistry physicalResources;
        private final OresMutex.ActorGuardDomain executionDomain = new OresMutex.ActorGuardDomain();
        private int activeTurns;
        /** Payload/credit state retained by sendAsync before mailbox publication. Guarded by lifecycleLock. */
        private int activeAsyncSendAdmissions;
        private boolean carrierActive;
        /** Physical worker currently owning this actor lane, guarded by lifecycleLock.
         * Not an affinity requirement: a later turn may use a different worker. */
        private Thread carrierOwnerThread;
        /**
         * Set when the currently executing actor envelope enqueues a source
         * continuation. The batch must then unwind through TurnExecutor before
         * any queued continuation is admitted, otherwise rt cooperate would
         * merely rotate work on the same physical carrier.
         */
        private boolean sourceHandoffRequested;
        private OresScheduler sourceScheduler;
        // Source-scheduler shutdown must not invoke arbitrary synchronous
        // Future/cancellation callbacks while holding lifecycleLock.
        // guarded by lifecycleLock; only one close worker per actor.
        private boolean sourceSchedulerClosing;
        private boolean sourceStopCleanupPending;
        private boolean pendingOperationRevocationPending;
        private int pendingStopFutureNotifications;
        private int pendingStopDrainNotifications;
        private int pendingChildStopDispatches;
        private boolean sourceStopCleanupActive;
        private boolean sourceStopCleanupAborted;
        private boolean sourceSchedulerCloseFinished;
        private Throwable sourceSchedulerCloseFailure;
        /** self.end()/self.end_with_cleanup(...) lifecycle state; guarded by lifecycleLock. */
        private boolean endRequested;
        private Runnable finalCleanup;
        private boolean finalCleanupStarted;
        private volatile boolean finalCleanupActive;
        /** Graceful source teardown is a reserved once-only actor turn. */
        // schedule() is also called outside lifecycleLock by host stops and
        // producer threads. Its admission read must see the shutdown request.
        private volatile boolean gracefulTeardownPending;
        private boolean gracefulTeardownStarted;
        private boolean gracefulTeardownActive;
        /** Cancellation, fatal failure and runtime close revoke all further
         * guest finalization callbacks, even if teardown already began. */
        private volatile boolean gracefulTeardownRevoked;
        /** Set when this actor ended only because its parent did. It is a
         * cancellation to observers, but its state is intact: tear_down runs. */
        private Throwable parentEnded;
        /** Permanent: no guest code may start here again, nor in a child that stops later. */
        private boolean guestRevoked;
        // finalized seals actor authority; the host barrier joins post-monitor notifications.
        private boolean finalized;
        private boolean finalizationReady;
        private boolean finalizationPublished;
        /** Runs the step that sourceSchedulerClosing or finalizationPublished stands for. Guarded by lifecycleLock. */
        private Thread endingThread;
        private boolean finalizationDeferred;
        private ActorOwnedGuestState retiringState;
        // Guarded by lifecycleLock. Even rolled-back admission excludes leaf proof.
        private boolean everAdmittedChild;
        private volatile ActorTurnWatchdog.Lease watchdogLease;
        private long turnStartedWallNanos;
        private long turnStartedCpuNanos = -1L;
        private long untrustedFuelRemaining;
        private long untrustedSafepoints;
        /** One live logical quota cohort per untrusted actor. Guarded by lifecycleLock. */
        private volatile UntrustedLogicalQuota activeUntrustedSourceQuota;
        private int activeUntrustedSourceTaskCount;
        /** Timed admission persists until both guest quiescence and terminal drain. */
        private int activeUntrustedTimedAdmissions;
        private Behavior<M> behavior;

        private ActorCell(
                ActorRef<M> ref,
                ActorKind kind,
                IsolatePolicy policy,
                BehaviorFactory<M> behaviorFactory,
                boolean trustedFactory,
                SharedCodeImageStore.CodeImage codeImage,
                ActorCodeExecutor codeExecutor,
                String codeActorType,
                SupervisorStrategy.SourceSlot directorSourceSlot,
                ActorCell<?> parent, ActorSupervisorControlLane selectedControl,
                IsolatedActorPools.Pool ownPool) {
            this.ownPool = ownPool;
            this.selectedControl = selectedControl;
            this.storageActorOrdinal = nextStorageActorOrdinal.getAndIncrement();
            if (storageActorOrdinal <= 0) {
                throw new IllegalStateException("runtime WAL actor slot sequence exhausted");
            }
            this.ref = ref;
            this.kind = kind;
            // Conservative physical stage: even ordinary actors have a
            // single active receive until parallel stack/state lowering is
            // independently proven. The serial qualifier is retained below.
            this.receiveAdmission = ActorReceiveAdmission.concurrent(ref.generation(), 1);
            this.dispatchLane = dispatcher() instanceof ActorAffinityDispatcher lanes
                    ? lanes.reserveLane() : -1;
            this.policy = policy;
            this.actorChargeLedger = new ActorChargeLedger(policy.maxHeapBytes());
            this.behaviorFactory = behaviorFactory;
            this.trustedFactory = trustedFactory;
            this.codeImage = codeImage;
            this.codeExecutor = codeExecutor;
            this.codeActorType = codeActorType;
            this.directorSourceSlot = directorSourceSlot;
            this.parent = parent;
            // USER mail and runtime continuations are physically distinct
            // channels. Do not inflate the USER channel with CONTROL headroom.
            // These are runtime-private, bounded Channel<T> buffers with one
            // lock per mailbox, not global guest select arms. The three queues
            // are never exposed to guest SelectSet; general actor outputs
            // intentionally keep the fully selectable channel semantics.
            this.mailbox = ChannelRuntime.Channel.runtimePrivateMailbox(policy.maxMailboxMessages());
            // Producer-waiter retention is a separate resource from queued
            // mailbox depth. Payload byte accounting still constrains the
            // retained message snapshots themselves.
            this.maxPendingAsyncSends = MAX_PENDING_ASYNC_SENDS;
            this.outputChannel = new ChannelRuntime.Channel<>(
                    Math.max(1, policy.maxMailboxMessages()));
            this.outputStream = new ActorOutputStream<>(
                    ref.id(), outputChannel);
            ref.outputStream = outputStream;
            actorOutputStreams.add(outputStream);
            this.memorySlice = isPrivateKind(kind)
                    ? new ActorMemorySlice(ref.id(), policy.maxHeapBytes(), actorChargeLedger)
                    : null;
            this.heap = newHeap();
        }

        private void observeBoundary() {
            if (!AttoActorBoundaryCheckV1.ON) return;
            boundary = new AttoActorBoundaryCheckV1(ref.id() + (codeActorType == null ? "" : " " + codeActorType));
            boundary.spawn(false);
        }

        /** Ready for mail, unless a stop came first. An upgrade may have waited for that. */
        private void observeStartedLocked() {
            if (boundary == null || stopped.get()) return;
            boundary.started();
            observeRouteLocked();
        }

        /**
         * An upgrade is due once the mail that only the present code can read is handled. A message
         * that this turn has taken from the mailbox, but not begun, came before the upgrade.
         */
        private void observeRouteLocked() {
            if (boundary != null && pendingUpgrade != null && !mailInHand) boundary.route(pendingUpgrade.oldMail == 0);
        }

        /** Takes no new mail from outside, and finishes what it has. */
        private void sealLocked() {
            if (boundary != null && !sealing) boundary.stop();
            sealing = true;
        }

        /** Every turn of this actor runs here, and nowhere else. */
        private ExecutorService dispatcher() {
            return ownPool != null ? ownPool.carrier() : dispatcherFor(kind);
        }

        private void installStartup(StartupArguments startup) {
            if (startup.bytes() == 0) return;
            if (kind == ActorKind.UNTRUSTED)
                throw new SecurityException("untrusted actor startup arguments are not admitted");
            actorChargeLedger.reserve(ActorChargeLedger.Kind.STARTUP, startup.bytes(), bytes -> {
                if (isPrivateKind(kind)) reservePrivateRuntimeBytes(bytes, ref.id(), "actor startup");
                else reserveSharedRuntimeBytes(bytes, "actor startup");
            });
            pendingStartup = startup;
        }

        private StartupArguments takeStartup() {
            synchronized (lifecycleLock) {
                StartupArguments packet = pendingStartup;
                pendingStartup = StartupArguments.EMPTY;
                return packet;
            }
        }

        private void releaseStartup(StartupArguments packet) {
            if (packet.bytes() != 0) actorChargeLedger.release(ActorChargeLedger.Kind.STARTUP,
                    packet.bytes(), bytes -> {
                        if (isPrivateKind(kind)) releasePrivateRuntimeBytes(bytes, ref.id());
                        else releaseSharedRuntimeBytes(bytes);
                    });
        }

        /** A fresh heap for this incarnation, charged to its policy and the runtime budget. */
        private ActorNativeArena newHeap() {
            return new ActorNativeArena(
                    policy.maxHeapBytes(),
                    this::requireHeapOwner,
                    bytes -> {
                        try { chargeHeap(bytes); }
                        catch (RuntimeException full) {
                            // The state kept for a trial goes before an allocation has to fail for it.
                            if (!giveUp(trial)) throw full;
                            chargeHeap(bytes);
                        }
                        presentTrial();
                        return () -> actorChargeLedger.release(ActorChargeLedger.Kind.HEAP,
                                bytes, ActorRuntime.this::releaseSharedRuntimeBytes);
                    });
        }

        private void chargeHeap(long bytes) {
            actorChargeLedger.reserve(ActorChargeLedger.Kind.HEAP, bytes, n -> reserveSharedRuntimeBytes(n, "actor heap"));
        }

        /** Guarded by lifecycleLock: nothing of the current generation is in flight. */
        private boolean generationDrainedLocked() {
            return continuationMailbox.isEmpty()
                    && sourceTaskMailbox.isEmpty()
                    && pendingOperations.isEmpty()
                    && !sourceReceiveSuspended;
        }

        /** Host request: freeze, drain, then switch on this actor's own turn. */
        private OresFuture<ActorUpgrade.Result> requestUpgrade(ActorUpgrade<M> plan) {
            ActorCodeExecutor current = codeExecutor;
            if ((current != null) != (plan.sourceCandidate != null)) {
                throw new IllegalArgumentException(current != null
                        ? "compiled source actors upgrade only through ActorUpgrade.source_checkpoint"
                        : "ActorUpgrade.source_checkpoint applies only to compiled source actors");
            }
            boolean sameMessages = current != null && requireCompatibleSourceCandidate(current, plan.sourceCandidate)
                    .messageAbiSha256().equals(current.upgradeIdentity(codeActorType).messageAbiSha256());
            if (current != null) sourceVersions = true;
            if (policy.adversarial()) {
                throw new SecurityException("adversarial actors cannot be hot-upgraded");
            }
            PendingUpgrade<M> pending = new PendingUpgrade<>(plan);
            pending.sameMessages = sameMessages;
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized) throw terminated(ref);
                if (sourcePipe != null)
                    throw new IllegalStateException("graph-bound source actor cannot change its checked code image");
                if (pendingUpgrade != null || runningUpgrade != null || filteringUpgrade != null) {
                    throw new IllegalStateException("actor " + ref.id() + " already has an upgrade in progress");
                }
                if (!plan.handOff) pending.oldMail = mailbox.lastQueued(mail -> !readByNext(pending, mail));
                pendingUpgrade = pending;
                observeRouteLocked();
            }
            pending.deadline = ActorUpgrade.TIMERS.schedule(() -> expireUpgrade(pending),
                    plan.drain_deadline.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            schedule();
            return pending.result;
        }

        /**
         * Deadline: generation N did not drain in time. ROLL_BACK keeps N
         * installed. CANCEL first cancels N's owned Futures and allows one more
         * deadline for their continuations to finish on N, then rolls back.
         */
        private void expireUpgrade(PendingUpgrade<M> pending) {
            List<OresFuture<?>> toCancel = null;
            synchronized (lifecycleLock) {
                if (pendingUpgrade != pending) return; // already switched or aborted
                if (pending.plan.deadlinePolicy == ActorUpgrade.DeadlinePolicy.CANCEL
                        && !pending.cancelIssued) {
                    pending.cancelIssued = true;
                    pending.leftMail = pending.oldMail; // rejected after the switch, and counted
                    pending.oldMail = 0;
                    observeRouteLocked();
                    if (boundary != null) boundary.late(true);
                    toCancel = new ArrayList<>(pendingOperations);
                    pending.cancelledWork = toCancel.size();
                } else {
                    pendingUpgrade = null;
                    if (boundary != null) {
                        boundary.late(false);
                        boundary.route(false); // it waited for something else than a receive
                    }
                }
            }
            if (toCancel != null) {
                pending.deadline = ActorUpgrade.TIMERS.schedule(() -> expireUpgrade(pending),
                        pending.plan.drain_deadline.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
                for (OresFuture<?> future : toCancel) future.cancel(false);
                schedule();
                return;
            }
            pending.settle(ActorUpgrade.Outcome.ROLLED_BACK_DRAIN_TIMEOUT, codeGeneration, false, "");
            schedule(); // admission resumes
        }

        /**
         * Same actor type, same declared state schema, DATA ABI and CONTROL
         * contract; the candidate is bound to its own whitelisted image.
         * Returns the candidate's identity (codeSha256 may differ).
         */
        private SourceUpgradeIdentity requireCompatibleSourceCandidate(
                ActorCodeExecutor current, ActorCodeExecutor candidate) {
            if (candidate == current) {
                throw new IllegalArgumentException(
                        "source upgrade candidate is the installed executor");
            }
            SharedCodeImageStore.CodeImage candidateImage = candidate.codeImage();
            if (candidateImage == null) {
                throw new SecurityException(
                        "source upgrade candidate must be identity-bound to a CodeImage");
            }
            if (candidate.lacksStorage(codeActorType) && !current.lacksStorage(codeActorType)) {
                throw new IllegalArgumentException("E_PERSISTENCE_IO: the new version of " + codeActorType
                        + " is durable, but this actor has no storage");
            }
            SourceUpgradeIdentity installed = current.upgradeIdentity(codeActorType);
            SourceUpgradeIdentity next = candidate.upgradeIdentity(codeActorType);
            String mismatch = installed.incompatibilityWith(next);
            // The way back to the code whose state is kept needs no declaration. Without one, only that state will do.
            if (mismatch != null && !returnsToKept(candidate)) {
                throw new IllegalArgumentException(
                        "source upgrade of " + codeActorType + " changes its " + mismatch);
            }
            return next;
        }

        /** The actor's own context, for one version's code and the references this upgrade moves. */
        private static ActorContext<Object> upgradeContext(ActorContext<Object> actor,
                Optional<SharedCodeImageStore.CodeImage> image, ActorUpgradeReferences references) {
            return new ActorContext<>() {
                @Override public ActorRef<Object> self() { return actor.self(); }
                @Override public ActorRuntime runtime() { return actor.runtime(); }
                @Override public IsolatePolicy policy() { return actor.policy(); }
                @Override public ActorKind kind() { return actor.kind(); }
                @Override public ActorNativeArena heap() { return actor.heap(); }
                @Override public Optional<ActorMemorySlice> privateMemory() { return actor.privateMemory(); }
                @Override public Optional<SharedCodeImageStore.CodeImage> codeImage() { return image; }
                @Override public Optional<ActorUpgradeReferences> upgradeReferences() { return Optional.ofNullable(references); }
            };
        }

        private CarriedState checkpointOf(ActorCodeExecutor code, ActorOwnedGuestState state,
                ActorContext<Object> context) throws Exception {
            ActorUpgradeReferences references = new ActorUpgradeReferences();
            return new CarriedState(bounded(code.snapshotActorState(
                    codeActorType, state, upgradeContext(context, context.codeImage(), references))), null, references);
        }

        private static byte[] bounded(byte[] checkpoint) {
            if (Objects.requireNonNull(checkpoint, "source actor checkpoint").length > MAX_SOURCE_CHECKPOINT_BYTES) {
                throw new IllegalStateException("source actor checkpoint exceeds " + MAX_SOURCE_CHECKPOINT_BYTES + " bytes");
            }
            return checkpoint;
        }

        /** {@code from}'s checkpoint on its way to {@code to}: through the downgrade block of {@code from}, if that is the way. */
        private CarriedState carriedTo(ActorCodeExecutor to, ActorCodeExecutor from, CarriedState state,
                ActorContext<Object> context) throws Exception {
            SourceUpgradeIdentity old = from.upgradeIdentity(codeActorType), next = to.upgradeIdentity(codeActorType);
            String mismatch = old.incompatibilityWith(next);
            if (mismatch != null) throw new IllegalStateException("the state has no way to this version: it changes the " + mismatch);
            if (!old.migratesStateTo(next)) return state;
            if (old.upgradesByBlockTo(next) || !old.downgradesByBlockTo(next))
                return new CarriedState(state.bytes(), old.stateDescriptor(), state.references());
            return new CarriedState(bounded(from.downgradeActorState(codeActorType, next.stateDescriptor(), state.bytes().clone(),
                    upgradeContext(context, context.codeImage(), state.references()))), null, state.references());
        }

        /** The state as {@code code} has it, in the actor's present heap. */
        private ActorOwnedGuestState restoredState(ActorCodeExecutor code, CarriedState state,
                ActorContext<Object> context) throws Exception {
            ActorOwnedGuestState restored = Objects.requireNonNull(underCodeOf(code, context, state.references(), on ->
                    state.migratesFrom() != null
                            ? code.migrateActorState(codeActorType, state.migratesFrom(), state.bytes().clone(), on)
                            : code.restoreActorState(codeActorType, state.bytes().clone(), on)), "restored source actor state");
            try {
                if (!ref.id().equals(restored.ownerActorId())) {
                    throw new SecurityException("restored source actor state names a different owner");
                }
                boolean reentrant = kind != ActorKind.UNTRUSTED && !restored.serialReceive() && restored.reentrantSourceReceive();
                if (restored.serialReceive() != receiveAdmission.isSerialReceive() || reentrant != reentrantSourceReceives) {
                    throw new SecurityException("source upgrade changes the receive admission contract");
                }
                return restored;
            } catch (RuntimeException | Error failure) {
                closeSourceStateQuietly(restored);
                throw failure;
            }
        }

        // ---- Trial of an upgrade ----

        private boolean returnsToKept(ActorCodeExecutor candidate) {
            UpgradeTrial onTrial = trial;
            return onTrial != null && onTrial.code.codeImage() == candidate.codeImage();
        }

        /** Own turn, between two steps. */
        private boolean changedOnTrial(UpgradeTrial onTrial) {
            // Of an object in a field, only its owner can tell whether it has changed.
            return onTrial.changes != 0 || codeExecutor.committedState(codeActorType, codeActorState) == null;
        }

        /** The actor has just left {@code code} with the state {@code before}. Without memory for that, it goes on without a trial. */
        private void beginTrial(ActorCodeExecutor code, CarriedState before, Predicate<Object> reads) {
            UpgradeTrial begun = new UpgradeTrial(this, code, before, reads);
            try {
                actorChargeLedger.reserve(ActorChargeLedger.Kind.HEAP, before.bytes().length, n -> {
                    synchronized (memoryBudgetLock) {
                        reserveSharedRuntimeBytes(n, "state kept for an upgrade's trial");
                        keptStates.add(begun);
                    }
                });
            } catch (RuntimeException full) {
                codeExecutor.keepsNoState(codeActorType);
                return;
            }
            codeExecutor.trialKeeps(codeActorType, code); // first, as another thread may end the trial at once
            trial = begun;
            presentTrial();
        }

        /** The trial, or null if there is none or the runtime has taken back the kept state. Not under a lock. */
        private UpgradeTrial presentTrial() {
            UpgradeTrial onTrial = trial;
            if (onTrial == null || !onTrial.taken) return onTrial;
            giveUp(onTrial);
            return null;
        }

        /** Ends the trial because memory is short. False if it has ended already. */
        private boolean giveUp(UpgradeTrial onTrial) {
            if (!endTrial(onTrial)) return false;
            if (codeExecutor != null) codeExecutor.keepsNoState(codeActorType);
            return true;
        }

        /** The trial goes on with {@code present}, unless another thread has ended it. */
        private void continueTrial(ActorCodeExecutor present, UpgradeTrial onTrial) {
            if (trial != onTrial) return;
            restartTrial(onTrial);
            present.trialKeeps(codeActorType, onTrial.code);
            if (trial != onTrial) present.trialKeeps(codeActorType, null);
        }

        /** Forgets the earlier state. False if that has happened already. */
        private boolean endTrial(UpgradeTrial ended) {
            if (ended == null) return false;
            long timer;
            synchronized (lifecycleLock) {
                if (trial != ended) return false;
                trial = null;
                timer = ended.timer;
            }
            if (timer != 0) MonotonicTimerDriver.shared().cancel(timer);
            actorChargeLedger.release(ActorChargeLedger.Kind.HEAP, ended.state.bytes().length, n -> {
                synchronized (memoryBudgetLock) {
                    if (keptStates.remove(ended)) releaseSharedRuntimeBytes(n); // otherwise it was taken back
                }
            });
            if (codeExecutor != null) codeExecutor.trialKeeps(codeActorType, null);
            return true;
        }

        /** The present code has to prove itself from now on. */
        private void restartTrial(UpgradeTrial onTrial) {
            synchronized (lifecycleLock) {
                onTrial.receives = 0;
                onTrial.since = System.nanoTime();
            }
        }

        private void finishedOnTrial(UpgradeTrial onTrial) {
            long left;
            synchronized (lifecycleLock) {
                if (++onTrial.receives < trialReceives) return;
                left = onTrial.since + trialNanos - System.nanoTime();
                if (left > 0 && onTrial.timed) return;
                onTrial.timed = left > 0;
            }
            if (left <= 0) {
                endTrial(onTrial);
                return;
            }
            try {
                onTrial.timer = MonotonicTimerDriver.shared().armAfter(left, () -> trialTimePassed(onTrial));
            } catch (RejectedExecutionException timersFull) {
                synchronized (lifecycleLock) { onTrial.timed = false; } // the next receive looks again
            }
        }

        private void trialTimePassed(UpgradeTrial onTrial) {
            synchronized (lifecycleLock) {
                onTrial.timed = false;
                if (onTrial.receives < trialReceives || onTrial.since + trialNanos - System.nanoTime() > 0) return;
            }
            endTrial(onTrial);
        }

        /**
         * The next incarnation of an actor whose code has failed for good: on the earlier code, with the present
         * state carried back if that works, or else with the kept one. The heap is new and empty.
         */
        private ActorOwnedGuestState startEarlier(PendingRestart pending, UpgradeTrial onTrial,
                ActorContext<Object> context) throws Exception {
            ActorCodeExecutor failed = codeExecutor, code = onTrial.code;
            boolean sameCode = failed.codeImage() == code.codeImage();
            Object committed = null;
            if (!sameCode && !pending.keptOnly && onTrial.changes != 0) {
                try {
                    committed = startValues(code, carriedTo(code, failed, pending.present, context), context);
                } catch (VirtualMachineError | ThreadDeath fatal) {
                    throw fatal;
                } catch (Throwable noWayBack) {
                    // The kept state it is.
                }
            }
            boolean exact = committed == null;
            if (exact) {
                pending.keptOnly = true;
                committed = Objects.requireNonNull(startValues(code, onTrial.state, context), "kept actor state");
            }
            if (!sameCode) installEarlier(failed, onTrial);
            if (exact) endTrial(onTrial);
            else continueTrial(code, onTrial);
            long lost = exact ? onTrial.changes : 0;
            underCodeOf(failed, context, on -> { failed.wentBack(codeActorType, code, pending.cause, lost); return null; });
            Object start = committed;
            return underCodeOf(code, context, on -> code.restartActor(codeActorType, start, on));
        }

        /**
         * A version that was published while the code failed for good comes first (rule 24): the next incarnation
         * starts on it, with the last committed state, and the trial goes on. Gives what it starts from, or null if
         * there is no such version or the state does not get there. Then the actor goes back.
         */
        private Object startWaiting(PendingRestart pending, UpgradeTrial onTrial, ActorContext<Object> context) {
            PendingUpgrade<M> next;
            synchronized (lifecycleLock) {
                next = pendingUpgrade;
                if (next == null || next.plan.handOff || next.plan.sourceCandidate == null
                        || returnsToKept(next.plan.sourceCandidate)) return null;
                pendingUpgrade = null;
                runningUpgrade = next;
            }
            ActorCodeExecutor failed = codeExecutor, code = next.plan.sourceCandidate;
            Object start;
            try {
                requireCompatibleSourceCandidate(failed, code);
                ActorOwnedGuestState restored = restoredState(code, carriedTo(code, failed, pending.present, context), context);
                try {
                    start = Objects.requireNonNull(code.committedState(codeActorType, restored), "migrated actor state");
                    // If its start fails, the actor goes back from here.
                    pending.present = underCodeOf(code, context, on -> checkpointOf(code, restored, on));
                } finally {
                    closeSourceStateQuietly(restored);
                }
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable noWay) {
                synchronized (lifecycleLock) { runningUpgrade = null; }
                next.settle(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, codeGeneration, false, noWay.getClass().getName());
                return null;
            }
            // Mail for the failed code only has nobody left to read it. It is counted, as after a cancel.
            install(failed, code, next.plan.admits_queued, next);
            pending.back = false;
            continueTrial(code, onTrial);
            return start;
        }

        /** What {@code code} starts an incarnation from, given such a state. */
        private Object startValues(ActorCodeExecutor code, CarriedState state, ActorContext<Object> context) throws Exception {
            ActorOwnedGuestState restored = restoredState(code, state, context);
            try { return code.committedState(codeActorType, restored); }
            finally { closeSourceStateQuietly(restored); }
        }

        /** Puts the earlier code in place of the one that failed. */
        @SuppressWarnings("unchecked")
        private void installEarlier(ActorCodeExecutor failed, UpgradeTrial onTrial) {
            ActorCodeExecutor code = onTrial.code;
            PendingUpgrade<M> back = new PendingUpgrade<>((ActorUpgrade<M>) ActorUpgrade.source_checkpoint(code)
                    .admits_queued(onTrial.reads == null ? mail -> true : onTrial.reads));
            back.result.whenCompleteRuntime((result, ignored) -> {
                if (result != null && result.rejectedMail() != 0) failed.lostMail(codeActorType, result.rejectedMail());
            });
            install(failed, code, (Predicate<? super M>) (Predicate<?>) onTrial.reads, back);
        }

        /** Puts {@code code} in place of the one that failed, and looks which waiting mail it can read. */
        private void install(ActorCodeExecutor failed, ActorCodeExecutor code, Predicate<? super M> reads, PendingUpgrade<M> change) {
            change.sameMessages = sameMessages(failed, code);
            synchronized (lifecycleLock) {
                codeExecutor = code;
                codeImage = code.codeImage();
                codeGeneration++;
                turnFence++;
                if (directorSourceSlot != null) directorSourceSlot.commit(ref.generation(), code);
                installedReads = reads;
                if (runningUpgrade == change) runningUpgrade = null;
                PendingUpgrade<M> filtering = filteringUpgrade;
                if (filtering != null) ActorUpgrade.TIMERS.execute(filtering::settleCommitted);
                change.generation = codeGeneration;
                upgradeFilterRemaining = change.leftMail = mailbox.lastQueued(mail -> !readByNext(change, mail));
                filteringUpgrade = change.leftMail == 0 ? null : change;
                for (StepMail mail : reservedMail) {
                    if (mail.lost == null && !readByNext(change, MessageEnvelope.message(
                            mail.value, mail.release, mail.sender, nextUserMessageSequence, mail.trace, mail.reply)))
                        mail.lost = () -> failed.lostMail(codeActorType, 1);
                }
                PendingUpgrade<M> next = pendingUpgrade;
                if (next != null && !next.plan.handOff) {
                    // It was asked for while the other code was installed.
                    next.sameMessages = sameMessages(code, next.plan.sourceCandidate);
                    next.oldMail = Math.max(change.leftMail, mailbox.lastQueued(mail -> !readByNext(next, mail)));
                }
            }
            if (change.leftMail == 0) change.settleCommitted();
        }

        private boolean sameMessages(ActorCodeExecutor one, ActorCodeExecutor other) {
            return one.upgradeIdentity(codeActorType).messageAbiSha256().equals(other.upgradeIdentity(codeActorType).messageAbiSha256());
        }

        /** The next incarnation did not start. On trial that is a failure for good (rule 24), and not the actor's end. */
        private boolean startsEarlierInstead(PendingRestart failed, UpgradeTrial onTrial, Throwable failure) {
            if (onTrial == null || failed.back && failed.keptOnly || actorFailureKind(failure) != ActorFailureKind.FAILURE
                    || refusedByProgramEnd(failure)) return false;
            PendingRestart next = new PendingRestart(failure);
            next.back = true;
            next.trial = onTrial;
            next.keptOnly = failed.back || failed.keptOnly;
            next.present = failed.present;
            List<OresFuture<?>> pending;
            OresScheduler scheduler;
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized || forceKillFenced || closed.get() || endRequested || trial != onTrial) return false;
                if (boundary != null) boundary.failed();
                restart = next;
                turnFence++;
                pending = List.copyOf(pendingOperations);
                scheduler = sourceScheduler;
            }
            failures.clear();
            return endIncarnation(next, pending, scheduler);
        }

        /**
         * Source actor switch: checkpoint generation N's state with its own
         * executor, restore it under the candidate, then publish executor,
         * image and state together. Nothing is published on failure.
         */
        private void runSourceUpgrade(PendingUpgrade<M> pending, ActorContext<M> context) {
            ActorCodeExecutor candidate = pending.plan.sourceCandidate;
            ActorCodeExecutor previous = codeExecutor;
            ActorOwnedGuestState previousState = codeActorState;
            ActorOwnedGuestState restored = null;
            boolean undoable = false;
            UpgradeTrial onTrial = presentTrial();
            boolean exact = false;
            CarriedState before = null;
            @SuppressWarnings("unchecked")
            ActorContext<Object> sourceContext = (ActorContext<Object>) (ActorContext<?>) context;
            try {
                requireCompatibleSourceCandidate(previous, candidate);
                Objects.requireNonNull(previousState, "source actor state");
                boolean returns = onTrial != null && returnsToKept(candidate);
                exact = returns && (!changedOnTrial(onTrial) || pending.plan.wantsKept && onTrial.changes <= pending.plan.mayLose);
                if (exact) pending.lostChanges = onTrial.changes;
                if (!exact) {
                    try {
                        before = checkpointOf(previous, previousState, sourceContext);
                        restored = restoredState(candidate, carriedTo(candidate, previous, before, sourceContext), sourceContext);
                    } catch (VirtualMachineError | ThreadDeath fatal) {
                        throw fatal;
                    } catch (Throwable noWayBack) {
                        if (!returns || onTrial.changes > pending.plan.mayLose) throw noWayBack;
                        exact = true;
                        pending.lostChanges = onTrial.changes;
                    }
                }
                if (exact) restored = restoredState(candidate, onTrial.state, sourceContext);
                undoable = restartable && restored.trackSteps();
            } catch (VirtualMachineError | ThreadDeath fatal) {
                closeSourceStateQuietly(restored);
                throw fatal;
            } catch (Throwable failure) {
                closeSourceStateQuietly(restored);
                boolean terminated;
                synchronized (lifecycleLock) {
                    terminated = stopped.get() || finalized;
                    runningUpgrade = null;
                    if (boundary != null && !finalized) boundary.switched(false);
                }
                pending.settle(terminated ? ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED
                        : ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, codeGeneration, false,
                        terminated ? "" : failure.getClass().getName());
                schedule();
                return;
            }
            boolean settleNow = false;
            boolean terminated;
            @SuppressWarnings("unchecked")
            Predicate<Object> readBefore = (Predicate<Object>) (Predicate<?>) installedReads;
            boolean begins = onTrial == null && undoable && !pending.plan.handOff && (trialReceives != 0 || trialNanos != 0)
                    && previous.codeImage() != candidate.codeImage()
                    && previous.committedState(codeActorType, previousState) != null;
            synchronized (lifecycleLock) {
                terminated = stopped.get() || finalized;
                if (!terminated) {
                    // Executor, image and state are published together.
                    codeExecutor = candidate;
                    codeImage = candidate.codeImage();
                    codeActorState = restored;
                    restartable = mayRestart = undoable;
                    codeGeneration++;
                    turnFence++;
                    if (directorSourceSlot != null) {
                        directorSourceSlot.commit(ref.generation(), candidate);
                    }
                    long queued = mailToFilterLocked(pending);
                    pending.heapMigrated = false;
                    pending.generation = codeGeneration;
                    upgradeFilterRemaining = queued;
                    installedReads = pending.plan.handOff ? null : pending.plan.admits_queued;
                    settleNow = queued == 0;
                    filteringUpgrade = settleNow ? null : pending;
                }
                runningUpgrade = null;
                if (boundary != null && !finalized) boundary.switched(!terminated);
            }
            if (terminated) {
                closeSourceStateQuietly(restored);
                pending.settle(ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED, codeGeneration, false, "");
                return;
            }
            // Generation N is drained, so nothing can still hold its state.
            closeSourceStateQuietly(previousState);
            if (begins) beginTrial(previous, before, readBefore);
            else if (exact) endTrial(onTrial);
            else if (onTrial != null) continueTrial(candidate, onTrial);
            if (settleNow) pending.settleCommitted();
            schedule();
        }

        /** Ends a step: what it changed is no longer undone by a failure (atto-spec S-67). */
        private void commitStep() {
            // A start that waits is not repeated, but each of its steps counts.
            if ((restartable || mayRestart && hook != null && hook.start) && codeActorState != null) {
                UpgradeTrial onTrial = trial;
                if (onTrial != null && codeActorState.stepChanged()) onTrial.changes++;
                codeActorState.commitStep();
            }
            publishHeldMail();
        }

        private void publishHeldMail() {
            if (heldMail.isEmpty()) return;
            List<StepMail> sent = List.copyOf(heldMail);
            heldMail.clear();
            for (StepMail mail : sent) mail.publish();
        }

        private void discardHeldMail() {
            List<StepMail> sent = List.copyOf(heldMail);
            heldMail.clear();
            for (StepMail mail : sent) mail.discard("Sender failed");
        }

        /** A turn of a cancelled receive or task has ended. What its cleanup wrote is there after the restart. */
        private void commitCleanupTurn() {
            if (restart != null) commitStep();
        }

        private void cleanupFailed(Throwable failure, boolean panic) {
            synchronized (lifecycleLock) {
                if (restart == null || codeActorState == null) return;
                if (panic && restart.cleanupPanic == null) restart.cleanupPanic = failure;
            }
            codeActorState.rollbackStep();
            discardHeldMail();
            codeExecutor.reportCleanupFailure(codeActorType, failure);
            OresScheduler scheduler = sourceScheduler;
            if (panic && scheduler != null) scheduler.endRunningCleanups();
        }

        private boolean endedByItself() {
            if (!programActor) return false;
            Throwable cause = ref.terminationCause.get();
            return cause != null && actorFailureKind(cause) == ActorFailureKind.FAILURE
                    && !refusedByProgramEnd(cause) && !finalizationFailed;
        }

        /**
         * {@code main} has returned, and the actor could no longer send to
         * another. What should happen then is open (atto-spec S-68). The program
         * fails, as without restarts: a restart would hide the lost message.
         */
        private static boolean refusedByProgramEnd(Throwable failure) {
            for (int depth = 0; failure != null && depth < 16; failure = failure.getCause(), depth++) {
                if (failure instanceof ActorSealedException) return true;
            }
            return false;
        }

        /**
         * A turn of a program's actor failed. Undoes the step that failed and
         * cancels the other receives and tasks of this incarnation; {@link
         * #runRestart} then starts the next one. The actor keeps its identity, its
         * {@link ActorRef}s, its children and the mail that has not started. False if
         * the failure must end the actor.
         */
        private boolean beginRestart(Throwable failure) {
            if (!programActor || actorFailureKind(failure) != ActorFailureKind.FAILURE
                    || refusedByProgramEnd(failure)) return false;
            if (failedInCleanup(failure)) return true;
            boolean starting;
            synchronized (lifecycleLock) {
                if (hook != null && !hook.start) return false; // it was ending anyway
                starting = hook != null;
            }
            // The normal fail/STOP path fences admission, discards the staged
            // reply and settles its receipt only after stopping. Never enqueue
            // a fresh incarnation that no longer has a live protocol handle.
            if (codeActorState != null && codeActorState.terminalRequestFailure()) {
                synchronized (lifecycleLock) {
                    if (crashedReply != null) return false;
                }
            }
            long now = System.nanoTime();
            while (!failures.isEmpty() && now - failures.peekFirst() > RESTART_WINDOW_NANOS) failures.removeFirst();
            UpgradeTrial onTrial = presentTrial();
            // A failed start is not repeated, but on trial the earlier code gets the
            // actor back. Nor is a pipe stage: its message is lost, and the pipe has
            // to report that.
            boolean again = (restartable || starting && mayRestart && onTrial != null)
                    && restart == null && codeActorState != null && sourcePipe == null;
            PendingRestart started = new PendingRestart(failure);
            if (again) {
                started.back = starting || failures.size() >= MAX_RESTARTS;
                if (!started.back || onTrial != null) {
                    codeActorState.rollbackStep();
                    started.keptOnly = codeExecutor.committedState(codeActorType, codeActorState) == null;
                    started.back |= started.keptOnly;
                }
                again = !started.back || onTrial != null;
                if (started.back) started.trial = onTrial;
            }
            List<OresFuture<?>> pending;
            OresScheduler scheduler;
            List<SourceReplyReceipt> unanswered = new ArrayList<>();
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized || forceKillFenced || closed.get() || endRequested
                        || runningUpgrade != null) return false;
                if (again) {
                    if (boundary != null) boundary.failed();
                    restart = started;
                    turnFence++;
                    if (starting) hook = null;
                    restartable = mayRestart;
                }
                pending = List.copyOf(pendingOperations);
                scheduler = sourceScheduler;
                if (again) takeOpenRepliesLocked(unanswered);
            }
            if (!again) {
                codeExecutor.reportFailure(codeActorType, failure, false);
                return false;
            }
            if (onTrial != null) restartTrial(onTrial);
            if (started.back) failures.clear();
            else failures.addLast(now);
            String why = requestFailureText(failure);
            for (SourceReplyReceipt reply : unanswered) reply.failWithActor(why);
            return endIncarnation(started, pending, scheduler);
        }

        /** Cancels what is left of a failed incarnation. {@link #runRestart} follows once that and the delay are over. */
        private boolean endIncarnation(PendingRestart started, List<OresFuture<?>> pending, OresScheduler scheduler) {
            Throwable failure = started.cause;
            try {
                long delay = RESTART_BACKOFF_NANOS << Math.max(0, failures.size() - 1);
                MonotonicTimerDriver.shared().armAfter(delay, () -> restartDelayPassed(started));
            } catch (RejectedExecutionException timersFull) {
                restartDelayPassed(started);
            }
            try {
                started.cleanupTimer = MonotonicTimerDriver.shared().armAfter(
                        RESTART_CLEANUP_NANOS, () -> restartCleanupOverdue(started));
            } catch (RejectedExecutionException timersFull) {
                // Without a limit the restart still waits for the cleanup.
            }
            return cancelForRestart(started, pending, scheduler, failure);
        }

        /**
         * As for STOP: cancel outside lifecycleLock, and let every task of this
         * actor unwind on its own turns before its memory goes.
         */
        private boolean cancelForRestart(PendingRestart started, List<OresFuture<?>> pending,
                OresScheduler scheduler, Throwable failure) {
            try {
                Throwable refused = null;
                if (scheduler != null && failure != null && codeExecutor.isPanic(failure)) scheduler.endRunningCleanups();
                Set<OresFuture<?>> kept = scheduler == null ? Set.of() : scheduler.futuresOfRunningCleanups();
                for (OresFuture<?> future : pending) {
                    if (kept.contains(future)) continue;
                    try { future.cancel(false); }
                    catch (RuntimeException | Error next) { refused = accumulateCleanupFailure(refused, next); }
                }
                if (scheduler != null) scheduler.cancelActorTasks(this::schedule);
                if (refused instanceof RuntimeException next) throw next;
                if (refused instanceof Error next) throw next;
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) recordFinalizationFailure(cleanup);
                else if (cleanup != failure) failure.addSuppressed(cleanup);
                return false;
            } finally {
                synchronized (lifecycleLock) { started.cancelled = true; }
            }
            return true;
        }

        /**
         * The program ends with a failure. The receives and tasks that wait are
         * cancelled and clean up, and no new receive begins. The future completes
         * when they have ended, or at once if nothing here can clean up.
         */
        private CompletableFuture<Void> holdForProgramEnd(long deadline) {
            CompletableFuture<Void> held = new CompletableFuture<>();
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized || forceKillFenced || closed.get() || codeActorState == null
                        || programEnd != null || runningUpgrade != null || hook != null) {
                    // An on_start that waits ends with the stop, and a tear_down goes on.
                    held.complete(null);
                    return held;
                }
                if (restart != null) {
                    // It failed and is cleaning up already. Now it ends instead of restarting.
                    if (restart.starting || restart.held != null) {
                        held.complete(null);
                        return held;
                    }
                    restart.held = held;
                    restart.delayPassed = true;
                    if (boundary != null) boundary.shut();
                } else {
                    if (boundary != null) boundary.shut();
                    programEnd = new PendingRestart(null);
                    programEnd.held = held;
                    programEnd.delayPassed = true;
                    PendingRestart ending = programEnd;
                    try {
                        ending.cleanupTimer = MonotonicTimerDriver.shared().armAfter(
                                Math.max(1, deadline - System.nanoTime()), () -> restartCleanupOverdue(ending));
                    } catch (RejectedExecutionException timersFull) {
                        // The program stops waiting at its deadline anyway.
                    }
                }
            }
            schedule();
            return held;
        }

        private boolean hasTearDown() {
            synchronized (lifecycleLock) {
                return !stopped.get() && codeExecutor != null && codeActorState != null
                        && codeExecutor.hasTearDown(codeActorType);
            }
        }

        /** On the actor's own turn, with none of its code running. */
        private void beginProgramEnd(PendingRestart ending) {
            synchronized (lifecycleLock) {
                if (restart != null) {
                    // A message failed since. That incarnation is over, and has no tear_down.
                    restart.held = ending.held;
                    restart.delayPassed = true;
                }
            }
            if (betweenIncarnations()) {
                if (ending.cleanupTimer != 0) MonotonicTimerDriver.shared().cancel(ending.cleanupTimer);
                return;
            }
            commitStep();
            List<OresFuture<?>> pending;
            OresScheduler scheduler;
            synchronized (lifecycleLock) {
                restart = ending;
                turnFence++;
                pending = List.copyOf(pendingOperations);
                scheduler = sourceScheduler;
            }
            cancelForRestart(ending, pending, scheduler, null);
        }

        /** Every receive of this actor has ended. What its cleanup wrote is there for tear_down. */
        private void holdForTearDown(PendingRestart ending) {
            commitStep();
            List<SourceReplyReceipt> unanswered = new ArrayList<>();
            synchronized (lifecycleLock) {
                takeOpenRepliesLocked(unanswered);
                releaseReceivePermitLocked();
                for (RetainedReceive<M> receive : retainedReceives.values()) receive.permit().close();
                retainedReceives.clear();
                sourceReceiveSuspended = false;
                activeMail = null;
                ending.holding = true;
            }
            for (SourceReplyReceipt reply : unanswered) reply.failWithActor("The actor stopped before it answered");
            ending.held.complete(null);
        }

        /**
         * A receive of the failed incarnation was in its own cleanup when it was
         * cancelled, and failed before it came to a wait. The restart goes on.
         */
        private boolean failedInCleanup(Throwable failure) {
            SourceReplyReceipt reply;
            synchronized (lifecycleLock) {
                if (restart == null || restart.starting || stopped.get()) return false;
                reply = crashedReply;
                crashedReply = null;
            }
            cleanupFailed(failure, codeExecutor.isPanic(failure));
            if (reply != null) reply.fail(SourceRequestError.NO_ANSWER, requestFailureText(failure));
            return true;
        }

        /** It has run before. Its state is gone, and a later turn makes the next one. */
        private boolean betweenIncarnations() {
            synchronized (lifecycleLock) { return restart != null; }
        }

        private void restartDelayPassed(PendingRestart waiting) {
            synchronized (lifecycleLock) { waiting.delayPassed = true; }
            schedule();
        }

        private void restartCleanupOverdue(PendingRestart waiting) {
            synchronized (lifecycleLock) { waiting.overdue = true; }
            schedule();
        }

        /** The cleanup took too long, and what still waits has to be dropped. Guarded by lifecycleLock. */
        private boolean restartDropDueLocked() {
            return restart.overdue && restart.cancelled && !restart.dropped && !restartReadyLocked();
        }

        /** Nothing of the failed incarnation is in flight any more. Guarded by lifecycleLock. */
        private boolean restartReadyLocked() {
            return restart.cancelled && restart.delayPassed
                    && sourceTaskMailbox.isEmpty() && pendingOperations.isEmpty()
                    && (sourceScheduler == null || sourceScheduler.actorStopPhysicallyQuiescent());
        }

        /** Starts the next incarnation on this actor's own turn. A failure in here ends the actor. */
        private void runRestart(PendingRestart pending, ActorContext<M> context) throws Exception {
            @SuppressWarnings("unchecked")
            ActorContext<Object> sourceContext = (ActorContext<Object>) (ActorContext<?>) context;
            OresScheduler oldScheduler = sourceScheduler;
            boolean drop;
            synchronized (lifecycleLock) {
                drop = restartDropDueLocked();
                if (drop) pending.dropped = true;
            }
            if (drop) {
                if (oldScheduler != null) oldScheduler.dropActorTasks(
                        new IllegalStateException("the cleanup before the restart took longer than 5 s"));
                return; // the restart follows when the last of them has gone
            }
            if (pending.cleanupTimer != 0) MonotonicTimerDriver.shared().cancel(pending.cleanupTimer);
            if (pending.held != null) {
                holdForTearDown(pending);
                return;
            }
            if (oldScheduler != null && oldScheduler.hasIncompleteCleanup()) throw rethrowable(pending.cause);
            synchronized (lifecycleLock) { pending.starting = true; }
            UpgradeTrial onTrial = pending.trial != null ? pending.trial : presentTrial();
            Object committed = null;
            // What a cleanup wrote and sent counts. A cleanup that failed has undone its own step.
            commitStep();
            if (codeActorState != null) {
                committed = codeExecutor.committedState(codeActorType, codeActorState);
                if (committed == null) {
                    if (onTrial == null) throw rethrowable(pending.cause);
                    pending.back = pending.keptOnly = true;
                }
                if (onTrial != null && !pending.keptOnly) {
                    try { pending.present = checkpointOf(codeExecutor, codeActorState, sourceContext); }
                    catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                    catch (Throwable unreadable) { pending.keptOnly = true; }
                }
            }
            ActorNativeArena oldHeap = heap;
            java.util.TreeSet<Long> abandoned = new java.util.TreeSet<>();
            synchronized (lifecycleLock) {
                closeSourceStateQuietly(codeActorState);
                codeActorState = null;
                sourceScheduler = null;
                if (frameArena != null) frameArena.retireQuiesced();
                frameArena = null;
                releaseReceivePermitLocked();
                for (RetainedReceive<M> receive : retainedReceives.values()) receive.permit().close();
                abandoned.addAll(retainedReceives.keySet());
                retainedReceives.clear();
                sourceReceiveSuspended = false;
                activeMail = null;
                staticSelectCursors.clear();
                if (startedReceive >= 0) abandoned.add(startedReceive);
                if (boundary != null && !stopped.get()) boundary.restarted(sealing);
            }
            if (oldScheduler != null) closeReplacedScheduler(oldScheduler);
            retireQuietly(oldHeap);
            codeExecutor.reportFailure(codeActorType, pending.cause, true);
            ActorOwnedGuestState created;
            try {
                heap = newHeap();
                if (pending.back && !pending.keptOnly && pending.present != null) {
                    Object start = startWaiting(pending, onTrial, sourceContext);
                    if (start != null) committed = start;
                }
                ActorCodeExecutor code = codeExecutor;
                Object start = committed;
                created = Objects.requireNonNull(pending.back ? startEarlier(pending, onTrial, sourceContext)
                        : underCodeOf(code, sourceContext, on -> code.restartActor(codeActorType, start, on)), "restarted source actor state");
                if (!created.ownerActorId().equals(ref.id()) || !created.trackSteps()
                        || created.serialReceive() != receiveAdmission.isSerialReceive())
                    throw new SecurityException("restarted source actor state differs from the state it replaces");
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                discardHeldMail(); // what this on_start sent
                if (!startsEarlierInstead(pending, onTrial, failure)) throw failure;
                for (long sequence : abandoned) markMessageProcessed(sequence);
                return;
            }
            // What on_start has written is a change too.
            if (onTrial != null && trial == onTrial && !pending.back
                    && !committed.equals(codeExecutor.committedState(codeActorType, created))) onTrial.changes++;
            synchronized (lifecycleLock) {
                codeActorState = created;
                turnFence++; // the cleanup may have left continuations of its own
                if (restart == pending) {
                    restart = null;
                    dataQuarantined = false;
                    dataHealth = DataHealth.HEALTHY;
                }
            }
            // What on_start sent goes out before anyone can see this actor as idle.
            if (!beginStartHook()) {
                if (boundary != null) synchronized (lifecycleLock) { observeStartedLocked(); }
                publishHeldMail();
            }
            // The abandoned messages count as handled, so that a drain can finish.
            for (long sequence : abandoned) markMessageProcessed(sequence);
        }

        /** After the state of a new incarnation is in place. True if its on_start waits. */
        private boolean beginStartHook() {
            OresFuture<?> task = codeExecutor.startHook(codeActorType, codeActorState);
            if (task == null) return false;
            synchronized (lifecycleLock) {
                hook = new WaitingHook(true, null, null, task);
                restartable = false; // a start that fails is not repeated
            }
            task.whenCompleteRuntime((ignored, failure) -> schedule());
            return true;
        }

        /** Guarded by lifecycleLock: the hook has to begin, or has ended. */
        private boolean hookDueLocked() {
            return hook != null && (hook.task != null ? hook.task.isDone()
                    : !sourceReceiveSuspended && retainedReceives.isEmpty());
        }

        /** On the actor's own turn, with none of its code running. */
        private void runHook(WaitingHook due, ActorContext<M> context) throws Exception {
            if (due.task == null) {
                beginTearDown(due, context);
                return;
            }
            Throwable failure = null;
            try { due.task.join(); }
            catch (java.util.concurrent.CompletionException | java.util.concurrent.CancellationException ended) {
                failure = OresFuture.unwrap(ended);
            }
            if (due.start) {
                if (failure != null) throw rethrowable(failure);
                codeExecutor.startHookDone(codeActorType, codeActorState);
                boolean ready;
                synchronized (lifecycleLock) {
                    if (hook == due) hook = null;
                    observeStartedLocked();
                    restartable = mayRestart;
                    ready = !stopped.get() && !forceKillFenced;
                }
                commitStep();
                // Never under lifecycleLock, as for a start that does not wait.
                if (ready && !ref.readyFuture.isDone()) ref.readyFuture.completeFromRuntime(null);
                stopIfAsked();
                return;
            }
            if (failure == null) commitStep();
            else discardHeldMail();
            synchronized (lifecycleLock) {
                if (hook != due) return;
                hook = null;
                gracefulTeardownStarted = true;
            }
            if (failure != null) recordFinalizationFailure(failure);
            terminateTree(due.cause, due.ending);
        }

        private void beginTearDown(WaitingHook due, ActorContext<M> context) {
            @SuppressWarnings("unchecked")
            ActorContext<Object> sourceContext = (ActorContext<Object>) (ActorContext<?>) context;
            OresScheduler cancelled = null;
            synchronized (lifecycleLock) {
                if (restart != null) {
                    // The program's end cancelled all tasks. These are new ones.
                    restart = null;
                    turnFence++;
                    cancelled = sourceScheduler;
                    sourceScheduler = null;
                    if (frameArena != null) frameArena.retireQuiesced();
                    frameArena = null;
                }
            }
            if (cancelled != null) closeReplacedScheduler(cancelled);
            OresFuture<?> task = codeExecutor.startTearDown(codeActorType, codeActorState, sourceContext);
            synchronized (lifecycleLock) { due.task = task; }
            task.whenCompleteRuntime((ignored, failure) -> schedule());
        }

        /** Its tasks are gone; only its timers and its pool are left to close. */
        private void closeReplacedScheduler(OresScheduler scheduler) {
            Runnable close = scheduler::close;
            Thread.ofVirtual().name("ores-actor-" + ref.id() + "-scheduler-close").start(
                    topologyReceipt == null ? close
                            : topologyReceipt.auxiliary("actor_scheduler_close_virtual", close));
        }

        private static RuntimeException rethrowable(Throwable cause) {
            if (cause instanceof Error error) throw error;
            return cause instanceof RuntimeException runtime ? runtime : new RuntimeException(cause);
        }

        private void closeSourceStateQuietly(ActorOwnedGuestState state) {
            if (state == null) return;
            try {
                if (state instanceof SealedActorStateRegion sealed) sealed.close();
                else state.releaseState();
            }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) { recordFinalizationFailure(failure); }
        }

        /** Runs on this actor's turn, with nothing of generation N in flight. */
        private void runUpgrade(PendingUpgrade<M> pending, ActorContext<M> context) {
            if (pending.deadline != null) pending.deadline.cancel(false);
            if (pending.plan.sourceCandidate != null) {
                runSourceUpgrade(pending, context);
                return;
            }
            ActorUpgrade<M> plan = pending.plan;
            ActorNativeArena fresh = null;
            Behavior<M> next;
            try {
                if (plan.migrate != null) {
                    fresh = newHeap();
                    next = plan.migrate.migrate(behavior, heap, fresh, context);
                } else {
                    next = plan.rebind.rebind(behavior, context);
                }
                Objects.requireNonNull(next, "upgrade returned a null behavior");
                if (isPrivateKind(kind) && !trustedFactory) {
                    validatePrivateBehaviorState(ref.id(), next);
                }
            } catch (VirtualMachineError | ThreadDeath fatal) {
                retireQuietly(fresh);
                throw fatal;
            } catch (Throwable failure) {
                // Copy-then-switch: generation N and its heap were never touched.
                retireQuietly(fresh);
                boolean terminated;
                synchronized (lifecycleLock) {
                    terminated = stopped.get() || finalized;
                    runningUpgrade = null;
                    if (boundary != null && !finalized) boundary.switched(false);
                }
                pending.settle(terminated ? ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED
                        : ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, codeGeneration, false,
                        terminated ? "" : failure.getClass().getName());
                schedule();
                return;
            }
            ActorNativeArena retired = null;
            boolean settleNow = false;
            boolean terminated;
            synchronized (lifecycleLock) {
                terminated = stopped.get() || finalized;
                if (!terminated) {
                // Behavior, heap and generation are published together.
                behavior = next;
                if (fresh != null) {
                    retired = heap;
                    heap = fresh;
                }
                codeGeneration++;
                turnFence++;
                long queued = mailToFilterLocked(pending);
                pending.heapMigrated = fresh != null;
                pending.generation = codeGeneration;
                upgradeFilterRemaining = queued;
                installedReads = pending.plan.handOff ? null : pending.plan.admits_queued;
                settleNow = queued == 0;
                filteringUpgrade = settleNow ? null : pending;
                }
                runningUpgrade = null;
                if (boundary != null && !finalized) boundary.switched(!terminated);
            }
            if (terminated) {
                retireQuietly(fresh);
                pending.settle(ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED, codeGeneration, false, "");
                return;
            }
            // Generation N is drained, so nothing can still hold the old heap.
            retireQuietly(retired);
            if (settleNow) pending.settleCommitted();
            schedule();
        }

        /**
         * How many messages from the head of the queue the switch must still judge. A sender
         * that holds a slot but has not published yet is checked when it publishes.
         */
        private long mailToFilterLocked(PendingUpgrade<M> upgrade) {
            if (!upgrade.plan.handOff) return upgrade.leftMail;
            synchronized (mailboxAccountingLock) {
                return queuedUserMessages - reservedMail.size();
            }
        }

        /** Whether generation N+1 reads this queued message. */
        @SuppressWarnings("unchecked")
        private boolean readByNext(PendingUpgrade<M> upgrade, MessageEnvelope mail) {
            if (!upgrade.plan.admits_queued.test((M) mail.value())) return false;
            if (upgrade.plan.sourceCandidate == null || upgrade.sameMessages) return true;
            // Only a request and an enum value say which type their sender meant. For any other, the types decide.
            if (mail.sourceReply() != null) return upgrade.plan.sourceCandidate.readsRequest(codeActorType, mail.value());
            return mail.value() instanceof NominalEnumValue
                    && upgrade.plan.sourceCandidate.messageFor(codeActorType, mail.value()) != null;
        }

        /**
         * A sender learns at once that no version will read its message (spec
         * ch. 27 rule 19). Guarded by lifecycleLock.
         */
        @SuppressWarnings("unchecked")
        private void requireReadable(Object message, SourceReplyReceipt request) {
            PendingUpgrade<M> next = pendingUpgrade != null ? pendingUpgrade : runningUpgrade;
            ActorUpgrade<M> plan = next == null || next.plan.handOff ? null : next.plan;
            boolean readNow = (installedReads == null || installedReads.test((M) message))
                    && reads(codeExecutor, message, request);
            boolean sameType = plan == null || plan.sourceCandidate == null || next.sameMessages;
            if (plan != null && (!plan.admits_queued.test((M) message) || !reads(plan.sourceCandidate, message, request)
                    || !sameType && readNow && request == null && !(message instanceof NominalEnumValue)))
                throw new ActorMessageClosedException(ref.id());
            if (readNow) return;
            if (plan == null) throw new ActorMessageClosedException(ref.id());
            throw new ActorMailboxFullException(ref.id(), "reads this message once it has switched to its next code");
        }

        private boolean reads(ActorCodeExecutor code, Object message, SourceReplyReceipt request) {
            if (code == null || !sourceVersions || message == null) return true;
            return request != null ? code.readsRequest(codeActorType, message)
                    : code.messageFor(codeActorType, message) != null;
        }

        /** The queued mail of generation N ran, and nothing of it is in flight. Guarded by lifecycleLock. */
        private boolean upgradeReadyLocked() {
            return pendingUpgrade != null && hook == null && pendingUpgrade.oldMail == 0 && generationDrainedLocked()
                    && (reservedMail.isEmpty() || pendingUpgrade.plan.handOff || pendingUpgrade.cancelIssued);
        }

        /** Mail queued under generation N reaches N+1 only if it can read it. */
        private boolean rejectedByUpgrade(ActorInboxMail<M> mail, MessageEnvelope envelope) {
            PendingUpgrade<M> filtering;
            boolean last;
            synchronized (lifecycleLock) {
                filtering = filteringUpgrade;
                if (filtering == null) return false;
                last = --upgradeFilterRemaining == 0;
                if (last) filteringUpgrade = null;
            }
            boolean rejected = !readByNext(filtering, envelope);
            if (rejected) {
                filtering.rejected++;
                filtering.plan.on_rejected.accept(mail);
            }
            if (last) filtering.settleCommitted();
            return rejected;
        }

        /** The incarnation is ending: settle any unfinished upgrade off the lock. */
        private void abortUpgradesLocked() {
            PendingUpgrade<M> waiting = pendingUpgrade;
            PendingUpgrade<M> filtering = filteringUpgrade;
            PendingUpgrade<M> running = runningUpgrade;
            pendingUpgrade = null;
            runningUpgrade = null;
            filteringUpgrade = null;
            long generation = codeGeneration;
            if (waiting != null) {
                if (waiting.deadline != null) waiting.deadline.cancel(false);
                ActorUpgrade.TIMERS.execute(() -> waiting.settle(
                        ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED, generation, false, ""));
            }
            if (running != null) {
                if (running.deadline != null) running.deadline.cancel(false);
                ActorUpgrade.TIMERS.execute(() -> running.settle(
                        ActorUpgrade.Outcome.ABORTED_ACTOR_TERMINATED, generation, false, ""));
            }
            if (filtering != null) {
                ActorUpgrade.TIMERS.execute(filtering::settleCommitted);
            }
        }

        private void retireQuietly(ActorNativeArena arena) {
            if (arena == null) return;
            try {
                arena.close();
            } catch (VirtualMachineError | ThreadDeath fatal) {
                throw fatal;
            } catch (Throwable failure) {
                recordFinalizationFailure(failure);
            }
        }

        private ChannelRuntime.StaticSiteCursor staticSelectCursor(Object selectSite) {
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized) throw terminated(ref);
                return staticSelectCursors.computeIfAbsent(selectSite, ignored -> new ChannelRuntime.StaticSiteCursor());
            }
        }

        private int mailboxCapacityWithControlHeadroom() {
            return policy.maxMailboxMessages() >
                            Integer.MAX_VALUE - INTERNAL_CONTINUATION_SLOTS
                    ? Integer.MAX_VALUE
                    : policy.maxMailboxMessages() + INTERNAL_CONTINUATION_SLOTS;
        }

        /**
         * User-message capacity and runtime-control capacity are distinct.
         * Continuations may consume only the reserved control headroom; they
         * must never reduce the actor's configured user mailbox allowance.
         */
        private boolean reserveMailboxSlot() {
            synchronized (mailboxAccountingLock) {
                if (queuedUserMessages >= policy.maxMailboxMessages()) return false;
                if (queuedMessages >= mailboxCapacityWithControlHeadroom()) return false;
                queuedUserMessages++;
                queuedMessages++;
                return true;
            }
        }

        private final class AsyncSendAdmissionLoan implements AutoCloseable {
            private final AtomicBoolean released = new AtomicBoolean();

            @Override
            public void close() {
                if (!released.compareAndSet(false, true)) return;
                synchronized (lifecycleLock) {
                    if (activeAsyncSendAdmissions <= 0) {
                        throw new IllegalStateException(
                                "actor async-send admission loan underflow for " + ref.id());
                    }
                    --activeAsyncSendAdmissions;
                    if (stopped.get()) finalizeStopLocked();
                    lifecycleLock.notifyAll();
                }
                completeFinalizationOutsideLock();
            }
        }

        /**
         * Retain actor-owned memory/credit state across an awaitable send before
         * its envelope is published. Physical actor finalization must wait for
         * this loan, not merely for a logical Future terminal state.
         */
        private AsyncSendAdmissionLoan acquireAsyncSendAdmissionLoan() {
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized) throw terminated(ref);
                if (sealing) throw new ActorSealedException(ref.id());
                // Bound the entire pre-publication cohort, not only waiters
                // which have already reached pendingAsyncSends. Otherwise a
                // burst of concurrent producers could all freeze/copy payloads
                // before the waiter cap was observed.
                requireHealthyData();
                if (activeAsyncSendAdmissions >= maxPendingAsyncSends) {
                    throw new ActorSendBackpressureException(
                            ref.id(), maxPendingAsyncSends);
                }
                ++activeAsyncSendAdmissions;
                return new AsyncSendAdmissionLoan();
            }
        }

        private final class MailboxAdmissionWaiter {
            private static final int WAITING = 0;
            private static final int TRANSFERRED = 1;
            private static final int CANCELLED = 2;
            private final AtomicInteger state = new AtomicInteger(WAITING);
            private final OresFuture<Boolean> future;

            private MailboxAdmissionWaiter() {
                future = new OresFuture<>(
                        () -> cancelAsyncSendWaiter(this),
                        () -> { });
            }
        }

        /**
         * Reserve a free USER slot or atomically join the bounded producer
         * waiter set. Sharing mailboxAccountingLock with releaseMailboxSlot()
         * closes the classic lost-wakeup window between "full" and "wait".
         */
        private OresFuture<Boolean> reserveOrAwaitMailboxSlot() {
            synchronized (mailboxAccountingLock) {
                if (asyncSendAdmissionSealed || stopped.get()) {
                    Throwable failure = asyncSendAdmissionFailure;
                    return OresFuture.failed(failure == null ? terminated(ref) : failure);
                }
                if (dataHealth != DataHealth.HEALTHY)
                    return OresFuture.failed(new ActorUnhealthyException(ref.id()));
                if (queuedUserMessages < policy.maxMailboxMessages()
                        && queuedMessages < mailboxCapacityWithControlHeadroom()) {
                    queuedUserMessages++;
                    queuedMessages++;
                    return OresFuture.completed(Boolean.TRUE);
                }
                if (pendingAsyncSends.size() >= maxPendingAsyncSends) {
                    return OresFuture.failed(
                            new ActorSendBackpressureException(ref.id(), maxPendingAsyncSends));
                }
                MailboxAdmissionWaiter waiter = new MailboxAdmissionWaiter();
                pendingAsyncSends.addLast(waiter);
                return waiter.future;
            }
        }

        private boolean cancelAsyncSendWaiter(MailboxAdmissionWaiter waiter) {
            synchronized (mailboxAccountingLock) {
                if (!waiter.state.compareAndSet(
                        MailboxAdmissionWaiter.WAITING,
                        MailboxAdmissionWaiter.CANCELLED)) {
                    return false;
                }
                if (!pendingAsyncSends.remove(waiter)) {
                    throw new IllegalStateException(
                            "actor async-send waiter disappeared before cancellation for "
                                    + ref.id());
                }
                return true;
            }
        }

        /**
         * Fence future async-send registrations and detach all not-yet-
         * transferred waiters. Caller publishes failures after lifecycle and
         * accounting locks have both been released.
         */
        private Runnable sealAsyncSendAdmission(Throwable failure) {
            return detachAsyncSenders(failure, true);
        }

        private Runnable detachAsyncSenders(Throwable failure, boolean seal) {
            Objects.requireNonNull(failure, "failure");
            final List<MailboxAdmissionWaiter> detached;
            synchronized (mailboxAccountingLock) {
                if (seal) {
                    asyncSendAdmissionSealed = true;
                    if (asyncSendAdmissionFailure == null) asyncSendAdmissionFailure = failure;
                }
                if (pendingAsyncSends.isEmpty()) return () -> { };
                ArrayList<MailboxAdmissionWaiter> copy =
                        new ArrayList<>(pendingAsyncSends.size());
                while (!pendingAsyncSends.isEmpty()) {
                    MailboxAdmissionWaiter waiter = pendingAsyncSends.removeFirst();
                    if (waiter.state.compareAndSet(
                            MailboxAdmissionWaiter.WAITING,
                            MailboxAdmissionWaiter.CANCELLED)) {
                        copy.add(waiter);
                    }
                }
                detached = List.copyOf(copy);
            }
            return () -> {
                for (MailboxAdmissionWaiter waiter : detached) {
                    waiter.future.failFromRuntime(failure);
                }
            };
        }

        /**
         * A transferred slot remained counted while the old envelope left the
         * queue. Validate that the producer owns that accounting before publish.
         */
        private void validateTransferredMailboxSlot() {
            synchronized (mailboxAccountingLock) {
                if (queuedUserMessages <= 0
                        || queuedUserMessages > policy.maxMailboxMessages()
                        || queuedMessages != queuedUserMessages + queuedContinuations) {
                    throw new IllegalStateException(
                            "actor transferred mailbox-slot invariant violation for " + ref.id());
                }
            }
        }

        /**
         * A fail-closed preflight for source-task admission from a running
         * actor turn. It does not reserve a slot: the canonical reservation
         * remains in enqueueSourceTaskContinuation(), which also handles
         * external Future completions racing this initial admission.
         */
        private boolean sourceContinuationQuotaExhausted() {
            synchronized (mailboxAccountingLock) {
                return queuedContinuations >= INTERNAL_CONTINUATION_SLOTS
                        || queuedMessages >= mailboxCapacityWithControlHeadroom();
            }
        }

        private boolean reserveContinuationSlot() {
            synchronized (mailboxAccountingLock) {
                if (queuedContinuations >= INTERNAL_CONTINUATION_SLOTS) return false;
                if (queuedMessages >= mailboxCapacityWithControlHeadroom()) return false;
                queuedContinuations++;
                queuedMessages++;
                return true;
            }
        }

        private MailboxAdmissionWaiter releaseMailboxSlotLocked(boolean continuation) {
            // Validate every counter before changing any of them: a failed
            // invariant must not partially release another lane's capacity.
            if (queuedMessages <= 0
                    || queuedMessages != queuedUserMessages + queuedContinuations) {
                throw new IllegalStateException(
                        "actor mailbox accounting invariant violation for " + ref.id());
            }
            if (continuation && queuedContinuations <= 0) {
                throw new IllegalStateException(
                        "actor continuation accounting underflow for " + ref.id());
            }
            if (!continuation && queuedUserMessages <= 0) {
                throw new IllegalStateException(
                        "actor user-mailbox accounting underflow for " + ref.id());
            }

            if (!continuation && !asyncSendAdmissionSealed && !stopped.get()) {
                while (!pendingAsyncSends.isEmpty()) {
                    MailboxAdmissionWaiter waiter = pendingAsyncSends.removeFirst();
                    if (waiter.state.compareAndSet(
                            MailboxAdmissionWaiter.WAITING,
                            MailboxAdmissionWaiter.TRANSFERRED)) {
                        // Keep the USER slot counted. Ownership moves directly
                        // from the dequeued envelope to this producer.
                        return waiter;
                    }
                }
            }

            queuedMessages--;
            if (continuation) queuedContinuations--;
            else queuedUserMessages--;
            return null;
        }

        private void releaseMailboxSlot(boolean continuation) {
            MailboxAdmissionWaiter transferred;
            synchronized (mailboxAccountingLock) {
                transferred = releaseMailboxSlotLocked(continuation);
            }
            // Future publication can synchronously invoke runtime plumbing.
            // Never do it while mailboxAccountingLock is held.
            if (transferred != null) {
                Runnable hook = asyncSendCreditTransferHookForTesting;
                if (hook != null) hook.run();
                transferred.future.completeFromRuntime(Boolean.TRUE);
            }
        }

        private OresFuture<Void> drainAcceptedMessages() {
            return drainAcceptedMessages(false);
        }

        private OresFuture<Void> drainAcceptedMessages(boolean shutdownBarrier) {
            synchronized (lifecycleLock) {
                if (stopped.get() || finalized) return OresFuture.failed(terminated(ref));
                final long target = nextUserMessageSequence - 1L;
                if (lastProcessedUserMessageSequence >= target && reservedMail.isEmpty())
                    return OresFuture.completed(null);
                // Do this inside the admission monitor. Checking only for an
                // active mail outside this lock races concurrent senders and
                // misses factory/startup turns with accepted, unprocessed mail.
                // The actor cannot complete its own pending drain until it
                // yields the single-writer execution lease.
                if (!shutdownBarrier && currentActor.get() == this)
                    return OresFuture.failed(new IllegalStateException(
                            "an actor cannot drain its own active mailbox turn"));
                // Public observers are bounded independently of mailbox slots:
                // a stalled actor must not permit unlimited host-side Futures.
                // gracefulStop reserves at most one extra waiter and cannot be
                // starved by callers exhausting the public observer capacity.
                if (!shutdownBarrier && pendingDrains.size() >= MAX_PENDING_DRAIN_WAITERS)
                    return OresFuture.failed(new ActorResourceExhaustedException(ref.id()));
                OresFuture<Void> result = new OresFuture<>(() -> false, () -> { });
                DrainWaiter waiter = new DrainWaiter(target, result);
                waiter.reserved = reservedMail.size();
                for (StepMail mail : reservedMail) mail.drains.add(waiter);
                pendingDrains.add(waiter);
                return result;
            }
        }

        private void finishReceive(long sequence) {
            commitStep();
            if (codeExecutor != null) {
                @SuppressWarnings("unchecked")
                ActorContext<Object> context = (ActorContext<Object>) (ActorContext<?>) turnContext;
                try {
                    codeExecutor.receiveFinished(codeActorType, codeActorState, context);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException("actor executor failed after a receive", failure);
                }
            }
            UpgradeTrial onTrial = trial;
            if (onTrial != null) finishedOnTrial(onTrial);
            if (boundary != null) synchronized (lifecycleLock) { boundary.ended(); }
            markMessageProcessed(sequence);
        }

        private void recordPipelineFrameLocked(long sequence, ActorPipelineRouteSession.MailFrame frame) {
            if (pipelineFrames == null) pipelineFrames = new HashMap<>();
            pipelineFrames.put(sequence, frame);
        }

        private void retirePipelineFrames() {
            final List<ActorPipelineRouteSession.MailFrame> frames;
            synchronized (lifecycleLock) {
                if (pipelineFrames == null) return;
                frames = List.copyOf(pipelineFrames.values());
                pipelineFrames = null;
            }
            for (var frame : frames) ActorPipelineRouteSession.retireDelivered(frame);
        }

        private List<OresFuture<Void>> takeFinishedDrainsLocked() {
            List<OresFuture<Void>> completed = new ArrayList<>();
            for (int i = pendingDrains.size() - 1; i >= 0; --i) {
                DrainWaiter waiter = pendingDrains.get(i);
                if (waiter.reserved == 0 && waiter.sequence <= lastProcessedUserMessageSequence) {
                    pendingDrains.remove(i);
                    completed.add(waiter.completion());
                }
            }
            return completed;
        }

        /** Puts an accepted message into the mailbox. False if this code cannot read it any more. */
        @SuppressWarnings("unchecked")
        private boolean publishHeldLocked(StepMail mail) {
            try {
                requireReadable(mail.value, mail.reply);
            } catch (ActorMessageClosedException | ActorMailboxFullException switched) {
                return false; // an upgrade went ahead without waiting for it
            }
            long sequence = nextUserMessageSequence;
            if (sequence == Long.MAX_VALUE || !mailbox.tryWrite(MessageEnvelope.message(
                    mail.value, mail.release, mail.sender, sequence, mail.trace, mail.reply))) return false;
            nextUserMessageSequence = sequence + 1;
            acceptedWhileEnding();
            for (DrainWaiter waiter : mail.drains) waiter.sequence = Math.max(waiter.sequence, sequence);
            PendingUpgrade<M> next = pendingUpgrade;
            if (next != null && !next.plan.handOff && !next.cancelIssued)
                next.oldMail = mailbox.lastQueued(queued -> !readByNext(next, queued));
            observeRouteLocked();
            return true;
        }

        private void markMessageProcessed(long sequence) {
            if (sequence == startedReceive) startedReceive = -1L;
            if (pipelineFrames != null) {
                final ActorPipelineRouteSession.MailFrame frame;
                synchronized (lifecycleLock) {
                    frame = pipelineFrames == null ? null : pipelineFrames.remove(sequence);
                }
                ActorPipelineRouteSession.retireDelivered(frame);
            }
            List<OresFuture<Void>> completed;
            synchronized (lifecycleLock) {
                if (sequence != lastProcessedUserMessageSequence + 1L) {
                    if (!reentrantSourceReceives || sequence <= lastProcessedUserMessageSequence
                            || !completedReceiveSequences.add(sequence)
                            || completedReceiveSequences.size() >= REENTRANT_SOURCE_RECEIVES) {
                        throw new IllegalStateException(
                                "invalid actor message completion for " + ref.id());
                    }
                    return;
                }
                lastProcessedUserMessageSequence = sequence;
                while (completedReceiveSequences.remove(lastProcessedUserMessageSequence + 1L)) {
                    lastProcessedUserMessageSequence++;
                }
                completed = takeFinishedDrainsLocked();
            }
            // Complete outside the lifecycle monitor: Future callbacks may
            // synchronously request actor stop or another lifecycle operation.
            for (OresFuture<Void> waiter : completed) waiter.completeFromRuntime(null);
        }

        private boolean hasQueuedWork() {
            synchronized (lifecycleLock) {
                return hasQueuedWorkLocked();
            }
        }

        /**
         * Work a new turn could actually do. A turn that ends without counting a
         * ready upgrade strands it: its own schedule() saw this turn still running.
         */
        private boolean hasQueuedWorkLocked() {
            if (!stopped.get() && (programEnd != null || hookDueLocked())) return true;
            if (restart != null && !stopped.get()) return !sourceTaskMailbox.isEmpty()
                    || !restart.holding && (restartReadyLocked() || restartDropDueLocked());
            return !sourceTaskMailbox.isEmpty()
                    || (!stopped.get() && (!continuationMailbox.isEmpty()
                            || (!sourceReceiveSuspended
                                && (childControl.hasPending() || directorRetirementPending))
                            || userMailRunnableLocked()
                            || upgradeReadyLocked()));
        }

        /** A pending upgrade freezes user mail, except what only the running code can read. */
        private boolean userMailRunnableLocked() {
            return hook == null && sourceDataAdmissibleLocked() && (pendingUpgrade == null || pendingUpgrade.oldMail > 0)
                    && !mailbox.isEmpty();
        }

        private void mintTerminalNoticeIfAbsent() {
            Throwable terminalOutput = ref.terminationCause.get();
            if (terminalOutput == null || ref.terminalFailureNotice.get() != null) return;
            ref.terminalFailureNotice.compareAndSet(null, failureNotice(terminalOutput, false));
        }

        private ActorFailureNotice failureNotice(Throwable terminal, boolean cleanupIncomplete) {
            return new ActorFailureNotice(
                    ref.id(),
                    ref.generation(),
                    parent == null ? Optional.empty() : Optional.of(parent.ref.id()),
                    kind,
                    actorFailureKind(terminal),
                    nextSupervisorControlSequence(),
                    boundedDiagnosticType(terminal),
                    cleanupIncomplete,
                    ref.abandonedMail.get());
        }

        /**
         * The supervisor's limit passed before this child finished retiring.
         * Reports the failure anyway and releases nothing. The child keeps its
         * identity, actor slot and memory charge until it really retires.
         */
        private void reportIncompleteCleanup() {
            Throwable terminal = ref.terminationCause.get();
            if (terminal == null) return; // a deliberate stop is not a failure
            synchronized (parent.lifecycleLock) {
                if (cleanupReported || !parent.children.contains(this)
                        || parent.stopped.get() || parent.finalized || parent.forceKillFenced) return;
                if (!parent.childControl.publish(failureNotice(terminal, true))) return;
                cleanupReported = true;
            }
            parent.schedule();
        }

        /**
         * What lifecycle observers (ready, done, outputs) see for a terminal
         * cause (#1223): runtime-minted control exceptions without a foreign
         * cause pass through; any guest or host failure becomes the immutable
         * snapshot. The raw cause stays on the host-gated ActorRef.failure().
         */
        private Throwable observerFailure(Throwable terminal) {
            if (terminal == null) return null;
            if (terminal instanceof ActorCancelledException) return terminal;
            if (terminal instanceof ActorTerminatedException terminated
                    && terminated.getCause() == null) return terminal;
            ActorFailureNotice notice = ref.terminalFailureNotice.get();
            if (notice == null) return new ActorTerminatedException(ref.id(), kind, null);
            // One snapshot per incarnation: every observer sees the same object.
            if (observerSnapshot == null || observerSnapshot.notice() != notice) {
                observerSnapshot = new ActorFailureSnapshotException(notice, sourceFailureText(terminal, notice));
            }
            return observerSnapshot;
        }

        /** What get_ready() and await spawn report if nothing failed, but the actor never got ready. */
        private ActorTerminatedException stoppedBeforeReady() {
            return codeActorType == null ? new ActorTerminatedException(ref.id(), kind, null)
                    : new ActorTerminatedException(ref.id(), kind, "actor " + codeActorType + " stopped before it was ready", null);
        }

        /** What a caller reads in its RequestError after this actor failed. */
        private String requestFailureText(Throwable failure) {
            String text = sourceFailureText(OresFuture.unwrap(failure), null);
            return text == null ? "The actor failed" : text;
        }

        /** What a program reads about the failure of one of its actors; null for an actor of the host. */
        private String sourceFailureText(Throwable terminal, ActorFailureNotice notice) {
            if (codeActorType == null) return null;
            String why = terminal instanceof GuestErrorCause ? terminal.getMessage()
                    : notice != null && notice.failureKind() == ActorFailureKind.QUOTA_EXCEEDED ? "over its quota" : null;
            return "actor " + codeActorType + (ref.readyFuture.isDone() ? " failed" : " failed to start")
                    + (why == null || why.isEmpty() ? "" : ": " + why);
        }

        private ActorFailureSnapshotException observerSnapshot;

        /** The heap is reachable only from this incarnation's own live turn. */
        private void requireHeapOwner() {
            if (currentActor.get() != this) {
                throw new SecurityException(
                        "actor heap accessible only during its owning actor turn: " + ref.id());
            }
            if (finalized) {
                throw new IllegalStateException("actor heap retired with its incarnation: " + ref.id());
            }
        }

        private OresScheduler sourceScheduler() {
            synchronized (lifecycleLock) {
                if (sourceScheduler != null) return sourceScheduler;
                // Creation itself must linearize with STOP; otherwise an
                // already-active guest message could create a NEW, unsealed
                // source scheduler after STOP took its cancellation snapshot.
                if (stopped.get() || finalized || closed.get()) {
                    throw terminated(ref);
                }

                java.util.concurrent.Executor mailboxExecutor = command -> {
                    if (!enqueueSourceTaskContinuation(this, command)) {
                        throw new RejectedExecutionException(
                                "actor " + ref.id()
                                        + " cannot accept a source continuation");
                    }
                };

                // Untrusted task quota/cleanup behavior remains unchanged.
                // Trusted source tasks bind to the exact physical cell arena.
                ActorFrameArena frames = kind == ActorKind.UNTRUSTED
                        ? null : currentActorFrameArena();
                if (kind != ActorKind.UNTRUSTED && frames == null)
                    throw new SecurityException("trusted source scheduler requires owning actor turn");
                sourceScheduler = OresScheduler.runtimeOwned(
                        "ores-actor-" + ref.id(),
                        1,
                        mailboxExecutor,
                        Runnable::run,
                        frames);
                if (topologyReceipt != null) sourceScheduler.observeActorResumes();
                return sourceScheduler;
            }
        }

        private boolean beginTurn() {
            synchronized (lifecycleLock) {
                if ((stopped.get() && !gracefulTeardownPending && !sourceStopCleanupActive)
                        || forceKillFenced || finalized) return false;
                // The full actor execution domain (including lifecycle and resumed
                // continuations) must be entered on the single admitted carrier.
                if (!carrierActive || carrierOwnerThread != Thread.currentThread()
                        || !scheduled.get()) {
                    throw new IllegalStateException(
                            "actor turn entered without owning its physical carrier for " + ref.id());
                }
                if (activeTurns != 0) {
                    throw new IllegalStateException(
                            "actor single-writer execution lease violation for " + ref.id()
                                    + ": activeTurns=" + activeTurns);
                }
                activeTurns = 1;
                return true;
            }
        }

        private void requestEnd(Runnable cleanup) {
            synchronized (lifecycleLock) {
                if (finalized) return;
                if (endRequested) {
                    if (cleanup != null && cleanup != finalCleanup) {
                        throw new IllegalStateException(
                                "actor final cleanup is already fixed for actor "
                                        + ref.id());
                    }
                    return;
                }
                endRequested = true;
                finalCleanup = cleanup;
            }
            stop();
        }

        private void runGracefulTeardownIfNeeded(ActorContext<M> context) throws Exception {
            ActorOwnedGuestState state;
            synchronized (lifecycleLock) {
                if (!gracefulTeardownPending || gracefulTeardownStarted
                        || gracefulTeardownRevoked
                        || forceKillFenced || finalized
                        || ref.terminationCause.get() != parentEnded) return;
                gracefulTeardownStarted = true;
                gracefulTeardownActive = true;
                state = codeActorState;
            }
            try {
                if (state != null && codeExecutor != null) {
                    @SuppressWarnings("unchecked")
                    ActorContext<Object> sourceContext =
                            (ActorContext<Object>) (ActorContext<?>) context;
                    codeExecutor.tearDownActor(codeActorType, state, sourceContext);
                }
            } finally {
                synchronized (lifecycleLock) {
                    gracefulTeardownActive = false;
                    gracefulTeardownPending = false;
                    lifecycleLock.notifyAll();
                }
            }
        }

        private void runFinalCleanupIfNeeded() {
            Runnable cleanup;
            synchronized (lifecycleLock) {
                if (!endRequested
                        || finalCleanupStarted
                        || finalCleanup == null
                        || gracefulTeardownRevoked
                        || (ref.terminationCause.get() != null
                                && !gracefulTeardownStarted)) return;
                finalCleanupStarted = true;
                finalCleanupActive = true;
                cleanup = finalCleanup;
            }

            try {
                cleanup.run();
            } finally {
                synchronized (lifecycleLock) {
                    finalCleanupActive = false;
                    finalCleanup = null;
                    lifecycleLock.notifyAll();
                }
            }
        }

        private void endTurn() {
            synchronized (lifecycleLock) {
                if (!carrierActive || carrierOwnerThread != Thread.currentThread()) {
                    throw new IllegalStateException(
                            "actor turn left from a non-owning physical carrier for " + ref.id());
                }
                if (activeTurns != 1) {
                    throw new IllegalStateException(
                            "actor execution lease accounting violation for " + ref.id()
                                    + ": activeTurns=" + activeTurns);
                }
                activeTurns = 0;
                if (stopped.get()) {
                    // A local callback can no longer execute on this turn.
                    // External effects may still be outstanding; preserve the
                    // original invocation as unresolved if it was not settled.
                    childControl.transferPublishedTo(rootSupervisionControl, true);
                    finalizeStopLocked();
                }
                lifecycleLock.notifyAll();
            }
            completeFinalizationOutsideLock();
        }

        private void closeSourceSchedulerOutsideLock(OresScheduler scheduler) {
            Throwable failure = null;
            try {
                scheduler.close();
            } catch (VirtualMachineError | ThreadDeath fatal) {
                failure = fatal;
            } catch (Throwable closeFailure) {
                failure = closeFailure;
            } finally {
                synchronized (lifecycleLock) {
                    if (sourceScheduler != scheduler) {
                        failure = new IllegalStateException(
                                "actor source scheduler identity changed during close");
                    }
                    sourceSchedulerCloseFailure = failure;
                    sourceSchedulerCloseFinished = true;
                    sourceSchedulerClosing = false;
                    if (stopped.get()) finalizeStopLocked();
                    lifecycleLock.notifyAll();
                }
                completeFinalizationOutsideLock();
            }
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (failure instanceof ThreadDeath fatal) throw fatal;
            if (failure instanceof LinkageError fatal) throw fatal;
        }

        private void finalizeStopLocked() {
            if (finalized
                    || sourceSchedulerClosing
                    || sourceStopCleanupPending
                    || pendingOperationRevocationPending
                    || pendingStopFutureNotifications != 0
                    || pendingStopDrainNotifications != 0
                    || pendingChildStopDispatches != 0
                    || pendingDirectorRetirements != 0
                    || pendingCleanupFutures != 0
                    || activeTurns != 0
                    || scheduled.get()
                    || carrierActive
                    || activeAsyncSendAdmissions != 0
                    || gracefulTeardownPending
                    || !children.isEmpty()) return;
            OresScheduler scheduler = sourceScheduler;
            if (sourceStopCleanupAborted) {
                recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                        "actor source cleanup admission failed; quarantine arena"));
                lifecycleLock.notifyAll();
                return;
            }
            if (continuationLedger.hasReleaseFailure()) {
                // An ambiguous external release is not physical retirement.
                // Keep the actor identity and storage fenced, not reclaimed.
                sourceStopCleanupAborted = true;
                recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                        "actor continuation resource release incomplete; quarantine arena"));
                lifecycleLock.notifyAll();
                return;
            }
            if (continuationLedger.snapshot().running() != 0) return;
            if (scheduler != null && (!scheduler.actorStopPhysicallyQuiescent()
                    || activeUntrustedSourceTaskCount != 0
                    || activeUntrustedTimedAdmissions != 0)) return;
            try {
                if (!nativeIoLoanRetired.test(ref.id())) return;
            } catch (RuntimeException | Error gateFailure) {
                sourceStopCleanupAborted = true;
                recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                        "actor native I/O physical loan gate failed", gateFailure));
                lifecycleLock.notifyAll();
                return;
            }
            if (scheduler != null) {
                if (!sourceSchedulerCloseFinished) {
                    sourceSchedulerClosing = true;
                    try {
                        Runnable cleanup = () -> closeSourceSchedulerOutsideLock(scheduler);
                        endingThread = Thread.ofVirtual().name("ores-actor-" + ref.id() + "-scheduler-close")
                                .start(topologyReceipt == null ? cleanup : topologyReceipt.auxiliary("actor_scheduler_close_virtual", cleanup));
                    } catch (VirtualMachineError | ThreadDeath fatal) {
                        sourceSchedulerClosing = false;
                        throw fatal;
                    } catch (Throwable schedulingFailure) {
                        sourceSchedulerCloseFailure = schedulingFailure;
                        sourceSchedulerCloseFinished = true;
                        sourceSchedulerClosing = false;
                    }
                    if (!sourceSchedulerCloseFinished) return;
                }
                if (sourceSchedulerCloseFailure != null || scheduler.hasIncompleteCleanup()) {
                    recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                            "actor source cleanup incomplete; quarantine arena",
                            sourceSchedulerCloseFailure));
                    lifecycleLock.notifyAll();
                    return;
                }
            }
            // Seal receipts before draining the last admitted cleanup queue.
            // The existing runtime admissions carry no external code lease;
            // future image-lease admissions must also arrange release outside
            // lifecycleLock and a finalization retry after physical completion.
            continuationLedger.sealAll();
            sourceTaskMailbox.close();
            try { drainMailboxReservations(); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) {
                sourceStopCleanupAborted = true;
                recordFinalizationFailure(failure);
                lifecycleLock.notifyAll();
                return;
            }
            if (!continuationLedger.retirementReady()) {
                // With admission sealed and all queues drained, any surviving
                // receipt is a physical cleanup invariant violation. Do not
                // close guest state, heap, memory slice or execution domain.
                sourceStopCleanupAborted = true;
                recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                        "actor continuation receipts not retired; quarantine arena"));
                lifecycleLock.notifyAll();
                return;
            }
            if (physicalResources != null) {
                Throwable physicalFailure = physicalResources.failure();
                if (physicalFailure != null) {
                    sourceStopCleanupAborted = true;
                    recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                            "actor host physical resource release incomplete; quarantine arena",
                            physicalFailure));
                    lifecycleLock.notifyAll();
                    return;
                }
                if (!physicalResources.tryRetire()) return;
            }
            // All physical leases are quiesced. Refund failure quarantines the
            // cell before publishing finalization or releasing its identity.
            if (frameArena != null) {
                try {
                    frameArena.retireQuiesced();
                    frameArena = null;
                } catch (VirtualMachineError | ThreadDeath fatal) {
                    throw fatal;
                } catch (Throwable failure) {
                    sourceStopCleanupAborted = true;
                    recordFinalizationFailure(new OresScheduler.CleanupIncompleteError(
                            "actor continuation frame refund incomplete; quarantine arena", failure));
                    lifecycleLock.notifyAll();
                    return;
                }
            }
            abortUpgradesLocked();
            finalized = true;
            if (boundary != null) boundary.over(finalizationFailed);
            sourceScheduler = null;
            staticSelectCursors.clear();
            // STOP has already joined physical SourceTask cleanup at this
            // finalization point. Only now retire the outstanding receive
            // permit and seal its incarnation-scoped admission gate.
            releaseReceivePermitLocked();
            for (RetainedReceive<M> receive : retainedReceives.values()) receive.permit().close();
            retainedReceives.clear();
            completedReceiveSequences.clear();
            sourceReceiveSuspended = false;
            activeMail = null;
            receiveAdmission.close();
            // A compiler-lowered sealed region may only be reclaimed after
            // source tasks and their cleanup reached physical quiescence above.
            // Do not release live state on the first STOP request: closing
            // the loan arbiter fences future reads/writes and the region
            // retains its scalar storage until every finally releases.
            retiringState = codeActorState;
            codeActorState = null;
            releaseStartup(takeStartup());
            releaseStartup();
            finalizationReady = true;
            lifecycleLock.notifyAll();
        }

        private void completeFinalizationOutsideLock() {
            // A trusted receipt may run inline on an enclosing runtime operation.
            // Hand off that exceptional case to the same actor dispatcher;
            // ordinary carrier exit publishes directly, with no extra thread.
            if (Thread.holdsLock(lifecycleLock) || Thread.holdsLock(runtimeLifecycleLock)) {
                synchronized (lifecycleLock) {
                    if (!finalizationReady || finalizationPublished || finalizationDeferred) return;
                    finalizationDeferred = true;
                    try {
                        ExecutorService dispatcher = dispatcher();
                        if (dispatcher instanceof ActorAffinityDispatcher lanes) {
                            lanes.executeOnLane(dispatchLane, this::completeFinalizationOutsideLock);
                        } else {
                            dispatcher.execute(this::completeFinalizationOutsideLock);
                        }
                    } catch (RejectedExecutionException rejected) {
                        finalizationDeferred = false;
                        // Shutdown drains claimed finalizers from its physical
                        // snapshot, including queued work removed by shutdownNow.
                        if (!closed.get()) {
                            recordFinalizationFailure(rejected);
                            throw rejected;
                        }
                    }
                }
                return;
            }
            final ActorOwnedGuestState state;
            final List<ActorShardLease> leases;
            final List<ActorShardSnapshotLease> snapshots;
            synchronized (lifecycleLock) {
                if (!finalizationReady || finalizationPublished) return;
                finalizationPublished = true;
                endingThread = Thread.currentThread();
                state = retiringState;
                retiringState = null;
                leases = List.copyOf(shardLeases);
                snapshots = List.copyOf(shardSnapshotLeases);
            }
            ActorCell<?> previous = finalizingActor.get();
            finalizingActor.set(this);
            try {
                retirePipelineFrames();
                publishFinalizationOutsideLock(state, leases, snapshots);
            } finally {
                if (ownPool != null) ownPool.end();
                if (previous == null) finalizingActor.remove();
                else finalizingActor.set(previous);
            }
        }

        private void publishFinalizationOutsideLock(ActorOwnedGuestState state,
                List<ActorShardLease> leases, List<ActorShardSnapshotLease> snapshots) {
            // Only release virtual activation ownership after all physical
            // reclamation, group deregistration and parent-child finalization.
            boolean virtualPhysicalCleanupComplete = true;
            try { executionDomain.releaseAbandoned(); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) {
                virtualPhysicalCleanupComplete = false;
                recordFinalizationFailure(failure);
            }
            SealedActorStateRegion sealedState = sealedRegion(state);
            if (sealedState != null) {
                // Off the actor's turn: its heap closes below and frees the cells.
                try { sealedState.closeWithHeap(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) {
                    virtualPhysicalCleanupComplete = false;
                    recordFinalizationFailure(failure);
                }
            }
            SealedOwnedState owned = state == null ? null : state.sealedOwnedState();
            if (owned != null) {
                try { owned.close(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) {
                    virtualPhysicalCleanupComplete = false;
                    recordFinalizationFailure(failure);
                }
            }
            // Output observers, like ready/done, see the snapshot (#1223).
            mintTerminalNoticeIfAbsent();
            try { outputStream.close(observerFailure(ref.terminationCause.get())); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) {
                virtualPhysicalCleanupComplete = false;
                recordFinalizationFailure(failure);
            }
            for (ActorShardLease lease : leases) {
                try { lease.revokeFromActorStop(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) {
                    virtualPhysicalCleanupComplete = false;
                    recordFinalizationFailure(failure);
                }
            }
            for (ActorShardSnapshotLease snapshot : snapshots) {
                try { snapshot.revokeFromActorStop(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) {
                    virtualPhysicalCleanupComplete = false;
                    recordFinalizationFailure(failure);
                }
            }
            synchronized (lifecycleLock) {
                shardLeases.clear();
                shardSnapshotLeases.clear();
            }
            endTrial(trial);
            // The heap closes only here, after turns, tasks, loans and leases
            // have quiesced; outstanding read leases make close fail, which
            // quarantines the identity instead of freeing pinned memory.
            try { heap.close(); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) {
                virtualPhysicalCleanupComplete = false;
                recordFinalizationFailure(failure);
            }
            if (memorySlice != null) {
                try { memorySlice.close(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) {
                    virtualPhysicalCleanupComplete = false;
                    recordFinalizationFailure(failure);
                }
            }
            try { actorExitHook.accept(executionDomain); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) {
                virtualPhysicalCleanupComplete = false;
                recordFinalizationFailure(failure);
            }
            boolean actorAndGroupDeregistered = false;
            try { actorAndGroupDeregistered = unregisterActor(this); }
            catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
            catch (Throwable failure) { recordFinalizationFailure(failure); }
            // Cleanup-only failures are recorded into terminationCause above, so
            // mint again here. Supervisors get this immutable metadata through
            // CONTROL, never the raw Throwable.
            mintTerminalNoticeIfAbsent();
            boolean parentReleased = parent == null;
            if (parent != null) {
                try {
                    parent.childFinalized(this);
                    parentReleased = true;
                }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) { recordFinalizationFailure(failure); }
            } else {
                // The fallback is capacity only. Root must never consume a
                // worker failure on behalf of its immediate supervisor.
                try {
                    ActorFailureNotice notice = ref.terminalFailureNotice.get();
                    if (notice != null) {
                        var owner = selectedControl == null ? rootSupervisionControl : selectedControl;
                        if (!owner.publish(notice)) {
                            throw new IllegalStateException(
                                    "duplicate supervisor CONTROL publication for " + ref.id());
                        }
                        if (selectedControl != null && automaticWorkersControl)
                            scheduleWorkersControl();
                    } else {
                        if (selectedControl != null)
                            selectedControl.retireGracefully(ref.id(), ref.generation());
                        rootSupervisionControl.retireGracefully(ref.id(), ref.generation());
                    }
                }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) { recordFinalizationFailure(failure); }
            }
            if (virtualPhysicalCleanupComplete && actorAndGroupDeregistered && parentReleased) {
                try {
                    Throwable cause = ref.terminationCause.get();
                    boolean terminalReceiptRequired = cause != null
                            && virtualActorTerminalControl.registered(ref.id());
                    // Publish "CONTROL pending" in the same atomic retirement
                    // transition so a replacement cannot overtake dispatch.
                    virtualActorFences.retire(ref.id(), terminalReceiptRequired);
                    virtualActorTerminalControl.onRetired(ref.id(), cause);
                }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) { recordFinalizationFailure(failure); }
            } else {
                // Explicitly quarantine in the authoritative ledger before
                // discarding the host callback. No physical release occurred:
                // an inspector must never confuse incomplete cleanup with
                // a successful passivation.
                virtualActorFences.quarantinePhysical(ref.id());
                virtualActorTerminalControl.discardIncomplete(ref.id());
            }
            Throwable terminal = ref.terminationCause.get();
            // Decision on #1223 (2026-11-17): ready/done may be awaited by guest
            // code and other actors, so they fail with the immutable failure
            // snapshot, never the raw cause. Trusted hosts read the raw cause
            // through the host-gated ActorRef.failure().
            Throwable observerFailure = observerFailure(terminal);
            if (!ref.readyFuture.isDone()) {
                ref.readyFuture.failFromRuntime(
                        terminal == null
                                ? stoppedBeforeReady()
                                : observerFailure);
            }
            if (terminal == null) ref.doneFuture.completeFromRuntime(null);
            else ref.doneFuture.failFromRuntime(observerFailure);
            finalizedFuture.completeFromRuntime(null);
            // Publish the terminal host barrier only after every teardown step
            // above, including ActorGroup subscription drain and notifications.
            // Publish only on the conservative all-success path, before the
            // latch opens. Claimers must observe the latch, so done callbacks
            // and concurrent host observers cannot claim early.
            boolean cleanupSucceeded = virtualPhysicalCleanupComplete
                    && actorAndGroupDeregistered && parentReleased
                    && !sourceStopCleanupAborted && !ref.cleanupFailureRecorded.get();
            // Leaf-only until descendant retirement and external fences have
            // their own qualified receipts. HOST_FATAL is not qualified.
            ActorFailureNotice failureNotice = ref.terminalFailureNotice.get();
            if (cleanupSucceeded && !everAdmittedChild && failureNotice != null
                    && failureNotice.failureKind() != ActorFailureKind.HOST_FATAL) {
                ref.physicalLeafRetirementComplete = true;
            }
            if (cleanupSucceeded && ref.terminationCause.get() == null) {
                ref.cleanRetirementAvailable.set(true);
            }
            synchronized (runtimeLifecycleLock) {
                retiringActors.remove(this);
                ref.retirementBarrier.countDown();
            }
            synchronized (lifecycleLock) { lifecycleLock.notifyAll(); }
            if (parent != null && parent.behaviorFactory instanceof SupervisorStrategy.SupervisorFactory<?>) {
                // childFinalized publishes CONTROL before done callbacks and
                // the host barrier. A notice alone cannot authorize replacement.
                ref.releasedForRestart = virtualPhysicalCleanupComplete && actorAndGroupDeregistered
                        && parentReleased && !finalizationFailed;
                parent.signalDirectorRetirement(ref.releasedForRestart);
            }
        }

        private void signalDirectorRetirement(boolean released) {
            boolean reschedule = false;
            synchronized (lifecycleLock) {
                pendingDirectorRetirements--;
                if (!released) {
                    recordFinalizationFailure(new IllegalStateException("supervised child cleanup incomplete"));
                }
                if (stopped.get()) {
                    finalizeStopLocked();
                } else if (!directorRetirementPending) {
                    directorRetirementPending = true;
                    reschedule = true;
                }
            }
            // A stopped director may have been waiting only for this child.
            completeFinalizationOutsideLock();
            if (reschedule) schedule();
        }

        private void sourceTaskCleanupQuiesced() {
            synchronized (lifecycleLock) {
                if (stopped.get() && !sourceStopCleanupPending
                        && activeTurns == 0) finalizeStopLocked();
                lifecycleLock.notifyAll();
            }
            completeFinalizationOutsideLock();
        }

        private void childFinalized(ActorCell<?> child) {
            boolean reschedule = false;
            if (child.cleanupDeadline != 0) MonotonicTimerDriver.shared().cancel(child.cleanupDeadline);
            synchronized (lifecycleLock) {
                if (!children.remove(child)) {
                    throw new IllegalStateException(
                            "duplicate or foreign child finalization for " + child.ref.id());
                }
                if (behaviorFactory instanceof SupervisorStrategy.SupervisorFactory<?>) {
                    pendingDirectorRetirements++;
                }
                ActorFailureNotice notice =
                        child.ref.terminalFailureNotice.get();
                if (child.cleanupReported) {
                    // Its one failure notice was published at the deadline and is
                    // settled or transferred independently of this retirement.
                } else if (notice == null) {
                    childControl.retireGracefully(
                            child.ref.id(), child.ref.generation());
                    rootSupervisionControl.retireGracefully(
                            child.ref.id(), child.ref.generation());
                } else if (stopped.get() || finalized || forceKillFenced) {
                    childControl.retireGracefully(
                            child.ref.id(), child.ref.generation());
                    if (!rootSupervisionControl.publish(notice)) {
                        throw new IllegalStateException(
                                "duplicate root CONTROL publication for " + child.ref.id());
                    }
                } else {
                    if (!childControl.publish(notice)) {
                        throw new IllegalStateException(
                                "duplicate parent CONTROL publication for " + child.ref.id());
                    }
                    reschedule = true;
                }
                if (stopped.get() && activeTurns == 0) finalizeStopLocked();
                lifecycleLock.notifyAll();
            }
            completeFinalizationOutsideLock();
            if (reschedule) schedule();
        }

        private boolean finalized() {
            synchronized (lifecycleLock) {
                return finalized;
            }
        }

        private boolean retirementFinished() {
            return ref.retirementBarrier.getCount() == 0;
        }

        private void awaitFinalized(long remainingNanos) throws InterruptedException {
            ref.retirementBarrier.await(Math.max(0L, remainingNanos), TimeUnit.NANOSECONDS);
        }

        private void awaitSourceWork(long deadline) throws InterruptedException {
            synchronized (lifecycleLock) {
                // An actor that is already stopping still needs turns for its own cleanup.
                while (!finalized && !forceKillFenced && !sourceStopCleanupAborted && sourceScheduler != null
                        && (stopped.get() || sourceReceiveSuspended || carrierActive
                                || !sourceTaskMailbox.isEmpty())) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) return;
                    // The end of a step does not always notify, so look again soon.
                    TimeUnit.NANOSECONDS.timedWait(lifecycleLock,
                            Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(1)));
                }
            }
        }

        /**
         * Waits until this actor has ended, or something has held it for
         * {@link #CLOSE_WAIT_NANOS}. Time in which it only needs a thread does not
         * count, up to {@link #CARRIER_EXIT_WAIT_NANOS} in all.
         */
        private void awaitFinalizedUnlessHeld() throws InterruptedException {
            long begun = System.nanoTime();
            long free = begun;
            while (true) {
                awaitFinalized(TimeUnit.MILLISECONDS.toNanos(25));
                long now = System.nanoTime();
                if (retirementFinished() || now - begun >= CARRIER_EXIT_WAIT_NANOS) return;
                if (needsOnlyAThreadToEnd()) free = now;
                else if (now - free >= CLOSE_WAIT_NANOS) return;
            }
        }

        /** No turn, callback, child, open resource or missing receipt keeps this stopped actor: its next step waits for a thread. */
        private boolean needsOnlyAThreadToEnd() {
            List<ActorCell<?>> waitsFor;
            synchronized (lifecycleLock) {
                if (finalizationPublished || sourceSchedulerClosing) {
                    return switch (endingThread.getState()) {
                        case BLOCKED, WAITING, TIMED_WAITING -> false; // such as a callback that waits
                        case NEW, RUNNABLE, TERMINATED -> true;
                    };
                }
                if (finalizationReady) return true;
                if (activeTurns != 0) return false;
                if (scheduled.get()) return true;
                waitsFor = List.copyOf(children);
            }
            for (ActorCell<?> child : waitsFor) if (!child.needsOnlyAThreadToEnd()) return false;
            return !waitsFor.isEmpty();
        }

        private void cancelQueuedScheduleOnShutdown() {
            synchronized (lifecycleLock) {
                if (scheduled.get() && !carrierActive) {
                    scheduledDispatchToken = null;
                    scheduled.set(false);
                    if (stopped.get() && activeTurns == 0) finalizeStopLocked();
                    lifecycleLock.notifyAll();
                }
            }
            completeFinalizationOutsideLock();
        }

        /**
         * No carrier takes a turn after the runtime closed. A source task whose next
         * step is still queued must hear that, as if the step had been refused:
         * otherwise this actor waits for a task that waits for a carrier.
         * Nothing is queued later, because admission checks closed under the same lock.
         */
        private void discardSourceTurnsAfterClose() {
            List<ActorContinuationLedger.Admission> unrun = new ArrayList<>();
            synchronized (lifecycleLock) {
                if (!closed.get() || carrierActive || finalized) return;
                while (sourceTaskMailbox.drainOne(envelope -> {
                    releaseMailboxSlot(true);
                    unrun.add((ActorContinuationLedger.Admission) envelope.continuation());
                })) { }
            }
            for (ActorContinuationLedger.Admission turn : unrun) turn.discard();
            if (!unrun.isEmpty()) sourceTaskCleanupQuiesced();
        }

        /** Caller must hold lifecycleLock. Both output reservation and
         * actual commit enforce this same revocable actor authority. */
        private boolean acceptsActorOutputLocked() {
            return !closed.get()
                    && !finalized
                    && !gracefulTeardownRevoked
                    && !forceKillFenced
                    && (!stopped.get() || endRequested
                            || gracefulTeardownActive || finalCleanupActive);
        }

        private void reserveOutput(long bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException(
                        "actor output reservation cannot be negative");
            }
            synchronized (lifecycleLock) {
                if (closed.get()) {
                    throw new IllegalStateException("actor runtime is closed");
                }
                // self.end/self.end_with_cleanup seals the mailbox immediately, but
                // the current turn and its final cleanup retain the actor's output
                // capability until finalization closes the stream.
                if (!acceptsActorOutputLocked()) {
                    throw terminated(ref);
                }

                long current = outputBytes.get();
                long next;
                try {
                    next = Math.addExact(current, bytes);
                } catch (ArithmeticException overflow) {
                    throw new IllegalStateException(
                            "actor output memory accounting overflow",
                            overflow);
                }

                long actorAvailable = actorChargeLedger.remaining();
                if (bytes > actorAvailable) {
                    throw new IllegalStateException(
                            "actor output memory limit exceeded for "
                                    + ref.id()
                                    + ": requested=" + bytes
                                    + " outputUsed=" + current
                                    + " available=" + actorAvailable);
                }

                try {
                    actorChargeLedger.reserve(ActorChargeLedger.Kind.OUTPUT, bytes,
                            n -> reserveSharedRuntimeBytes(n, "actor output stream"));
                } catch (IllegalStateException exceeded) {
                    throw new IllegalStateException("actor output memory limit exceeded for "
                            + ref.id() + ": " + exceeded.getMessage(), exceeded);
                }
                outputBytes.set(next);
            }
        }

        private void releaseOutput(long bytes) {
            if (bytes == 0) return;
            synchronized (lifecycleLock) {
                long current = outputBytes.get();
                if (bytes > current) {
                    throw new IllegalStateException(
                            "actor output memory accounting underflow for "
                                    + ref.id());
                }
                actorChargeLedger.release(ActorChargeLedger.Kind.OUTPUT, bytes,
                        ActorRuntime.this::releaseSharedRuntimeBytes);
                outputBytes.set(current - bytes);
            }
        }

        private void reserveSharedMailbox(long bytes) {
            reserveSharedMailbox(bytes, n -> reserveSharedRuntimeBytes(n, "shared actor mailbox"));
        }

        private void reserveSharedMailbox(long bytes, LongConsumer charge) {
            if (bytes < 0) throw new IllegalArgumentException("shared mailbox reservation cannot be negative");
            synchronized (lifecycleLock) {
                if (closed.get()) throw new IllegalStateException("actor runtime is closed");
                if (stopped.get()) throw terminated(ref);
                long current = sharedMailboxBytes.get();
                long next;
                try {
                    next = Math.addExact(current, bytes);
                } catch (ArithmeticException overflow) {
                    throw new IllegalStateException("shared actor mailbox memory accounting overflow");
                }
                if (!ActorBudgetMath.canReserve(current, outputBytes.get(), bytes,
                        policy.maxHeapBytes())) {
                    throw new IllegalStateException("shared actor mailbox memory limit exceeded for " + ref.id()
                            + ": requested=" + bytes + " used=" + current
                            + " outputUsed=" + outputBytes.get() + " limit=" + policy.maxHeapBytes());
                }
                try {
                    actorChargeLedger.reserve(ActorChargeLedger.Kind.MAILBOX, bytes, charge);
                } catch (IllegalStateException exceeded) {
                    throw new IllegalStateException("shared actor mailbox memory limit exceeded for "
                            + ref.id() + ": " + exceeded.getMessage(), exceeded);
                }
                sharedMailboxBytes.set(next);
            }
        }

        private void releaseSharedMailbox(long bytes) {
            if (bytes == 0) return;
            synchronized (lifecycleLock) {
                long current = sharedMailboxBytes.get();
                if (bytes > current) {
                    throw new IllegalStateException(
                            "shared actor mailbox memory accounting underflow for "
                                    + ref.id()
                                    + ": release=" + bytes + " used=" + current);
                }
                actorChargeLedger.release(ActorChargeLedger.Kind.MAILBOX, bytes,
                        ActorRuntime.this::releaseSharedRuntimeBytes);
                sharedMailboxBytes.set(current - bytes);
            }
        }

        /**
         * Reject only the dispatch whose identity is still current.
         * A late gate/executor failure for an older callback must not
         * revoke a replacement turn or stop its actor.
         */
        private boolean clearRejectedDispatchIfCurrent(Object dispatchTicket) {
            synchronized (lifecycleLock) {
                if (dispatchTicket == null || scheduledDispatchToken != dispatchTicket
                        || !scheduled.get() || carrierActive) return false;
                scheduledDispatchToken = null;
                scheduled.set(false);
                return true;
            }
        }

        /** A gate rejection may run after the original callback was replaced. */
        private void stopRejectedDispatchIfCurrent(Object dispatchTicket) {
            if (clearRejectedDispatchIfCurrent(dispatchTicket)) stop();
        }

        private void schedule() {
            schedule(false);
        }

        /** {@code endingTurn}: called by this actor's carrier as its turn ends. */
        private void schedule(boolean endingTurn) {
            final Object dispatchTicket;
            synchronized (lifecycleLock) {
                // A stopped actor still dispatches graceful teardown AND the
                // authenticated cleanup turns of its suspended source Tasks.
                if (forceKillFenced || closed.get() || finalized || scheduled.get()) return;
                // An open cleanup lane is permission to run, not a work item.
                // Check the mailbox under the same lock that publishes each
                // source continuation and claims this ticket. A later enqueue
                // schedules its own turn. Graceful teardown needs no mail.
                if (stopped.get() && !gracefulTeardownPending
                        && (!sourceStopCleanupActive || sourceTaskMailbox.isEmpty())) return;
                // Atomically claim the actor lane and publish a fresh identity.
                dispatchTicket = new Object();
                scheduledDispatchToken = dispatchTicket;
                scheduled.set(true);
            }
            try {
                ExecutorService dispatcher = dispatcher();
                // A full turn gate runs submit later, on whichever carrier gives
                // up its permit. The home lane may then be busy with another
                // actor's turn, so only this carrier may keep the turn there.
                final Thread endingCarrier = endingTurn ? Thread.currentThread() : null;
                Runnable dispatch = () -> runBatch(dispatchTicket);
                java.util.function.Consumer<Runnable> submit = runnable -> {
                    if (dispatcher instanceof ActorAffinityDispatcher lanes) {
                        // Placement can differ from execution after delayed idle
                        // stealing. Only the winning physical QueuedTurn supplies
                        // the next soft home hint; the queued target is NOT the
                        // carrier that warmed this actor's cache.
                        java.util.function.IntConsumer entry = actualLane -> {
                            if (lanes.rehomesOnSpill()) {
                                synchronized (lifecycleLock) {
                                    // A stale or rejected dispatch cannot rehome
                                    // a successor or revive a retired actor.
                                    if (scheduledDispatchToken == dispatchTicket
                                            && scheduled.get() && !carrierActive) {
                                        dispatchLane = actualLane;
                                    }
                                }
                            }
                            // The gate wrapper (when present) still owns its
                            // permit, cancellation and exactly-once claim.
                            runnable.run();
                        };
                        if (Thread.currentThread() == endingCarrier) lanes.continueOnLane(dispatchLane, entry);
                        else lanes.executeOnLane(dispatchLane, entry);
                    } else {
                        dispatcher.execute(runnable);
                    }
                };
                if (physicalTurnGate != null) {
                    physicalTurnGate.dispatch(dispatch, submit,
                            failure -> stopRejectedDispatchIfCurrent(dispatchTicket));
                } else {
                    submit.accept(dispatch);
                }
            } catch (RejectedExecutionException rejected) {
                // A rejected queued callback can arrive after its ticket was
                // cancelled or superseded. Do not poison a newer actor turn.
                if (clearRejectedDispatchIfCurrent(dispatchTicket)) {
                    synchronized (lifecycleLock) {
                        gracefulTeardownPending = false;
                        gracefulTeardownRevoked = true;
                    }
                    fail(rejected);
                    // fail() does nothing if the actor is already ending, and that end
                    // may have been waiting for this turn only.
                    sourceTaskCleanupQuiesced();
                    if (!closed.get()) throw rejected;
                }
            }
        }

        private void runBatch(Object dispatchTicket) {
            // Nested or obsolete dispatch attempts must not mutate the
            // thread-local authority of an already executing actor.
            boolean previousCarrier = Boolean.TRUE.equals(ACTOR_CARRIER.get());
            boolean carrierEntered = false;
            boolean reschedule = false;
            try {
                synchronized (lifecycleLock) {
                    // Prevent obsolete queued runnables impersonating the
                    // next actor turn after scheduled was cleared and re-claimed.
                    if (scheduledDispatchToken != dispatchTicket || !scheduled.get()) return;
                    if ((stopped.get() && !gracefulTeardownPending && !sourceStopCleanupActive)
                            || closed.get() || forceKillFenced) return;
                    if (carrierActive || carrierOwnerThread != null || activeTurns != 0) {
                        throw new IllegalStateException(
                                "actor physical carrier already occupied for " + ref.id());
                    }
                    carrierOwnerThread = Thread.currentThread();
                    carrierActive = true;
                    // Publish before entering Truffle/TurnExecutor, and retain
                    // across ActorCell removal/done Future callbacks.
                    ref.physicalCarrierExitsPending.incrementAndGet();
                    carrierEntered = true;
                }

                // Only a successfully admitted physical actor turn can assert
                // carrier identity. Stale replay is inert even if invoked from
                // inside another legitimate actor turn on the same worker.
                ACTOR_CARRIER.set(Boolean.TRUE);
                RuntimeBlockingGuard.enterActorCarrier();

                // Only the admitted owner may have its native CPU affinity
                // changed. An obsolete queued runnable is inert, even if the
                // dispatcher supports physical CPU pinning.
                if (ownPool != null) {
                    if (ownPool.cpu() >= 0) NativeCarrierExecutor.bindCurrentThreadToCpu(ownPool.cpu());
                } else if (dispatcherFor(kind) instanceof ActorAffinityDispatcher lanes) {
                    int cpu = lanes.cpuForLane(dispatchLane);
                    if (cpu >= 0) NativeCarrierExecutor.bindCurrentThreadToCpu(cpu);
                }
                // TurnExecutor is a synchronous host context boundary, not
                // an independent scheduler. A broken host must not suppress a
                // turn, call it twice, or re-enter actor code on another worker.
                // These flags remain valid even if a foreign callback races
                // after the executor has returned.
                AtomicBoolean invoked = new AtomicBoolean();
                AtomicBoolean completed = new AtomicBoolean();
                AtomicBoolean violationObserved = new AtomicBoolean();
                Thread admittedWorker = Thread.currentThread();
                turnExecutor.execute(() -> {
                    if (!invoked.compareAndSet(false, true)) {
                        // Record the violation independently of the thrown
                        // exception: an embeddable host may catch/suppress it.
                        violationObserved.set(true);
                        throw new IllegalStateException(
                                "actor turn callback invoked more than once for " + ref.id());
                    }
                    if (Thread.currentThread() != admittedWorker) {
                        violationObserved.set(true);
                        throw new IllegalStateException(
                                "actor turn callback invoked on a foreign worker for " + ref.id());
                    }
                    synchronized (lifecycleLock) {
                        if (scheduledDispatchToken != dispatchTicket || !scheduled.get()
                                || !carrierActive || carrierOwnerThread != admittedWorker) {
                            violationObserved.set(true);
                            throw new IllegalStateException(
                                    "actor turn callback lost physical carrier lease for " + ref.id());
                        }
                    }
                    try {
                        runBatchEntered();
                    } finally {
                        completed.set(true);
                    }
                });
                if (violationObserved.get() || !completed.get()) {
                    throw new IllegalStateException(
                            "actor TurnExecutor returned after an invalid or unfinished callback for "
                                    + ref.id());
                }
            } catch (Throwable failure) {
                fail(failure);
                if (failure instanceof VirtualMachineError fatal) throw fatal;
                if (failure instanceof ThreadDeath fatal) throw fatal;
                if (failure instanceof LinkageError fatal) throw fatal;
            } finally {
                try {
                    synchronized (lifecycleLock) {
                        if (carrierEntered) {
                            if (carrierOwnerThread != Thread.currentThread()
                                    || activeTurns != 0) {
                                // Never release an owner that has not completely
                                // left guest execution and its Truffle boundary.
                                throw new IllegalStateException(
                                        "actor carrier release before execution quiesced for " + ref.id());
                            }
                            carrierOwnerThread = null;
                            carrierActive = false;
                        }
                        // A stale replay cannot release a later scheduling
                        // identity, even when no carrier is currently active.
                        if (scheduledDispatchToken == dispatchTicket
                                && (carrierEntered || !carrierActive)) {
                            scheduledDispatchToken = null;
                            scheduled.set(false);
                            if (stopped.get() && activeTurns == 0) finalizeStopLocked();
                            reschedule = !forceKillFenced
                                    && !closed.get()
                                    && !finalized
                                    && (stopped.get()
                                            ? gracefulTeardownPending
                                                    || (sourceStopCleanupActive && hasQueuedWorkLocked())
                                            : hasQueuedWorkLocked());
                        }
                        lifecycleLock.notifyAll();
                    }
                } finally {
                    if (carrierEntered) {
                        RuntimeBlockingGuard.exitActorCarrier();
                        // Keep the slots of these per-turn thread-locals. Removing
                        // one makes the next turn allocate it again.
                        ACTOR_CARRIER.set(previousCarrier);
                        // This is intentionally AFTER the guest carrier has
                        // fully returned and its thread-local authority has
                        // been retired. A failed exit never clears the receipt.
                        ref.physicalCarrierExitsPending.decrementAndGet();
                    }
                }
                if (closed.get()) discardSourceTurnsAfterClose();
                completeFinalizationOutsideLock();
                if (reschedule) schedule(carrierEntered);
            }
        }

        @SuppressWarnings("unchecked")
        private void runBatchEntered() {
            // A nested physical dispatch on this thread (including into a
            // different ActorRuntime) must not replace an executing actor's
            // ThreadLocal identity, context, watchdog or authority.
            // Synchronous actor-to-actor calls are mailbox sends, not a
            // second nested actor scheduler turn.
            if (CURRENT_ACTOR_EXECUTION.get() != null || currentActor.get() != null) {
                throw new IllegalStateException(
                        "nested actor carrier admission would overwrite the current actor context");
            }
            // Mint before touching either ThreadLocal. Failures in minting
            // must leave the carrier clean; publication itself belongs inside
            // the cleanup scope so even a failed ThreadLocal.set cannot strand
            // actor authority on a reused worker.
            ActorExecutionContext entered = new ActorExecutionContext(
                    ActorRuntime.this, ref.id(), ref.generation(), kind, policy, executionDomain,
                    codeImage, codeActorType,
                    mintActorExecutionContext(storageActorOrdinal, ref.generation()));
            boolean turnActive = false;
            ActorContext<M> teardownContext = null;
            try {
                currentActor.set(this);
                CURRENT_ACTOR_EXECUTION.set(entered);
                // Admission may throw on a single-writer lease violation.
                // The carrier's actor identity must still be cleared.
                turnActive = beginTurn();
                if (!turnActive) return;
                watchdogLease = ActorTurnWatchdog.enter(
                        lease -> recordWatchdogOverrun(this, lease));

                if (kind == ActorKind.UNTRUSTED) {
                    turnStartedWallNanos = System.nanoTime();
                    turnStartedCpuNanos = currentThreadCpuNanos();
                    untrustedFuelRemaining = untrustedFuelBudget(policy);
                    untrustedSafepoints = 0L;
                }

                ActorContext<M> context = new ActorContext<>() {
                    @Override public ActorRef<M> self() { return ref; }
                    @Override public ActorRuntime runtime() { return ActorRuntime.this; }
                    @Override public IsolatePolicy policy() { return policy; }
                    @Override public ActorKind kind() { return kind; }
                    @Override public Optional<ActorMemorySlice> privateMemory() {
                        return Optional.ofNullable(memorySlice);
                    }
                    @Override public ActorNativeArena heap() { return heap; }
                    @Override public Optional<ActorInboxMail<M>> currentMail() {
                        return Optional.ofNullable(activeMail);
                    }
                    @Override public Optional<SharedCodeImageStore.CodeImage> codeImage() {
                        return Optional.ofNullable(codeImage);
                    }
                };

                teardownContext = context;
                turnContext = context;
                // External stop may have sealed the user mailbox before this
                // reserved lifecycle turn began. Never initialize or receive
                // ordinary mail. The one exception is the authenticated
                // cleanup lane: suspended source Tasks must still unwind
                // their defers/guards. The loop below admits only those.
                if (stopped.get() && !sourceStopCleanupActive) return;

                if (!stopped.get() && behavior == null && codeActorState == null && !betweenIncarnations()) {
                    boolean startWaits = false;
                    checkTenantEntry();
                    if (codeExecutor != null) {
                        @SuppressWarnings("unchecked")
                        ActorContext<Object> sourceContext =
                                (ActorContext<Object>) (ActorContext<?>) context;
                        StartupArguments packet = takeStartup();
                        ActorOwnedGuestState created;
                        try {
                            created = Objects.requireNonNull(startup.isEmpty()
                                    ? codeExecutor.initializeActorWithArgs(codeActorType, sourceContext, packet.values())
                                    : codeExecutor.initializeActor(codeActorType, sourceContext, startup),
                                    "source actor executor returned null state");
                        } finally {
                            releaseStartup(packet);
                            releaseStartup();
                        }
                        if (!created.ownerActorId().equals(ref.id())) {
                            throw new SecurityException(
                                    "source actor state owner "
                                            + created.ownerActorId()
                                            + " does not match actor "
                                            + ref.id());
                        }
                        // A serial source declaration must be preserved at
                        // runtime; numeric 1/1 admission settings alone are
                        // not a substitute for its receive-only semantics.
                        synchronized (lifecycleLock) {
                            if (created.serialReceive()) {
                                receiveAdmission.close();
                                receiveAdmission = ActorReceiveAdmission.serial(ref.generation());
                                if (stopped.get()) receiveAdmission.fence();
                            } else if (kind != ActorKind.UNTRUSTED && created.reentrantSourceReceive()) {
                                receiveAdmission.close();
                                receiveAdmission = ActorReceiveAdmission.concurrent(
                                        ref.generation(), REENTRANT_SOURCE_RECEIVES);
                                reentrantSourceReceives = true;
                                if (stopped.get()) receiveAdmission.fence();
                            }
                            codeActorState = created;
                            mayRestart = programActor && kind != ActorKind.UNTRUSTED && created.trackSteps();
                            restartable = mayRestart;
                        }
                        startWaits = beginStartHook();
                    } else {
                        Behavior<M> created = Objects.requireNonNull(
                                behaviorFactory.create(context),
                                "actor behaviorFactory returned null");
                        if (isPrivateKind(kind) && !trustedFactory) {
                            validatePrivateBehaviorState(ref.id(), created);
                        }
                        behavior = created;
                    }
                    // The startup outcome is linearized under the actor
                    // lifecycle monitor, but OresFuture settlement drains
                    // runtime waiters synchronously on this thread. Never
                    // publish READY while holding lifecycleLock: a host
                    // subscriber may block, stop this actor, or inspect other
                    // actor lifecycle state.
                    final boolean startupCancelled;
                    synchronized (lifecycleLock) {
                        startupCancelled = stopped.get() || forceKillFenced;
                        if (!startWaits) observeStartedLocked();
                    }
                    if (!startWaits) commitStep(); // what init and on_start sent
                    if (startWaits && !startupCancelled) {
                        // Ready when its on_start is done, see runHook.
                    } else if (startupCancelled) {
                        ref.readyFuture.failFromRuntime(stoppedBeforeReady());
                    } else {
                        ref.readyFuture.completeFromRuntime(null);
                        stopIfAsked();
                    }
                }

                int processed = 0;
                while (processed < dispatcherConfig.throughput()
                        && (!stopped.get() || sourceStopCleanupActive)) {
                    MessageEnvelope envelope = null;
                    boolean sourceTaskCommand;
                    ActorSupervisorControlLane.Delivery controlDelivery = null;
                    ActorFailureNotice controlNotice = null;
                    boolean checkRetirements = false;
                    PendingUpgrade<M> upgradeToRun = null;
                    PendingRestart restartToRun = null;
                    WaitingHook hookToRun = null;
                    synchronized (lifecycleLock) {
                        // Stop closes user mail and freezes CONTROL admission
                        // under this same actor lifecycle lock.
                        // A subtree revoker can fence a carrier mid-batch. Let
                        // the claimed envelope finish, but leave every later one
                        // queued until rollback reschedules or STOP drains it.
                        // Keep authenticated STOP cleanup independently eligible.
                        if (finalized || (stopped.get()
                                ? !sourceStopCleanupActive
                                : forceKillFenced)) break;

                        // Only scheduler-minted, already-admitted SourceTask
                        // commands may run after STOP. Never consume ordinary
                        // guest mail, CONTROL or generic Future continuations here.
                        if (programEnd != null && !stopped.get()) {
                            restartToRun = programEnd;
                            programEnd = null;
                        }
                        envelope = restartToRun != null ? null : sourceTaskMailbox.tryRead().orElse(null);
                        sourceTaskCommand = envelope != null;
                        if (restartToRun != null) {
                            // Its receives are cancelled first, below.
                        } else if (envelope == null && !stopped.get() && hookDueLocked()) {
                            hookToRun = hook;
                        } else if (envelope == null && !stopped.get() && restart != null) {
                            // Until the next incarnation runs, only the cancelled
                            // receives and tasks of the failed one take turns.
                            if (restart.holding || !restartReadyLocked() && !restartDropDueLocked()) break;
                            restartToRun = restart;
                        } else if (envelope == null && !stopped.get()) {
                            // Local atomic snapshot only. Check before claiming
                            // CONTROL, upgrade, generic continuation or DATA.
                            checkTenantEntry();
                            boolean ordinaryRunnable =
                                    !continuationMailbox.isEmpty()
                                    || userMailRunnableLocked();
                            boolean fairnessYield =
                                    consecutiveSupervisorControls >= MAX_SUPERVISOR_CONTROL_BURST
                                    && ordinaryRunnable;

                            // CONTROL outranks continuations and user mail, except
                            // while a suspended source receive owns actor state or
                            // after the bounded anti-starvation burst.
                            if (!sourceReceiveSuspended && hook == null && !fairnessYield) {
                                controlDelivery = childControl.poll().orElse(null);
                                if (controlDelivery != null) controlNotice = controlDelivery.notice();
                                if (controlDelivery == null && directorRetirementPending) {
                                    directorRetirementPending = false;
                                    checkRetirements = true;
                                }
                            }
                            if (controlNotice == null && !checkRetirements) {
                                envelope = continuationMailbox.tryRead().orElse(null);
                                // A pending hot upgrade freezes admission of new user mail
                                // (spec ch. 27 rule 10); generation N keeps draining, and
                                // first takes the mail that only it can read (rule 19).
                                if (envelope == null && userMailRunnableLocked()) {
                                    envelope = mailbox.tryRead().orElse(null);
                                    mailInHand = envelope != null;
                                    if (mailInHand && pendingUpgrade != null) pendingUpgrade.oldMail--;
                                }
                                if (envelope == null && upgradeReadyLocked()) {
                                    observeRouteLocked();
                                    upgradeToRun = pendingUpgrade;
                                    runningUpgrade = upgradeToRun;
                                    pendingUpgrade = null;
                                }
                                if (fairnessYield && envelope != null) {
                                    supervisorFairnessYields.incrementAndGet();
                                }
                            }
                        }
                    }

                    if (checkRetirements) {
                        // Run outside lifecycleLock. Failures already in CONTROL
                        // have been settled, freeing their reserved child slots.
                        if (finalizationFailed) {
                            throw new IllegalStateException("supervised child cleanup incomplete");
                        }
                        if (behavior instanceof SupervisorStrategy.Supervisor<M> director) {
                            director.resumeRestarts(context, childControl::hasPending);
                        }
                        processed++;
                        continue;
                    }

                    if (hookToRun != null) {
                        runHook(hookToRun, context);
                        processed++;
                        continue;
                    }

                    if (restartToRun != null) {
                        if (restartToRun.held != null && !restartToRun.cancelled) beginProgramEnd(restartToRun);
                        else runRestart(restartToRun, context);
                        processed++;
                        continue;
                    }

                    if (upgradeToRun != null) {
                        runUpgrade(upgradeToRun, context);
                        processed++;
                        continue;
                    }

                    if (controlNotice != null) {
                        // Child failure handling is admitted only on the
                        // parent's serialized actor carrier, never inline on
                        // the failed child/finalizer thread.
                        if (programActor && controlNotice.failureKind() != ActorFailureKind.HOST_FATAL) {
                            // A child that spent its restarts has ended alone: one_for_one.
                        } else if (codeExecutor != null) {
                            @SuppressWarnings("unchecked")
                            ActorContext<Object> typedContext =
                                    (ActorContext<Object>) (ActorContext<?>) context;
                            codeExecutor.onChildFailure(
                                    codeActorType,
                                    codeActorState,
                                    controlNotice,
                                    typedContext);
                        } else if (behavior instanceof DecisionBehavior<?> policy) {
                            // The policy runs on the parent carrier, outside
                            // both lifecycle and CONTROL ledger monitors.
                            var decision = Objects.requireNonNull(
                                    policy.decideChildFailure(controlNotice), "parent CONTROL decision");
                            if (decision == ParentControlDecision.ESCALATE) {
                                // Materialize the cause-free wrapper before
                                // committing the typed invocation. STOP wins
                                // if it has already closed lifecycle admission.
                                var escalation = new ActorChildFailureException(controlNotice);
                                synchronized (lifecycleLock) {
                                    if (stopped.get()) break;
                                    childControl.admitParentEscalation(controlDelivery);
                                    // Publish the cause in the same admission
                                    // critical section so a concurrent STOP
                                    // cannot finalize a clean disposition.
                                    ref.terminationCause.compareAndSet(null, escalation);
                                }
                                throw escalation; // existing fail-stop executor
                            }
                            // ACKNOWLEDGE falls through to the local settlement.
                        } else {
                            behavior.onChildFailure(controlNotice, context);
                        }
                        synchronized (lifecycleLock) {
                            // STOP retains this local delivery while the turn
                            // owns it. A normal synchronous callback return is
                            // the existing local policy disposition, not a
                            // receipt for any asynchronous external effect.
                            childControl.ack(controlDelivery);
                            rootSupervisionControl.retireGracefully(
                                    controlNotice.actor(),
                                    controlNotice.generation());
                            // The restart needs the CONTROL slots this just freed.
                            if (controlNotice.cleanupIncomplete()) directorRetirementPending = true;
                            if (consecutiveSupervisorControls < MAX_SUPERVISOR_CONTROL_BURST) {
                                consecutiveSupervisorControls++;
                            }
                        }
                        processed++;
                        continue;
                    }

                    if (envelope == null) break;
                    consecutiveSupervisorControls = 0;
                    // User mail keeps its slot until it starts, so that a STOP can hand
                    // it back without overfilling the successor's mailbox.
                    if (envelope.isContinuation()) releaseMailboxSlot(true);
                    // The local is assigned from both continuation and user-mail
                    // queues above, so it is not effectively final. Bind the
                    // selected envelope to a final resource for deterministic
                    // close/permit release across every dispatch path.
                    try (MessageEnvelope activeEnvelope = envelope) {
                        /*
                         * Linearize queued-work start against stop/cancel.
                         * If cancellation acquired lifecycleLock first, this
                         * envelope is discarded and no new guest work begins.
                         * If this gate wins first, the envelope is already-active
                         * actor work; a later cancellation is observed at the
                         * normal scheduler safepoints.
                         */
                        synchronized (lifecycleLock) {
                            // A source command dequeued before STOP has
                            // already crossed the actor-turn admission gate.
                            // Never discard it: its scheduler may already
                            // consider the Task QUEUED and cannot replay it.
                            // STOP observes cancellation at the next source
                            // checkpoint; user/ordinary callbacks never pass.
                            if (finalized || (stopped.get()
                                    && !sourceTaskCommand)) {
                                returnUnstartedMail(activeEnvelope);
                                if (!activeEnvelope.isContinuation()) releaseMailboxSlot(false);
                                break;
                            }
                        }

                        // Scheduler commands must enter the runner even after
                        // revocation to settle or quarantine suspended frames.
                        if (activeEnvelope.isContinuation()) {
                            if (topologyReceipt != null) JavaPoolReceipt.actorSegment(true);
                            activeEnvelope.continuation().run();
                        } else {
                            ActorInboxMail<M> mail = new ActorInboxMail<>(
                                    ref.id(),
                                    Optional.ofNullable(activeEnvelope.sender()),
                                    activeEnvelope.sequence(),
                                    (M) activeEnvelope.value(), activeEnvelope.sourceReply());
                            try {
                                synchronized (lifecycleLock) {
                                    // STOP may have won since the gate above. It has then fenced
                                    // this admission, and stopping is not an actor failure.
                                    if (finalized || stopped.get()) {
                                        returnUnstartedMail(activeEnvelope);
                                        break;
                                    }
                                    mailInHand = false; // from here on it has started
                                    startedReceive = mail.sequence();
                                    if (activeReceivePermit != null) {
                                        throw new IllegalStateException(
                                                "actor receive permit retained across fresh DATA dispatch");
                                    }
                                    ActorReceiveAdmission.Permit permit =
                                            receiveAdmission.tryEnter(ref.generation());
                                    if (permit == null) {
                                        throw new IllegalStateException(
                                                "actor receive admission exhausted during DATA dispatch");
                                    }
                                    activeReceivePermit = permit;
                                    activeMail = mail;
                                    if (boundary != null) boundary.mail(reentrantSourceReceives ? REENTRANT_SOURCE_RECEIVES : 1);
                                    observeRouteLocked();
                                }
                            } finally {
                                releaseMailboxSlot(false);
                            }
                            if (topologyReceipt != null) JavaPoolReceipt.actorSegment(false);
                            // Each admitted receive invocation gets its own logical stack
                            // (spec ch. 25): its quota does not depend on the carrier, and
                            // its exhaustion fails this actor, not the carrier or process.
                            LogicalStackQuota.Segment receiveStack = LogicalStackQuota.enter(ref.id());
                            // Every USER dispatch has its own logical context.
                            // Never borrow a carrier's stale context or mutate
                            // a sender-owned Span; only immutable W3C metadata
                            // admitted with this exact mailbox envelope may
                            // be installed. SourceTask snapshots it on await.
                            boolean installMailTrace = tracePropagationEnabled;
                            TaskContext previousMailTask = null;
                            SemanticTraceBuffer.Scope actorTurnSpan = null;
                            if (installMailTrace) {
                                previousMailTask = TaskContext.install(null);
                                TraceParent admittedParent = activeEnvelope.traceParent();
                                if (admittedParent != null) {
                                    TraceParent currentParent = admittedParent;
                                    SemanticTraceBuffer observer = traceSpanBuffer;
                                    if (observer != null && admittedParent.sampled()) {
                                        // A child span represents this actor
                                        // *dispatch turn*, not the total
                                        // lifetime of a suspended source Task.
                                        TraceParent child = admittedParent.newChild();
                                        actorTurnSpan = observer.begin(child,
                                                admittedParent.spanId(),
                                                SemanticTraceBuffer.ACTOR_RECEIVE,
                                                SemanticTraceBuffer.Kind.INTERNAL);
                                        currentParent = child;
                                    }
                                    TaskContext.pushTraceParent(currentParent);
                                }
                            }
                            boolean actorTurnFailed = false;
                            try {
                                if (codeExecutor != null) {
                                    // Mail queued under generation N reaches a
                                    // restored N+1 only if the upgrade admits it;
                                    // rejected mail goes to the plan's sink.
                                    if (!rejectedByUpgrade(mail, activeEnvelope)) {
                                        if (codeActorState == null
                                                || !codeActorState.ownerActorId().equals(ref.id())) {
                                            throw new SecurityException(
                                                    "source actor state lost actor ownership before mailbox dispatch");
                                        }
                                        @SuppressWarnings("unchecked")
                                        ActorInboxMail<Object> sourceMail =
                                                (ActorInboxMail<Object>) (ActorInboxMail<?>) mail;
                                        @SuppressWarnings("unchecked")
                                        ActorContext<Object> sourceContext =
                                                (ActorContext<Object>) (ActorContext<?>) context;
                                        codeExecutor.receiveActor(
                                                codeActorType,
                                                codeActorState,
                                                sourceMail,
                                                sourceContext);
                                    }
                                } else if (!rejectedByUpgrade(mail, activeEnvelope)) {
                                    behavior.onMessage(mail.value(), context);
                                }
                            } catch (Throwable failure) {
                                actorTurnFailed = true;
                                answerAfterStop(mail.sourceReply(), failure);
                                throw failure;
                            } finally {
                                SemanticTraceBuffer.finish(actorTurnSpan, 0, actorTurnFailed);
                                if (installMailTrace) TaskContext.install(previousMailTask);
                                synchronized (lifecycleLock) {
                                    if (reentrantSourceReceives && retainedReceives.containsKey(mail.sequence())) {
                                        activeMail = null;
                                        activeReceivePermit = null;
                                    } else if (reentrantSourceReceives || !sourceReceiveSuspended) {
                                        // A completed DATA receive still owns its logical
                                        // permit until markMessageProcessed has settled
                                        // the drain/observer accounting below. On failure,
                                        // hold the permit until fail-stop retirement.
                                        activeMail = null;
                                    }
                                }
                                receiveStack.close();
                            }
                            if (receiveStack.poisoned()) {
                                // Trusted host code swallowed the overflow; a poisoned
                                // invocation still fails the incarnation.
                                var overflow = receiveStack.overflowFailure();
                                answerAfterStop(mail.sourceReply(), overflow);
                                throw overflow;
                            }
                            if (mail.sourceReply() != null) {
                                // A cooperative helper may retain the serial invocation.
                                // Its terminal continuation commits the staged reply instead.
                                SourceRequestOutcome outcome;
                                synchronized (lifecycleLock) {
                                    boolean commit = !stopped.get() && !finalized;
                                    boolean waits = reentrantSourceReceives
                                            ? retainedReceives.containsKey(mail.sequence()) : sourceReceiveSuspended;
                                    outcome = waits ? null : mail.sourceReply().claim(commit, SourceRequestError.NO_ANSWER, commit
                                            ? SourceReplyReceipt.NO_REPLY : "The actor stopped before it answered");
                                }
                                // No completion callback runs under lifecycleLock.
                                mail.sourceReply().publish(outcome);
                            }
                        }
                        if (codeExecutor == null
                                && isPrivateKind(kind)
                                && !trustedFactory) {
                            // Private state that survives a mailbox turn must
                            // remain in actor-owned storage/capabilities. This
                            // catches behavior fields that were null/immutable
                            // at construction but later retain a mutable JVM
                            // object across turns.
                            validatePrivateBehaviorState(ref.id(), behavior);
                        }
                    }
                    // A source receive that suspended is not processed until
                    // its continuation completes; the continuation marks it.
                    final boolean completedData;
                    synchronized (lifecycleLock) {
                        completedData = !envelope.isContinuation() && (reentrantSourceReceives
                                ? !retainedReceives.containsKey(envelope.sequence()) : !sourceReceiveSuspended);
                    }
                    if (completedData) {
                        finishReceive(envelope.sequence());
                        synchronized (lifecycleLock) {
                            // Exactly as on suspended Future completion: release
                            // DATA admission only after successful accounting and
                            // all synchronous drain notifications. An exception
                            // leaves this permit owned by fail-stop cleanup.
                            completeReceivePermitLocked();
                        }
                    }
                    processed++;
                    if (sourceTaskCommand) commitCleanupTurn();

                    synchronized (lifecycleLock) {
                        if (sourceHandoffRequested) {
                            sourceHandoffRequested = false;
                            break;
                        }
                    }
                }
            } catch (Throwable failure) {
                // Actor cancellation is a control-plane unwind, not a guest
                // failure. The actor was already marked stopped by the
                // supervisor/cancel path; finally/endTurn completes teardown.
                discardHeldMail();
                if (!(failure instanceof ActorCancellationSignal)) {
                    // Fail-stop supervision for ordinary actor failures. Fatal
                    // VM errors are cleaned up and then rethrown. A program's
                    // own actor is restarted first, within its budget.
                    if (!beginRestart(failure)) fail(failure);
                }
                if (failure instanceof VirtualMachineError fatal) throw fatal;
                if (failure instanceof ThreadDeath fatal) throw fatal;
                if (failure instanceof LinkageError fatal) throw fatal;
            } finally {
                if (turnActive && stopped.get()) {
                    try {
                        if (teardownContext != null) {
                            runGracefulTeardownIfNeeded(teardownContext);
                        }
                    } catch (Throwable teardownFailure) {
                        recordFinalizationFailure(teardownFailure);
                    }
                    try {
                        runFinalCleanupIfNeeded();
                    } catch (Throwable cleanupFailure) {
                        recordFinalizationFailure(cleanupFailure);
                    }
                    commitStep(); // what tear_down sent, or a receive that ended this actor
                }
                try {
                    ActorTurnWatchdog.Lease lease = watchdogLease;
                    watchdogLease = null;
                    if (lease != null) lease.close();
                    if (turnActive) endTurn();
                } finally {
                    // endTurn itself is a fail-closed invariant check and may
                    // throw; never strand actor authority on a reused carrier.
                    CURRENT_ACTOR_EXECUTION.set(null);
                    currentActor.set(null);
                }
                // scheduled/finalization/rescheduling belong to runBatch(),
                // after TurnExecutor.execute(...) has returned.
            }
        }

        private boolean sourceDataAdmissibleLocked() {
            if (!reentrantSourceReceives) return !sourceReceiveSuspended;
            return receiveAdmission.activeReceives() + completedReceiveSequences.size()
                    < REENTRANT_SOURCE_RECEIVES;
        }

        private long retainCurrentReceiveLocked() {
            if (activeMail == null || activeReceivePermit == null || activeReceivePermit.isRetired()) {
                throw new IllegalStateException("only an active source DATA receive can suspend");
            }
            long sequence = activeMail.sequence();
            if (retainedReceives.putIfAbsent(sequence,
                    new RetainedReceive<>(activeMail, activeReceivePermit)) != null) {
                throw new IllegalStateException("source DATA receive already retained");
            }
            sourceReceiveSuspended = true;
            if (boundary != null) boundary.suspend();
            return sequence;
        }

        private <T> OresScheduler.Task<T> bindReceiveTask(OresScheduler.Task<T> task) {
            final ActorInboxMail<M> mail;
            final ActorReceiveAdmission.Permit permit;
            synchronized (lifecycleLock) {
                if (!reentrantSourceReceives || activeMail == null) return task;
                mail = activeMail;
                permit = activeReceivePermit;
            }
            OresScheduler.Task<T> bound = resume -> {
                synchronized (lifecycleLock) {
                    RetainedReceive<M> retained = retainedReceives.get(mail.sequence());
                    if (retained == null || retained.permit() != permit || permit.isRetired()
                            || currentActor.get() != this || activeMail != null || activeReceivePermit != null) {
                        throw new SecurityException("stale or overlapping source DATA continuation");
                    }
                    activeMail = mail;
                    activeReceivePermit = permit;
                    if (boundary != null) boundary.resume();
                }
                try {
                    return task.resume(resume);
                } finally {
                    synchronized (lifecycleLock) {
                        activeMail = null;
                        activeReceivePermit = null;
                        if (boundary != null) boundary.suspend();
                    }
                }
            };
            return task instanceof OresScheduler.CleanupAwareTask<?> source
                    ? OresScheduler.CleanupAwareTask.around(source, bound) : bound;
        }

        /**
         * An upgrade that ran out of time cancels the receives of generation N
         * (spec ch. 27 rule 12). Such a receive has ended and did not fail: the
         * actor goes on with generation N+1.
         */
        private boolean cancelledByUpgrade(Throwable failure) {
            synchronized (lifecycleLock) {
                return pendingUpgrade != null && pendingUpgrade.cancelIssued && !stopped.get()
                        && OresFuture.unwrap(failure) instanceof java.util.concurrent.CancellationException;
            }
        }

        private void settleRetainedReceive(long sequence, Throwable failure) {
            RetainedReceive<M> retained;
            synchronized (lifecycleLock) {
                retained = retainedReceives.get(sequence);
                if (retained == null || retained.permit().isRetired()) {
                    throw new IllegalStateException("source DATA completion missing retained receive");
                }
            }
            SourceReplyReceipt reply = retained.mail().sourceReply();
            boolean cancelled = failure != null && cancelledByUpgrade(failure);
            if (failure != null && !cancelled) {
                Throwable terminal = OresFuture.unwrap(failure);
                if (terminal instanceof java.util.concurrent.CancellationException && endRequested) return;
                answerAfterStop(reply, terminal);
                if (terminal instanceof RuntimeException runtime) throw runtime;
                if (terminal instanceof Error error) throw error;
                throw new RuntimeException(terminal);
            }
            // finishReceive() may be what a graceful stop waits for. The stop runs
            // tear_down only if no receive is left, so this one must be gone first.
            boolean commit;
            synchronized (lifecycleLock) {
                commit = !cancelled && !stopped.get() && !finalized;
                if (!retainedReceives.remove(sequence, retained)) {
                    throw new IllegalStateException("source DATA settlement replay");
                }
                sourceReceiveSuspended = !retainedReceives.isEmpty();
            }
            try {
                finishReceive(sequence);
            } catch (RuntimeException | Error failed) {
                answerAfterStop(reply, failed);
                if (reply != null) reply.retireContinuation(); // unless the stop answers it
                throw failed;
            } finally {
                synchronized (lifecycleLock) {
                    retained.permit().close();
                    lifecycleLock.notifyAll();
                }
            }
            if (reply != null) reply.publish(reply.claim(commit, SourceRequestError.NO_ANSWER, commit ? SourceReplyReceipt.NO_REPLY
                    : cancelled ? "An upgrade cancelled the receive" : "The actor stopped before it answered"));
        }

        /**
         * Successful DATA completion must retire exactly one LIVE receive.
         * Never treat an absent/already-retired permit as success: doing so
         * could admit overlapping serial receives or silently conceal a stale
         * continuation replay. Actor finalization uses the distinct optional
         * cleanup release below, only after physical quiescence.
         * Caller holds lifecycleLock.
         */
        private void completeReceivePermitLocked() {
            if (activeReceivePermit == null || activeReceivePermit.isRetired()) {
                throw new IllegalStateException(
                        "actor receive completed without a live admission permit for "
                                + ref.id());
            }
            releaseReceivePermitLocked();
        }

        /**
         * Lifecycle-monitor-only release. Await/cooperate NEVER returns the
         * permit: a suspended DATA receive still owns its logical stack.
         */
        private void releaseReceivePermitLocked() {
            if (activeReceivePermit != null) {
                activeReceivePermit.close();
                activeReceivePermit = null;
            }
        }

        /**
         * A receive crashed. Its sender is told once this actor is marked as
         * stopped, so a program that reacts to the error, for example by
         * exiting, never finds the crashed actor still running.
         */
        private void answerAfterStop(SourceReplyReceipt reply, Throwable crash) {
            // A cancelled turn belongs to an actor that was already stopped.
            if (reply == null || crash instanceof ActorCancellationSignal) return;
            synchronized (lifecycleLock) {
                if (!stopped.get() && !finalized && reply.leaveToStop())
                    crashedReply = reply;
            }
        }

        /**
         * The senders that still wait for a receive that has begun and will not end well.
         * The caller holds lifecycleLock.
         */
        private void takeOpenRepliesLocked(List<SourceReplyReceipt> into) {
            Set<SourceReplyReceipt> open = Collections.newSetFromMap(new IdentityHashMap<>());
            open.add(crashedReply);
            crashedReply = null;
            if (activeMail != null) open.add(activeMail.sourceReply());
            for (RetainedReceive<M> receive : retainedReceives.values()) open.add(receive.mail().sourceReply());
            open.remove(null);
            for (SourceReplyReceipt reply : open) if (!reply.isSettled()) {
                reply.markBegun();
                into.add(reply);
            }
        }

        private void drainOrdinaryMailboxReservations(List<SourceReplyReceipt> retiredReplies) {
            synchronized (lifecycleLock) {
                while (continuationMailbox.drainOne(continuation -> {
                    releaseMailboxSlot(true);
                    continuation.close();
                })) {
                    // STOP discards ordinary runtime continuations.
                }
                sourceHandoffRequested = false;
                // Their senders find them settled.
                for (StepMail mail : List.copyOf(reservedMail)) {
                    mail.settleLocked();
                    abortSharedMutexBindings(mail.mutexes);
                    mail.release.run();
                    releaseMailboxSlot(false);
                    if (mail.reply != null) retiredReplies.add(mail.reply);
                }
            }
            List<MessageEnvelope> unstarted = new ArrayList<>();
            int[] unanswered = new int[1];
            while (mailbox.drainOne(envelope -> {
                releaseMailboxSlot(false);
                if (envelope.sourceReply() == null) {
                    unstarted.add(envelope);
                } else {
                    // Its sender waits for a reply, and mail held for a successor
                    // has none. The sender is told; the message is not carried.
                    envelope.releaseResources();
                    retiredReplies.add(envelope.sourceReply());
                    unanswered[0]++;
                }
            })) {
                // STOP detaches user mail but preserves SourceTask unwind.
            }
            settleUnstartedMail(unstarted, unanswered[0]);
            synchronized (lifecycleLock) {
                takeOpenRepliesLocked(retiredReplies);
                if (!reentrantSourceReceives) {
                    sourceReceiveSuspended = false;
                    activeMail = null;
                }
            }
        }

        /** Unstarted mail waits for a successor, or is counted as abandoned. Never dropped silently. */
        private void settleUnstartedMail(List<MessageEnvelope> unstarted, int unanswered) {
            synchronized (lifecycleLock) {
                if (instance != null) {
                    // A restart runs the code that is installed now. Requests are not carried over.
                    ActorCodeExecutor installed = codeExecutor;
                    instance.detach(ref, unstarted, unanswered, mailInHand, instanceMayContinue,
                            message -> reads(installed, message, null));
                    return;
                }
                ref.abandonedMail.addAndGet(unstarted.size() + unanswered);
            }
            for (MessageEnvelope envelope : unstarted) envelope.close();
        }

        /**
         * STOP won after this message was dequeued but before it started. The
         * caller holds lifecycleLock and closes the envelope.
         */
        private void returnUnstartedMail(MessageEnvelope envelope) {
            if (envelope.isContinuation()) return;
            mailInHand = false;
            if (instance == null) ref.abandonedMail.incrementAndGet();
            else instance.giveBack(ref, envelope);
        }

        /**
         * Queues mail held for this fresh incarnation. Its runtime charge moves
         * with it. The caller holds lifecycleLock. False when it does not fit.
         */
        private boolean adoptHeldMail(HeldMail mail) {
            if (!reserveMailboxSlot()) return false;
            Runnable release;
            try {
                long bytes = mail.bytes();
                if (isPrivateKind(kind)) {
                    release = memorySlice.reserve(bytes, "private actor mailbox", charged -> { })::close;
                } else {
                    reserveSharedMailbox(bytes, charged -> { });
                    release = () -> releaseSharedMailbox(bytes);
                }
            } catch (IllegalStateException doesNotFit) {
                releaseMailboxSlot(false);
                return false;
            }
            long sequence = nextUserMessageSequence;
            if (!mailbox.tryWrite(MessageEnvelope.message(
                    mail.value(), release, mail.sender(), sequence, mail.traceParent()))) {
                throw new IllegalStateException(
                        "actor mailbox credit/capacity invariant violated for " + ref.id());
            }
            nextUserMessageSequence = sequence + 1;
            acceptedWhileEnding();
            return true;
        }

        private void drainMailboxReservations() {
            List<SourceReplyReceipt> impossible = new ArrayList<>();
            drainOrdinaryMailboxReservations(impossible);
            if (!impossible.isEmpty()) throw new IllegalStateException("source reply survived STOP drain");
            while (sourceTaskMailbox.drainOne(continuation -> {
                releaseMailboxSlot(true);
                continuation.close();
            })) {
                // Safe only after all source tasks and physical receipts retire.
            }
            // Actor finalization is gated on physical retirement above; no
            // stale producer may mint fresh cleanup receipts beyond this point.
            continuationLedger.sealAll();
        }

        private void recordFinalizationFailure(Throwable failure) {
            finalizationFailed = true;
            ref.cleanupFailureRecorded.set(true);
            Throwable original = ref.terminationCause.get();
            if (original == null && ref.terminationCause.compareAndSet(null, failure)) return;
            original = ref.terminationCause.get();
            if (original != null) accumulateCleanupFailure(original, failure);
        }

        private void fail(Throwable failure) {
            terminateTree(failure, Ending.OWN);
        }

        private void stop() {
            terminateTree(null, Ending.OWN);
        }

        /** A graceful stop: an actor of a program that is still starting first gets to the end of its on_start. */
        private void stopWhenStarted() {
            synchronized (lifecycleLock) {
                stopsWhenStarted = programActor && codeExecutor != null && !stopped.get() && !forceKillFenced
                        && !ref.readyFuture.isDone();
                if (stopsWhenStarted) return;
            }
            stop();
        }

        /** After the actor got ready. A stop that came before has waited for that. */
        private void stopIfAsked() {
            boolean asked;
            synchronized (lifecycleLock) {
                asked = stopsWhenStarted;
                stopsWhenStarted = false;
            }
            if (asked) stop();
        }

        private void cancel(ActorCancelledException cancellation) {
            terminateTree(cancellation, Ending.OWN);
        }

        /** The runtime ends this child because its parent ended; no parent code is needed. */
        private void endWithParent(ActorCell<?> parent, boolean guestMayRun) {
            terminateTree(new ActorCancelledException(ref.id(),
                            "parent actor " + parent.ref.id() + " terminated"),
                    guestMayRun ? Ending.WITH_PARENT : Ending.WITH_REVOKED_PARENT);
        }

        private void presealDescendantAdmissions(List<ActorCell<?>> roots) {
            ArrayDeque<ActorCell<?>> toSeal = new ArrayDeque<>(roots);
            Set<ActorCell<?>> seen =
                    Collections.newSetFromMap(new IdentityHashMap<>());
            while (!toSeal.isEmpty()) {
                ActorCell<?> child = toSeal.removeFirst();
                if (!seen.add(child)) continue;
                synchronized (child.lifecycleLock) {
                    if (!child.finalized) {
                        child.sealLocked();
                        child.draining = false;
                        toSeal.addAll(child.children);
                    }
                }
            }
        }

        private void quarantineChildStopFailure(Throwable failure) {
            synchronized (lifecycleLock) {
                sourceStopCleanupAborted = true;
                ref.terminationCause.compareAndSet(null,
                        new OresScheduler.CleanupIncompleteError(
                                "child STOP request failed; quarantine actor state",
                                failure));
                lifecycleLock.notifyAll();
            }
        }

        private void completeChildStopDispatch(Throwable failure) {
            synchronized (lifecycleLock) {
                if (failure != null) {
                    sourceStopCleanupAborted = true;
                    ref.terminationCause.compareAndSet(null,
                            new OresScheduler.CleanupIncompleteError(
                                    "asynchronous child STOP failed; quarantine actor state",
                                    failure));
                }
                if (pendingChildStopDispatches <= 0) {
                    sourceStopCleanupAborted = true;
                    ref.terminationCause.compareAndSet(null,
                            new OresScheduler.CleanupIncompleteError(
                                    "asynchronous child STOP dispatch receipt underflow"));
                } else {
                    pendingChildStopDispatches--;
                }
                if (stopped.get()) finalizeStopLocked();
                lifecycleLock.notifyAll();
            }
            completeFinalizationOutsideLock();
        }

        /**
         * Forbids guest code in every actor below this one, whether it is already
         * ending or its STOP has yet to run. One lifecycle lock is held at a time.
         */
        private void revokeGuestCodeBelow() {
            ArrayDeque<ActorCell<?>> below = new ArrayDeque<>();
            synchronized (lifecycleLock) { below.addAll(children); }
            while (!below.isEmpty()) {
                ActorCell<?> child = below.removeFirst();
                synchronized (child.lifecycleLock) {
                    child.guestRevoked = true;
                    child.gracefulTeardownPending = false;
                    child.gracefulTeardownRevoked = true;
                    below.addAll(child.children);
                    // Nothing else may be left to wake a child that only waited to tear down.
                    if (child.stopped.get()) child.finalizeStopLocked();
                    child.lifecycleLock.notifyAll();
                }
                child.completeFinalizationOutsideLock();
            }
        }

        private void terminateTree(Throwable cause, Ending ending) {
            boolean revoked;
            synchronized (lifecycleLock) {
                if (finalized) return;
                // Captured here: a force-kill lifts its fence once this returns,
                // while a child's STOP may still be queued.
                guestRevoked |= !guestMayRunLocked(cause, ending);
                revoked = guestRevoked;
            }
            // Also when this actor is already ending: its children may be too.
            if (revoked && !closed.get()) revokeGuestCodeBelow(); // close stops every actor itself
            if (!revoked && (cause == null || ending == Ending.WITH_PARENT) && tearsDownFirst(cause, ending)) return;
            requestTermination(cause, ending);
            // An actor that was already ending may have lost the turn it waited for.
            if (revoked) {
                synchronized (lifecycleLock) {
                    if (stopped.get()) finalizeStopLocked();
                    lifecycleLock.notifyAll();
                }
                completeFinalizationOutsideLock();
            }
        }

        /** False after a force-kill, a fatal host error or runtime close. */
        private boolean guestMayRunLocked(Throwable cause, Ending ending) {
            return !guestRevoked && ending != Ending.WITH_REVOKED_PARENT
                    && !closed.get() && !forceKillFenced
                    && !(cause instanceof SupervisorStrategy.FatalChildFailureException)
                    && (cause == null || actorFailureKind(cause) != ActorFailureKind.HOST_FATAL);
        }

        /**
         * An actor whose tear_down waits stops in two parts. First it takes no more
         * mail and runs tear_down, with its tasks and children still there. Then it
         * stops like any other. True if the first part has begun, now or before.
         */
        private boolean tearsDownFirst(Throwable cause, Ending ending) {
            synchronized (lifecycleLock) {
                if (stopped.get()) return false;
                if (hook != null) return !hook.start; // a start that is not over is cancelled
                if (codeExecutor == null || codeActorState == null || sourceReceiveSuspended
                        || gracefulTeardownStarted || gracefulTeardownRevoked
                        || restart != null && restart.cause != null
                        || !codeExecutor.tearDownWaits(codeActorType)) return false;
                hook = new WaitingHook(false, cause, ending, null);
                if (boundary != null) boundary.shut();
                sealing = true;
                draining = false;
            }
            schedule();
            return true;
        }

        /** A stop cannot wait for a tear_down that waits itself. */
        private boolean tearsDown() {
            synchronized (lifecycleLock) { return hook != null && !hook.start; }
        }

        private void requestTermination(Throwable cause, Ending ending) {
            boolean guestMayRun;
            List<ActorCell<?>> descendants;
            List<OresFuture<?>> pending;
            List<DrainWaiter> failedDrainWaiters;
            List<SourceReplyReceipt> abandonedReplies = new ArrayList<>();
            OresScheduler cleanupScheduler;
            Runnable cancellationSnapshot;
            boolean scheduleTeardown;
            Throwable unreported = null;
            Runnable failAsyncSendWaiters;
            SealedActorStateRegion sealedRegionToFence;
            SealedOwnedState ownedStateToFence;
            synchronized (lifecycleLock) {
                if (finalized) return;
                guestMayRun = guestMayRunLocked(cause, ending);
                boolean withParent = ending == Ending.WITH_PARENT && guestMayRun;
                // Already ending for its own reason: that decides its tear_down.
                if (withParent && stopped.get()) return;
                if (cause != null && ref.terminationCause.compareAndSet(null, cause) && withParent) {
                    parentEnded = cause;
                }
                if ((cause != null && cause != parentEnded) || !guestMayRun) {
                    gracefulTeardownPending = false;
                    gracefulTeardownRevoked = true;
                } else if (!stopped.get() && codeExecutor != null
                        && codeActorState != null && !sourceReceiveSuspended
                        && hook == null && !gracefulTeardownStarted
                        && !gracefulTeardownRevoked) {
                    gracefulTeardownPending = true;
                }
                // STOP is single-shot. Reentrant supervisor/host requests must
                // not re-close a channel or reset the cleanup admission fence.
                if (!stopped.compareAndSet(false, true)) return;
                if (boundary != null) {
                    if (cause == null || ending != Ending.OWN || cause instanceof ActorCancelledException) boundary.shut();
                    else boundary.failed();
                }
                if (parent != null
                        && parent.behaviorFactory instanceof SupervisorStrategy.SupervisorFactory<?> director) {
                    try {
                        cleanupDeadline = MonotonicTimerDriver.shared().armAfter(
                                director.retirementLimit().toNanos(), this::reportIncompleteCleanup);
                    } catch (RejectedExecutionException timersFull) {
                        // STOP must still complete. The parent then hears of a
                        // failure only once this child has retired.
                    }
                }
                // A deliberate stop ends a supervised instance. After a failure
                // or a cancellation its supervisor decides.
                if (restart != null && restart.cause == null) restart = null; // the program ends, and tear_down may run
                if (restart != null) {
                    if (cause == null && !restart.starting) unreported = restart.cause;
                    restart = null;
                    gracefulTeardownPending = false; // the incarnation it belongs to has failed
                    gracefulTeardownRevoked = true;
                }
                instanceMayContinue = cause != null && !closed.get();
                for (ActorInstance<?> child : childInstances) child.end();
                if (physicalResources != null) physicalResources.seal();
                receiveAdmission.fence();
                // Capture only the sealed compiler-owned region. This is a
                // non-guest STOP fence; do not hold lifecycleLock while
                // closing the region's loan arbiter.
                sealedRegionToFence = sealedRegion(codeActorState);
                ownedStateToFence = codeActorState == null ? null : codeActorState.sealedOwnedState();
                sealing = true;
                // STOP invalidates ordinary wake receipts before draining the
                // queue; already-admitted SourceTask cleanup retains authority.
                continuationLedger.sealOrdinary();
                cleanupScheduler = sourceScheduler;
                sourceStopCleanupPending = cleanupScheduler != null;
                pendingOperationRevocationPending = true;
                // No guest Task can enter after STOP: seal the scheduler's
                // own admission monitor while our lifecycle monitor is held.
                // This phase does not cancel Futures or invoke subscribers.
                cancellationSnapshot = cleanupScheduler == null ? null
                        : cleanupScheduler.sealActorStopAdmission(
                                this::sourceTaskCleanupQuiesced);
                Throwable asyncSendFailure = cause == null ? terminated(ref) : cause;
                failAsyncSendWaiters = sealAsyncSendAdmission(asyncSendFailure);
                // STOP closes new CONTROL admission. Queued notices can move
                // now; an admitted local callback retains its original lease
                // until endTurn. No root consumer may race that callback.
                childControl.transferPublishedTo(rootSupervisionControl, activeTurns == 0);
                // Detach pending observers under the actor monitor. Settling an
                // OresFuture invokes runtime callbacks inline, so never settle
                // one while holding lifecycleLock.
                failedDrainWaiters = List.copyOf(pendingDrains);
                pendingDrains.clear();
                pendingStopDrainNotifications = failedDrainWaiters.size();
                if (cause == null) mailbox.close();
                else mailbox.close(cause);
                continuationMailbox.close(cause);
                drainOrdinaryMailboxReservations(abandonedReplies);
                pendingStopDrainNotifications = Math.addExact(pendingStopDrainNotifications, abandonedReplies.size());
                // Leave sourceTaskMailbox open: the stopped actor's scheduler
                // still owns authenticated lexical unwind continuations.
                descendants = List.copyOf(children);
                pendingChildStopDispatches =
                        physicalStopDispatcher == null ? 0 : descendants.size();
                pending = List.copyOf(pendingOperations);
                // Cancellation may already have won the terminal CAS on a
                // different thread, whose revoker or subscriber is still
                // physically running. A second cancel() cannot join it.
                // Reserve exactly one notification-drain receipt per owner.
                pendingStopFutureNotifications = pending.size();
                pendingOperations.clear();
                finalizeStopLocked();
                scheduleTeardown = gracefulTeardownPending
                        && activeTurns == 0 && !scheduled.get();
                lifecycleLock.notifyAll();
            }
            // It failed, and is stopped before it could restart.
            if (unreported != null) codeExecutor.reportFailure(codeActorType, unreported, false);
            // STOP fences new critical loans and existing views, but cannot
            // free backing scalars yet, even if zero loans are currently
            // active. The source scheduler must physically quiesce first.
            // Finalization calls close() after cleanup and loan release.
            // Never take the region/loan monitor under lifecycleLock.
            if (sealedRegionToFence != null) {
                try { sealedRegionToFence.sealOnStop(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) { recordFinalizationFailure(failure); }
            }
            if (ownedStateToFence != null) {
                try { ownedStateToFence.sealOnStop(); }
                catch (VirtualMachineError | ThreadDeath fatal) { throw fatal; }
                catch (Throwable failure) { recordFinalizationFailure(failure); }
            }
            // Runtime Future callbacks can take other actor/lifecycle locks.
            // Publish pending-producer failure only after lifecycleLock and
            // mailboxAccountingLock have both been released.
            failAsyncSendWaiters.run();
            if (scheduleTeardown) schedule();

            // Physical sibling teardown may block or queue. All descendants,
            // not merely immediate children, must reject new work BEFORE
            // those asynchronous dispatches are submitted.
            presealDescendantAdmissions(descendants);

            // Propagate every sibling STOP without coupling it to another
            // sibling's blocking revoker when a VM-owned physical STOP
            // dispatcher exists. All siblings are already admission-sealed.
            // Parent DONE joins each dispatch receipt AND child finalization.
            if (physicalStopDispatcher != null) {
                for (ActorCell<?> child : descendants) {
                    // Exactly one accounting release even if a broken host
                    // dispatcher schedules a task and then throws.
                    java.util.concurrent.atomic.AtomicBoolean received =
                            new java.util.concurrent.atomic.AtomicBoolean();
                    Thread submittingThread = Thread.currentThread();
                    // Only the submitting thread reads or writes this.
                    boolean[] submitting = {true};
                    Runnable teardown = () -> {
                        Throwable failure = null;
                        try {
                            // Reject a host dispatcher that runs physical
                            // revokers inline. It could otherwise block the
                            // actor or the VM's CONTROL scheduler indefinitely.
                            // A pool worker that queued this job while stopping
                            // its parent may run it later; that is not inline.
                            if (Thread.currentThread() == submittingThread && submitting[0]) {
                                throw new IllegalStateException(
                                        "physical STOP dispatcher executed teardown on submitting thread");
                            }
                            child.endWithParent(this, guestMayRun);
                        } catch (RuntimeException | Error stoppedFailure) {
                            failure = stoppedFailure;
                        } finally {
                            if (received.compareAndSet(false, true)) {
                                completeChildStopDispatch(failure);
                            }
                        }
                    };
                    try {
                        physicalStopDispatcher.execute(teardown, discarded -> {
                            // A queued task discarded by shutdown did not
                            // invoke child.cancel(). This receipt MUST report
                            // failure, even for a buggy dispatcher passing
                            // null; it must never manufacture a clean release.
                            Throwable rejected = discarded == null
                                    ? new IllegalStateException(
                                            "physical STOP discarded without failure reason")
                                    : discarded;
                            if (received.compareAndSet(false, true)) {
                                completeChildStopDispatch(rejected);
                            } else {
                                // A broken host may deliver duplicate or
                                // conflicting callbacks. Never treat that as
                                // a successful physical teardown.
                                quarantineChildStopFailure(
                                        new IllegalStateException(
                                                "duplicate physical STOP discard receipt",
                                                rejected));
                            }
                        });
                    } catch (RuntimeException | Error admissionFailure) {
                        // Rejecting after enqueue is a host-contract breach:
                        // quarantine even if the queued callback later runs.
                        if (received.compareAndSet(false, true)) {
                            completeChildStopDispatch(admissionFailure);
                        } else {
                            quarantineChildStopFailure(admissionFailure);
                        }
                    } finally {
                        submitting[0] = false;
                    }
                }
            } else {
                // Standalone host runtime compatibility: no implicit new
                // pool/thread per actor and no CONTROL carrier may block here.
                // The universal sibling admission pre-fence still applies.
                for (ActorCell<?> child : descendants) {
                    try {
                        child.endWithParent(this, guestMayRun);
                    } catch (RuntimeException | Error failure) {
                        quarantineChildStopFailure(failure);
                    }
                }
            }

            // Establish receipts before requesting cancellation. A concurrent
            // cancellation may already have published isCancelled() while its
            // revocation hook or terminal subscribers are still executing;
            // only the winning settlement's notification-drain receipt joins
            // that physical work. Registration can itself immediately call
            // back when a Future has already fully settled.
            Throwable notificationRegistrationFailure = null;
            for (OresFuture<?> future : pending) {
                try {
                    future.whenNotificationsDrainedRuntime(() -> {
                        synchronized (lifecycleLock) {
                            if (pendingStopFutureNotifications <= 0) {
                                sourceStopCleanupAborted = true;
                                ref.terminationCause.compareAndSet(null,
                                        new OresScheduler.CleanupIncompleteError(
                                                "actor owned Future notification receipt underflow"));
                                lifecycleLock.notifyAll();
                                return;
                            }
                            pendingStopFutureNotifications--;
                            Throwable physicalFailure = future.cancellationHookFailureFromRuntime();
                            if (physicalFailure != null) {
                                sourceStopCleanupAborted = true;
                                ref.terminationCause.compareAndSet(null,
                                        new OresScheduler.CleanupIncompleteError(
                                                "actor STOP owned Future revocation failed",
                                                physicalFailure));
                            }
                            if (stopped.get() && !pendingOperationRevocationPending) {
                                finalizeStopLocked();
                            }
                            lifecycleLock.notifyAll();
                        }
                        completeFinalizationOutsideLock();
                    });
                } catch (RuntimeException | Error failure) {
                    // A registration failure cannot be mistaken for a drain
                    // receipt. The outstanding count deliberately quarantines.
                    notificationRegistrationFailure =
                            accumulateCleanupFailure(notificationRegistrationFailure, failure);
                }
            }
            if (notificationRegistrationFailure != null) {
                synchronized (lifecycleLock) {
                    sourceStopCleanupAborted = true;
                    ref.terminationCause.compareAndSet(null,
                            new OresScheduler.CleanupIncompleteError(
                                    "actor owned Future notification registration failed",
                                    notificationRegistrationFailure));
                    lifecycleLock.notifyAll();
                }
            }

            // The Future revocation must finish BEFORE arena reclamation,
            // not afterward. One failing revoker may not skip the others.
            // This is only the logical revoker phase: physical I/O / FFI
            // loan receipts remain a separate supervisor integration gate.
            Throwable revocationFailure = null;
            try {
                // After a panic no cleanup of this actor goes on, also none that already runs.
                if (cleanupScheduler != null && cause != null && codeExecutor != null
                        && codeExecutor.isPanic(cause)) cleanupScheduler.endRunningCleanups();
                Set<OresFuture<?>> kept = cleanupScheduler == null
                        ? Set.of() : cleanupScheduler.futuresOfRunningCleanups();
                for (OresFuture<?> future : pending) {
                    if (kept.contains(future)) continue;
                    try {
                        future.cancel(false);
                    } catch (RuntimeException | Error failure) {
                        revocationFailure =
                                accumulateCleanupFailure(revocationFailure, failure);
                    }
                }
            } finally {
                synchronized (lifecycleLock) {
                    pendingOperationRevocationPending = false;
                    if (revocationFailure != null) {
                        sourceStopCleanupAborted = true;
                        ref.terminationCause.compareAndSet(null,
                                new OresScheduler.CleanupIncompleteError(
                                        "actor owned Future revocation failed; quarantine arena",
                                        revocationFailure));
                    }
                    finalizeStopLocked();
                    lifecycleLock.notifyAll();
                }
                completeFinalizationOutsideLock();
            }

            // The snapshot and admission seal happened AT STOP under its
            // monitor. Publish cancellation only now, outside lifecycleLock:
            // synchronous Future subscribers must never re-enter a held lock.
            if (cleanupScheduler != null) {
                Throwable admissionFailure = null;
                try {
                    cancellationSnapshot.run();
                } catch (RuntimeException | Error failure) {
                    admissionFailure = failure;
                } finally {
                    synchronized (lifecycleLock) {
                        sourceStopCleanupPending = false;
                        // Cleanup-origin registration failures may race the
                        // STOP cancellation snapshot. Never erase an earlier
                        // fail-closed quarantine marker when the snapshot
                        // itself succeeds.
                        sourceStopCleanupAborted |= admissionFailure != null;
                        sourceStopCleanupActive = admissionFailure == null
                                && !forceKillFenced && !closed.get();
                        if (admissionFailure != null) {
                            ref.terminationCause.compareAndSet(null,
                                    new OresScheduler.CleanupIncompleteError(
                                            "actor source cancellation admission failed",
                                            admissionFailure));
                        }
                        finalizeStopLocked();
                        lifecycleLock.notifyAll();
                    }
                    completeFinalizationOutsideLock();
                }
                if (admissionFailure == null || gracefulTeardownPending) schedule();
            }

            // Drain observer settlement is intentionally LAST. Host waiter
            // callbacks are synchronous and may block indefinitely, so they
            // cannot precede child STOP propagation, owned-Future revocation,
            // or scheduler lexical-cancellation requests. Track their physical
            // notification drains separately from guest resource receipts.
            Throwable drainFailure = cause == null ? terminated(ref) : cause;
            Throwable drainPublishFailure = null;
            String why = cause == null || ending != Ending.OWN || cause instanceof ActorCancelledException
                    ? "The actor stopped before it answered" : requestFailureText(cause);
            for (SourceReplyReceipt reply : abandonedReplies) {
                try {
                    reply.result.whenNotificationsDrainedRuntime(() -> {
                        synchronized (lifecycleLock) {
                            if (pendingStopDrainNotifications <= 0) throw new IllegalStateException("source reply STOP receipt underflow");
                            pendingStopDrainNotifications--;
                            if (stopped.get() && !sourceStopCleanupPending && !pendingOperationRevocationPending)
                                finalizeStopLocked();
                            lifecycleLock.notifyAll();
                        }
                        completeFinalizationOutsideLock();
                    });
                    reply.failWithActor(why);
                } catch (RuntimeException | Error failure) {
                    drainPublishFailure = accumulateCleanupFailure(drainPublishFailure, failure);
                }
            }
            for (DrainWaiter waiter : failedDrainWaiters) {
                OresFuture<Void> observer = waiter.completion();
                try {
                    observer.whenNotificationsDrainedRuntime(() -> {
                        synchronized (lifecycleLock) {
                            if (pendingStopDrainNotifications <= 0) {
                                sourceStopCleanupAborted = true;
                                ref.terminationCause.compareAndSet(null,
                                        new OresScheduler.CleanupIncompleteError(
                                                "actor STOP drain observer receipt underflow"));
                                lifecycleLock.notifyAll();
                                return;
                            }
                            pendingStopDrainNotifications--;
                            if (stopped.get() && !sourceStopCleanupPending
                                    && !pendingOperationRevocationPending) {
                                finalizeStopLocked();
                            }
                            lifecycleLock.notifyAll();
                        }
                        completeFinalizationOutsideLock();
                    });
                    observer.failFromRuntime(drainFailure);
                } catch (RuntimeException | Error failure) {
                    // A failed observer registration/settlement cannot count
                    // as a completed drain. Preserve the count and quarantine,
                    // but always attempt every remaining observer.
                    drainPublishFailure =
                            accumulateCleanupFailure(drainPublishFailure, failure);
                }
            }
            if (drainPublishFailure != null) {
                synchronized (lifecycleLock) {
                    sourceStopCleanupAborted = true;
                    ref.terminationCause.compareAndSet(null,
                            new OresScheduler.CleanupIncompleteError(
                                    "actor STOP drain notification failed; quarantine arena",
                                    drainPublishFailure));
                    lifecycleLock.notifyAll();
                }
            }
        }
    }
}
