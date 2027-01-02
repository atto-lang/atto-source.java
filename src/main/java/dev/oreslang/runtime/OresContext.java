package dev.oreslang.runtime;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.TruffleLanguage.ContextReference;
import com.oracle.truffle.api.nodes.Node;
import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class OresContext implements AutoCloseable {
    // A failed physical shutdown must never let Truffle/actor heaps disappear
    // merely because the host dropped the context wrapper. This quarantine is
    // released only after every mandatory retirement gate has succeeded.
    private static final java.util.Set<OresContext> QUARANTINED_CONTEXTS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ContextReference<OresContext> REFERENCE = ContextReference.create(OresLanguage.class);

    private final OresLanguage language;
    private final int sourceQuantumBackedges;
    private final long sourceQuantumNanos;
    private final TruffleLanguage.Env env;
    private final java.util.List<String> guestArguments;
    private final BufferedReader input;
    private final PrintWriter output;
    private final AsyncStdioLogs asyncStdio;
    private final AsyncStdioLogs asyncStderr;
    private final BufferedStdioOutputs bufferedOutputs;
    private final OresVM vm;
    private final ArrayBlockingQueue<Runnable> isolatedRootTurns;
    private final ActorRuntime actors;
    // One trusted WAL shard registry per OresContext; not guest-exposed.
    private final DbWalTrustedGrantRegistry dbWalGrants;
    DbWalTrustedGrantRegistry dbWalGrants() { return dbWalGrants; }
    private final SourceActorPubSub actorPubSub;
    private final AsyncRuntime asyncRuntime;
    private final RuntimeGarbageCollector garbageCollector;
    private final AsyncNativeIo nativeIo = new AsyncNativeIo();
    private final HostFiles hostFiles = new HostFiles(this);
    public HostFiles hostFiles() { return hostFiles; }
    private volatile dev.oreslang.runtime.persistence.EventSourcedCallsV1 eventSourced;
    /** The journal of the program's event-sourced actors. The host opens it before main and closes it after. */
    void eventSourced(dev.oreslang.runtime.persistence.EventSourcedCallsV1 calls) { eventSourced = calls; }
    /** Sends a request of std.distributed.transaction. */
    public OresFuture<String> callEventSourced(String request) {
        if (eventSourced == null) throw new IllegalStateException("start the program with --journal PATH, which keeps its actors");
        return OresFuture.from(eventSourced.call(actors, request));
    }
    private final SourceSqlite sourceSqlite = new SourceSqlite(this);
    public SourceSqlite sourceSqlite() { return sourceSqlite; }
    private final SourceStdin sourceStdin = new SourceStdin();
    public SourceStdin sourceStdin() { return sourceStdin; }
    // Root-owned OS subprocesses, closed before native worker retirement.
    private final NativeChildProcesses childProcesses = new NativeChildProcesses();
    public NativeChildProcesses childProcesses() { return childProcesses; }
    // Host-provisioned at context creation; default is DENY with no service.
    private final WorkflowHostServiceRegistry workflowHostServices;
    public AsyncNativeIo nativeIo() { return nativeIo; }
    // Guest-visible timers (process.sleep_async). Revoked before actor and
    // native I/O retirement so no clock callback outlives the context.
    private final OresTimers guestTimers;
    public OresTimers guestTimers() { return guestTimers; }
    private final NativeThreads nativeThreads = new NativeThreads(
            NativeThreads.configuredLimit(), turn -> executeGuestTurn(turn, false), this::isCancelling);

    private boolean isCancelling() {
        TruffleContext context = env.getContext();
        return context.isCancelling() || context.isExiting();
    }

    /** Threads of {@code thread.create}, which a program may start only if its host allows it. */
    public NativeThreads nativeThreads() {
        requireCapability(IsolatePolicy.Capability.THREAD_CREATE, "thread.create");
        if (isolatePolicy.adversarial() || ActorRuntime.currentActorKind() == ActorRuntime.ActorKind.UNTRUSTED)
            throw new SecurityException("untrusted code cannot start threads");
        return nativeThreads;
    }
    /** Typed intrinsic only; returns guest-owned scalar data, never host handles. */
    public OresFuture<java.util.List<Object>> submitWorkflowGuest(Object payload) {
        requireCapability(IsolatePolicy.Capability.WORKFLOW_STORAGE, "rt workflow_request");
        if (isolatePolicy.adversarial()
                || ActorRuntime.currentActorKind() == ActorRuntime.ActorKind.UNTRUSTED) {
            throw new SecurityException("untrusted actor/isolate cannot invoke workflow host services");
        }
        return WorkflowGuestPort.submit(workflowHostServices, payload);
    }
    private final OutboundEgressPolicy.Policy outboundHttpPolicy =
            OutboundEgressPolicy.Policy.loopbackOnly();
    private final PinnedHttpTransport.ConnectionBudget outboundHttpBudget =
            new PinnedHttpTransport.ConnectionBudget(
                    outboundHttpPolicy.limits());
    private BoundedDnsResolver outboundDnsResolver;

    OutboundEgressPolicy.Policy outboundHttpPolicy() {
        return outboundHttpPolicy;
    }

    PinnedHttpTransport.ConnectionBudget outboundHttpBudget() {
        return outboundHttpBudget;
    }

    synchronized BoundedDnsResolver outboundDnsResolver() {
        if (outboundDnsResolver == null) {
            outboundDnsResolver = BoundedDnsResolver.system(
                    nativeIo,
                    outboundHttpPolicy.limits().connectTimeout());
        }
        return outboundDnsResolver;
    }
    private final NativeHttp http = new NativeHttp(this);
    public NativeHttp http() { return http; }

    private final UUID contextId = UUID.randomUUID();
    private final AtomicLong schedulerSafepoints = new AtomicLong();
    private final AtomicLong sourceLoopCooperates = new AtomicLong();
    private final IsolatePolicy isolatePolicy;
    private final RuntimePermissions runtimePermissions;
    private final PermissionCheckMode permissionCheckMode;
    private final ExecutionProfile executionProfile;
    // Compiler/runtime-only numeric probe recorder; never a userland OTel SDK.
    private final AutoTraceRecorder autoTrace = new AutoTraceRecorder(
            AutoTraceRecorder.DEFAULT_CAPACITY, false);
    // Bounded semantic span staging; separate from core numeric diagnostics
    // and not an OTLP exporter. Off path allocates no per-request span.
    private final SemanticTraceBuffer semanticTrace =
            new SemanticTraceBuffer(autoTrace, 4096);
    private final boolean autoTraceReceipt;
    private final ReentrantLock adversarialActorTurnLock = new ReentrantLock(true);
    private final Map<String, Object> linkedCodeUnits = new java.util.concurrent.ConcurrentHashMap<>();
    // Exactly one immutable code image per linked source unit for all actor kinds.
    // Per-actor mutable heaps/closures are never published into this store.
    private final SharedCodeImageStore sharedCodeImages = new SharedCodeImageStore();
    private final Map<String, EvaluatedUnit> evaluatedUnits =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> linkedImportResolutions = new HashMap<>();

    public Object asGuestHostValue(Object value) {
        requireCapability(IsolatePolicy.Capability.JAVA_INTEROP, "Java host argument conversion");
        return env.asGuestValue(value);
    }

    // Set once and never cleared. A guard enters guest values only through a
    // mutex member or a host channel/future; actor transport rejects guards.
    private volatile boolean mutexUsed;

    /** Call before this context's guest code can receive a mutex guard. */
    public void recordMutexUse() { mutexUsed = true; }

    /** False when no value of this context's guest code can hold a live guard. */
    public boolean mayHoldMutexGuards() {
        return mutexUsed && OresMutex.mayHaveLiveGuards();
    }

    /** Recover only supported runtime handles from an allowlisted host call. */
    public Object unwrapHostRuntimeValue(Object value) {
        requireCapability(IsolatePolicy.Capability.JAVA_INTEROP, "Java runtime handle conversion");
        if (env.isHostObject(value)) {
            Object host = env.asHostObject(value);
            if (host instanceof ChannelRuntime.Channel<?>
                    || host instanceof OresFuture<?>
                    || host instanceof CompletionStage<?>
                    || host instanceof java.util.concurrent.Future<?>) {
                // Any of these may later deliver a guard acquired by host code.
                recordMutexUse();
                return host;
            }
        }
        return value;
    }

    public OresContext(OresLanguage language, TruffleLanguage.Env env) {
        this(language, env, SourceCooperationQuantum.MAX_BACKEDGES_PER_DISPATCH,
                SourceCooperationQuantum.SOFT_DISPATCH_QUANTUM_NANOS);
    }

    /** Host-owned immutable source-task policy. No guest argv or environment parsing. */
    public OresContext(OresLanguage language, TruffleLanguage.Env env,
            int sourceQuantumBackedges, long sourceQuantumNanos) {
        if (sourceQuantumBackedges < SourceCooperationQuantum.MIN_CONFIGURED_BACKEDGES
                || sourceQuantumBackedges > SourceCooperationQuantum.MAX_CONFIGURED_BACKEDGES
                || sourceQuantumNanos <= 0) {
            throw new IllegalArgumentException("invalid cooperation quantum");
        }
        this.sourceQuantumBackedges = sourceQuantumBackedges;
        this.sourceQuantumNanos = sourceQuantumNanos;
        long contextPerf = CorePerf.start();
        this.language = language;
        this.env = env;
        this.guestArguments = GuestProcessArguments.forNewContext();
        this.input = new BufferedReader(new InputStreamReader(env.in(), StandardCharsets.UTF_8));
        this.output = new PrintWriter(new OutputStreamWriter(IsolateHostStream.of(env.out()), StandardCharsets.UTF_8), true);
        this.asyncStdio = AsyncStdioLogs.standardOutput(this.output);
        this.asyncStderr = new AsyncStdioLogs(new PrintWriter(
                new OutputStreamWriter(IsolateHostStream.of(env.err()), StandardCharsets.UTF_8), true));
        this.bufferedOutputs = new BufferedStdioOutputs(asyncStdio, asyncStderr, null);
        this.isolatePolicy = IsolatePolicy.fromApplicationArguments(env.getApplicationArguments());
        if (isolatePolicy.adversarial()
                && (sourceQuantumBackedges != SourceCooperationQuantum.MAX_BACKEDGES_PER_DISPATCH
                    || sourceQuantumNanos != SourceCooperationQuantum.SOFT_DISPATCH_QUANTUM_NANOS)) {
            throw new IllegalArgumentException("custom cooperation quantum requires trusted isolate");
        }
        // No host workflow service may enter an adversarial VM context.
        // Consume a one-shot provision even when forbidden so it cannot leak
        // into a later trusted context on this embedding thread.
        this.workflowHostServices = WorkflowHostServiceRegistry.forNewContext(
                !isolatePolicy.adversarial());
        this.runtimePermissions = RuntimePermissions.fromApplicationArguments(
                env.getApplicationArguments(), isolatePolicy);
        this.permissionCheckMode = PermissionCheckMode.fromApplicationArguments(
                env.getApplicationArguments());
        this.executionProfile = IsolatePolicy.executionProfileFromApplicationArguments(env.getApplicationArguments());
        // Host-provisioned application args only. Unknown/malformed tracing
        // controls fail closed; no guest instruction or OTel environment
        // variable grants exporter or logging permissions.
        boolean calls = false;
        boolean receipt = false;
        for (String arg : env.getApplicationArguments()) {
            if (arg.startsWith("--ores-telemetry=")) {
                String mode = arg.substring("--ores-telemetry=".length());
                if (!mode.equals("off") && !mode.equals("calls")) {
                    throw new IllegalArgumentException("unsupported telemetry mode: " + mode);
                }
                calls = mode.equals("calls");
            } else if (arg.startsWith("--ores-telemetry-receipt=")) {
                String value = arg.substring("--ores-telemetry-receipt=".length());
                if (!value.equals("stderr") && !value.equals("none")) {
                    throw new IllegalArgumentException("unsupported telemetry receipt: " + value);
                }
                receipt = value.equals("stderr");
            }
        }
        if ((calls || receipt) && (isolatePolicy.adversarial()
                || !isolatePolicy.capabilities().contains(IsolatePolicy.Capability.STDOUT))) {
            throw new SecurityException(
                    "automatic call diagnostics require trusted stdout-enabled isolate");
        }
        if (receipt && !calls) {
            throw new IllegalArgumentException(
                    "telemetry receipt requires --ores-telemetry=calls");
        }
        if (calls && !autoTrace.reconfigureCalls(true)) {
            throw new IllegalStateException("compiled call telemetry sites unavailable");
        }
        this.autoTraceReceipt = receipt;
        // UNTRUSTED contexts admit one guest thread and the isolate's JNI
        // scope belongs to the calling thread. Root task turns retain that
        // admission while runtime CONTROL carriers remain prestarted.
        this.isolatedRootTurns = isolatePolicy.adversarial()
                ? new ArrayBlockingQueue<>(65_536) : null;
        long controlPerf = CorePerf.start();
        OresVM vm = OresVM.create(this::executeRootTurn,
                isolatedRootTurns == null ? null : turn -> {
                    if (!isolatedRootTurns.offer(turn)) {
                        throw new RejectedExecutionException("isolated root turn queue is full");
                    }
                });
        CorePerf.end(CorePerf.VM_CONTROL_STARTUP, controlPerf);
        if (!vm.started()) {
            vm.close();
            throw new IllegalStateException(
                    "Oreslang VM startup barrier was not established before context admission");
        }

        guestTimers = new OresTimers(vm.nioReadiness());
        ActorRuntime actors = null;
        AsyncRuntime async = null;
        RuntimeGarbageCollector gc = null;
        try {
            actors = vm.createActorRuntime(
                    isolatePolicy,
                    ActorRuntime.DispatcherConfig.defaults(),
                    this::executeActorTurn);
            // Trusted host opt-in only. Actor mail carries immutable metadata
            // independently of payload; no third-party exporter is installed.
            actors.configureTracePropagation(autoTrace.enabled());
            if (autoTrace.enabled()) actors.configureTraceSpanBuffer(semanticTrace);
            async = new AsyncRuntime(this::executeAsyncTurn);
            gc = new RuntimeGarbageCollector();
            // Install BEFORE publishing this actor runtime to any guest.
            // The arena-release gate runs before actorExitHook and is notified
            // by the final physical worker/resource-loan receipt.
            actors.setNativeIoLoanRetirementGate(nativeIo::actorPhysicallyRetired);
            nativeIo.setActorLoanRetiredListener(actors::onNativeIoLoanRetired);
            nativeIo.bindActorPhysicalReceipts(actors);
            RuntimeGarbageCollector collector = gc;
            actors.setActorExitHook(domain -> {
                Throwable failure = null;
                try { sourceSqlite.retireActorConnections(domain); }
                catch (RuntimeException | Error cleanup) { failure = cleanup; }
                try { collector.retireActorDomain(domain); }
                catch (RuntimeException | Error cleanup) {
                    failure = CleanupFailurePrecedence.merge(failure, cleanup);
                }
                if (failure != null) CleanupFailurePrecedence.throwUnchecked(failure);
            });

            this.vm = vm;
            this.actors = actors;
            this.dbWalGrants = new DbWalTrustedGrantRegistry(actors);
            this.actorPubSub = new SourceActorPubSub(actors);
            this.asyncRuntime = async;
            this.garbageCollector = gc;
        } catch (RuntimeException | Error failure) {
            Throwable finalFailure = failure;
            if (async != null) {
                try { async.close(); }
                catch (RuntimeException | Error cleanup) {
                    finalFailure = CleanupFailurePrecedence.merge(finalFailure, cleanup);
                }
            }
            // VM owns the admitted actor runtime and retires it before CONTROL.
            try { vm.close(); }
            catch (RuntimeException | Error cleanup) {
                finalFailure = CleanupFailurePrecedence.merge(finalFailure, cleanup);
            }
            finalFailure = sealBufferedOutput(finalFailure, asyncStdio, asyncStderr);
            finalFailure = closeBufferedOutput(finalFailure, asyncStdio, asyncStderr);
            CleanupFailurePrecedence.throwUnchecked(finalFailure);
            throw new AssertionError("unreachable");
        }
        CorePerf.end(CorePerf.CONTEXT_STARTUP, contextPerf);
    }

    public static OresContext get(Node node) {
        return REFERENCE.get(node);
    }

    public OresLanguage language() { return language; }
    public TruffleLanguage.Env env() { return env; }
    public long guestArgumentCount() { return guestArguments.size(); }
    public String guestArgument(long index) {
        if (index < 0 || index >= guestArguments.size())
            throw new IllegalArgumentException("process.arg index outside guest argument bounds");
        return guestArguments.get((int) index);
    }
    public BufferedReader input() { return input; }
    public PrintWriter output() { return output; }
    public AsyncStdioLogs asyncStdio() { return asyncStdio; }

    /** Internal lowering target, not a guest member or a delivery receipt.
     * Resolved call-site proof and safe continuation lowering are required
     * before the compiler may use this entry. Null means immediate admission.
     */
    public <T> OresScheduler.Step<T> prepareBufferedStdio(boolean stderr, String text) {
        requireCapability(IsolatePolicy.Capability.STDOUT, "buffered process stdio");
        return OresScheduler.stdioAdmissionOrImmediate(bufferedOutputs.queue(stderr ? BufferedStdioOutputs.Endpoint.ERR : BufferedStdioOutputs.Endpoint.OUT), text);
    }

    /** Internal lowering target only; shares existing stderr authority and physical queue. */
    public <T> OresScheduler.Step<T> prepareBufferedMetadata(String text) {
        requireCapability(IsolatePolicy.Capability.STDOUT, "buffered process metadata");
        return OresScheduler.stdioAdmissionOrImmediate(bufferedOutputs.queue(BufferedStdioOutputs.Endpoint.META), text);
    }

    // Seal both endpoints before joining either; independent cleanup must
    // continue after a failure and retain the existing fatal precedence.
    static Throwable sealBufferedOutput(Throwable failure, AsyncStdioLogs out, AsyncStdioLogs err) {
        try { out.sealAdmission(); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        try { err.sealAdmission(); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        return failure;
    }

    static Throwable closeBufferedOutput(Throwable failure, AsyncStdioLogs out, AsyncStdioLogs err) {
        long deadline = AsyncStdioLogs.closeDeadlineNanos();
        try { out.beginClose(); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        try { err.beginClose(); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        try { out.awaitCloseUntil(deadline); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        try { err.awaitCloseUntil(deadline); }
        catch (RuntimeException | Error e) { failure = CleanupFailurePrecedence.merge(failure, e); }
        return failure;
    }
    public OresVM vm() { return vm; }
    /** Futures of `do task` detached tasks, joined after root main completes. */
    private final java.util.List<OresFuture<?>> detachedTasks =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    public void registerDetachedTask(Object task) {
        if (task instanceof OresFuture<?> future) detachedTasks.add(future);
    }

    public ActorRuntime actors() { return actors; }
    public SourceActorPubSub actorPubSub() { return actorPubSub; }
    public AsyncRuntime asyncRuntime() { return asyncRuntime; }
    public RuntimeGarbageCollector garbageCollector() { return garbageCollector; }
    public UUID contextId() { return contextId; }
    public IsolatePolicy isolatePolicy() { return isolatePolicy; }
    public RuntimePermissions runtimePermissions() { return runtimePermissions; }
    public PermissionCheckMode permissionCheckMode() { return permissionCheckMode; }
    public ExecutionProfile executionProfile() { return executionProfile; }
    /** Internal compiler-generated probe entry; no source guest export. */
    public AutoTraceRecorder autoTrace() { return autoTrace; }
    /** Internal trusted span-lifecycle hook; not guest-accessible telemetry. */
    public SemanticTraceBuffer semanticTrace() { return semanticTrace; }

    public Object lookupHostSymbol(String className) {
        requireCapability(IsolatePolicy.Capability.JAVA_INTEROP, "Java host import " + className);
        if (!env.isHostLookupAllowed()) {
            throw new SecurityException("Java host class lookup is disabled by the embedding Context");
        }
        try {
            return env.lookupHostSymbol(className);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException(
                    "Java host class is not allowlisted or unavailable: " + className,
                    failure);
        }
    }

    public void requireCapability(IsolatePolicy.Capability capability, String api) {
        IsolatePolicy actorPolicy = ActorRuntime.currentActorPolicy();
        if (actorPolicy != null && ActorRuntime.currentActorRuntime() != actors) {
            throw new SecurityException(
                    "actor capability check crossed ActorRuntime boundary for " + api);
        }
        requireEffectiveCapability(isolatePolicy, capability, api);
    }

    public void requirePermission(
            RuntimePermissions.Permission permission,
            String resource,
            String api) {
        requireCapability(permission.capability(), api);
        runtimePermissions.require(permission, resource, api);
    }

    /**
     * Authorize lexical filesystem scope before walking path components. Still
     * requires the independent canonical permission check before actual I/O.
     */
    public void requireLexicalFilesystemPermission(
            RuntimePermissions.Permission permission, String resource, String api) {
        requireCapability(permission.capability(), api);
        runtimePermissions.requireLexicalFilesystemPath(permission, resource, api);
    }

    static void requireEffectiveCapability(
            IsolatePolicy contextPolicy,
            IsolatePolicy.Capability capability,
            String api) {
        // Actor turns execute inside the parent Truffle context, but they may
        // have a strictly narrower capability set than that context. Always
        // enforce the actor-local policy first so helper functions, imported
        // code, and ordinary class methods cannot launder authority from the
        // parent context into a private actor.
        IsolatePolicy actorPolicy = ActorRuntime.currentActorPolicy();
        if (actorPolicy != null) actorPolicy.require(capability, api);
        contextPolicy.require(capability, api);
    }

    /**
     * Compiler-injected VM checkpoint for cancellation and quota accounting.
     *
     * <p>This is not, by itself, a resumable preemption operation. Code that
     * wants to release its carrier must be continuation-lowered and return an
     * {@link OresScheduler.Cooperate} step. Keeping these concepts separate
     * prevents an OS-thread yield from being mistaken for actor suspension.</p>
     */
    public void schedulerSafepoint() {
        schedulerSafepoints.incrementAndGet();
        nativeThreads.checkpoint();
        OresScheduler.checkpointCurrentTurn();
        actors.schedulerSafepoint();
    }

    public long schedulerSafepoints() { return schedulerSafepoints.get(); }

    /** A watchdog request is advisory until a continuation-safe boundary. */
    public boolean watchdogPreemptionRequested() {
        return OresScheduler.preemptionRequested()
                || actors.watchdogPreemptionRequested();
    }

    /** Count completed VM decisions to hand a source loop off cooperatively. */
    public void recordSourceLoopCooperate() { sourceLoopCooperates.incrementAndGet(); }

    public long sourceLoopCooperates() { return sourceLoopCooperates.get(); }

    /** Each logical task receives fresh counters, with the context's immutable policy. */
    public SourceCooperationQuantum newSourceCooperationQuantum() {
        return new SourceCooperationQuantum(System::nanoTime,
                sourceQuantumBackedges, sourceQuantumNanos);
    }

    /**
     * Host-managed cross-file link registry. Guest imports may only observe
     * units that the host has explicitly loaded into this context; import
     * syntax never grants filesystem access.
     */
    public SharedCodeImageStore.CodeImage registerSharedCodeImage(
            String codeUnitId, Ast.Program immutableProgram) {
        return sharedCodeImages.publish(codeUnitId, immutableProgram);
    }

    /**
     * The program that runs when {@code source} is evaluated. A unit can be
     * evaluated again with the same text, and then its first program runs.
     * The engine's own cache does that too, but only until the host's source
     * object is garbage collected.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public com.oracle.truffle.api.RootCallTarget firstProgram(String codeUnitId,
            com.oracle.truffle.api.source.Source source, com.oracle.truffle.api.RootCallTarget program) {
        if (!source.isCached()) return program;
        EvaluatedUnit first = evaluatedUnits.putIfAbsent(codeUnitId, new EvaluatedUnit(source, program));
        // Not Source.equals: an equal source gets a new identity once the first is collected.
        return first != null && first.program != program && first.text().equals(source.getCharacters().toString())
                ? first.program : program;
    }

    private record EvaluatedUnit(com.oracle.truffle.api.source.Source source,
            com.oracle.truffle.api.RootCallTarget program) {
        String text() { return source.getCharacters().toString(); }
    }

    public SharedCodeImageStore.CodeImage sharedCodeImage(String codeUnitId) {
        return sharedCodeImages.get(codeUnitId);
    }

    public synchronized void registerLinkedCodeUnit(String codeUnitId, Object unit) {
        if (codeUnitId == null || codeUnitId.isBlank()) {
            throw new IllegalArgumentException("linked code unit id cannot be blank");
        }
        Object previous = linkedCodeUnits.putIfAbsent(codeUnitId, unit);
        if (previous != null && previous != unit) {
            throw new IllegalStateException("code unit already linked in this context: " + codeUnitId);
        }
    }

    /** Takes no lock, because an actor's mailbox asks for the version that made a message. */
    public Object linkedCodeUnit(String codeUnitId) {
        return linkedCodeUnits.get(codeUnitId);
    }

    /**
     * Host/supervisor seam for in-place source actor upgrade: the linked
     * code unit's actor executor, bound to this context's ActorRuntime. Pass
     * it to {@code ActorUpgrade.source_checkpoint} to move an actor spawned
     * from another unit of this context onto this unit's code.
     */
    public synchronized ActorRuntime.ActorCodeExecutor sourceActorExecutor(String codeUnitId) {
        Object unit = linkedCodeUnits.get(codeUnitId);
        if (unit == null) {
            throw new IllegalArgumentException("code unit is not linked in this context: " + codeUnitId);
        }
        if (!(unit instanceof ActorRuntime.ActorCodeExecutor executor)) {
            throw new IllegalStateException("linked code unit has no source actor executor: " + codeUnitId);
        }
        return executor;
    }

    public synchronized boolean hasLinkedCodeUnit(String codeUnitId) {
        return linkedCodeUnits.containsKey(codeUnitId);
    }

    /**
     * Registers the host compiler's exact filesystem resolution for one import.
     * Guest code can only consume these aliases; it does not gain filesystem
     * access by knowing the resolved target.
     */
    public synchronized void registerLinkedImportResolution(
            String importerCodeUnitId,
            String importPath,
            String targetCodeUnitId) {
        if (importerCodeUnitId == null || importerCodeUnitId.isBlank()) {
            throw new IllegalArgumentException("importer code unit id cannot be blank");
        }
        if (importPath == null || importPath.isBlank()) {
            throw new IllegalArgumentException("linked import path cannot be blank");
        }
        if (targetCodeUnitId == null || targetCodeUnitId.isBlank()) {
            throw new IllegalArgumentException("target code unit id cannot be blank");
        }

        Map<String, String> imports = linkedImportResolutions.computeIfAbsent(
                normalizeCodeUnitId(importerCodeUnitId),
                ignored -> new HashMap<>());
        String target = normalizeCodeUnitId(targetCodeUnitId);
        String previous = imports.putIfAbsent(importPath, target);
        if (previous != null && !previous.equals(target)) {
            throw new IllegalStateException(
                    "conflicting import resolution for '" + importPath + "' in '" + importerCodeUnitId + "'");
        }
    }

    public synchronized String resolvedLinkedImport(String importerCodeUnitId, String importPath) {
        Map<String, String> imports = linkedImportResolutions.get(normalizeCodeUnitId(importerCodeUnitId));
        return imports == null ? null : imports.get(importPath);
    }

    private static String normalizeCodeUnitId(String id) {
        return java.nio.file.Path.of(id).normalize().toString().replace('\\', '/');
    }

    /**
     * Run the VM root task only through the prestarted CONTROL scheduler.
     * Completion of an async main Future is awaited through the same resumable
     * scheduler ABI, so the CONTROL carrier itself is never parked waiting for
     * the terminal Future.
     */
    public Object runRootMain(Callable<?> main) {
        return runRootMain(null, main);
    }

    public Object runRootMain(Node location, Callable<?> main) {
        if (vm.isRootSchedulerCurrent()) {
            try {
                return main.call();
            } catch (Exception failure) {
                throw new IllegalStateException("root main failed", failure);
            }
        }

        // Result publication can precede the outer TruffleContext.leave().
        // The host entry must not report a successful root return until its
        // physical carrier has retired. Never infer retirement from isDone().
        var physicallyRetired = new java.util.concurrent.CountDownLatch(1);
        OresFuture<Object> task = vm.rootScheduler().start(new OresScheduler.Task<>() {
            private int pc;

            @Override
            public OresScheduler.Step<Object> resume(OresScheduler.Resume resume)
                    throws Exception {
                if (pc == 0) {
                    if (!resume.initial()) {
                        throw new IllegalStateException(
                                "root main task must begin with an initial resume");
                    }
                    Object result = main.call();
                    if (result instanceof OresFuture<?> future) {
                        pc = 1;
                        return OresScheduler.await(future);
                    }
                    if (result instanceof CompletionStage<?> stage) {
                        pc = 1;
                        return OresScheduler.await(OresFuture.from(stage));
                    }
                    return OresScheduler.done(result);
                }

                if (pc == 1) {
                    if (resume.failure() != null) {
                        Throwable failure = OresFuture.unwrap(resume.failure());
                        if (failure instanceof ProcessExitSignal exit) {
                            return OresScheduler.done(exit.exitStatus());
                        }
                        if (failure instanceof Exception checked) throw checked;
                        if (failure instanceof Error error) throw error;
                        throw new RuntimeException(failure);
                    }
                    @SuppressWarnings("unchecked")
                    Object value = resume.value();
                    pc = 2;
                    return OresScheduler.done(value);
                }

                throw new IllegalStateException(
                        "root main scheduler task resumed after terminal state");
            }
        }, physicallyRetired::countDown);
        if (!stopping) {
            // A host may run main again in this context after one that failed.
            mainFailure = null;
            endDeadline = 0;
        }
        rootTask = task;
        if (stopping) vm.rootScheduler().cancelProgramTasks();
        try {
            if (isolatedRootTurns != null) {
                while (!task.isDone()) {
                Runnable turn = isolatedRootTurns.poll();
                if (turn == null) {
                    // Waiting is outside guest execution. Re-entering on this
                    // same caller preserves both sandbox admission and JNI scope.
                    turn = env.getContext().leaveAndEnter(null, () -> {
                        try {
                            return isolatedRootTurns.poll(100, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new java.util.concurrent.CancellationException(
                                    "isolated root execution interrupted");
                        }
                    });
                }
                    if (turn != null) turn.run();
                }
            } else if (location != null && !task.isDone()) {
                // The host entry thread, not a CONTROL carrier, is waiting.
                // Register an interruptible Truffle blocked region so a
                // context interrupt/cancel can deliver its thread-local action.
                var settled = new java.util.concurrent.CountDownLatch(1);
                var registration = task.whenCompleteRuntimeCancellable(
                        (value, failure) -> settled.countDown());
                try {
                    com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                            location, latch -> {
                                while (!latch.await(20, TimeUnit.MILLISECONDS)) {
                                    Throwable failed = mainFailure;
                                    if (failed != null && System.nanoTime() - endDeadline >= 0)
                                        throw new java.util.concurrent.CompletionException(failed);
                                }
                            }, settled);
                } finally {
                    registration.detach();
                }
            }
            Object result = task.join();
            // Detached `do task` work finishes before shutdown (failures stay isolated).
            for (OresFuture<?> detached : java.util.List.copyOf(detachedTasks)) {
                try { detached.join(); } catch (RuntimeException ignored) { }
            }
            if (physicallyRetired.getCount() != 0) {
                if (location != null) {
                    com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                            location, latch -> {
                                if (!latch.await(5, TimeUnit.SECONDS))
                                    throw new IllegalStateException(
                                            "root main physical retirement incomplete");
                            }, physicallyRetired);
                } else {
                    try {
                        if (!physicallyRetired.await(5, TimeUnit.SECONDS))
                            throw new IllegalStateException(
                                    "root main physical retirement incomplete");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.util.concurrent.CancellationException(
                                "root main physical retirement interrupted");
                    }
                }
            }
            return result;
        } catch (RuntimeException | Error failure) {
            if (endDeadline == 0) endDeadline = System.nanoTime() + ProgramStop.LIMIT_NANOS;
            if (mainFailure == null) awaitRootCleanup(location);
            throw failure;
        } finally {
            rootTask = null;
            // On interrupted guest entry, revoke the root task rather than
            // leave an observer parked on an abandoned scheduler continuation.
            if (!task.isDone()) task.cancel(true);
            else awaitNativeThreads(location);
        }
    }

    private volatile OresFuture<Object> rootTask;
    /** What main failed with. Its tasks may still clean up. */
    private volatile Throwable mainFailure;
    /** Set once main has failed or has to stop: all cleanup of the program is over by then. */
    private volatile long endDeadline;
    /** The process was told to stop, so a main that only starts now is cancelled too. */
    private volatile boolean stopping;

    /** From any thread: main is cancelled where it waits and cleans up. */
    void stopProgram() {
        stopping = true;
        if (endDeadline == 0) endDeadline = System.nanoTime() + ProgramStop.LIMIT_NANOS;
        if (rootTask != null) vm.rootScheduler().cancelProgramTasks();
        nativeThreads.stopWaiting();
    }

    /** What the program has printed so far is written, as far as its reader takes it. */
    void writeOutput() {
        for (AsyncStdioLogs stream : java.util.List.of(asyncStdio, asyncStderr)) {
            try {
                stream.flushAsync().get(1, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | RuntimeException unwritten) {
                // Closing the context tries again and reports it.
            }
        }
    }

    /** The code of main has ended with this failure. The tasks that it left are cancelled now. */
    public void mainFailed(Throwable failure) {
        if (endDeadline == 0) endDeadline = System.nanoTime() + ProgramStop.LIMIT_NANOS;
        mainFailure = failure;
    }

    /** A cancelled main counts as done while it and its tasks still clean up. */
    private void awaitRootCleanup(Node location) {
        if (location == null) return;
        com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                location, scheduler -> scheduler.awaitNoTasks(endDeadline), vm.rootScheduler());
    }

    /** After a main that failed or was stopped: the actors clean up and tear down. */
    public void endFailedProgram(Node location) {
        long deadline = endDeadline != 0 ? endDeadline : System.nanoTime() + ProgramStop.LIMIT_NANOS;
        int[] dropped = new int[1];
        com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                location, runtime -> dropped[0] = runtime.endFailedProgram(deadline), actors);
        if (dropped[0] > 0) {
            reportActorFailure(dropped[0] + (dropped[0] == 1 ? " message was" : " messages were")
                    + " not handled, because " + (stopping ? "the program was stopped" : "main failed"));
        }
    }

    /** A program that ends by itself, also with an error, waits for its threads. */
    private void awaitNativeThreads(Node location) {
        if (location != null) {
            com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                    location, NativeThreads::awaitIdle, nativeThreads);
            return;
        }
        try {
            nativeThreads.awaitIdle();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Linked CLI only: drain finite accepted actor mail while Truffle can
     * still dispatch guest turns, then let already-cancelled async turns leave
     * the context. General Context.close remains cancelling. */
    public boolean drainLinkedExit(Node location) {
        com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                location, ignored -> {
                    // Actors keep working after main returns: one may still wait, and then
                    // send to another. Mailboxes close when no work is left.
                    actors.awaitProgramQuiet(null);
                    actors.stopNewestFirst();
                    actors.drainLinkedExit();
                }, this);
        com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(
                location, AsyncRuntime::awaitCancelledTurns, asyncRuntime);
        return actors.workerFailed();
    }

    /** One line on stderr. Output that is closed or full drops it: a report must not fail an actor. */
    public void reportActorFailure(String line) {
        try {
            asyncStderr.logAsync(line + "\n");
        } catch (RuntimeException unavailable) {
            // Nothing is left that could take the report.
        }
    }

    private void executeRootTurn(Runnable turn) {
        executeGuestTurn(turn, isolatePolicy.adversarial());
    }

    private void executeActorTurn(Runnable turn) {
        executeGuestTurn(turn, isolatePolicy.adversarial());
    }

    private void executeAsyncTurn(Runnable turn) {
        // The current interpreter executes an async callable as one virtual-
        // thread task. Holding the adversarial actor serialization lock across
        // an await could deadlock a nested async task, so strict/adversarial
        // profiles fail closed until compiler continuation lowering can release
        // the guest turn at each await suspension point.
        if (isolatePolicy.adversarial()) {
            throw new SecurityException(
                    "async callable execution in adversarial contexts requires continuation lowering");
        }
        executeGuestTurn(turn, false);
    }

    private void executeGuestTurn(Runnable turn, boolean serialize) {
        if (serialize) adversarialActorTurnLock.lock();
        TruffleContext truffleContext = env.getContext();
        Object previous = null;
        boolean entered = false;
        try {
            previous = truffleContext.enter(null);
            entered = true;
            turn.run();
        } finally {
            if (entered) truffleContext.leave(null, previous);
            if (serialize) adversarialActorTurnLock.unlock();
        }
    }


    public Map<String, Object> processDescriptor() {
        Map<String, Object> descriptor = new java.util.HashMap<>(Map.of(
                "context_id", contextId.toString(),
                "runtime", "graalvm-truffle",
                "language", "oreslang",
                "execution_mode", executionProfile.mode().name(),
                "platform", executionProfile.platform().name(),
                "actor_carrier_backend", actors.carrierBackend().name().toLowerCase(java.util.Locale.ROOT),
                "root_scheduler", vm.rootScheduler().name(),
                "scheduler_started", vm.started(),
                "control_carriers_started", vm.controlCarrierCount(),
                "scheduler_safepoints", schedulerSafepoints.get()));
        descriptor.put("source_loop_cooperates", sourceLoopCooperates.get());
        return Map.copyOf(descriptor);
    }

    /**
     * Two-phase physical context retirement. Separate sealing/revocation from
     * the physical joins, so an actor holding a socket loan cannot make the
     * context wait for a worker before any cancellation has been requested.
     *
     * Each phase is independently attempted on failure; neither actor nor
     * native ownership may be reclaimed without BOTH joins succeeding.
     * Package access permits exercising this exact production sequence in
     * deterministic unit tests without constructing a Truffle environment.
     */
    static void joinActorsAndNativeIo(ActorRuntime actors, AsyncNativeIo nativeIo) {
        java.util.Objects.requireNonNull(actors);
        java.util.Objects.requireNonNull(nativeIo);
        Throwable failure = null;
        try {
            actors.sealShutdownAdmission();
        } catch (RuntimeException | Error sealFailure) {
            failure = CleanupFailurePrecedence.merge(failure, sealFailure);
        }
        try {
            nativeIo.requestShutdown();
        } catch (RuntimeException | Error revokeFailure) {
            failure = CleanupFailurePrecedence.merge(failure, revokeFailure);
        }
        try {
            actors.close();
        } catch (RuntimeException | Error actorFailure) {
            failure = CleanupFailurePrecedence.merge(failure, actorFailure);
        }
        try {
            nativeIo.close();
        } catch (RuntimeException | Error ioFailure) {
            failure = CleanupFailurePrecedence.merge(failure, ioFailure);
        }
        if (failure instanceof Error fatal) throw fatal;
        if (failure != null) {
            throw new IllegalStateException(
                    "Oreslang actor and native I/O retirement incomplete", failure);
        }
    }

    // Only fixed host-owned labels cross the isolate error boundary: never
    // expose an arbitrary cause message, guest string, or host path.
    static String auxiliaryShutdownStages(int mask) {
        if (mask <= 0 || (mask & ~15) != 0) {
            throw new IllegalArgumentException("invalid auxiliary shutdown stage mask");
        }
        StringBuilder stages = new StringBuilder();
        if ((mask & 1) != 0) stages.append("http,");
        if ((mask & 2) != 0) stages.append("async,");
        if ((mask & 4) != 0) stages.append("stdio,");
        if ((mask & 8) != 0) stages.append("vm,");
        stages.setLength(stages.length() - 1);
        return stages.toString();
    }

    @Override
    public void close() {
        // Revoke new WAL shard-grant admission before actors/physical I/O
        // begin their shutdown joins. Keep issued grants through quiescence.
        dbWalGrants.seal();
        // Hold the entire actor, scheduler, Truffle code image and GC graph
        // strongly reachable until BOTH physical joins succeed.
        QUARANTINED_CONTEXTS.add(this);
        // Do not seal stdout yet: actor stop hooks and physical native-I/O
        // retirement can still emit final telemetry. The bounded record queue
        // remains live until all producer shutdown phases have completed.
        guestTimers.close();
        if (!nativeThreads.close(TimeUnit.SECONDS.toNanos(5))) {
            output.flush();
            throw new IllegalStateException("native thread retirement incomplete; context quarantined");
        }
        // Revoke workflow admission and drain callbacks before JNI teardown.
        // On timeout, retain the context rather than freeing live host state.
        try {
            childProcesses.close();
        } catch (RuntimeException incomplete) {
            output.flush();
            throw new IllegalStateException(
                    "child OS process retirement incomplete; context quarantined",
                    incomplete);
        }
        try {
            workflowHostServices.close();
        } catch (RuntimeException incomplete) {
            output.flush();
            throw new IllegalStateException(
                    "workflow host service retirement incomplete; context quarantined",
                    incomplete);
        }
        try {
            joinActorsAndNativeIo(actors, nativeIo);
            vm.confirmOwnedActorRetirement(actors);
        } catch (RuntimeException | Error incomplete) {
            // Physical retirement is incomplete: reject new output without
            // waiting for (or re-entering) the potentially blocked sink.
            // Quarantine retains the context, native I/O, actors, and worker.
            Throwable finalFailure = incomplete;
            finalFailure = sealBufferedOutput(finalFailure, asyncStdio, asyncStderr);
            // A blocked async writer owns PrintWriter's monitor; do not re-enter
            // that lock on an already-failed physical retirement path.
            if (finalFailure instanceof Error fatal) throw fatal;
            throw new IllegalStateException(
                    "Oreslang context cleanup incomplete; physical state quarantined",
                    finalFailure);
        }
        Throwable failure = null;
        int failedAuxiliaryStages = 0;
        try {
            http.close();
        } catch (RuntimeException | Error httpFailure) {
            failedAuxiliaryStages |= 1;
            failure = CleanupFailurePrecedence.merge(failure, httpFailure);
        }
        try {
            asyncRuntime.close();
        } catch (RuntimeException | Error asyncFailure) {
            failedAuxiliaryStages |= 2;
            failure = CleanupFailurePrecedence.merge(failure, asyncFailure);
        }
        // Both actor/native-I/O joins completed, and all auxiliary producers
        // were asked to stop. Only now close stdout admission and drain the
        // accepted records. The seal and timed join never acquire writer locks.
        // On a stalled sink, preserve the context quarantine.
        //
        // Sealing is a cleanup action too: if it fails, retain that failure,
        // continue with the bounded drain and VM close, and preserve any
        // already-observed fatal failure as the primary throwable.
        Throwable outputFailure = sealBufferedOutput(null, asyncStdio, asyncStderr);
        outputFailure = closeBufferedOutput(outputFailure, asyncStdio, asyncStderr);
        if (outputFailure != null) {
            failedAuxiliaryStages |= 4;
            failure = CleanupFailurePrecedence.merge(failure, outputFailure);
        }
        try {
            vm.close();
        } catch (RuntimeException | Error vmFailure) {
            failedAuxiliaryStages |= 8;
            failure = CleanupFailurePrecedence.merge(failure, vmFailure);
        }
        if (failure instanceof Error fatal) throw fatal;
        if (failure != null) {
            // Never attempt synchronous reflush after a failed bounded drain.
            throw new IllegalStateException(
                    "Oreslang context auxiliary shutdown incomplete; context quarantined; failed_stages="
                            + auxiliaryShutdownStages(failedAuxiliaryStages),
                    failure);
        }

        synchronized (this) {
            linkedCodeUnits.clear();
            linkedImportResolutions.clear();
            sharedCodeImages.close();
            evaluatedUnits.clear();
        }
        actorPubSub.close();
        garbageCollector.close();
        // The final PrintWriter flush was performed on the bounded daemon
        // drain, including when no async record was ever admitted. Never
        // reenter the host sink monitor on the closing actor/carrier thread.
        // Cold-only, explicit operator diagnostic receipt; no synchronous
        // exporter, no guest hot-path I/O, and never enabled by default.
        if (autoTraceReceipt) {
            java.io.PrintWriter diagnostics = new java.io.PrintWriter(
                    new OutputStreamWriter(IsolateHostStream.of(env.err()), StandardCharsets.UTF_8), true);
            autoTrace.dumpNumericReceipt(diagnostics);
        }
        QUARANTINED_CONTEXTS.remove(this);
    }
}
