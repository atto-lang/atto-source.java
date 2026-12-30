package dev.oreslang.nodes;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.RootNode;
import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.stdlib.CoreLibrarySources;
import dev.oreslang.ast.CallableSelector;
import dev.oreslang.ast.CheckedDispatchPlansV1;
import dev.oreslang.compiler.AotDispatchPlannerV1;
import dev.oreslang.types.ReadonlyShapeProjectionV1;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.OresContext;
import dev.oreslang.runtime.SourceTextTail;
import dev.oreslang.runtime.SourceStdin;
import dev.oreslang.runtime.OresVector;
import dev.oreslang.runtime.ProcessExitSignal;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.NativeIo;
import dev.oreslang.runtime.NativeHttp;
import dev.oreslang.runtime.HttpResponseDraft;
import dev.oreslang.runtime.OutboundHttpRequest;
import dev.oreslang.runtime.OresMutex;
import dev.oreslang.runtime.NominalEnumValue;
import dev.oreslang.runtime.AtomicI64Cell;
import dev.oreslang.runtime.ShardedCounter;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.AsyncRuntime;
import dev.oreslang.runtime.OresFuture;
import dev.oreslang.runtime.ChannelRuntime;
import dev.oreslang.runtime.BoundedQueueRuntime;
import dev.oreslang.runtime.CountedTaskSelection;
import dev.oreslang.runtime.OresKeyedMap;
import dev.oreslang.runtime.Awaitable;
import dev.oreslang.runtime.OresScheduler;
import dev.oreslang.runtime.TaskScope;
import dev.oreslang.runtime.TaskHandle;
import dev.oreslang.runtime.SourceTaskHandles;
import dev.oreslang.runtime.SourceCooperationQuantum;
import dev.oreslang.runtime.SourceActorPubSub;
import dev.oreslang.runtime.OresFutures;
import dev.oreslang.runtime.SharedCodeImageStore;
import dev.oreslang.runtime.GeneratorRuntime;
import dev.oreslang.runtime.Utf8StringAbi;
import dev.oreslang.types.NumericValueEquality;
import dev.oreslang.types.NominalEnumRegistry;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Executable Truffle root. Parsing and static checks happen before this node is created. */
public final class OresEvalRootNode extends RootNode {
    public static final String LINK_ONLY_COMMAND = "__ores_internal_link_only__";
    public static final String INIT_ONLY_COMMAND = "__ores_internal_init_only__";
    public static final String MAIN_ONLY_COMMAND = "__ores_internal_main_only__";
    public static final String LINKED_EXIT_COMMAND = "__atto_internal_linked_exit__";
    public static final String INVOKE_ROOT_PUBLIC_COMMAND = "__atto_internal_invoke_root_public__";
    public static final String INVOKE_PUBLIC_COMMAND = "__ores_internal_invoke_public__";
    public static final String REGISTER_IMPORT_COMMAND = "__ores_internal_register_import__";

    // Visited set for class-hierarchy walks (cycle detection). Identity-based:
    // Ast.ClassDecl is a record, so a hash set would hash the whole class AST
    // on every field or method lookup.
    private static java.util.Set<Ast.ClassDecl> classVisitSet() {
        return java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    }

    private final Ast.Program program;
    private final String codeUnitId;
    /** Exact source-selected numeric policy; never chosen by a guest argument. */
    private final boolean checkedI64Arithmetic;
    /** Ownership epoch captured when this executable root is created. */
    private final long taskAdmissionEpoch;
    private final dev.oreslang.types.TypeChecker.BufferedStdioParkingProof bufferedStdioProof;
    private volatile Evaluator evaluator;
    private final dev.oreslang.compiler.AttoCoverageV1 coverage;

    public OresEvalRootNode(OresLanguage language, Ast.Program program) {
        this(language, program, "<anonymous>");
    }

    public OresEvalRootNode(OresLanguage language, Ast.Program program, String codeUnitId) {
        this(language, program, codeUnitId, false);
    }

    public OresEvalRootNode(OresLanguage language, Ast.Program program, String codeUnitId,
                            boolean checkedI64Arithmetic) {
        this(language, program, codeUnitId, checkedI64Arithmetic, null);
    }

    public OresEvalRootNode(OresLanguage language, Ast.Program program, String codeUnitId,
                            boolean checkedI64Arithmetic,
                            dev.oreslang.types.TypeChecker.BufferedStdioParkingProof bufferedStdioProof) {
        super(language);
        if (bufferedStdioProof != null && (!bufferedStdioProof.closedExecutable()
                || bufferedStdioProof.program() != program)) {
            throw new SecurityException("closed buffered stdio proof/program mismatch");
        }
        this.bufferedStdioProof = bufferedStdioProof;
        this.program = Objects.requireNonNull(program, "checked Oreslang program");
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.SingletonDecl) {
                    throw new IllegalArgumentException(
                            "ORES-SINGLETON-UNSUPPORTED: check-only singleton AST "
                                    + "cannot be installed into an executable guest root");
                }
            }
        }
        this.codeUnitId = codeUnitId;
        this.checkedI64Arithmetic = checkedI64Arithmetic;
        this.coverage = dev.oreslang.compiler.AttoCoverageV1.attachTo(program);
        this.taskAdmissionEpoch =
                Ast.CheckedTaskCaptures.requireProgramEpoch(program);
    }

    /**
     * Upgrade identities of every actor in a checked unit, computed by the code
     * a live upgrade uses. Declarations are indexed; nothing is linked or run.
     */
    public static Map<String, ActorRuntime.SourceUpgradeIdentity> actorUpgradeIdentities(
            Ast.Program program, String codeUnitId, boolean checkedI64Arithmetic) {
        Evaluator declarations = new Evaluator(program, null, codeUnitId,
                Ast.CheckedTaskCaptures.requireProgramEpoch(program), checkedI64Arithmetic, null, null);
        Map<String, ActorRuntime.SourceUpgradeIdentity> identities = new LinkedHashMap<>();
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.ClassDecl klass && klass.actorKind() != Ast.ActorKind.NONE) {
                    identities.put(klass.name(), declarations.upgradeIdentity(klass.name()));
                }
            }
        }
        return identities;
    }

    @Override public String getName() { return "ores-eval"; }
    @Override public boolean isInternal() { return true; }

    @Override
    public Object execute(VirtualFrame frame) {
        try {
            return executeBoundary(OresContext.get(this), frame.getArguments());
        } catch (RuntimeException failure) {
            // The root scheduler reports a failed Future through one
            // CompletionException. Source-call diagnostics add stackless
            // SourceBoundaryTrace markers. Neither is a host fault by itself.
            // Do not traverse arbitrary cause chains or discard cleanup errors.
            SequenceIndexDenial denial = classifiedSequenceDenial(failure);
            if (denial == null) throw failure;
            throw sequenceIndexGuestFailure(denial);
        }
    }

    // Throwable.addSuppressed is blocklisted for runtime compilation, so the
    // trace copy must stay out of the partially evaluated root.
    @TruffleBoundary
    private static SequenceIndexGuestException sequenceIndexGuestFailure(
            SequenceIndexDenial denial) {
        var guest = new SequenceIndexGuestException(denial.getMessage());
        for (Throwable trace : denial.getSuppressed()) guest.addSuppressed(trace);
        return guest;
    }

    private static SequenceIndexDenial classifiedSequenceDenial(RuntimeException failure) {
        Throwable candidate = failure;
        if (failure.getClass() == java.util.concurrent.CompletionException.class) {
            if (failure.getSuppressed().length != 0) return null;
            candidate = failure.getCause();
        }
        if (!(candidate instanceof SequenceIndexDenial denial) || denial.getCause() != null) {
            return null;
        }
        for (Throwable trace : denial.getSuppressed()) {
            if (!(trace instanceof dev.oreslang.runtime.SourceBoundaryTrace)) return null;
        }
        return denial;
    }

    /** Ordinary internal range denial; existing evaluator catch/trap policy is preserved. */
    private static final class SequenceIndexDenial extends IllegalArgumentException {
        private SequenceIndexDenial(String message) { super(message); }
    }

    /** Guest-facing classification only; not a new typed Error or arithmetic trap. */
    private static final class SequenceIndexGuestException
            extends com.oracle.truffle.api.exception.AbstractTruffleException {
        private SequenceIndexGuestException(String message) { super(message); }
    }

    @TruffleBoundary
    private Object executeBoundary(OresContext context, Object[] arguments) {
        CapabilityChecker.check(program, context.isolatePolicy(), context.permissionCheckMode());
        if (arguments.length == 3
                && REGISTER_IMPORT_COMMAND.equals(arguments[0])
                && arguments[1] instanceof String importPath
                && arguments[2] instanceof String targetCodeUnitId) {
            context.registerLinkedImportResolution(codeUnitId, importPath, targetCodeUnitId);
            return null;
        }

        if (isControl(arguments, LINKED_EXIT_COMMAND)) {
            context.drainLinkedExit(this);
            return null;
        }
        Evaluator current = evaluator(context);
        if (isControl(arguments, LINK_ONLY_COMMAND)) {
            current.link();
            return null;
        }
        if (isControl(arguments, INIT_ONLY_COMMAND)) {
            current.link();
            return current.initialize();
        }
        if (isControl(arguments, MAIN_ONLY_COMMAND)) {
            current.link();
            return context.runRootMain(this, () -> {
                try { return current.executeMain(new Object[0], true); }
                catch (ProcessExitSignal exit) { return exit.exitStatus(); }
            });
        }
        if (arguments.length >= 2
                && INVOKE_ROOT_PUBLIC_COMMAND.equals(arguments[0])
                && arguments[1] instanceof String functionName) {
            current.link();
            return context.runRootMain(this, () -> current.invokePublic(functionName,
                    java.util.Arrays.copyOfRange(arguments, 2, arguments.length)));
        }
        if (arguments.length >= 2
                && INVOKE_PUBLIC_COMMAND.equals(arguments[0])
                && arguments[1] instanceof String functionName) {
            current.link();
            return current.invokePublic(functionName, java.util.Arrays.copyOfRange(arguments, 2, arguments.length));
        }

        // Backward-compatible single-source execution. Multi-file hosts use
        // link/init/main commands to install a full import graph before init.
        current.link();
        current.initialize();
        return context.runRootMain(this, () -> current.executeMain(arguments, false));
    }

    private Evaluator evaluator(OresContext context) {
        Evaluator current = evaluator;
        if (current != null) return current;
        synchronized (this) {
            current = evaluator;
            if (current == null) {
                evaluator = current =
                        new Evaluator(
                                program,
                                context,
                                codeUnitId,
                                taskAdmissionEpoch,
                                checkedI64Arithmetic,
                                bufferedStdioProof,
                                coverage);
            }
            return current;
        }
    }

    private static boolean isControl(Object[] arguments, String command) {
        return arguments.length == 1 && command.equals(arguments[0]);
    }

    /**
     * VM-owned sequence storage remembers the source collection constructor.
     * Array/List/Vector currently share an ArrayList representation, but the
     * native .atto method dispatcher must not silently turn Vector or List
     * calls into the Array implementation. This tag carries no guest authority.
     */
    private static final class NativeAttoSequence extends ArrayList<Object> {
        private final String kind;
        // Positive values are active read-loan counts; -1 is an active writer.
        // This is nonparking metadata admission, not a host-language lock.
        private final AtomicInteger accessState = new AtomicInteger();

        private NativeAttoSequence(String kind) {
            if (!Set.of("Array", "Vector", "List").contains(kind)) {
                throw new IllegalArgumentException("unsupported Atto sequence kind " + kind);
            }
            this.kind = kind;
        }

        private String kind() { return kind; }

        /** copy!: a new array. The checker proves the elements Copy; mutable ones still fail closed. */
        private NativeAttoSequence copyOfScalars() {
            acquireRead();
            try {
                NativeAttoSequence result = new NativeAttoSequence(kind);
                for (Object item : this) {
                    if (item instanceof OresObject || item instanceof NativeAttoSequence
                            || item instanceof OresKeyedMap<?, ?>) {
                        throw new IllegalStateException("rt copy cannot alias mutable array elements");
                    }
                    result.add(item);
                }
                return result;
            } finally {
                releaseRead();
            }
        }

        private void acquireRead() {
            for (;;) {
                int state = accessState.get();
                if (state < 0 || state == Integer.MAX_VALUE) {
                    throw new IllegalStateException(
                            "collection cannot acquire read loan while mutating or exhausted");
                }
                if (accessState.compareAndSet(state, state + 1)) return;
            }
        }

        private void releaseRead() {
            for (;;) {
                int state = accessState.get();
                if (state <= 0) throw new IllegalStateException("unbalanced collection read loan");
                if (accessState.compareAndSet(state, state - 1)) return;
            }
        }

        private void acquireWrite() {
            if (!accessState.compareAndSet(0, -1)) {
                throw new IllegalStateException(
                        "collection mutation during map/filter/reduce read loan is forbidden");
            }
        }

        private void releaseWrite() {
            if (!accessState.compareAndSet(-1, 0)) {
                throw new IllegalStateException("unbalanced collection write loan");
            }
        }

        // No comparator callbacks or backing-array replacement. Validate the
        // complete bounded domain under a single nonparking writer admission.
        private void sortSignedI64(boolean descending) {
            acquireWrite();
            try {
                if (!kind.equals("Array") || super.size() > 16) {
                    throw new IllegalArgumentException("bounded sort requires Array<int> of at most 16 elements");
                }
                int n = super.size();
                for (int i = 0; i < n; i++) {
                    Object value = super.get(i);
                    if (!(value instanceof Long || value instanceof Integer
                            || value instanceof Short || value instanceof Byte)) {
                        throw new IllegalArgumentException("bounded sort requires signed integer elements");
                    }
                }
                for (int pass = 1; pass < n; pass++) {
                    for (int j = 0; j < n - pass; j++) {
                        Object left = super.get(j), right = super.get(j + 1);
                        long a = ((Number) left).longValue(), b = ((Number) right).longValue();
                        if (descending ? a < b : a > b) {
                            super.set(j, right);
                            super.set(j + 1, left);
                        }
                    }
                }
            } finally {
                releaseWrite();
            }
        }

        @Override public boolean add(Object item) {
            acquireWrite();
            try { return super.add(item); }
            finally { releaseWrite(); }
        }

        @Override public void add(int index, Object item) {
            acquireWrite();
            try { super.add(index, item); }
            finally { releaseWrite(); }
        }

        @Override public Object set(int index, Object item) {
            acquireWrite();
            try { return super.set(index, item); }
            finally { releaseWrite(); }
        }

        @Override public Object remove(int index) {
            acquireWrite();
            try { return super.remove(index); }
            finally { releaseWrite(); }
        }

        @Override public boolean remove(Object item) {
            acquireWrite();
            try { return super.remove(item); }
            finally { releaseWrite(); }
        }

        @Override public void clear() {
            acquireWrite();
            try { super.clear(); }
            finally { releaseWrite(); }
        }
    }

    private static final class FrozenAttoSequence
            extends java.util.AbstractList<Object> implements java.util.RandomAccess {
        private final String kind;
        private final List<Object> elements;

        private FrozenAttoSequence(String kind, List<Object> elements) {
            this.kind = kind;
            this.elements = List.copyOf(elements);
        }

        @Override public Object get(int index) { return elements.get(index); }
        @Override public int size() { return elements.size(); }
    }

    private static final class Evaluator
            implements ActorRuntime.ActorCodeExecutor {
        private final Ast.Program program;
        private final OresContext context;
        private final String codeUnitId;
        private final long taskAdmissionEpoch;
        private final boolean checkedI64Arithmetic;
        private final dev.oreslang.types.TypeChecker.BufferedStdioParkingProof bufferedStdioProof;
        /** Coverage probes for this program, or null: one null check per statement when off. */
        private final dev.oreslang.compiler.AttoCoverageV1 coverage;
        private final AtomicLong nextTaskLaunchId = new AtomicLong();
        // Actor carriers may enter the same evaluator concurrently. The
        // identity map only retains call nodes already owned by this program.
        private final Map<Ast.CallExpr, Integer> optionDepthCache =
                java.util.Collections.synchronizedMap(new IdentityHashMap<>());
        /** Immutable, AST-identity-indexed proof snapshot; no global lock in guest call hot paths. */
        private final Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> checkedDispatchPlans;

        private int checkedOptionDepth(Ast.CallExpr call) {
            synchronized (optionDepthCache) {
                return optionDepthCache.computeIfAbsent(
                        call, Ast.CheckedOptionDepth::require);
            }
        }

        private final NominalEnumRegistry.Registry nominalEnums;
        /** Exact immutable image published by link(); shared by all source actors. */
        private volatile SharedCodeImageStore.CodeImage linkedCodeImage;
        private final Map<String, LinkedHashMap<Integer, Ast.FunctionDecl>> functions = new HashMap<>();
        // Static AST analyses are pure functions of the immutable AST and this
        // evaluator's load-time declaration tables, yet they were recomputed on
        // every statement execution (about 20% of a Redis-style workload's CPU).
        // Memoize the top-level results per node IDENTITY (records hash
        // structurally, which would be slow and conflate equal subtrees).
        private record NodeId(Object node) {
            @Override public boolean equals(Object other) {
                return other instanceof NodeId that && that.node == node;
            }
            @Override public int hashCode() { return System.identityHashCode(node); }
        }
        private final java.util.concurrent.ConcurrentHashMap<NodeId, Boolean> inlineStatementCache =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.ConcurrentHashMap<NodeId, Boolean> expressionSuspensionCache =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.ConcurrentHashMap<NodeId, Boolean> callableSuspensionCache =
                new java.util.concurrent.ConcurrentHashMap<>();
        private final Map<String, String> unqualifiedFunctionOwners = new HashMap<>();
        private final IdentityHashMap<Ast.FunctionDecl, String> declarationModules =
                new IdentityHashMap<>();
        private final Map<String, Ast.ClassDecl> classes = new HashMap<>();
        private final Map<String, Ast.InterfaceDecl> interfaces = new HashMap<>();
        private final Map<String, Ast.TypeAliasDecl> typeAliases = new HashMap<>();
        private final Map<String, Ast.ModuleDecl> modules = new HashMap<>();
        private final IdentityHashMap<Ast.MethodDecl, Ast.ClassDecl> methodOwners = new IdentityHashMap<>();
        private final IdentityHashMap<Ast.ClassDecl, String> classModules = new IdentityHashMap<>();
        /**
         * Immutable effective method slots, constructed before the evaluator is
         * published to actor carriers. Dispatch performs one selector lookup
         * rather than scanning methods and recursively traversing parents.
         * ClassDecl identity (not structural record equality) is intentional.
         */
        private final IdentityHashMap<Ast.ClassDecl, Map<CallableSelector, Ast.MethodDecl>>
                callableSlots = new IdentityHashMap<>();

        private final Map<String, ImportedBinding> namedImports = new HashMap<>();
        private final Map<String, Ast.ImportDecl> hostFunctionImports = new HashMap<>();
        private final Map<String, Ast.ImportDecl> namespaceImports = new HashMap<>();
        private final Map<String, HostClassFacade> hostClasses = new HashMap<>();
        private final Map<String, Invokable> hostFunctions = new HashMap<>();
        private final Map<String, HostClassFacade> hostSymbols = new HashMap<>();
        private final Set<String> ambiguousFunctions = new LinkedHashSet<>();
        private final Set<String> ambiguousClasses = new LinkedHashSet<>();
        private final Set<String> ambiguousInterfaces = new LinkedHashSet<>();
        private final Set<String> ambiguousTypeAliases = new LinkedHashSet<>();
        // Root/non-actor executions retain process-root fairness state here.
        // Actor executions keep their cursor in ActorCell so shared immutable
        // code never implies shared mutable scheduler state.
        private final IdentityHashMap<Ast.SelectStmt, ChannelRuntime.StaticSiteCursor> rootStaticSelectCursors =
                new IdentityHashMap<>();
        private StartupPhase startupPhase = StartupPhase.CREATED;
        private final ThreadLocal<GeneratorRuntime.Emitter<Object>> activeGeneratorEmitter = new ThreadLocal<>();
        private final ThreadLocal<Boolean> activeGeneratorAsync = new ThreadLocal<>();
        /** Active guest catch/trap boundaries on this thread (two-phase recover search). */
        private final ThreadLocal<int[]> activeCatchers = ThreadLocal.withInitial(() -> new int[1]);
        private static final int TAIL_SAFEPOINT_INTERVAL = 64;
        // Per-carrier synchronous call chains. A routine remains logically active
        // after tail-transfer to a fnc, until that entire invocation returns.
        // Never retain this across unrelated actor turns or carrier reuse.
        private static final class RoutineFrameState {
            private final IdentityHashMap<Ast.FunctionDecl, Boolean> active =
                    new IdentityHashMap<>();
            private int nestedInvocations;

            private static RoutineFrameState inheriting(Set<Ast.FunctionDecl> ancestry) {
                RoutineFrameState state = new RoutineFrameState();
                for (Ast.FunctionDecl routine : ancestry) state.active.put(routine, Boolean.TRUE);
                // The owning turn, not a nested invoke, retires this state.
                state.nestedInvocations = 1;
                return state;
            }
        }
        private static final ThreadLocal<RoutineFrameState> ACTIVE_ROUTINES = new ThreadLocal<>();
        private static final Object UNINITIALIZED_FIELD = new Object();

        private enum InvocationKind {
            FUNCTION,
            FUNCTION_BODY,
            METHOD,
            STATIC_FUNCTION,
            STATIC_FUNCTION_BODY,
            INVOKABLE
        }

        private record Invocation(
                Evaluator owner,
                InvocationKind kind,
                Object receiver,
                Object target,
                List<Object> arguments) { }

        private record TailCall(Invocation invocation) { }

        private static final class TailCallSignal extends RuntimeException {
            private final Invocation invocation;
            private TailCallSignal(Invocation invocation) {
                super(null, null, false, false);
                this.invocation = invocation;
            }
        }


        private Evaluator(
                Ast.Program program,
                OresContext context,
                String codeUnitId,
                long taskAdmissionEpoch,
                boolean checkedI64Arithmetic,
                dev.oreslang.types.TypeChecker.BufferedStdioParkingProof bufferedStdioProof,
                dev.oreslang.compiler.AttoCoverageV1 coverage) {
            this.coverage = coverage;
            this.bufferedStdioProof = bufferedStdioProof;
            this.program = program;
            this.checkedI64Arithmetic = checkedI64Arithmetic;
            this.context = context;
            this.codeUnitId = normalizeUnitId(codeUnitId);
            this.taskAdmissionEpoch = taskAdmissionEpoch;
            this.nominalEnums = NominalEnumRegistry.forProgram(program);
            indexImports();
            indexDeclarations();
            indexCallableSlots();
            this.checkedDispatchPlans = verifyCheckedDispatchPlans();
        }

        /**
         * Bind checked targets to this exact code image once, before actor
         * publication. Foreign/imported declarations and mismatched slots
         * receive no fast-path authority, preserving virtual fallback.
         */
        private Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> verifyCheckedDispatchPlans() {
            Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> source =
                    CheckedDispatchPlansV1.forProgram(program);
            IdentityHashMap<Ast.CallExpr, CheckedDispatchPlansV1.Plan> verified =
                    new IdentityHashMap<>();
            for (Map.Entry<Ast.CallExpr, CheckedDispatchPlansV1.Plan> entry : source.entrySet()) {
                CheckedDispatchPlansV1.Plan plan = entry.getValue();
                boolean localTarget = switch (plan.kind()) {
                    case FREE_FUNCTION -> {
                        LinkedHashMap<Integer, Ast.FunctionDecl> overloads = functions.get(plan.name());
                        yield !ambiguousFunctions.contains(plan.name())
                                && overloads != null
                                && overloads.get(plan.arity()) == plan.function()
                                && declarationModules.containsKey(plan.function());
                    }
                    case STATIC_METHOD, INSTANCE_METHOD -> {
                        Map<CallableSelector, Ast.MethodDecl> slots =
                                callableSlots.get(plan.receiverClass());
                        CallableSelector selector = plan.kind() == AotDispatchPlannerV1.CallKind.STATIC_METHOD
                                ? CallableSelector.staticFunction(plan.name(), plan.arity())
                                : CallableSelector.instance(plan.name(), plan.arity());
                        yield slots != null
                                && slots.get(selector) == plan.method()
                                && methodOwners.containsKey(plan.method());
                    }
                    default -> false;
                };
                if (localTarget) verified.put(entry.getKey(), plan);
            }
            return java.util.Collections.unmodifiableMap(verified);
        }

        private void indexImports() {
            for (Ast.ImportDecl imported : program.imports()) {
                ImportRules.validate(imported);
                if (ImportRules.isJavaPath(imported.path())) {
                    indexHostImport(imported);
                    continue;
                }

                if (imported.wildcard()) {
                    namespaceImports.put(imported.namespace(), imported);
                } else {
                    for (String sourceName : imported.names()) {
                        String localName = ImportRules.localName(imported, sourceName);
                        ImportedBinding previous = namedImports.putIfAbsent(
                                localName,
                                new ImportedBinding(imported, sourceName));
                        if (previous != null) {
                            throw new IllegalArgumentException("duplicate import binding " + localName);
                        }
                    }
                }
            }
        }

        private void indexHostImport(Ast.ImportDecl imported) {
            String className = ImportRules.javaClassName(imported.path());
            HostClassFacade symbol = hostSymbols.computeIfAbsent(
                    className,
                    ignored -> new HostClassFacade(className, context.lookupHostSymbol(className), true));

            if (imported.kind() == Ast.ImportKind.CLASS) {
                String sourceName = imported.names().getFirst();
                putHostClass(ImportRules.localName(imported, sourceName), symbol);
                return;
            }

            if (imported.kind() == Ast.ImportKind.FUNCTION && imported.wildcard()) {
                putHostClass(imported.namespace(), new HostClassFacade(className, symbol.symbol(), false));
                return;
            }

            if (imported.kind() == Ast.ImportKind.FUNCTION) {
                InteropLibrary interop = InteropLibrary.getUncached(symbol.symbol());
                for (String sourceName : imported.names()) {
                    if (!interop.isMemberInvocable(symbol.symbol(), sourceName)) {
                        throw new IllegalArgumentException("Java host class '" + className
                                + "' does not export invocable static member '" + sourceName + "'");
                    }
                    String localName = ImportRules.localName(imported, sourceName);
                    if (hostFunctionImports.putIfAbsent(localName, imported) != null) {
                        throw new IllegalArgumentException("duplicate Java fnc import " + localName);
                    }
                    putHostFunction(localName, args -> {
                        context.requireCapability(
                                IsolatePolicy.Capability.JAVA_INTEROP,
                                "Java host method " + className + "." + sourceName);
                        return invokeHostMember(symbol.symbol(), sourceName, args);
                    });
                }
                return;
            }

            if (imported.kind() == Ast.ImportKind.ALL) {
                putHostClass(imported.namespace(), symbol);
                return;
            }

            throw new IllegalArgumentException("unsupported Java host import kind: " + imported.kind());
        }

        private void putHostClass(String name, HostClassFacade value) {
            if (hostClasses.putIfAbsent(name, value) != null || hostFunctions.containsKey(name)) {
                throw new IllegalArgumentException("duplicate Java host import binding " + name);
            }
        }

        private void putHostFunction(String name, Invokable value) {
            if (hostFunctions.putIfAbsent(name, value) != null || hostClasses.containsKey(name)) {
                throw new IllegalArgumentException("duplicate Java host import binding " + name);
            }
        }

        private void indexDeclarations() {
            for (Ast.ModuleDecl module : program.modules()) {
                modules.put(module.name(), module);
                for (Ast.Decl decl : module.declarations()) {
                    if (decl instanceof Ast.FunctionDecl fn) indexFunction(module.name(), fn);
                    else if (decl instanceof Ast.ClassDecl klass) {
                        // Also deny raw parsed-AST callers that bypass normal
                        // TypeChecker admission: no silent empty actor object.
                        dev.oreslang.runtime.SealedScalarState.validateActor(klass);
                        // Raw AST evaluation is not required to pass TypeChecker.
                        // A forged user method must never shadow the future
                        // compiler-owned state loan intrinsic in this path.
                        if (klass.actorKind() != Ast.ActorKind.NONE
                                && klass.methods().stream().anyMatch(
                                        m -> m.name().equals("handle_state"))) {
                            throw new IllegalStateException(
                                    "ACTOR_STATE_INTRINSIC_FORGED: actor '"
                                            + klass.name() + "' defines handle_state");
                        }
                        if (klass.methods().stream().anyMatch(Ast.MethodDecl::critical)) {
                            throw new IllegalStateException(
                                    "CRITICAL_ACTOR_STATE_LOWERING_UNSUPPORTED: raw AST critical method");
                        }
                        index(classes, ambiguousClasses, module.name(), klass.name(), klass);
                        classModules.put(klass, module.name());
                        for (Ast.MethodDecl method : klass.methods()) methodOwners.put(method, klass);
                    } else if (decl instanceof Ast.InterfaceDecl iface) {
                        index(interfaces, ambiguousInterfaces, module.name(), iface.name(), iface);
                    } else if (decl instanceof Ast.TypeAliasDecl alias) index(typeAliases, ambiguousTypeAliases, module.name(), alias.name(), alias);
                }
            }
        }

        private void indexFunction(String module, Ast.FunctionDecl fn) {
            declarationModules.put(fn, module);
            String qualified = module + "." + fn.name();
            indexFunctionSlot(qualified, fn);

            String owner = unqualifiedFunctionOwners.putIfAbsent(fn.name(), module);
            if (owner == null || owner.equals(module)) {
                if (!ambiguousFunctions.contains(fn.name())) indexFunctionSlot(fn.name(), fn);
            } else {
                ambiguousFunctions.add(fn.name());
                functions.remove(fn.name());
            }
        }

        private void indexFunctionSlot(String key, Ast.FunctionDecl fn) {
            LinkedHashMap<Integer, Ast.FunctionDecl> family =
                    functions.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
            Ast.FunctionDecl previous = family.putIfAbsent(fn.parameters().size(), fn);
            if (previous != null) {
                throw new IllegalArgumentException(
                        "callable '" + key + "' already has arity " + fn.parameters().size()
                                + "; overload identity is name + arity only");
            }
        }

        private static <T> void index(Map<String, T> map, Set<String> ambiguous, String module, String name, T value) {
            map.put(module + "." + name, value);
            T previous = map.putIfAbsent(name, value);
            if (previous != null && previous != value) {
                ambiguous.add(name);
                map.remove(name);
            }
        }

        private void indexCallableSlots() {
            // Class declarations appear under both qualified and unqualified
            // keys. Visit each actual declaration only once, by identity.
            Set<Ast.ClassDecl> unique =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            unique.addAll(classes.values());
            for (Ast.ClassDecl klass : unique) {
                compileCallableSlots(klass,
                        java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
            }
        }

        private Map<CallableSelector, Ast.MethodDecl> compileCallableSlots(
                Ast.ClassDecl klass, Set<Ast.ClassDecl> active) {
            Map<CallableSelector, Ast.MethodDecl> ready = callableSlots.get(klass);
            if (ready != null) return ready;
            if (!active.add(klass)) {
                throw new IllegalArgumentException(
                        "inheritance cycle involving " + klass.name());
            }
            try {
                Map<CallableSelector, Ast.MethodDecl> local = new HashMap<>();
                for (Ast.MethodDecl method : klass.methods()) {
                    CallableSelector selector = CallableSelector.of(method);
                    if (local.putIfAbsent(selector, method) != null) {
                        throw new IllegalArgumentException(
                                "duplicate callable slot '" + selector.mangledName()
                                        + "' on class '" + klass.name() + "'");
                    }
                }
                Map<CallableSelector, Ast.MethodDecl> effective = new HashMap<>();
                for (Ast.TypeRef parentRef : klass.parents()) {
                    if (parentRef.name().equals("Object") || parentRef.name().equals("List"))
                        continue;
                    Ast.ClassDecl parent = dispatchParent(klass, parentRef);
                    // Never publish a partial vtable for a parent whose methods
                    // were not linked. A missing inherited method is not a safe
                    // substitute for an unavailable class declaration.
                    if (parent == null) {
                        throw new IllegalArgumentException(
                                "cannot link inherited callable slots for class '"
                                        + klass.name() + "': unresolved parent '"
                                        + parentRef.name() + "'");
                    }
                    for (Map.Entry<CallableSelector, Ast.MethodDecl> inherited :
                            compileCallableSlots(parent, active).entrySet()) {
                        if (local.containsKey(inherited.getKey())) continue;
                        Ast.MethodDecl old = effective.putIfAbsent(
                                inherited.getKey(), inherited.getValue());
                        // A true diamond shares one declaration identity.
                        // Unrelated definitions cannot win via parent order.
                        if (old != null && old != inherited.getValue()) {
                            CallableSelector selector = inherited.getKey();
                            throw new IllegalArgumentException(
                                    "ambiguous inherited callable slot '"
                                            + selector.name() + "' with arity "
                                            + selector.arity() + " on class '"
                                            + klass.name()
                                            + "'; declare an explicit child override");
                        }
                    }
                }
                effective.putAll(local);
                Map<CallableSelector, Ast.MethodDecl> frozen = Map.copyOf(effective);
                callableSlots.put(klass, frozen);
                return frozen;
            } finally {
                active.remove(klass);
            }
        }

        private Ast.ClassDecl dispatchParent(Ast.ClassDecl child, Ast.TypeRef parentRef) {
            // A simple parent name resolves in the lexical class module.
            // Using findClass(name) alone incorrectly reports ambiguity when
            // unrelated modules each declare a class named Base.
            String module = classModules.get(child);
            if (module != null) {
                Ast.ClassDecl local = classes.get(module + "." + parentRef.name());
                if (local != null) return local;
            }
            return findClass(parentRef.name());
        }

        private boolean hasFunctionFamily(String name) {
            if (ambiguousFunctions.contains(name)) {
                throw new IllegalArgumentException(
                        "ambiguous function " + name + "; qualify it with its module");
            }
            return functions.containsKey(name);
        }

        private Ast.FunctionDecl findFunction(String name, int arity) {
            if (ambiguousFunctions.contains(name)) {
                throw new IllegalArgumentException(
                        "ambiguous function " + name + "; qualify it with its module");
            }
            LinkedHashMap<Integer, Ast.FunctionDecl> family = functions.get(name);
            return family == null ? null : family.get(arity);
        }

        private Ast.FunctionDecl findSingleFunction(String name) {
            if (ambiguousFunctions.contains(name)) {
                throw new IllegalArgumentException(
                        "ambiguous function " + name + "; qualify it with its module");
            }
            return singleFunction(functions.get(name), name);
        }

        private Ast.FunctionDecl findQualifiedFunction(String qualifiedName, int arity) {
            LinkedHashMap<Integer, Ast.FunctionDecl> family = functions.get(qualifiedName);
            return family == null ? null : family.get(arity);
        }

        private Ast.FunctionDecl singleFunction(
                LinkedHashMap<Integer, Ast.FunctionDecl> family,
                String displayName) {
            if (family == null || family.isEmpty()) return null;
            if (family.size() > 1) {
                throw new IllegalArgumentException(
                        "overloaded callable '" + displayName
                                + "' must be called so name + arity can select a slot");
            }
            return family.values().iterator().next();
        }

        private Ast.ClassDecl findClass(String name) {
            if (ambiguousClasses.contains(name)) throw new IllegalArgumentException("ambiguous class " + name + "; qualify it with its module");
            return classes.get(name);
        }

        private Ast.InterfaceDecl findInterface(String name) {
            if (ambiguousInterfaces.contains(name)) throw new IllegalArgumentException("ambiguous interface " + name + "; qualify it with its module");
            Ast.InterfaceDecl local = interfaces.get(name);
            if (local != null) return local;
            int separator = name.indexOf('.');
            if (separator <= 0 || separator != name.lastIndexOf('.') || separator == name.length() - 1)
                return null;
            String alias = name.substring(0, separator);
            ImportedBinding binding = namedImports.get(alias);
            if (binding == null || binding.declaration().kind() != Ast.ImportKind.MODULE) return null;
            Object value = importedValue(alias);
            if (!(value instanceof ModuleFacade module)) return null;
            String member = name.substring(separator + 1);
            for (Ast.Decl declaration : module.module().declarations()) {
                if (declaration instanceof Ast.InterfaceDecl iface && iface.name().equals(member)
                        && iface.visibility() == Ast.Visibility.PUBLIC && !iface.moduleContract()
                        && iface.declarationKind() != Ast.InterfaceKind.ACTOR_CONTRACT) return iface;
            }
            return null;
        }

        private Ast.TypeAliasDecl findTypeAlias(String name) {
            if (ambiguousTypeAliases.contains(name)) throw new IllegalArgumentException("ambiguous type alias " + name + "; qualify it with its module");
            return typeAliases.get(name);
        }

        private synchronized void link() {
            if (startupPhase == StartupPhase.FAILED) {
                throw new IllegalStateException("cannot relink failed code unit " + codeUnitId);
            }
            SharedCodeImageStore.CodeImage image =
                    context.registerSharedCodeImage(codeUnitId, program);
            if (image.program() != program) {
                throw new IllegalStateException(
                        "code image changed under active evaluator " + codeUnitId);
            }
            SharedCodeImageStore.CodeImage prior = linkedCodeImage;
            if (prior != null && prior != image) {
                throw new IllegalStateException(
                        "linked code image identity changed for " + codeUnitId);
            }
            for (Ast.ImportDecl imported : program.imports()) {
                if (ImportRules.packageSelector(imported.path()) != null
                        && context.resolvedLinkedImport(codeUnitId, imported.path()) == null) {
                    throw ImportRules.unlinkedPackage(imported.path());
                }
            }
            linkedCodeImage = image;
            context.registerLinkedCodeUnit(codeUnitId, this);
            if (startupPhase == StartupPhase.CREATED) startupPhase = StartupPhase.LINKED;
        }

        @Override
        public SharedCodeImageStore.CodeImage codeImage() {
            SharedCodeImageStore.CodeImage image = linkedCodeImage;
            if (image == null) {
                throw new IllegalStateException(
                        "source actor code unit is not linked yet: " + codeUnitId);
            }
            return image;
        }

        // ---- In-place source actor hot upgrade (ActorUpgrade.sourceCheckpoint) ----

        /**
         * Code identity: this linked unit's program. The three compatibility
         * identities hash the same canonical strings as LLVM's
         * AttoActorCodeImageV1.hpp:
         * <ul>
         *   <li>state: {@code atto.actor.state.v1|T|i:name:type:mut|let|} over
         *       effective fields (inherited first), {@code let} fields spelled
         *       {@code mut}, scalar types {@code int}, {@code bool}, {@code String};</li>
         *   <li>DATA: {@code atto.actor.protocol.v1|T|on_message(P)->R};</li>
         *   <li>CONTROL: the runtime-root v1 contract, plus Java-only suffixes
         *       for actor kind, serial receive and a {@code tear_down} hook.</li>
         * </ul>
         * Java hashes with SHA-256; only Java executors are compared here.
         */
        @Override
        public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String actorTypeName) {
            Ast.ClassDecl klass = requireLocalActorClass(actorTypeName);
            if (!klass.sealedStateFields().isEmpty()) throw new UnsupportedOperationException("sealed state checkpoint/upgrade lowering is not verified");
            Ast.MethodDecl receive = findMethod(klass, CallableSelector.instance("receive", 1));
            if (receive == null || receive.parameters().size() != 1) {
                throw new IllegalStateException("source actor '" + actorTypeName
                        + "' requires exactly one receive parameter");
            }
            Ast.MethodDecl teardown = findMethod(klass, CallableSelector.instance("tear_down", 0));
            String protocol = canonicalProtocol(actorTypeName, receive);
            String control = canonicalSharedControl(actorTypeName)
                    + "|java.kind=" + klass.actorKind()
                    + (klass.actorConcurrency().serialReceive() ? "|java.serial" : "")
                    + (klass.actorConcurrency().unaryHttp() ? "|java.unaryHttp" : "")
                    + (klass.fields().isEmpty() && klass.parents().isEmpty()
                            && !klass.actorConcurrency().serialReceive() ? "|java.reentrant" : "")
                    + (teardown != null ? "|java.tear_down" : "");
            String descriptor = canonicalStateDescriptor(actorTypeName, klass);
            return new ActorRuntime.SourceUpgradeIdentity(
                    SourceActorCheckpointCodecV1.digest("atto-source-actor-code-v1\n"
                            + codeUnitId + "\n" + program),
                    SourceActorCheckpointCodecV1.digest(descriptor),
                    SourceActorCheckpointCodecV1.digest(protocol),
                    SourceActorCheckpointCodecV1.digest(control),
                    descriptor,
                    constantInitializedFields(klass));
        }

        @Override
        public ActorRuntime.CrossBackendImageIds crossBackendImageIds(String actorTypeName) {
            Ast.ClassDecl klass = requireLocalActorClass(actorTypeName);
            if (!klass.sealedStateFields().isEmpty()) throw new UnsupportedOperationException("sealed state checkpoint/upgrade lowering is not verified");
            Ast.MethodDecl receive = findMethod(klass, CallableSelector.instance("receive", 1));
            if (receive == null || receive.parameters().size() != 1) {
                throw new IllegalStateException("source actor '" + actorTypeName
                        + "' requires exactly one receive parameter");
            }
            return ActorRuntime.CrossBackendImageIds.of(
                    canonicalStateDescriptor(actorTypeName, klass),
                    canonicalProtocol(actorTypeName, receive),
                    canonicalSharedControl(actorTypeName));
        }

        /** LLVM-identical {@code protocol_canonical}: receive(ActorMail<P>) is on_message(P). */
        private static String canonicalProtocol(String actorTypeName, Ast.MethodDecl receive) {
            Ast.TypeRef mail = receive.parameters().getFirst().type();
            Ast.TypeRef payload = mail != null && "ActorMail".equals(mail.name())
                    && mail.arguments().size() == 1 ? mail.arguments().getFirst() : mail;
            Ast.TypeRef result = receive.returnType();
            return "atto.actor.protocol.v1|" + actorTypeName + "|on_message("
                    + canonicalUpgradeType(payload) + ")->"
                    + (result == null || "void".equals(result.name()) ? "void" : canonicalUpgradeType(result));
        }

        /** LLVM-identical {@code supervisor_protocol_canonical} (runtime-root v1 contract). */
        private static String canonicalSharedControl(String actorTypeName) {
            return "atto.actor.control.v1|parent=runtime-root|child=" + actorTypeName
                    + "|emits=ready,stopped,panic|accepts=init,stop|restart=new-incarnation";
        }

        /** LLVM-identical {@code state_schema_canonical} for this actor. */
        private String canonicalStateDescriptor(String actorTypeName, Ast.ClassDecl klass) {
            StringBuilder out = new StringBuilder("atto.actor.state.v1|").append(actorTypeName).append('|');
            int index = 0;
            for (Ast.FieldDecl field : effectiveFields(klass, classVisitSet())) {
                String type = switch (checkpointScalarType(field.type())) {
                    case "string" -> "String";
                    default -> checkpointScalarType(field.type());
                };
                out.append(index++).append(':').append(field.name()).append(':').append(type).append(':')
                        .append(field.bindingKind() == Ast.BindingKind.LET ? "mut" : "let").append('|');
            }
            return out.toString();
        }

        /** Fields whose declared initializer is a compile-time literal of the field's type. */
        private java.util.Set<String> constantInitializedFields(Ast.ClassDecl klass) {
            java.util.Set<String> constant = new java.util.LinkedHashSet<>();
            for (Ast.FieldDecl field : effectiveFields(klass, classVisitSet())) {
                if (isConstantInitializer(field.initializer(), checkpointScalarType(field.type()))) {
                    constant.add(field.name());
                }
            }
            return constant;
        }

        private static boolean isConstantInitializer(Ast.Expr initializer, String scalarType) {
            Ast.Expr literal = initializer instanceof Ast.UnaryExpr unary && "-".equals(unary.operator())
                    && "int".equals(scalarType) ? unary.operand() : initializer;
            if (!(literal instanceof Ast.LiteralExpr value)) return false;
            return switch (scalarType) {
                case "int" -> value.value() instanceof Long || value.value() instanceof Integer;
                case "bool" -> value.value() instanceof Boolean;
                case "string" -> value.value() instanceof String;
                default -> false;
            };
        }

        /**
         * Derived schema migration (AttoActorStateMigratorV1, LLVM #2145 rules):
         * carry same name and type, initialize new fields from constant
         * initializers only, refuse remove, rename and retype. v1 fields are
         * scalars, so no linear/resource field can be defaulted or reclassified.
         */
        @Override
        public ActorRuntime.ActorOwnedGuestState migrateActorState(
                String actorTypeName,
                String fromStateDescriptor,
                byte[] snapshot,
                ActorRuntime.ActorContext<Object> actorContext) {
            Objects.requireNonNull(actorContext, "actorContext");
            Objects.requireNonNull(snapshot, "snapshot");
            if (actorContext.codeImage().orElse(null) != codeImage()) {
                throw new SecurityException(
                        "source actor migration must run under the candidate code image");
            }
            Ast.ClassDecl klass = requireLocalActorClass(actorTypeName);
            requireSupportedActorExecutionPolicy(klass);
            var from = dev.oreslang.runtime.AttoActorStateMigratorV1.Descriptor.parse(fromStateDescriptor);
            List<SourceActorCheckpointCodecV1.Field> oldFields = new ArrayList<>();
            for (var field : from.fields()) {
                oldFields.add(new SourceActorCheckpointCodecV1.Field(
                        field.name(), "String".equals(field.type()) ? "string" : field.type()));
            }
            LinkedHashMap<String, Object> oldValues = SourceActorCheckpointCodecV1.decode(oldFields, snapshot);
            var result = dev.oreslang.runtime.AttoActorStateMigratorV1.migrate(
                    fromStateDescriptor, canonicalStateDescriptor(actorTypeName, klass), oldValues,
                    constantInitializedFields(klass), java.util.Set.of());
            if (result.status() != dev.oreslang.runtime.AttoActorStateMigratorV1.Status.OK) {
                throw new IllegalStateException("source actor state migration refused ("
                        + result.status() + "/" + result.status().code + "): " + result.detail());
            }
            Map<String, Object> fields = newActorStateFields(klass, actorContext);
            OresObject object = new OresObject(this, klass, fields);
            for (Ast.FieldDecl field : effectiveFields(klass, classVisitSet())) {
                if (result.carried().containsKey(field.name())) {
                    fields.put(field.name(), result.carried().get(field.name()));
                } else if (result.initialize().contains(field.name())) {
                    fields.put(field.name(), eval(field.initializer(), new Env(null, false, klass, object)));
                } else {
                    throw new IllegalStateException("migration left field " + field.name() + " unset");
                }
            }
            return new SourceActorState(actorContext.self().id(), actorTypeName, object);
        }

        @Override
        public byte[] snapshotActorState(
                String actorTypeName,
                ActorRuntime.ActorOwnedGuestState rawState,
                ActorRuntime.ActorContext<Object> actorContext) {
            Objects.requireNonNull(actorContext, "actorContext");
            if (!(rawState instanceof SourceActorState state)
                    || state.object().owner != this
                    || !state.ownerActorId().equals(actorContext.self().id())
                    || !state.actorTypeName().equals(actorTypeName)) {
                throw new SecurityException("source actor checkpoint state/evaluator ownership mismatch");
            }
            if (actorContext.codeImage().orElse(null) != codeImage()) {
                throw new SecurityException(
                        "source actor checkpoint must run under its own code image");
            }
            return SourceActorCheckpointCodecV1.encode(
                    checkpointFields(state.object().klass), state.object().fields);
        }

        @Override
        public ActorRuntime.ActorOwnedGuestState restoreActorState(
                String actorTypeName,
                byte[] snapshot,
                ActorRuntime.ActorContext<Object> actorContext) {
            Objects.requireNonNull(actorContext, "actorContext");
            Objects.requireNonNull(snapshot, "snapshot");
            if (actorContext.codeImage().orElse(null) != codeImage()) {
                throw new SecurityException(
                        "source actor restore must run under the candidate code image");
            }
            Ast.ClassDecl klass = requireLocalActorClass(actorTypeName);
            requireSupportedActorExecutionPolicy(klass);
            // Decode first: a bad checkpoint must not allocate actor state.
            LinkedHashMap<String, Object> decoded =
                    SourceActorCheckpointCodecV1.decode(checkpointFields(klass), snapshot);
            Map<String, Object> fields = newActorStateFields(klass, actorContext);
            decoded.forEach(fields::put);
            return new SourceActorState(
                    actorContext.self().id(), actorTypeName, new OresObject(this, klass, fields));
        }

        private List<SourceActorCheckpointCodecV1.Field> checkpointFields(Ast.ClassDecl klass) {
            ArrayList<SourceActorCheckpointCodecV1.Field> fields = new ArrayList<>();
            for (Ast.FieldDecl field : effectiveFields(klass, classVisitSet())) {
                fields.add(new SourceActorCheckpointCodecV1.Field(
                        field.name(), checkpointScalarType(field.type())));
            }
            return List.copyOf(fields);
        }

        /** Fresh state storage for {@code klass}, every field uninitialized. */
        private Map<String, Object> newActorStateFields(
                Ast.ClassDecl klass, ActorRuntime.ActorContext<?> actorContext) {
            List<String> names = new ArrayList<>();
            List<dev.oreslang.runtime.AttoActorStateFields.Kind> kinds = new ArrayList<>();
            boolean words = true;
            for (Ast.FieldDecl field : effectiveFields(klass, classVisitSet())) {
                names.add(field.name());
                Ast.TypeRef type = field.type();
                String name = type == null || !type.arguments().isEmpty() ? "" : type.name();
                switch (name) {
                    case "int" -> kinds.add(dev.oreslang.runtime.AttoActorStateFields.Kind.INT);
                    case "bool", "boolean" -> kinds.add(dev.oreslang.runtime.AttoActorStateFields.Kind.BOOL);
                    default -> words = false;
                }
            }
            return dev.oreslang.runtime.AttoActorStateFields.create(
                    actorContext, names, words ? kinds : null, UNINITIALIZED_FIELD);
        }

        private static String checkpointScalarType(Ast.TypeRef type) {
            if (type == null || !type.arguments().isEmpty()) {
                throw new IllegalArgumentException(
                        "v1 hot-upgrade checkpoint supports only scalar actor fields");
            }
            return switch (type.name()) {
                case "int" -> "int";
                case "bool", "boolean" -> "bool";
                case "string", "String" -> "string";
                default -> throw new IllegalArgumentException(
                        "v1 hot-upgrade checkpoint does not support actor field type " + type.name());
            };
        }

        private static String canonicalUpgradeType(Ast.TypeRef type) {
            if (type == null) return "<none>";
            if (type.arguments().isEmpty()) return type.name();
            StringBuilder out = new StringBuilder(type.name()).append('<');
            for (int i = 0; i < type.arguments().size(); i++) {
                if (i != 0) out.append(',');
                out.append(canonicalUpgradeType(type.arguments().get(i)));
            }
            return out.append('>').toString();
        }

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActor(
                String actorTypeName, ActorRuntime.ActorContext<Object> actorContext) {
            return initializeActorWithArgs(actorTypeName, actorContext, List.of());
        }

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActorWithArgs(
                String actorTypeName, ActorRuntime.ActorContext<Object> actorContext,
                List<Object> startupArguments) {
            Objects.requireNonNull(actorContext, "actorContext");
            SharedCodeImageStore.CodeImage image =
                    actorContext.codeImage().orElseThrow(
                            () -> new SecurityException(
                                    "source actor requires an explicitly whitelisted code image"));
            if (image != codeImage()) {
                throw new SecurityException(
                        "source actor code image does not match its linked evaluator");
            }

            Ast.ClassDecl klass = requireLocalActorClass(actorTypeName);
            var init = dev.oreslang.runtime.ActorStartupProfile.init(klass);
            var parameters = dev.oreslang.runtime.ActorStartupProfile.requireArity(klass, startupArguments.size());
            for (int i = 0; i < parameters.size(); i++) {
                if (!validOwnedStateValue(parameters.get(i).type(), startupArguments.get(i)))
                    throw new SecurityException("actor startup argument runtime type or domain mismatch");
            }
            requireSupportedActorExecutionPolicy(klass, klass.actorConcurrency().unaryHttp());
            ActorRuntime.ActorKind expectedKind = switch (klass.actorKind()) {
                case NONE -> throw new IllegalArgumentException(
                        "source spawn target '" + actorTypeName + "' is not an actor");
                case PRIVATE -> ActorRuntime.ActorKind.PRIVATE;
                case SHARED -> ActorRuntime.ActorKind.SHARED;
                case UNTRUSTED -> ActorRuntime.ActorKind.UNTRUSTED;
            };
            if (actorContext.kind() != expectedKind) {
                throw new SecurityException(
                        "source actor runtime kind " + actorContext.kind()
                                + " does not match declaration kind " + expectedKind);
            }

            List<Ast.FieldDecl> classFields =
                    effectiveFields(klass, classVisitSet());
            Map<String, Object> fields = newActorStateFields(klass, actorContext);
            OresObject object = new OresObject(this, klass, fields);
            if (dev.oreslang.runtime.SealedOwnedState.selected(klass)) {
                object.ownedState = new dev.oreslang.runtime.SealedOwnedState(klass, new OptionValue(false, null));
            } else if (!klass.sealedStateFields().isEmpty()) object.sealed = dev.oreslang.runtime.SealedScalarState.allocate(klass);

            try {
                // Field initializers are actor-local state construction. They run
                // only after ActorRuntime has installed this actor's execution
                // context and before ready is allowed to settle.
                for (Ast.FieldDecl field : classFields) {
                    if (field.initializer() == null) continue;
                    OwnedField owned =
                            findField(klass, field.name(), classVisitSet());
                    Ast.ClassDecl fieldOwner =
                            owned == null ? klass : owned.owner();
                    Env initializerEnv =
                            new Env(null, false, fieldOwner, object);
                    initializerEnv.define("self", object, Ast.BindingKind.VAL, fieldOwner);
                    fields.put(
                            field.name(),
                            eval(field.initializer(), initializerEnv));
                }

                Ast.MethodDecl startup = init != null ? init : findMethod(
                        klass, CallableSelector.instance("on_start", 0));
                if (startup != null) {
                    if (methodContainsPotentialSuspension(startup) && !provedSealedScalarStartup(startup)) {
                        throw new IllegalStateException(
                                "actor on_start cannot suspend; startup must finish before ready settles");
                    }
                    executeActorLifecycleMethod(object, startup, startup.name(), startupArguments);
                }

                for (Map.Entry<String, Object> field : fields.entrySet()) {
                    if (field.getValue() == UNINITIALIZED_FIELD) {
                        throw new IllegalStateException(
                                "actor '" + klass.name()
                                        + "' startup did not initialize field '"
                                        + field.getKey() + "'");
                    }
                }

                if (object.ownedState != null) object.ownedState.requireInitialized();
                return new SourceActorState(
                        actorContext.self().id(),
                        actorTypeName,
                        object);
            } catch (RuntimeException | Error failure) {
                if (object.sealed != null) object.sealed.close();
                if (object.ownedState != null) object.ownedState.close();
                throw failure;
            }
        }

        @Override
        public void receiveActor(
                String actorTypeName,
                ActorRuntime.ActorOwnedGuestState rawState,
                ActorRuntime.ActorInboxMail<Object> mail,
                ActorRuntime.ActorContext<Object> actorContext) {
            SourceActorState state =
                    rawState instanceof SourceActorState source
                            ? source
                            : null;
            if (state == null
                    || !state.ownerActorId().equals(actorContext.self().id())
                    || !state.actorTypeName().equals(actorTypeName)
                    || !mail.recipient().equals(actorContext.self().id())) {
                throw new SecurityException(
                        "source actor mailbox dispatch does not match actor-owned state");
            }

            if (state.object().klass.actorConcurrency().unaryHttp()) {
                receiveUnaryHttp(state, mail);
                return;
            }

            Ast.MethodDecl receive =
                    findMethod(
                            state.object().klass,
                            CallableSelector.instance("receive", 1));
            if (receive == null) {
                throw new IllegalStateException(
                        "actor '" + state.object().klass.name()
                                + "' has no receive(ActorMail<T>) handler");
            }
            if (methodContainsPotentialSuspension(receive)
                    || receive.body().stream().anyMatch(this::containsSourceLoop)) {
                /*
                 * A synchronous receive method with a CPU-only loop also needs
                 * a heap-owned SourceTask: its loop backedges can then hand
                 * off without turning receive(...) into an async protocol.
                 * The source scheduler unwinds every cooperate/await into a
                 * heap-owned continuation. ActorRuntime then gates later user
                 * mail until this Future completes, while prioritizing only
                 * this actor's bounded internal continuation lane.
                 */
                OresFuture<Object> completion =
                        startSourceMethodTask(
                                receive,
                                state.object(),
                                List.of(mail), true);
                context.actors().suspendCurrentUserMailboxUntil(completion);
                return;
            }

            Object result =
                    invoke(methodInvocation(
                            state.object(),
                            receive,
                            List.of(mail)));
            if (result != null) {
                throw new IllegalStateException(
                        "actor receive must complete with void");
            }
        }

        @Override
        public boolean servesUnaryHttp(String actorTypeName) {
            return requireLocalActorClass(actorTypeName).actorConcurrency().unaryHttp();
        }

        private void receiveUnaryHttp(SourceActorState state, ActorRuntime.ActorInboxMail<Object> mail) {
            if (!(mail.value() instanceof String token)) {
                throw new SecurityException("unary HTTP receive requires a transport receipt");
            }
            Ast.MethodDecl receive = findMethod(state.object().klass, CallableSelector.instance("receive", 1));
            if (receive == null) throw new IllegalStateException("unary HTTP receive is missing");
            NativeHttp.UnaryExchange exchange = context.http().claimUnary(token, state.actorTypeName());
            if (exchange == null) return;
            var typedMail = new ActorRuntime.ActorInboxMail<Object>(
                    mail.recipient(), mail.sender(), mail.sequence(), exchange.request());
            SourceTask source = new SourceTask(receive, state.object(), List.of(typedMail));
            chargeHeapCallFrame(source);
            OresFuture<Object> completion = context.actors().startActorReceiveTask(
                    new OresScheduler.CleanupAwareTask<>() {
                        private boolean responding;

                        @Override public OresScheduler.Step<Object> resume(OresScheduler.Resume resume)
                                throws Exception {
                            if (responding) {
                                if (resume.failure() != null && !OresScheduler.cancellationCleanupTurn()) {
                                    throw new IllegalStateException("unary HTTP response failed", resume.failure());
                                }
                                if (resume.failure() == null && exchange.dedicatedActor()) {
                                    context.actors().endCurrentActor();
                                }
                                return OresScheduler.done(null);
                            }
                            if (resume.initial()) exchange.enter();
                            var step = source.resume(resume);
                            if (!(step instanceof OresScheduler.Done<?> done)
                                    || OresScheduler.cancellationCleanupTurn()) return step;
                            if (!(done.value() instanceof HttpResponseDraft response)) {
                                throw new IllegalStateException("unary HTTP receive must return HttpResponse");
                            }
                            // Source lexical unwinding and successful return precede irreversible wire output.
                            responding = true;
                            return OresScheduler.await(exchange.respond(response));
                        }
                    });
            context.actors().ownCurrentActorFuture(completion);
            context.actors().suspendCurrentUserMailboxUntil(exchange.mailboxCompletion(completion));
        }

        @Override
        public void tearDownActor(
                String actorTypeName,
                ActorRuntime.ActorOwnedGuestState rawState,
                ActorRuntime.ActorContext<Object> actorContext) {
            if (!(rawState instanceof SourceActorState state)
                    || !state.ownerActorId().equals(actorContext.self().id())
                    || !state.actorTypeName().equals(actorTypeName)) {
                throw new SecurityException(
                        "source actor tear_down does not match actor-owned state");
            }
            Ast.MethodDecl teardown = findMethod(
                    state.object().klass,
                    CallableSelector.instance("tear_down", 0));
            if (teardown == null) return;
            if (teardown.async() || teardown.suspends()
                    || methodContainsPotentialSuspension(teardown)) {
                throw new IllegalStateException(
                        "actor tear_down cannot suspend until scheduler-owned teardown awaits are supported");
            }
            // Deliberately bypass ordinary method lookup/call: actor tear_down
            // is not callable by guest source and can only enter from the
            // runtime's once-only lifecycle turn.
            executeActorLifecycleMethod(state.object(), teardown, "tear_down");
        }

        /**
         * Runtime admission guard independent of source type-checker entry
         * points. No actor with unsupported parallel state access may start.
         */
        private void requireSupportedActorExecutionPolicy(Ast.ClassDecl actor) {
            requireSupportedActorExecutionPolicy(actor, false);
        }

        private void requireSupportedActorExecutionPolicy(Ast.ClassDecl actor, boolean unaryHttpBinding) {
            Ast.ActorConcurrency policy = actor.actorConcurrency();
            if (policy.transport() != Ast.ActorTransport.GENERIC && !unaryHttpBinding) {
                throw new SecurityException(
                        "actor " + actor.name() + " uses a " + policy.transport()
                                + " transport, but generic ActorRef spawning does not bind "
                                + "HTTP/TCP/WebSocket requests to actor connection lanes");
            }
            if (policy.requestConcurrency() != 1 || policy.messageConcurrency() != 1) {
                throw new SecurityException(
                        "actor " + actor.name() + " declares unsupported parallel execution "
                                + policy + "; ActorRuntime holds a single-writer actor-state "
                                + "lease across every await/cooperate boundary");
            }
        }

        private record ActorSpawnTarget(Evaluator owner, Ast.ClassDecl actor, String runtimeName) { }

        private static Ast.NewExpr spawnTargetExpression(Ast.RuntimeCallExpr call) {
            if (call.arguments().size() != 1 || !(call.arguments().getFirst() instanceof Ast.NewExpr created))
                throw new IllegalStateException("spawn requires one compiler-owned nominal target");
            return created;
        }

        private Object spawnActorEvaluated(Ast.NewExpr created, List<Object> arguments) {
            ActorSpawnTarget target = resolveActorSpawnTarget(created.type().name());
            dev.oreslang.runtime.ActorStartupProfile.requireArity(target.actor(), arguments.size());
            target.owner().requireSupportedActorExecutionPolicy(target.actor());
            ActorRuntime.ActorKind kind = switch (target.actor().actorKind()) {
                case NONE -> throw new AssertionError("non-actor spawn target");
                case PRIVATE -> ActorRuntime.ActorKind.PRIVATE;
                case SHARED -> ActorRuntime.ActorKind.SHARED;
                case UNTRUSTED -> ActorRuntime.ActorKind.UNTRUSTED;
            };
            return context.actors().spawnCodeActor(kind, target.owner(), target.runtimeName(), arguments);
        }

        private ActorSpawnTarget localActorSpawnTarget(Ast.ClassDecl actor) {
            if (actor.actorKind() == Ast.ActorKind.NONE || actor.isAbstract())
                throw new IllegalArgumentException("spawn requires a concrete source actor");
            for (Ast.ModuleDecl module : program.modules()) {
                if (module.declarations().stream().anyMatch(decl -> decl == actor)) {
                    String name = module.name().equals(Parser.ROOT_MODULE) ? actor.name()
                            : module.name() + "." + actor.name();
                    if (requireLocalActorClass(name) != actor) throw new SecurityException("actor image identity mismatch");
                    return new ActorSpawnTarget(this, actor, name);
                }
            }
            throw new SecurityException("unknown source actor image origin");
        }

        private ActorSpawnTarget exportedActorSpawnTarget(String name) {
            ImportedBinding reexported = reexport(Ast.ImportKind.ACTOR, name);
            if (reexported != null)
                return importedTarget(reexported.declaration()).exportedActorSpawnTarget(reexported.sourceName());
            Ast.ClassDecl actor = findClass(name);
            if (actor == null || actor.visibility() != Ast.Visibility.PUBLIC
                    || !isPubliclyExportableDeclaration(actor))
                throw new SecurityException("spawn target is not an exported actor: " + name);
            return localActorSpawnTarget(actor);
        }

        private ActorSpawnTarget resolveActorSpawnTarget(String name) {
            Ast.ClassDecl local = findClass(name);
            if (local != null) return localActorSpawnTarget(local);
            ImportedBinding direct = namedImports.get(name);
            if (direct != null && direct.declaration().kind() == Ast.ImportKind.ACTOR)
                return importedTarget(direct.declaration()).exportedActorSpawnTarget(direct.sourceName());
            int separator = name.indexOf('.');
            if (separator > 0 && separator == name.lastIndexOf('.')) {
                String qualifier = name.substring(0, separator);
                String actorName = name.substring(separator + 1);
                ImportedBinding moduleImport = namedImports.get(qualifier);
                if (moduleImport != null && moduleImport.declaration().kind() == Ast.ImportKind.MODULE
                        && importedValue(qualifier) instanceof ModuleFacade module) {
                    for (Ast.Decl declaration : module.module().declarations()) {
                        if (declaration instanceof Ast.ClassDecl actor && actor.name().equals(actorName)
                                && actor.visibility() == Ast.Visibility.PUBLIC)
                            return module.owner().localActorSpawnTarget(actor);
                    }
                }
            }
            throw new SecurityException("spawn target is not visible in this source unit: " + name);
        }

        private Ast.ClassDecl requireLocalActorClass(String actorTypeName) {
            Ast.ClassDecl klass = findClass(actorTypeName);
            if (klass == null) {
                throw new IllegalArgumentException(
                        "source actor '" + actorTypeName
                                + "' is not declared in linked code unit "
                                + codeUnitId
                                + "; cross-code-unit actor spawn lowering is not enabled yet");
            }
            if (klass.actorKind() == Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "source spawn target '" + actorTypeName
                                + "' is not an actor");
            }
            return klass;
        }

        private void executeActorLifecycleMethod(
                OresObject object, Ast.MethodDecl method, String hook) {
            executeActorLifecycleMethod(object, method, hook, List.of());
        }

        private void executeActorLifecycleMethod(
                OresObject object, Ast.MethodDecl method, String hook, List<Object> arguments) {
            Env env = new Env(null, false, declaringClass(method), object);
            env.instanceMethodOwner = declaringClass(method);
            env.define("self", object, Ast.BindingKind.VAL);
            bindCallableArguments(env, method.parameters(), arguments, "actor " + hook);
            try {
                executeBlock(method.body(), env);
            } catch (ReturnSignal signal) {
                if (signal.value != null) {
                    throw new IllegalStateException(
                            "actor " + hook + " cannot return a value");
                }
            } catch (TailCallSignal signal) {
                throw new IllegalStateException(
                        "actor " + hook + " cannot tail-call across a lifecycle boundary",
                        signal);
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException(
                        "loop control cannot cross actor " + hook,
                        signal);
            }
        }

        private synchronized Object initialize() {
            if (startupPhase == StartupPhase.READY) return null;
            if (startupPhase == StartupPhase.INITIALIZING) {
                throw new IllegalStateException("recursive initialization of code unit " + codeUnitId);
            }
            if (startupPhase == StartupPhase.FAILED) {
                throw new IllegalStateException("initialization previously failed for code unit " + codeUnitId);
            }
            if (startupPhase == StartupPhase.CREATED) link();

            startupPhase = StartupPhase.INITIALIZING;
            Object last = null;
            try {
                for (Ast.ModuleDecl module : program.modules()) {
                    for (Ast.Decl decl : module.declarations()) {
                        if (decl instanceof Ast.FunctionDecl fn && fn.name().equals("init")) {
                            Object initialized =
                                    invoke(functionBodyInvocation(fn, List.of()));
                            if (initialized instanceof OresFuture<?> future) {
                                if (OresScheduler.current() != null) {
                                    throw new IllegalStateException(
                                            "module init cannot suspend from inside a scheduler-owned startup turn");
                                }
                                initialized = future.join();
                            }
                            last = initialized;
                        }
                    }
                }
                startupPhase = StartupPhase.READY;
                return last;
            } catch (RuntimeException | Error failure) {
                startupPhase = StartupPhase.FAILED;
                throw failure;
            }
        }

        private Object executeMain(Object[] arguments, boolean requireMain) {
            if (startupPhase != StartupPhase.READY) {
                throw new IllegalStateException(
                        "main cannot run before successful initialization of code unit "
                                + codeUnitId + "; current phase=" + startupPhase);
            }
            Ast.FunctionDecl main = findQualifiedFunction(Parser.ROOT_MODULE + ".main", 0);
            if (main == null) main = findFunction("main", 0);
            if (main == null) {
                if (requireMain) {
                    throw new IllegalArgumentException(
                            "executable source requires a zero-argument main() entrypoint: " + codeUnitId);
                }
                return null; // Legacy Context.eval permits definition-only code units.
            }
            // MAIN_ONLY is already executing inside OresVM's ROOT_TASK.
            // Never park the CONTROL carrier on an async result here; the
            // enclosing root Task owns the wait and fresh-resume transition.
            return callFunction(main, List.of(arguments));
        }

        private Object invokePublic(String name, Object[] arguments) {
            Ast.FunctionDecl fn = findFunction(name, arguments.length);
            if (fn == null || fn.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException("code unit '" + codeUnitId
                        + "' does not export public function '" + name + "'");
            }
            Object result = callFunction(fn, java.util.Arrays.asList(arguments));
            return result instanceof HostObjectFacade host ? host.value() : result;
        }

        private Object invoke(Invocation initial) {
            // One guest frame per nested call, charged to the current logical
            // stack (receive invocation or Task). Tail hops stay inside this
            // frame, so proper tail calls never grow the logical stack.
            dev.oreslang.runtime.LogicalStackQuota.pushFrame();
            RoutineFrameState routineState = ACTIVE_ROUTINES.get();
            if (routineState == null) {
                routineState = new RoutineFrameState();
                ACTIVE_ROUTINES.set(routineState);
            }
            routineState.nestedInvocations++;
            // Preserve routine ancestry across trampoline hops. A nested invoke
            // sees that ancestry, but releases only its own entries in finally.
            // Ordinary fnc/method recursion never adds entries to this map.
            ArrayDeque<Ast.FunctionDecl> entered = new ArrayDeque<>();
            try {
                Invocation current = initial;
                int tailHops = 0;
                while (true) {
                    if ((current.kind() == InvocationKind.FUNCTION
                            || current.kind() == InvocationKind.FUNCTION_BODY)
                            && current.target() instanceof Ast.FunctionDecl fn
                            && fn.kind() == Ast.CallableKind.ROUTINE) {
                        if (routineState.active.containsKey(fn)) {
                            throw new dev.oreslang.runtime.RoutineReentryException(fn.name());
                        }
                        routineState.active.put(fn, Boolean.TRUE);
                        entered.push(fn);
                    }
                    Object result = current.owner().executeRaw(current);
                    if (!(result instanceof TailCall tail)) return result;
                    current = tail.invocation();
                    tailHops++;
                    if (tailHops % TAIL_SAFEPOINT_INTERVAL == 0) {
                        current.owner().context.schedulerSafepoint();
                    }
                }
            } finally {
                while (!entered.isEmpty()) routineState.active.remove(entered.pop());
                if (--routineState.nestedInvocations == 0) ACTIVE_ROUTINES.remove();
                dev.oreslang.runtime.LogicalStackQuota.popFrame();
            }
        }

        private Object executeRaw(Invocation invocation) {
            // One internal entry probe for an already-checked source call.
            // No userland telemetry import, string, clock, allocation or
            // callback executes while the per-isolate policy remains OFF.
            // This first slice records synchronous dispatch/admission only:
            // async task completion must be instrumented in SourceTask.
            dev.oreslang.runtime.AutoTraceRecorder trace = context.autoTrace();
            long started = trace.enterCall();
            boolean failed = false;
            try {
                return switch (invocation.kind()) {
                    case FUNCTION -> callFunctionRaw(
                            (Ast.FunctionDecl) invocation.target(),
                            invocation.arguments());
                    case FUNCTION_BODY -> callFunctionBodyRaw(
                            (Ast.FunctionDecl) invocation.target(),
                            invocation.arguments());
                    case METHOD -> callMethodRaw(
                            (OresObject) invocation.receiver(),
                            (Ast.MethodDecl) invocation.target(),
                            invocation.arguments());
                    case STATIC_FUNCTION -> callStaticFunctionRaw(
                            (Ast.MethodDecl) invocation.target(),
                            invocation.arguments());
                    case STATIC_FUNCTION_BODY -> callStaticFunctionBodyRaw(
                            (Ast.MethodDecl) invocation.target(),
                            invocation.arguments());
                    case INVOKABLE -> ((Invokable) invocation.target()).call(invocation.arguments());
                };
            } catch (RuntimeException | Error failure) {
                failed = true;
                throw failure;
            } finally {
                if (started != 0L) {
                    // Site IDs are numeric and derived from compiler-owned
                    // declarations, not strings or objects supplied by guests.
                    Object target = invocation.target();
                    String name = target instanceof Ast.FunctionDecl function
                            ? function.name()
                            : target instanceof Ast.MethodDecl method ? method.name() : null;
                    if (name != null) {
                        int site = dev.oreslang.runtime.AutoTraceRecorder.internalSiteId(
                                codeUnitId.hashCode(), name, invocation.kind().ordinal() + 1);
                        trace.exitCall(started, site, failed);
                    }
                }
            }
        }

        private Invocation functionInvocation(Ast.FunctionDecl fn, List<?> args) {
            if (guardedCallActive()) verifyGuardedFunction(fn);
            if (codeUnitId.equals("@std/fs.atto") && fn.name().equals("open_text_tail")
                    && "fs".equals(declarationModules.get(fn))) {
                return invokableInvocation(this::openTextTail, args);
            }
            if (codeUnitId.equals("@std/db/sqlite.atto") && fn.name().equals("open_readonly")
                    && "sqlite".equals(declarationModules.get(fn))) {
                return invokableInvocation(values -> sqliteResult(context.sourceSqlite().openReadonly(
                        requireStringArg(values, "sqlite.open_readonly"))), args);
            }
            return new Invocation(this, InvocationKind.FUNCTION, null, fn, objectArguments(args));
        }

        private Invocation functionBodyInvocation(Ast.FunctionDecl fn, List<?> args) {
            return new Invocation(this, InvocationKind.FUNCTION_BODY, null, fn, objectArguments(args));
        }

        private Invocation methodInvocation(OresObject receiver, Ast.MethodDecl method, List<?> args) {
            if (guardedCallActive()) verifyGuardedMethod(receiver, method);
            if (receiver.klass.actorKind() != Ast.ActorKind.NONE && method.name().equals("init"))
                throw new SecurityException("actor init is a runtime-only lifecycle hook");
            requireSnapshotDispatchReceiver(receiver, method);
            if (codeUnitId.equals("@std/fs.atto") && receiver.owner == this
                    && receiver.klass.name().equals("TextTail")) {
                return invokableInvocation(values -> tailMethod(receiver, method.name(), values), args);
            }
            if (codeUnitId.equals("@std/db/sqlite.atto") && receiver.owner == this
                    && Set.of("Connection", "Statement").contains(receiver.klass.name())) {
                return invokableInvocation(values -> sqliteMethod(receiver, method.name(), values), args);
            }
            return new Invocation(this, InvocationKind.METHOD, receiver, method, objectArguments(args));
        }

        private long tailIndex(Object value) {
            if (!(value instanceof Number number) || !isIntegral(number)) {
                throw new IllegalArgumentException("Text tail index must be integral");
            }
            return number.longValue();
        }

        private Object openTextTail(List<Object> args) {
            requireTwo(args, "fs.open_text_tail");
            String path = requireString(args.getFirst(), "fs.open_text_tail");
            long window = tailIndex(args.get(1));
            Ast.ClassDecl klass = findClass("fs.TextTail");
            if (klass == null) throw new IllegalStateException("Missing checked fs.TextTail declaration");
            if (window < 1 || window > 10_000) {
                return new ResultValue(false, new SourceTextTail.IoError(1, "Invalid tail window"));
            }
            try {
                var handle = SourceTextTail.open(context, path, window);
                return new ResultValue(true, new OresObject(this, klass, new LinkedHashMap<>(Map.of("handle", handle))));
            } catch (SecurityException denied) {
                return new ResultValue(false, new SourceTextTail.IoError(5, "Read denied"));
            } catch (java.io.IOException | IllegalArgumentException failure) {
                return new ResultValue(false, new SourceTextTail.IoError(3, "Tail open failed"));
            }
        }

        private Object tailMethod(OresObject receiver, String method, List<Object> args) {
            if (!(receiver.fields.get("handle") instanceof SourceTextTail tail)) {
                throw new IllegalStateException("Expected registered fs.TextTail");
            }
            if (method.equals("initial_at")) {
                requireOne(args, "TextTail.initial_at");
                return tail.initialAt(tailIndex(args.getFirst()));
            }
            requireZero(args, "TextTail." + method);
            return switch (method) {
                case "initial_count" -> tail.initialCount();
                case "release_initial" -> { tail.releaseInitial(); yield null; }
                case "close" -> {
                    try {
                        yield tail.retire() ? new ResultValue(true, true)
                                : new ResultValue(false, new SourceTextTail.IoError(4, "Tail closed or busy"));
                    } catch (java.io.IOException failure) {
                        yield new ResultValue(false, new SourceTextTail.IoError(3, "Tail close failed"));
                    }
                }
                default -> throw new IllegalStateException("Unknown TextTail method " + method);
            };
        }

        private boolean isSqliteCapability(Object value) {
            return value instanceof OresObject object
                    && object.owner.context == context
                    && object.owner.codeUnitId.equals("@std/db/sqlite.atto")
                    && Set.of("Connection", "Statement").contains(object.klass.name());
        }

        private Object sqliteMethod(OresObject receiver, String method, List<Object> arguments) {
            Object handle = receiver.fields.get("handle");
            dev.oreslang.runtime.SourceSqlite.Operation operation;
            if (handle instanceof dev.oreslang.runtime.SourceSqlite.Connection connection) {
                operation = switch (method) {
                    case "prepare" -> connection.prepare(requireStringArg(arguments, "sqlite.Connection.prepare"));
                    case "close" -> {
                        requireZero(arguments, "sqlite.Connection.close");
                        yield connection.retire();
                    }
                    default -> throw new IllegalArgumentException("unknown SQLite connection operation");
                };
            } else if (handle instanceof dev.oreslang.runtime.SourceSqlite.Statement statement) {
                operation = switch (method) {
                    case "bind_text" -> {
                        requireTwo(arguments, "sqlite.Statement.bind_text");
                        yield statement.bindText(sqliteIndex(arguments.getFirst()),
                                requireString(arguments.get(1), "sqlite.Statement.bind_text"));
                    }
                    case "step" -> {
                        requireZero(arguments, "sqlite.Statement.step");
                        yield statement.step();
                    }
                    case "column_text" -> {
                        requireOne(arguments, "sqlite.Statement.column_text");
                        yield statement.columnText(sqliteIndex(arguments.getFirst()));
                    }
                    case "close" -> {
                        requireZero(arguments, "sqlite.Statement.close");
                        yield statement.retire();
                    }
                    default -> throw new IllegalArgumentException("unknown SQLite statement operation");
                };
            } else {
                throw new SecurityException("SQLite operation has no authenticated native handle");
            }
            return sqliteResult(operation);
        }

        private long sqliteIndex(Object value) {
            if (!(value instanceof Number number) || !isIntegral(number)) {
                throw new IllegalArgumentException("SQLite index must be integral");
            }
            return number.longValue();
        }

        private Object sqliteResult(dev.oreslang.runtime.SourceSqlite.Operation operation) {
            if (operation.error() != null) {
                var error = operation.error();
                return new ResultValue(false, sqliteObject("DbError", Map.of(
                        "code", error.code(), "message", error.message())));
            }
            Object value = operation.value();
            if (value instanceof dev.oreslang.runtime.SourceSqlite.Connection) {
                value = sqliteObject("Connection", Map.of("handle", value));
            } else if (value instanceof dev.oreslang.runtime.SourceSqlite.Statement) {
                value = sqliteObject("Statement", Map.of("handle", value));
            }
            return new ResultValue(true, value);
        }

        private OresObject sqliteObject(String type, Map<String, Object> fields) {
            Ast.ClassDecl klass = findClass("sqlite." + type);
            if (klass == null) throw new IllegalStateException("missing checked SQLite nominal type " + type);
            return new OresObject(this, klass, new LinkedHashMap<>(fields));
        }

        private Invocation staticFunctionInvocation(Ast.MethodDecl fn, List<?> args) {
            // The linked evaluator's code-unit identity, not a caller's
            // spelling of Json, grants access to the canonical runtime.
            if (codeUnitId.equals("@atto.alloc/json.atto")
                    && declaringClass(fn).name().equals("Json")) {
                return invokableInvocation(values -> {
                    requireOne(values, "Json." + fn.name());
                    Object input = values.getFirst();
                    return switch (fn.name()) {
                        case "parse" -> dev.oreslang.runtime.OresJsonValue.parseImmutable(
                                requireString(input, "Json.parse input"));
                        case "stringify" -> {
                            if (!(input instanceof dev.oreslang.runtime.OresJsonValue json)) {
                                throw new IllegalArgumentException("Json.stringify requires canonical JsonValue");
                            }
                            yield dev.oreslang.runtime.OresJsonValue.stringify(json);
                        }
                        default -> throw new IllegalArgumentException("unknown canonical Json operation");
                    };
                }, args);
            }

            return new Invocation(this, InvocationKind.STATIC_FUNCTION, null, fn, objectArguments(args));
        }

        private Invocation staticFunctionBodyInvocation(Ast.MethodDecl fn, List<?> args) {
            return new Invocation(this, InvocationKind.STATIC_FUNCTION_BODY, null, fn, objectArguments(args));
        }

        private Invocation invokableInvocation(Invokable callable, List<?> args) {
            // Extracted method/static values must enter the same trampoline
            // slots as direct calls, not recursively start nested trampolines.
            if (callable instanceof BoundMethod bound) {
                return bound.receiver.owner.prepareBoundMethodInvocation(
                        bound.receiver, bound.methodName, objectArguments(args), bound.accessClass);
            }
            if (callable instanceof StaticFunctionValue function) {
                return function.owner.prepareStaticValueInvocation(
                        function.klass, function.functionName, objectArguments(args), function.accessClass);
            }
            return new Invocation(this, InvocationKind.INVOKABLE, null, callable, objectArguments(args));
        }

        private TailInvokable tailCallable(Invokable callable) {
            return new TailCallable(this, callable, true, false);
        }

        private TailInvokable namedFunctionValue(Ast.FunctionDecl fn) {
            // Retain declared result semantics for reified source functions.
            // Only the internal task result of a non-Future source function
            // uses the existing source-continuation delivery path.
            return new TailCallable(this, args -> callFunctionRaw(fn, objectArguments(args)),
                    fn.async() || fn.returnType().name().equals("Future"), true);
        }

        private Runnable actorEndCleanup(List<Object> args) {
            if (args.size() != 1) {
                throw new IllegalArgumentException(
                        "self.endWithCleanup expects exactly one final cleanup function");
            }
            if (!(args.getFirst() instanceof Invokable cleanup)) {
                throw new IllegalArgumentException(
                        "self.endWithCleanup cleanup must be a synchronous zero-argument function");
            }
            return () -> {
                Object result = invoke(invokableInvocation(cleanup, List.of()));
                if (result != null) {
                    throw new IllegalStateException(
                            "self.endWithCleanup cleanup must return void");
                }
            };
        }

        @SuppressWarnings("unchecked")
        private static List<Object> objectArguments(List<?> args) {
            return (List<Object>) args;
        }

        private Ast.ClassDecl staticClassView(Ast.TypeRef type) {
            if (type == null) return null;
            Ast.TypeRef concrete = type.isBorrow() ? type.borrowedTarget() : type;
            Ast.ClassDecl direct = findClass(concrete.name());
            if (direct != null) return direct;
            Ast.TypeAliasDecl alias = findTypeAlias(concrete.name());
            if (alias != null && alias.genericParameters().isEmpty()) {
                return staticClassView(alias.target());
            }
            return null;
        }

        private record CheckedRuntimeClassView(
                Evaluator owner,
                Ast.ClassDecl klass) { }

        private CheckedRuntimeClassView checkedComputedClassView(
                Ast.Expr receiverExpression) {
            String checkedClassName = Ast.CheckedClassView.lookup(receiverExpression);
            if (checkedClassName == null) {
                throw new IllegalStateException(
                        "computed class indexing requires type-checked static receiver metadata");
            }

            Ast.ClassDecl checked = findClass(checkedClassName);
            Evaluator checkedOwner = this;
            if (checked == null) {
                ClassFacade facade = importedConstructibleClass(checkedClassName);
                if (facade != null) {
                    checkedOwner = facade.owner();
                    checked = facade.klass();
                }
            }
            if (checked == null) {
                throw new IllegalStateException(
                        "statically checked computed-access class '"
                                + checkedClassName + "' is unavailable at runtime");
            }
            if (checked.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalStateException(
                        "statically checked computed-access receiver is not an ordinary class");
            }
            return new CheckedRuntimeClassView(checkedOwner, checked);
        }

        private Ast.ClassDecl staticClassView(Ast.Expr expression, Env env) {
            // General expression-view tracking is independent from the
            // computed-index proof tables. Indexing consumes those proofs only
            // at indexValue/assignIndexValue; importing them here would make an
            // unrelated binding/destructure path depend on caller-local class
            // lookup and could mis-handle a checked imported class.
            if (expression instanceof Ast.NameExpr name) {
                return env == null ? null : env.lookupStaticClassView(name.name());
            }
            if (expression instanceof Ast.NewExpr created) {
                return staticClassView(created.type());
            }
            if (expression instanceof Ast.CastExpr cast) {
                return staticClassView(cast.targetType());
            }
            if (expression instanceof Ast.AwaitExpr awaited) {
                // Await unwraps Future<T> without changing T's static class view.
                // Preserve that checked view for direct computed access such as
                // (await load())["field"] rather than falling back to runtime type.
                return staticClassView(awaited.expression(), env);
            }
            if (expression instanceof Ast.ConditionalExpr conditional) {
                Ast.ClassDecl left = staticClassView(conditional.whenTrue(), env);
                Ast.ClassDecl right = staticClassView(conditional.whenFalse(), env);
                return left != null && left == right ? left : null;
            }
            if (expression instanceof Ast.MemberExpr member) {
                Ast.ClassDecl owner = staticClassView(member.receiver(), env);
                if (owner == null) return null;
                OwnedField field = findField(owner, member.member(), classVisitSet());
                if (field == null) return null;
                if (field.field().type() != null) {
                    return staticClassView(field.field().type());
                }
                return field.field().initializer() == null
                        ? null
                        : staticClassView(field.field().initializer(), env);
            }
            if (expression instanceof Ast.CallExpr call) {
                if (call.callee() instanceof Ast.NameExpr name
                        && (env == null || env.lookup(name.name()) == Env.MISSING)) {
                    // The checker already bound this call; an ambiguous flat
                    // name here is an implicit self method, not a root fnc.
                    if (ambiguousFunctions.contains(name.name())) return null;
                    Ast.FunctionDecl fn = findFunction(name.name(), call.arguments().size());
                    if (fn != null) return staticClassView(fn.returnType());
                    Ast.ClassDecl staticOwner = findClass(name.name());
                    if (staticOwner != null) return staticOwner;
                }
                if (call.callee() instanceof Ast.MemberExpr member) {
                    Ast.ClassDecl receiverClass = staticClassView(member.receiver(), env);
                    if (receiverClass != null) {
                        Ast.MethodDecl method = findMethod(
                                receiverClass,
                                CallableSelector.instance(
                                        member.member(), call.arguments().size()));
                        if (method != null) return staticClassView(method.returnType());
                    }
                    if (member.receiver() instanceof Ast.NameExpr className) {
                        Ast.ClassDecl owner = findClass(className.name());
                        if (owner != null) {
                            Ast.MethodDecl fn = findStaticFunction(
                                    owner,
                                    CallableSelector.staticFunction(
                                            member.member(), call.arguments().size()));
                            if (fn != null) return staticClassView(fn.returnType());
                        }
                    }
                }
            }
            return null;
        }

        private Object admitDeclaredValue(Ast.TypeRef declared, Object value) {
            if (declared != null && declared.name().equals("Future") && value instanceof OresFuture<?> future) {
                SourceTaskHandles.projectLegacy(future, context);
                return value;
            }
            if (declared == null || !declared.name().equals("Vector")
                    || findClass("Vector") != null || !(value instanceof List<?> sequence)) {
                return value;
            }
            // All source-declared Vector boundaries must preserve a bound,
            // including literals, parameter binding and function returns.
            OresVector admitted = allocateGuestVector(declared);
            if (value instanceof OresVector existing
                    && existing.maxCapacity() <= admitted.maxCapacity()) {
                return existing;
            }
            admitted.addAll(sequence);
            return admitted;
        }

        private void defineBinding(Env env, Ast.BindingStmt binding, Object value) {
            value = admitDeclaredValue(binding.declaredType(), value);
            Ast.ClassDecl view = staticClassView(binding.declaredType());
            if (view == null) view = staticClassView(binding.initializer(), env);
            env.define(binding.name(), value, binding.kind(), view);
        }

        private Ast.ClassDecl objectDestructureStaticClassView(
                Ast.Expr sourceExpression,
                String memberName,
                Env env) {
            Ast.ClassDecl sourceClass = staticClassView(sourceExpression, env);
            if (sourceClass == null) return null;
            OwnedField field = findField(
                    sourceClass, memberName, classVisitSet());
            if (field == null) return null;
            if (field.field().type() != null) {
                return staticClassView(field.field().type());
            }
            return field.field().initializer() == null
                    ? null
                    : staticClassView(field.field().initializer(), env);
        }


        /**
         * A narrowly typed, non-escaping structural loan. A guest only sees
         * this opaque object, never the underlying OresObject or its mutable
         * field map. Every scalar read uses the ACTUAL source-class slot from
         * the compiler-derived witness and checks the live code generation.
         */
        private static final class ReadonlyShapeLoan {
            private final OresObject source;
            private final ReadonlyShapeProjectionV1.Plan witness;
            private final SharedCodeImageStore.CodeImage image;
            private final Map<String, Object> scalarStruct;
            private final Map<String, Ast.TypeRef> structFields;
            private final Evaluator structOwner;
            private final long structEpoch;
            private boolean active = true;

            private ReadonlyShapeLoan(
                    OresObject source,
                    ReadonlyShapeProjectionV1.Plan witness,
                    SharedCodeImageStore.CodeImage image) {
                this.source = Objects.requireNonNull(source);
                this.witness = Objects.requireNonNull(witness);
                this.image = Objects.requireNonNull(image);
                this.scalarStruct = null;
                this.structFields = null;
                this.structOwner = null;
                this.structEpoch = -1;
            }

            // Only evaluator-owned concrete struct or readonly record tags
            // may reach this constructor, never an arbitrary host/guest Map.
            private ReadonlyShapeLoan(Map<String,Object> source, Ast.TypeRef target,
                                      Evaluator owner) {
                this.source = null;
                this.witness = null;
                this.image = Objects.requireNonNull(owner.linkedCodeImage);
                this.structOwner = owner;
                this.structEpoch = image.checkedLayoutGeneration();
                this.scalarStruct = Objects.requireNonNull(source);
                this.structFields = Map.copyOf(target.recordMembers());
                if (structFields.isEmpty() || structFields.size() > ReadonlyShapeProjectionV1.MAX_FIELDS
                        || source.size() > ReadonlyShapeProjectionV1.MAX_FIELDS) {
                    throw new IllegalArgumentException("readonly scalar struct shape exceeds verified bounds");
                }
                for (String field : structFields.keySet()) checkedStructField(field);
            }

            private Object checkedStructField(String name) {
                Ast.TypeRef type = structFields.get(name);
                if (type == null || !scalarStruct.containsKey(name)
                        || !type.arguments().isEmpty() || type.isBorrow()) {
                    throw new IllegalArgumentException("unknown or unsupported readonly struct field");
                }
                Object value = scalarStruct.get(name);
                boolean valid = switch (type.name()) {
                    case "int" -> value instanceof Long || value instanceof Integer;
                    case "bool" -> value instanceof Boolean;
                    case "String", "string" -> value instanceof String;
                    default -> false;
                };
                if (!valid) throw new IllegalArgumentException("readonly struct field lacks a checked scalar value");
                return value;
            }

            private Object read(String name) {
                if (scalarStruct != null) {
                    if (!active || structOwner.linkedCodeImage != image
                            || image.program() != structOwner.program
                            || image.checkedLayoutGeneration() != structEpoch) {
                        throw new IllegalStateException("readonly structural loan expired or code-image layout changed");
                    }
                    return checkedStructField(name);
                }
                if (!active || source.owner.linkedCodeImage != image
                        || image.checkedLayoutGeneration() != witness.layoutEpoch()) {
                    throw new IllegalStateException(
                            "readonly structural loan expired or code-image layout changed");
                }
                ReadonlyShapeProjectionV1.FieldWitness field = witness.field(name);
                int slot = field.sourceSlot();
                if (slot < 0 || slot >= source.fields.size()) {
                    throw new IllegalStateException("readonly structural source field offset invalid");
                }
                int offset = 0;
                for (var entry : source.fields.entrySet()) {
                    if (offset++ != slot) continue;
                    if (!entry.getKey().equals(name)) {
                        throw new IllegalStateException(
                                "readonly structural actual-source field layout mismatch");
                    }
                    Object result = entry.getValue();
                    if (!(result instanceof Long || result instanceof Integer)) {
                        throw new IllegalStateException(
                                "readonly structural int field is not a checked i64 scalar");
                    }
                    return result;
                }
                throw new IllegalStateException("verified source field offset disappeared");
            }

            private void revoke() { active = false; }
        }

        private int checkedSourceClassOrdinal(Ast.ClassDecl klass) {
            Set<Ast.ClassDecl> seen =
                    java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            int id = 0;
            for (Ast.ClassDecl candidate : classes.values()) {
                if (!seen.add(candidate)) continue;
                if (id == Integer.MAX_VALUE) {
                    throw new IllegalStateException("code image contains too many nominal classes");
                }
                ++id;
                if (candidate == klass) return id;
            }
            throw new IllegalStateException("source class absent from its linked code image");
        }

        /**
         * Native anonymous rows and all-field-only structural interfaces
         * share the same small readonly source-verified projection. Richer
         * method contracts continue down their existing checked dispatch
         * path; this first-stage ABI deliberately does not emulate methods.
         */
        private Ast.TypeRef checkedReadonlyShapeTarget(Ast.Param param) {
            if (param.type().isReadonlyRecordType()) return param.type();
            if (!param.structural() || !param.type().arguments().isEmpty()) {
                return null;
            }
            Ast.InterfaceDecl contract = findInterface(param.type().name());
            if (contract == null || !contract.parents().isEmpty()
                    || !contract.genericParameters().isEmpty()
                    || contract.members().isEmpty()
                    || contract.members().size() > ReadonlyShapeProjectionV1.MAX_FIELDS) {
                return null;
            }
            LinkedHashMap<String, Ast.TypeRef> required = new LinkedHashMap<>();
            for (Ast.InterfaceMember member : contract.members()) {
                if (!(member instanceof Ast.InterfaceFieldDecl field)
                        || field.bindingKind() == Ast.BindingKind.LET
                        || !field.type().name().equals("int")
                        || !field.type().arguments().isEmpty()
                        || required.putIfAbsent(field.name(), field.type()) != null) {
                    return null;
                }
            }
            return Ast.TypeRef.readonlyRecordType(required);
        }

        private ReadonlyShapeLoan checkedReadonlyShapeLoan(
                OresObject source, Ast.TypeRef target, Env callFrame) {
            Evaluator owner = source.owner;
            SharedCodeImageStore.CodeImage image = owner.linkedCodeImage;
            if (image == null || image.program() != owner.program
                    || source.klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalStateException(
                        "structural loan requires a live verified ordinary class");
            }
            // Only runtime-owned linked type metadata supplies the source
            // nominal identity, real class declaration order and epoch.
            ReadonlyShapeProjectionV1.Plan proof =
                    ReadonlyShapeProjectionV1.proveCheckedClass(
                            source.klass, target, owner.checkedSourceClassOrdinal(source.klass),
                            image.checkedLayoutGeneration(), callFrame.scopeEpoch());
            if (source.fields.size() != source.klass.fields().size()) {
                throw new IllegalStateException(
                        "runtime class field layout differs from checked declaration");
            }
            int index = 0;
            for (Ast.FieldDecl field : source.klass.fields()) {
                String actualName = null;
                int offset = 0;
                for (String key : source.fields.keySet()) {
                    if (offset++ == index) { actualName = key; break; }
                }
                if (!field.name().equals(actualName)) {
                    throw new IllegalStateException(
                            "runtime class slot order differs from checked declaration");
                }
                ++index;
            }
            return new ReadonlyShapeLoan(source, proof, image);
        }

        private void bindCallableArguments(
                Env env,
                List<Ast.Param> parameters,
                List<?> args,
                String label) {
            bindCallableArguments(env, parameters, args, label, false);
        }

        private void bindSyncReadonlyShapeArguments(
                Env env,
                List<Ast.Param> parameters,
                List<?> args,
                String label) {
            // Binding can reject after the first shape loan was minted
            // (for example, a later malformed argument). Make admission
            // failure-atomic: no live borrow may survive partial binding.
            try {
                bindCallableArguments(env, parameters, args, label, true);
            } catch (RuntimeException | Error failure) {
                env.revokeReadonlyShapeLoans();
                throw failure;
            }
        }

        private void bindCallableArguments(
                Env env,
                List<Ast.Param> parameters,
                List<?> args,
                String label,
                boolean permitScopedReadonlyShape) {
            if (parameters.size() != args.size()) {
                throw new IllegalArgumentException(
                        label + " argument arity mismatch: expected "
                                + parameters.size() + ", got " + args.size());
            }

            ArrayList<Object> tuple = new ArrayList<>(args.size());
            for (int i = 0; i < parameters.size(); i++) {
                Ast.Param param = parameters.get(i);
                Object value = admitDeclaredValue(param.type(), args.get(i));
                Ast.TypeRef readonlyTarget = checkedReadonlyShapeTarget(param);
                if (readonlyTarget != null) {
                    if (!permitScopedReadonlyShape || param.mutable()) {
                        throw new IllegalArgumentException(
                                "readonly structural parameters require a verified synchronous, immutable call");
                    }
                    ReadonlyShapeLoan loan;
                    if (value instanceof OresObject source) {
                        loan = source.owner.checkedReadonlyShapeLoan(source, readonlyTarget, env);
                    } else if (value instanceof MutableStructValue source && param.structural()) {
                        loan = new ReadonlyShapeLoan(source, readonlyTarget, this);
                    } else if (value instanceof ReadonlyRecordValue source
                            && (param.structural() || param.type().isReadonlyRecordType())) {
                        // Declared readonly records use the same scoped, generation-checked loan.
                        loan = new ReadonlyShapeLoan(source, readonlyTarget, this);
                    } else {
                        throw new IllegalArgumentException(
                                "readonly class shape cannot be forged or reborrowed from an unknown value");
                    }
                    env.registerReadonlyShapeLoan(loan);
                    value = loan;
                }
                tuple.add(value);
                env.define(
                        param.name(),
                        value,
                        param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL,
                        readonlyTarget != null ? null : staticClassView(param.type()));
            }
            env.define(
                    "arguments",
                    java.util.Collections.unmodifiableList(tuple),
                    Ast.BindingKind.CONST);
        }

        private Object callFunction(Ast.FunctionDecl fn, List<?> args) {
            return invoke(functionInvocation(fn, args));
        }


        @FunctionalInterface
        private interface SourceValueCont {
            void accept(SourceTask task, Object value, Throwable failure);
        }

        @FunctionalInterface
        private interface SourceArgsCont {
            void accept(SourceTask task, List<Object> values, Throwable failure);
        }

        @FunctionalInterface
        private interface SourceFlowCont {
            void accept(SourceTask task, SourceFlow flow);
        }

        private enum SourceFlowKind {
            NORMAL, RETURN, BREAK, CONTINUE, THROW
        }

        private record SourceFlow(
                SourceFlowKind kind,
                Object value,
                Throwable failure) {
            private static SourceFlow normal() {
                return new SourceFlow(SourceFlowKind.NORMAL, null, null);
            }

            private static SourceFlow returning(Object value) {
                return new SourceFlow(SourceFlowKind.RETURN, value, null);
            }

            private static SourceFlow breaking() {
                return new SourceFlow(SourceFlowKind.BREAK, null, null);
            }

            private static SourceFlow continuing() {
                return new SourceFlow(SourceFlowKind.CONTINUE, null, null);
            }

            private static SourceFlow throwing(Throwable failure) {
                return new SourceFlow(
                        SourceFlowKind.THROW,
                        null,
                        Objects.requireNonNull(failure, "failure"));
            }
        }

        /**
         * A heap-owned source execution frame. It contains no suspended Java
         * interpreter stack: when a source operation becomes pending, the
         * current continuation is stored here and OresScheduler.Task returns
         * Await to unwind the carrier completely.
         */
        @FunctionalInterface
        private interface SourceCleanupAction {
            void unwind(SourceTask task, SourceFlowCont continuation);
        }

        /** Lexically registered, once-disarmed source cleanup capability. */
        private static final class SourceCleanupFrame {
            private final SourceCleanupAction action;
            private boolean disarmed;

            private SourceCleanupFrame(SourceCleanupAction action) {
                this.action = Objects.requireNonNull(action, "action");
            }
        }

        private final class SourceTask implements OresScheduler.CleanupAwareTask<Object> {
            // Task-local context captured from the turn that created this
            // task (parent task or awaited caller), re-installed every turn.
            private dev.oreslang.runtime.TaskContext taskContext =
                    dev.oreslang.runtime.TaskContext.current();
            // The trampoline prevents recursive loop iterations from retaining
            // interpreter Java frames until a quantum is exhausted.
            // The reduction counter and clock belong to the heap-owned
            // task, never to the carrier thread or a per-resume stack.
            private final SourceCooperationQuantum cooperationQuantum =
                    context.newSourceCooperationQuantum();

            private SourceValueCont pendingLoopContinuation;
            private Env pendingLoopGuardEnv;
            // Immediately completed source calls/arguments and ordinary statement
            // progression may synchronously invoke their next callback. Retain
            // those callbacks on this heap-owned task instead of nesting Java
            // interpreter/control-plane frames without a bound.
            private static final int MAX_IMMEDIATE_SOURCE_CALLBACKS = 16_384;
            private static final int MAX_IMMEDIATE_SOURCE_DELIVERIES = 1_000_000;
            private final ArrayDeque<Runnable> immediateSourceCallbacks = new ArrayDeque<>();
            private boolean drainingImmediateSourceCallbacks;
            private final Ast.FunctionDecl function;
            private final Ast.MethodDecl method;
            private final OresObject receiver;
            private final List<Ast.Stmt> blockBody;
            private final boolean blockAllowsValueReturn;
            private final List<?> arguments;
            private final TaskLaunchAuthority taskLaunchAuthority;
            private Env initialBlockEnv;
            private CountedGuestPlan countedGuestPlan;
            /** Independent Task launch authority is one-shot even if a scheduler mis-dispatches it. */
            private boolean taskLaunchConsumed;

            // Direct suspends calls share this Task's continuation and identity.
            // Bound same-turn nesting before a real await; no host stack overflow.
            private static final int MAX_INLINE_SUSPENDS_DEPTH = 64;
            private int inlineSuspendsDepth;

            private SourceValueCont awaitingContinuation;
            // Heap-owned cancellation unwind state survives suspension and
            // never exposes the internal cancellation marker to catch/trap.
            private final ArrayDeque<SourceCleanupFrame> activeCleanup =
                    new ArrayDeque<>();
            private boolean cancellationUnwinding;
            private boolean drainingCancellationCleanup;
            private boolean cancellationCleanupNeedsAdvance;
            private java.util.concurrent.CancellationException cancellationCause;
            private Throwable fatalCleanupFailure;
            private OresScheduler.Step<Object> nextStep;

            private void dispatchImmediateSourceCallback(Runnable callback) {
                Objects.requireNonNull(callback, "source continuation");
                if (nextStep != null) {
                    throw new IllegalStateException(
                            "source callback scheduled after terminal Await/Done");
                }
                if (immediateSourceCallbacks.size() >= MAX_IMMEDIATE_SOURCE_CALLBACKS) {
                    throw new IllegalStateException(
                            "source callback queue budget exceeded");
                }
                immediateSourceCallbacks.addLast(callback);
                if (drainingImmediateSourceCallbacks) return;
                drainingImmediateSourceCallbacks = true;
                int delivered = 0;
                try {
                    while (!immediateSourceCallbacks.isEmpty()) {
                        if (nextStep != null) {
                            throw new IllegalStateException(
                                    "source callback crossed terminal Await/Done");
                        }
                        if (++delivered > MAX_IMMEDIATE_SOURCE_DELIVERIES) {
                            throw new IllegalStateException(
                                    "source callback dispatch budget exceeded");
                        }
                        immediateSourceCallbacks.removeFirst().run();
                    }
                } catch (RuntimeException | Error failed) {
                    // A failed callback never leaks into the next physical
                    // resume turn; a single task owns the entire pump.
                    immediateSourceCallbacks.clear();
                    throw failed;
                } finally {
                    drainingImmediateSourceCallbacks = false;
                }
            }

            private SourceTask(
                    Ast.FunctionDecl function,
                    List<?> arguments) {
                this.function = Objects.requireNonNull(function, "function");
                this.method = null;
                this.receiver = null;
                this.blockBody = null;
                this.blockAllowsValueReturn = false;
                this.arguments = List.copyOf(arguments);
                this.taskLaunchAuthority = null;
            }

            private SourceTask(
                    Ast.MethodDecl method,
                    OresObject receiver,
                    List<?> arguments) {
                this.function = null;
                this.method = Objects.requireNonNull(method, "method");
                this.receiver = receiver;
                this.blockBody = null;
                this.blockAllowsValueReturn = false;
                this.arguments = List.copyOf(arguments);
                this.taskLaunchAuthority = null;
            }

            private SourceTask(
                    List<Ast.Stmt> blockBody,
                    boolean blockAllowsValueReturn,
                    TaskLaunchAuthority taskLaunchAuthority) {
                this.function = null;
                this.method = null;
                this.receiver = null;
                this.blockBody = List.copyOf(
                        Objects.requireNonNull(blockBody, "blockBody"));
                this.blockAllowsValueReturn = blockAllowsValueReturn;
                this.arguments = List.of();
                this.taskLaunchAuthority = Objects.requireNonNull(
                        taskLaunchAuthority, "source Task launch authority");
            }

            // Logical stack position of this heap-held frame (spec ch. 25):
            // a call-launched task continues its caller's stack at the depth
            // charged at launch; a `task {}` block starts a new stack at 0.
            private int logicalDepth;
            private int logicalQuota = dev.oreslang.runtime.LogicalStackQuota.heapFrames();
            // Routines active in the logical caller. The thread-local state is
            // released when the launching invoke returns its future, so a
            // call-launched task must carry it to keep routines non-reentrant.
            private Set<Ast.FunctionDecl> routineAncestry = Set.of();
            private Ast.Expr pendingTailReturn;

            @Override
            public OresScheduler.Step<Object> resume(
                    OresScheduler.Resume resume)
                    throws Exception {
                dev.oreslang.runtime.TaskContext previousContext =
                        dev.oreslang.runtime.TaskContext.install(taskContext);
                dev.oreslang.runtime.LogicalStackQuota.HeapTurn heapTurn =
                        dev.oreslang.runtime.LogicalStackQuota.enterHeapTurn(logicalDepth, logicalQuota);
                RoutineFrameState previousRoutines = ACTIVE_ROUTINES.get();
                if (routineAncestry.isEmpty()) ACTIVE_ROUTINES.remove();
                else ACTIVE_ROUTINES.set(RoutineFrameState.inheriting(routineAncestry));
                try {
                    return resumeTurn(resume);
                } finally {
                    if (previousRoutines == null) ACTIVE_ROUTINES.remove();
                    else ACTIVE_ROUTINES.set(previousRoutines);
                    dev.oreslang.runtime.LogicalStackQuota.exitHeapTurn(heapTurn);
                    // Bindings entered/exited during this turn stay with the task.
                    taskContext = dev.oreslang.runtime.TaskContext.current();
                    dev.oreslang.runtime.TaskContext.install(previousContext);
                }
            }

            private OresScheduler.Step<Object> resumeTurn(
                    OresScheduler.Resume resume)
                    throws Exception {
                try {
                    return resumeSource(resume);
                } catch (RuntimeException failure) {
                    awaitingContinuation = null;
                    pendingLoopContinuation = null;
                    pendingLoopGuardEnv = null;
                    nextStep = null;
                    immediateSourceCallbacks.clear();
                    initialBlockEnv = null;
                    // Preserve control/authority failures even when a future
                    // or resumed continuation wraps the original exception.
                    // Async trap may settle Err only from the terminal SourceFlow
                    // after cleanup, not from an unexpected evaluator exception.
                    if (!cancellationUnwinding && function != null
                            && function.trapped() && !function.async()
                            && isTrappableFailure(failure)) {
                        return OresScheduler.done(trapErr(failure));
                    }
                    throw dev.oreslang.runtime.SourceBoundaryTrace.record(failure, codeUnitId,
                            function != null ? function.name() : method != null ? method.name() : "<block>",
                            resume.initial() ? "source task" : "resumed source task");
                }
            }

            private void validateTaskLaunchAuthority() {
                if (taskLaunchAuthority == null
                        || taskLaunchAuthority.ownershipCheckEpoch()
                                != taskAdmissionEpoch
                        || taskLaunchAuthority.launchId() <= 0
                        || taskLaunchAuthority.parentScopeEpoch() <= 0
                        || taskLaunchAuthority.domain()
                                != Ast.ExecutionDomain.CPU) {
                    throw new IllegalStateException(
                            "source Task resumed with stale or invalid launch authority");
                }
            }

            private OresScheduler.Step<Object> resumeSource(OresScheduler.Resume resume) {
                // An await starts a new physical dispatch quantum. Neither an
                // await nor generator yield is counted as a cooperate handoff.
                cooperationQuantum.beginDispatch();
                nextStep = null;

                // Revalidate immutable launch identity on every physical child
                // dispatch. This is deliberately independent of scheduler trust:
                // a malformed/replayed Resume must never turn a stale source
                // Task into executable authority.
                if (blockBody != null) {
                    validateTaskLaunchAuthority();
                }

                if (resume.initial()) {
                    Env params;
                    if (blockBody != null) {
                        if (taskLaunchConsumed) {
                            throw new IllegalStateException(
                                    "source Task launch authority was replayed");
                        }
                        taskLaunchConsumed = true;
                        params = initialBlockEnv != null
                                ? initialBlockEnv
                                : new Env(null);
                    } else {
                        params = new Env(
                                null,
                                function != null && function.nonLexical(),
                                function != null
                                        ? null
                                        : declaringClass(method),
                                null,
                                function == null
                                        ? null
                                        : declarationModules.get(function));

                        if (receiver != null) {
                            params.instanceMethodOwner = declaringClass(method);
                            params.define(
                                    "self",
                                    receiver,
                                    Ast.BindingKind.VAL,
                                    declaringClass(method));
                        }

                        List<Ast.Param> parameters =
                                function != null
                                        ? function.parameters()
                                        : method.parameters();
                        bindCallableArguments(
                                params,
                                parameters,
                                arguments,
                                function != null
                                        ? "function " + function.name()
                                        : "method " + method.name());
                    }

                    List<Ast.Stmt> body =
                            blockBody != null
                                    ? blockBody
                                    : function != null
                                            ? function.body()
                                            : method.body();

                    if (countedGuestPlan != null) {
                        runCountedGuest(this, countedGuestPlan, params);
                    } else {
                        runCallableBlock(this, function, body, params, this::finishSourceFlow);
                    }
                } else if (!cancellationUnwinding
                        && resume.failure() instanceof java.util.concurrent.CancellationException
                        && OresScheduler.cancellationCleanupTurn()) {
                    // Only the scheduler's authenticated cleanup dispatch
                    // may switch a source Task into terminal unwind. Do not
                    // forward this into an expression/guest catch callback.
                    cancellationUnwinding = true;
                    cancellationCause =
                            (java.util.concurrent.CancellationException) resume.failure();
                    awaitingContinuation = null;
                    pendingLoopContinuation = null;
                    pendingLoopGuardEnv = null;
                    immediateSourceCallbacks.clear();
                    unwindCancelledSource();
                } else {
                    SourceValueCont continuation = awaitingContinuation;
                    awaitingContinuation = null;
                    if (continuation == null) {
                        throw new IllegalStateException(
                                "source task resumed without a pending source continuation");
                    }
                    continuation.accept(
                            this,
                            resume.value(),
                            resume.failure());
                }

                // Finish each source loop back-edge iteratively. The unexecuted
                // callback becomes a heap-owned Cooperate continuation once the
                // soft quantum expires, with no side effects replayed.
                drainLoopContinuations();
                if (nextStep == null) {
                    throw new IllegalStateException(
                            "source continuation produced neither Await nor Done");
                }

                OresScheduler.Step<Object> result = nextStep;
                nextStep = null;
                return result;
            }

            private SourceCleanupFrame registerSourceCleanup(SourceCleanupAction action) {
                SourceCleanupFrame frame = new SourceCleanupFrame(action);
                activeCleanup.addLast(frame);
                return frame;
            }

            private void disarmSourceCleanup(SourceCleanupFrame frame) {
                if (frame.disarmed) return;
                frame.disarmed = true;
                // A frame completed on the owning Task turn. Removing it by
                // identity allows ordinary nested finally to unwind itself
                // without accidentally removing its parent's frame.
                if (!activeCleanup.removeLastOccurrence(frame)) {
                    if (!cancellationUnwinding) {
                        throw new IllegalStateException("source cleanup frame lost");
                    }
                }
            }

            private void noteCancelledCleanupFailure(Throwable failed) {
                if (failed == cancellationCause) return;
                if (fatalCleanupFailure == null && (failed instanceof Error
                        || failed instanceof dev.oreslang.runtime.UntrappableTaskFailure
                        || failed instanceof java.util.concurrent.RejectedExecutionException)) {
                    fatalCleanupFailure = failed;
                }
                if (cancellationCause != null
                        && cancellationCause.getSuppressed().length < 64) {
                    cancellationCause.addSuppressed(failed);
                }
            }

            private void unwindCancelledSource() {
                if (drainingCancellationCleanup) {
                    // An immediately settled defer may complete synchronously.
                    // Retain its advance request rather than recursively
                    // consuming the next heap frame on the same Java stack.
                    cancellationCleanupNeedsAdvance = true;
                    return;
                }
                drainingCancellationCleanup = true;
                try {
                    do {
                        cancellationCleanupNeedsAdvance = false;
                        while (!activeCleanup.isEmpty()
                                && activeCleanup.peekLast().disarmed) {
                            activeCleanup.removeLast();
                        }
                        SourceCleanupFrame frame = activeCleanup.pollLast();
                        if (frame == null) {
                            // The scheduler publishes cancellation only after
                            // this entire cleanup turn physically unwinds.
                            if (fatalCleanupFailure instanceof Error fatal) throw fatal;
                            if (fatalCleanupFailure instanceof RuntimeException fatal)
                                throw fatal;
                            done(null);
                            return;
                        }
                        frame.disarmed = true;
                        boolean[] delivered = { false };
                        try {
                            frame.action.unwind(this, (t, flow) -> {
                                if (delivered[0]) {
                                    throw new IllegalStateException(
                                            "source cleanup frame delivered twice");
                                }
                                delivered[0] = true;
                                if (flow.kind() == SourceFlowKind.THROW
                                        && flow.failure() != cancellationCause) {
                                    noteCancelledCleanupFailure(flow.failure());
                                }
                                t.unwindCancelledSource();
                            });
                        } catch (RuntimeException | Error failed) {
                            if (delivered[0]) throw failed;
                            noteCancelledCleanupFailure(failed);
                            cancellationCleanupNeedsAdvance = true;
                        }
                        // A suspended deferred Future owns the continuation
                        // until its next scheduler dispatch; no busy waiting.
                    } while (cancellationCleanupNeedsAdvance && nextStep == null);
                } finally {
                    drainingCancellationCleanup = false;
                }
            }

            private void scheduleLoopContinuation(
                    Env guardEnv,
                    SourceValueCont continuation) {
                Objects.requireNonNull(guardEnv, "guardEnv");
                Objects.requireNonNull(continuation, "continuation");
                if (pendingLoopContinuation != null || nextStep != null) {
                    throw new IllegalStateException(
                            "source task attempted overlapping loop continuations");
                }
                pendingLoopGuardEnv = guardEnv;
                pendingLoopContinuation = continuation;
            }

            private void drainLoopContinuations() {
                // Post-commit continuations retain all lexical state. Never
                // attempt to suspend arbitrary Java/Truffle stack frames.
                final boolean untrusted = ActorRuntime.currentActorKind()
                        == ActorRuntime.ActorKind.UNTRUSTED;
                while (nextStep == null && pendingLoopContinuation != null) {
                    SourceValueCont next = pendingLoopContinuation;
                    Env guardEnv = pendingLoopGuardEnv;
                    pendingLoopContinuation = null;
                    pendingLoopGuardEnv = null;

                    // Cheap 64-bit counter / mask on every trusted backedge.
                    // For UNTRUSTED, fuel is still charged on *every* backedge,
                    // and implicit cooperation stays disabled pending quota
                    // continuity and revocation conformance.
                    boolean checkDue = cooperationQuantum.completedBackedgeNeedsCheck();
                    // A poll can latch a request while a guard forbids yielding.
                    // Service it at the first subsequent safe committed backedge,
                    // even off the 128-edge poll cadence. No extra clock sample.
                    boolean deferredDue = !untrusted
                            && cooperationQuantum.hasPendingHandoff()
                            && !guardEnv.hasLiveMutexGuards();
                    if (untrusted || checkDue || deferredDue) {
                        context.schedulerSafepoint();
                        // Poll under a guard only to record debt; the guard
                        // still prohibits publishing the actual handoff.
                        if (!untrusted) {
                            boolean requested = deferredDue || (checkDue
                                    && cooperationQuantum.shouldCooperateAtCheck(
                                            context.watchdogPreemptionRequested()));
                            if (requested && !guardEnv.hasLiveMutexGuards()) {
                                context.recordSourceLoopCooperate();
                                cooperate(next);
                                return;
                            }
                        }
                    }
                    next.accept(this, null, null);
                }
            }

            private void suspend(
                    OresFuture<?> future,
                    SourceValueCont continuation) {
                Objects.requireNonNull(future, "future");
                Objects.requireNonNull(continuation, "continuation");
                if (nextStep != null) {
                    throw new IllegalStateException(
                            "source continuation attempted two terminal steps in one turn");
                }
                awaitingContinuation = continuation;
                nextStep = OresScheduler.await(future);
            }

            private void cooperate(SourceValueCont continuation) {
                Objects.requireNonNull(continuation, "continuation");
                if (nextStep != null) {
                    throw new IllegalStateException(
                            "source continuation attempted two terminal steps in one turn");
                }
                awaitingContinuation = continuation;
                nextStep = OresScheduler.cooperate();
                cooperationQuantum.recordedCooperate();
            }

            private void done(Object value) {
                if (nextStep != null) {
                    throw new IllegalStateException(
                            "source continuation attempted two terminal steps in one turn");
                }
                nextStep = OresScheduler.done(value);
            }

            private void finishSourceFlow(
                    SourceTask task,
                    SourceFlow flow) {
                if (blockBody != null) {
                    switch (flow.kind()) {
                        case NORMAL -> done(null);
                        case RETURN -> {
                            if (!blockAllowsValueReturn && flow.value() != null) {
                                throw new IllegalStateException(
                                        "detached source continuation cannot return a value");
                            }
                            done(flow.value());
                        }
                        case THROW -> throw sourceFailure(flow.failure());
                        case BREAK, CONTINUE ->
                                throw new IllegalStateException(
                                        "loop control crossed a source continuation boundary");
                    }
                    return;
                }

                switch (flow.kind()) {
                    case NORMAL -> done(shapeSourceReturn(null, null));
                    case RETURN -> done(shapeSourceReturn(flow.value(), null));
                    case THROW -> {
                        if (function != null && function.trapped() && function.async()) {
                            Throwable failure = flow.failure();
                            // A failed checked cast is raised by the evaluator itself, with
                            // no cause and suppression disabled, so it hides nothing.
                            boolean failedCast = failure instanceof OresCastError
                                    && !cancellationUnwinding && activeCleanup.isEmpty();
                            if (failedCast || dev.oreslang.runtime.AsyncTrapAdmission.accepts(
                                    failure, cancellationUnwinding, activeCleanup.isEmpty())) {
                                done(trapErr(failure));
                            } else {
                                // Preserve wrapper/suppression information. A
                                // general unwrap here could erase terminal causes.
                                if (failure instanceof RuntimeException runtime) throw runtime;
                                if (failure instanceof Error error) throw error;
                                throw new RuntimeException(failure);
                            }
                        } else {
                            throw sourceFailure(flow.failure());
                        }
                    }
                    case BREAK, CONTINUE ->
                            throw new IllegalStateException(
                                    "loop control crossed a source function boundary");
                }
            }

            private Object shapeSourceReturn(
                    Object value,
                    Throwable ignored) {
                Ast.TypeRef returnType =
                        function != null ? function.returnType() : method.returnType();
                String label =
                        function != null
                                ? "function " + function.name()
                                : "method " + method.name();
                if (function != null && function.trapped() && function.async()
                        && (cancellationUnwinding || !activeCleanup.isEmpty())) {
                    throw new IllegalStateException(
                            "async trap attempted success before physical cleanup");
                }
                Object shaped = shapeReturnedValue(returnType, value, label);
                return function != null && function.trapped()
                        ? trapOk(shaped) : shaped;
            }
        }

        private RuntimeException sourceFailure(Throwable failure) {
            Throwable unwrapped = OresFuture.unwrap(
                    Objects.requireNonNull(failure, "failure"));
            if (unwrapped instanceof RuntimeException runtime) {
                return runtime;
            }
            if (unwrapped instanceof Error error) {
                throw error;
            }
            return new RuntimeException(unwrapped);
        }

        private record TaskLaunchAuthority(
                long launchId,
                long ownershipCheckEpoch,
                long parentScopeEpoch,
                Ast.ExecutionDomain domain) {
            private TaskLaunchAuthority {
                if (launchId <= 0
                        || ownershipCheckEpoch <= 0
                        || parentScopeEpoch <= 0) {
                    throw new IllegalArgumentException(
                            "Task launch authority identities must be positive");
                }
                Objects.requireNonNull(domain, "Task launch execution domain");
            }
        }

        private long allocateTaskLaunchId() {
            long launchId = nextTaskLaunchId.incrementAndGet();
            if (launchId <= 0) {
                throw new IllegalStateException(
                        "source Task launch identity space exhausted");
            }
            return launchId;
        }

        /**
         * A source call that runs as a continuation is still one frame of
         * the caller's logical stack: charge it before the task exists, so
         * unbounded recursion fails with LogicalStackOverflowException at
         * the quota instead of exhausting the heap.
         */
        private void chargeHeapCallFrame(SourceTask task) {
            task.logicalQuota = dev.oreslang.runtime.LogicalStackQuota.heapCallQuota();
            task.logicalDepth = dev.oreslang.runtime.LogicalStackQuota.chargeHeapCall();
            boolean detached = task.function != null ? task.function.async()
                    : task.method != null && task.method.async();
            RoutineFrameState callers = ACTIVE_ROUTINES.get();
            if (!detached && callers != null && !callers.active.isEmpty()) {
                Set<Ast.FunctionDecl> ancestry =
                        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                ancestry.addAll(callers.active.keySet());
                task.routineAncestry = ancestry;
            }
        }

        private OresFuture<Object> startSourceFunctionTask(
                Ast.FunctionDecl function,
                List<?> arguments) {
            SourceTask task = new SourceTask(function, arguments);
            chargeHeapCallFrame(task);
            OresFuture<Object> future;
            if (ActorRuntime.inActorExecution()) {
                future = context.actors().startActorTask(task);
                context.actors().ownCurrentActorFuture(future);
            } else {
                OresScheduler current = OresScheduler.current();
                future = (current != null
                        ? current
                        : context.vm().rootScheduler()).start(task);
            }
            return future;
        }

        private record CountedGuestArm(String source, Ast.ChannelOperation operation,
                String binding, Ast.BindingKind bindingKind, Ast.Expr projection) {}
        private record CountedGuestPlan(int count, Ast.SelectPolicy policy,
                List<CountedGuestArm> arms) {}

        // Each plan is recovered from the same checked synthetic body that
        // establishes source type, ownership, capture identity and projection.
        private List<CountedGuestArm> checkedCountedGuestRound(Ast.SelectStmt select,
                boolean dynamic) {
            if (select.arms().isEmpty() || select.arms().size() > 8
                    || select.policy() == Ast.SelectPolicy.RANDOM)
                throw new IllegalStateException("invalid checked counted round");
            List<CountedGuestArm> arms = new ArrayList<>();
            for (var arm : select.arms()) {
                if (!(arm.channel() instanceof Ast.NameExpr source)
                        || (arm.operation() != Ast.ChannelOperation.READ
                            && arm.operation() != Ast.ChannelOperation.AWAIT)
                        || !Ast.TypeRef.simple("int").equals(arm.bindingType())
                        || arm.bindingName() == null || arm.mutableReferent()
                        || arm.body().size() != 1
                        || !(arm.body().getFirst() instanceof Ast.ExprStmt stmt))
                    throw new IllegalStateException("invalid checked counted arm");
                Ast.Expr projection;
                if (dynamic) {
                    if (!(stmt.expression() instanceof Ast.CallExpr call)
                            || !(call.callee() instanceof Ast.MemberExpr member)
                            || !member.member().equals("add")
                            || call.arguments().size() != 1)
                        throw new IllegalStateException("invalid checked counted projection");
                    projection = call.arguments().getFirst();
                } else {
                    if (!(stmt.expression() instanceof Ast.AssignExpr assignment))
                        throw new IllegalStateException("invalid checked counted projection");
                    projection = assignment.value();
                }
                arms.add(new CountedGuestArm(source.name(), arm.operation(), arm.bindingName(),
                        arm.bindingKind(), projection));
            }
            return List.copyOf(arms);
        }

        private CountedGuestPlan checkedCountedGuestPlan(List<Ast.Stmt> body, Long dynamicCount) {
            if (dynamicCount != null) {
                if (body.size() != 4 || !(body.get(2) instanceof Ast.LoopStmt loop)
                        || loop.body().size() != 2
                        || !(loop.body().get(1) instanceof Ast.SelectStmt select))
                    throw new IllegalStateException("invalid checked counted loop");
                return new CountedGuestPlan(dynamicCount.intValue(), select.policy(),
                        checkedCountedGuestRound(select, true));
            }
            int count = (body.size() - 1) / 2;
            if (count < 1 || count > 16 || body.size() != count * 2 + 1)
                throw new IllegalStateException("invalid checked counted body");
            CountedGuestPlan plan = null;
            for (int i = 0; i < count; i++) {
                if (!(body.get(i * 2 + 1) instanceof Ast.SelectStmt select))
                    throw new IllegalStateException("invalid checked counted round");
                var round = new CountedGuestPlan(count, select.policy(),
                        checkedCountedGuestRound(select, false));
                if (plan == null) plan = round;
                else if (!plan.equals(round))
                    throw new IllegalStateException("counted rounds changed checked source/projection");
            }
            return plan;
        }

        private void runCountedGuest(SourceTask task, CountedGuestPlan plan, Env params) {
            List<ChannelRuntime.SelectCase> cases = new ArrayList<>();
            List<java.util.function.LongUnaryOperator> projectors = new ArrayList<>();
            for (var arm : plan.arms()) {
                Object source = params.lookup(arm.source());
                if (arm.operation() == Ast.ChannelOperation.READ) {
                    cases.add(ChannelRuntime.read(requireChannel(source, "counted select")));
                } else if (source instanceof OresFuture<?> future) {
                    cases.add(ChannelRuntime.await(future));
                } else {
                    throw new IllegalStateException("counted select requires checked Future<int>");
                }
                projectors.add(number -> {
                    Env armEnv = new Env(params);
                    armEnv.define(arm.binding(), number, arm.bindingKind());
                    Object value = eval(arm.projection(), armEnv);
                    if (!(value instanceof Long projected))
                        throw new IllegalStateException("counted projection produced non-i64");
                    return projected;
                });
            }
            var cursor = new CountedTaskSelection(plan.count(), cases,
                    runtimeSelectPolicy(plan.policy()), projectors);
            runCountedGuestRound(task, cursor);
        }

        private void runCountedGuestRound(SourceTask task, CountedTaskSelection cursor) {
            // Each scheduler resume follows the physical drain; even a ready
            // source uses an ordinary scheduler Await, never a producer callback.
            task.suspend(cursor.begin(), (owner, ignored, failure) -> {
                if (failure != null) throw sourceFailure(failure);
                if (cursor.retire()) {
                    var result = new NativeAttoSequence("Array");
                    result.addAll(cursor.result());
                    owner.done(result);
                } else {
                    runCountedGuestRound(owner, cursor);
                }
            });
        }

        private OresFuture<Object> startSourceBlockTask(
                Ast.TaskExpr taskExpr,
                Env env) {
            if (env.hasLiveMutexGuards()) {
                throw new IllegalStateException(
                        "cannot launch task while holding a live MutexGuard");
            }

            // Execution authority comes from the exact TaskExpr admitted by
            // OwnershipChecker after the whole program passed. Re-parsed or
            // optimizer-cloned nodes have no admission and fail closed.
            Ast.TaskCaptureAdmission admission =
                    Ast.CheckedTaskCaptures.require(
                            program,
                            taskExpr,
                            taskAdmissionEpoch);
            Map<String, Ast.TaskCaptureTransfer> admitted =
                    admission.captureTransfers();
            Set<String> syntactic =
                    dev.oreslang.ast.TaskCaptureNames.referencedIn(
                            taskExpr.body());
            if (!syntactic.containsAll(admitted.keySet())) {
                throw new IllegalStateException(
                        "checked Task capture admission is inconsistent with its AST body");
            }
            // Admission is allowed to omit global/module names, but it may
            // never omit a lexical parent binding referenced by the Task.
            // This is a runtime backstop against compiler/runtime capture-set
            // drift: every free name that resolves to the parent environment
            // must carry an explicit COPY/MOVE admission.
            for (String freeName : syntactic) {
                if (!admitted.containsKey(freeName)
                        && env.lookupSlot(freeName) != null) {
                    throw new IllegalStateException(
                            "checked Task capture admission omitted lexical parent binding '"
                                    + freeName + "'");
                }
            }
            if (admission.domain() != taskExpr.domain()) {
                throw new IllegalStateException(
                        "checked Task capture admission execution domain does not match TaskExpr");
            }

            // A checked default-only select returning an i64 literal has no
            // registration, captures, effects, cleanup or continuation work.
            // Settle it at construction, as in the other ready-only profiles.
            // Never inline an arbitrary default body (including arithmetic,
            // captured scalars, calls, cancellation points or defers).
            if (taskExpr.typedDefaultSelectI64()
                    && admitted.isEmpty() && syntactic.isEmpty()
                    && taskExpr.body().size() == 1
                    && taskExpr.body().getFirst() instanceof Ast.ReturnStmt returned
                    && returned.value() instanceof Ast.LiteralExpr literal
                    && literal.value() instanceof Long scalar) {
                return SourceTaskHandles.completedWithoutWork(scalar);
            }

            Long dynamicCount = null;
            List<Ast.Stmt> taskBody = taskExpr.body();
            if (taskExpr.dynamicCountName() != null) {
                String name = taskExpr.dynamicCountName();
                if (!taskExpr.typedCountedSelectI64())
                    throw new IllegalStateException("invalid checked dynamic count admission");
                var otherCaptures = new LinkedHashMap<>(admitted);
                long number;
                if (name.equals(dev.oreslang.ast.CountedSelectCount.SNAPSHOT)) {
                    if (taskBody.size() != 5
                            || !(taskBody.getFirst() instanceof Ast.BindingStmt snapshot)
                            || snapshot.kind() != Ast.BindingKind.VAL || snapshot.mutableReferent()
                            || !snapshot.name().equals(name)
                            || !Ast.TypeRef.simple("int").equals(snapshot.declaredType()))
                        throw new IllegalStateException("invalid checked count snapshot");
                    var names = dev.oreslang.ast.CountedSelectCount.names(snapshot.initializer());
                    taskBody = List.copyOf(taskBody.subList(1, taskBody.size()));
                    var bodyReferences = dev.oreslang.ast.TaskCaptureNames.referencedIn(taskBody);
                    for (String operand : names) {
                        if (otherCaptures.get(operand) != Ast.TaskCaptureTransfer.COPY
                                || bodyReferences.contains(operand))
                            throw new IllegalStateException("invalid checked count operand admission");
                    }
                    try {
                        number = dev.oreslang.ast.CountedSelectCount.evaluate(snapshot.initializer(), operand -> {
                            Object value = env.lookup(operand);
                            if (!(value instanceof Long scalar))
                                throw new IllegalArgumentException("SelectCountInvalid");
                            return scalar;
                        });
                    } catch (ArithmeticException overflow) {
                        throw new IllegalArgumentException("SelectCountInvalid", overflow);
                    }
                    names.forEach(otherCaptures::remove);
                } else {
                    if (otherCaptures.remove(name) != Ast.TaskCaptureTransfer.COPY)
                        throw new IllegalStateException("invalid checked dynamic count admission");
                    Object countValue = env.lookup(name);
                    if (!(countValue instanceof Long scalar))
                        throw new IllegalArgumentException("SelectCountInvalid");
                    number = scalar;
                }
                if (number < 0 || number > 16)
                    throw new IllegalArgumentException("SelectCountInvalid");
                dynamicCount = number;
                if (number == 0L)
                    return SourceTaskHandles.completedWithoutWork(new NativeAttoSequence("Array"));
                admitted = otherCaptures;
            }
            if (!taskExpr.zeroCountWitnesses().isEmpty()) {
                // Checked identity and empty capture admission are required
                // before bypassing scheduler allocation. Never execute a
                // retained body, look up the witness, or create a waiter.
                if (!taskExpr.typedCountedSelectI64() || !admitted.isEmpty()
                        || !syntactic.isEmpty() || taskExpr.body().size() != 1
                        || !(taskExpr.body().getFirst() instanceof Ast.ReturnStmt ret)
                        || !(ret.value() instanceof Ast.NewExpr empty)
                        || !empty.type().equals(new Ast.TypeRef(
                                "Array", List.of(Ast.TypeRef.simple("int")), false))
                        || !empty.arguments().isEmpty())
                    throw new IllegalStateException("invalid checked zero-count selection");
                return SourceTaskHandles.completedWithoutWork(new NativeAttoSequence("Array"));
            }

            TaskLaunchAuthority launchAuthority =
                    new TaskLaunchAuthority(
                            allocateTaskLaunchId(),
                            admission.checkEpoch(),
                            env.scopeEpoch(),
                            admission.domain());
            SourceTask task =
                    new SourceTask(
                            taskBody,
                            true,
                            launchAuthority);
            if (taskExpr.typedCountedSelectI64()) {
                task.countedGuestPlan = checkedCountedGuestPlan(taskBody, dynamicCount);
            }
            Env.DetachedTaskSnapshot transfer =
                    env.detachedTaskSnapshot(
                            admitted,
                            launchAuthority.parentScopeEpoch());
            task.initialBlockEnv = transfer.environment();
            try {
                if (dynamicCount != null)
                    task.initialBlockEnv.define(taskExpr.dynamicCountName(), dynamicCount, Ast.BindingKind.CONST);
                TaskScope structuredScope = env.structuredTaskScope();
                if (structuredScope == null && env.implicitTaskScope != null) {
                    structuredScope = env.implicitTaskScope.admit();
                }
                // An actor Task must use the actor's mailbox-backed scheduler;
                // selecting the VM root scheduler here would place ordinary
                // guest work on the supervisor CONTROL workers.
                TaskHandle<Object> handle;
                if (ActorRuntime.inActorExecution()) {
                    if (structuredScope != null) {
                        throw new IllegalStateException(
                                "actor task scopes require separate lifetime/quota admission");
                    }
                    handle = context.actors().startTrackedActorTask(task);
                } else if (structuredScope != null) {
                    handle = structuredScope.startTask(task);
                } else {
                    OresScheduler current = OresScheduler.current();
                    handle = (current != null
                            ? current
                            : context.vm().rootScheduler()).startTracked(task);
                }
                OresFuture<Object> future = taskExpr.typedCountedSelectI64() || taskExpr.typedDefaultSelectI64()
                        ? SourceTaskHandles.register(handle) : SourceTaskHandles.registerPrincipal(handle, context);
                transfer.commit();
                return future;
            } catch (RuntimeException | Error failure) {
                // OresScheduler.start only throws before successful admission;
                // post-admission enqueue failures settle the returned Future.
                // Restore parent MOVE slots only for this pre-admission path.
                task.initialBlockEnv = null;
                transfer.rollback();
                throw failure;
            }
        }

        private OresFuture<Object> startSourceMethodTask(
                Ast.MethodDecl method,
                OresObject receiver,
                List<?> arguments) {
            return startSourceMethodTask(method, receiver, arguments, false);
        }

        private static void requireSnapshotDispatchReceiver(OresObject receiver, Ast.MethodDecl method) {
            if (method.suspends() && TypeChecker.isHttpDispatchMethod(method) && !receiver.httpDispatchSnapshot) {
                throw new SecurityException("suspending HTTP dispatcher requires a runtime-owned readonly snapshot");
            }
        }

        private OresFuture<Object> startSourceMethodTask(
                Ast.MethodDecl method,
                OresObject receiver,
                List<?> arguments,
                boolean receive) {
            requireSnapshotDispatchReceiver(receiver, method);
            SourceTask task = new SourceTask(method, receiver, arguments);
            chargeHeapCallFrame(task);
            OresFuture<Object> future;
            if (ActorRuntime.inActorExecution()) {
                future = receive ? context.actors().startActorReceiveTask(task)
                        : context.actors().startActorTask(task);
                context.actors().ownCurrentActorFuture(future);
            } else {
                OresScheduler current = OresScheduler.current();
                future = (current != null
                        ? current
                        : context.vm().rootScheduler()).start(task);
            }
            return future;
        }

        private OresFuture<Object> startFutureChainTask(
                OresScheduler.Task<Object> task) {
            if (ActorRuntime.inActorExecution()) {
                OresFuture<Object> future = context.actors().startActorTask(task);
                context.actors().ownCurrentActorFuture(future);
                return future;
            }
            OresScheduler current = OresScheduler.current();
            return (current != null
                    ? current
                    : context.vm().rootScheduler()).start(task);
        }

        private OresFuture<Object> chainFuture(
                OresFuture<?> source,
                Invokable callback,
                boolean flatten,
                boolean observeSuccess) {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(callback, "callback");
            SourceTaskHandles.claimAwait(source, context);
            return startFutureChainTask(new OresScheduler.Task<>() {
                private int pc;

                @Override
                public OresScheduler.Step<Object> resume(
                        OresScheduler.Resume resume) {
                    if (pc == 0) {
                        if (!resume.initial()) {
                            throw new IllegalStateException(
                                    "Future chain started with a non-initial resume");
                        }
                        pc = 1;
                        return OresScheduler.await(source);
                    }

                    if (pc == 1) {
                        if (resume.failure() != null) {
                            throw sourceFailure(resume.failure());
                        }
                        Object value = resume.value();
                        // Future<void> resolves with a null payload. List.of(null)
                        // throws before the guest callback or typed flatten
                        // diagnostic can run; keep the single argument slot
                        // while allowing the value itself to be null.
                        Object mapped = invoke(
                                invokableInvocation(callback,
                                        java.util.Collections.singletonList(value)));

                        if (observeSuccess) {
                            if (mapped != null) {
                                throw new IllegalArgumentException(
                                        "Future.onSuccess callback must return void");
                            }
                            pc = 3;
                            return OresScheduler.done(value);
                        }

                        if (!flatten) {
                            pc = 3;
                            return OresScheduler.done(mapped);
                        }

                        if (!(mapped instanceof OresFuture<?> nested)) {
                            throw new IllegalArgumentException(
                                    "Future.compose/flatMap callback must return Future<T>");
                        }
                        SourceTaskHandles.claimAwait(nested, context);
                        pc = 2;
                        return OresScheduler.await(nested);
                    }

                    if (pc == 2) {
                        if (resume.failure() != null) {
                            throw sourceFailure(resume.failure());
                        }
                        pc = 3;
                        return OresScheduler.done(resume.value());
                    }

                    throw new IllegalStateException(
                            "Future chain resumed after completion");
                }
            });
        }

        /** The winning arm's value, evaluated in that arm's binding scope. */
        private Object selectedArmValue(
                Ast.SelectExpr valueSelect,
                ChannelRuntime.SelectResult result,
                Env parent) {
            Ast.SelectStmt selected = valueSelect.select();
            if (result.index() < 0 || result.index() >= selected.arms().size()) {
                throw new IllegalStateException(
                        "select result index is outside its source arm set: " + result.index());
            }
            Ast.SelectArm arm = selected.arms().get(result.index());
            Env armEnv = new Env(parent);
            if ((arm.operation() == Ast.ChannelOperation.READ
                    || arm.operation() == Ast.ChannelOperation.AWAIT)
                    && arm.bindingName() != null) {
                armEnv.define(arm.bindingName(), result.value(), arm.bindingKind());
            }
            return eval(valueSelect.armValues().get(result.index()), armEnv);
        }

        /**
         * select / nb select / try select in expression position (atto-spec
         * ch. 6): T after one arm commits, Future<T> immediately, or Option<T>
         * from a single probe. Registration is atomic; losing arms consume and
         * publish nothing (ChannelRuntime.SelectSet).
         */
        private Object evalSelectValue(Ast.SelectExpr valueSelect, Env env) {
            Ast.SelectStmt selected = valueSelect.select();
            if (selected.mode() != Ast.WaitMode.IMMEDIATE && env.hasLiveMutexGuards()) {
                throw new IllegalStateException("cannot arm select while holding a live MutexGuard");
            }
            java.util.function.Function<ChannelRuntime.SelectResult, Object> mapping = null;
            if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                // The Future's arm value is computed after the winner commits,
                // off this turn. Validate before registering: a late rejection
                // could already have consumed a message.
                for (Ast.Expr value : valueSelect.armValues()) {
                    if (expressionContainsPotentialSuspension(value,
                            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))) {
                        throw new IllegalStateException(
                                "a select Future's arm values cannot suspend; use 'await select' "
                                        + "to suspend inside the winning arm");
                    }
                }
                Env captured = env.snapshot();
                mapping = result -> selectedArmValue(valueSelect, result, captured);
            }
            ChannelRuntime.SelectSet set = buildStaticSelectSet(selected, env);
            ChannelRuntime.SelectPolicy policy = runtimeSelectPolicy(selected.policy());
            if (selected.mode() == Ast.WaitMode.IMMEDIATE) {
                java.util.Optional<ChannelRuntime.SelectResult> result = set.trySelect(policy);
                return result.isPresent()
                        ? new OptionValue(true, selectedArmValue(valueSelect, result.get(), env))
                        : new OptionValue(false, null);
            }
            OresFuture<ChannelRuntime.SelectResult> future = set.selectAsync(policy);
            if (selected.mode() == Ast.WaitMode.BLOCKING) {
                ChannelRuntime.SelectResult result = (ChannelRuntime.SelectResult)
                        awaitBlockingChannelFuture(future, "select");
                return selectedArmValue(valueSelect, result, env);
            }
            return mapSelectFuture(future, mapping);
        }

        /** Future<T> of an nb select: await the registration, then map the winner. */
        private OresFuture<Object> mapSelectFuture(
                OresFuture<ChannelRuntime.SelectResult> source,
                java.util.function.Function<ChannelRuntime.SelectResult, Object> mapping) {
            return startFutureChainTask(new OresScheduler.Task<>() {
                private boolean waiting;

                @Override
                public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) {
                    if (!waiting) {
                        if (!resume.initial()) {
                            throw new IllegalStateException(
                                    "nb select Future started with a non-initial resume");
                        }
                        waiting = true;
                        return OresScheduler.await(source);
                    }
                    if (resume.failure() != null) throw sourceFailure(resume.failure());
                    return OresScheduler.done(mapping.apply((ChannelRuntime.SelectResult) resume.value()));
                }
            });
        }

        private OresFuture<Object> wrapFutureSome(OresFuture<?> source) {
            Objects.requireNonNull(source, "source");
            return startFutureChainTask(new OresScheduler.Task<>() {
                private boolean waiting;

                @Override
                public OresScheduler.Step<Object> resume(
                        OresScheduler.Resume resume) {
                    if (!waiting) {
                        if (!resume.initial()) {
                            throw new IllegalStateException(
                                    "optional Future wrapper started with a non-initial resume");
                        }
                        waiting = true;
                        return OresScheduler.await(source);
                    }
                    if (resume.failure() != null) {
                        throw sourceFailure(resume.failure());
                    }
                    return OresScheduler.done(
                            new OptionValue(true, resume.value()));
                }
            });
        }

        private boolean functionContainsPotentialSuspension(
                Ast.FunctionDecl function) {
            if (function.suspends()) return true;
            NodeId key = new NodeId(function);
            Boolean cached = callableSuspensionCache.get(key);
            if (cached != null) return cached;
            boolean result = functionContainsPotentialSuspension(
                    function,
                    java.util.Collections.newSetFromMap(
                            new IdentityHashMap<>()));
            callableSuspensionCache.put(key, result);
            return result;
        }

        /** Cached: may this statement run on the synchronous fast path? */
        private boolean statementRunsInline(Ast.Stmt stmt) {
            NodeId key = new NodeId(stmt);
            Boolean cached = inlineStatementCache.get(key);
            if (cached != null) return cached;
            boolean inline = !(stmt instanceof Ast.ReturnStmt)
                    && !containsSourceLoop(stmt)
                    && !statementContainsPotentialSuspension(
                            stmt,
                            java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
            inlineStatementCache.put(key, inline);
            return inline;
        }

        /** Cached top-level expression suspension analysis. */
        private boolean expressionMaySuspend(Ast.Expr expr) {
            NodeId key = new NodeId(expr);
            Boolean cached = expressionSuspensionCache.get(key);
            if (cached != null) return cached;
            boolean result = expressionContainsPotentialSuspension(
                    expr,
                    java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
            expressionSuspensionCache.put(key, result);
            return result;
        }

        private boolean functionContainsPotentialSuspension(
                Ast.FunctionDecl function,
                Set<Object> seen) {
            if (dev.oreslang.runtime.GuardedStateEffects.usesBorrowedCopyIteration(function)) {
                verifyGuardedFunction(function);
                return false;
            }
            // Re-entering a callable on the active analysis path is a recursive
            // call-graph cycle. Promote it to a SourceTask boundary so recursive
            // guest calls suspend through heap-owned continuations instead of
            // growing the interpreter's Java call stack.
            if (!seen.add(function)) return true;
            try {
                for (Ast.Stmt stmt : function.body()) {
                    // A synchronous helper's CPU backedge still needs a resumable
                    // SourceTask, even when the helper declares no async effects.
                    // Otherwise its caller can occupy an actor carrier forever.
                    if (containsSourceLoop(stmt)
                            || statementContainsPotentialSuspension(stmt, seen)) {
                        return true;
                    }
                }
                return false;
            } finally {
                // Keep this set path-sensitive: a shared helper reached from a
                // second branch is not recursion once its first walk has ended.
                seen.remove(function);
            }
        }

        private boolean statementContainsPotentialSuspension(
                Ast.Stmt stmt,
                Set<Object> seen) {
            if (stmt instanceof Ast.SelectStmt select) {
                return select.mode() != Ast.WaitMode.IMMEDIATE
                        || select.arms().stream()
                                .anyMatch(arm ->
                                        arm.body().stream().anyMatch(
                                                nested -> statementContainsPotentialSuspension(
                                                        nested,
                                                        seen)));
            }
            if (stmt instanceof Ast.BindingStmt binding) {
                return expressionContainsPotentialSuspension(
                        binding.initializer(), seen);
            }
            if (stmt instanceof Ast.DestructureStmt destructure) {
                return expressionContainsPotentialSuspension(
                        destructure.initializer(), seen);
            }
            if (stmt instanceof Ast.ReturnStmt ret) {
                return ret.value() != null
                        && expressionContainsPotentialSuspension(
                                ret.value(), seen);
            }
            if (stmt instanceof Ast.ExprStmt expr) {
                return expressionContainsPotentialSuspension(
                        expr.expression(), seen);
            }
            if (stmt instanceof Ast.DeferStmt defer) {
                return expressionContainsPotentialSuspension(
                        defer.expression(), seen);
            }
            if (stmt instanceof Ast.BlockStmt block) {
                return block.body().stream().anyMatch(
                        nested -> statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope) {
                return expressionContainsPotentialSuspension(scope.name(), seen)
                        || scope.body().stream().anyMatch(
                                nested -> statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.TaskScopeStmt) {
                // Scope exit always waits for physical child quiescence.
                return true;
            }
            if (stmt instanceof Ast.IfStmt conditional) {
                return conditional.branches().stream().anyMatch(
                                branch ->
                                        expressionContainsPotentialSuspension(
                                                branch.condition(), seen)
                                                || branch.body().stream().anyMatch(
                                                        nested ->
                                                                statementContainsPotentialSuspension(
                                                                        nested,
                                                                        seen)))
                        || conditional.elseBody().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.MatchStmt matched) {
                if (expressionContainsPotentialSuspension(
                        matched.subject(), seen)) return true;
                return matched.arms().stream().anyMatch(
                        arm ->
                                (arm.guard() != null
                                        && expressionContainsPotentialSuspension(
                                                arm.guard(), seen))
                                        || arm.body().stream().anyMatch(
                                                nested ->
                                                        statementContainsPotentialSuspension(
                                                                nested,
                                                                seen)));
            }
            if (stmt instanceof Ast.SwitchStmt switched) {
                if (expressionContainsPotentialSuspension(
                        switched.subject(), seen)) return true;
                return switched.cases().stream().anyMatch(
                        arm ->
                                arm.body().stream().anyMatch(
                                        nested ->
                                                statementContainsPotentialSuspension(
                                                        nested, seen)))
                        || switched.defaultBody().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(
                                                nested, seen));
            }
            if (stmt instanceof Ast.TryStmt attempted) {
                return attempted.body().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen))
                        || attempted.catchBody().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen))
                        || attempted.finallyBody().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.ForOfStmt loop) {
                return loop.asyncIteration() || expressionContainsPotentialSuspension(loop.iterable(), seen)
                        || loop.body().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.ForOfDestructureStmt loop) {
                return loop.asyncIteration() || expressionContainsPotentialSuspension(loop.iterable(), seen)
                        || loop.body().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen));
            }
            if (stmt instanceof Ast.ForStmt loop) {
                return (loop.initializer() != null
                                && statementContainsPotentialSuspension(
                                        loop.initializer(), seen))
                        || (loop.condition() != null
                                && expressionContainsPotentialSuspension(
                                        loop.condition(), seen))
                        || (loop.update() != null
                                && expressionContainsPotentialSuspension(
                                        loop.update(), seen))
                        || loop.body().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(
                                                nested, seen));
            }
            if (stmt instanceof Ast.DoWhileStmt loop) {
                return loop.body().stream().anyMatch(
                                nested ->
                                        statementContainsPotentialSuspension(nested, seen))
                        || expressionContainsPotentialSuspension(loop.condition(), seen);
            }
            if (stmt instanceof Ast.LoopStmt loop) {
                return loop.body().stream().anyMatch(
                        nested ->
                                statementContainsPotentialSuspension(nested, seen));
            }
            return false;
        }

        private boolean expressionContainsPotentialSuspension(
                Ast.Expr expr,
                Set<Object> seen) {
            if (expr == null) return false;
            if (expr instanceof Ast.AwaitExpr
                    || expr instanceof Ast.ChannelOpExpr channel
                        && channel.mode() == Ast.WaitMode.BLOCKING
                    || expr instanceof Ast.DynamicSelectExpr selected
                        && selected.mode() == Ast.WaitMode.BLOCKING
                    || expr instanceof Ast.SelectExpr valueSelect
                        && valueSelect.select().mode() == Ast.WaitMode.BLOCKING) {
                return true;
            }
            if (expr instanceof Ast.SelectExpr valueSelect) {
                for (Ast.SelectArm arm : valueSelect.select().arms()) {
                    if (expressionContainsPotentialSuspension(arm.channel(), seen)
                            || expressionContainsPotentialSuspension(arm.value(), seen)) return true;
                }
                return false;
            }
            if (expr instanceof Ast.MatchExpr matched) {
                // Value matches are expressions, but canonical arms may own
                // lexical statement blocks. Scan every statement so an await
                // in a block prefix selects the resumable SourceTask path.
                if (expressionContainsPotentialSuspension(matched.subject(), seen)) return true;
                for (Ast.MatchValueArm arm : matched.arms()) {
                    if (arm.guard() != null
                            && expressionContainsPotentialSuspension(arm.guard(), seen)) return true;
                    for (Ast.Stmt statement : arm.prefixStatements()) {
                        if (statementContainsPotentialSuspension(statement, seen)) return true;
                    }
                    if (expressionContainsPotentialSuspension(arm.value(), seen)) return true;
                }
                return false;
            }
            if (expr instanceof Ast.WithExpr update) {
                return expressionContainsPotentialSuspension(update.source(), seen)
                        || update.changes().stream().anyMatch(
                                change -> expressionContainsPotentialSuspension(change.value(), seen));
            }
            if (expr instanceof Ast.RuntimeCallExpr runtime) {
                if (runtime.operation().equals("cooperate")) return true;
                return runtime.arguments().stream()
                        .anyMatch(argument -> expressionContainsPotentialSuspension(argument, seen));
            }
            if (expr instanceof Ast.NamedArgExpr named) {
                return expressionContainsPotentialSuspension(named.value(), seen);
            }
            if (expr instanceof Ast.CallExpr call) {
                if (bufferedStdioProof != null && bufferedStdioProof.site(program, call) != null) return true;
                for (Ast.Expr argument : call.arguments()) {
                    if (expressionContainsPotentialSuspension(argument, seen)) return true;
                }
                if (expressionContainsPotentialSuspension(call.callee(), seen)) return true;
                if (call.callee() instanceof Ast.MemberExpr member) {
                    // A qualified module call can enter a recursive or
                    // cooperative source function just like an unqualified
                    // call. The local class-method scan below cannot see
                    // module functions. Use this lookup only to promote the
                    // caller, never as authority to dispatch a shadowed name.
                    if (member.receiver() instanceof Ast.NameExpr moduleName) {
                        Ast.ModuleDecl module = modules.get(moduleName.name());
                        if (module != null) {
                            for (Ast.Decl declaration : module.declarations()) {
                                if (declaration instanceof Ast.FunctionDecl target
                                        && target.name().equals(member.member())
                                        && target.parameters().size() == call.arguments().size()
                                        && !target.generator()
                                        && (target.async() || target.suspends()
                                            || target.actorKind() != Ast.ActorKind.NONE
                                            || functionContainsPotentialSuspension(target, seen))) {
                                    return true;
                                }
                            }
                        }
                    }
                    // Resolve local method families conservatively across
                    // overrides, without turning every builtin call into a task.
                    // Declaration aliases refer to the same AST object. Structural
                    // record hashing recursively walks entire class bodies here.
                    Set<Ast.ClassDecl> visitedClasses = java.util.Collections.newSetFromMap(
                            new IdentityHashMap<>());
                    for (Ast.ClassDecl klass : classes.values()) {
                        if (!visitedClasses.add(klass)) continue;
                        // A first-class callable field is not a method slot.
                        // Its dynamic target can cross code-unit boundaries
                        // even when this evaluator has no imports of its own.
                        for (Ast.FieldDecl field : klass.fields()) {
                            if (field.name().equals(member.member())
                                    && field.type().name().equals("Fnc")) return true;
                        }
                        for (Ast.MethodDecl method : klass.methods()) {
                            if (method.name().equals(member.member())
                                    && method.arity() == call.arguments().size()) {
                                if (!seen.add(method)) return true;
                                try {
                                    if (method.async() || method.suspends()) return true;
                                    for (Ast.Stmt statement : method.body()) {
                                        // Calls through self.foo() must propagate
                                        // a synchronous helper's backedges to the
                                        // outer receive turn; otherwise actor
                                        // mailbox dispatch is never promoted to
                                        // a resumable continuation.
                                        if (containsSourceLoop(statement)
                                                || statementContainsPotentialSuspension(statement, seen))
                                            return true;
                                    }
                                } finally {
                                    seen.remove(method);
                                }
                            }
                        }
                    }
                    // Core sequence combinators run a guest loop over a dynamic
                    // callback, so their caller must be able to await the body.
                    if (Set.of("map", "filter", "reduce").contains(member.member())) return true;
                    // Imported receiver bodies are not in the local index.
                    // A local receiver may shadow a builtin namespace spelling,
                    // so names alone cannot prove a member call non-suspending.
                    return !namedImports.isEmpty() || !namespaceImports.isEmpty();
                }
                if (call.callee() instanceof Ast.NameExpr name
                        && !functionNameBoundLocally(name.name())) {
                    // This scan has no lexical environment. An ambiguous
                    // file name may be shadowed by a method or local. Keep
                    // the resumable path and let real call resolution decide.
                    if (ambiguousFunctions.contains(name.name())) return true;
                    ImportedBinding sourceImport = unshadowedImport(name.name());
                    if (sourceImport != null
                            && sourceImport.declaration().kind() == Ast.ImportKind.FUNCTION) {
                        // The imported body is in another evaluator, not the
                        // current unit's local suspension index. Always enter
                        // the resumable caller path: its declared return type
                        // determines whether the result is awaited or kept as
                        // a first-class Future.
                        return true;
                    }
                    // Scheduling only: an implicit self method may share a name
                    // with functions of several modules. Take the resumable path.
                    if (ambiguousFunctions.contains(name.name())) return true;
                    Ast.FunctionDecl target = findFunction(name.name(), call.arguments().size());
                    if (target != null) {
                        // Creating a generator activation does not pull or await it.
                        if (target.generator()) return false;
                        return target.async() || target.suspends()
                                || target.actorKind() != Ast.ActorKind.NONE
                                || (!target.async()
                                        && functionContainsPotentialSuspension(
                                                target,
                                                seen));
                    }
                    // A compiler intrinsic runs its body in this evaluator and
                    // never parks; its arguments were already checked above.
                    if (!namedImports.containsKey(name.name())
                            && !hasFunctionFamily(name.name())
                            && isSynchronousIntrinsicName(name.name())) return false;
                    // An unresolved name can be a local or formal first-class
                    // callable. Its body may belong to a different code unit.
                    // Without a checked direct target we cannot prove that
                    // invoking it stays on the synchronous evaluator path.
                    // This is a scheduling decision, not a source-level
                    // async effect or an implicit await of a declared Future.
                    return true;
                }
                if (call.callee() instanceof Ast.LambdaExpr immediate) {
                    // An immediately invoked literal (e.g. a block-bodied
                    // select arm) has a known body, unlike a dynamic callee.
                    if (!seen.add(immediate)) return true;
                    try {
                        if (immediate.expressionBody() != null) {
                            return expressionContainsPotentialSuspension(immediate.expressionBody(), seen);
                        }
                        for (Ast.Stmt stmt : immediate.blockBody()) {
                            if (containsSourceLoop(stmt)
                                    || statementContainsPotentialSuspension(stmt, seen)) return true;
                        }
                        return false;
                    } finally {
                        seen.remove(immediate);
                    }
                }
                return true;
            }
            if (expr instanceof Ast.TrapExpr trapped) {
                return expressionContainsPotentialSuspension(trapped.expression(), seen);
            }
            if (expr instanceof Ast.UnaryExpr unary) {
                return expressionContainsPotentialSuspension(
                        unary.operand(), seen);
            }
            if (expr instanceof Ast.BinaryExpr binary) {
                return expressionContainsPotentialSuspension(
                                binary.left(), seen)
                        || expressionContainsPotentialSuspension(
                                binary.right(), seen);
            }
            if (expr instanceof Ast.AssignExpr assignment) {
                return expressionContainsPotentialSuspension(
                                assignment.target(), seen)
                        || expressionContainsPotentialSuspension(
                                assignment.value(), seen);
            }
            if (expr instanceof Ast.ConditionalExpr conditional) {
                return expressionContainsPotentialSuspension(
                                conditional.condition(), seen)
                        || expressionContainsPotentialSuspension(
                                conditional.whenTrue(), seen)
                        || expressionContainsPotentialSuspension(
                                conditional.whenFalse(), seen);
            }
            if (expr instanceof Ast.TypeTestExpr test) {
                return expressionContainsPotentialSuspension(
                        test.value(), seen);
            }
            if (expr instanceof Ast.PatternTestExpr test) {
                return expressionContainsPotentialSuspension(
                        test.value(), seen);
            }
            if (expr instanceof Ast.CaptureExpr capture) {
                return expressionContainsPotentialSuspension(capture.value(), seen);
            }
            if (expr instanceof Ast.CastExpr cast) {
                return expressionContainsPotentialSuspension(
                        cast.value(), seen);
            }
            if (expr instanceof Ast.MemberExpr member) {
                return expressionContainsPotentialSuspension(
                        member.receiver(), seen);
            }
            if (expr instanceof Ast.IndexExpr index) {
                return expressionContainsPotentialSuspension(
                                index.receiver(), seen)
                        || expressionContainsPotentialSuspension(
                                index.index(), seen);
            }
            if (expr instanceof Ast.NewExpr created) {
                return created.arguments().stream().anyMatch(
                        arg -> expressionContainsPotentialSuspension(
                                arg, seen));
            }
            if (expr instanceof Ast.ListExpr list) {
                return list.elements().stream().anyMatch(
                        item -> expressionContainsPotentialSuspension(item, seen));
            }
            if (expr instanceof Ast.TupleExpr tuple) {
                return tuple.elements().stream().anyMatch(
                        item -> expressionContainsPotentialSuspension(item, seen));
            }
            if (expr instanceof Ast.ObjectExpr object) {
                return object.fields().stream().anyMatch(
                        field -> expressionContainsPotentialSuspension(field.value(), seen));
            }
            return false;
        }

        private boolean functionNameBoundLocally(String name) {
            return false;
        }

        private void runBlock(
                SourceTask task,
                List<Ast.Stmt> statements,
                Env parent,
                SourceFlowCont continuation) {
            if (coverage != null) coverage.enterBody(statements);
            Env env = new Env(parent);
            ArrayDeque<RegisteredDefer> defers = new ArrayDeque<>();
            SourceCleanupFrame cleanup = task.registerSourceCleanup(
                    (owner, finished) -> runOneDefer(
                            owner, env, defers,
                            SourceFlow.throwing(owner.cancellationCause), finished));
            // runStatements owns normal terminal finalization. Its wrapper
            // disarms the heap-owned cancellation frame exactly once.
            runStatements(task, statements, env, defers, 0, (owner, flow) -> {
                owner.disarmSourceCleanup(cleanup);
                continuation.accept(owner, flow);
            });
        }

        /**
         * Detect guest CPU backedges in both declared async and synchronous
         * callables. A synchronous call's result remains synchronous at its
         * source boundary; the scheduler uses a heap-owned SourceTask only
         * when its runtime context requires cooperative suspension.
         */
        private boolean containsSourceLoop(Ast.Stmt stmt) {
            if (stmt instanceof Ast.ForStmt
                    || stmt instanceof Ast.DoWhileStmt
                    || stmt instanceof Ast.LoopStmt
                    || stmt instanceof Ast.ForOfStmt
                    || stmt instanceof Ast.ForOfDestructureStmt) return true;
            if (stmt instanceof Ast.BlockStmt block)
                return block.body().stream().anyMatch(this::containsSourceLoop);
            if (stmt instanceof Ast.TaskScopeStmt scope)
                return scope.body().stream().anyMatch(this::containsSourceLoop);
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope)
                return scope.body().stream().anyMatch(this::containsSourceLoop);
            if (stmt instanceof Ast.IfStmt conditional)
                return conditional.branches().stream().anyMatch(
                        branch -> branch.body().stream().anyMatch(this::containsSourceLoop))
                        || conditional.elseBody().stream().anyMatch(this::containsSourceLoop);
            if (stmt instanceof Ast.MatchStmt matched)
                return matched.arms().stream().anyMatch(
                        arm -> arm.body().stream().anyMatch(this::containsSourceLoop));
            if (stmt instanceof Ast.SwitchStmt switched)
                return switched.cases().stream().anyMatch(
                        arm -> arm.body().stream().anyMatch(this::containsSourceLoop))
                        || switched.defaultBody().stream().anyMatch(this::containsSourceLoop);
            if (stmt instanceof Ast.SelectStmt select)
                return select.arms().stream().anyMatch(
                        arm -> arm.body().stream().anyMatch(this::containsSourceLoop));
            if (stmt instanceof Ast.TryStmt tried)
                return tried.body().stream().anyMatch(this::containsSourceLoop)
                        || tried.catchBody().stream().anyMatch(this::containsSourceLoop)
                        || tried.finallyBody().stream().anyMatch(this::containsSourceLoop);
            return false;
        }

        private void runStatements(
                SourceTask task,
                List<Ast.Stmt> statements,
                Env env,
                ArrayDeque<RegisteredDefer> defers,
                int index,
                SourceFlowCont continuation) {
            if (index >= statements.size()) {
                finishBlock(
                        task,
                        env,
                        defers,
                        SourceFlow.normal(),
                        continuation);
                return;
            }

            Ast.Stmt stmt = statements.get(index);
            // Source tasks must carry returns as SourceFlow, not as a tail-call
            // signal, including when a discarded do-select value is a call.
            if (statementRunsInline(stmt)) {
                try {
                    executeStatement(stmt, env, defers, true);
                } catch (ReturnSignal returned) {
                    finishBlock(
                            task,
                            env,
                            defers,
                            SourceFlow.returning(returned.value),
                            continuation);
                    return;
                } catch (BreakSignal ignored) {
                    finishBlock(
                            task,
                            env,
                            defers,
                            SourceFlow.breaking(),
                            continuation);
                    return;
                } catch (ContinueSignal ignored) {
                    finishBlock(
                            task,
                            env,
                            defers,
                            SourceFlow.continuing(),
                            continuation);
                    return;
                } catch (RuntimeException | Error failure) {
                    finishBlock(
                            task,
                            env,
                            defers,
                            SourceFlow.throwing(failure),
                            continuation);
                    return;
                }
                // A later source statement or completion callback is not part
                // of this statement's exception scope. Never reinterpret its
                // error as another completion for the current block.
                task.dispatchImmediateSourceCallback(
                        () -> runStatements(
                                task, statements, env, defers, index + 1, continuation));
                return;
            }

            runSuspendableStatement(
                    task,
                    stmt,
                    env,
                    defers,
                    (ignored, flow) -> {
                        if (flow.kind() == SourceFlowKind.NORMAL) {
                            task.dispatchImmediateSourceCallback(
                                    () -> runStatements(
                                            task,
                                            statements,
                                            env,
                                            defers,
                                            index + 1,
                                            continuation));
                        } else {
                            finishBlock(
                                    task,
                                    env,
                                    defers,
                                    flow,
                                    continuation);
                        }
                    });
        }

        /**
         * Preserve one consistent process-exit precedence rule across both
         * resumable source-task cleanup and ordinary synchronous block unwind.
         * An earlier exit owns its status; an earlier unhandled failure must
         * never be downgraded by a later deferred exit(0).
         */
        private static void suppressCleanupFailure(Throwable primary, Throwable secondary) {
            CleanupFailureOrder.suppress(primary, secondary);
        }

        private Throwable selectCleanupFailure(Throwable earlier, Throwable cleanupFailure) {
            return CleanupFailureOrder.merge(earlier, cleanupFailure,
                    cleanupFailure instanceof ProcessExitSignal,
                    isUnmaskableFailure(cleanupFailure),
                    earlier != null && isUnmaskableFailure(earlier),
                    earlier instanceof java.util.concurrent.CancellationException,
                    cleanupFailure instanceof dev.oreslang.runtime.UntrappableTaskFailure);
        }

        private SourceFlow mergeCleanupFailure(SourceFlow currentFlow, Throwable cleanupFailure) {
            Throwable earlier = currentFlow.failure();
            Throwable selected = selectCleanupFailure(earlier, cleanupFailure);
            return selected == earlier ? currentFlow : SourceFlow.throwing(selected);
        }

        /**
         * Execute a try/finally completion without allowing a later cleanup
         * exit to replace an already pending failure or an earlier exit.
         * Terminal panic/exit control must bypass source-level catches.
         */
        private SourceFlow mergeFinallyFlow(SourceFlow pending, SourceFlow finallyFlow) {
            if (finallyFlow.kind() == SourceFlowKind.NORMAL) return pending;
            if (pending.kind() == SourceFlowKind.THROW) {
                Throwable earlier = pending.failure();
                if (isUnmaskableFailure(earlier)) {
                    if (finallyFlow.kind() == SourceFlowKind.THROW
                            && earlier != finallyFlow.failure()) {
                        suppressCleanupFailure(earlier, finallyFlow.failure());
                    }
                    return pending;
                }
                if (finallyFlow.kind() == SourceFlowKind.THROW) {
                    return mergeCleanupFailure(pending, finallyFlow.failure());
                }
            }
            return finallyFlow;
        }

        private void finishBlock(
                SourceTask task,
                Env env,
                ArrayDeque<RegisteredDefer> defers,
                SourceFlow initialFlow,
                SourceFlowCont continuation) {
            if (defers.isEmpty()) {
                SourceFlow completed = initialFlow;
                try {
                    env.releaseMutexGuards(
                            initialFlow.kind() != SourceFlowKind.NORMAL);
                } catch (RuntimeException | Error failure) {
                    completed = mergeCleanupFailure(initialFlow, failure);
                }
                // The consumer owns any failure it throws. Do not call it twice.
                continuation.accept(task, completed);
                return;
            }

            runOneDefer(
                    task,
                    env,
                    defers,
                    initialFlow,
                    continuation);
        }

        // Runtime-owned registration, not a guest-visible callable token.
        // A delayed expression retains its lexical environment via the block;
        // a bound factory has already produced its owned callback value.
        private record RegisteredDefer(Ast.Expr delayed, Invokable bound) {
            private RegisteredDefer {
                if ((delayed == null) == (bound == null)) {
                    throw new IllegalArgumentException("exactly one defer registration form required");
                }
            }
        }

        private RegisteredDefer bindDeferredFactory(
                Ast.CallExpr factory, List<Object> values, Env env) {
            // Ownership admission proves the outer lambda has no external
            // lexical captures. Do not snapshot unrelated caller slots,
            // guards, actor receiver authority, or structured Task scope.
            if (env.descendantsNonLexical() || env.instanceMethodOwner() != null
                    || env.lexicalContainerClass() != null) {
                throw new IllegalStateException("defer factory requires the checked lexical profile");
            }
            Env isolated = new Env(null, false, null, null, env.lexicalModule());
            Object outer = eval(factory.callee(), isolated);
            if (!(outer instanceof Invokable creator)) {
                throw new IllegalStateException("checked defer factory is not callable");
            }
            Object value = invoke(invokableInvocation(creator, values));
            if (!(value instanceof Invokable callable)) {
                throw new IllegalStateException("checked defer factory did not produce a callable");
            }
            return new RegisteredDefer(null, callable);
        }

        private void runOneDefer(
                SourceTask task,
                Env env,
                ArrayDeque<RegisteredDefer> defers,
                SourceFlow currentFlow,
                SourceFlowCont continuation) {
            RegisteredDefer registration = defers.pollFirst();
            if (registration == null) {
                SourceFlow completed = currentFlow;
                try {
                    env.releaseMutexGuards(
                            currentFlow.kind() != SourceFlowKind.NORMAL);
                } catch (RuntimeException | Error failure) {
                    completed = mergeCleanupFailure(currentFlow, failure);
                }
                continuation.accept(task, completed);
                return;
            }

            if (registration.bound() != null) {
                SourceFlow flow = currentFlow;
                try {
                    invoke(invokableInvocation(registration.bound(), List.of()));
                } catch (RuntimeException | Error failure) {
                    flow = mergeCleanupFailure(currentFlow, failure);
                }
                SourceFlow next = flow;
                task.dispatchImmediateSourceCallback(
                        () -> runOneDefer(task, env, defers, next, continuation));
                return;
            }
            Ast.Expr defer = registration.delayed();
            evalSuspendableExpr(
                    task,
                    defer instanceof Ast.LambdaExpr
                            ? new Ast.CallExpr(defer, List.of())
                            : defer,
                    env,
                    (ignored, ignoredValue, failure) -> {
                        if (failure != null) {
                            runOneDefer(
                                    task,
                                    env,
                                    defers,
                                    mergeCleanupFailure(currentFlow, failure),
                                    continuation);
                        } else {
                            runOneDefer(
                                    task,
                                    env,
                                    defers,
                                    currentFlow,
                                    continuation);
                        }
                    });
        }

        private void runSuspendableStatement(
                SourceTask task,
                Ast.Stmt stmt,
                Env env,
                ArrayDeque<RegisteredDefer> defers,
                SourceFlowCont continuation) {
            if (coverage != null) coverage.enterStatement(stmt);
            try {
                if (stmt instanceof Ast.UsingBorrowStmt) {
                    throw new IllegalStateException(
                            "using request.borrow() as view is not executable without checked loan cleanup");
                }
                if (stmt instanceof Ast.UsingTelemetrySpanStmt scope) {
                    evalSuspendableExpr(task, scope.name(), env,
                            (t, label, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, SourceFlow.throwing(failure));
                                    return;
                                }
                                final dev.oreslang.runtime.TelemetrySpanScope active;
                                try {
                                    if (!(label instanceof String name)) {
                                        throw new IllegalArgumentException(
                                                "telemetry.span requires a string name");
                                    }
                                    active = dev.oreslang.runtime.TelemetrySpanScope.open(name);
                                } catch (RuntimeException | Error openFailure) {
                                    continuation.accept(t, SourceFlow.throwing(openFailure));
                                    return;
                                }
                                Env spanEnv = new Env(env);
                                spanEnv.define(scope.binding(), active, Ast.BindingKind.CONST);
                                SourceCleanupFrame cleanup = t.registerSourceCleanup(
                                        (owner, finished) -> {
                                            try {
                                                active.close();
                                                finished.accept(owner, SourceFlow.normal());
                                            } catch (RuntimeException | Error closeFailure) {
                                                finished.accept(owner, SourceFlow.throwing(closeFailure));
                                            }
                                        });
                                runBlock(t, scope.body(), spanEnv, (owner, flow) -> {
                                    owner.disarmSourceCleanup(cleanup);
                                    try {
                                        active.close();
                                        continuation.accept(owner, flow);
                                    } catch (RuntimeException | Error closeFailure) {
                                        continuation.accept(owner, mergeFinallyFlow(
                                                flow, SourceFlow.throwing(closeFailure)));
                                    }
                                });
                            });
                    return;
                }
                if (stmt instanceof Ast.BindingStmt binding) {
                    evalSuspendableExpr(
                            task,
                            binding.initializer(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                defineBinding(env, binding, value);
                                continuation.accept(t, SourceFlow.normal());
                            });
                    return;
                }

                if (stmt instanceof Ast.DestructureStmt destructure) {
                    evalSuspendableExpr(
                            task,
                            destructure.initializer(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                try {
                                    if (destructure.kind()
                                            == Ast.DestructureKind.SEQUENCE) {
                                        List<?> items = asSequence(value);
                                        if (items.size()
                                                != destructure.bindings().size()) {
                                            throw new IllegalArgumentException(
                                                    "destructure arity mismatch");
                                        }
                                        for (int i = 0; i < items.size(); i++) {
                                            Ast.DestructureBinding binding =
                                                    destructure.bindings().get(i);
                                            if (!binding.isDiscard()) {
                                                env.define(
                                                        binding.name(),
                                                        items.get(i),
                                                        binding.kind());
                                            }
                                        }
                                    } else {
                                        for (Ast.DestructureBinding binding :
                                                destructure.bindings()) {
                                            if (!binding.isDiscard()) {
                                                Object bound = destructureMember(
                                                        value,
                                                        binding.name(),
                                                        env);
                                                Ast.ClassDecl staticView =
                                                        binding.rest()
                                                                ? null
                                                                : objectDestructureStaticClassView(
                                                                        destructure.initializer(),
                                                                        binding.name(),
                                                                        env);
                                                env.define(
                                                        binding.name(),
                                                        bound,
                                                        binding.kind(),
                                                        staticView);
                                            }
                                        }
                                    }
                                    continuation.accept(
                                            t,
                                            SourceFlow.normal());
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure2));
                                }
                            });
                    return;
                }

                if (stmt instanceof Ast.ReturnStmt returned) {
                    if (returned.value() == null) {
                        continuation.accept(task, SourceFlow.returning(null));
                    } else {
                        // `return f(...)` with no pending defer: f's heap frame
                        // takes this frame's logical depth (a tail call).
                        task.pendingTailReturn = defers.isEmpty() && !env.hasLiveMutexGuards()
                                ? returned.value() : null;
                        evalSuspendableExpr(
                                task,
                                returned.value(),
                                env,
                                (t, value, failure) ->
                                        continuation.accept(
                                                t,
                                                failure == null
                                                        ? SourceFlow.returning(value)
                                                        : SourceFlow.throwing(failure)));
                    }
                    return;
                }

                if (stmt instanceof Ast.ExprStmt expr) {
                    evalSuspendableExpr(
                            task,
                            expr.expression(),
                            env,
                            (t, ignored, failure) ->
                                    continuation.accept(
                                            t,
                                            failure == null
                                                    ? SourceFlow.normal()
                                                    : SourceFlow.throwing(failure)));
                    return;
                }

                if (stmt instanceof Ast.DeferStmt defer) {
                    if (defer.boundFactory() != null) {
                        evalSuspendableArguments(task, defer.boundFactory().arguments(), env,
                                (owner, values, failure) -> {
                                    if (failure != null) {
                                        continuation.accept(owner, SourceFlow.throwing(failure));
                                        return;
                                    }
                                    RegisteredDefer registration;
                                    try {
                                        registration = bindDeferredFactory(defer.boundFactory(), values, env);
                                    } catch (RuntimeException | Error invalid) {
                                        continuation.accept(owner, SourceFlow.throwing(invalid));
                                        return;
                                    }
                                    defers.push(registration);
                                    continuation.accept(owner, SourceFlow.normal());
                                });
                    } else {
                        defers.push(new RegisteredDefer(defer.expression(), null));
                        continuation.accept(task, SourceFlow.normal());
                    }
                    return;
                }

                if (stmt instanceof Ast.BlockStmt block) {
                    runBlock(
                            task,
                            block.body(),
                            env,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.TaskScopeStmt taskScope) {
                    if (ActorRuntime.inActorExecution()) {
                        continuation.accept(
                                task,
                                SourceFlow.throwing(new IllegalStateException(
                                        "task scope inside actor execution is not enabled until "
                                                + "actor quota/hot-reload lifetime authority is proven")));
                        return;
                    }

                    final TaskScope runtimeScope;
                    try {
                        runtimeScope = OresScheduler.requireCurrent().newTaskScope();
                        runtimeScope.cancelSiblingsOnFailure(!taskScope.supervise());
                    } catch (RuntimeException | Error failure) {
                        continuation.accept(task, SourceFlow.throwing(failure));
                        return;
                    }

                    // deadline(ms): expiry cancels the scope's children with
                    // reason "timeout"; they unwind their own defers/guards.
                    final java.util.concurrent.ScheduledFuture<?> deadlineTimer;
                    try {
                        deadlineTimer = taskScope.deadlineMillis() == null ? null
                                : SourceTaskHandles.cancelScopeAfter(
                                        runtimeScope,
                                        ((Number) eval(taskScope.deadlineMillis(), env)).longValue());
                    } catch (RuntimeException | Error failure) {
                        runtimeScope.cancel("task scope deadline rejected");
                        continuation.accept(task, SourceFlow.throwing(failure));
                        return;
                    }
                    Env scopedEnv = env.withStructuredTaskScope(runtimeScope);
                    SourceCleanupFrame scopeCleanup = task.registerSourceCleanup((owner, finished) ->
                            finishStructuredTaskScope(owner, runtimeScope,
                                    SourceFlow.throwing(owner.cancellationCause), taskScope.supervise(),
                                    (resumed, retired) -> {
                                        if (deadlineTimer != null) deadlineTimer.cancel(false);
                                        finished.accept(resumed, retired);
                                    }));
                    runBlock(
                            task,
                            taskScope.body(),
                            scopedEnv,
                            (t, flow) ->
                                    finishStructuredTaskScope(
                                            t,
                                            runtimeScope,
                                            flow,
                                            taskScope.supervise(),
                                            (owner, finished) -> {
                                                owner.disarmSourceCleanup(scopeCleanup);
                                                if (deadlineTimer != null) deadlineTimer.cancel(false);
                                                continuation.accept(owner, finished);
                                            }));
                    return;
                }

                if (stmt instanceof Ast.BreakStmt) {
                    continuation.accept(task, SourceFlow.breaking());
                    return;
                }

                if (stmt instanceof Ast.ContinueStmt) {
                    continuation.accept(task, SourceFlow.continuing());
                    return;
                }

                if (stmt instanceof Ast.IfStmt conditional) {
                    runIfBranches(
                            task,
                            conditional,
                            env,
                            0,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.MatchStmt matched) {
                    evalSuspendableExpr(
                            task,
                            matched.subject(),
                            env,
                            (t, subject, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                runMatchArms(
                                        t,
                                        matched,
                                        subject,
                                        env,
                                        0,
                                        null,
                                        continuation);
                            });
                    return;
                }

                if (stmt instanceof Ast.SwitchStmt switched) {
                    evalSuspendableExpr(
                            task,
                            switched.subject(),
                            env,
                            (t, subject, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                Ast.SelectArm selected = null;
                                for (Ast.SwitchCase arm : switched.cases()) {
                                    boolean matchedCase;
                                    if (subject instanceof Long integer && arm.scalarMask() != null) {
                                        matchedCase = arm.scalarMask().matches(integer.longValue());
                                    } else {
                                        matchedCase = false;
                                        for (Ast.Expr constant : arm.constants()) {
                                            if (Objects.equals(subject, eval(constant, env))) {
                                                matchedCase = true;
                                                break;
                                            }
                                        }
                                    }
                                    if (matchedCase) {
                                        runBlock(
                                                t,
                                                arm.body(),
                                                env,
                                                continuation);
                                        return;
                                    }
                                }
                                runBlock(
                                        t,
                                        switched.defaultBody(),
                                        env,
                                        continuation);
                            });
                    return;
                }

                if (stmt instanceof Ast.TryStmt attempted) {
                    SourceCleanupFrame pendingFinally = task.registerSourceCleanup(
                            (owner, finished) ->
                                    runBlock(owner, attempted.finallyBody(), env, finished));
                    runBlock(
                            task,
                            attempted.body(),
                            env,
                            (t, flow) -> {
                                // Normal throw/return path explicitly owns
                                // finally below. Cancellation of a suspended
                                // try body owns it via the heap cleanup stack.
                                t.disarmSourceCleanup(pendingFinally);
                                if (flow.kind() == SourceFlowKind.THROW
                                        && attempted.hasCatch()
                                        && isGuestCatchableFailure(flow.failure())) {
                                    Env caught = new Env(env);
                                    caught.define(
                                            attempted.errorName(),
                                            guestErrorValue(flow.failure()),
                                            Ast.BindingKind.VAL);
                                    runBlock(
                                            t,
                                            attempted.catchBody(),
                                            caught,
                                            (t2, catchFlow) ->
                                                    runBlock(
                                                            t2,
                                                            attempted.finallyBody(),
                                                            env,
                                                            (t3, finallyFlow) ->
                                                                    continuation.accept(
                                                                            t3,
                                                                            mergeFinallyFlow(catchFlow, finallyFlow))));
                                } else {
                                    runBlock(
                                            t,
                                            attempted.finallyBody(),
                                            env,
                                            (t2, finallyFlow) ->
                                                    continuation.accept(
                                                            t2,
                                                            mergeFinallyFlow(flow, finallyFlow)));
                                }
                            });
                    return;
                }

                if (stmt instanceof Ast.SelectStmt select) {
                    runSelectSuspendable(
                            task,
                            select,
                            env,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.ForStmt loop) {
                    runForSuspendable(
                            task,
                            loop,
                            env,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.DoWhileStmt loop) {
                    runDoWhileSuspendable(
                            task,
                            loop,
                            env,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.LoopStmt loop) {
                    runLoopSuspendable(
                            task,
                            loop,
                            env,
                            continuation);
                    return;
                }

                if (stmt instanceof Ast.ForOfStmt loop) {
                    evalSuspendableExpr(
                            task,
                            loop.iterable(),
                            env,
                            (t, iterable, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                if (loop.asyncIteration()) {
                                    runAsyncForOf(t, iterable, env, loop.body(),
                                            (iteration, item) -> iteration.define(
                                                    loop.bindingName(), item, loop.bindingKind()),
                                            continuation);
                                    return;
                                }
                                Iterable<?> values = iterableValues(iterable, env);
                                SourceOwnedClose closer = values instanceof AutoCloseable
                                        ? new SourceOwnedClose(() -> closeIterable(values)) : null;
                                SourceCleanupFrame registered = closer == null ? null
                                        : t.registerSourceCleanup((owner, finished) ->
                                                finishSourceIterable(owner, closer,
                                                        SourceFlow.throwing(owner.cancellationCause),
                                                        finished));
                                runForOfIteration(
                                        t,
                                        loop,
                                        env,
                                        values.iterator(),
                                        0,
                                        (completed, flow) -> finishSourceIterable(
                                                completed, closer, flow, (owner, closed) -> {
                                                    if (registered != null)
                                                        owner.disarmSourceCleanup(registered);
                                                    continuation.accept(owner, closed);
                                                }));
                            });
                    return;
                }

                if (stmt instanceof Ast.ForOfDestructureStmt loop) {
                    evalSuspendableExpr(
                            task,
                            loop.iterable(),
                            env,
                            (t, iterable, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            SourceFlow.throwing(failure));
                                    return;
                                }
                                if (loop.asyncIteration()) {
                                    runAsyncForOf(t, iterable, env, loop.body(),
                                            (iteration, item) -> {
                                                List<?> parts = asSequence(item);
                                                if (parts.size() != loop.bindings().size()) {
                                                    throw new IllegalArgumentException("for-of destructure arity mismatch");
                                                }
                                                for (int i = 0; i < parts.size(); i++) {
                                                    Ast.DestructureBinding binding = loop.bindings().get(i);
                                                    if (!binding.isDiscard()) iteration.define(
                                                            binding.name(), parts.get(i), binding.kind());
                                                }
                                            }, continuation);
                                    return;
                                }
                                Iterable<?> values = iterableValues(iterable, env);
                                SourceOwnedClose closer = values instanceof AutoCloseable
                                        ? new SourceOwnedClose(() -> closeIterable(values)) : null;
                                SourceCleanupFrame registered = closer == null ? null
                                        : t.registerSourceCleanup((owner, finished) ->
                                                finishSourceIterable(owner, closer,
                                                        SourceFlow.throwing(owner.cancellationCause),
                                                        finished));
                                runForOfDestructureIteration(
                                        t,
                                        loop,
                                        env,
                                        values.iterator(),
                                        0,
                                        (completed, flow) -> finishSourceIterable(
                                                completed, closer, flow, (owner, closed) -> {
                                                    if (registered != null)
                                                        owner.disarmSourceCleanup(registered);
                                                    continuation.accept(owner, closed);
                                                }));
                            });
                    return;
                }

                throw new IllegalArgumentException(
                        "unsupported suspendable statement "
                                + stmt.getClass().getName());
            } catch (RuntimeException | Error failure) {
                continuation.accept(
                        task,
                        SourceFlow.throwing(failure));
            }
        }

        private void runIfBranches(
                SourceTask task,
                Ast.IfStmt conditional,
                Env env,
                int index,
                SourceFlowCont continuation) {
            if (index >= conditional.branches().size()) {
                if (coverage != null && conditional.elseBody().isEmpty()) coverage.enterElse(conditional);
                runBlock(
                        task,
                        conditional.elseBody(),
                        env,
                        continuation);
                return;
            }

            Ast.IfBranch branch = conditional.branches().get(index);
            Env conditionEnv = new Env(env);
            evalSuspendableCondition(
                    task,
                    branch.condition(),
                    conditionEnv,
                    (t, condition, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, SourceFlow.throwing(failure));
                        } else if (condition.matched()) {
                            Env branchEnv = new Env(conditionEnv);
                            condition.bindings().forEach(
                                    (name, value) ->
                                            branchEnv.define(
                                                    name,
                                                    value,
                                                    Ast.BindingKind.VAL));
                            runBlock(
                                    t,
                                    branch.body(),
                                    branchEnv,
                                    continuation);
                        } else {
                            runIfBranches(
                                    t,
                                    conditional,
                                    env,
                                    index + 1,
                                    continuation);
                        }
                    });
        }

        private void runMatchArms(
                SourceTask task,
                Ast.MatchStmt matched,
                Object subject,
                Env env,
                int index,
                Ast.MatchArm fallback,
                SourceFlowCont continuation) {
            if (index >= matched.arms().size()) {
                if (fallback == null) {
                    continuation.accept(
                            task,
                            SourceFlow.throwing(
                                    new IllegalStateException(
                                            "exhaustive match invariant violated")));
                    return;
                }
                LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                if (!patternMatches(
                        fallback.pattern(),
                        subject,
                        bindings)) {
                    continuation.accept(
                            task,
                            SourceFlow.throwing(
                                    new IllegalStateException(
                                            "match fallback did not accept subject")));
                    return;
                }
                Env selectedEnv = new Env(env);
                bindings.forEach(
                        (name, value) ->
                                selectedEnv.define(
                                        name,
                                        value,
                                        Ast.BindingKind.VAL));
                runBlock(
                        task,
                        fallback.body(),
                        selectedEnv,
                        continuation);
                return;
            }

            Ast.MatchArm arm = matched.arms().get(index);
            boolean catchAll =
                    arm.guard() == null
                            && (arm.pattern() instanceof Ast.WildcardPattern
                                    || arm.pattern() instanceof Ast.BindingPattern);
            if (!matched.ordered() && catchAll) {
                runMatchArms(
                        task,
                        matched,
                        subject,
                        env,
                        index + 1,
                        arm,
                        continuation);
                return;
            }

            LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
            if (!patternMatches(
                    arm.pattern(),
                    subject,
                    bindings)) {
                runMatchArms(
                        task,
                        matched,
                        subject,
                        env,
                        index + 1,
                        fallback,
                        continuation);
                return;
            }

            Env armEnv = new Env(env);
            bindings.forEach(
                    (name, value) ->
                            armEnv.define(
                                    name,
                                    value,
                                    Ast.BindingKind.VAL));

            if (arm.guard() == null) {
                runBlock(
                        task,
                        arm.body(),
                        armEnv,
                        continuation);
                return;
            }

            evalSuspendableExpr(
                    task,
                    arm.guard(),
                    armEnv,
                    (t, guard, failure) -> {
                        if (failure != null) {
                            continuation.accept(
                                    t,
                                    SourceFlow.throwing(failure));
                        } else if (truth(guard)) {
                            runBlock(
                                    t,
                                    arm.body(),
                                    armEnv,
                                    continuation);
                        } else {
                            runMatchArms(
                                    t,
                                    matched,
                                    subject,
                                    env,
                                    index + 1,
                                    fallback,
                                    continuation);
                        }
                    });
        }

        /**
         * A selected branch is a source block, not an exception boundary. Run
         * it on the resumable source frame so RETURN/BREAK/CONTINUE propagate
         * as SourceFlow rather than escaping as host RuntimeExceptions.
         * Blocking do-select is procedural: RETURN/BREAK/CONTINUE propagate
         * through the original source frame, including on resumed selections.
         * Detached legacy nb-select arms remain a separate continuation scope.
         */
        private void runSelectedArmSuspendable(
                SourceTask task,
                Ast.SelectStmt select,
                ChannelRuntime.SelectResult selected,
                Env parent,
                SourceFlowCont continuation) {
            if (selected.index() < 0 || selected.index() >= select.arms().size()) {
                continuation.accept(task, SourceFlow.throwing(
                        new IllegalStateException("selected arm index is out of range")));
                return;
            }
            Ast.SelectArm arm = select.arms().get(selected.index());
            Env armEnv = new Env(parent);
            if ((arm.operation() == Ast.ChannelOperation.READ
                    || arm.operation() == Ast.ChannelOperation.AWAIT)
                    && arm.bindingName() != null) {
                armEnv.define(arm.bindingName(), selected.value(), arm.bindingKind());
            }
            runBlock(task, arm.body(), armEnv, continuation);
        }

        private void runSelectSuspendable(
                SourceTask task,
                Ast.SelectStmt select,
                Env env,
                SourceFlowCont continuation) {
            // Reject detached static selection before evaluating case operands
            // or registering a winning read/write. Cancelling a Future after
            // selectAsync() may be too late to undo an immediate commit.
            if (select.mode() == Ast.WaitMode.NONBLOCKING
                    && !ActorRuntime.inActorExecution()) {
                continuation.accept(task, SourceFlow.throwing(
                        new IllegalStateException(
                                "nonblocking static select requires actor execution")));
                return;
            }
            // A blocking/nonblocking select arms callback or Future state.
            // Validate before selecting: late rejection could consume a
            // message, publish a send, or leave an armed callback behind.
            if (select.mode() != Ast.WaitMode.IMMEDIATE
                    && env.hasLiveMutexGuards()) {
                continuation.accept(task, SourceFlow.throwing(
                        new IllegalStateException(
                                "cannot arm select while holding a live MutexGuard")));
                return;
            }
            ChannelRuntime.SelectSet set =
                    buildStaticSelectSet(select, env);
            ChannelRuntime.SelectPolicy policy =
                    runtimeSelectPolicy(select.policy());

            if (select.mode() == Ast.WaitMode.IMMEDIATE) {
                java.util.Optional<ChannelRuntime.SelectResult> result;
                try {
                    result = set.trySelect(policy);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, SourceFlow.throwing(failure));
                    return;
                }
                if (result.isEmpty()) {
                    continuation.accept(task, SourceFlow.normal());
                } else {
                    runSelectedArmSuspendable(
                            task, select, result.get(), env, continuation);
                }
                return;
            }

            OresFuture<ChannelRuntime.SelectResult> future =
                    set.selectAsync(policy);
            if (select.mode() == Ast.WaitMode.NONBLOCKING) {
                // Actor admission was checked before buildStaticSelectSet.
                ActorRuntime.ContinuationTarget target =
                        context.actors().captureCurrentContinuationTarget();
                context.actors().enqueueOnCompletion(
                        future,
                        target,
                        (result, failure) -> {
                            if (failure != null) {
                                throw sourceFailure(failure);
                            }
                            try {
                                executeSelectedArm(
                                        select,
                                        result,
                                        env.snapshot(),
                                        true,
                                        true);
                            } catch (RuntimeException | Error callbackFailure) {
                                throw callbackFailure;
                            }
                        });
                continuation.accept(task, SourceFlow.normal());
                return;
            }

            // A blocking source select owns this newly registered operation,
            // unlike a general await of a caller-supplied shared Future.
            // Retire the registration on cancellation before publishing task
            // cleanup; wait for its physical notification drain before the
            // next source round or selected arm executes.
            OresFuture<Void> drained = ChannelRuntime.selectionDrained(future);
            SourceCleanupFrame cleanup = task.registerSourceCleanup((owner, finished) -> {
                future.cancel(false);
                owner.suspend(drained, (t, ignored, failure) ->
                        finished.accept(t, failure == null ? SourceFlow.normal()
                                : SourceFlow.throwing(OresFuture.unwrap(failure))));
            });
            SourceValueCont retire = (t, ignored, failure) -> {
                t.disarmSourceCleanup(cleanup);
                if (failure != null) {
                    continuation.accept(t, SourceFlow.throwing(OresFuture.unwrap(failure)));
                    return;
                }
                ChannelRuntime.SelectResult chosen;
                try {
                    chosen = future.join();
                } catch (RuntimeException | Error failed) {
                    continuation.accept(t, SourceFlow.throwing(failed));
                    return;
                }
                runSelectedArmSuspendable(t, select, chosen, env, continuation);
            };
            if (drained.isDone()) {
                Throwable failure = null;
                try { drained.join(); }
                catch (RuntimeException | Error failed) { failure = failed; }
                retire.accept(task, null, failure);
            } else {
                task.suspend(drained, retire);
            }
        }

        private void finishStructuredTaskScope(
                SourceTask task,
                TaskScope scope,
                SourceFlow flow,
                boolean supervise,
                SourceFlowCont continuation) {
            finishStructuredTaskScope(task, scope, flow, supervise, false, continuation);
        }

        private void finishStructuredTaskScope(
                SourceTask task,
                TaskScope scope,
                SourceFlow flow,
                boolean supervise,
                boolean cancelUnfinished,
                SourceFlowCont continuation) {
            boolean cancellingForUnwind =
                    cancelUnfinished || flow.kind() == SourceFlowKind.THROW;
            SourceFlow pending = flow;
            try {
                if (cancellingForUnwind) {
                    scope.cancel(cancelUnfinished
                            ? "source callable task scope exited"
                            : "source structured Task scope unwinding");
                } else {
                    scope.seal();
                }
            } catch (RuntimeException | Error failure) {
                pending = mergeCleanupFailure(pending, failure);
                cancellingForUnwind = true;
            }

            OresFuture<Void> drained = scope.getDone();
            SourceFlow pendingFlow = pending;
            boolean cleanupCancellation = cancellingForUnwind;

            if (drained.isDone()) {
                try {
                    drained.join();
                    continuation.accept(
                            task,
                            mergeStructuredChildOutcome(
                                    pendingFlow,
                                    scope,
                                    cleanupCancellation,
                                    supervise));
                } catch (RuntimeException | Error failure) {
                    continuation.accept(
                            task,
                            mergeCleanupFailure(pendingFlow, failure));
                }
                return;
            }

            task.suspend(
                    drained,
                    (resumed, ignored, failure) -> {
                        if (failure != null) {
                            continuation.accept(
                                    resumed,
                                    mergeCleanupFailure(
                                            pendingFlow,
                                            OresFuture.unwrap(failure)));
                            return;
                        }
                        continuation.accept(
                                resumed,
                                mergeStructuredChildOutcome(
                                        pendingFlow,
                                        scope,
                                        cleanupCancellation,
                                        supervise));
                    });
        }

        private SourceFlow mergeStructuredChildOutcome(
                SourceFlow flow,
                TaskScope scope,
                boolean cancellationWasCleanup,
                boolean supervise) {
            dev.oreslang.runtime.TaskHandle.TaskOutcome<?> outcome =
                    scope.firstNonSuccessOutcome();
            if (outcome == null
                    || outcome instanceof dev.oreslang.runtime.TaskHandle.Success<?>) {
                return flow;
            }
            if (outcome instanceof dev.oreslang.runtime.TaskHandle.Failed<?> failed) {
                // supervise: an ordinary child failure is the owner's to
                // inspect via get_done(). A panic or failed cleanup still
                // escapes: neither may be silently absorbed.
                if (supervise
                        && !(failed.failure() instanceof dev.oreslang.runtime.UntrappableTaskFailure)
                        && !(failed.failure() instanceof dev.oreslang.runtime.TaskOwnedLeases.CleanupFailure)
                        && !(failed.failure() instanceof OresScheduler.CleanupIncompleteError)) {
                    return flow;
                }
                return mergeCleanupFailure(flow, failed.failure());
            }
            if (outcome instanceof dev.oreslang.runtime.TaskHandle.Cancelled<?>) {
                // Like Kotlin: a cancelled child does not fail its parent.
                // Its only cancellers are its owner (via its task handle) and
                // this scope's own unwind. Failures are recorded ahead of
                // cancellations by TaskScope, so none is hidden here.
                return flow;
            }
            throw new IllegalStateException(
                    "unknown structured Task child outcome " + outcome);
        }

        private void runForSuspendable(
                SourceTask task,
                Ast.ForStmt loop,
                Env parent,
                SourceFlowCont continuation) {
            Env loopEnv = new Env(parent);
            if (loop.initializer() == null) {
                runForIteration(
                        task,
                        loop,
                        loopEnv,
                        continuation);
                return;
            }

            runSuspendableStatement(
                    task,
                    loop.initializer(),
                    loopEnv,
                    new ArrayDeque<>(),
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.NORMAL) {
                            runForIteration(
                                    t,
                                    loop,
                                    loopEnv,
                                    continuation);
                        } else {
                            continuation.accept(t, flow);
                        }
                    });
        }

        private void runForIteration(
                SourceTask task,
                Ast.ForStmt loop,
                Env loopEnv,
                SourceFlowCont continuation) {
            if (loop.condition() == null) {
                runForBody(
                        task,
                        loop,
                        loopEnv,
                        continuation);
                return;
            }

            evalSuspendableExpr(
                    task,
                    loop.condition(),
                    loopEnv,
                    (t, condition, failure) -> {
                        if (failure != null) {
                            continuation.accept(
                                    t,
                                    SourceFlow.throwing(failure));
                        } else if (!truth(condition)) {
                            continuation.accept(
                                    t,
                                    SourceFlow.normal());
                        } else {
                            runForBody(
                                    t,
                                    loop,
                                    loopEnv,
                                    continuation);
                        }
                    });
        }

        private void runForBody(
                SourceTask task,
                Ast.ForStmt loop,
                Env loopEnv,
                SourceFlowCont continuation) {
            runBlock(
                    task,
                    loop.body(),
                    loopEnv,
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.BREAK) {
                            continuation.accept(
                                    t,
                                    SourceFlow.normal());
                        } else if (flow.kind() == SourceFlowKind.RETURN
                                || flow.kind() == SourceFlowKind.THROW) {
                            continuation.accept(t, flow);
                        } else {
                            if (loop.update() == null) {
                                t.scheduleLoopContinuation(
                                        loopEnv,
                                        (resumed, ignored, failure) -> {
                                            if (failure != null) {
                                                continuation.accept(
                                                        resumed, SourceFlow.throwing(failure));
                                            } else {
                                                runForIteration(
                                                        resumed, loop, loopEnv, continuation);
                                            }
                                        });
                            } else {
                                if (coverage != null) coverage.enterStatement(loop.update());
                                evalSuspendableExpr(
                                        t,
                                        loop.update(),
                                        loopEnv,
                                        (t2, ignored, failure) -> {
                                            if (failure != null) {
                                                continuation.accept(
                                                        t2,
                                                        SourceFlow.throwing(
                                                                failure));
                                            } else {
                                                t2.scheduleLoopContinuation(
                                                        loopEnv,
                                                        (resumed, ignoredResumeValue, failure2) -> {
                                                            if (failure2 != null) {
                                                                continuation.accept(
                                                                        resumed, SourceFlow.throwing(failure2));
                                                            } else {
                                                                runForIteration(
                                                                        resumed, loop, loopEnv, continuation);
                                                            }
                                                        });
                                            }
                                        });
                            }
                        }
                    });
        }

        private void runDoWhileSuspendable(
                SourceTask task,
                Ast.DoWhileStmt loop,
                Env env,
                SourceFlowCont continuation) {
            runBlock(
                    task,
                    loop.body(),
                    env,
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.BREAK) {
                            continuation.accept(
                                    t,
                                    SourceFlow.normal());
                            return;
                        }
                        if (flow.kind() == SourceFlowKind.RETURN
                                || flow.kind() == SourceFlowKind.THROW) {
                            continuation.accept(t, flow);
                            return;
                        }

                        // NORMAL and CONTINUE both reach the post-test.
                        evalSuspendableExpr(
                                t,
                                loop.condition(),
                                env,
                                (t2, condition, failure) -> {
                                    if (failure != null) {
                                        continuation.accept(
                                                t2,
                                                SourceFlow.throwing(failure));
                                    } else if (truth(condition)) {
                                        t2.scheduleLoopContinuation(
                                                env,
                                                (resumed, ignored, resumeFailure) -> {
                                                    if (resumeFailure != null) {
                                                        continuation.accept(
                                                                resumed,
                                                                SourceFlow.throwing(resumeFailure));
                                                    } else {
                                                        runDoWhileSuspendable(
                                                                resumed,
                                                                loop,
                                                                env,
                                                                continuation);
                                                    }
                                                });
                                    } else {
                                        continuation.accept(
                                                t2,
                                                SourceFlow.normal());
                                    }
                                });
                    });
        }

        private void runLoopSuspendable(
                SourceTask task,
                Ast.LoopStmt loop,
                Env env,
                SourceFlowCont continuation) {
            runBlock(
                    task,
                    loop.body(),
                    env,
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.BREAK) {
                            continuation.accept(
                                    t,
                                    SourceFlow.normal());
                        } else if (flow.kind() == SourceFlowKind.RETURN
                                || flow.kind() == SourceFlowKind.THROW) {
                            continuation.accept(t, flow);
                        } else {
                            t.scheduleLoopContinuation(
                                    env,
                                    (resumed, ignored, failure) -> {
                                        if (failure != null) {
                                            continuation.accept(
                                                    resumed, SourceFlow.throwing(failure));
                                        } else {
                                            runLoopSuspendable(
                                                    resumed, loop, env, continuation);
                                        }
                                    });
                        }
                    });
        }

        private GeneratorRuntime.AsyncGenerator<?> sourceAsyncGenerator(Object value, Env env) {
            if (value instanceof GeneratorRuntime.AsyncGenerator<?> generator) return generator;
            if (value instanceof ActorRuntime.ActorOutputStream<?> rawOutputs) {
                @SuppressWarnings("unchecked")
                ActorRuntime.ActorOutputStream<Object> outputs =
                        (ActorRuntime.ActorOutputStream<Object>) rawOutputs;
                return GeneratorRuntime.asyncGenerator(
                        context.asyncRuntime(),
                        emitter -> {
                            for (;;) {
                                OresFuture<GeneratorRuntime.Step<ActorRuntime.ActorOutput<Object>>> pending =
                                        outputs.next();
                                GeneratorRuntime.Step<ActorRuntime.ActorOutput<Object>> step;
                                try {
                                    step = AsyncRuntime.await(pending);
                                } catch (java.util.concurrent.CancellationException cancelled) {
                                    pending.cancel(false);
                                    throw cancelled;
                                }
                                if (step.done()) return;
                                emitter.emit(step.value());
                            }
                        });
            }
            if (value instanceof OresObject object) {
                Ast.MethodDecl iterator = findMethod(object.klass,
                        CallableSelector.instance("Symbol.asyncIterator", 0));
                if (iterator != null) {
                    object.owner.requireClassMemberVisible(iterator.visibility(),
                            object.owner.declaringClass(iterator), env.accessClass(), "method", iterator.name());
                    return sourceAsyncGenerator(callMethod(object, iterator, List.of()), env);
                }
            }
            Iterable<?> synchronous = iterableValues(value, env);
            return GeneratorRuntime.asyncGenerator(context.asyncRuntime(), emitter -> {
                try {
                    for (Object item : synchronous) emitter.emit(item);
                } finally {
                    closeIterable(synchronous);
                }
            });
        }

        /**
         * A generator/iterator close is requested at most once. Ordinary
         * completion and cancellation may race while close() itself is
         * asynchronous; both await the SAME physical producer finalizer.
         */
        private final class SourceOwnedClose {
            private final java.util.function.Supplier<OresFuture<Void>> releaseAsync;
            private OresFuture<Void> closing;

            SourceOwnedClose(Runnable release) {
                Objects.requireNonNull(release, "release");
                this.releaseAsync = () -> {
                    try {
                        return context.asyncRuntime().submit(() -> {
                            release.run();
                            return null;
                        });
                    } catch (RuntimeException | Error failure) {
                        return OresFuture.failed(failure);
                    }
                };
            }

            SourceOwnedClose(java.util.function.Supplier<OresFuture<Void>> releaseAsync) {
                this.releaseAsync = Objects.requireNonNull(releaseAsync, "releaseAsync");
            }

            synchronized OresFuture<Void> closeOnce() {
                if (closing == null) {
                    try {
                        closing = Objects.requireNonNull(
                                releaseAsync.get(),
                                "async iterator close returned null Future");
                    } catch (RuntimeException | Error failure) {
                        closing = OresFuture.failed(failure);
                    }
                }
                return closing;
            }
        }

        private void runAsyncForOf(SourceTask task, Object value, Env env,
                List<Ast.Stmt> body, java.util.function.BiConsumer<Env, Object> bind,
                SourceFlowCont continuation) {
            GeneratorRuntime.AsyncGenerator<?> generator = sourceAsyncGenerator(value, env);
            SourceOwnedClose closer = new SourceOwnedClose(
                    (java.util.function.Supplier<OresFuture<Void>>) generator::closeAsync);
            SourceCleanupFrame registered = task.registerSourceCleanup(
                    (owner, completed) -> finishAsyncForOf(owner, closer,
                            SourceFlow.throwing(owner.cancellationCause), completed));
            runAsyncForOfIteration(task, generator, closer, env, body, bind,
                    (owner, flow) -> {
                        owner.disarmSourceCleanup(registered);
                        continuation.accept(owner, flow);
                    });
        }

        private void finishSourceIterable(SourceTask task, SourceOwnedClose closer,
                SourceFlow flow, SourceFlowCont continuation) {
            if (closer == null) {
                continuation.accept(task, flow);
                return;
            }
            task.suspend(closer.closeOnce(), (t, ignored, failure) ->
                    continuation.accept(t,
                            failure == null ? flow : mergeCleanupFailure(flow, failure)));
        }

        private void finishAsyncForOf(SourceTask task, SourceOwnedClose closer,
                SourceFlow flow, SourceFlowCont continuation) {
            task.suspend(closer.closeOnce(), (t, ignored, failure) ->
                    continuation.accept(t,
                            failure == null ? flow : mergeCleanupFailure(flow, failure)));
        }

        private void runAsyncForOfIteration(SourceTask task, GeneratorRuntime.AsyncGenerator<?> generator,
                SourceOwnedClose closer, Env env, List<Ast.Stmt> body,
                java.util.function.BiConsumer<Env, Object> bind,
                SourceFlowCont continuation) {
            task.suspend(generator.nextStep(), (t, value, failure) -> {
                if (failure != null) {
                    finishAsyncForOf(t, closer, SourceFlow.throwing(failure), continuation);
                    return;
                }
                GeneratorRuntime.Step<?> step = (GeneratorRuntime.Step<?>) value;
                if (step.done()) {
                    finishAsyncForOf(t, closer, SourceFlow.normal(), continuation);
                    return;
                }
                Env iteration = new Env(env);
                try {
                    bind.accept(iteration, step.value());
                } catch (RuntimeException | Error bindingFailure) {
                    finishAsyncForOf(t, closer, SourceFlow.throwing(bindingFailure), continuation);
                    return;
                }
                runBlock(t, body, iteration, (t2, flow) -> {
                    if (flow.kind() == SourceFlowKind.BREAK) {
                        finishAsyncForOf(t2, closer, SourceFlow.normal(), continuation);
                    } else if (flow.kind() == SourceFlowKind.RETURN || flow.kind() == SourceFlowKind.THROW) {
                        finishAsyncForOf(t2, closer, flow, continuation);
                    } else {
                        runAsyncForOfIteration(t2, generator, closer, env, body, bind, continuation);
                    }
                });
            });
        }

        private void runForOfIteration(
                SourceTask task,
                Ast.ForOfStmt loop,
                Env env,
                java.util.Iterator<?> items,
                int index,
                SourceFlowCont continuation) {
            if (!items.hasNext()) {
                continuation.accept(task, SourceFlow.normal());
                return;
            }

            Env iteration = new Env(env);
            iteration.define(
                    loop.bindingName(),
                    items.next(),
                    loop.bindingKind());

            runBlock(
                    task,
                    loop.body(),
                    iteration,
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.BREAK) {
                            continuation.accept(t, SourceFlow.normal());
                        } else if (flow.kind() == SourceFlowKind.RETURN
                                || flow.kind() == SourceFlowKind.THROW) {
                            continuation.accept(t, flow);
                        } else {
                            t.scheduleLoopContinuation(
                                    env,
                                    (resumed, ignored, failure) -> {
                                        if (failure != null) {
                                            continuation.accept(
                                                    resumed, SourceFlow.throwing(failure));
                                        } else {
                                            runForOfIteration(
                                                    resumed, loop, env, items, index + 1,
                                                    continuation);
                                        }
                                    });
                        }
                    });
        }

        private void runForOfDestructureIteration(
                SourceTask task,
                Ast.ForOfDestructureStmt loop,
                Env env,
                java.util.Iterator<?> items,
                int index,
                SourceFlowCont continuation) {
            if (!items.hasNext()) {
                continuation.accept(task, SourceFlow.normal());
                return;
            }

            List<?> parts = asSequence(items.next());
            if (parts.size() != loop.bindings().size()) {
                continuation.accept(
                        task,
                        SourceFlow.throwing(
                                new IllegalArgumentException(
                                        "for-of destructure arity mismatch")));
                return;
            }

            Env iteration = new Env(env);
            for (int i = 0; i < parts.size(); i++) {
                Ast.DestructureBinding binding = loop.bindings().get(i);
                if (!binding.isDiscard()) {
                    iteration.define(
                            binding.name(),
                            parts.get(i),
                            binding.kind());
                }
            }

            runBlock(
                    task,
                    loop.body(),
                    iteration,
                    (t, flow) -> {
                        if (flow.kind() == SourceFlowKind.BREAK) {
                            continuation.accept(t, SourceFlow.normal());
                        } else if (flow.kind() == SourceFlowKind.RETURN
                                || flow.kind() == SourceFlowKind.THROW) {
                            continuation.accept(t, flow);
                        } else {
                            t.scheduleLoopContinuation(
                                    env,
                                    (resumed, ignored, failure) -> {
                                        if (failure != null) {
                                            continuation.accept(
                                                    resumed, SourceFlow.throwing(failure));
                                        } else {
                                            runForOfDestructureIteration(
                                                    resumed, loop, env, items, index + 1,
                                                    continuation);
                                        }
                                    });
                        }
                    });
        }

        @FunctionalInterface
        private interface SourceConditionCont {
            void accept(SourceTask task, ConditionResult condition, Throwable failure);
        }

        private void evalSuspendableCondition(
                SourceTask task,
                Ast.Expr condition,
                Env env,
                SourceConditionCont continuation) {
            if (condition instanceof Ast.BinaryExpr binary
                    && binary.operator().equals("&&")) {
                evalSuspendableCondition(
                        task,
                        binary.left(),
                        env,
                        (t, left, failure) -> {
                            if (failure != null || !left.matched()) {
                                continuation.accept(t, left, failure);
                                return;
                            }
                            // The right operand sees bindings established by the
                            // left operand, as in the synchronous condition path.
                            Env rightEnv = new Env(env);
                            left.bindings().forEach((name, value) ->
                                    rightEnv.define(name, value, Ast.BindingKind.VAL));
                            evalSuspendableCondition(
                                    t,
                                    binary.right(),
                                    rightEnv,
                                    (t2, right, rightFailure) -> {
                                        if (rightFailure != null) {
                                            continuation.accept(t2, null, rightFailure);
                                        } else {
                                            continuation.accept(t2,
                                                    mergeConditionBindings(left, right), null);
                                        }
                                    });
                        });
                return;
            }

            if (condition instanceof Ast.TypeTestExpr test) {
                evalSuspendableExpr(
                        task,
                        test.value(),
                        env,
                        (t, value, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            boolean matched =
                                    oresTypeMatches(
                                            value,
                                            test.targetType());
                            if (matched && test.binding() != null) {
                                continuation.accept(
                                        t,
                                        new ConditionResult(
                                                true,
                                                java.util.Collections.singletonMap(test.binding(), value)),
                                        null);
                            } else {
                                continuation.accept(
                                        t,
                                        matched
                                                ? ConditionResult.match()
                                                : ConditionResult.noMatch(),
                                        null);
                            }
                        });
                return;
            }

            if (condition instanceof Ast.PatternTestExpr test) {
                evalSuspendableExpr(
                        task,
                        test.value(),
                        env,
                        (t, value, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            LinkedHashMap<String, Object> bindings =
                                    new LinkedHashMap<>();
                            boolean matched =
                                    patternMatches(
                                            test.pattern(),
                                            value,
                                            bindings);
                            continuation.accept(
                                    t,
                                    matched
                                            ? new ConditionResult(
                                                    true,
                                                    immutableBindings(bindings))
                                            : ConditionResult.noMatch(),
                                    null);
                        });
                return;
            }

            evalSuspendableExpr(
                    task,
                    condition,
                    env,
                    (t, value, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        continuation.accept(
                                t,
                                truth(value)
                                        ? ConditionResult.match()
                                        : ConditionResult.noMatch(),
                                null);
                    });
        }

        // Snapshot source-order bindings without discarding null guest values.
        // Map.copyOf/Map.of reject null and could fail after a pattern matched.
        private static Map<String, Object> immutableBindings(
                Map<String, Object> values) {
            return java.util.Collections.unmodifiableMap(
                    new LinkedHashMap<>(values));
        }

        private ConditionResult mergeConditionBindings(
                ConditionResult left,
                ConditionResult right) {
            if (!left.matched() || !right.matched()) {
                return ConditionResult.noMatch();
            }
            LinkedHashMap<String, Object> bindings =
                    new LinkedHashMap<>(left.bindings());
            for (Map.Entry<String, Object> entry : right.bindings().entrySet()) {
                if (bindings.containsKey(entry.getKey())) {
                    throw new IllegalStateException(
                            "condition pattern binds '" + entry.getKey() + "' more than once");
                }
                bindings.put(entry.getKey(), entry.getValue());
            }
            return new ConditionResult(true, immutableBindings(bindings));
        }

        private void evalSuspendableExpr(
                SourceTask task,
                Ast.Expr expr,
                Env env,
                SourceValueCont downstream) {
            // Deliver the non-suspending hot path outside the evaluation catch.
            boolean canSuspend;
            try {
                canSuspend = expressionMaySuspend(expr);
            } catch (RuntimeException | Error failure) {
                downstream.accept(task, null, failure);
                return;
            }
            if (!canSuspend) {
                Object value;
                try {
                    value = eval(expr, env);
                } catch (RuntimeException | Error failure) {
                    downstream.accept(task, null, failure);
                    return;
                }
                downstream.accept(task, value, null);
                return;
            }

            // Resumable expressions have exactly one terminal delivery.
            java.util.concurrent.atomic.AtomicBoolean delivered =
                    new java.util.concurrent.atomic.AtomicBoolean();
            SourceValueCont continuation = (resumedTask, value, failure) -> {
                if (!delivered.compareAndSet(false, true)) {
                    // A failure raised by the first delivery reaches here through a nested
                    // catch. Rethrow it: the downstream already owns it, and an ISE would mask it.
                    if (failure instanceof RuntimeException runtime) throw runtime;
                    if (failure instanceof Error error) throw error;
                    throw new IllegalStateException(
                            "suspendable expression completed more than once");
                }
                downstream.accept(resumedTask, value, failure);
            };
            try {
                if (expr instanceof Ast.MatchExpr matched) {
                    // Evaluate the subject once on the SourceTask. In
                    // particular, an awaited subject must not be replayed
                    // after a losing guard or after resumption.
                    evalSuspendableExpr(
                            task,
                            matched.subject(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                } else {
                                    evalSuspendableValueMatchArm(
                                            t, matched, value, env, 0, continuation);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.AwaitExpr awaited) {
                    evalSuspendableExpr(
                            task,
                            awaited.expression(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(
                                            t,
                                            null,
                                            failure);
                                } else {
                                    suspendOnAwaitable(
                                            t,
                                            value,
                                            env,
                                            continuation);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.ChannelOpExpr operation) {
                    evalSuspendableChannel(
                            task,
                            operation,
                            env,
                            continuation);
                    return;
                }

                if (expr instanceof Ast.SelectExpr valueSelect
                        && valueSelect.select().mode() == Ast.WaitMode.BLOCKING) {
                    // await select: suspend the task (never the carrier) until
                    // one arm commits, then evaluate that arm's value, which may
                    // itself suspend.
                    SourceValueCont winner = (t, value, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        ChannelRuntime.SelectResult result = (ChannelRuntime.SelectResult) value;
                        Ast.SelectArm arm = valueSelect.select().arms().get(result.index());
                        Env armEnv = new Env(env);
                        if ((arm.operation() == Ast.ChannelOperation.READ
                                || arm.operation() == Ast.ChannelOperation.AWAIT)
                                && arm.bindingName() != null) {
                            armEnv.define(arm.bindingName(), result.value(), arm.bindingKind());
                        }
                        evalSuspendableExpr(t, valueSelect.armValues().get(result.index()),
                                armEnv, continuation);
                    };
                    OresFuture<ChannelRuntime.SelectResult> future;
                    PreparedSelection prepared;
                    try {
                        if (env.hasLiveMutexGuards()) {
                            throw new IllegalStateException(
                                    "cannot arm select while holding a live MutexGuard");
                        }
                        prepared = new PreparedSelection(valueSelect.select(), env);
                        future = prepared.hasLines ? null : prepared.selectSet().selectAsync(prepared.policy);
                    } catch (RuntimeException | Error failure) {
                        continuation.accept(task, null, failure);
                        return;
                    }
                    if (prepared.hasLines) {
                        prepared.start(task, winner);
                        return;
                    }
                    if (future.isDone()) {
                        Object chosen;
                        try {
                            chosen = future.join();
                        } catch (RuntimeException | Error failure) {
                            continuation.accept(task, null, failure);
                            return;
                        }
                        task.dispatchImmediateSourceCallback(() -> winner.accept(task, chosen, null));
                        return;
                    }
                    task.suspend(future, winner);
                    return;
                }

                if (expr instanceof Ast.DynamicSelectExpr selected) {
                    evalSuspendableExpr(
                            task,
                            selected.cases(),
                            env,
                            (t, cases, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                try {
                                    ChannelRuntime.SelectSet set =
                                            asSelectSet(cases);
                                    ChannelRuntime.SelectPolicy policy =
                                            runtimeSelectPolicy(
                                                    selected.policy());
                                    if (selected.mode()
                                            == Ast.WaitMode.IMMEDIATE) {
                                        java.util.Optional<
                                                ChannelRuntime.SelectResult> result =
                                                set.trySelect(policy);
                                        continuation.accept(
                                                t,
                                                result.isPresent()
                                                        ? new OptionValue(
                                                                true,
                                                                result.get())
                                                        : new OptionValue(
                                                                false,
                                                                null),
                                                null);
                                        return;
                                    }
                                    if (env.hasLiveMutexGuards()) {
                                        throw new IllegalStateException(
                                                "cannot arm select while holding a live MutexGuard");
                                    }
                                    OresFuture<
                                            ChannelRuntime.SelectResult> future =
                                            set.selectAsync(policy);
                                    if (selected.mode()
                                            == Ast.WaitMode.NONBLOCKING) {
                                        continuation.accept(
                                                t,
                                                wrapFutureSome(future),
                                                null);
                                        return;
                                    }
                                    if (future.isDone()) {
                                        continuation.accept(
                                                t,
                                                new OptionValue(
                                                        true,
                                                        future.join()),
                                                null);
                                        return;
                                    }
                                    t.suspend(
                                            future,
                                            (t2, value, failure2) ->
                                                    continuation.accept(
                                                            t2,
                                                            failure2 == null
                                                                    ? new OptionValue(
                                                                            true,
                                                                            value)
                                                                    : null,
                                                            failure2));
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(
                                            t,
                                            null,
                                            failure2);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.TrapExpr trapped) {
                    evalSuspendableExpr(task, trapped.expression(), env,
                            (t, value, failure) -> {
                                if (failure == null) {
                                    continuation.accept(t, trapOk(value), null);
                                } else if (failure instanceof RuntimeException ordinary
                                        && isTrappableFailure(ordinary)) {
                                    continuation.accept(t, trapErr(ordinary), null);
                                } else {
                                    continuation.accept(t, null, failure);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.UnaryExpr unary) {
                    evalSuspendableExpr(
                            task,
                            unary.operand(),
                            env,
                            (t, value, failure) ->
                                    continuation.accept(
                                            t,
                                            failure == null
                                                    ? unaryValue(
                                                            unary.operator(),
                                                            value)
                                                    : null,
                                            failure));
                    return;
                }

                if (expr instanceof Ast.BinaryExpr binary) {
                    if (binary.operator().equals("pipe")) {
                        // Defense in depth: never spawn or inspect either stage
                        // if an untyped graph operator reaches guest evaluation.
                        continuation.accept(task, null, new IllegalStateException(
                                "actor pipe graph is not implemented; no stages were spawned"));
                        return;
                    }
                    if (binary.operator().equals("&&")) {
                        evalSuspendableExpr(
                                task,
                                binary.left(),
                                env,
                                (t, left, failure) -> {
                                    if (failure != null) {
                                        continuation.accept(t, null, failure);
                                    } else if (!truth(left)) {
                                        continuation.accept(t, false, null);
                                    } else {
                                        evalSuspendableExpr(
                                                t,
                                                binary.right(),
                                                env,
                                                continuation);
                                    }
                                });
                        return;
                    }

                    if (binary.operator().equals("||")) {
                        evalSuspendableExpr(
                                task,
                                binary.left(),
                                env,
                                (t, left, failure) -> {
                                    if (failure != null) {
                                        continuation.accept(t, null, failure);
                                    } else if (truth(left)) {
                                        continuation.accept(t, true, null);
                                    } else {
                                        evalSuspendableExpr(
                                                t,
                                                binary.right(),
                                                env,
                                                continuation);
                                    }
                                });
                        return;
                    }

                    // Unlike && and ||, integer XOR is eager. The two operands
                    // can each suspend, so preserve actor-task continuation
                    // order and complete the continuation exactly once.
                    if (binary.operator().equals("^^")) {
                        evalSuspendableExpr(
                                task, binary.left(), env,
                                (t, left, failure) -> {
                                    if (failure != null) {
                                        continuation.accept(t, null, failure);
                                        return;
                                    }
                                    evalSuspendableExpr(
                                            t, binary.right(), env,
                                            (t2, right, failure2) -> {
                                                if (failure2 != null) {
                                                    continuation.accept(t2, null, failure2);
                                                    return;
                                                }
                                                final long result;
                                                try {
                                                    result = integralLong(left) ^ integralLong(right);
                                                } catch (RuntimeException | Error evaluationFailure) {
                                                    continuation.accept(t2, null, evaluationFailure);
                                                    return;
                                                }
                                                // Do not catch an exception raised by a downstream
                                                // continuation and then call it a second time.
                                                continuation.accept(t2, result, null);
                                            });
                                });
                        return;
                    }

                    evalSuspendableExpr(
                            task,
                            binary.left(),
                            env,
                            (t, left, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                evalSuspendableExpr(
                                        t,
                                        binary.right(),
                                        env,
                                        (t2, right, failure2) -> {
                                            if (failure2 != null) {
                                                continuation.accept(
                                                        t2,
                                                        null,
                                                        failure2);
                                            } else {
                                                try {
                                                    Object result =
                                                            binary(
                                                                    binary.operator(),
                                                                    left,
                                                                    right);
                                                    continuation.accept(
                                                            t2,
                                                            result,
                                                            null);
                                                } catch (RuntimeException | Error failure3) {
                                                    continuation.accept(
                                                            t2,
                                                            null,
                                                            failure3);
                                                }
                                            }
                                        });
                            });
                    return;
                }

                if (expr instanceof Ast.ConditionalExpr conditional) {
                    evalSuspendableExpr(
                            task,
                            conditional.condition(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                } else {
                                    evalSuspendableExpr(
                                            t,
                                            truth(value)
                                                    ? conditional.whenTrue()
                                                    : conditional.whenFalse(),
                                            env,
                                            continuation);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.TypeTestExpr test) {
                    evalSuspendableExpr(
                            task,
                            test.value(),
                            env,
                            (t, value, failure) ->
                                    continuation.accept(
                                            t,
                                            failure == null
                                                    ? oresTypeMatches(
                                                            value,
                                                            test.targetType())
                                                    : null,
                                            failure));
                    return;
                }

                if (expr instanceof Ast.PatternTestExpr test) {
                    evalSuspendableExpr(
                            task,
                            test.value(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                continuation.accept(
                                        t,
                                        patternMatches(
                                                test.pattern(),
                                                value,
                                                new LinkedHashMap<>()),
                                        null);
                            });
                    return;
                }

                if (expr instanceof Ast.CaptureExpr capture) {
                    evalSuspendableExpr(task, capture.value(), env, (t, value, failure) -> {
                        if (failure != null) { continuation.accept(t, null, failure); return; }
                        env.define(capture.name(), value, Ast.BindingKind.LET);
                        continuation.accept(t, value, null);
                    });
                    return;
                }

                if (expr instanceof Ast.CastExpr cast) {
                    evalSuspendableExpr(
                            task,
                            cast.value(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                try {
                                    if (cast.mode() == Ast.CastMode.STATIC_CALLABLE) {
                                        continuation.accept(t, value, null);
                                        return;
                                    }
                                    boolean matches =
                                            oresTypeMatches(
                                                    value,
                                                    cast.targetType());
                                    if (cast.mode()
                                            == Ast.CastMode.OPTIONAL) {
                                        continuation.accept(
                                                t,
                                                new OptionValue(
                                                        matches,
                                                        matches ? value : null),
                                                null);
                                    } else if (!matches) {
                                        continuation.accept(
                                                t,
                                                null,
                                                new OresCastError(
                                                        "cannot cast runtime type "
                                                                + oresRuntimeTypeName(value)
                                                                + " to "
                                                                + cast.targetType().name()));
                                    } else {
                                        continuation.accept(t, value, null);
                                    }
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(t, null, failure2);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.RuntimeCallExpr runtime) {
                    evalSuspendableRuntimeCall(task, runtime, env, continuation);
                    return;
                }

                if (expr instanceof Ast.MemberExpr member) {
                    if (isImportsMember(member) || isPkgRootMember(member)) {
                        try {
                            continuation.accept(task, null,
                                    isImportsMember(member)
                                            ? new IllegalArgumentException(
                                                    "imports::" + member.member() + " is direct-call-only")
                                            : new IllegalArgumentException(
                                                    "pkg::" + member.member() + " is direct-call-only"));
                        } catch (RuntimeException | Error failure) {
                            continuation.accept(task, null, failure);
                        }
                        return;
                    }
                    // Nullary nominal enum variants are values even in
                    // suspendable evaluation. Resolve before evaluating the
                    // namespace name, which is compile-time-only.
                    if (member.receiver() instanceof Ast.NameExpr enumOwner
                            && env.lookup(enumOwner.name()) == Env.MISSING) {
                        NominalEnumRegistry.Case enumCase = nominalEnums.caseOrNull(
                                enumOwner.name() + "." + member.member());
                        if (enumCase != null) {
                            try {
                                continuation.accept(
                                        task,
                                        constructNominalEnum(enumCase, List.of()),
                                        null);
                            } catch (RuntimeException | Error failure) {
                                continuation.accept(task, null, failure);
                            }
                            return;
                        }
                    }
                    evalSuspendableExpr(
                            task,
                            member.receiver(),
                            env,
                            (t, receiver, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                try {
                                    continuation.accept(
                                            t,
                                            member(
                                                    receiver,
                                                    member.member(),
                                                    env),
                                            null);
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(t, null, failure2);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.IndexExpr index) {
                    evalSuspendableExpr(
                            task,
                            index.receiver(),
                            env,
                            (t, receiver, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                evalSuspendableExpr(
                                        t,
                                        index.index(),
                                        env,
                                        (t2, key, failure2) -> {
                                            if (failure2 != null) {
                                                continuation.accept(
                                                        t2,
                                                        null,
                                                        failure2);
                                                return;
                                            }
                                            try {
                                                continuation.accept(
                                                        t2,
                                                        indexValue(
                                                                receiver,
                                                                key,
                                                                env,
                                                                index.receiver()),
                                                        null);
                                            } catch (RuntimeException | Error failure3) {
                                                continuation.accept(
                                                        t2,
                                                        null,
                                                        failure3);
                                            }
                                        });
                            });
                    return;
                }

                if (expr instanceof Ast.AssignExpr assignment) {
                    evalSuspendableExpr(
                            task,
                            assignment.value(),
                            env,
                            (t, value, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                if (assignment.target() instanceof Ast.IndexExpr target) {
                                    // Computed writes must use the same suspension-aware
                                    // receiver/key lowering as computed reads. Evaluating
                                    // the target through synchronous eval() here rejects a
                                    // legal awaited/delayed key after the RHS has completed.
                                    // Preserve the language's existing RHS-first assignment
                                    // order while evaluating receiver and key exactly once.
                                    evalSuspendableExpr(
                                            t,
                                            target.receiver(),
                                            env,
                                            (t2, receiver, receiverFailure) -> {
                                                if (receiverFailure != null) {
                                                    continuation.accept(
                                                            t2,
                                                            null,
                                                            receiverFailure);
                                                    return;
                                                }
                                                evalSuspendableExpr(
                                                        t2,
                                                        target.index(),
                                                        env,
                                                        (t3, key, keyFailure) -> {
                                                            if (keyFailure != null) {
                                                                continuation.accept(
                                                                        t3,
                                                                        null,
                                                                        keyFailure);
                                                                return;
                                                            }
                                                            try {
                                                                continuation.accept(
                                                                        t3,
                                                                        assignIndexValue(
                                                                                receiver,
                                                                                key,
                                                                                value,
                                                                                env,
                                                                                target.receiver()),
                                                                        null);
                                                            } catch (RuntimeException | Error failure2) {
                                                                continuation.accept(
                                                                        t3,
                                                                        null,
                                                                        failure2);
                                                            }
                                                        });
                                            });
                                    return;
                                }
                                try {
                                    continuation.accept(
                                            t,
                                            assignEvaluated(
                                                    assignment.target(),
                                                    value,
                                                    env),
                                            null);
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(t, null, failure2);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.CallExpr call) {
                    evalSuspendableCall(
                            task,
                            call,
                            env,
                            continuation);
                    return;
                }

                if (expr instanceof Ast.NewExpr created) {
                    rejectUnloweredNamedArguments(
                            created.arguments(), "suspendable constructor");
                    evalSuspendableArguments(
                            task,
                            created.arguments(),
                            env,
                            (t, values, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                try {
                                    continuation.accept(
                                            t,
                                            instantiateEvaluated(
                                                    created,
                                                    values,
                                                    env),
                                            null);
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(t, null, failure2);
                                }
                            });
                    return;
                }

                if (expr instanceof Ast.ListExpr list) {
                    evalSuspendableArguments(
                            task,
                            list.elements(),
                            env,
                            (t, values, failure) ->
                                    continuation.accept(
                                            t,
                                            failure == null
                                                    // Async guest List literals must remain mutable
                                                    // like the synchronous eval(ListExpr) path.
                                                    ? nativeAttoListLiteral(values)
                                                    : null,
                                            failure));
                    return;
                }

                if (expr instanceof Ast.TupleExpr tuple) {
                    evalSuspendableArguments(
                            task,
                            tuple.elements(),
                            env,
                            (t, values, failure) ->
                                    continuation.accept(
                                            t,
                                            failure == null
                                                    ? new TupleList(List.copyOf(values))
                                                    : null,
                                            failure));
                    return;
                }

                if (expr instanceof Ast.ObjectExpr object) {
                    evalSuspendableObject(
                            task,
                            object,
                            env,
                            continuation);
                    return;
                }

                continuation.accept(task, eval(expr, env), null);
            } catch (RuntimeException | Error failure) {
                // A delivered continuation owns its downstream failure.
                // Re-delivery could replay effects or release affine resources twice.
                if (delivered.get()) throw failure;
                continuation.accept(task, null, failure);
            }
        }

        /**
         * Evaluate only the first matching value arm, including its guard and
         * result, on the resumable source task. Unlike a procedural do-match,
         * the selected arm publishes a value to the expression continuation;
         * it never emits a function-level RETURN flow.
         */
        private void evalSuspendableValueMatchArm(
                SourceTask task,
                Ast.MatchExpr matched,
                Object subject,
                Env parent,
                int index,
                SourceValueCont continuation) {
            if (index >= matched.arms().size()) {
                continuation.accept(
                        task, null,
                        new IllegalStateException(
                                "exhaustive value match invariant violated at runtime"));
                return;
            }

            Ast.MatchValueArm arm = matched.arms().get(index);
            final Env armEnv;
            try {
                LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                if (!patternMatches(arm.pattern(), subject, bindings)) {
                    evalSuspendableValueMatchArm(
                            task, matched, subject, parent, index + 1, continuation);
                    return;
                }
                armEnv = new Env(parent);
                bindings.forEach((name, value) ->
                        armEnv.define(name, value, Ast.BindingKind.VAL));
            } catch (RuntimeException | Error failure) {
                continuation.accept(task, null, failure);
                return;
            }

            if (arm.guard() == null) {
                evalSuspendableValueMatchBody(task, arm, armEnv, continuation);
                return;
            }
            evalSuspendableExpr(
                    task,
                    arm.guard(),
                    armEnv,
                    (t, guard, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        try {
                            if (truth(guard)) {
                                evalSuspendableValueMatchBody(
                                        t, arm, armEnv, continuation);
                            } else {
                                evalSuspendableValueMatchArm(
                                        t, matched, subject, parent,
                                        index + 1, continuation);
                            }
                        } catch (RuntimeException | Error guardFailure) {
                            continuation.accept(t, null, guardFailure);
                        }
                    });
        }

        /**
         * A value-arm block is a local control-flow domain. runBlock performs
         * defer/finally/resource cleanup before publishing SourceFlow.RETURN;
         * only then is that return converted to MatchExpr's ARM_RESULT.
         */
        private void evalSuspendableValueMatchBody(
                SourceTask task,
                Ast.MatchValueArm arm,
                Env armEnv,
                SourceValueCont continuation) {
            runBlock(
                    task,
                    arm.loweringBody(),
                    armEnv,
                    (t, flow) -> {
                        switch (flow.kind()) {
                            case RETURN ->
                                    continuation.accept(t, flow.value(), null);
                            case THROW ->
                                    continuation.accept(t, null, flow.failure());
                            case NORMAL ->
                                    continuation.accept(
                                            t,
                                            null,
                                            new IllegalStateException(
                                                    "value match arm completed without explicit ARM_RESULT"));
                            case BREAK, CONTINUE ->
                                    continuation.accept(
                                            t,
                                            null,
                                            new IllegalStateException(
                                                    "value match arm cannot break/continue an enclosing loop"));
                        }
                    });
        }

        private void evalSuspendableArguments(
                SourceTask task,
                List<Ast.Expr> expressions,
                Env env,
                SourceArgsCont continuation) {
            ArrayList<Object> values = new ArrayList<>(expressions.size());
            evalSuspendableArgumentAt(
                    task,
                    expressions,
                    env,
                    values,
                    0,
                    continuation);
        }

        private void evalSuspendableArgumentAt(
                SourceTask task,
                List<Ast.Expr> expressions,
                Env env,
                ArrayList<Object> values,
                int index,
                SourceArgsCont continuation) {
            if (index >= expressions.size()) {
                continuation.accept(task, List.copyOf(values), null);
                return;
            }
            Ast.Expr argument = expressions.get(index);
            boolean spread = argument instanceof Ast.SpreadExpr;
            evalSuspendableExpr(
                    task,
                    argument instanceof Ast.SpreadExpr expanded ? expanded.expression() : argument,
                    env,
                    (t, value, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, List.of(), failure);
                        } else {
                            if (spread) {
                                try {
                                    values.addAll(expandArgumentSequence(value, "argument spread"));
                                } catch (RuntimeException | Error invalid) {
                                    continuation.accept(t, List.of(), invalid);
                                    return;
                                }
                            } else {
                                values.add(value);
                            }
                            t.dispatchImmediateSourceCallback(
                                    () -> evalSuspendableArgumentAt(
                                            t, expressions, env, values,
                                            index + 1, continuation));
                        }
                    });
        }

        /**
         * Apply one statically admitted aggregate item. Spreads never accept
         * arbitrary host Maps or objects: only guest closed aggregates with
         * independently copyable scalar fields are safe in this v1 slice.
         * Later source items win; explicit duplicate names are AST-rejected.
         */
        private void putClosedAggregateField(
                Ast.ObjectExpr object, Ast.ObjectField field, Object value,
                LinkedHashMap<String, Object> destination) {
            if (field.spread()) {
                if (object.explicitStruct()) {
                    throw new IllegalArgumentException("explicit struct spread is unsupported");
                }
                if (!(value instanceof ReadonlyRecordValue
                        || value instanceof MutableStructValue)) {
                    throw new IllegalArgumentException(
                            "aggregate spread requires an internal closed record or struct");
                }
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (!(entry.getKey() instanceof String key)
                            || !(entry.getValue() instanceof String
                                 || entry.getValue() instanceof Number
                                 || entry.getValue() instanceof Boolean)) {
                        throw new IllegalArgumentException(
                                "aggregate spread contains a non-scalar or non-string field");
                    }
                    destination.put(key, entry.getValue());
                }
                return;
            }
            String key = field.name();
            if (object.explicitStruct()) {
                if (!destination.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "explicit struct initializer contains undeclared field " + key);
                }
                if (destination.get(key) != UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "duplicate explicit struct initializer field " + key);
                }
            }
            destination.put(key, value);
        }

        private void evalSuspendableObject(
                SourceTask task,
                Ast.ObjectExpr object,
                Env env,
                SourceValueCont continuation) {
            // The accumulator is private to this construction. Apply each
            // item immediately after its expression resolves: keeping a live
            // mutable struct reference for a later finalization step would
            // observe subsequent mutations rather than spread-time values.
            LinkedHashMap<String, Object> pending = new LinkedHashMap<>();
            if (object.explicitStruct()) {
                for (Ast.StructFieldSpec field : object.declaredFields()) {
                    if (pending.putIfAbsent(field.name(), UNINITIALIZED_FIELD) != null) {
                        throw new IllegalArgumentException(
                                "duplicate explicit struct field " + field.name());
                    }
                }
            }
            evalSuspendableObjectField(
                    task, object, env, pending, 0, continuation);
        }

        private void evalSuspendableObjectField(
                SourceTask task,
                Ast.ObjectExpr object,
                Env env,
                LinkedHashMap<String, Object> pending,
                int index,
                SourceValueCont continuation) {
            if (index >= object.fields().size()) {
                Object built = object.structuralRecord()
                        ? new ReadonlyRecordValue(pending)
                        : new MutableStructValue(pending);
                continuation.accept(task, built, null);
                return;
            }

            Ast.ObjectField field = object.fields().get(index);
            evalSuspendableExpr(
                    task,
                    field.value(),
                    env,
                    (t, value, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        try {
                            putClosedAggregateField(object, field, value, pending);
                        } catch (RuntimeException | Error malformed) {
                            // Partially assembled aggregates are never
                            // published. Deliver the failure exactly once.
                            continuation.accept(t, null, malformed);
                            return;
                        }
                        evalSuspendableObjectField(
                                t, object, env, pending, index + 1, continuation);
                    });
        }

        private boolean guestHasFuture(OresObject object) {
            Ast.InterfaceDecl trait = object.owner.findInterface("HasFuture");
            return trait != null && !trait.moduleContract()
                    && object.owner.classImplements(
                            object.klass, trait, new LinkedHashSet<>(),
                            new LinkedHashSet<>());
        }

        private OresFuture<?> guestFuture(OresObject object, Env env) {
            if (object.klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalStateException(
                        "actor state may not be projected as HasFuture; await an ActorRef instead");
            }
            // Recheck the effective runtime override. A base implementation
            // cannot prove that an inherited dynamic override remains pure.
            Ast.MethodDecl projection = object.owner.findMethod(
                    object.klass, CallableSelector.instance("get_future", 0));
            if (projection == null || projection.isStatic()
                    || projection.async() || projection.suspends()
                    || projection.isAbstract()
                    || !projection.genericParameters().isEmpty()
                    || (projection.explicitReceiverType() != null
                        && projection.explicitReceiverType().mutableBorrow())
                    || projection.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalStateException(
                        "HasFuture.get_future() must be a public synchronous method");
            }
            // The synchronous projection may run guest code. Guard checks
            // precede invocation, so side effects cannot bypass borrow rules.
            if (env.hasLiveMutexGuards()) {
                throw new IllegalStateException(
                        "cannot project HasFuture while holding a live MutexGuard");
            }
            Object result = object.owner.invoke(
                    object.owner.prepareBoundMethodInvocation(
                            object, "get_future", List.of(), env.accessClass()));
            // The projection may change ambient state. Do not let a new guard
            // slip past the preflight even when the future is already resolved.
            if (env.hasLiveMutexGuards()) {
                throw new IllegalStateException(
                        "HasFuture projection retained a live MutexGuard across await");
            }
            if (!(result instanceof OresFuture<?> future)) {
                throw new IllegalStateException(
                        "HasFuture.get_future() must return a native Future<T>");
            }
            return future;
        }

        private void suspendOnAwaitable(
                SourceTask task,
                Object value,
                Env env,
                SourceValueCont continuation) {
            OresFuture<?> future;
            if (value instanceof OresFuture<?> oresFuture) {
                try { SourceTaskHandles.claimAwait(oresFuture, context); }
                catch (RuntimeException invalidReceipt) { continuation.accept(task, null, invalidReceipt); return; }
                future = oresFuture;
            } else if (value instanceof ActorRuntime.ActorRef<?> actorRef) {
                // Preserve the reference result; await only actor initialization.
                future = actorRef.readyRef();
            } else if (value instanceof OresObject object && guestHasFuture(object)) {
                try {
                    future = guestFuture(object, env);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                    return;
                }
            } else if (value instanceof Awaitable<?> awaitable) {
                // The host projection itself may have side effects: preflight
                // must happen before getAwaited(), not just before Task.await.
                try {
                    future = HostAwaitProjection.project(
                            awaitable, env::hasLiveMutexGuards);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                    return;
                }
            } else if (value instanceof CompletionStage<?> stage) {
                // from(stage) registers an arbitrary host completion callback.
                try {
                    future = HostAwaitProjection.adapt(
                            stage, env::hasLiveMutexGuards);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                    return;
                }
            } else {
                continuation.accept(
                        task,
                        value,
                        null);
                return;
            }

            if (future == null) {
                continuation.accept(
                        task,
                        null,
                        new IllegalStateException(
                                "awaitable projected a null Future"));
                return;
            }

            if (future.isDone()) {
                try {
                    continuation.accept(
                            task,
                            future.join(),
                            null);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                }
                return;
            }

            if (env.hasLiveMutexGuards()) {
                continuation.accept(
                        task,
                        null,
                        new IllegalStateException(
                                "cannot await a pending Future while holding a live MutexGuard"));
                return;
            }

            task.suspend(
                    future,
                    (t, result, failure) ->
                            continuation.accept(
                                    t,
                                    result,
                                    failure));
        }

        private static ResultValue lineResult(SourceStdin.Offer offer) {
            return offer.error() == null
                    ? new ResultValue(true, new OptionValue(offer.text() != null, offer.text()))
                    : new ResultValue(false, offer.error());
        }

        private void pollInput(SourceTask task, SourceStdin.Reader reader, boolean immediate,
                               SourceCleanupFrame cleanup, SourceValueCont continuation) {
            Object value = null;
            Throwable error = null;
            try {
                SourceStdin.Offer offer = reader.poll();
                if (!immediate && offer == null) {
                    task.suspend(context.vm().nextInputTick(), (owner, ignored, failed) -> {
                        if (failed == null) pollInput(owner, reader, false, cleanup, continuation);
                        else {
                            reader.close();
                            owner.disarmSourceCleanup(cleanup);
                            continuation.accept(owner, null, failed);
                        }
                    });
                    return;
                }
                if (offer != null) value = lineResult(reader.commit());
                if (immediate) value = new OptionValue(offer != null, value);
            } catch (RuntimeException | Error failed) {
                error = failed;
            }
            reader.close();
            task.disarmSourceCleanup(cleanup);
            continuation.accept(task, value, error);
        }

        private void evalSuspendableChannel(
                SourceTask task,
                Ast.ChannelOpExpr operation,
                Env env,
                SourceValueCont continuation) {
            evalSuspendableExpr(
                    task,
                    operation.channel(),
                    env,
                    (t, channelValue, channelFailure) -> {
                        if (channelFailure != null) {
                            continuation.accept(
                                    t,
                                    null,
                                    channelFailure);
                            return;
                        }

                        if (channelValue instanceof StdinFacade && operation.operation() == Ast.ChannelOperation.READ) {
                            SourceStdin.Reader reader;
                            try {
                                context.requireCapability(IsolatePolicy.Capability.STDIN, "readch stdio.in");
                                if (env.hasLiveMutexGuards() && operation.mode() != Ast.WaitMode.IMMEDIATE)
                                    throw new IllegalStateException("cannot read stdin with a live MutexGuard");
                                reader = context.sourceStdin().beginRead(t);
                            } catch (RuntimeException | Error failed) {
                                continuation.accept(t, null, failed);
                                return;
                            }
                            SourceCleanupFrame cleanup = t.registerSourceCleanup((owner, finished) -> {
                                reader.close();
                                finished.accept(owner, SourceFlow.normal());
                            });
                            pollInput(t, reader, operation.mode() == Ast.WaitMode.IMMEDIATE, cleanup, continuation);
                            return;
                        }
                        if (isStdioStream(channelValue)) {
                            try {
                                Object written = operation.operation() == Ast.ChannelOperation.WRITE
                                        ? eval(operation.value(), env) : null;
                                continuation.accept(t, stdioStreamOperation(channelValue, operation, written), null);
                            } catch (RuntimeException | Error failure) {
                                continuation.accept(t, null, failure);
                            }
                            return;
                        }

                        ChannelRuntime.Channel<Object> channel;
                        try {
                            channel = requireChannel(
                                    channelValue,
                                    operation.operation() == Ast.ChannelOperation.READ
                                            ? "readch"
                                            : "writech");
                        } catch (RuntimeException | Error failure) {
                            continuation.accept(t, null, failure);
                            return;
                        }

                        if (operation.operation()
                                == Ast.ChannelOperation.READ) {
                            if (operation.mode()
                                    == Ast.WaitMode.IMMEDIATE) {
                                try {
                                    java.util.Optional<Object> result =
                                            channel.tryRead();
                                    continuation.accept(
                                            t,
                                            result.isPresent()
                                                    ? new OptionValue(
                                                            true,
                                                            result.get())
                                                    : new OptionValue(
                                                            false,
                                                            null),
                                            null);
                                } catch (RuntimeException | Error failure) {
                                    continuation.accept(t, null, failure);
                                }
                                return;
                            }

                            if (operation.mode() == Ast.WaitMode.BLOCKING
                                    && env.hasLiveMutexGuards()) {
                                continuation.accept(
                                        t, null,
                                        new IllegalStateException(
                                                "cannot readch while holding a live MutexGuard"));
                                return;
                            }
                            OresFuture<Object> future =
                                    channel.readAsync();
                            if (operation.mode()
                                    == Ast.WaitMode.NONBLOCKING) {
                                if (ActorRuntime.inActorExecution()) {
                                    context.actors().ownCurrentActorFuture(
                                            future);
                                }
                                continuation.accept(
                                        t,
                                        future,
                                        null);
                                return;
                            }

                            if (future.isDone()) {
                                try {
                                    continuation.accept(
                                            t,
                                            future.join(),
                                            null);
                                } catch (RuntimeException | Error failure) {
                                    continuation.accept(t, null, failure);
                                }
                            } else {
                                t.suspend(
                                        future,
                                        (t2, value, failure) ->
                                                continuation.accept(
                                                        t2,
                                                        value,
                                                        failure));
                            }
                            return;
                        }

                        evalSuspendableExpr(
                                t,
                                operation.value(),
                                env,
                                (t2, value, valueFailure) -> {
                                    if (valueFailure != null) {
                                        continuation.accept(
                                                t2,
                                                null,
                                                valueFailure);
                                        return;
                                    }

                                    if (operation.callback()) {
                                        try {
                                            if (!ActorRuntime.inActorExecution()) {
                                                throw new IllegalStateException(
                                                        "nb cb writech requires actor execution");
                                            }
                                            OresFuture<Void> completion =
                                                    channel.writeAsync(value);
                                            ActorRuntime.ContinuationTarget target =
                                                    context.actors()
                                                            .captureCurrentContinuationTarget();
                                            Env callbackEnv = env.snapshot();
                                            context.actors().enqueueOnCompletion(
                                                    completion,
                                                    target,
                                                    (ignored, failure) -> {
                                                        if (failure != null) {
                                                            throw sourceFailure(failure);
                                                        }
                                                        try {
                                                            executeBlock(
                                                                    operation.callbackBody(),
                                                                    callbackEnv,
                                                                    true);
                                                        } catch (ReturnSignal returned) {
                                                            if (returned.value != null) {
                                                                throw new IllegalStateException(
                                                                        "channel write callback cannot return a value");
                                                            }
                                                        }
                                                    });
                                            continuation.accept(
                                                    t2,
                                                    null,
                                                    null);
                                        } catch (RuntimeException | Error failure) {
                                            continuation.accept(t2, null, failure);
                                        }
                                        return;
                                    }

                                    if (operation.mode()
                                            == Ast.WaitMode.IMMEDIATE) {
                                        try {
                                            continuation.accept(
                                                    t2,
                                                    channel.tryWriteResult(value),
                                                    null);
                                        } catch (RuntimeException | Error failure) {
                                            continuation.accept(
                                                    t2,
                                                    null,
                                                    failure);
                                        }
                                        return;
                                    }

                                    if (operation.mode() == Ast.WaitMode.BLOCKING
                                            && env.hasLiveMutexGuards()) {
                                        continuation.accept(
                                                t2, null,
                                                new IllegalStateException(
                                                        "cannot writech while holding a live MutexGuard"));
                                        return;
                                    }
                                    OresFuture<Void> future =
                                            channel.writeAsync(value);
                                    if (operation.mode()
                                            == Ast.WaitMode.NONBLOCKING) {
                                        if (ActorRuntime.inActorExecution()) {
                                            context.actors().ownCurrentActorFuture(
                                                    future);
                                        }
                                        continuation.accept(
                                                t2,
                                                future,
                                                null);
                                        return;
                                    }

                                    if (future.isDone()) {
                                        try {
                                            future.join();
                                            continuation.accept(
                                                    t2,
                                                    null,
                                                    null);
                                        } catch (RuntimeException | Error failure) {
                                            continuation.accept(
                                                    t2,
                                                    null,
                                                    failure);
                                        }
                                    } else {
                                        t2.suspend(
                                                future,
                                                (t3, ignored, failure) ->
                                                        continuation.accept(
                                                                t3,
                                                                null,
                                                                failure));
                                    }
                                });
                    });
        }

        // A guarded call cannot become a SourceTask or park while a state
        // slot loan is active. Every source target is independently effect
        // checked against the actual linked declaration, and CPU work is
        // bounded by a turn-local counter rather than a continuation yield.
        private static final ThreadLocal<GuardCallBudget> GUARDED_CALL = new ThreadLocal<>();

        private static final class GuardCallBudget {
            private final ActorRuntime.ActorId actor = ActorRuntime.currentActorId().orElse(null);
            private final Object domain = ActorRuntime.currentActorExecutionDomain();
            private final Object logicalTask = OresScheduler.currentExecutionContext();
            private final Thread carrier = Thread.currentThread();
            private int remaining = 1_000_000;
            private void tick() {
                if (Thread.currentThread() != carrier || OresScheduler.currentExecutionContext() != logicalTask
                        || ActorRuntime.currentActorExecutionDomain() != domain
                        || !Objects.equals(ActorRuntime.currentActorId().orElse(null), actor))
                    throw new SecurityException("bounded source call left its owning physical turn");
                if (--remaining < 0) throw new OresPanic("guarded source call work budget exceeded");
            }
        }

        private static boolean guardedCallActive() { return GUARDED_CALL.get() != null; }
        private static void guardCallTick() {
            GuardCallBudget budget = GUARDED_CALL.get();
            if (budget != null) budget.tick();
        }

        /** Resolve class declarations only. A module member value lookup
         * could execute a field initializer and is not an effect proof. */
        private Ast.ClassDecl guardedClass(String name) {
            Ast.ClassDecl direct = findClass(name);
            if (direct != null) return direct;
            ImportedBinding binding = namedImports.get(name);
            if (binding != null && binding.declaration().kind() == Ast.ImportKind.CLASS
                    && importedValue(name) instanceof ClassFacade facade) return facade.klass();
            int separator = name.indexOf('.');
            if (separator <= 0 || separator != name.lastIndexOf('.')) return null;
            String prefix = name.substring(0, separator);
            String member = name.substring(separator + 1);
            ImportedBinding moduleBinding = namedImports.get(prefix);
            if (moduleBinding == null || moduleBinding.declaration().kind() != Ast.ImportKind.MODULE
                    || !(importedValue(prefix) instanceof ModuleFacade module)) return null;
            for (Ast.Decl declaration : module.module().declarations()) {
                if (declaration instanceof Ast.ClassDecl klass && klass.name().equals(member)
                        && klass.visibility() == Ast.Visibility.PUBLIC) return klass;
            }
            return null;
        }

        private boolean guardHostProvider() {
            return codeUnitId.equals("@std/fs.atto") || codeUnitId.equals("@std/db/sqlite.atto");
        }

        private void verifyGuardedMethod(OresObject receiver, Ast.MethodDecl method) {
            guardCallTick();
            if (receiver.owner.guardHostProvider() || !receiver.inAllocationDomain(context))
                throw new SecurityException("guarded call cannot invoke host or foreign object methods");
            try {
                dev.oreslang.runtime.GuardedStateEffects.verifyMethod(receiver.klass, method, receiver.owner::guardedClass);
            } catch (IllegalArgumentException failure) {
                throw new SecurityException("guarded method effect proof differs from admitted runtime target", failure);
            }
        }

        private void verifyGuardedFunction(Ast.FunctionDecl function) {
            guardCallTick();
            if (guardHostProvider())
                throw new SecurityException("guarded call cannot invoke host functions");
            try {
                dev.oreslang.runtime.GuardedStateEffects.verifyFunction(function, this::guardedClass);
            } catch (IllegalArgumentException failure) {
                throw new SecurityException("guarded function effect proof differs from admitted runtime target", failure);
            }
        }

        private void validateGuardedArguments(List<Ast.Param> parameters, List<?> arguments) {
            if (parameters.size() != arguments.size())
                throw new SecurityException("guarded call argument arity differs from proof");
            for (int i = 0; i < parameters.size(); i++) {
                if (!validGuardedArgument(parameters.get(i).type(), arguments.get(i)))
                    throw new SecurityException("guarded call argument differs from exact typed declaration");
            }
        }

        private boolean validGuardedArgument(Ast.TypeRef type, Object value) {
            if (type.isBorrow()) type = type.borrowedTarget();
            if (dev.oreslang.runtime.SealedOwnedState.scalar(type))
                return dev.oreslang.runtime.SealedOwnedState.scalarValue(type, value);
            if (Set.of("Array", "List").contains(type.name()) && type.arguments().size() == 1) {
                if (!(value instanceof NativeAttoSequence sequence)
                        || !Set.of("Array", "List").contains(sequence.kind())) return false;
                Ast.TypeRef element = type.arguments().getFirst();
                if (!dev.oreslang.runtime.SealedOwnedState.scalar(element)) return true;
                sequence.acquireRead();
                try {
                    for (Object item : sequence) {
                        guardCallTick();
                        if (!dev.oreslang.runtime.SealedOwnedState.scalarValue(element, item)) return false;
                    }
                    return true;
                } finally { sequence.releaseRead(); }
            }
            if (type.name().equals("Option") && type.arguments().size() == 1)
                return value instanceof OptionValue option && (!option.present()
                        || validGuardedArgument(type.arguments().getFirst(), option.value()));
            if (type.name().equals("Result") && type.arguments().size() == 2)
                return value instanceof ResultValue result && validGuardedArgument(
                        type.arguments().get(result.ok() ? 0 : 1), result.value());
            if (type.name().equals("ActorRef")) return validOwnedStateValue(type, value);
            return value instanceof OresObject object && object.inAllocationDomain(context)
                    && object.klass == guardedClass(type.name());
        }

        private Object evalGuardedStateCall(dev.oreslang.runtime.GuardedStateCalls.Site site,
                Object value, Env outer) {
            if (guardedCallActive() || !validOwnedStateValue(site.field().type(), value))
                throw new SecurityException("invalid nested or foreign state call loan");
            Env scoped = new Env(outer);
            scoped.define(dev.oreslang.runtime.GuardedStateCalls.LOAN, value, Ast.BindingKind.VAL);
            GuardCallBudget budget = new GuardCallBudget();
            scoped.guardBudget = budget;
            GUARDED_CALL.set(budget);
            try {
                Object result = eval(site.call(), scoped);
                Set<Object> returnedOwners = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                scanGuardedOwnedGraph(result, returnedOwners, null, 0, new int[]{0});
                if (!returnedOwners.isEmpty()) {
                    Set<Object> stateOwners = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                    scanGuardedOwnedGraph(value, stateOwners, returnedOwners, 0, new int[]{0});
                }
                return result;
            } finally {
                GUARDED_CALL.remove();
            }
        }

        private void scanGuardedOwnedGraph(Object value, Set<Object> seen,
                Set<Object> forbidden, int depth, int[] visits) {
            if (value == null || value instanceof Long || value instanceof Boolean || value instanceof String
                    || value instanceof ActorRuntime.ActorRef<?>) return;
            if (depth > 64 || ++visits[0] > 100000)
                throw new IllegalStateException("guarded result ownership graph bound");
            if (value instanceof OptionValue option) {
                if (option.present()) scanGuardedOwnedGraph(option.value(), seen, forbidden, depth + 1, visits);
                return;
            }
            if (value instanceof ResultValue result) {
                scanGuardedOwnedGraph(result.value(), seen, forbidden, depth + 1, visits);
                return;
            }
            if (!seen.add(value)) return;
            if (forbidden != null && forbidden.contains(value))
                throw new SecurityException("guarded call cannot publish a state-owned object");
            Iterable<?> children;
            if (value instanceof OresObject object && object.inAllocationDomain(context))
                children = object.fields.values();
            else if (value instanceof NativeAttoSequence sequence) children = sequence;
            else throw new SecurityException("guarded call returned unverified or foreign data");
            for (Object child : children) scanGuardedOwnedGraph(child, seen, forbidden, depth + 1, visits);
        }

        private boolean validOwnedStateValue(Ast.TypeRef type, Object value) {
            if (dev.oreslang.runtime.SealedOwnedState.scalar(type))
                return dev.oreslang.runtime.SealedOwnedState.scalarValue(type, value);
            if (type.name().equals("ActorRef")) {
                if (!(value instanceof ActorRuntime.ActorRef<?> ref) || type.arguments().size() != 1)
                    return false;
                ActorSpawnTarget target = resolveActorSpawnTarget(type.arguments().getFirst().name());
                return ref.matchesSourceActor(context.actors(), target.owner().codeImage(), target.runtimeName());
            }
            if (type.name().equals("Option"))
                return value instanceof OptionValue option && (!option.present()
                        || validOwnedStateValue(type.arguments().getFirst(), option.value()));
            if (!(value instanceof OresObject object) || !object.inAllocationDomain(context)) return false;
            Ast.ClassDecl expected = findClass(type.name());
            if (expected == null) {
                ClassFacade facade = importedConstructibleClass(type.name());
                if (facade != null) expected = facade.klass();
            }
            return expected != null && object.klass == expected;
        }

        private Object evalSealedState(Ast.RuntimeCallExpr runtime, Env env) {
            Object receiver = env.lookup("self");
            if (!(receiver instanceof OresObject object) || object.sealed == null && object.ownedState == null)
                throw new SecurityException("state guard requires the current owning sealed actor");
            if (object.ownedState != null) {
                var call = dev.oreslang.runtime.GuardedStateCalls.site(object.klass, runtime);
                if (call != null) return object.ownedState.executeCall(call, value -> evalGuardedStateCall(call, value, env));
                return object.ownedState.execute(runtime, env::lookup, this::validOwnedStateValue,
                        value -> new OptionValue(true, value), new OptionValue(false, null));
            }
            return object.sealed.execute(runtime, env::lookup);
        }

        private void evalSuspendableRuntimeCall(
                SourceTask task,
                Ast.RuntimeCallExpr runtime,
                Env env,
                SourceValueCont continuation) {
            if (dev.oreslang.runtime.SealedScalarState.isGuard(runtime.operation())) {
                try { continuation.accept(task, evalSealedState(runtime, env), null); }
                catch (RuntimeException | Error failure) { continuation.accept(task, null, failure); }
                return;
            }
            if (runtime.operation().equals("spawn")) {
                try {
                    Ast.NewExpr created = spawnTargetExpression(runtime);
                    rejectUnloweredNamedArguments(created.arguments(), "actor startup");
                    evalSuspendableArguments(task, created.arguments(), env, (owner, args, failure) -> {
                        if (failure != null) { continuation.accept(owner, null, failure); return; }
                        try { continuation.accept(owner, spawnActorEvaluated(created, args), null); }
                        catch (RuntimeException | Error invalid) { continuation.accept(owner, null, invalid); }
                    });
                } catch (RuntimeException | Error invalid) { continuation.accept(task, null, invalid); }
                return;
            }
            if (runtime.operation().equals("cooperate")) {
                if (!runtime.arguments().isEmpty()) {
                    continuation.accept(
                            task,
                            null,
                            new IllegalArgumentException("rt cooperate takes no arguments"));
                    return;
                }
                if (ActorRuntime.currentActorKind() == ActorRuntime.ActorKind.UNTRUSTED) {
                    continuation.accept(
                            task,
                            null,
                            new SecurityException(
                                    "rt cooperate is disabled for untrusted actors until continuation quota state survives scheduler handoffs"));
                    return;
                }
                // Explicit cooperate must obey the SAME no-yield authority
                // boundary as automatic loop preemption. Otherwise a source
                // task could park while owning an actor-local MutexGuard.
                if (env.hasLiveMutexGuards()) {
                    continuation.accept(
                            task,
                            null,
                            new IllegalStateException(
                                    "cannot rt cooperate while holding a live MutexGuard"));
                    return;
                }
                task.cooperate((t, ignored, failure) ->
                        continuation.accept(t, null, failure));
                return;
            }

            boolean refinement = runtime.operation().equals(Ast.VerifiedI64.CHECK_REFINEMENT);
            if (runtime.arguments().size() != (refinement ? 3 : 1)) {
                continuation.accept(
                        task,
                        null,
                        new IllegalArgumentException(
                                "rt " + runtime.operation() + " expects exactly "
                                        + (refinement ? "three arguments" : "one argument")));
                return;
            }
            evalSuspendableExpr(
                    task,
                    runtime.arguments().getFirst(),
                    env,
                    (t, value, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        if (runtime.operation().equals("recover")) {
                            try {
                                registerRecoverHandler(value, env);
                            } catch (RuntimeException | Error invalid) {
                                continuation.accept(t, null, invalid);
                                return;
                            }
                            continuation.accept(t, null, null);
                            return;
                        }
                        try {
                            continuation.accept(
                                    t,
                                    switch (runtime.operation()) {
                                        case Ast.VerifiedI64.CHECK_REFINEMENT -> checkedRefinement(runtime, value);
                                        case "workflow_request" -> submitWorkflowGuestIntrinsic(value, env);
                                        default -> applyScopedMapOwnership(runtime, value, env);
                                    },
                                    null);
                        } catch (RuntimeException | Error ownershipFailure) {
                            continuation.accept(t, null, ownershipFailure);
                        }
                    });
        }

        /**
         * Compiler-backed SourceTask CPS for direct suspends function calls.
         * Unlike async functions and explicit task blocks, this MUST NOT
         * allocate a new Task or logical ExecutionContext. runBlock retains
         * the callee's lexical frame, cleanup/defer stack and return callback
         * as heap-owned continuations through scheduler Await/Cooperate.
         *
         * Indirect/instance-method, actor scalar and native backends need
         * separate lowering. This path does not fabricate their support.
         */
        private void runInlineSuspendsFunction(
                SourceTask task,
                Ast.FunctionDecl function,
                List<Object> supplied,
                SourceValueCont continuation) {
            if (OresScheduler.currentExecutionContext() == null) {
                continuation.accept(task, null, new SecurityException(
                        "suspends direct call requires an admitted Task execution context"));
                return;
            }
            if (task.inlineSuspendsDepth >= SourceTask.MAX_INLINE_SUSPENDS_DEPTH) {
                continuation.accept(task, null, new IllegalStateException(
                        "suspends function continuation nesting exceeds "
                                + SourceTask.MAX_INLINE_SUSPENDS_DEPTH));
                return;
            }

            final Env params;
            try {
                List<Object> arguments = normalizeFunctionArguments(function, supplied);
                params = new Env(null, function.nonLexical(), null, null,
                        declarationModules.get(function));
                bindCallableArguments(params, function.parameters(), arguments,
                        "function " + function.name());
            } catch (RuntimeException | Error failure) {
                continuation.accept(task, null, failure);
                return;
            }

            task.inlineSuspendsDepth++;
            final boolean[] delivered = { false };
            try {
                runCallableBlock(task, function, function.body(), params, (owner, flow) -> {
                    if (owner != task) {
                        throw new SecurityException(
                                "suspends continuation resumed on a different SourceTask");
                    }
                    if (delivered[0]) {
                        throw new IllegalStateException(
                                "suspends function continuation delivered twice");
                    }
                    delivered[0] = true;
                    task.inlineSuspendsDepth--;
                    switch (flow.kind()) {
                        case NORMAL, RETURN -> {
                            Object result;
                            try {
                                Object raw = flow.kind() == SourceFlowKind.RETURN
                                        ? flow.value() : null;
                                result = shapeReturnedValue(function.returnType(), raw,
                                        "function " + function.name());
                            } catch (RuntimeException | Error failure) {
                                continuation.accept(task, null, failure);
                                return;
                            }
                            continuation.accept(task, result, null);
                        }
                        case THROW -> continuation.accept(task, null, flow.failure());
                        case BREAK, CONTINUE -> continuation.accept(task, null,
                                new IllegalStateException(
                                        "loop control escaped a suspends function boundary"));
                    }
                });
            } catch (RuntimeException | Error failure) {
                if (delivered[0]) throw failure;
                task.inlineSuspendsDepth--;
                continuation.accept(task, null, failure);
            }
        }

        private static void rejectUnloweredNamedArguments(
                List<Ast.Expr> arguments, String surface) {
            if (arguments.stream().anyMatch(Ast.NamedArgExpr.class::isInstance)) {
                throw new IllegalStateException(
                        "NAMED_CALL_BINDING_UNSUPPORTED: " + surface
                                + " reached runtime without a checked source-to-formal binding plan");
            }
        }

        private void evalSuspendableCall(
                SourceTask task,
                Ast.CallExpr call,
                Env env,
                SourceValueCont continuation) {
            var output = bufferedStdioProof == null ? null : bufferedStdioProof.site(program, call);
            if (output != null) {
                evalSuspendableArguments(task, call.arguments(), env, (owner, args, failure) -> {
                    if (failure != null) {
                        continuation.accept(owner, null, failure);
                        return;
                    }
                    OresScheduler.Step<Object> step;
                    try {
                        if (owner.nextStep != null || owner.awaitingContinuation != null
                                || env.hasLiveMutexGuards()) {
                            throw new IllegalStateException("invalid buffered stdio continuation boundary");
                        }
                        requireOne(args, "buffered stdio");
                        String text = requireString(args.getFirst(), "buffered stdio");
                        // The closed JVM profile has no dedicated metadata binding.
                        // Route metadata to the same physical stderr admission queue.
                        boolean stderr = switch (output) {
                            case STDERR_WRITE, STDERR_LINE, STDMETA_WRITE, STDMETA_LINE -> true;
                            case STDOUT_WRITE, STDOUT_LINE -> false;
                        };
                        boolean line = switch (output) {
                            case STDOUT_LINE, STDERR_LINE, STDMETA_LINE -> true;
                            case STDOUT_WRITE, STDERR_WRITE, STDMETA_WRITE -> false;
                        };
                        step = context.prepareBufferedStdio(stderr, line ? text + "\n" : text);
                    } catch (RuntimeException | Error invalid) {
                        continuation.accept(owner, null, invalid);
                        return;
                    }
                    if (step == null) {
                        owner.dispatchImmediateSourceCallback(() -> continuation.accept(owner, null, null));
                    } else {
                        owner.awaitingContinuation = continuation;
                        owner.nextStep = step;
                    }
                });
                return;
            }
            // Claim a tail-position mark only for this exact call (not for
            // calls nested in its arguments): its heap frame inherits the
            // caller's logical depth instead of adding one.
            // And/Or/Xor intrinsics keep their short-circuit order when an operand
            // is itself a resumable call (e.g. a helper containing a loop).
            if (isBooleanIntrinsicCall(call, env) && call.arguments().size() == 1
                    && !call.typeArgumentsPresent()) {
                String intrinsic = booleanIntrinsicName(call, env);
                evalSuspendableExpr(task, call.arguments().getFirst(), env, (t, value, failure) -> {
                    if (failure != null) { continuation.accept(t, null, failure); return; }
                    boolean folded;
                    try {
                        folded = foldBooleanAggregate(intrinsic, value);
                    } catch (RuntimeException invalid) {
                        continuation.accept(t, null, invalid);
                        return;
                    }
                    continuation.accept(t, folded, null);
                });
                return;
            }
            if (isBooleanIntrinsicCall(call, env) && call.arguments().size() >= 2
                    && !call.typeArgumentsPresent()) {
                evalSuspendableBooleanOperands(task, booleanIntrinsicName(call, env),
                        call.arguments(), 0, false, env, continuation);
                return;
            }
            final boolean tail = isTailPositionCall(task.pendingTailReturn, call);
            if (tail) task.pendingTailReturn = null;
            Ast.CallExpr implicit;
            try {
                implicit = implicitSelfMethodCall(call, env);
            } catch (RuntimeException | Error failure) {
                continuation.accept(task, null, failure);
                return;
            }
            if (implicit != null) {
                evalSuspendableCall(task, implicit, env, continuation);
                return;
            }
            try {
                requireUnqualifiedRootCallNotShadowed(call, env);
            } catch (RuntimeException | Error failure) {
                continuation.accept(task, null, failure);
                return;
            }
            if (call.callee() instanceof Ast.MemberExpr imported && isImportsMember(imported)) {
                if (call.origin() != Ast.CallOrigin.DIRECT) {
                    continuation.accept(task, null, new IllegalArgumentException(
                            "imports:: callable is direct-call-only"));
                    return;
                }
                try {
                    namedImportedFnc(imported.member());
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                    return;
                }
                evalSuspendableArguments(task, call.arguments(), env,
                        (t, args, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            try {
                                Invocation invocation = prepareExplicitImportInvocation(
                                        imported.member(), args);
                                completeSourceInvocation(t, invocation,
                                        invocationDeclaresAsync(invocation), env, continuation, tail);
                            } catch (RuntimeException | Error failure2) {
                                continuation.accept(t, null, failure2);
                            }
                        });
                return;
            }
            if (call.callee() instanceof Ast.MemberExpr pkg && isPkgRootMember(pkg)) {
                if (call.origin() != Ast.CallOrigin.DIRECT) {
                    continuation.accept(task, null, new IllegalArgumentException(
                            "pkg:: callable is direct-call-only"));
                    return;
                }
                Ast.FunctionDecl fn;
                try {
                    fn = pkgRootCallable(pkg.member(), call.arguments().size(), env);
                } catch (RuntimeException | Error failure) {
                    continuation.accept(task, null, failure);
                    return;
                }
                evalSuspendableArguments(task, call.arguments(), env,
                        (t, args, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            try {
                                Invocation invocation = functionInvocation(fn, args);
                                completeSourceInvocation(t, invocation,
                                        invocationDeclaresAsync(invocation), env, continuation, tail);
                            } catch (RuntimeException | Error failure2) {
                                continuation.accept(t, null, failure2);
                            }
                        });
                return;
            }
            if (dev.oreslang.types.DirectNamedCallV1.hasNamed(call)) {
                var target = requireDirectNamedTarget(call, env);
                evalSuspendableArguments(task, dev.oreslang.types.DirectNamedCallV1.sourceArguments(call), env,
                        (t, values, failure) -> {
                            if (failure != null) { continuation.accept(t, null, failure); return; }
                            Invocation invocation;
                            try {
                                invocation = functionInvocation(target.function(),
                                        dev.oreslang.types.DirectNamedCallV1.abiValues(target.argumentBinding(), values));
                            } catch (RuntimeException | Error invalid) {
                                continuation.accept(t, null, invalid);
                                return;
                            }
                            completeSourceInvocation(t, invocation, false, env, continuation, tail);
                        });
                return;
            }
            if (call.origin() == Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                    && call.callee() instanceof Ast.LambdaExpr) {
                // Preserve left-to-right value-first evaluation even when the
                // upstream expression takes the suspendable source-task path.
                evalSuspendableArguments(
                        task, call.arguments(), env,
                        (t, values, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            evalSuspendableExpr(t, call.callee(), env,
                                    (t2, callee, failure2) -> {
                                        if (failure2 != null) {
                                            continuation.accept(t2, null, failure2);
                                            return;
                                        }
                                        try {
                                            if (!(callee instanceof Invokable callable)) {
                                                throw new IllegalArgumentException("pipeline lambda is not callable");
                                            }
                                            Invocation invocation = invokableInvocation(
                                                    callable, inlinePipelineLambdaArguments(call, values));
                                            completeSourceInvocation(
                                                    t2, invocation, false, env, continuation, tail);
                                        } catch (RuntimeException | Error callFailure) {
                                            continuation.accept(t2, null, callFailure);
                                        }
                                    });
                        });
                return;
            }
            String integerIntrinsic = integerIntrinsicName(call, env);
            String mathIntrinsic = integerIntrinsic == null ? mathIntrinsicName(call, env) : null;
            String numericIntrinsic = integerIntrinsic != null ? integerIntrinsic : mathIntrinsic;
            String numericOwner = integerIntrinsic != null ? "Integer" : "Math";
            if (numericIntrinsic != null) {
                if (call.typeArgumentsPresent()) {
                    continuation.accept(task, null, new IllegalArgumentException(
                            numericOwner + "." + numericIntrinsic + " does not accept type arguments"));
                    return;
                }
                evalSuspendableArguments(task, call.arguments(), env,
                        (t, arguments, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            try {
                                Object result = numericOwner.equals("Math")
                                        ? applyMathIntrinsic(numericIntrinsic, arguments)
                                        : applyIntegerIntrinsic(numericOwner, numericIntrinsic, arguments);
                                continuation.accept(t, result, null);
                            } catch (RuntimeException | Error invalid) {
                                continuation.accept(t, null, invalid);
                            }
                        });
                return;
            }
            if (call.callee() instanceof Ast.MemberExpr enumMember
                    && enumMember.receiver() instanceof Ast.NameExpr enumOwner
                    && env.lookup(enumOwner.name()) == Env.MISSING) {
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(
                                enumOwner.name() + "." + enumMember.member());
                if (enumCase != null) {
                    evalSuspendableArguments(
                            task,
                            call.arguments(),
                            env,
                            (t, values, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                try {
                                    continuation.accept(
                                            t,
                                            constructNominalEnum(enumCase, values),
                                            null);
                                } catch (RuntimeException | Error enumFailure) {
                                    continuation.accept(t, null, enumFailure);
                                }
                            });
                    return;
                }
            }
            if (call.callee() instanceof Ast.NameExpr name
                    && env.lookup(name.name()) == Env.MISSING) {
                ImportedBinding sourceImport = unshadowedImport(name.name());
                if (sourceImport != null
                        && sourceImport.declaration().kind() == Ast.ImportKind.FUNCTION) {
                    evalSuspendableArguments(
                            task, call.arguments(), env,
                            (t, values, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                Invocation invocation;
                                boolean declaredFuture;
                                try {
                                    invocation = importedTarget(sourceImport.declaration())
                                            .prepareImportedInvocation(
                                                    Ast.ImportKind.FUNCTION,
                                                    sourceImport.sourceName(), values);
                                    declaredFuture = invocationDeclaresAsync(invocation);
                                } catch (RuntimeException | Error invalid) {
                                    continuation.accept(t, null, invalid);
                                    return;
                                }
                                // A plain imported function may run its body
                                // on a source-task Future; await that result.
                                // A declared async/Future export remains a
                                // Future value and must require explicit await.
                                completeSourceInvocation(
                                        t, invocation, declaredFuture, env, continuation, tail);
                            });
                    return;
                }
                Ast.FunctionDecl direct = findFunction(name.name(), call.arguments().size());
                if (direct != null) {
                    requireExplicitClassCallableImport(env, name.name());
                    evalSuspendableArguments(
                            task,
                            call.arguments(),
                            env,
                            (t, values, failure) -> {
                                if (failure != null) {
                                    continuation.accept(t, null, failure);
                                    return;
                                }
                                // A suspends function is a *call in the same
                                // logical execution*, not a new Task/Future.
                                // Keep its live source continuation in the
                                // caller's heap-owned SourceTask across await.
                                if ((direct.suspends() || bufferedStdioProof != null
                                        && functionContainsPotentialSuspension(direct))
                                        && direct.actorKind() == Ast.ActorKind.NONE) {
                                    runInlineSuspendsFunction(
                                            t, direct, values, continuation);
                                    return;
                                }
                                Invocation invocation;
                                boolean declaredFuture;
                                try {
                                    invocation = functionInvocation(direct, values);
                                    declaredFuture = invocationDeclaresAsync(invocation);
                                } catch (RuntimeException | Error failure2) {
                                    continuation.accept(t, null, failure2);
                                    return;
                                }
                                completeSourceInvocation(
                                        t, invocation, declaredFuture, env, continuation, tail);
                            });
                    return;
                }
            }

            if (call.callee() instanceof Ast.MemberExpr member) {
                evalSuspendableExpr(
                        task,
                        member.receiver(),
                        env,
                        (t, receiver, failure) -> {
                            if (failure != null) {
                                continuation.accept(t, null, failure);
                                return;
                            }
                            if (receiver instanceof OresKeyedMap<?, ?> map
                                    && Set.of("put", "set", "delete").contains(member.member())) {
                                try {
                                    env.requireLiveMapOwner(member.receiver(), map);
                                } catch (RuntimeException | Error invalid) {
                                    continuation.accept(t, null, invalid);
                                    return;
                                }
                            }
                            evalSuspendableArguments(
                                    t,
                                    call.arguments(),
                                    env,
                                    (t2, values, failure2) -> {
                                        if (failure2 != null) {
                                            continuation.accept(t2, null, failure2);
                                            return;
                                        }
                                        Invocation invocation;
                                        boolean declaredFuture;
                                        try {
                                            invocation = prepareInvocationEvaluated(
                                                    call, receiver, values, env);
                                            declaredFuture = invocationDeclaresAsync(invocation);
                                        } catch (RuntimeException | Error failure3) {
                                            continuation.accept(t2, null, failure3);
                                            return;
                                        }
                                        completeSourceInvocation(
                                                t2, invocation, declaredFuture, env, continuation, tail);
                                    });
                        });
                return;
            }

            evalSuspendableExpr(
                    task,
                    call.callee(),
                    env,
                    (t, callee, failure) -> {
                        if (failure != null) {
                            continuation.accept(t, null, failure);
                            return;
                        }
                        evalSuspendableArguments(
                                t,
                                call.arguments(),
                                env,
                                (t2, values, failure2) -> {
                                    if (failure2 != null) {
                                        continuation.accept(t2, null, failure2);
                                        return;
                                    }
                                    if (!(callee instanceof Invokable invokable)) {
                                        continuation.accept(
                                                t2,
                                                null,
                                                new IllegalArgumentException(
                                                        "value is not callable"));
                                        return;
                                    }
                                    Invocation invocation =
                                            invokableInvocation(invokable, values);
                                    // Reified named source functions carry the
                                    // declared Future boundary; preserve the
                                    // existing behavior for untyped lambdas.
                                    boolean declaredFuture =
                                            invokable instanceof TailCallable callable
                                                    && callable.declaredFuture()
                                                    && callable.namedSource();
                                    completeSourceInvocation(
                                            t2,
                                            invocation,
                                            declaredFuture,
                                            env,
                                            continuation,
                                            tail);
                                });
                    });
        }

        /** Whether {@code call} is in tail position of a returned expression: the expression itself, or a branch of a returned conditional. */
        private static boolean isTailPositionCall(Ast.Expr returned, Ast.CallExpr call) {
            if (returned == null) return false;
            if (returned == call) return true;
            return returned instanceof Ast.ConditionalExpr conditional
                    && (isTailPositionCall(conditional.whenTrue(), call)
                            || isTailPositionCall(conditional.whenFalse(), call));
        }

        private void completeSourceInvocation(
                SourceTask task,
                Invocation invocation,
                boolean declaredFuture,
                Env env,
                SourceValueCont continuation) {
            completeSourceInvocation(task, invocation, declaredFuture, env, continuation, false);
        }

        private void completeSourceInvocation(
                SourceTask task,
                Invocation invocation,
                boolean declaredFuture,
                Env env,
                SourceValueCont continuation,
                boolean tail) {
            // A checked ordinary callable borrowing an opaque database handle
            // must retain the caller's logical execution authority. Its
            // continuation may park, but it cannot become an independent
            // task. Imported callables use their declaring evaluator.
            if (!declaredFuture && invocation.kind() == InvocationKind.FUNCTION
                    && invocation.target() instanceof Ast.FunctionDecl function
                    && !function.async() && !function.trapped()
                    && function.actorKind() == Ast.ActorKind.NONE
                    && invocation.arguments().stream().anyMatch(this::isSqliteCapability)
                    && invocation.owner().functionContainsPotentialSuspension(function)) {
                invocation.owner().runInlineSuspendsFunction(task, function, invocation.arguments(), continuation);
                return;
            }
            // Separate callee exceptions from consumer exceptions. Dispatching
            // the consumer within an invocation catch would deliver a failure
            // twice if downstream threw during synchronous completion.
            Object result;
            try {
                if (tail) dev.oreslang.runtime.LogicalStackQuota.markTailCall();
                try {
                    result = invoke(invocation);
                } finally {
                    if (tail) dev.oreslang.runtime.LogicalStackQuota.clearTailCall();
                }
            } catch (RuntimeException | Error failure) {
                task.dispatchImmediateSourceCallback(
                        () -> continuation.accept(task, null, failure));
                return;
            }

            // Every continuation is delivered through the SourceTask trampoline
            // (bounded synchronous chaining, no StackOverflowError), and never
            // from inside an evaluation catch.
            if (result instanceof OresFuture<?> future && !declaredFuture && !future.isSourceTaskPrincipal()) {
                // Already-settled Futures remain values, without yielding.
                if (future.isDone()) {
                    Object completed;
                    try {
                        completed = future.join();
                    } catch (RuntimeException | Error completedFailure) {
                        task.dispatchImmediateSourceCallback(
                                () -> continuation.accept(task, null, completedFailure));
                        return;
                    }
                    Object value = completed;
                    task.dispatchImmediateSourceCallback(
                            () -> continuation.accept(task, value, null));
                    return;
                }
                if (env.hasLiveMutexGuards()) {
                    task.dispatchImmediateSourceCallback(
                            () -> continuation.accept(task, null, new IllegalStateException(
                                    "cannot suspend on an implicit Future while holding a live MutexGuard")));
                    return;
                }
                // suspend() can synchronously resume a completed Future. Its
                // callback's exception must never enter an evaluation catch.
                task.suspend(future, (t, value, failure) ->
                        t.dispatchImmediateSourceCallback(
                                () -> continuation.accept(t, value, failure)));
                return;
            }
            task.dispatchImmediateSourceCallback(
                    () -> continuation.accept(task, result, null));
        }

                private boolean invocationDeclaresAsync(Invocation invocation) {
            return switch (invocation.kind()) {
                case FUNCTION, FUNCTION_BODY ->
                        ((Ast.FunctionDecl) invocation.target()).async()
                                || ((Ast.FunctionDecl) invocation.target()).returnType().name().equals("Future");
                case METHOD, STATIC_FUNCTION, STATIC_FUNCTION_BODY ->
                        ((Ast.MethodDecl) invocation.target()).async()
                                || ((Ast.MethodDecl) invocation.target()).returnType().name().equals("Future");
                // Builtin Future-returning APIs are values, not suspended
                // guest source calls. Their consumers explicitly await them.
                case INVOKABLE -> !(invocation.target() instanceof TailCallable callable)
                        || callable.declaredFuture();
            };
        }

        private Invocation prepareInvocationEvaluated(
                Ast.CallExpr call,
                Object receiver,
                List<Object> args,
                Env env) {
            Ast.MemberExpr member =
                    (Ast.MemberExpr) call.callee();

            if (receiver instanceof BoundedQueueFactory factory) {
                return invokableInvocation(values -> factory.create(call, member.member(), values), args);
            }

            if (receiver instanceof OptionValue option
                    && member.member().equals("unwrap_all")) {
                int depth = checkedOptionDepth(call);
                return invokableInvocation(
                        values -> {
                            requireZero(values, "Option.unwrap_all");
                            return unwrapOptionAtDepth(option, depth);
                        }, args);
            }

            if (receiver instanceof OresObject object) {
                if (object.klass.actorKind() != Ast.ActorKind.NONE
                        && member.member().equals("end")) {
                    if (!args.isEmpty()) {
                        throw new IllegalArgumentException(
                                "self.end expects no arguments; use self.endWithCleanup(...) for final cleanup");
                    }
                    return object.owner.invokableInvocation(
                            ignored -> {
                                object.owner.context.actors()
                                        .endCurrentActor();
                                return null;
                            },
                            List.of());
                }
                if (object.klass.actorKind() != Ast.ActorKind.NONE
                        && member.member().equals("endWithCleanup")) {
                    Runnable cleanup =
                            object.owner.actorEndCleanup(args);
                    return object.owner.invokableInvocation(
                            ignored -> {
                                object.owner.context.actors()
                                        .endCurrentActorWithCleanup(cleanup);
                                return null;
                            },
                            List.of());
                }
                if (object.klass.actorKind() != Ast.ActorKind.NONE
                        && member.member().equals("send")) {
                    if (args.size() != 1) {
                        throw new IllegalArgumentException(
                                "self.send expects exactly one outbound value");
                    }
                    return object.owner.invokableInvocation(
                            ignored -> {
                                object.owner.context.actors()
                                        .emitCurrentActorOutput(args.getFirst());
                                return null;
                            },
                            List.of());
                }

                Ast.MethodDecl method =
                        object.owner.findMethod(
                                object.klass,
                                CallableSelector.instance(member.member(), args.size()));
                if (method != null) {
                    object.owner.requireClassMemberVisible(
                            method.visibility(),
                            object.owner.declaringClass(method),
                            env.accessClass(),
                            "method",
                            method.name());
                    return object.owner.methodInvocation(
                            object,
                            method,
                            args);
                }

                OwnedField ownedField = object.owner.findField(
                        object.klass, member.member(), classVisitSet());
                if (ownedField != null) {
                    object.owner.requireClassMemberVisible(
                            ownedField.field().visibility(), ownedField.owner(),
                            env.accessClass(), "field", ownedField.field().name());
                }
                Object fieldValue = object.fields.get(member.member());
                if (fieldValue == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException("field '" + object.klass.name() + "."
                            + member.member() + "' is read before constructor initialization");
                }
                if (fieldValue instanceof Invokable invokable) {
                    return object.owner.invokableInvocation(
                            invokable,
                            args);
                }
            }

            if (receiver instanceof ClassFacade klass) {
                Ast.MethodDecl method =
                        klass.owner().findStaticFunction(
                                klass.klass(),
                                CallableSelector.staticFunction(member.member(), args.size()));
                if (method == null) {
                    throw new IllegalArgumentException(
                            "no static function " + klass.klass().name()
                                    + "." + member.member());
                }
                klass.owner().requireClassMemberVisible(
                        method.visibility(), klass.owner().declaringClass(method),
                        env.accessClass(), "static function", method.name());
                return klass.owner().staticFunctionInvocation(
                        method,
                        args);
            }

            if (receiver instanceof ModuleFacade module) {
                return module.owner().prepareModuleInvocation(
                        module.module(),
                        member.member(),
                        args);
            }

            if (receiver instanceof ImportedNamespace namespace) {
                return namespace.owner().prepareImportedInvocation(
                        namespace.kind(),
                        member.member(),
                        args);
            }

            Object callee = member(receiver, member.member(), env);
            if (!(callee instanceof Invokable invokable)) {
                throw new IllegalArgumentException(
                        "member is not callable: " + member.member());
            }
            return invokableInvocation(invokable, args);
        }

        private static int sequenceIndex(Object value) {
            // Dynamic/host values still cross this check. Number.longValue()
            // would silently truncate floating-point indices (including NaN).
            if (!(value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long)) {
                throw new IllegalArgumentException("array/list index must be an integer");
            }
            long raw = ((Number) value).longValue();
            // Index admission is an ordinary range denial, not checked guest
            // arithmetic overflow. Do not attach an internal ArithmeticException:
            // the catch/trap classifier must keep actual arithmetic faults terminal.
            if (raw < Integer.MIN_VALUE || raw > Integer.MAX_VALUE) {
                throw new SequenceIndexDenial(
                        "array/list index outside supported signed 32-bit range: " + raw);
            }
            return (int) raw;
        }

        private static int checkedSequenceIndex(Object value, int length) {
            int index = sequenceIndex(value);
            if (index < 0 || index >= length) {
                throw new SequenceIndexDenial(
                        "array/list/tuple index " + index + " outside length " + length);
            }
            return index;
        }

        private Object indexValue(
                Object receiver,
                Object index,
                Env env,
                Ast.Expr receiverExpression) {
            java.util.Set<String> checkedStructuralDomain =
                    Ast.CheckedStructuralFieldDomain.lookup(receiverExpression);
            if (checkedStructuralDomain != null) {
                if (!(index instanceof String structuralKey)
                        || !checkedStructuralDomain.contains(structuralKey)) {
                    throw new IllegalArgumentException(
                            "structural computed field key outside checked domain: " + index);
                }
            }

            // A scoped readonly view reads value[key] exactly as value.key: the
            // loan itself enforces liveness, layout generation and field shape.
            if (receiver instanceof ReadonlyShapeLoan loan) {
                if (checkedStructuralDomain == null) {
                    throw new IllegalStateException(
                            "computed structural indexing requires a type-checked field domain");
                }
                return loan.read((String) index);
            }

            if (receiver instanceof OresObject object) {
                if (!object.klass.actorKind().equals(Ast.ActorKind.NONE)) {
                    throw new IllegalArgumentException(
                            "computed indexing requires an ordinary class instance");
                }
                if (!(index instanceof String key)) {
                    throw new IllegalArgumentException(
                            "class field index must be a String");
                }

                String checkedClassName = Ast.CheckedClassView.lookup(receiverExpression);
                if (checkedClassName != null) {
                    CheckedRuntimeClassView staticView =
                            checkedComputedClassView(receiverExpression);
                    Ast.ClassDecl staticClass = staticView.klass();
                    OwnedField ownedField = staticView.owner().findField(
                            staticClass, key, classVisitSet());
                    if (ownedField == null) {
                        throw new IllegalArgumentException(
                                "unknown class field key " + staticClass.name() + "." + key);
                    }
                    staticView.owner().requireClassMemberVisible(
                            ownedField.field().visibility(),
                            ownedField.owner(),
                            env == null ? null : env.accessClass(),
                            "field",
                            ownedField.field().name());

                    // The object may be a subtype of staticClass, but computed
                    // access is intentionally bounded by the static receiver
                    // domain. A child-only field must never appear merely because
                    // the runtime object is more derived than the checked type.
                    if (!object.fields.containsKey(key)) {
                        throw new IllegalStateException(
                                "runtime object " + object.klass.name()
                                        + " does not contain statically admitted field "
                                        + staticClass.name() + "." + key);
                    }
                    Object value = object.fields.get(key);
                    if (value == UNINITIALIZED_FIELD) {
                        throw new IllegalArgumentException(
                                "field '" + staticClass.name() + "." + key
                                        + "' is read before constructor initialization");
                    }
                    return value;
                }

                if (checkedStructuralDomain == null) {
                    throw new IllegalStateException(
                            "computed class indexing requires a type-checked nominal or structural receiver proof");
                }
                if (!object.fields.containsKey(key)) {
                    throw new IllegalStateException(
                            "runtime object " + object.klass.name()
                                    + " does not contain structurally admitted field " + key);
                }
                Object value = object.fields.get(key);
                if (value == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "structural field '" + key
                                    + "' is read before constructor initialization");
                }
                return value;
            }
            if (receiver instanceof ReadonlyRecordValue record) {
                if (!(index instanceof String key)) {
                    throw new IllegalArgumentException(
                            "record field index must be a String");
                }
                if (!record.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "unknown record field key " + key);
                }
                Object value = record.get(key);
                if (value == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "record field '" + key + "' is read before initialization");
                }
                return value;
            }
            if (receiver instanceof MutableStructValue struct) {
                if (!(index instanceof String key)) {
                    throw new IllegalArgumentException(
                            "struct field index must be a String");
                }
                if (!struct.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "unknown struct field key " + key);
                }
                Object value = struct.get(key);
                if (value == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "explicit struct field '" + key + "' is read before initialization");
                }
                return value;
            }
            if (receiver instanceof OresKeyedMap<?, ?> typedMap) {
                // The source checker has admitted only typed String/Symbol keys
                // and copyable scalar values. Dispatch through the canonical
                // guest Map runtime; never expose a host Map or partial storage.
                if (!(index instanceof String
                        || index instanceof dev.oreslang.runtime.OresSymbol)) {
                    throw new IllegalArgumentException(
                            "typed Map index must be a String or Symbol");
                }
                return typedMap.getRequired(index);
            }
            if (receiver instanceof Map<?, ?> map) {
                if (!(index instanceof String || index instanceof dev.oreslang.runtime.OresSymbol)) {
                    throw new IllegalArgumentException(
                            "indexed map key must be a String or Symbol");
                }
                Object key = index;
                if (!map.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "unknown struct/map key " + key);
                }
                Object value = map.get(key);
                if (value == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "explicit struct field '" + key + "' is read before initialization");
                }
                return value;
            }
            if (receiver instanceof List<?> list) {
                return list.get(checkedSequenceIndex(index, list.size()));
            }
            if (receiver instanceof Object[] array) {
                return array[checkedSequenceIndex(index, array.length)];
            }
            throw new IllegalArgumentException(
                    "value is not indexable");
        }

        private Object assignIndexValue(
                Object receiver,
                Object key,
                Object value,
                Env env,
                Ast.Expr receiverExpression) {
            if (receiver instanceof OresObject object) {
                if (!object.klass.actorKind().equals(Ast.ActorKind.NONE)) {
                    throw new IllegalArgumentException(
                            "computed indexing requires an ordinary class instance");
                }
                if (!(key instanceof String fieldName)) {
                    throw new IllegalArgumentException(
                            "class field index must be a String");
                }

                CheckedRuntimeClassView staticView =
                        checkedComputedClassView(receiverExpression);
                Ast.ClassDecl staticClass = staticView.klass();
                OwnedField targetField = staticView.owner().findField(
                        staticClass, fieldName, classVisitSet());
                if (targetField == null) {
                    throw new IllegalArgumentException(
                            "unknown class field key " + staticClass.name() + "." + fieldName);
                }
                staticView.owner().requireClassMemberVisible(
                        targetField.field().visibility(),
                        targetField.owner(),
                        env == null ? null : env.accessClass(),
                        "field",
                        targetField.field().name());
                if (targetField.field().bindingKind() != Ast.BindingKind.LET) {
                    throw new IllegalArgumentException(
                            "field '" + targetField.owner().name() + "."
                                    + targetField.field().name()
                                    + "' is immutable/final");
                }
                if (!object.fields.containsKey(fieldName)) {
                    throw new IllegalStateException(
                            "runtime object " + object.klass.name()
                                    + " does not contain statically admitted field "
                                    + staticClass.name() + "." + fieldName);
                }
                object.fields.put(fieldName, value);
                return value;
            }
            if (receiver instanceof MutableStructValue rawStruct) {
                if (!(key instanceof String fieldName)) {
                    throw new IllegalArgumentException(
                            "struct field index must be a String");
                }
                MutableStructValue struct = rawStruct;
                if (!struct.containsKey(fieldName)) {
                    throw new IllegalArgumentException(
                            "unknown struct field key " + fieldName);
                }
                struct.put(fieldName, value);
                return value;
            }
            if (receiver instanceof OresKeyedMap<?, ?> map) {
                // Both mutation spellings use the same checked storage preflight
                // (key/value domain, quotas, reentrancy and atomic publication).
                env.requireLiveMapOwner(receiverExpression, map);
                @SuppressWarnings("unchecked")
                OresKeyedMap<Object, Object> typed = (OresKeyedMap<Object, Object>) map;
                typed.put(key, value);
                return value;
            }
            if (receiver instanceof List<?> raw) {
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) raw;
                list.set(checkedSequenceIndex(key, list.size()), value);
                return value;
            }
            throw new IllegalArgumentException(
                    "indexed assignment requires mutable class/struct state, typed Map, or mutable sequence");
        }

        private Object unaryValue(String operator, Object value) {
            return switch (operator) {
                case "&", "&mut", "+" -> value;
                case "!" -> !truth(value);
                case "~" -> ~integralLong(value);
                case "-" -> negate(value);
                case Ast.VerifiedI64.CHECK_I32 -> checkedI32(integralLong(value));
                default -> throw new IllegalArgumentException(
                        "unsupported unary operator " + operator);
            };
        }

        private Object assignEvaluated(
                Ast.Expr target,
                Object value,
                Env env) {
            if (target instanceof Ast.NameExpr name) {
                env.assign(name.name(), value);
                return value;
            }
            if (target instanceof Ast.MemberExpr member) {
                Object receiver = eval(member.receiver(), env);
                if (receiver instanceof OresObject object) {
                    OwnedField targetField =
                            object.owner.findField(
                                    object.klass,
                                    member.member(),
                                    classVisitSet());
                    if (targetField == null) {
                        throw new IllegalArgumentException(
                                "unknown field " + member.member());
                    }
                    if (targetField.field().bindingKind() != Ast.BindingKind.LET) {
                        throw new IllegalArgumentException(
                                "field '" + object.klass.name()
                                        + "." + member.member()
                                        + "' is immutable");
                    }
                    object.fields.put(member.member(), value);
                    return value;
                }
                if (receiver instanceof MutableStructValue rawRecord) {
                    MutableStructValue record = rawRecord;
                    if (!record.containsKey(member.member())) {
                        throw new IllegalArgumentException(
                                "unknown explicit struct field " + member.member());
                    }
                    record.put(member.member(), value);
                    return value;
                }
                throw new IllegalArgumentException(
                        "member assignment requires mutable object state");
            }
            if (target instanceof Ast.IndexExpr index) {
                Object receiver = eval(index.receiver(), env);
                Object key = eval(index.index(), env);
                return assignIndexValue(
                        receiver, key, value, env, index.receiver());
            }
            throw new IllegalArgumentException(
                    "unsupported assignment target");
        }

        private static OresVector allocateGuestVector(Ast.TypeRef type) {
            long max = OresVector.MAX_CAPACITY;
            long inline = 0;
            for (Ast.TypeRef argument : type.arguments()) {
                if (!argument.isNamedParameter()) continue;
                String key = argument.namedParameterName();
                if (!key.equals("max_capacity") && !key.equals("inline_capacity")) continue;
                Ast.TypeRef amount = argument.namedParameterValue();
                if (!amount.isIntLiteral()) {
                    throw new IllegalArgumentException("Vector " + key
                            + " must be an integer compile-time constant");
                }
                long number = amount.intLiteralValue();
                if (key.equals("max_capacity")) max = number;
                else inline = number;
            }
            if (max < 0 || max > OresVector.MAX_CAPACITY
                    || inline < 0 || inline > max) {
                throw new IllegalArgumentException(
                        "Vector capacity metadata violates supported max_capacity="
                                + OresVector.MAX_CAPACITY);
            }
            return new OresVector((int) max, (int) inline);
        }

        private Object instantiateEvaluated(
                Ast.NewExpr created,
                List<Object> args,
                Env env) {
            if (created.type().name().equals("ShardedCounter")) {
                context.requireCapability(IsolatePolicy.Capability.SHARED_MEMORY, "new ShardedCounter");
                Ast.TypeRef type = created.type();
                if (type.inferArguments() || type.arguments().size() != 1 || args.size() > 1) {
                    throw new IllegalArgumentException("ShardedCounter requires an int or float element and optional parallelism");
                }
                Ast.TypeRef element = type.arguments().getFirst();
                if (element.inferArguments() || !element.arguments().isEmpty()) {
                    throw new IllegalArgumentException("ShardedCounter supports int and float elements");
                }
                boolean floatingPoint = switch (element.name()) {
                    case "int" -> false;
                    case "float" -> true;
                    default -> throw new IllegalArgumentException("ShardedCounter supports int and float elements");
                };
                long parallelism = args.isEmpty() ? ShardedCounter.defaultParallelism()
                        : shardedCounterInteger(args.getFirst(), "parallelism");
                return new GuestShardedCounter(context, new ShardedCounter(floatingPoint, parallelism));
            }
            if (created.type().name().equals("HttpResponse") && findClass("HttpResponse") == null) {
                if (created.type().inferArguments() || !created.type().arguments().isEmpty() || args.size() > 1)
                    throw new IllegalArgumentException("HttpResponse requires zero or one string body");
                return args.isEmpty() ? HttpResponseDraft.empty()
                        : HttpResponseDraft.text(requireString(args.getFirst(), "HttpResponse body"));
            }
            if (created.type().name().equals("Array")
                    || created.type().name().equals("List")
                    || (created.type().name().equals("Vector")
                    && findClass("Vector") == null)) {
                if (!args.isEmpty()) {
                    throw new IllegalArgumentException(
                            created.type().name()
                                    + "<T> constructor takes no positional arguments");
                }
                return new NativeAttoSequence(created.type().name());
            }
            if (created.type().name().equals("Vector") && findClass("Vector") == null) {
                if (!args.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Vector[T] constructor takes no positional arguments");
                }
                return allocateGuestVector(created.type());
            }
            if (created.type().name().equals("DynamicStruct")) {
                throw new IllegalArgumentException(
                        "DynamicStruct has been removed; use infer struct{...} or an explicit closed struct");
            }
            HostClassFacade hostClass =
                    hostClasses.get(created.type().name());
            if (hostClass != null) {
                context.requireCapability(
                        IsolatePolicy.Capability.JAVA_INTEROP,
                        "Java host constructor " + hostClass.className());
                return instantiateHost(hostClass, args);
            }
            Ast.ClassDecl klass = findClass(created.type().name());
            if (klass != null) requireLexicalClassAccess(env, klass);
            Evaluator owner = this;
            boolean externalConstruction = false;
            if (klass == null) {
                ClassFacade externalClass = importedConstructibleClass(created.type().name());
                if (externalClass != null) {
                    owner = externalClass.owner();
                    klass = externalClass.klass();
                    externalConstruction = true;
                }
            }
            if (klass == null) {
                throw new IllegalArgumentException(
                        "unknown class " + created.type().name());
            }
            return owner.instantiate(klass, args, externalConstruction);
        }

        private Object callFunctionRaw(Ast.FunctionDecl fn, List<Object> args) {
            if (fn.name().equals("init")) {
                throw new IllegalStateException(
                        "init is a lifecycle hook and cannot be invoked directly; startup runs it exactly once");
            }

            List<Object> normalized = normalizeFunctionArguments(fn, args);
            if (guardedCallActive()) {
                verifyGuardedFunction(fn);
                validateGuardedArguments(fn.parameters(), normalized);
                return callFunctionBodyRaw(fn, normalized);
            }
            if (fn.generator()) {
                if (fn.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalStateException(
                            "actor callables cannot expose generator activations across mailbox turns");
                }

                boolean asyncGeneratorProtocol = fn.async() || fn.suspends();
                List<?> captured = asyncGeneratorProtocol
                        ? detachAsyncArguments(normalized, fn.parameters())
                        : List.copyOf(normalized);
                GeneratorRuntime.Producer<Object> producer = emitter -> {
                    GeneratorRuntime.Emitter<Object> boundaryEmitter = asyncGeneratorProtocol
                            ? value -> emitter.emit(detachAsyncValue(value, new IdentityHashMap<>()))
                            : emitter;
                    callGeneratorBodyRaw(fn, captured, boundaryEmitter);
                };
                return asyncGeneratorProtocol
                        ? GeneratorRuntime.asyncGenerator(context.asyncRuntime(), producer)
                        : GeneratorRuntime.generator(context.asyncRuntime(), producer);
            }

            if (fn.actorKind() == Ast.ActorKind.NONE) {
                // Imported calls may select the scheduler path. Keep the trap
                // wrapper around that path as well as direct execution.
                if (fn.trapped() && !fn.async()) return callFunctionBodyRaw(fn, normalized);
                if (fn.async() || functionContainsPotentialSuspension(fn)) {
                    OresFuture<Object> future =
                            startSourceFunctionTask(
                                    fn,
                                    fn.async()
                                            ? detachAsyncArguments(normalized, fn.parameters())
                                            : normalized);

                    if (fn.async()) {
                        return future;
                    }

                    if (fn.returnType().name().equals("Future")) {
                        return chainFuture(future, values -> values.getFirst(), true, false);
                    }
                    return returnSourceTaskResult(future, false);
                }

                return callFunctionBodyRaw(fn, normalized);
            }

            if (ActorRuntime.inActorExecution()) {
                throw new IllegalArgumentException(
                        "actor callable '" + fn.name()
                                + "' cannot be synchronously invoked from another actor turn; "
                                + "use mailbox-oriented actor composition");
            }

            ActorRuntime.ActorKind runtimeKind = switch (fn.actorKind()) {
                case NONE -> throw new AssertionError("non-actor callable reached actor lowering");
                case PRIVATE -> ActorRuntime.ActorKind.PRIVATE;
                case SHARED -> ActorRuntime.ActorKind.SHARED;
                case UNTRUSTED -> ActorRuntime.ActorKind.UNTRUSTED;
            };

            if (fn.async() || functionContainsPotentialSuspension(fn)) {
                OresFuture<Object> completion =
                        context.actors().invokeAsync(
                                runtimeKind,
                                normalized,
                                (delivered, actorContext) ->
                                        invoke(
                                                functionBodyInvocation(
                                                        fn,
                                                        delivered)));

                return fn.async()
                        ? completion
                        : returnSourceTaskResult(completion, false);
            }

            return context.actors().invoke(
                    runtimeKind,
                    normalized,
                    (delivered, actorContext) ->
                            invoke(functionBodyInvocation(fn, delivered)));
        }

        private Object returnSourceTaskResult(
                OresFuture<?> future,
                boolean declaredFuture) {
            if (declaredFuture
                    || ActorRuntime.inActorExecution()
                    || OresScheduler.current() != null) {
                return future;
            }
            return future.join();
        }

        private List<Object> normalizeFunctionArguments(Ast.FunctionDecl fn, List<?> args) {
            if (args.size() != fn.parameters().size()) {
                if (fn.parameters().isEmpty()
                        && args.size() == 1
                        && args.getFirst() instanceof Object[] array
                        && array.length == 0) {
                    return List.of();
                }
                throw new IllegalArgumentException(
                        "function " + fn.name() + " expects " + fn.parameters().size()
                                + " arguments, got " + args.size());
            }
            return objectArguments(args);
        }

        private List<?> detachAsyncArguments(
                List<?> args,
                List<Ast.Param> parameters) {
            if (args.size() != parameters.size()) {
                throw new IllegalArgumentException(
                        "async task argument count differs from its formal parameters");
            }
            ArrayList<Object> detached = new ArrayList<>(args.size());
            for (int i = 0; i < args.size(); i++) {
                Object arg = args.get(i);
                if (arg instanceof ChannelRuntime.Channel<?> channel) {
                    // Channel<T> is an Ores-owned synchronized, copyable handle
                    // within an execution domain. Preserve its coordinator
                    // identity across local async source task arguments, but
                    // require the *formal* to explicitly declare Channel<T>.
                    // This runtime gate also protects host-entered callables
                    // that might bypass source expression type checking.
                    Ast.TypeRef formal = parameters.get(i).type();
                    if (formal == null || formal.isBorrow()
                            || !"Channel".equals(formal.name())
                            || formal.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "async task channel argument " + (i + 1)
                                        + " requires an explicit Channel<T> parameter");
                    }
                    // Actor/mailbox boundary capabilities remain forbidden.
                    // Nested channel capabilities still fail detachAsyncValue.
                    detached.add(channel);
                } else if (arg instanceof dev.oreslang.runtime.NativeBinaryFile file) {
                    // Affine file handle: MOVES into an owned BinaryFile formal only.
                    Ast.TypeRef formal = parameters.get(i).type();
                    if (formal == null || formal.isBorrow()
                            || !"BinaryFile".equals(formal.name())
                            || !formal.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "async task argument " + (i + 1)
                                        + " moves a BinaryFile and requires an owned BinaryFile parameter");
                    }
                    detached.add(file);
                } else if (arg instanceof dev.oreslang.runtime.AsyncNioTcp.ReadHalf
                        || arg instanceof dev.oreslang.runtime.AsyncNioTcp.WriteHalf) {
                    // Split halves are affine like the connection: they MOVE into
                    // the callee only through an owned NioReader/NioWriter formal.
                    String want = arg instanceof dev.oreslang.runtime.AsyncNioTcp.ReadHalf
                            ? "NioReader" : "NioWriter";
                    Ast.TypeRef formal = parameters.get(i).type();
                    if (formal == null || formal.isBorrow()
                            || !want.equals(formal.name())
                            || !formal.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "async task argument " + (i + 1)
                                        + " moves a " + want + " and requires an owned " + want + " parameter");
                    }
                    detached.add(arg);
                } else if (arg instanceof dev.oreslang.runtime.AsyncNioTcp.Connection socket) {
                    // An accepted NIO connection is an affine, single-owner
                    // capability: it MOVES (never copies or shares) into the
                    // async callee. The ownership checker has already consumed
                    // the caller binding; this runtime gate also requires the
                    // formal to declare an owned NioConnection so host-entered
                    // callables cannot smuggle a socket into another parameter.
                    Ast.TypeRef formal = parameters.get(i).type();
                    if (formal == null || formal.isBorrow()
                            || !"NioConnection".equals(formal.name())
                            || !formal.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "async task argument " + (i + 1)
                                        + " moves a NIO connection and requires an owned NioConnection parameter");
                    }
                    detached.add(socket);
                } else {
                    detached.add(detachAsyncValue(arg, new IdentityHashMap<>()));
                }
            }
            return List.copyOf(detached);
        }

        private Object detachAsyncValue(
                Object value,
                IdentityHashMap<Object, Boolean> visiting) {
            if (value == null
                    || value instanceof String
                    || value instanceof Boolean
                    || value instanceof Character
                    || value instanceof Byte
                    || value instanceof Short
                    || value instanceof Integer
                    || value instanceof Long
                    || value instanceof Float
                    || value instanceof Double
                    || value instanceof java.math.BigInteger
                    || value instanceof java.math.BigDecimal
                    || value instanceof Enum<?>
                    || value instanceof java.util.UUID
                    || value instanceof Complex
                    || value instanceof OptionUnwrapError) {
                return value;
            }
            // Bytes v1 is immutable and move-only: the caller binding is already
            // consumed, so the same handle transfers without a deep copy.
            if (value instanceof dev.oreslang.runtime.OresBytes) {
                return value;
            }

            if (visiting.put(value, Boolean.TRUE) != null) {
                throw new IllegalArgumentException(
                        "cyclic mutable values cannot cross an async task boundary");
            }
            try {
                if (value instanceof OresObject object) {
                    LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> entry : object.fields.entrySet()) {
                        fields.put(entry.getKey(), detachAsyncValue(entry.getValue(), visiting));
                    }
                    return new OresObject(object.owner, object.klass, fields);
                }
                if (value instanceof ReadonlyRecordValue readonly) {
                    LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> entry : readonly.entrySet()) {
                        fields.put(entry.getKey(), detachAsyncValue(entry.getValue(), visiting));
                    }
                    return new ReadonlyRecordValue(fields);
                }
                if (value instanceof NominalEnumValue nominal) {
                    return nominal.payload() == null
                            ? nominal
                            : new NominalEnumValue(
                                    nominal.ownerUnitId(),
                                    nominal.enumName(),
                                    nominal.variant(),
                                    nominal.tag(),
                                    detachAsyncValue(
                                            nominal.payload(),
                                            visiting));
                }
                if (value instanceof MutableStructValue mutableStruct) {
                    LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
                    for (Map.Entry<String, Object> entry : mutableStruct.entrySet()) {
                        fields.put(entry.getKey(), detachAsyncValue(entry.getValue(), visiting));
                    }
                    return new MutableStructValue(fields);
                }
                if (value instanceof OptionValue option) {
                    return option.present()
                            ? new OptionValue(true, detachAsyncValue(option.value(), visiting))
                            : option;
                }
                if (value instanceof ResultValue result) {
                    return new ResultValue(result.ok(), detachAsyncValue(result.value(), visiting));
                }
                if (value instanceof GeneratorRuntime.Step<?> step) {
                    return step.done() ? GeneratorRuntime.Step.doneStep()
                            : GeneratorRuntime.Step.yielded(detachAsyncValue(step.value(), visiting));
                }
                if (value instanceof OresVector vector) {
                    // Detached async values cannot silently lose max_capacity by
                    // widening a bounded Vector into an unrestricted ArrayList.
                    OresVector copy = new OresVector(vector.maxCapacity(), 0);
                    for (Object item : vector) {
                        copy.add(detachAsyncValue(item, visiting));
                    }
                    return copy;
                }
                if (value instanceof List<?> list) {
                    ArrayList<Object> copy = emptySequenceLike(list);
                    for (Object item : list) copy.add(detachAsyncValue(item, visiting));
                    return copy;
                }
                if (value instanceof Map<?, ?> map) {
                    LinkedHashMap<Object, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        copy.put(
                                detachAsyncValue(entry.getKey(), visiting),
                                detachAsyncValue(entry.getValue(), visiting));
                    }
                    return copy;
                }
                if (value instanceof Set<?> set) {
                    LinkedHashSet<Object> copy = new LinkedHashSet<>();
                    for (Object item : set) copy.add(detachAsyncValue(item, visiting));
                    return copy;
                }
                if (value.getClass().isArray()) {
                    int length = java.lang.reflect.Array.getLength(value);
                    ArrayList<Object> copy = new ArrayList<>(length);
                    for (int i = 0; i < length; i++) {
                        copy.add(detachAsyncValue(
                                java.lang.reflect.Array.get(value, i),
                                visiting));
                    }
                    return copy;
                }

                throw new IllegalArgumentException(
                        "value of type " + value.getClass().getName()
                                + " cannot cross an async task boundary; use owned data");
            } finally {
                visiting.remove(value);
            }
        }

        private Object callFunctionBodyRaw(Ast.FunctionDecl fn, List<?> args) {
            if (!fn.trapped() || fn.async() || functionContainsPotentialSuspension(fn)) {
                // SourceTask owns the trap boundary for scheduled execution.
                return callFunctionBodyUnchecked(fn, args);
            }
            try {
                return trapOk(callFunctionBodyUnchecked(fn, args));
            } catch (RuntimeException failure) {
                if (!isTrappableFailure(failure)) throw failure;
                // An ordinary failure becomes Err(Error), sanitized. Control and
                // authority failures always escape.
                return trapErr(failure);
            }
        }

        private boolean isTrappableFailure(RuntimeException failure) {
            return !(failure instanceof GuestRaise) && dev.oreslang.runtime.TrapFailurePolicy.isTrappable(
                    failure, OresPanic.class);
        }

        // Cleanup may add suppressed diagnostics but must not replace a
        // process exit, panic, cancellation, authority failure, or host error.
        // Use the same bounded classifier as trap, including wrapped failures.
        private boolean isUnmaskableFailure(Throwable failure) {
            if (failure instanceof ProcessExitSignal || failure instanceof Error) {
                return true;
            }
            return failure instanceof RuntimeException runtime
                    && !isTrappableFailure(runtime);
        }

        // Explicit guest catch is intentionally broader than trap: callers
        // may handle a denied operation without weakening its authority.
        // Fatal panic and scheduler cancellation remain uncatchable.
        private boolean isGuestCatchableFailure(Throwable failure) {
            return !(failure instanceof GuestRaise) && !(failure instanceof RecoveryCursorNext)
                    && dev.oreslang.runtime.TrapFailurePolicy.isGuestCatchable(
                    failure, OresPanic.class);
        }

        private Object callFunctionBodyUnchecked(Ast.FunctionDecl fn, List<?> args) {
            if (!guardedCallActive() && dev.oreslang.runtime.GuardedStateEffects.usesBorrowedCopyIteration(fn)) {
                verifyGuardedFunction(fn);
                GUARDED_CALL.set(new GuardCallBudget());
                try {
                    Object result = callFunctionBodyUnchecked(fn, args);
                    Set<Object> returned = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                    scanGuardedOwnedGraph(result, returned, null, 0, new int[]{0});
                    if (!returned.isEmpty()) {
                        for (int i = 0; i < fn.parameters().size(); i++) {
                            if (fn.parameters().get(i).type().isBorrow())
                                scanGuardedOwnedGraph(args.get(i), java.util.Collections.newSetFromMap(new IdentityHashMap<>()),
                                        returned, 0, new int[]{0});
                        }
                    }
                    return result;
                } finally { GUARDED_CALL.remove(); }
            }
            if (guardedCallActive()) {
                verifyGuardedFunction(fn);
                validateGuardedArguments(fn.parameters(), args);
            } else if (fn.async() || functionContainsPotentialSuspension(fn)) {
                OresFuture<Object> future =
                        startSourceFunctionTask(
                                fn,
                                fn.async()
                                        ? detachAsyncArguments(args, fn.parameters())
                                        : args);
                return returnSourceTaskResult(future, fn.async());
            }

            Env env = new Env(null, fn.nonLexical(), null, null, declarationModules.get(fn));
            env.guardBudget = GUARDED_CALL.get();
            bindSyncReadonlyShapeArguments(env, fn.parameters(), args, "function " + fn.name());
            boolean recovering = registersRecover(fn.body());
            List<Object> recoverHandlers = recovering ? new ArrayList<>() : null;
            if (recovering) env.define(RECOVER_SLOT, recoverHandlers, Ast.BindingKind.VAL);
            try {
                // A trap boundary must survive tail-call lowering. Treat it as a
                // tail barrier so a callee failure cannot escape by replacing
                // this function's dynamic boundary. A recover registration is
                // a boundary in the same way.
                executeBlock(fn.body(), env, fn.trapped() || recovering);
                return null;
            } catch (TailCallSignal signal) {
                return new TailCall(signal.invocation);
            } catch (ReturnSignal signal) {
                return shapeReturnedValue(
                        fn.returnType(),
                        signal.value,
                        "function " + fn.name());
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException("loop control cannot cross a function boundary", signal);
            } catch (RuntimeException failure) {
                if (recovering && !recoverHandlers.isEmpty() && recoverEligible(failure)) {
                    // finally blocks and defers have already run (unwind order);
                    // the handler's result becomes this function's result.
                    return shapeReturnedValue(fn.returnType(),
                            runRecoverHandlers(recoverHandlers, failure), "function " + fn.name());
                }
                throw dev.oreslang.runtime.SourceBoundaryTrace.record(failure, codeUnitId, fn.name(), "function");
            } finally {
                env.revokeReadonlyShapeLoans();
            }
        }

        /** Runtime `typeof value`: a readonly descriptor with name and to_string(). */
        private static Object typeInfoOf(Object value) {
            String name;
            if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) name = "int";
            else if (value instanceof Double || value instanceof Float) name = "float";
            else if (value instanceof String) name = "string";
            else if (value instanceof Boolean) name = "bool";
            else if (value instanceof OresObject object) name = object.klass.name();
            else if (value instanceof NominalEnumValue nominal) name = nominal.enumName();
            else if (value instanceof OptionValue) name = "Option";
            else if (value instanceof ResultValue) name = "Result";
            else if (value instanceof TupleList) name = "Tuple";
            else if (value instanceof List<?>) name = "List";
            else if (value == null) name = "void";
            else name = value.getClass().getSimpleName();
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("name", name);
            fields.put("to_string", (Invokable) ignored -> name);
            return new ReadonlyRecordValue(fields);
        }

        private static final String RECOVER_SLOT = "$recover$";

        private static boolean registersRecover(List<Ast.Stmt> body) {
            for (Ast.Stmt stmt : body) {
                if (stmt instanceof Ast.ExprStmt statement
                        && statement.expression() instanceof Ast.RuntimeCallExpr runtime
                        && runtime.operation().equals("recover")) return true;
            }
            return false;
        }

        @SuppressWarnings("unchecked")
        private void registerRecoverHandler(Object handler, Env env) {
            if (!(handler instanceof Invokable)) {
                throw new IllegalArgumentException("recover requires a |err, cursor| -> { ... } handler");
            }
            Object slot = env.lookup(RECOVER_SLOT);
            if (!(slot instanceof List<?> handlers)) {
                throw new IllegalStateException(
                        "recover is admitted only at the top level of a synchronous fnc body");
            }
            ((List<Object>) handlers).add(handler);
        }

        /**
         * Two-phase dispatch (defer-recover-unwind-v1): a raise always reaches
         * recover; an ordinary throw only when no catch or trap boundary is
         * active anywhere up the dynamic call chain; panic never.
         */
        private boolean recoverEligible(RuntimeException failure) {
            if (failure instanceof GuestRaise) return true;
            return failure instanceof GuestThrow && activeCatchers.get()[0] == 0;
        }

        /** Run handlers newest-first; `cursor.next()` delegates to the next older one. */
        private Object runRecoverHandlers(List<Object> handlers, RuntimeException failure) {
            Object errorView = guestErrorValue(failure);
            for (int i = handlers.size() - 1; i >= 0; i--) {
                Invokable handler = (Invokable) handlers.get(i);
                Map<String, Object> cursorFields = new LinkedHashMap<>();
                cursorFields.put("next", (Invokable) ignored -> { throw new RecoveryCursorNext(); });
                Object cursor = new ReadonlyRecordValue(cursorFields);
                try {
                    return invoke(invokableInvocation(handler, List.of(errorView, cursor)));
                } catch (RecoveryCursorNext delegated) {
                    // Terminal delegation: try the next older registration.
                }
            }
            throw failure;
        }

        /**
         * Heap-continuation counterpart of the recover boundary in
         * callFunctionBodyUnchecked. Defers have already run when the body
         * delivers its flow; cancellation unwinding is never recoverable.
         */
        private void runCallableBlock(
                SourceTask task,
                Ast.FunctionDecl function,
                List<Ast.Stmt> body,
                Env params,
                SourceFlowCont continuation) {
            // Each independently scheduled callable and inline suspending
            // call owns the children it creates, even when an ancestor still
            // owns a separate result receipt. Retire before returning to the
            // caller, using the same scheduler continuation as an explicit
            // structured scope. Allocate the backing scope only on admission.
            if (!ActorRuntime.inActorExecution()) {
                params.structuredTaskScope = null;
                ImplicitSourceTaskScope lexical = new ImplicitSourceTaskScope();
                params.implicitTaskScope = lexical;
                SourceCleanupFrame cleanup = task.registerSourceCleanup((owner, finished) -> {
                    SourceFlow cancelled = SourceFlow.throwing(owner.cancellationCause);
                    lexical.retired = true;
                    if (lexical.scope == null) finished.accept(owner, cancelled);
                    else finishStructuredTaskScope(owner, lexical.scope, cancelled, false, true, finished);
                });
                SourceFlowCont returned = continuation;
                continuation = (owner, flow) -> {
                    // Keep the cancellation frame armed while this normal
                    // retirement join is parked; a parent cancellation must
                    // still wait for the children to physically retire.
                    SourceFlowCont done = (resumed, completed) -> {
                        resumed.disarmSourceCleanup(cleanup);
                        returned.accept(resumed, completed);
                    };
                    lexical.retired = true;
                    if (lexical.scope == null) done.accept(owner, flow);
                    else finishStructuredTaskScope(owner, lexical.scope, flow, false, true, done);
                };
            }
            if (function == null || !registersRecover(body)) {
                runBlock(task, body, params, continuation);
                return;
            }
            List<Object> handlers = new ArrayList<>();
            params.define(RECOVER_SLOT, handlers, Ast.BindingKind.VAL);
            SourceFlowCont recovered = continuation;
            runBlock(task, body, params, (owner, flow) -> {
                if (flow.kind() != SourceFlowKind.THROW || owner.cancellationUnwinding
                        || !(OresFuture.unwrap(flow.failure()) instanceof RuntimeException failure)
                        || !recoverEligible(failure)) {
                    recovered.accept(owner, flow);
                    return;
                }
                runSuspendableRecoverHandlers(
                        owner, handlers, handlers.size() - 1, failure, params, recovered);
            });
        }

        /** Newest-first, with each handler free to suspend; see runRecoverHandlers. */
        private void runSuspendableRecoverHandlers(
                SourceTask task,
                List<Object> handlers,
                int index,
                RuntimeException failure,
                Env env,
                SourceFlowCont continuation) {
            if (index < 0) {
                continuation.accept(task, SourceFlow.throwing(failure));
                return;
            }
            Map<String, Object> cursorFields = new LinkedHashMap<>();
            cursorFields.put("next", (Invokable) ignored -> { throw new RecoveryCursorNext(); });
            Invocation invocation = invokableInvocation(
                    (Invokable) handlers.get(index),
                    List.of(guestErrorValue(failure), new ReadonlyRecordValue(cursorFields)));
            // A handler literal never declares a Future: a future here is its own
            // suspended body, whose result becomes this function's result.
            completeSourceInvocation(task, invocation, false, env,
                    (owner, value, handlerFailure) -> {
                        if (handlerFailure == null) {
                            continuation.accept(owner, SourceFlow.returning(value));
                        } else if (OresFuture.unwrap(handlerFailure) instanceof RecoveryCursorNext) {
                            runSuspendableRecoverHandlers(
                                    owner, handlers, index - 1, failure, env, continuation);
                        } else {
                            continuation.accept(owner, SourceFlow.throwing(handlerFailure));
                        }
                    });
        }

        private boolean methodContainsPotentialSuspension(
                Ast.MethodDecl method) {
            if (method.suspends()) return true;
            NodeId key = new NodeId(method);
            Boolean cached = callableSuspensionCache.get(key);
            if (cached != null) return cached;
            boolean result = methodBodyMaySuspend(method);
            callableSuspensionCache.put(key, result);
            return result;
        }

        /** The generic member scanner deliberately treats imported calls as
         * potentially suspending. The typed scalar-state startup profile can
         * prove the direct unshadowed unique-id intrinsic and checked guard
         * operations without weakening that general call-domain gate. */
        private boolean provedSealedScalarStartup(Ast.MethodDecl method) {
            if (!method.name().equals("on_start") || method.suspends() || method.async()
                    || !method.parameters().isEmpty()
                    || method.annotations().stream().noneMatch(a -> a.name().equals(dev.oreslang.runtime.SealedScalarState.WRITE_AUTHORITY))
                    || namedImports.containsKey("process") || namespaceImports.containsKey("process") || modules.containsKey("process")) return false;
            for (Ast.Stmt statement : method.body()) {
                if (statement instanceof Ast.BindingStmt binding) {
                    if (binding.name().equals("process")) return false;
                    if (binding.initializer() instanceof Ast.LiteralExpr) continue;
                    if (binding.initializer() instanceof Ast.CallExpr call && call.arguments().isEmpty()
                            && !call.typeArgumentsPresent() && call.callee() instanceof Ast.MemberExpr member
                            && member.receiver() instanceof Ast.NameExpr receiver && receiver.name().equals("process")
                            && member.member().equals("unique_id")) continue;
                    return false;
                }
                if (statement instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.RuntimeCallExpr call
                        && dev.oreslang.runtime.SealedScalarState.isGuard(call.operation())) continue;
                if (statement instanceof Ast.ReturnStmt returned && returned.value() == null) continue;
                return false;
            }
            return true;
        }

        private boolean methodBodyMaySuspend(Ast.MethodDecl method) {
            for (Ast.Stmt stmt : method.body()) {
                // Account for synchronous loops in instance methods as well
                // as free functions. The cached callability decision must
                // match the SourceTask cooperative backedge lowering.
                if (containsSourceLoop(stmt)
                        || statementContainsPotentialSuspension(
                                stmt,
                                java.util.Collections.newSetFromMap(
                                        new IdentityHashMap<>()))) {
                    return true;
                }
            }
            return false;
        }

        private void callGeneratorBodyRaw(
                Ast.FunctionDecl fn,
                List<?> args,
                GeneratorRuntime.Emitter<Object> emitter) {
            Env env = new Env(null, fn.nonLexical(), null, null, declarationModules.get(fn));
            bindCallableArguments(env, fn.parameters(), args, "generator " + fn.name());

            GeneratorRuntime.Emitter<Object> previous = activeGeneratorEmitter.get();
            Boolean previousAsync = activeGeneratorAsync.get();
            activeGeneratorEmitter.set(emitter);
            activeGeneratorAsync.set(fn.async() || fn.suspends());
            try {
                executeBlock(fn.body(), env);
            } catch (ReturnSignal signal) {
                if (signal.value != null) {
                    throw new IllegalStateException(
                            "generator return cannot carry a value; use yield for sequence elements");
                }
            } catch (TailCallSignal signal) {
                throw new IllegalStateException(
                        "generator completion cannot be tail-call lowered; use a bare return to finish", signal);
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException(
                        "loop control cannot cross a generator function boundary", signal);
            } finally {
                if (previous == null) activeGeneratorEmitter.remove();
                else activeGeneratorEmitter.set(previous);
                if (previousAsync == null) activeGeneratorAsync.remove();
                else activeGeneratorAsync.set(previousAsync);
            }
        }

        private Object callMethod(OresObject receiver, Ast.MethodDecl method, List<?> args) {
            return invoke(methodInvocation(receiver, method, args));
        }

        private Object callMethodRaw(OresObject receiver, Ast.MethodDecl method, List<?> args) {
            if (receiver.klass.actorKind() != Ast.ActorKind.NONE
                    && method.name().equals("tear_down")) {
                throw new SecurityException(
                        "actor tear_down is a runtime-only lifecycle hook, not a callable method");
            }
            if (args.size() != method.parameters().size()) {
                throw new IllegalArgumentException(
                        "method " + method.name() + " arity mismatch");
            }
            if (guardedCallActive()) {
                verifyGuardedMethod(receiver, method);
                validateGuardedArguments(method.parameters(), args);
            } else if (method.async() || methodContainsPotentialSuspension(method)) {
                OresFuture<Object> future =
                        startSourceMethodTask(method, receiver, args);
                // The task completion is an implementation envelope, not an
                // extra source-level Future. Match the existing free-function
                // rule for a synchronous callable explicitly returning Future.
                // Async methods keep their own declared task boundary.
                if (!method.async() && method.returnType().name().equals("Future")) {
                    return chainFuture(future, values -> values.getFirst(), true, false);
                }
                return returnSourceTaskResult(future, method.async());
            }
            if (args.size() != method.arity()) throw new IllegalArgumentException("method " + method.name() + " arity mismatch");
            Env env = new Env(null, false, declaringClass(method));
            env.guardBudget = GUARDED_CALL.get();
            if (!method.isStatic()) {
                env.instanceMethodOwner = declaringClass(method);
                env.define("self", receiver, Ast.BindingKind.VAL, declaringClass(method));
            }
            bindSyncReadonlyShapeArguments(env, method.parameters(), args, "method " + method.name());
            try {
                executeBlock(method.body(), env);
                return null;
            } catch (TailCallSignal signal) {
                return new TailCall(signal.invocation);
            } catch (ReturnSignal signal) {
                return shapeReturnedValue(method.returnType(), signal.value, "method " + method.name());
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException("loop control cannot cross a method boundary", signal);
            } catch (RuntimeException failure) {
                throw dev.oreslang.runtime.SourceBoundaryTrace.record(failure, codeUnitId, method.name(), "method");
            } finally {
                env.revokeReadonlyShapeLoans();
            }
        }

        private void executeBlock(List<Ast.Stmt> statements, Env parent) {
            executeBlock(statements, parent, false);
        }

        private void executeBlock(List<Ast.Stmt> statements, Env parent, boolean inheritedTailBarrier) {
            if (coverage != null) coverage.enterBody(statements);
            Env env = new Env(parent);
            ArrayDeque<RegisteredDefer> deferred = new ArrayDeque<>();
            boolean abnormalExit = false;
            Throwable pendingFailure = null;
            try {
                for (Ast.Stmt stmt : statements) executeStatement(stmt, env, deferred, inheritedTailBarrier);
            } catch (TailCallSignal signal) {
                throw signal;
            } catch (ReturnSignal | BreakSignal | ContinueSignal signal) {
                throw signal;
            } catch (RuntimeException | Error failure) {
                abnormalExit = true;
                pendingFailure = failure;
                throw failure;
            } finally {
                Throwable originalFailure = pendingFailure;
                // Always run the entire LIFO cleanup stack. In particular,
                // a failed defer must not prevent remaining resource cleanup.
                while (!deferred.isEmpty()) {
                    RegisteredDefer registration = deferred.pop();
                    try {
                        if (registration.bound() != null) {
                            invoke(invokableInvocation(registration.bound(), List.of()));
                        } else {
                            Ast.Expr cleanup = registration.delayed();
                            eval(cleanup instanceof Ast.LambdaExpr
                                    ? new Ast.CallExpr(cleanup, List.of())
                                    : cleanup, env);
                        }
                    } catch (RuntimeException | Error failure) {
                        pendingFailure = selectCleanupFailure(pendingFailure, failure);
                    }
                }
                try {
                    env.releaseMutexGuards(abnormalExit || pendingFailure != null);
                } catch (RuntimeException | Error failure) {
                    pendingFailure = selectCleanupFailure(pendingFailure, failure);
                }
                // If only the body failed, Java will rethrow it naturally.
                // If cleanup selected a stronger failure, rethrow it with the
                // earlier failure retained as a bounded suppressed diagnostic.
                if (pendingFailure != null && pendingFailure != originalFailure) {
                    if (pendingFailure instanceof RuntimeException runtimeFailure) {
                        throw runtimeFailure;
                    }
                    throw (Error) pendingFailure;
                }
            }
        }

        private void executeStatement(
                Ast.Stmt stmt,
                Env env,
                ArrayDeque<RegisteredDefer> deferred,
                boolean inheritedTailBarrier) {
            if (env.guardBudget != null) env.guardBudget.tick();
            if (coverage != null) coverage.enterStatement(stmt);
            // Defense in depth: source can reach this evaluator through host
            // adapters that do not run the normal TypeChecker on every call.
            // Never silently ignore an unlowered scoped resource statement.
            if (stmt instanceof Ast.UsingBorrowStmt) {
                throw new IllegalStateException(
                        "using request.borrow() as view is not executable without checked loan cleanup");
            }
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope) {
                Object value = eval(scope.name(), env);
                if (!(value instanceof String name)) {
                    throw new IllegalArgumentException(
                            "telemetry.span requires a string name");
                }
                try (var active = dev.oreslang.runtime.TelemetrySpanScope.open(name)) {
                    Env spanEnv = new Env(env);
                    spanEnv.define(scope.binding(), active, Ast.BindingKind.CONST);
                    executeBlock(scope.body(), spanEnv, true);
                }
                return;
            }
            if (ActorRuntime.currentActorKind() == ActorRuntime.ActorKind.UNTRUSTED) {
                context.schedulerSafepoint();
            }
            if (stmt instanceof Ast.BindingStmt binding) {
                if (binding.initializer() instanceof Ast.LambdaExpr) {
                    env.reserve(binding.name(), binding.kind());
                    env.initialize(binding.name(), eval(binding.initializer(), env));
                } else {
                    Object value = eval(binding.initializer(), env);
                    defineBinding(env, binding, value);
                }
                return;
            }
            if (stmt instanceof Ast.DestructureStmt destructure) {
                Object value = eval(destructure.initializer(), env);
                if (destructure.kind() == Ast.DestructureKind.SEQUENCE) {
                    bindSequenceDestructure(
                            iterableValues(value, env),
                            destructure.bindings(),
                            env,
                            "destructure");
                } else {
                    Set<String> selectedMembers = new LinkedHashSet<>();
                    for (Ast.DestructureBinding binding : destructure.bindings()) {
                        if (!binding.isDiscard() && !binding.rest()) selectedMembers.add(binding.name());
                    }
                    for (Ast.DestructureBinding binding : destructure.bindings()) {
                        if (binding.isDiscard()) continue;
                        Object bound = binding.rest()
                                ? destructureRestObject(value, selectedMembers)
                                : destructureMember(value, binding.name(), env);
                        Ast.ClassDecl staticView = binding.rest()
                                ? null
                                : objectDestructureStaticClassView(
                                        destructure.initializer(),
                                        binding.name(),
                                        env);
                        env.define(
                                binding.name(),
                                bound,
                                binding.kind(),
                                staticView);
                    }
                }
                return;
            }
            if (stmt instanceof Ast.ReturnStmt ret) {
                returnFrom(
                        ret.value(),
                        env,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
            }
            if (stmt instanceof Ast.YieldStmt yielded) {
                if (env.hasLiveMutexGuards()) {
                    throw new IllegalStateException("cannot yield while holding a live MutexGuard");
                }
                GeneratorRuntime.Emitter<Object> emitter = activeGeneratorEmitter.get();
                if (emitter == null) {
                    throw new IllegalStateException("yield executed outside a generator activation");
                }
                Object value = eval(yielded.value(), env);
                if (yielded.delegated()) {
                    Iterable<?> delegated = Boolean.TRUE.equals(activeGeneratorAsync.get())
                            ? asyncIterableValues(value, env)
                            : iterableValues(value, env);
                    try {
                        for (Object item : delegated) {
                            context.schedulerSafepoint();
                            emitter.emit(item);
                        }
                    } finally {
                        closeIterable(delegated);
                    }
                    return;
                }
                context.schedulerSafepoint();
                emitter.emit(value);
                return;
            }
            if (stmt instanceof Ast.ExprStmt expression) { eval(expression.expression(), env); return; }
            if (stmt instanceof Ast.DeferStmt defer) {
                RegisteredDefer registration = defer.boundFactory() == null
                        ? new RegisteredDefer(defer.expression(), null)
                        : bindDeferredFactory(defer.boundFactory(),
                                evaluateArguments(defer.boundFactory().arguments(), env), env);
                deferred.push(registration);
                return;
            }
            if (stmt instanceof Ast.BlockStmt block) {
                executeBlock(
                        block.body(),
                        env,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                return;
            }
            if (stmt instanceof Ast.TaskScopeStmt) {
                throw new IllegalStateException(
                        "structured Task scope reached synchronous source execution; "
                                + "suspension scan/lowering invariant violated");
            }
            if (stmt instanceof Ast.BreakStmt) throw new BreakSignal();
            if (stmt instanceof Ast.ContinueStmt) throw new ContinueSignal();
            if (stmt instanceof Ast.IfStmt ifStmt) {
                for (Ast.IfBranch branch : ifStmt.branches()) {
                    Env conditionEnv = new Env(env);
                    ConditionResult condition = evalCondition(branch.condition(), conditionEnv);
                    if (condition.matched()) {
                        Env branchEnv = new Env(conditionEnv);
                        condition.bindings().forEach((name, value) ->
                                branchEnv.define(name, value, Ast.BindingKind.VAL));
                        executeBlock(
                                branch.body(),
                                branchEnv,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                        return;
                    }
                }
                if (coverage != null && ifStmt.elseBody().isEmpty()) coverage.enterElse(ifStmt);
                executeBlock(
                        ifStmt.elseBody(),
                        env,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                return;
            }
            if (stmt instanceof Ast.MatchStmt matched) {
                Object subject = eval(matched.subject(), env);
                Ast.MatchArm selected = null;
                Map<String, Object> selectedBindings = Map.of();
                Ast.MatchArm fallback = null;

                for (Ast.MatchArm arm : matched.arms()) {
                    boolean catchAll = arm.guard() == null
                            && (arm.pattern() instanceof Ast.WildcardPattern
                                || arm.pattern() instanceof Ast.BindingPattern);
                    if (!matched.ordered() && catchAll) {
                        fallback = arm;
                        continue;
                    }

                    LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                    if (!patternMatches(arm.pattern(), subject, bindings)) continue;
                    Env armEnv = new Env(env);
                    bindings.forEach((name, value) ->
                            armEnv.define(name, value, Ast.BindingKind.VAL));
                    if (arm.guard() != null && !truth(eval(arm.guard(), armEnv))) continue;

                    if (matched.ordered()) {
                        executeBlock(
                                arm.body(),
                                armEnv,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                        return;
                    }
                    if (selected != null) {
                        throw new IllegalStateException(
                                "exclusive match invariant violated at runtime: more than one explicit arm matched; "
                                        + "the static pattern proof and runtime type metadata disagree");
                    }
                    selected = arm;
                    selectedBindings = immutableBindings(bindings);
                }

                if (selected == null && fallback != null) {
                    LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                    if (!patternMatches(fallback.pattern(), subject, bindings)) {
                        throw new IllegalStateException("match fallback did not accept the unmatched subject");
                    }
                    selected = fallback;
                    selectedBindings = immutableBindings(bindings);
                }

                if (selected == null) {
                    throw new IllegalStateException(
                            "exhaustive match invariant violated at runtime: no arm matched");
                }
                Env selectedEnv = new Env(env);
                selectedBindings.forEach((name, value) ->
                        selectedEnv.define(name, value, Ast.BindingKind.VAL));
                executeBlock(
                        selected.body(),
                        selectedEnv,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                return;
            }
            if (stmt instanceof Ast.SwitchStmt switched) {
                Object subject = eval(switched.subject(), env);
                for (Ast.SwitchCase arm : switched.cases()) {
                    boolean selected;
                    if (subject instanceof Long integer && arm.scalarMask() != null) {
                        selected = arm.scalarMask().matches(integer.longValue());
                    } else {
                        selected = false;
                        for (Ast.Expr constant : arm.constants()) {
                            if (valueEquals(subject, eval(constant, env))) {
                                selected = true;
                                break;
                            }
                        }
                    }
                    if (selected) {
                        executeBlock(
                                arm.body(),
                                env,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                        return;
                    }
                }
                executeBlock(
                        switched.defaultBody(),
                        env,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                return;
            }
            if (stmt instanceof Ast.SelectStmt selected) {
                executeSelectStatement(
                        selected,
                        env,
                        inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                return;
            }
            if (stmt instanceof Ast.TryStmt tried) {
                // A call under catch/finally is not a proper tail call: the
                // caller still owns exception/cleanup semantics after the call.
                // Track any pending failure so a later finally exit cannot
                // silently turn a failed root into exit(0), or replace an
                // earlier explicit exit with a different one.
                Throwable pendingTryFailure = null;
                try {
                    // An active catch is visible to the two-phase recover search:
                    // a callee's recover handler must not preempt this catch.
                    boolean countsAsCatcher = tried.hasCatch();
                    try {
                        if (countsAsCatcher) activeCatchers.get()[0]++;
                        try { executeBlock(tried.body(), env, true); }
                        finally { if (countsAsCatcher) activeCatchers.get()[0]--; }
                    }
                    catch (TailCallSignal signal) { throw signal; }
                    catch (ReturnSignal | BreakSignal | ContinueSignal signal) { throw signal; }
                    catch (OresPanic panic) { throw panic; }
                    catch (RuntimeException failure) {
                        // Guest catch may recover explicit denials and other ordinary
                        // errors, but must never consume panic, raise or scheduler control.
                        if (!tried.hasCatch() || !isGuestCatchableFailure(failure)) throw failure;
                        Env catchEnv = new Env(env);
                        catchEnv.define(tried.errorName(), guestErrorValue(failure), Ast.BindingKind.VAL);
                        executeBlock(tried.catchBody(), catchEnv, true);
                    }
                } catch (RuntimeException | Error failure) {
                    pendingTryFailure = failure;
                    throw failure;
                } finally {
                    try {
                        executeBlock(tried.finallyBody(), env, true);
                    } catch (RuntimeException | Error cleanupFailure) {
                        if (pendingTryFailure != null
                                && (isUnmaskableFailure(pendingTryFailure)
                                        || cleanupFailure instanceof ProcessExitSignal)) {
                            if (pendingTryFailure != cleanupFailure) {
                                suppressCleanupFailure(pendingTryFailure, cleanupFailure);
                            }
                        } else {
                            if (pendingTryFailure != null && pendingTryFailure != cleanupFailure) {
                                suppressCleanupFailure(cleanupFailure, pendingTryFailure);
                            }
                            throw cleanupFailure;
                        }
                    }
                }
                return;
            }
            if (stmt instanceof Ast.ForOfDestructureStmt loop) {
                Object iterable = eval(loop.iterable(), env);
                Iterable<?> values = loop.asyncIteration()
                        ? asyncIterableValues(iterable, env)
                        : iterableValues(iterable, env);
                try {
                    for (Object item : values) {
                        context.schedulerSafepoint();
                        Env iteration = new Env(env);
                        bindSequenceDestructure(iterableValues(item, env), loop.bindings(), iteration,
                                "for-of destructure");
                        try {
                            executeBlock(
                                    loop.body(),
                                    iteration,
                                    inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                        } catch (ContinueSignal ignored) {
                            continue;
                        } catch (BreakSignal ignored) {
                            break;
                        }
                    }
                } finally {
                    closeIterable(values);
                }
                return;
            }
            if (stmt instanceof Ast.ForOfStmt loop) {
                Object iterable = eval(loop.iterable(), env);
                Iterable<?> values = loop.asyncIteration()
                        ? asyncIterableValues(iterable, env)
                        : iterableValues(iterable, env);
                NativeAttoSequence loan = env.guardBudget != null && iterable instanceof NativeAttoSequence sequence
                        ? sequence : null;
                if (loan != null) loan.acquireRead();
                try {
                    for (Object item : values) {
                        if (env.guardBudget != null) env.guardBudget.tick();
                        context.schedulerSafepoint();
                        Env iteration = new Env(env);
                        iteration.define(loop.bindingName(), item, loop.bindingKind());
                        try {
                            executeBlock(
                                    loop.body(),
                                    iteration,
                                    inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                        } catch (ContinueSignal ignored) {
                            continue;
                        } catch (BreakSignal ignored) {
                            break;
                        }
                    }
                } finally {
                    try { closeIterable(values); }
                    finally { if (loan != null) loan.releaseRead(); }
                }
                return;
            }
            if (stmt instanceof Ast.ForStmt loop) {
                Env loopEnv = new Env(env);
                if (loop.initializer() != null) {
                    executeStatement(
                            loop.initializer(),
                            loopEnv,
                            new ArrayDeque<>(),
                            inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                }
                while (loop.condition() == null || truth(eval(loop.condition(), loopEnv))) {
                    context.schedulerSafepoint();
                    try {
                        executeBlock(
                                loop.body(),
                                loopEnv,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                    } catch (ContinueSignal ignored) {
                        // Conventional for-loops still execute their update on continue.
                    } catch (BreakSignal ignored) {
                        break;
                    }
                    if (loop.update() != null) {
                        if (coverage != null) coverage.enterStatement(loop.update());
                        eval(loop.update(), loopEnv);
                    }
                }
                return;
            }
            if (stmt instanceof Ast.DoWhileStmt loop) {
                do {
                    context.schedulerSafepoint();
                    try {
                        executeBlock(
                                loop.body(),
                                env,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                    } catch (ContinueSignal ignored) {
                        // Continue in a post-test loop still evaluates the condition.
                    } catch (BreakSignal ignored) {
                        break;
                    }
                } while (truth(eval(loop.condition(), env)));
                return;
            }
            if (stmt instanceof Ast.LoopStmt loop) {
                while (true) {
                    context.schedulerSafepoint();
                    try {
                        executeBlock(
                                loop.body(),
                                env,
                                inheritedTailBarrier || !deferred.isEmpty() || env.hasLiveMutexGuards());
                    } catch (ContinueSignal ignored) {
                        continue;
                    } catch (BreakSignal ignored) {
                        break;
                    }
                }
            }
        }

        private void executeSelectStatement(
                Ast.SelectStmt selected,
                Env env,
                boolean tailBarrier) {
            // Fail before evaluating channel/payload expressions or committing
            // a ready operation. Future cancellation is not rollback.
            if (selected.mode() == Ast.WaitMode.NONBLOCKING
                    && !ActorRuntime.inActorExecution()) {
                throw new IllegalStateException(
                        "static nb select branches require an actor execution context; "
                                + "use 'nb select from cases' when you only need a Future");
            }
            ChannelRuntime.SelectSet set = buildStaticSelectSet(selected, env);
            ChannelRuntime.SelectPolicy policy = runtimeSelectPolicy(selected.policy());

            if (selected.mode() == Ast.WaitMode.IMMEDIATE) {
                java.util.Optional<ChannelRuntime.SelectResult> result =
                        set.trySelect(policy);
                if (result.isPresent()) {
                    executeSelectedArm(
                            selected,
                            result.get(),
                            env,
                            tailBarrier,
                            false);
                }
                return;
            }

            OresFuture<ChannelRuntime.SelectResult> future =
                    set.selectAsync(policy);

            if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                // Execution-domain admission occurred before selectAsync().
                ActorRuntime.ContinuationTarget target =
                        context.actors().captureCurrentContinuationTarget();
                Env captured = env.snapshot();
                context.actors().enqueueOnCompletion(
                        future,
                        target,
                        (result, failure) -> {
                            if (failure != null) throw propagateAsyncFailure(failure);
                            executeSelectedArm(
                                    selected,
                                    result,
                                    captured,
                                    true,
                                    true);
                        });
                return;
            }

            ChannelRuntime.SelectResult result =
                    (ChannelRuntime.SelectResult)
                            awaitBlockingChannelFuture(future, "select");
            executeSelectedArm(selected, result, env, tailBarrier, false);
        }

        private ChannelRuntime.SelectSet buildStaticSelectSet(Ast.SelectStmt selected, Env env) {
            return new PreparedSelection(selected, env).selectSet();
        }

        /** Evaluate operands once. A readiness check offers a line without
         * consuming it. Only the chosen index may commit that reservation. */
        private final class PreparedSelection {
            final ArrayList<ChannelRuntime.SelectCase> cases = new ArrayList<>();
            final ChannelRuntime.SelectPolicy policy;
            final ChannelRuntime.StaticSiteCursor cursor;
            final Map<Integer, SourceTextTail> tails = new LinkedHashMap<>();
            int inputIndex = -1;
            boolean hasLines;
            SourceStdin.Reader input;
            SourceCleanupFrame cleanup;

            PreparedSelection(Ast.SelectStmt selected, Env env) {
                policy = runtimeSelectPolicy(selected.policy());
                cursor = staticSelectCursor(selected);
                for (var arm : selected.arms()) {
                    switch (arm.operation()) {
                        case DEFAULT -> cases.add(ChannelRuntime.defaultCase());
                        case WRITE -> cases.add(ChannelRuntime.write(
                                requireChannel(eval(arm.channel(), env), "writech select case"),
                                eval(arm.value(), env)));
                        case AWAIT -> {
                            if (!(eval(arm.channel(), env) instanceof OresFuture<?> future))
                                throw new IllegalArgumentException("when await requires Oreslang Future<T> (not a host callback)");
                            cases.add(ChannelRuntime.await(future));
                        }
                        case READ -> {
                            Object endpoint = eval(arm.channel(), env);
                            if (endpoint instanceof StdinFacade) {
                                context.requireCapability(IsolatePolicy.Capability.STDIN, "select readch stdio.in");
                                if (inputIndex >= 0) throw new IllegalArgumentException("duplicate stdin read");
                                inputIndex = cases.size();
                            } else if (endpoint instanceof OresObject object && object.owner.context == context
                                    && object.owner.codeUnitId.equals("@std/fs.atto")
                                    && object.klass.name().equals("TextTail")
                                    && object.fields.get("handle") instanceof SourceTextTail tail) {
                                if (tails.containsValue(tail)) throw new IllegalArgumentException("duplicate tail read");
                                tails.put(cases.size(), tail);
                            } else {
                                cases.add(ChannelRuntime.read(requireChannel(endpoint, "readch select case")));
                                continue;
                            }
                            cases.add(null);
                            hasLines = true;
                        }
                    }
                }
            }

            ChannelRuntime.SelectSet selectSet() {
                return ChannelRuntime.SelectSet.forStaticSite(cases, cursor);
            }

            void start(SourceTask task, SourceValueCont winner) {
                try {
                    if (inputIndex >= 0) input = context.sourceStdin().beginRead(task);
                    cleanup = task.registerSourceCleanup((owner, finished) -> {
                        if (input != null) input.close();
                        finished.accept(owner, SourceFlow.normal());
                    });
                } catch (RuntimeException | Error failure) {
                    if (input != null) input.close();
                    winner.accept(task, null, failure);
                    return;
                }
                poll(task, winner);
            }

            private void offer(int slot, Object value) {
                // trySelect installs no pending waiters. It uses the same fair
                // cursor for all reads, ready Futures and channel operations.
                cases.set(slot, ChannelRuntime.await(value == null
                        ? new OresFuture<Object>() : OresFuture.completed(value)));
            }

            private void poll(SourceTask task, SourceValueCont winner) {
                var reserved = new java.util.HashMap<Integer, SourceTextTail.Reservation>();
                ChannelRuntime.SelectResult chosen = null;
                Throwable failure = null;
                try {
                    if (input != null) {
                        var offer = input.poll();
                        offer(inputIndex, offer == null ? null : lineResult(offer));
                    }
                    for (var entry : tails.entrySet()) {
                        try {
                            var line = entry.getValue().poll();
                            if (line != null) reserved.put(entry.getKey(), line);
                            offer(entry.getKey(), line);
                        } catch (java.io.IOException ex) {
                            offer(entry.getKey(), new ResultValue(false, new SourceTextTail.IoError(3, "Tail read failed")));
                        }
                    }
                    chosen = selectSet().trySelect(policy).orElse(null);
                    if (chosen == null) {
                        task.suspend(context.vm().nextInputTick(), (owner, ignored, error) -> {
                            if (error == null) poll(owner, winner);
                            else finish(owner, winner, null, error);
                        });
                        return;
                    }
                    if (chosen.index() == inputIndex) input.commit();
                    var line = reserved.get(chosen.index());
                    if (line != null) {
                        chosen = new ChannelRuntime.SelectResult(chosen.index(), ChannelRuntime.SelectOperation.READ,
                                new ResultValue(true, new OptionValue(true, line.commit())));
                    }
                } catch (RuntimeException | Error error) {
                    failure = error;
                } finally {
                    reserved.values().forEach(SourceTextTail.Reservation::close);
                }
                finish(task, winner, chosen, failure);
            }

            private void finish(SourceTask task, SourceValueCont winner, ChannelRuntime.SelectResult chosen, Throwable error) {
                if (input != null) input.close();
                task.disarmSourceCleanup(cleanup);
                task.dispatchImmediateSourceCallback(() -> winner.accept(task, chosen, error));
            }
        }

        private ChannelRuntime.StaticSiteCursor staticSelectCursor(Ast.SelectStmt selected) {
            ActorRuntime actorRuntime = ActorRuntime.currentActorRuntime();
            if (actorRuntime != null) {
                if (actorRuntime != context.actors()) {
                    throw new SecurityException(
                            "static select attempted to cross ActorRuntime ownership");
                }
                return actorRuntime.actorLocalSelectCursor(selected);
            }
            synchronized (rootStaticSelectCursors) {
                return rootStaticSelectCursors
                        .computeIfAbsent(selected, ignored -> new ChannelRuntime.StaticSiteCursor());
            }
        }

        private void executeSelectedArm(
                Ast.SelectStmt selected,
                ChannelRuntime.SelectResult result,
                Env parent,
                boolean tailBarrier,
                boolean detached) {
            if (result.index() < 0 || result.index() >= selected.arms().size()) {
                throw new IllegalStateException(
                        "select result index is outside its source arm set: "
                                + result.index());
            }

            Ast.SelectArm arm = selected.arms().get(result.index());
            Env armEnv = new Env(parent);
            if ((arm.operation() == Ast.ChannelOperation.READ
                    || arm.operation() == Ast.ChannelOperation.AWAIT)
                    && arm.bindingName() != null) {
                armEnv.define(
                        arm.bindingName(),
                        result.value(),
                        arm.bindingKind());
            }

            if (!detached) {
                // Procedural do-select has the same enclosing-callable control
                // scope as do-match/do-switch; do not swallow ReturnSignal.
                executeBlock(arm.body(), armEnv, tailBarrier);
                return;
            }

            try {
                executeBlock(arm.body(), armEnv, true);
            } catch (ReturnSignal returned) {
                if (returned.value != null && !selected.explicitDo()) {
                    throw new IllegalStateException(
                            "nb select continuation cannot return a value");
                }
                // do nb select may discard an arm-local return value.
            } catch (BreakSignal | ContinueSignal escapedLoopControl) {
                throw new IllegalStateException(
                        "nb select continuation cannot break/continue an enclosing loop",
                        escapedLoopControl);
            }
        }

        private static boolean isStdioStream(Object target) {
            return target instanceof StdoutFacade || target instanceof StderrFacade
                    || target instanceof StdinFacade;
        }

        /**
         * stdio streams behave as line channels: writech stdio.out/stdio.err
         * writes one line. Blocking stdin reads require a source continuation.
         */
        private Object stdioStreamOperation(Object target, Ast.ChannelOpExpr operation, Object value) {
            boolean write = operation.operation() == Ast.ChannelOperation.WRITE;
            if (write && target instanceof StdoutFacade stdout) {
                stdout.println(List.of(value));
                return null;
            }
            if (write && target instanceof StderrFacade stderr) {
                stderr.println(value);
                return null;
            }
            if (!write && target instanceof StdinFacade) {
                if (operation.mode() != Ast.WaitMode.IMMEDIATE)
                    throw new IllegalStateException("blocking stdin read requires a source continuation");
                context.requireCapability(IsolatePolicy.Capability.STDIN, "try readch stdio.in");
                try (var reader = context.sourceStdin().beginRead(this)) {
                    return reader.poll() == null ? new OptionValue(false, null)
                            : new OptionValue(true, lineResult(reader.commit()));
                }
            }
            throw new IllegalArgumentException(
                    (write ? "writech" : "readch") + " is not supported on this stdio stream");
        }

        private Object evalChannelOperation(
                Ast.ChannelOpExpr operation,
                Env env) {
            Object channelTarget = eval(operation.channel(), env);
            if (isStdioStream(channelTarget)) {
                Object written = operation.operation() == Ast.ChannelOperation.WRITE
                        ? eval(operation.value(), env) : null;
                return stdioStreamOperation(channelTarget, operation, written);
            }
            ChannelRuntime.Channel<Object> channel = requireChannel(
                    channelTarget,
                    operation.operation() == Ast.ChannelOperation.READ
                            ? "readch"
                            : "writech");

            if (operation.operation() == Ast.ChannelOperation.READ) {
                return switch (operation.mode()) {
                    case IMMEDIATE -> {
                        java.util.Optional<Object> value = channel.tryRead();
                        yield value.isPresent()
                                ? new OptionValue(true, value.get())
                                : new OptionValue(false, null);
                    }
                    case NONBLOCKING -> context.actors()
                            .ownCurrentActorFuture(channel.readAsync());
                    case BLOCKING -> awaitBlockingChannelFuture(
                            channel.readAsync(),
                            "readch");
                };
            }

            Object value = eval(operation.value(), env);
            if (operation.callback()) {
                if (!ActorRuntime.inActorExecution()) {
                    throw new IllegalStateException(
                            "nb cb writech can only execute inside an actor turn");
                }
                OresFuture<Void> completion = channel.writeAsync(value);
                ActorRuntime.ContinuationTarget target =
                        context.actors().captureCurrentContinuationTarget();
                Env callbackEnv = env.snapshot();
                context.actors().enqueueOnCompletion(
                        completion,
                        target,
                        (ignored, failure) -> {
                            if (failure != null) {
                                throw propagateAsyncFailure(OresFuture.unwrap(failure));
                            }
                            try {
                                executeBlock(operation.callbackBody(), callbackEnv, true);
                            } catch (ReturnSignal returned) {
                                if (returned.value != null) {
                                    throw new IllegalStateException(
                                            "nb cb writech callback cannot return a value");
                                }
                            } catch (BreakSignal | ContinueSignal control) {
                                throw new IllegalStateException(
                                        "nb cb writech callback cannot break/continue an enclosing loop",
                                        control);
                            }
                        });
                return null;
            }

            return switch (operation.mode()) {
                case IMMEDIATE -> channel.tryWriteResult(value);
                case NONBLOCKING -> context.actors()
                        .ownCurrentActorFuture(channel.writeAsync(value));
                case BLOCKING -> {
                    awaitBlockingChannelFuture(
                            channel.writeAsync(value),
                            "writech");
                    yield null;
                }
            };
        }

        private Object awaitBlockingChannelFuture(
                OresFuture<?> future,
                String operation) {
            if (future.isDone()) return future.join();
            if (ActorRuntime.inActorExecution()
                    || context.vm().isRootSchedulerCurrent()) {
                // This registration belongs only to this attempted blocking
                // operation. Remove it before failing closed so no waiter leaks.
                future.cancel(false);
                throw new IllegalStateException(
                        operation
                                + " would suspend a scheduler-owned actor/root turn, but the current "
                                + "interpreter has not yet lowered this call stack to the OresScheduler "
                                + "resumable-task ABI; the runtime refuses to park a scheduler carrier. "
                                + "Use nb " + operation
                                + " or a ready/immediate case until continuation lowering is active.");
            }
            // Transitional host/embedder path. Scheduler carriers never reach here.
            return future.join();
        }

        @SuppressWarnings("unchecked")
        private ChannelRuntime.Channel<Object> requireChannel(
                Object value,
                String where) {
            if (!(value instanceof ChannelRuntime.Channel<?> channel)) {
                throw new IllegalArgumentException(
                        where + " requires Channel<T>; got " + value);
            }
            return (ChannelRuntime.Channel<Object>) channel;
        }

        private ChannelRuntime.SelectSet asSelectSet(Object value) {
            if (value instanceof ChannelRuntime.SelectSet set) return set;
            if (value instanceof ChannelRuntime.SelectPlan plan)
                return plan.selectSetSnapshot();
            if (value instanceof ChannelRuntime.DynamicSelectPlan<?> plan)
                return plan.selectSetSnapshot();
            if (value instanceof OresKeyedMap<?, ?> map)
                value = map.shallowSnapshot();

            ArrayList<ChannelRuntime.SelectCase> cases = new ArrayList<>();
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (cases.size() == ChannelRuntime.MAX_SELECT_CASES)
                        throw new ChannelRuntime.SelectAdmissionException(
                                "select case count exceeds maximum "
                                        + ChannelRuntime.MAX_SELECT_CASES);
                    cases.add(requireSelectCase(item));
                }
                return new ChannelRuntime.SelectSet(cases);
            }
            if (value instanceof Map<?, ?> map) {
                for (Object item : map.values()) {
                    if (cases.size() == ChannelRuntime.MAX_SELECT_CASES)
                        throw new ChannelRuntime.SelectAdmissionException(
                                "select case count exceeds maximum "
                                        + ChannelRuntime.MAX_SELECT_CASES);
                    cases.add(requireSelectCase(item));
                }
                return new ChannelRuntime.SelectSet(cases);
            }
            throw new IllegalArgumentException(
                    "dynamic select requires SelectSet or list/map of SelectCase values");
        }

        private ChannelRuntime.SelectCase requireSelectCase(Object value) {
            if (value instanceof ChannelRuntime.SelectCase selectCase) {
                return selectCase;
            }
            throw new IllegalArgumentException(
                    "dynamic select collection contains non-SelectCase value: "
                            + value);
        }

        private ChannelRuntime.SelectPolicy runtimeSelectPolicy(
                Ast.SelectPolicy policy) {
            return switch (policy) {
                case FAIR -> ChannelRuntime.SelectPolicy.FAIR;
                case PRIORITY -> ChannelRuntime.SelectPolicy.PRIORITY;
                case RANDOM -> ChannelRuntime.SelectPolicy.RANDOM;
            };
        }

        private RuntimeException propagateAsyncFailure(Throwable failure) {
            if (failure instanceof RuntimeException runtime) return runtime;
            if (failure instanceof Error error) throw error;
            return new RuntimeException(failure);
        }

        private void returnFrom(Ast.Expr value, Env env, boolean tailBarrier) {
            if (value == null) throw new ReturnSignal(null);

            if (!tailBarrier) {
                if (value instanceof Ast.CallExpr call) {
                    if (isBooleanIntrinsicCall(call, env)) {
                        throw new ReturnSignal(evalBooleanIntrinsic(call, env));
                    }
                    Invocation invocation = prepareInvocation(call, env);
                    boolean localTailTarget = invocation.kind() == InvocationKind.INVOKABLE
                            ? invocation.target() instanceof TailCallable callable
                                    && callable.owner() == this
                            : invocation.owner() == this;
                    if (localTailTarget) {
                        throw new TailCallSignal(invocation);
                    }
                    // Crossing an untyped linked-code-unit boundary keeps this
                    // activation until the imported call returns so the caller's
                    // declared return-shape check still runs.
                    throw new ReturnSignal(invoke(invocation));
                }
                if (value instanceof Ast.ConditionalExpr conditional) {
                    Ast.Expr selected = truth(eval(conditional.condition(), env))
                            ? conditional.whenTrue()
                            : conditional.whenFalse();
                    returnFrom(selected, env, false);
                    return;
                }
            }

            throw new ReturnSignal(eval(value, env));
        }

        private static boolean isActorLexicalBoundary(Ast.ClassDecl lexicalClass) {
            return lexicalClass != null
                    && lexicalClass.actorKind() != Ast.ActorKind.NONE;
        }

        private void requireExplicitClassCallableImport(Env env, String name) {
            Ast.ClassDecl lexicalClass = env.lexicalContainerClass();
            if (!isActorLexicalBoundary(lexicalClass)) return;
            throw new IllegalArgumentException(
                    "actor '" + lexicalClass.name()
                            + "' cannot implicitly access file/module callable '"
                            + name + "'; move the dependency to another source unit and import it explicitly");
        }

        private void requireLexicalNamespaceAccess(Env env, String namespace, String kind) {
            Ast.ClassDecl lexicalClass = env.lexicalContainerClass();
            if (!isActorLexicalBoundary(lexicalClass)) return;
            throw new IllegalArgumentException(
                    "actor '" + lexicalClass.name()
                            + "' cannot implicitly access " + kind + " '" + namespace
                            + "'; same-file placement does not grant actor dependency authority");
        }

        private void requireLexicalClassAccess(Env env, Ast.ClassDecl target) {
            Ast.ClassDecl lexicalClass = env.lexicalContainerClass();
            if (!isActorLexicalBoundary(lexicalClass) || lexicalClass == target
                    || target.actorKind() != Ast.ActorKind.NONE // sibling actors: isolated mailboxes
                    || dev.oreslang.types.TypeChecker.isPreludeClass(target)) return;
            throw new IllegalArgumentException(
                    "actor '" + lexicalClass.name()
                            + "' cannot implicitly access sibling "
                            + (target.actorKind() == Ast.ActorKind.NONE ? "class '" : "actor '")
                            + target.name()
                            + "'; move the dependency to another source unit and import it explicitly");
        }

        private String classOwner(Ast.ClassDecl target) {
            for (Map.Entry<String, Ast.ClassDecl> entry : classes.entrySet()) {
                if (entry.getValue() != target) continue;
                String key = entry.getKey();
                String suffix = "." + target.name();
                if (key.endsWith(suffix)) {
                    return key.substring(0, key.length() - suffix.length());
                }
            }
            return Parser.ROOT_MODULE;
        }

        /**
         * Inline |a,b| stages are unary in the pipeline algebra: they consume
         * one statically checked Tuple[aType,bType], then bind each slot once.
         * |whole| continues to receive the unexpanded tuple. This runtime
         * arity guard protects against malformed or incompatible guest values;
         * only the independent type/ownership check authorizes destructuring.
         */
        private List<Object> inlinePipelineLambdaArguments(
                Ast.CallExpr call, List<Object> incoming) {
            if (!(call.callee() instanceof Ast.LambdaExpr lambda)
                    || call.origin() != Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                    || incoming.size() != 1) {
                throw new IllegalArgumentException(
                        "inline value pipeline requires exactly one upstream argument");
            }
            int arity = lambda.parameters().size();
            if (arity < 1) {
                throw new IllegalArgumentException(
                        "inline value pipeline lambda requires at least one parameter");
            }
            if (arity == 1) return incoming;
            Object value = incoming.getFirst();
            if (!(value instanceof List<?> tuple) || tuple.size() != arity) {
                throw new IllegalArgumentException(
                        "inline value pipeline tuple arity mismatch: expected " + arity);
            }
            // Tuple slots are already evaluated. Do not evaluate or clone any
            // owned element when constructing the invocation argument list.
            return new ArrayList<>(tuple);
        }

        private static boolean isPkgRootMember(Ast.MemberExpr member) {
            return member.receiver() instanceof Ast.NameExpr root
                    && root.name().equals(Parser.PKG_ROOT_NAMESPACE);
        }

        private static boolean isImportsMember(Ast.MemberExpr member) {
            return member.receiver() instanceof Ast.NameExpr root
                    && root.name().equals(Parser.IMPORTS_NAMESPACE);
        }

        private void requireUnqualifiedRootCallNotShadowed(Ast.CallExpr call, Env env) {
            if (!(call.callee() instanceof Ast.NameExpr name)
                    || env.lookup(name.name()) != Env.MISSING) return;
            String local = name.name();
            boolean imported = hostFunctionImports.containsKey(local)
                    || (namedImports.containsKey(local)
                        && namedImports.get(local).declaration().kind() == Ast.ImportKind.FUNCTION);
            if (imported && functions.containsKey(Parser.ROOT_MODULE + "." + local)
                    && findQualifiedFunction(
                            Parser.ROOT_MODULE + "." + local, call.arguments().size()) == null) {
                throw new IllegalArgumentException(
                        "file-root function '" + local + "' has no matching arity; "
                                + "use imports::" + local + "(...) for the explicit import");
            }
        }

        /**
         * The import a bare name selects. A file-root function of the same name
         * wins, as the type checker already decided; imports::name still
         * reaches the import.
         */
        private ImportedBinding unshadowedImport(String name) {
            return functions.containsKey(Parser.ROOT_MODULE + "." + name)
                    ? null : namedImports.get(name);
        }

        private ImportedBinding namedImportedFnc(String name) {
            if (hostFunctionImports.containsKey(name)) return null;
            ImportedBinding bound = namedImports.get(name);
            if (bound == null || bound.declaration().kind() != Ast.ImportKind.FUNCTION
                    || bound.declaration().wildcard()) {
                throw new IllegalArgumentException(
                        "imports::" + name + " requires an explicitly named import fnc");
            }
            return bound;
        }

        private Invocation prepareExplicitImportInvocation(String name, List<Object> args) {
            ImportedBinding bound = namedImportedFnc(name);
            if (hostFunctionImports.containsKey(name)) {
                Invokable host = hostFunctions.get(name);
                if (host == null) throw new IllegalArgumentException(
                        "imports::" + name + " has no authorized host invocation");
                return invokableInvocation(host, args);
            }
            return importedTarget(bound.declaration()).prepareImportedInvocation(
                    Ast.ImportKind.FUNCTION, bound.sourceName(), args);
        }

        private Object explicitImportValue(String name) {
            throw new IllegalArgumentException(
                    "imports::" + name + " is direct-call-only; imported function values "
                            + "require a linked ownership/effect/lifetime signature");
        }

        private Object pkgRootFunctionValue(String name) {
            throw new IllegalArgumentException(
                    "pkg::" + name + " is direct-call-only in this checked profile");
        }

        private Ast.FunctionDecl pkgRootCallable(String name, int arity, Env env) {
            if (name.equals("init")) {
                throw new IllegalArgumentException("pkg::init is a runtime lifecycle hook");
            }
            requireExplicitClassCallableImport(env, name);
            Ast.FunctionDecl fn = findQualifiedFunction(Parser.ROOT_MODULE + "." + name, arity);
            if (fn == null || fn.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "pkg::" + name + " has no ordinary file-root callable at arity " + arity);
            }
            return fn;
        }

        /** Resolve only a direct bare call, not an extracted method value. */
        private Ast.CallExpr implicitSelfMethodCall(Ast.CallExpr call, Env env) {
            if (call.origin() == Ast.CallOrigin.DIRECT
                    && call.callee() instanceof Ast.NameExpr bareState
                    && bareState.name().equals("handle_state")
                    && env.instanceMethodOwner() != null
                    && env.instanceMethodOwner().actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: bare actor handle_state "
                                + "cannot resolve to an imported or file-root function");
            }
            if (call.origin() != Ast.CallOrigin.DIRECT
                    || !(call.callee() instanceof Ast.NameExpr name)
                    || CallableSelector.reservedImplicitReceiverCallName(name.name())
                    || env.lookup(name.name()) != Env.MISSING) return null;
            Ast.ClassDecl owner = env.instanceMethodOwner();
            if (owner == null || env.accessClass() != owner) return null;
            Object self = env.lookup("self");
            if (!(self instanceof OresObject receiver)
                    || !receiver.owner.hasInstanceMethodNamed(
                            owner, name.name(), classVisitSet())) return null;
            return call.rewrite(
                    new Ast.MemberExpr(new Ast.NameExpr("self"), name.name()),
                    call.typeArguments(), call.typeArgumentsPresent(), call.arguments());
        }

        private Invocation prepareInvocation(Ast.CallExpr call, Env env) {
            CheckedDispatchPlansV1.Plan plan = checkedDispatchPlans.get(call);
            if (dev.oreslang.types.DirectNamedCallV1.hasNamed(call)) {
                var target = requireDirectNamedTarget(call, env);
                var values = evaluateArguments(dev.oreslang.types.DirectNamedCallV1.sourceArguments(call), env);
                return functionInvocation(target.function(),
                        dev.oreslang.types.DirectNamedCallV1.abiValues(target.argumentBinding(), values));
            }
            if (call.origin() == Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                    && call.callee() instanceof Ast.LambdaExpr) {
                // A pipeline is value-first. Constructing a closure can read
                // captures, so its environment must be observed AFTER the
                // upstream expression has been evaluated exactly once.
                List<Object> args = evaluateArguments(call.arguments(), env);
                Object callee = eval(call.callee(), env);
                if (!(callee instanceof Invokable callable)) {
                    throw new IllegalArgumentException("pipeline lambda is not callable");
                }
                return invokableInvocation(callable, inlinePipelineLambdaArguments(call, args));
            }
            String integerIntrinsic = integerIntrinsicName(call, env);
            String mathIntrinsic = integerIntrinsic == null ? mathIntrinsicName(call, env) : null;
            String numericIntrinsic = integerIntrinsic != null ? integerIntrinsic : mathIntrinsic;
            String numericOwner = integerIntrinsic != null ? "Integer" : "Math";
            if (numericIntrinsic != null) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException(
                            numericOwner + "." + numericIntrinsic + " does not accept type arguments");
                }
                List<Object> values = evaluateArguments(call.arguments(), env);
                return invokableInvocation(
                        arguments -> numericOwner.equals("Math")
                                ? applyMathIntrinsic(numericIntrinsic, arguments)
                                : applyIntegerIntrinsic(numericOwner, numericIntrinsic, arguments),
                        values);
            }
            // A lexical instance family wins before arity and file/import lookup.
            Ast.CallExpr implicit = implicitSelfMethodCall(call, env);
            if (implicit != null) return prepareInvocation(implicit, env);
            requireUnqualifiedRootCallNotShadowed(call, env);
            if (call.callee() instanceof Ast.MemberExpr pkg && isPkgRootMember(pkg)) {
                if (call.origin() != Ast.CallOrigin.DIRECT)
                    throw new IllegalArgumentException("pkg:: callable is direct-call-only");
                Ast.FunctionDecl fn = pkgRootCallable(pkg.member(), call.arguments().size(), env);
                return functionInvocation(fn, evaluateArguments(call.arguments(), env));
            }
            if (call.callee() instanceof Ast.MemberExpr imported && isImportsMember(imported)) {
                if (call.origin() != Ast.CallOrigin.DIRECT)
                    throw new IllegalArgumentException("imports:: callable is direct-call-only");
                namedImportedFnc(imported.member());
                return prepareExplicitImportInvocation(
                        imported.member(), evaluateArguments(call.arguments(), env));
            }
            if (call.callee() instanceof Ast.MemberExpr enumMember
                    && enumMember.receiver() instanceof Ast.NameExpr enumOwner
                    && env.lookup(enumOwner.name()) == Env.MISSING) {
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(
                                enumOwner.name() + "." + enumMember.member());
                if (enumCase != null) {
                    List<Object> args =
                            evaluateArguments(call.arguments(), env);
                    return invokableInvocation(
                            ignored -> constructNominalEnum(enumCase, args),
                            List.of());
                }
            }
            if (call.callee() instanceof Ast.NameExpr directName
                    && env.lookup(directName.name()) == Env.MISSING) {
                // Immutable checked target within this evaluator's code image.
                // Lexical shadowing wins; imports and other generations retain
                // ordinary resolution and never share stale declarations.
                Ast.FunctionDecl direct = plan != null
                        && plan.kind() == AotDispatchPlannerV1.CallKind.FREE_FUNCTION
                        && plan.strategy() == AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL
                        && plan.name().equals(directName.name())
                        && plan.arity() == call.arguments().size()
                        ? plan.function()
                        : findFunction(directName.name(), call.arguments().size());
                if (direct != null) {
                    requireExplicitClassCallableImport(env, directName.name());
                    List<Object> args = evaluateArguments(call.arguments(), env);
                    return functionInvocation(direct, args);
                }
            }

            if (call.callee() instanceof Ast.NameExpr builtin
                    && builtin.name().equals("to_string")
                    && env.lookup("to_string") == Env.MISSING) {
                List<Object> args = evaluateArguments(call.arguments(), env);
                return invokableInvocation(
                        values -> {
                            requireOne(values, "to_string");
                            return guestPrimitiveToString(values.getFirst());
                        }, args);
            }

            if (call.callee() instanceof Ast.MemberExpr methodCall) {
                Object receiver = eval(methodCall.receiver(), env);
                if (receiver instanceof OresKeyedMap<?, ?> map
                        && Set.of("put", "set", "delete").contains(methodCall.member())) {
                    // Resolve exact live lexical owner before evaluating any
                    // potentially side-effecting key/value expressions.
                    env.requireLiveMapOwner(methodCall.receiver(), map);
                }
                List<Object> args = evaluateArguments(call.arguments(), env);

                if (receiver instanceof BoundedQueueFactory factory) {
                    return invokableInvocation(values -> factory.create(call, methodCall.member(), values), args);
                }

                if (receiver instanceof OptionValue option
                        && methodCall.member().equals("unwrap_all")) {
                    int depth = checkedOptionDepth(call);
                    return invokableInvocation(
                            values -> {
                                requireZero(values, "Option.unwrap_all");
                                return unwrapOptionAtDepth(option, depth);
                            }, args);
                }

                if (receiver instanceof OresObject object) {
                    if (object.klass.actorKind() != Ast.ActorKind.NONE
                            && methodCall.member().equals("end")) {
                        if (!args.isEmpty()) {
                            throw new IllegalArgumentException(
                                    "self.end expects no arguments; use self.endWithCleanup(...) for final cleanup");
                        }
                        return object.owner.invokableInvocation(
                                ignored -> {
                                    object.owner.context.actors()
                                            .endCurrentActor();
                                    return null;
                                },
                                List.of());
                    }
                    if (object.klass.actorKind() != Ast.ActorKind.NONE
                            && methodCall.member().equals("endWithCleanup")) {
                        Runnable cleanup =
                                object.owner.actorEndCleanup(args);
                        return object.owner.invokableInvocation(
                                ignored -> {
                                    object.owner.context.actors()
                                            .endCurrentActorWithCleanup(cleanup);
                                    return null;
                                },
                                List.of());
                    }
                    if (object.klass.actorKind() != Ast.ActorKind.NONE
                            && methodCall.member().equals("send")) {
                        if (args.size() != 1) {
                            throw new IllegalArgumentException(
                                    "self.send expects exactly one outbound value");
                        }
                        return object.owner.invokableInvocation(
                                ignored -> {
                                    object.owner.context.actors()
                                            .emitCurrentActorOutput(args.getFirst());
                                    return null;
                                },
                                List.of());
                    }

                    // Only the exact checked class and code owner may avoid
                    // one virtual-slot lookup. A subclass or hot-loaded
                    // generation retains the existing vtable dispatch path.
                    Ast.MethodDecl method = plan != null
                            && plan.kind() == AotDispatchPlannerV1.CallKind.INSTANCE_METHOD
                            && plan.strategy() == AotDispatchPlannerV1.Strategy.METHOD_SLOT
                            && plan.receiverClass() == object.klass
                            && object.owner == this
                            && plan.name().equals(methodCall.member())
                            && plan.arity() == args.size()
                            ? plan.method()
                            : object.owner.findMethod(
                                    object.klass,
                                    CallableSelector.instance(methodCall.member(), args.size()));
                    if (method != null) {
                        object.owner.requireClassMemberVisible(
                                method.visibility(),
                                object.owner.declaringClass(method),
                                env.accessClass(),
                                "method",
                                method.name());
                        return object.owner.methodInvocation(object, method, args);
                    }

                    OwnedField ownedField = object.owner.findField(
                            object.klass, methodCall.member(), classVisitSet());
                    if (ownedField != null) {
                        object.owner.requireClassMemberVisible(
                                ownedField.field().visibility(),
                                ownedField.owner(),
                                env.accessClass(),
                                "field",
                                ownedField.field().name());
                    }
                    Object fieldValue = object.fields.get(methodCall.member());
                    if (fieldValue == UNINITIALIZED_FIELD) {
                        throw new IllegalArgumentException(
                                "field '" + object.klass.name() + "." + methodCall.member()
                                        + "' is read before constructor initialization");
                    }
                    if (fieldValue instanceof Invokable invokable) {
                        return object.owner.invokableInvocation(invokable, args);
                    }
                    if (object.fields.containsKey(methodCall.member())) {
                        throw new IllegalArgumentException(
                                "field " + object.klass.name() + "." + methodCall.member()
                                        + " is not callable");
                    }
                    throw new IllegalArgumentException(
                            "no method or callable field " + object.klass.name() + "."
                                    + methodCall.member() + " with arity " + args.size());
                }

                if (receiver instanceof ClassFacade klass) {
                    Ast.MethodDecl fn = plan != null
                            && plan.kind() == AotDispatchPlannerV1.CallKind.STATIC_METHOD
                            && plan.strategy() == AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL
                            && plan.receiverClass() == klass.klass()
                            && klass.owner() == this
                            && plan.name().equals(methodCall.member())
                            && plan.arity() == args.size()
                            ? plan.method()
                            : klass.owner().findStaticFunction(
                                    klass.klass(), CallableSelector.staticFunction(methodCall.member(), args.size()));
                    if (fn == null) {
                        throw new IllegalArgumentException(
                                "no static function " + klass.klass().name() + "." + methodCall.member()
                                        + " with arity " + args.size());
                    }
                    klass.owner().requireClassMemberVisible(
                            fn.visibility(),
                            klass.owner().declaringClass(fn),
                            env.accessClass(),
                            "static function",
                            fn.name());
                    return klass.owner().staticFunctionInvocation(fn, args);
                }

                if (receiver instanceof ModuleFacade module) {
                    return module.owner().prepareModuleInvocation(
                            module.module(), methodCall.member(), args);
                }

                if (receiver instanceof OresMutex.Guard<?> guard
                        && !methodCall.member().equals("release")
                        && !methodCall.member().equals("is_released")
                        && guard.value() instanceof OresObject object) {
                    Ast.MethodDecl method = object.owner.findMethod(
                            object.klass, CallableSelector.instance(methodCall.member(), args.size()));
                    if (method != null) {
                        object.owner.requireClassMemberVisible(
                                method.visibility(),
                                object.owner.declaringClass(method),
                                env.accessClass(),
                                "method",
                                method.name());
                        return object.owner.methodInvocation(object, method, args);
                    }
                }

                if (receiver instanceof ImportedNamespace namespace) {
                    return namespace.owner().prepareImportedInvocation(
                            namespace.kind(), methodCall.member(), args);
                }

                Object callee = member(receiver, methodCall.member(), env);
                if (!(callee instanceof Invokable invokable)) {
                    throw new IllegalArgumentException("value is not callable: " + callee);
                }
                return invokableInvocation(invokable, args);
            }

            if (call.callee() instanceof Ast.NameExpr importedName) {
                ImportedBinding directImport = unshadowedImport(importedName.name());
                if (directImport != null
                        && directImport.declaration().kind() == Ast.ImportKind.FUNCTION) {
                    List<Object> args = evaluateArguments(call.arguments(), env);
                    return importedTarget(directImport.declaration()).prepareImportedInvocation(
                            Ast.ImportKind.FUNCTION,
                            directImport.sourceName(),
                            args);
                }
            }

            Object callee = eval(call.callee(), env);
            List<Object> args = evaluateArguments(call.arguments(), env);
            if (!(callee instanceof Invokable invokable)) {
                throw new IllegalArgumentException("value is not callable: " + callee);
            }
            return invokableInvocation(invokable, args);
        }

        private List<Object> evaluateArguments(List<Ast.Expr> arguments, Env env) {
            ArrayList<Object> values = new ArrayList<>(arguments.size());
            for (Ast.Expr argument : arguments) {
                if (argument instanceof Ast.SpreadExpr spread) {
                    values.addAll(expandArgumentSequence(eval(spread.expression(), env), "argument spread"));
                } else {
                    values.add(eval(argument, env));
                }
            }
            return List.copyOf(values);
        }

        private Object constructNominalEnum(
                NominalEnumRegistry.Case enumCase,
                List<Object> args) {
            int expected = enumCase.payload() == null ? 0 : 1;
            if (args.size() != expected) {
                throw new IllegalArgumentException(
                        "enum constructor " + enumCase.qualifiedName()
                                + " expects " + expected + " argument(s)");
            }
            Object payload = expected == 0
                    ? null
                    : shapeReturnedValue(
                            enumCase.payload(),
                            args.getFirst(),
                            "enum constructor " + enumCase.qualifiedName());
            return new NominalEnumValue(
                    codeUnitId,
                    enumCase.owner(),
                    enumCase.name(),
                    enumCase.tag(),
                    payload);
        }

        /** A sealed guest intrinsic, never host Java's Integer class. */
        private String integerIntrinsicName(Ast.CallExpr call, Env env) {
            if (!(call.callee() instanceof Ast.MemberExpr member)
                    || !(member.receiver() instanceof Ast.NameExpr owner)
                    || !owner.name().equals("Integer")
                    || env.lookup("Integer") != Env.MISSING
                    || namedImports.containsKey("Integer")
                    || namespaceImports.containsKey("Integer")
                    || modules.containsKey("Integer")
                    || findClass("Integer") != null
                    || hostClasses.containsKey("Integer")
                    || hostFunctions.containsKey("Integer")) return null;
            return switch (member.member()) {
                case "rem", "mod", "pow", "bitXor", "toFloatExact", "abs", "neg" -> member.member();
                default -> null;
            };
        }

        /** Sealed Math unary namespace; any lexical/imported/user Math shadows it. */
        private String mathIntrinsicName(Ast.CallExpr call, Env env) {
            if (!(call.callee() instanceof Ast.MemberExpr member)
                    || !(member.receiver() instanceof Ast.NameExpr owner)
                    || !owner.name().equals("Math")
                    || env.lookup("Math") != Env.MISSING
                    || namedImports.containsKey("Math")
                    || namespaceImports.containsKey("Math")
                    || modules.containsKey("Math")
                    || findClass("Math") != null
                    || hostClasses.containsKey("Math")
                    || hostFunctions.containsKey("Math")) return null;
            return switch (member.member()) {
                case "abs", "neg" -> member.member();
                default -> null;
            };
        }

        private Object applyMathIntrinsic(String operation, List<Object> values) {
            if (values.size() != 1) {
                throw new IllegalArgumentException(
                        "Math." + operation + " expects exactly one numeric argument");
            }
            Object value = values.getFirst();
            if (value instanceof Double number) {
                return operation.equals("abs") ? Math.abs(number) : -number;
            }
            if (value instanceof Float number) {
                return operation.equals("abs") ? Math.abs(number) : -number;
            }
            long integer = integralLong(value);
            return switch (operation) {
                case "abs" -> dev.oreslang.runtime.StrictIntegerArithmetic.abs(integer);
                case "neg" -> dev.oreslang.runtime.StrictIntegerArithmetic.neg(integer);
                default -> throw new IllegalArgumentException(
                        "unknown Math intrinsic: " + operation);
            };
        }

        private Object applyIntegerIntrinsic(
                String owner, String operation, List<Object> values) {
            if (operation.equals("toFloatExact")
                    || operation.equals("abs")
                    || operation.equals("neg")) {
                if (values.size() != 1) {
                    throw new IllegalArgumentException(
                            owner + "." + operation + " expects exactly one int argument");
                }
                long value = integralLong(values.getFirst());
                return switch (operation) {
                    case "toFloatExact" ->
                            dev.oreslang.runtime.StrictIntegerArithmetic.toFloatExact(value);
                    case "abs" -> dev.oreslang.runtime.StrictIntegerArithmetic.abs(value);
                    case "neg" -> dev.oreslang.runtime.StrictIntegerArithmetic.neg(value);
                    default -> throw new IllegalStateException("unreachable numeric intrinsic");
                };
            }
            if (values.size() != 2) {
                throw new IllegalArgumentException(
                        owner + "." + operation + " expects exactly two int arguments");
            }
            long left = integralLong(values.get(0));
            long right = integralLong(values.get(1));
            // As with '/', a zero divisor is a guest failure in every arithmetic
            // profile; it must never escape as a host ArithmeticException.
            if (right == 0 && (operation.equals("rem") || operation.equals("mod"))) {
                throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                        dev.oreslang.runtime.GuestErrorValue.divisionByZero());
            }
            return switch (operation) {
                case "rem" -> dev.oreslang.runtime.StrictIntegerArithmetic.rem(left, right);
                case "mod" -> dev.oreslang.runtime.StrictIntegerArithmetic.mod(left, right);
                case "pow" -> {
                    try {
                        yield dev.oreslang.runtime.StrictIntegerArithmetic.pow(left, right);
                    } catch (ArithmeticException overflow) {
                        if (checkedI64Arithmetic) {
                            throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                    dev.oreslang.runtime.GuestErrorValue.arithmeticOverflow());
                        }
                        throw overflow;
                    }
                }
                case "bitXor" -> dev.oreslang.runtime.StrictIntegerArithmetic.bitXor(left, right);
                default -> throw new IllegalArgumentException(
                        "unknown " + owner + " intrinsic: " + operation);
            };
        }

        private boolean isBooleanIntrinsicCall(Ast.CallExpr call, Env env) {
            return !dev.oreslang.types.DirectNamedCallV1.hasNamed(call) && booleanIntrinsicName(call, env) != null;
        }

        private CheckedDispatchPlansV1.Plan requireDirectNamedTarget(Ast.CallExpr call, Env env) {
            var plan = checkedDispatchPlans.get(call);
            if (plan == null || plan.argumentBinding() == null
                    || !(call.callee() instanceof Ast.NameExpr name)
                    || env.lookup(name.name()) != Env.MISSING
                    || findFunction(name.name(), call.arguments().size()) != plan.function()) {
                throw new IllegalStateException("named call missing verified direct target and static binding");
            }
            requireExplicitClassCallableImport(env, name.name());
            return plan;
        }

        private String booleanIntrinsicName(Ast.CallExpr call, Env env) {
            if (call.callee() instanceof Ast.NameExpr name
                    && isBooleanIntrinsicName(name.name())
                    && env.lookup(name.name()) == Env.MISSING
                    && !hasFunctionFamily(name.name())) {
                return name.name();
            }
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr namespace
                    && namespace.name().equals("BooleanOps")
                    && isBooleanIntrinsicName(member.member())
                    && env.lookup("BooleanOps") == Env.MISSING
                    && !modules.containsKey("BooleanOps")) {
                return member.member();
            }
            return null;
        }

        private static boolean isSynchronousIntrinsicName(String name) {
            return isBooleanIntrinsicName(name) || switch (name) {
                case "Some", "None", "Ok", "Err", "print", "to_string" -> true;
                default -> false;
            };
        }

        private static boolean isBooleanIntrinsicName(String name) {
            return name.equals("And") || name.equals("Or") || name.equals("Xor");
        }

        private boolean evalBooleanIntrinsic(Ast.CallExpr call, Env env) {
            String name = booleanIntrinsicName(call, env);
            if (name == null) throw new IllegalStateException("not a boolean intrinsic call");
            if (call.typeArgumentsPresent()) {
                throw new IllegalArgumentException(name + " does not accept call-site type arguments");
            }
            List<Ast.Expr> arguments = call.arguments();

            if (arguments.size() == 1) {
                return foldBooleanAggregate(name, eval(arguments.getFirst(), env));
            }

            if (arguments.size() < 2) {
                throw new IllegalArgumentException(
                        name + " expects either one List<bool> argument or at least two bool arguments");
            }
            return evalBooleanExpressions(name, arguments, env);
        }

        private boolean evalBooleanExpressions(String name, List<Ast.Expr> expressions, Env env) {
            return switch (name) {
                case "And" -> {
                    for (Ast.Expr expression : expressions) {
                        if (!booleanIntrinsicValue(name, eval(expression, env))) yield false;
                    }
                    yield true;
                }
                case "Or" -> {
                    for (Ast.Expr expression : expressions) {
                        if (booleanIntrinsicValue(name, eval(expression, env))) yield true;
                    }
                    yield false;
                }
                case "Xor" -> {
                    boolean parity = false;
                    for (Ast.Expr expression : expressions) {
                        parity ^= booleanIntrinsicValue(name, eval(expression, env));
                    }
                    yield parity;
                }
                default -> throw new IllegalStateException("unknown boolean intrinsic " + name);
            };
        }

        private boolean foldBooleanValues(String name, Iterable<?> values) {
            return switch (name) {
                case "And" -> {
                    for (Object value : values) {
                        if (!booleanIntrinsicValue(name, value)) yield false;
                    }
                    yield true;
                }
                case "Or" -> {
                    for (Object value : values) {
                        if (booleanIntrinsicValue(name, value)) yield true;
                    }
                    yield false;
                }
                case "Xor" -> {
                    boolean parity = false;
                    for (Object value : values) parity ^= booleanIntrinsicValue(name, value);
                    yield parity;
                }
                default -> throw new IllegalStateException("unknown boolean intrinsic " + name);
            };
        }

        private boolean foldBooleanAggregate(String name, Object aggregate) {
            if (aggregate instanceof List<?> list) return foldBooleanValues(name, list);
            if (aggregate instanceof Object[] array) {
                return foldBooleanValues(name, java.util.Arrays.asList(array));
            }
            throw new IllegalArgumentException(name + " arity 1 selects the List<bool> overload");
        }

        private void evalSuspendableBooleanOperands(SourceTask task, String name, List<Ast.Expr> operands,
                int index, boolean parity, Env env, SourceValueCont continuation) {
            if (index == operands.size()) {
                continuation.accept(task, name.equals("And") ? Boolean.TRUE
                        : name.equals("Or") ? Boolean.FALSE : (Object) parity, null);
                return;
            }
            evalSuspendableExpr(task, operands.get(index), env, (t, value, failure) -> {
                if (failure != null) { continuation.accept(t, null, failure); return; }
                boolean operand;
                try {
                    operand = booleanIntrinsicValue(name, value);
                } catch (RuntimeException invalid) {
                    continuation.accept(t, null, invalid);
                    return;
                }
                if (name.equals("And") && !operand) { continuation.accept(t, Boolean.FALSE, null); return; }
                if (name.equals("Or") && operand) { continuation.accept(t, Boolean.TRUE, null); return; }
                evalSuspendableBooleanOperands(t, name, operands, index + 1, parity ^ operand, env, continuation);
            });
        }

        private boolean booleanIntrinsicValue(String name, Object value) {
            if (value instanceof Boolean bool) return bool;
            throw new IllegalArgumentException(name + " operands must be bool");
        }

        private OresFuture<java.util.List<Object>> submitWorkflowGuestIntrinsic(
                Object payload, Env env) {
            // A storage effect may become in-doubt even if its future is
            // cancelled: no implicit retry, and no held guest mutex guard.
            if (env.hasLiveMutexGuards()) {
                throw new IllegalStateException(
                        "rt workflow_request cannot run while holding a live MutexGuard");
            }
            return context.submitWorkflowGuest(payload);
        }

        /**
         * A host or linked AST may bypass ordinary static typechecking.
         * Refuse to duplicate/publish atomic identity inside any of the
         * supported guest container representations until explicit sharing
         * authority and its lifetime have been lowered.
         */
        private static boolean containsAtomicCell(Object value, Set<Object> seen, int[] budget) {
            if (value instanceof AtomicI64Cell) return true;
            if (value == null || value instanceof String || value instanceof Number
                    || value instanceof Boolean || value instanceof Character
                    || value instanceof Enum<?>) return false;
            if (--budget[0] < 0) return true; // bounded fail-closed traversal
            if (!seen.add(value)) return false;
            if (value instanceof OptionValue option) {
                return option.present() && containsAtomicCell(option.value(), seen, budget);
            }
            if (value instanceof ResultValue result) {
                return containsAtomicCell(result.value(), seen, budget);
            }
            if (value instanceof ActorRuntime.Shared<?> shared) {
                return containsAtomicCell(shared.value(), seen, budget);
            }
            if (value instanceof OresKeyedMap<?, ?> keyed) {
                return containsAtomicCell(keyed.shallowSnapshot(), seen, budget);
            }
            if (value instanceof OresObject object) {
                for (Object field : object.fields.values())
                    if (containsAtomicCell(field, seen, budget)) return true;
                return false;
            }
            if (value instanceof List<?> list) {
                for (Object element : list)
                    if (containsAtomicCell(element, seen, budget)) return true;
                return false;
            }
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (containsAtomicCell(entry.getKey(), seen, budget)
                            || containsAtomicCell(entry.getValue(), seen, budget)) return true;
                }
                return false;
            }
            if (value instanceof Object[] array) {
                for (Object element : array)
                    if (containsAtomicCell(element, seen, budget)) return true;
                return false;
            }
            return false;
        }

        /** Mirrors independent type/ownership copy admission at the runtime boundary. */
        private boolean withCopyEligibleClass(Ast.ClassDecl klass) {
            if (klass == null || klass.actorKind() != Ast.ActorKind.NONE
                    || klass.constructor() != null || klass.isAbstract()
                    || !klass.parents().isEmpty() || !klass.genericParameters().isEmpty()
                    || klass.fields().isEmpty()) return false;
            for (Ast.FieldDecl field : klass.fields()) {
                Ast.TypeRef slot = field.type();
                if (field.bindingKind() == Ast.BindingKind.LET
                        || field.mutableReferent() || slot == null
                        || slot.isBorrow() || slot.inferArguments()
                        || !slot.arguments().isEmpty()
                        || !Set.of("int", "bool", "float", "string", "String").contains(slot.name())
                        || findClass(slot.name()) != null
                        || program.modules().stream().flatMap(module -> module.declarations().stream())
                                .anyMatch(declaration -> declaration instanceof Ast.TypeAliasDecl alias
                                        && alias.name().equals(slot.name()))) return false;
            }
            return true;
        }

        /**
         * A type-declared scalar is Copy only when its *runtime payload* is
         * actually immutable. Untrusted linked/interop values must not use
         * a declared primitive slot to clone a mutable resource handle.
         */
        private static boolean certifiedWithScalarValue(Ast.TypeRef type, Object value) {
            if (value == null || value == UNINITIALIZED_FIELD || type == null) return false;
            return switch (type.name()) {
                case "int" -> value instanceof Long
                        || value instanceof Integer
                        || value instanceof java.math.BigInteger;
                case "bool" -> value instanceof Boolean;
                case "float" -> value instanceof Double || value instanceof Float;
                case "string", "String" -> value instanceof String;
                default -> false;
            };
        }

        /** Never copy foreign-arena, uninitialized or ill-typed class slots. */
        private LinkedHashMap<String, Object> checkedCopyClassFields(OresObject object) {
            if (!withCopyEligibleClass(object.klass)) {
                throw new IllegalStateException("unverified class copy contract");
            }
            if (object.owner != this) {
                throw new IllegalStateException(
                        "rt copy cannot duplicate objects from a foreign actor/isolate arena");
            }
            if (object.fields.size() != object.klass.fields().size()) {
                throw new IllegalStateException("copy class runtime field layout mismatch");
            }
            LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
            for (Ast.FieldDecl field : object.klass.fields()) {
                if (!object.fields.containsKey(field.name())) {
                    throw new IllegalStateException("copy class missing field '" + field.name() + "'");
                }
                Object value = object.fields.get(field.name());
                if (!certifiedWithScalarValue(field.type(), value)) {
                    throw new IllegalStateException(
                            "copy class field '" + field.name()
                                    + "' is not a verified immutable runtime scalar");
                }
                fields.put(field.name(), value);
            }
            return fields;
        }

        private Object applyScopedMapOwnership(
                Ast.RuntimeCallExpr runtime, Object value, Env env) {
            if (value instanceof OresKeyedMap<?, ?> map) {
                if (runtime.operation().equals("copy") || runtime.operation().equals("share")) {
                    throw new IllegalStateException(
                            "affine Map<K,V> cannot be copied or shared");
                }
                if (runtime.operation().equals("take")
                        && runtime.arguments().size() == 1
                        && runtime.arguments().getFirst() instanceof Ast.NameExpr name) {
                    // Poison only the exact source slot. Neither a second
                    // guest alias nor a stale moved binding may retake it.
                    env.moveOwnedMap(name.name(), map);
                }
            }
            return applyRuntimeOwnership(runtime.operation(), value);
        }

        private Object applyRuntimeOwnership(String operation, Object value) {
            return switch (operation) {
                case "$caught_rethrow" -> {
                    if (value instanceof dev.oreslang.runtime.GuestErrorValue error)
                        throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(error);
                    // Do not reconstruct a raw host failure as an ordinary guest Error.
                    if (value instanceof RuntimeException failure) throw failure;
                    throw new IllegalStateException("strict rethrow requires an original typed Error");
                }
                case "throw" -> throw new GuestThrow(value);
                case "raise" -> throw new GuestRaise(value);
                case "panic" -> throw new OresPanic(guestErrorMessage(value));
                case "fail" -> {
                    if (!(value instanceof String message)) {
                        throw new IllegalArgumentException("rt fail message must be a String");
                    }
                    throw new IllegalStateException(message);
                }
                // Borrow/take alter compiler ownership state, not the JVM handle.
                case "borrow", "take" -> value;
                case "copy!!" -> {
                    if (!(value instanceof Long || value instanceof Boolean)) {
                        throw new IllegalStateException(
                                "E_COPY_GRAPH_UNPROVEN: copy!! requires an int or bool value");
                    }
                    yield value;
                }
                case "$binding_transfer" -> {
                    if (!(value instanceof Long || value instanceof Boolean || value instanceof String)) {
                        throw new IllegalStateException(
                                "E_COPY_GRAPH_UNPROVEN: binding transfer requires an intrinsic int, bool or String value");
                    }
                    yield value;
                }
                case "share", "copy" -> {
                    if (value instanceof OresFuture<?> future
                            && (future.isSourceTaskPrincipal() || future.isSourceTaskReceipt()))
                        throw new SecurityException("E_TASK_RESULT_CONSUMED: task capabilities cannot be duplicated");
                    if (containsAtomicCell(value,
                            java.util.Collections.newSetFromMap(new IdentityHashMap<>()),
                            new int[] {4_096})) {
                        throw new SecurityException(
                                "rt " + operation + " cannot duplicate or publish Atomic<int> "
                                        + "without proven shared-domain ownership");
                    }
                    if (operation.equals("copy") && value instanceof NativeAttoSequence sequence) {
                        yield sequence.copyOfScalars();
                    }
                    if (operation.equals("share")) {
                        if (value instanceof FrozenSharedOwner shared) {
                            if (!shared.payload.inAllocationDomain(context)) {
                                throw new SecurityException("E_SHARE_DOMAIN: foreign frozen owner");
                            }
                            yield shared;
                        }
                        if (value instanceof OresObject object && object.owner.withCopyEligibleClass(object.klass)) {
                            // Validate the immutable scalar payload and its allocation domain.
                            // The same allocation survives conversion, with no writable guest path.
                            if (!object.inAllocationDomain(context)) {
                                throw new SecurityException("E_SHARE_DOMAIN: foreign allocated owner");
                            }
                            object.owner.checkedCopyClassFields(object);
                            yield new FrozenSharedOwner(object);
                        }
                    }
                    if (operation.equals("copy") && value instanceof OresObject object) {
                        if (!withCopyEligibleClass(object.klass)) {
                            throw new IllegalStateException(
                                    "rt copy class requires an immutable scalar-field copy contract");
                        }
                        // Explicit class copy must allocate a NEW owned object.
                        // Returning the JVM handle here would manufacture a
                        // second owner of the same mutable class instance.
                        yield new OresObject(object.owner, object.klass,
                                checkedCopyClassFields(object));
                    }
                    yield value;
                }
                default -> throw new IllegalArgumentException(
                        "unknown runtime ownership operation 'rt " + operation + "'");
            };
        }

        private Object eval(Ast.Expr expr, Env env) {
            if (env.guardBudget != null) env.guardBudget.tick();
            if (expr instanceof Ast.ClosedRecurExpr loop) {
                if (ActorRuntime.currentActorKind() != null || activeGeneratorEmitter.get() != null)
                    throw new IllegalStateException("E_VALUE_LOOP_PROFILE: actor/generator cooperation not lowered");
                return loop.plan().execute();
            }
            if (expr instanceof Ast.NamedArgExpr) {
                throw new IllegalStateException(
                        "NAMED_CALL_BINDING_UNSUPPORTED: named argument reached runtime without a checked call plan");
            }
            if (expr instanceof Ast.WithExpr update) {
                Object source = eval(update.source(), env);
                Map<String, Object> original;
                OresObject originalClass = null;
                if (source instanceof ReadonlyRecordValue record) {
                    original = record;
                } else if (source instanceof OresObject object) {
                    if (!(update.source() instanceof Ast.RuntimeCallExpr ownership)
                            || (!ownership.operation().equals("copy")
                                    && !ownership.operation().equals("take"))
                            || !withCopyEligibleClass(object.klass)) {
                        throw new IllegalStateException(
                                "with class update requires explicit checked rt copy/take");
                    }
                    originalClass = object;
                    original = checkedCopyClassFields(object);
                } else {
                    throw new IllegalStateException(
                            "with requires a checked readonly record or immutable product class");
                }
                // Every RHS sees the original, not earlier replacements.
                // Publish the new object only after all RHSs have succeeded.
                LinkedHashMap<String, Object> replacements = new LinkedHashMap<>();
                for (Ast.WithField change : update.changes()) {
                    if (!original.containsKey(change.name())
                            || replacements.containsKey(change.name())) {
                        throw new IllegalStateException(
                                "unchecked with field '" + change.name() + "'");
                    }
                    replacements.put(change.name(), eval(change.value(), env));
                }
                LinkedHashMap<String, Object> fields = new LinkedHashMap<>(original);
                fields.putAll(replacements);
                return originalClass != null
                        ? new OresObject(originalClass.owner, originalClass.klass, fields)
                        : new ReadonlyRecordValue(fields);
            }
            if (expr instanceof Ast.MatchExpr valueMatch) {
                Object subject = eval(valueMatch.subject(), env);
                for (Ast.MatchValueArm arm : valueMatch.arms()) {
                    LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                    if (!patternMatches(arm.pattern(), subject, bindings)) continue;
                    Env armEnv = new Env(env);
                    bindings.forEach((name, value) ->
                            armEnv.define(name, value, Ast.BindingKind.VAL));
                    if (arm.guard() != null && !truth(eval(arm.guard(), armEnv))) continue;

                    try {
                        // The tail barrier prevents the terminal ARM_RESULT
                        // from being rewritten as a callable tail call.
                        executeBlock(arm.loweringBody(), armEnv, true);
                    } catch (ReturnSignal returned) {
                        return returned.value;
                    } catch (TailCallSignal escapedTailCall) {
                        throw new IllegalStateException(
                                "value match ARM_RESULT escaped as a callable tail call",
                                escapedTailCall);
                    } catch (BreakSignal | ContinueSignal escapedLoopControl) {
                        throw new IllegalStateException(
                                "value match arm cannot break/continue an enclosing loop",
                                escapedLoopControl);
                    }
                    throw new IllegalStateException(
                            "value match arm completed without explicit ARM_RESULT");
                }
                throw new IllegalStateException(
                        "exhaustive value match invariant violated at runtime");
            }
            if (expr instanceof Ast.LiteralExpr literal) {
                if (literal.value() == null) throw new IllegalArgumentException("standalone null values are forbidden");
                if (literal.value() instanceof Ast.Imaginary imaginary) return new Complex(0.0, imaginary.coefficient());
                return literal.value();
            }
            if (expr instanceof Ast.NameExpr name) {
                if (name.name().equals(Parser.PKG_ROOT_NAMESPACE)
                        || name.name().equals(Parser.IMPORTS_NAMESPACE)) {
                    throw new IllegalArgumentException("compiler qualifier cannot be evaluated as a value");
                }
                Object local = env.lookup(name.name());
                if (local != Env.MISSING) return local;
                // An explicit import binding (the checker admits only a
                // same-named std module, e.g. std/process) wins over the
                // builtin namespace of that name.
                if (namedImports.containsKey(name.name()) || namespaceImports.containsKey(name.name())) {
                    Object imported = importedValue(name.name());
                    if (imported != Env.MISSING) return imported;
                }
                if (name.name().equals("stdio")) return new StdioFacade(context);
                if (name.name().equals("std")) return new StdFacade(context);
                if (name.name().equals("fs") || name.name().equals("File")) return new FileSystemFacade(context);
                if (name.name().equals("network") || name.name().equals("net")) return new NetworkFacade(context);
                if (name.name().equals("http")) return new HttpFacade(context);
                if (name.name().equals("env")) return new EnvFacade(context);
                // An explicitly linked lowercase module named 'process' must
                // win over the pre-existing unqualified process intrinsic.
                // Inside std/process.atto the intrinsic is reachable through
                // std.process; do not recursively dispatch to this module.
                if (name.name().equals("process") && modules.containsKey("process")) {
                    requireLexicalNamespaceAccess(env, "process", "module");
                    return new ModuleFacade(this, modules.get("process"));
                }
                if (name.name().equals("process")) return new ProcessFacade(context);
                if (name.name().equals("String") && findClass("String") == null
                        && !modules.containsKey("String")) return StringNamespace.INSTANCE;
                if (name.name().equals("int")) return IntNamespace.INSTANCE;
                if (name.name().equals("actor")) return new ActorFacade(context);
                if (name.name().equals("Mutex")) return new MutexFactory(false, context);
                if (name.name().equals("SharedMutex")) return new MutexFactory(true, context);
                if (name.name().equals("Atomic")) return AtomicFactory.INSTANCE;
                if (name.name().equals("Channel")) return new ChannelFactory();
                if (name.name().equals("BoundedQueue") && findClass("BoundedQueue") == null) return new BoundedQueueFactory();
                if (name.name().equals("Bytes")) return BytesFactory.INSTANCE;
                if (name.name().equals("ByteBuffer")) return ByteBufferFactory.INSTANCE;
                if (name.name().equals("SelectCase")) return new SelectCaseFactory();
                if (name.name().equals("SelectSet")) return new SelectSetFactory(this);
                if (name.name().equals("SelectPlan")) return new SelectPlanFactory(this, false);
                if (name.name().equals("DynamicSelectPlan")) return new SelectPlanFactory(this, true);
                if (name.name().equals("Future")) return FutureFactory.INSTANCE;
                if (name.name().equals("BooleanOps") && !modules.containsKey("BooleanOps")) {
                    return BooleanOpsNamespace.INSTANCE;
                }
                if (name.name().equals("print")) return (Invokable) args -> {
                    context.requireCapability(IsolatePolicy.Capability.STDOUT, "print");
                    requireOne(args, "print"); context.output().print(display(args.getFirst())); context.output().flush(); return null;
                };
                if (name.name().equals("task_cancel_requested")) return (Invokable) args -> {
                    requireZero(args, "task_cancel_requested");
                    return SourceTaskHandles.currentTaskCancelRequested();
                };
                if (name.name().equals("task_context")) return (Invokable) args -> {
                    requireOne(args, "task_context");
                    if (!(args.getFirst() instanceof dev.oreslang.runtime.OresSymbol key)) {
                        throw new IllegalArgumentException("task_context expects a Symbol key");
                    }
                    String found = dev.oreslang.runtime.TaskContext.lookup(key.name());
                    return found == null ? new OptionValue(false, null) : new OptionValue(true, found);
                };
                if (name.name().equals("$task_context_enter")) return (Invokable) args -> {
                    if (args.size() != 2
                            || !(args.get(0) instanceof dev.oreslang.runtime.OresSymbol key)
                            || !(args.get(1) instanceof String value)) {
                        throw new IllegalArgumentException(
                                "task context(#key, value) requires a Symbol key and a String value");
                    }
                    dev.oreslang.runtime.TaskContext.enter(key.name(), value);
                    return null;
                };
                if (name.name().equals("$task_context_exit")) return (Invokable) args -> {
                    requireZero(args, "task context exit");
                    dev.oreslang.runtime.TaskContext.exit();
                    return null;
                };
                if (name.name().equals("Some")) return (Invokable) args -> {
                    requireOne(args, "Some");
                    return new OptionValue(true, args.getFirst());
                };
                if (name.name().equals("None")) return new OptionValue(false, null);
                if (name.name().equals("Ok")) return (Invokable) args -> {
                    // Only the zero-payload Result<void,E> constructor may
                    // omit the argument (the typechecker enforces its target).
                    if (args.isEmpty()) return new ResultValue(true, null);
                    requireOne(args, "Ok");
                    return new ResultValue(true, args.getFirst());
                };
                if (name.name().equals("Err")) return (Invokable) args -> {
                    requireOne(args, "Err");
                    return new ResultValue(false, args.getFirst());
                };
                HostClassFacade hostClass = hostClasses.get(name.name());
                if (hostClass != null) {
                    context.requireCapability(IsolatePolicy.Capability.JAVA_INTEROP,
                            "Java host class " + hostClass.className());
                    return hostClass;
                }
                Invokable hostFunction = hostFunctions.get(name.name());
                if (hostFunction != null) return hostFunction;
                Ast.ModuleDecl module = modules.get(name.name());
                if (module != null) {
                    requireLexicalNamespaceAccess(env, name.name(), "module");
                    return new ModuleFacade(this, module);
                }
                Ast.ClassDecl klass = findClass(name.name());
                if (klass != null) {
                    requireLexicalClassAccess(env, klass);
                    return new ClassFacade(this, klass);
                }
                Object imported = importedValue(name.name());
                if (imported != Env.MISSING) return imported;
                Ast.FunctionDecl fn = findSingleFunction(name.name());
                if (fn != null) {
                    requireExplicitClassCallableImport(env, name.name());
                    if (fn.actorKind() != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException("actor callable " + fn.name()
                                + " is an actor entry point, not a first-class callable value");
                    }
                    if (fn.kind() == Ast.CallableKind.ROUTINE) {
                        throw new IllegalArgumentException("routine " + fn.name()
                                + " is direct-call-only and cannot be used as a first-class callable value");
                    }
                    if (!fn.genericParameters().isEmpty()) {
                        throw new IllegalArgumentException(
                                "generic fnc '" + fn.name()
                                        + "' must be specialized by a direct call; "
                                        + "polymorphic function values are not supported yet");
                    }
                    return namedFunctionValue(fn);
                }
                if (name.name().equals("sleep")) return (Invokable) args -> {
                    requireOne(args, "sleep");
                    long millis = bytesIndex(args.getFirst(), "sleep milliseconds");
                    if (millis < 0 || millis > 86_400_000L) throw new IllegalArgumentException("sleep milliseconds must be 0..86400000");
                    return context.guestTimers().sleepNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis));
                };
                if (name.name().equals("to_string")) return (Invokable) args -> {
                    requireOne(args, "to_string");
                    return guestPrimitiveToString(args.getFirst());
                };
                throw new IllegalArgumentException("unknown name " + name.name());
            }
            if (expr instanceof Ast.AssignExpr assignment) {
                Object value = eval(assignment.value(), env);
                if (assignment.target() instanceof Ast.NameExpr target) {
                    env.assign(target.name(), value);
                    return value;
                }
                if (assignment.target() instanceof Ast.MemberExpr target) {
                    Object receiver = eval(target.receiver(), env);
                    if (receiver instanceof OresMutex.Guard<?> guard) receiver = guard.value();
                    if (receiver instanceof OresObject object) {
                        if (!object.fields.containsKey(target.member())) {
                            throw new IllegalArgumentException("unknown field " + target.member());
                        }
                        OwnedField ownedField = object.owner.findField(
                                object.klass, target.member(), classVisitSet());
                        if (ownedField == null) {
                            throw new IllegalArgumentException("unknown field " + target.member());
                        }
                        Ast.FieldDecl field = ownedField.field();
                        object.owner.requireClassMemberVisible(
                                field.visibility(),
                                ownedField.owner(),
                                env.accessClass(),
                                "field",
                                field.name());
                        Object currentValue = object.fields.get(target.member());
                        boolean constructorInitialization =
                                env.canInitialize(object)
                                        && currentValue == UNINITIALIZED_FIELD;
                        if (field.bindingKind() != Ast.BindingKind.LET
                                && !constructorInitialization) {
                            throw new IllegalArgumentException("field '" + object.klass.name() + "."
                                    + target.member() + "' is immutable");
                        }
                        object.fields.put(target.member(), value);
                        return value;
                    }
                    // Concrete inferred/explicit structs use this mutable owned-map path.
                    // Structural records use ReadonlyRecordValue and never reach it.
                    if (receiver instanceof MutableStructValue record) {
                        if (!record.containsKey(target.member())) {
                            throw new IllegalArgumentException(
                                    "unknown explicit struct field " + target.member());
                        }
                        record.put(target.member(), value);
                        return value;
                    }
                    throw new IllegalArgumentException(
                            "member assignment requires a mutable class or concrete struct");
                }
                if (assignment.target() instanceof Ast.IndexExpr target) {
                    Object receiver = eval(target.receiver(), env);
                    Object index = eval(target.index(), env);
                    return assignIndexValue(
                            receiver, index, value, env, target.receiver());
                }
                throw new IllegalArgumentException("unsupported assignment target");
            }
            if (expr instanceof Ast.ConditionalExpr conditional) {
                return truth(eval(conditional.condition(), env))
                        ? eval(conditional.whenTrue(), env)
                        : eval(conditional.whenFalse(), env);
            }
            if (expr instanceof Ast.TrapExpr trapped) {
                try {
                    activeCatchers.get()[0]++;
                    try {
                        return trapOk(eval(trapped.expression(), env));
                    } finally {
                        activeCatchers.get()[0]--;
                    }
                } catch (RuntimeException failure) {
                    if (!isTrappableFailure(failure)) throw failure;
                    return trapErr(failure);
                }
            }
            if (expr instanceof Ast.UnaryExpr unary) {
                return unaryValue(unary.operator(), eval(unary.operand(), env));
            }
            if (expr instanceof Ast.BinaryExpr binary) {
                if (binary.operator().equals("pipe")) {
                    throw new IllegalStateException(
                            "actor pipe graph is not implemented; no stages were spawned");
                }
                if (binary.operator().equals("&&")) {
                    Object left = eval(binary.left(), env);
                    return truth(left) && truth(eval(binary.right(), env));
                }
                if (binary.operator().equals("||")) {
                    Object left = eval(binary.left(), env);
                    return truth(left) || truth(eval(binary.right(), env));
                }
                Object left = eval(binary.left(), env);
                Object right = eval(binary.right(), env);
                if (binary.operator().equals("|") && left instanceof Boolean lb && right instanceof Boolean rb) {
                    return lb || rb;
                }
                return binary(binary.operator(), left, right);
            }
            if (expr instanceof Ast.TypeTestExpr test) {
                Object value = eval(test.value(), env);
                return oresTypeMatches(value, test.targetType());
            }
            if (expr instanceof Ast.PatternTestExpr test) {
                Object value = eval(test.value(), env);
                return patternMatches(test.pattern(), value, new LinkedHashMap<>());
            }
            if (expr instanceof Ast.CaptureExpr capture) {
                Object value = eval(capture.value(), env);
                env.define(capture.name(), value, Ast.BindingKind.LET);
                return value;
            }
            if (expr instanceof Ast.CastExpr cast) {
                Object value = eval(cast.value(), env);
                if (cast.mode() == Ast.CastMode.STATIC_CALLABLE) return value;
                boolean matches = oresTypeMatches(value, cast.targetType());
                if (cast.mode() == Ast.CastMode.OPTIONAL) {
                    return new OptionValue(matches, matches ? value : null);
                }
                if (!matches) {
                    throw new OresCastError("cannot cast runtime type " + oresRuntimeTypeName(value)
                            + " to " + cast.targetType().name());
                }
                return value;
            }
            if (expr instanceof Ast.SpreadExpr) {
                throw new IllegalArgumentException("spread expressions are only valid inside call argument lists");
            }
            if (expr instanceof Ast.RuntimeCallExpr runtime) {
                if (dev.oreslang.runtime.SealedScalarState.isGuard(runtime.operation())) return evalSealedState(runtime, env);
                if (runtime.operation().equals(Ast.VerifiedI64.CHECK_REFINEMENT)) {
                    return checkedRefinement(runtime, eval(runtime.arguments().getFirst(), env));
                }
                if (runtime.operation().equals("spawn")) {
                    Ast.NewExpr created = spawnTargetExpression(runtime);
                    rejectUnloweredNamedArguments(created.arguments(), "actor startup");
                    List<Object> arguments = new ArrayList<>();
                    for (Ast.Expr argument : created.arguments()) arguments.add(eval(argument, env));
                    return spawnActorEvaluated(created, arguments);
                }
                if (runtime.operation().equals("cooperate")) {
                    if (!runtime.arguments().isEmpty()) {
                        throw new IllegalArgumentException("rt cooperate takes no arguments");
                    }
                    if (activeGeneratorEmitter.get() != null) {
                        // Legacy generator execution is a virtual-thread
                        // compatibility bridge, not a SourceTask continuation.
                        // It must never bypass the language's no-yield guard
                        // rule just because the source evaluator runs directly.
                        if (env.hasLiveMutexGuards()) {
                            throw new IllegalStateException(
                                    "cannot rt cooperate while holding a live MutexGuard");
                        }
                        if (ActorRuntime.currentActorKind()
                                == ActorRuntime.ActorKind.UNTRUSTED) {
                            throw new SecurityException(
                                    "rt cooperate is disabled for untrusted actors until continuation quotas persist across handoffs");
                        }
                        AsyncRuntime.cooperateCurrentCarrier();
                        return null;
                    }
                    throw new IllegalStateException(
                            "rt cooperate reached synchronous evaluation; source suspension lowering was not applied");
                }
                if (runtime.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "rt " + runtime.operation() + " expects exactly one argument");
                }
                Object value = eval(runtime.arguments().getFirst(), env);
                if (runtime.operation().equals("workflow_request")) {
                    return submitWorkflowGuestIntrinsic(value, env);
                }
                if (runtime.operation().equals("recover")) {
                    registerRecoverHandler(value, env);
                    return null;
                }
                if (runtime.operation().equals("typeof")) return typeInfoOf(value);
                if (runtime.operation().equals("propagate")) {
                    if (value instanceof ResultValue result) {
                        if (result.ok()) return result.value();
                        throw new ReturnSignal(result);
                    }
                    if (value instanceof OptionValue option) {
                        if (option.present()) return option.value();
                        throw new ReturnSignal(option);
                    }
                    throw new IllegalStateException("'?' reached a value that is not a Result or Option");
                }
                if (runtime.operation().equals("detach")) {
                    // `do task`: the root program joins detached tasks before shutdown.
                    context.registerDetachedTask(value);
                    return null;
                }
                return applyScopedMapOwnership(runtime, value, env);
            }
            if (expr instanceof Ast.CallExpr call) {
                if (isBooleanIntrinsicCall(call, env)) return evalBooleanIntrinsic(call, env);
                return invoke(prepareInvocation(call, env));
            }
            if (expr instanceof Ast.MemberExpr member) {
                if (isImportsMember(member)) return explicitImportValue(member.member());
                if (isPkgRootMember(member)) return pkgRootFunctionValue(member.member());
                if (member.receiver() instanceof Ast.NameExpr enumOwner
                        && env.lookup(enumOwner.name()) == Env.MISSING) {
                    NominalEnumRegistry.Case enumCase = nominalEnums.caseOrNull(
                            enumOwner.name() + "." + member.member());
                    if (enumCase != null) {
                        return constructNominalEnum(enumCase, List.of());
                    }
                }
                return member(eval(member.receiver(), env), member.member(), env);
            }
            if (expr instanceof Ast.IndexExpr indexed) {
                return indexValue(
                        eval(indexed.receiver(), env),
                        eval(indexed.index(), env),
                        env,
                        indexed.receiver());
            }
            if (expr instanceof Ast.NewExpr created) {
                rejectUnloweredNamedArguments(created.arguments(), "constructor call");
                if (created.type().name().equals("ShardedCounter")
                        || (created.type().name().equals("HttpResponse") && findClass("HttpResponse") == null)) {
                    List<Object> args = created.arguments().stream().map(arg -> eval(arg, env)).toList();
                    return instantiateEvaluated(created, args, env);
                }
                if (created.type().name().equals("Array")
                        || created.type().name().equals("List")
                        || (created.type().name().equals("Vector")
                    && findClass("Vector") == null)) {
                    if (!created.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                created.type().name()
                                        + "<T> constructor takes no positional arguments");
                    }
                    return new NativeAttoSequence(created.type().name());
                }
                if (created.type().name().equals("Vector") && findClass("Vector") == null) {
                    if (!created.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "Vector[T] constructor takes no positional arguments");
                    }
                    return allocateGuestVector(created.type());
                }
                if (created.type().name().equals("DynamicStruct")) {
                    throw new IllegalArgumentException(
                            "DynamicStruct has been removed; use infer struct{...} or an explicit closed struct");
                }
                if (created.type().name().equals("Channel") && findClass("Channel") == null) {
                    // Canonical `new Channel<T>(capacity)` is the same bounded
                    // runtime channel as `Channel.new<T>(capacity)`.
                    List<Object> args = created.arguments().stream().map(arg -> eval(arg, env)).toList();
                    return new ChannelFactory().create(args);
                }
                HostClassFacade hostClass = hostClasses.get(created.type().name());
                if (hostClass != null) {
                    context.requireCapability(IsolatePolicy.Capability.JAVA_INTEROP,
                            "Java host constructor " + hostClass.className());
                    if (!hostClass.constructible()) {
                        throw new IllegalArgumentException(
                                "Java function namespace '" + created.type().name() + "' is not constructible");
                    }
                    List<Object> args = created.arguments().stream().map(arg -> eval(arg, env)).toList();
                    return instantiateHost(hostClass, args);
                }

                Ast.ClassDecl klass = findClass(created.type().name());
                Evaluator owner = this;
                boolean externalConstruction = false;
                if (klass == null) {
                    ClassFacade externalClass = importedConstructibleClass(created.type().name());
                    if (externalClass != null) {
                        owner = externalClass.owner();
                        klass = externalClass.klass();
                        externalConstruction = true;
                    }
                }
                if (klass == null) throw new IllegalArgumentException("unknown class " + created.type().name());
                List<Object> args = created.arguments().stream().map(arg -> eval(arg, env)).toList();
                return owner.instantiate(klass, args, externalConstruction);
            }
            if (expr instanceof Ast.TaskExpr task) {
                if (task.domain() == Ast.ExecutionDomain.GPU) {
                    throw new IllegalStateException(
                            "gpu task has no physical device provider on this backend; no implicit CPU fallback");
                }
                return startSourceBlockTask(task, env);
            }
            if (expr instanceof Ast.AwaitExpr awaited) {
                Object value = eval(awaited.expression(), env);
                if (value instanceof ActorRuntime.ActorRef<?> actorRef) {
                    AsyncRuntime.await(actorRef.ready());
                    return actorRef;
                }
                if (value instanceof OresFuture<?> future) {
                    SourceTaskHandles.claimAwait(future, context);
                    return AsyncRuntime.await(future);
                }
                if (value instanceof OresObject object && guestHasFuture(object)) {
                    return AsyncRuntime.await(guestFuture(object, env));
                }
                if (value instanceof CompletionStage<?> stage) {
                    return AsyncRuntime.await(stage);
                }
                return value;
            }
            if (expr instanceof Ast.ChannelOpExpr channelOp) {
                return evalChannelOperation(channelOp, env);
            }
            if (expr instanceof Ast.SelectExpr valueSelect) {
                return evalSelectValue(valueSelect, env);
            }
            if (expr instanceof Ast.DynamicSelectExpr selected) {
                ChannelRuntime.SelectSet set = asSelectSet(eval(selected.cases(), env));
                ChannelRuntime.SelectPolicy policy = runtimeSelectPolicy(selected.policy());
                if (selected.mode() == Ast.WaitMode.IMMEDIATE) {
                    java.util.Optional<ChannelRuntime.SelectResult> result =
                            set.trySelect(policy);
                    return result.isPresent()
                            ? new OptionValue(true, result.get())
                            : new OptionValue(false, null);
                }

                OresFuture<ChannelRuntime.SelectResult> future =
                        set.selectAsync(policy);
                if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                    return wrapFutureSome(future);
                }
                return new OptionValue(
                        true,
                        awaitBlockingChannelFuture(
                                future,
                                "dynamic select"));
            }
            if (expr instanceof Ast.ListExpr list) {
                NativeAttoSequence result = new NativeAttoSequence("Array");
                for (Ast.Expr item : list.elements()) result.add(eval(item, env));
                return result;
            }
            if (expr instanceof Ast.MapLiteralExpr mapLiteral) {
                if (mapLiteral.mapType() == null) {
                    throw new IllegalArgumentException(
                            "unresolved Map<K,V> literal cannot execute");
                }
                // Delegate descriptor validation and allocation to the exact
                // existing typed-empty Map runtime path; never allocate an
                // untyped host dictionary for the published guest value.
                Object allocated = eval(
                        new Ast.TypedEmptyAggregateExpr(mapLiteral.mapType()), env);
                if (!(allocated instanceof OresKeyedMap<?, ?> rawMap)) {
                    throw new IllegalArgumentException(
                            "Map literal did not produce canonical guest storage");
                }
                // Evaluate key/value expressions in source order exactly once.
                // No partially built map escapes to a guest binding. The
                // stage rejects duplicate logical String/Symbol keys before
                // OresKeyedMap.putAll performs atomic domain/quota validation.
                LinkedHashMap<Object, Object> entries = new LinkedHashMap<>();
                for (Ast.MapLiteralEntry entry : mapLiteral.entries()) {
                    Object key = eval(entry.key(), env);
                    Object value = eval(entry.value(), env);
                    if (entries.containsKey(key)) {
                        throw new IllegalArgumentException(
                                "duplicate logical key in Map literal");
                    }
                    entries.put(key, value);
                }
                @SuppressWarnings("unchecked")
                OresKeyedMap<Object, Object> target =
                        (OresKeyedMap<Object, Object>) rawMap;
                target.putAll(entries);
                return target;
            }
            if (expr instanceof Ast.ContextualEmptyMapExpr) {
                throw new IllegalArgumentException(
                        "unresolved Map.of() cannot execute without typed Map<K,V> admission");
            }
            if (expr instanceof Ast.TypedEmptyAggregateExpr typed) {
                // Defensive runtime check: only canonical, fully concrete
                // aggregate shapes previously admitted by type+ownership
                // checking may reach this branch.
                Ast.TypeRef witness = typed.aggregateType();
                if (witness.isReadonlyRecordType() && witness.recordMembers().isEmpty()) {
                    return new ReadonlyRecordValue(new LinkedHashMap<>());
                }
                if (witness.isTupleType() && witness.arguments().isEmpty()) {
                    return List.of();
                }
                if (witness.name().equals("Map") && !witness.inferArguments()
                        && witness.arguments().size() == 2) {
                    Ast.TypeRef key = witness.arguments().get(0);
                    Ast.TypeRef value = witness.arguments().get(1);
                    if (key.inferArguments() || !key.arguments().isEmpty()
                            || value.inferArguments() || !value.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "unverified Map<K,V> key/value type arguments");
                    }
                    OresKeyedMap.ValueDomain valueDomain = switch (value.name()) {
                        case "int" -> OresKeyedMap.ValueDomain.INT;
                        case "bool", "Bool" -> OresKeyedMap.ValueDomain.BOOL;
                        case "string", "String" -> OresKeyedMap.ValueDomain.STRING;
                        case "Symbol" -> OresKeyedMap.ValueDomain.SYMBOL;
                        case "Bytes" -> OresKeyedMap.ValueDomain.BYTES;
                        default -> throw new IllegalArgumentException(
                                "unverified Map<K,V> value domain " + value);
                    };
                    return switch (key.name()) {
                        case "string", "String" -> OresKeyedMap.stringKeys(valueDomain);
                        case "Symbol" -> OresKeyedMap.symbolKeys(valueDomain);
                        case "Bytes" -> OresKeyedMap.bytesKeys(valueDomain);
                        default -> throw new IllegalArgumentException(
                                "unverified Map<K,V> key domain " + key);
                    };
                }
                throw new IllegalArgumentException(
                        "unverified typed empty aggregate cannot execute: " + witness);
            }
            if (expr instanceof Ast.TupleExpr tuple) return new TupleList(tuple.elements().stream().map(item -> eval(item, env)).toList());
            if (expr instanceof Ast.ObjectExpr object) {
                LinkedHashMap<String, Object> result = new LinkedHashMap<>();
                if (object.explicitStruct()) {
                    for (Ast.StructFieldSpec field : object.declaredFields()) {
                        if (result.putIfAbsent(field.name(), UNINITIALIZED_FIELD) != null) {
                            throw new IllegalArgumentException(
                                    "duplicate explicit struct field " + field.name());
                        }
                    }
                }
                for (Ast.ObjectField field : object.fields()) {
                    Object value = eval(field.value(), env);
                    putClosedAggregateField(object, field, value, result);
                }
                return object.structuralRecord()
                        ? new ReadonlyRecordValue(result)
                        : new MutableStructValue(result);
            }
            if (expr instanceof Ast.LambdaExpr lambda) {
                boolean nonLexical = lambda.nonLexical() || env.descendantsNonLexical();
                // nlex discards captured values and private-member authority,
                // but MUST preserve declaration-origin lexical isolation.
                Env captured = nonLexical ? env.lexicalBoundaryOnly() : env.snapshot();
                return tailCallable(given -> {
                    List<Object> args = lambda.discardsRest() ? List.of() : given;
                    List<Ast.Param> formals = lambda.discardsRest() ? List.of() : lambda.parameters();
                    if (args.size() != formals.size()) throw new IllegalArgumentException("lambda arity mismatch");
                    Env local = new Env(captured, nonLexical);
                    bindCallableArguments(local, formals, args, "lambda");
                    try {
                        if (lambda.expressionBody() != null) {
                            // An expression-bodied lambda's sole expression is
                            // inherently in tail position. Route it through the
                            // same tail-return lowering as an explicit
                            // `return expr;` in a block-bodied lambda.
                            returnFrom(lambda.expressionBody(), local, false);
                            throw new AssertionError("lambda expression return did not transfer control");
                        }
                        executeBlock(lambda.blockBody(), local);
                        return null;
                    } catch (TailCallSignal signal) {
                        return new TailCall(signal.invocation);
                    } catch (ReturnSignal signal) {
                        return signal.value;
                    } catch (BreakSignal | ContinueSignal signal) {
                        throw new IllegalStateException("loop control cannot cross a lambda boundary", signal);
                    }
                });
            }
            throw new IllegalArgumentException("unsupported expression " + expr);
        }

        /**
         * Empty storage for a copy of {@code source}. A returned or detached
         * guest sequence stays a guest sequence of the same kind, so the native
         * .atto methods still apply to it.
         */
        private static ArrayList<Object> emptySequenceLike(List<?> source) {
            return source instanceof NativeAttoSequence sequence
                    ? new NativeAttoSequence(sequence.kind())
                    : new ArrayList<>(source.size());
        }

        /**
         * No Java implementation of map/filter/reduce lives here: invoke the
         * original compiler-owned .atto function AST in the guest evaluator.
         * Member dispatch is just a checked adapter for the receiver argument.
         */
        private static NativeAttoSequence nativeAttoListLiteral(List<Object> items) {
            NativeAttoSequence result = new NativeAttoSequence("Array");
            for (Object item : items) result.add(item);
            return result;
        }

        private Object invokeNativeAttoCollectionMethod(
                String operation, List<?> receiver, List<Object> arguments) {
            int count = operation.equals("reduce") ? 2 : 1;
            if (arguments.size() != count) {
                throw new IllegalArgumentException(
                        "collection." + operation + " expects " + count + " argument(s)");
            }
            Object callback = arguments.get(count - 1);
            if (!(callback instanceof Invokable)) {
                throw new IllegalArgumentException(
                        "collection." + operation + " requires an Atto callback");
            }
            if (receiver instanceof FrozenAttoSequence frozen)
                return invokeNativeAttoCollectionMethod(operation, frozen.kind, receiver, arguments);
            // A declared Vector keeps its capacity bound in OresVector storage;
            // Array, List and an undeclared Vector use the tagged sequence.
            final String kind;
            final Runnable release;
            // Hold a VM metadata read loan for the entire guest callback body.
            // Nested readers coexist; mutation by the callback (including
            // mutating the input through another alias) is denied immediately.
            if (receiver instanceof NativeAttoSequence typed) {
                kind = typed.kind();
                typed.acquireRead();
                release = typed::releaseRead;
            } else if (receiver instanceof OresVector vector) {
                kind = "Vector";
                vector.acquireRead();
                release = vector::releaseRead;
            } else {
                throw new IllegalArgumentException(
                        "collection." + operation
                                + " requires compiler-owned Atto sequence storage");
            }
            boolean pending = false;
            try {
                Object result = invokeNativeAttoCollectionMethod(
                        operation, kind, receiver, arguments);
                // The guest loop may run as its own SourceTask. The input stays
                // read-locked until that body settles, not until it is started.
                if (result instanceof OresFuture<?> body) {
                    pending = true;
                    body.whenCompleteRuntime((value, failure) -> release.run());
                }
                return result;
            } finally {
                // The finally arm also covers throw/panic/callback failures.
                if (!pending) release.run();
            }
        }

        private Object invokeNativeAttoCollectionMethod(
                String operation, String kind, List<?> receiver, List<Object> arguments) {
            String suffix = kind.toLowerCase(java.util.Locale.ROOT);
            if (suffix.equals("vector") && findClass("Vector") != null) {
                throw new IllegalArgumentException(
                        "core Vector combinator is ambiguous with a source-defined Vector class");
            }
            Ast.FunctionDecl nativeFunction =
                    NativeAttoCollectionModule.function(operation + "_" + suffix);
            ArrayList<Object> inputs = new ArrayList<>(1 + arguments.size());
            inputs.add(receiver);
            inputs.addAll(arguments);
            return callFunction(nativeFunction, inputs);
        }

        private static final class NativeAttoCollectionModule {
            private static final Map<String, Ast.FunctionDecl> FUNCTIONS = load();

            private static Map<String, Ast.FunctionDecl> load() {
                final String code;
                try {
                    code = dev.oreslang.stdlib.CoreLibrarySources.oresCoreSource(
                            "ores.core/collections");
                } catch (java.io.IOException failure) {
                    throw new IllegalStateException(
                            "trusted native Atto collection source cannot be loaded", failure);
                }
                Ast.Program parsed = Parser.parse(code);
                // The same parser/type checker must admit the actual native
                // source before its functions become evaluator targets.
                dev.oreslang.types.TypeChecker.check(parsed);
                Map<String, Ast.FunctionDecl> result = new LinkedHashMap<>();
                for (Ast.ModuleDecl module : parsed.modules()) {
                    for (Ast.Decl declaration : module.declarations()) {
                        if (declaration instanceof Ast.FunctionDecl fn
                                && (fn.name().endsWith("_array")
                                    || fn.name().endsWith("_vector")
                                    || fn.name().endsWith("_list"))) {
                            if (result.putIfAbsent(fn.name(), fn) != null) {
                                throw new IllegalStateException(
                                        "duplicate native Atto collection function: " + fn.name());
                            }
                        }
                    }
                }
                if (!result.keySet().containsAll(Set.of(
                        "map_array", "filter_array", "reduce_array",
                        "map_vector", "filter_vector", "reduce_vector",
                        "map_list", "filter_list", "reduce_list"))) {
                    throw new IllegalStateException(
                            "trusted Atto collections module is missing required functions");
                }
                return Map.copyOf(result);
            }

            private static Ast.FunctionDecl function(String name) {
                Ast.FunctionDecl fn = FUNCTIONS.get(name);
                if (fn == null) {
                    throw new IllegalArgumentException(
                            "unknown native Atto collection operation " + name);
                }
                return fn;
            }
        }

        // Checked scalar conversion only. Do not expose Java host toString(),
        // class internals, identity strings, or implicit interpolation coercion.
        private static String guestPrimitiveToString(Object value) {
            if (value instanceof String text) return text;
            if (value instanceof Boolean flag) return flag ? "true" : "false";
            if (value instanceof Long number) return Long.toString(number);
            if (value instanceof Integer number) return Integer.toString(number);
            if (value instanceof Short number) return Short.toString(number);
            if (value instanceof Byte number) return Byte.toString(number);
            throw new IllegalArgumentException(
                    "to_string requires int, bool or String; invoke an explicit class method for objects");
        }

        private OresFuture<Object> serveHttp(
                NativeHttp.Server server, List<Object> args) {
            if (args.size() != 3 || !(args.getFirst() instanceof OresObject target)
                    || !(args.get(1) instanceof String name)
                    || !(args.get(2) instanceof Number lanes) || !isIntegral(lanes))
                throw new IllegalArgumentException("HTTP serve requires a dispatcher, method name and lane count");
            if (ActorRuntime.inActorExecution() || context.isolatePolicy().adversarial()
                    || target.owner.context != context || !server.ownedBy(context.http())
                    || target.klass.actorKind() != Ast.ActorKind.NONE)
                throw new SecurityException("HTTP dispatch requires a trusted dispatcher in the server context");
            int laneCount = Math.toIntExact(lanes.longValue());
            Ast.MethodDecl method = target.owner.findMethod(target.klass, CallableSelector.instance(name, 1));
            if (method == null || !TypeChecker.isHttpDispatchMethod(method))
                throw new IllegalArgumentException(
                        "HTTP dispatcher requires a public non-async method with readonly self and take! HttpExchange returning void");
            OresObject snapshot = (OresObject) new HttpDispatchSnapshot(server).freeze(target, 0);
            return server.serve(laneCount, exchange ->
                    snapshot.owner.startSourceMethodTask(method, snapshot, List.of(exchange)));
        }

        /** One immutable configuration for all supervisor lanes. The checked
         * HTTP capabilities keep their runtime identity, including worker pools. */
        private static final class HttpDispatchSnapshot {
            private static final int MAX_DEPTH = 64;
            private static final int MAX_VALUES = 65_536;
            private final NativeHttp.Server server;
            private final IdentityHashMap<Object, Object> copies = new IdentityHashMap<>();
            private int remaining = MAX_VALUES;

            private HttpDispatchSnapshot(NativeHttp.Server server) {
                this.server = server;
            }

            private Object freeze(Object value, int depth) {
                if (depth > MAX_DEPTH || --remaining < 0)
                    throw new IllegalArgumentException("HTTP dispatcher configuration exceeds snapshot bounds");
                if (value instanceof String || value instanceof Boolean || value instanceof Long
                        || value instanceof Integer || value instanceof Byte || value instanceof Short
                        || value == server || value instanceof NativeHttp.Handler handler && server.ownsHandler(handler))
                    return value;
                if (value instanceof FrozenSharedOwner shared) {
                    OresContext ownerContext = shared.payload.owner.context;
                    // A frozen scalar owner already has stable identity and no
                    // writable guest path. Supervisor dispatch lanes stay in
                    // the same context and allocation domain; retain that
                    // witness rather than clone it as ordinary configuration.
                    if (!server.ownedBy(ownerContext.http())
                            || !shared.payload.inAllocationDomain(ownerContext))
                        throw new SecurityException("E_SHARE_DOMAIN: foreign HTTP dispatcher frozen owner");
                    return shared;
                }
                if (copies.containsKey(value)) {
                    Object copy = copies.get(value);
                    if (copy == null) throw new IllegalArgumentException("cyclic HTTP dispatcher configuration");
                    return copy;
                }
                copies.put(value, null);
                Object copy;
                if (value instanceof OresObject object && object.klass.actorKind() == Ast.ActorKind.NONE
                        && server.ownedBy(object.owner.context.http())) {
                    Map<String, Object> fields = new LinkedHashMap<>();
                    for (var field : object.fields.entrySet()) {
                        fields.put(field.getKey(), freeze(field.getValue(), depth + 1));
                    }
                    copy = new OresObject(object.owner, object.klass,
                            java.util.Collections.unmodifiableMap(fields), true);
                } else if (value instanceof NativeAttoSequence sequence) {
                    sequence.acquireRead();
                    try {
                        if (sequence.size() > remaining)
                            throw new IllegalArgumentException("HTTP dispatcher configuration exceeds snapshot bounds");
                        List<Object> elements = new ArrayList<>(sequence.size());
                        for (Object element : sequence) elements.add(freeze(element, depth + 1));
                        copy = new FrozenAttoSequence(sequence.kind(), elements);
                    } finally {
                        sequence.releaseRead();
                    }
                } else {
                    throw new IllegalArgumentException("HTTP dispatcher configuration contains unsupported state");
                }
                copies.put(value, copy);
                return copy;
            }
        }

        private Object member(Object receiver, String name, Env env) {
            if (receiver instanceof FrozenSharedOwner shared) {
                if (!shared.payload.inAllocationDomain(context)) throw new SecurityException("E_SHARE_DOMAIN: foreign frozen owner");
                for (Ast.FieldDecl field : shared.payload.klass.fields()) {
                    if (field.name().equals(name) && field.visibility() == Ast.Visibility.PUBLIC) {
                        Object value = shared.payload.fields.get(name);
                        if (certifiedWithScalarValue(field.type(), value)) return value;
                    }
                }
                throw new IllegalArgumentException("E_SHARE_UNSUPPORTED: invalid immutable shared field read");
            }
            // Keep ordinary guest fields and methods out of the large host dispatch.
            // OresObject is final and cannot match any of the facade types below.
            if (receiver instanceof OresObject object) {
                if (object.fields.containsKey(name)) {
                    OwnedField ownedField = object.owner.findField(
                            object.klass, name, classVisitSet());
                    if (ownedField != null) {
                        object.owner.requireClassMemberVisible(
                                ownedField.field().visibility(),
                                ownedField.owner(),
                                env == null ? null : env.accessClass(),
                                "field",
                                ownedField.field().name());
                    }
                    Object value = object.fields.get(name);
                    if (value == UNINITIALIZED_FIELD) {
                        throw new IllegalArgumentException(
                                "field '" + object.klass.name() + "." + name
                                        + "' is read before constructor initialization");
                    }
                    return value;
                }
                if (object.owner.hasInstanceMethodNamed(object.klass, name, classVisitSet())) {
                    if (object.klass.actorKind() != Ast.ActorKind.NONE && name.equals("init"))
                        throw new SecurityException("actor init is a runtime-only lifecycle hook");
                    return new BoundMethod(object, name, env == null ? null : env.accessClass());
                }
                throw new IllegalArgumentException("unknown member " + object.klass.name() + "." + name);
            }
            if (receiver instanceof String text && name.equals("length")) {
                return (long) text.codePointCount(0, text.length());
            }
            if (receiver instanceof NominalEnumValue nominal) {
                Ast.FunctionDecl enumMethod = findSingleFunction(nominal.enumName() + "$" + name);
                if (enumMethod != null) return (Invokable) args -> {
                    List<Object> bound = new ArrayList<>(args.size() + 1);
                    bound.add(receiver);
                    bound.addAll(args);
                    return callFunction(enumMethod, bound);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.OresJsonValue json) {
                return (Invokable) args -> {
                    return switch (name) {
                        case "get" -> {
                            requireOne(args, "JsonValue.get");
                            var selected = dev.oreslang.runtime.OresJsonValue.getOwned(
                                    json, requireString(args.getFirst(), "JSON key"));
                            yield new OptionValue(selected.isPresent(), selected.orElse(null));
                        }
                        case "at" -> {
                            requireOne(args, "JsonValue.at");
                            Object index = args.getFirst();
                            if (!(index instanceof Number number) || !isIntegral(number)) {
                                throw new IllegalArgumentException("JSON index must be an integer");
                            }
                            var selected = dev.oreslang.runtime.OresJsonValue.atOwned(json, number.longValue());
                            yield new OptionValue(selected.isPresent(), selected.orElse(null));
                        }
                        case "is_null" -> {
                            requireZero(args, "JsonValue.is_null");
                            yield json instanceof dev.oreslang.runtime.OresJsonValue.NullValue;
                        }
                        case "as_string" -> {
                            requireZero(args, "JsonValue.as_string");
                            yield json instanceof dev.oreslang.runtime.OresJsonValue.StringValue string
                                    ? new OptionValue(true, string.value()) : new OptionValue(false, null);
                        }
                        case "as_bool" -> {
                            requireZero(args, "JsonValue.as_bool");
                            yield json instanceof dev.oreslang.runtime.OresJsonValue.BoolValue bool
                                    ? new OptionValue(true, bool.value()) : new OptionValue(false, null);
                        }
                        case "as_int" -> {
                            requireZero(args, "JsonValue.as_int");
                            if (!(json instanceof dev.oreslang.runtime.OresJsonValue.NumberValue number)) {
                                yield new OptionValue(false, null);
                            }
                            try {
                                yield new OptionValue(true, number.value().longValueExact());
                            } catch (ArithmeticException outsideI64) {
                                yield new OptionValue(false, null);
                            }
                        }
                        default -> throw new IllegalArgumentException("unknown canonical JsonValue operation");
                    };
                };
            }

            if (receiver instanceof ReadonlyShapeLoan loan) {
                return loan.read(name);
            }
            if (name.equals("to_string") && (receiver instanceof String
                    || receiver instanceof Boolean || receiver instanceof Long
                    || receiver instanceof Integer || receiver instanceof Short
                    || receiver instanceof Byte)) {
                return (Invokable) args -> {
                    requireZero(args, "to_string");
                    return guestPrimitiveToString(receiver);
                };
            }

            if (receiver instanceof dev.oreslang.runtime.TelemetrySpanScope scope) {
                return switch (name) {
                    case "attribute", "set_attribute" -> (Invokable) args -> {
                        if (args.size() != 2 || !(args.get(0) instanceof String key)) {
                            throw new IllegalArgumentException(
                                    "span.set_attribute requires (string key, scalar value)");
                        }
                        scope.setAttribute(key, args.get(1));
                        return null;
                    };
                    case "add_event" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.getFirst() instanceof String eventName)) {
                            throw new IllegalArgumentException(
                                    "span.add_event requires (string name)");
                        }
                        scope.addEvent(eventName);
                        return null;
                    };
                    case "trace_id" -> (Invokable) args -> {
                        requireZero(args, "span.trace_id");
                        return scope.traceId();
                    };
                    case "span_id" -> (Invokable) args -> {
                        requireZero(args, "span.span_id");
                        return scope.spanId();
                    };
                    case "recording" -> (Invokable) args -> {
                        requireZero(args, "span.recording");
                        return scope.recording();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown telemetry span member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.OresBytes bytes) {
                return switch (name) {
                    case "size" -> (Invokable) args -> {
                        requireZero(args, "Bytes.size");
                        return bytes.size();
                    };
                    case "byte_at" -> (Invokable) args -> {
                        requireOne(args, "Bytes.byte_at");
                        if (!(args.getFirst() instanceof Number n) || !isIntegral(n)) {
                            throw new IllegalArgumentException("Bytes.byte_at needs an integer offset");
                        }
                        return bytes.byteAt(n.intValue());
                    };
                    case "take" -> (Invokable) args -> {
                        requireZero(args, "Bytes.take");
                        return bytes.take();
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "Bytes.close");
                        bytes.close();
                        return null;
                    };
                    case "slice" -> (Invokable) args -> {
                        requireTwo(args, "Bytes.slice");
                        return bytes.slice(bytesIndex(args.get(0), "Bytes.slice start"),
                                bytesIndex(args.get(1), "Bytes.slice end"));
                    };
                    case "index_of" -> (Invokable) args -> {
                        requireTwo(args, "Bytes.index_of");
                        return (long) bytes.indexOf(bytesIndex(args.get(0), "Bytes.index_of value"),
                                bytesIndex(args.get(1), "Bytes.index_of start"));
                    };
                    case "concat" -> (Invokable) args -> {
                        requireOne(args, "Bytes.concat");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresBytes other)) {
                            throw new IllegalArgumentException("Bytes.concat requires Bytes");
                        }
                        return bytes.concat(other);
                    };
                    case "equals" -> (Invokable) args -> {
                        requireOne(args, "Bytes.equals");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresBytes other)) {
                            throw new IllegalArgumentException("Bytes.equals requires Bytes");
                        }
                        return bytes.equals(other);
                    };
                    case "read_u16_be", "read_i16_be", "read_u32_be", "read_i32_be", "read_i64_be" ->
                            (Invokable) args -> {
                        requireOne(args, "Bytes." + name);
                        int at = bytesIndex(args.getFirst(), "Bytes." + name + " offset");
                        return switch (name) {
                            case "read_u16_be" -> bytes.readU16Be(at);
                            case "read_i16_be" -> bytes.readI16Be(at);
                            case "read_u32_be" -> bytes.readU32Be(at);
                            case "read_i32_be" -> bytes.readI32Be(at);
                            default -> bytes.readI64Be(at);
                        };
                    };
                    case "read_uvarint", "read_zigzag_varint" -> (Invokable) args -> {
                        requireOne(args, "Bytes." + name);
                        int at = bytesIndex(args.getFirst(), "Bytes." + name + " offset");
                        long[] decoded = name.equals("read_uvarint")
                                ? bytes.readUvarint(at) : bytes.readZigzagVarint(at);
                        return List.of(decoded[0], decoded[1]);
                    };
                    case "crc32c", "crc32" -> (Invokable) args -> {
                        requireTwo(args, "Bytes." + name);
                        int start = bytesIndex(args.get(0), "Bytes." + name + " start");
                        int end = bytesIndex(args.get(1), "Bytes." + name + " end");
                        return name.equals("crc32c") ? bytes.crc32c(start, end) : bytes.crc32(start, end);
                    };
                    case "copy" -> (Invokable) args -> {
                        requireZero(args, "Bytes.copy");
                        return dev.oreslang.runtime.OresBytes.copyOf(bytes.toArrayCopy());
                    };
                    case "to_list" -> (Invokable) args -> {
                        requireZero(args, "Bytes.to_list");
                        return bytes.toList();
                    };
                    case "to_utf8" -> (Invokable) args -> {
                        requireZero(args, "Bytes.to_utf8");
                        String decoded = bytes.toUtf8OrNull();
                        return decoded == null ? new OptionValue(false, null) : new OptionValue(true, decoded);
                    };
                    default -> throw new IllegalArgumentException("unknown Bytes member " + name);
                };
            }
            if (receiver instanceof String text) {
                if (name.equals("split_literal")) {
                    return (Invokable) args -> {
                        requireOne(args, "string.split_literal");
                        String delimiter = requireString(args.getFirst(), "string.split_literal delimiter");
                        if (delimiter.isEmpty()) throw new IllegalArgumentException("split_literal delimiter cannot be empty");
                        return new java.util.ArrayList<>(java.util.Arrays.asList(text.split(java.util.regex.Pattern.quote(delimiter), -1)));
                    };
                }
                if (name.equals("utf8_bytes")) {
                    return (Invokable) args -> {
                        requireZero(args, "string.utf8_bytes");
                        final int limit = 131072;
                        if (text.length() > limit) {
                            throw new IllegalArgumentException("UTF-8 snapshot exceeds 131072 byte limit");
                        }
                        byte[] encoded = dev.oreslang.runtime.Utf8StringAbi.encode(text).bytes();
                        if (encoded.length > limit) {
                            throw new IllegalArgumentException("UTF-8 snapshot exceeds 131072 byte limit");
                        }
                        ArrayList<Long> bytes = new ArrayList<>(encoded.length);
                        for (byte value : encoded) bytes.add((long) (value & 0xff));
                        return bytes;
                    };
                }
                if (name.equals("trim")) {
                    return (Invokable) args -> { requireZero(args, "string.trim"); return text.trim(); };
                }
                // Storage-only Unicode scalar snapshot intrinsic. Classification
                // and route/identifier policy belong in native std/text.atto.
                if (name.equals("codepoints")) {
                    return (Invokable) args -> {
                        requireZero(args, "string.codepoints");
                        // A bounded owned snapshot prevents host allocation attacks.
                        // Supplementary scalars occupy one element, not two UTF-16 code units.
                        final int maxCodepoints = 65_536;
                        if (text.length() > maxCodepoints * 2) {
                            throw new IllegalArgumentException("string.codepoints exceeds 65536 scalar limit");
                        }
                        NativeAttoSequence values = new NativeAttoSequence("Array");
                        values.ensureCapacity(Math.min(text.length(), maxCodepoints));
                        for (int offset = 0; offset < text.length();) {
                            if (values.size() == maxCodepoints) {
                                throw new IllegalArgumentException("string.codepoints exceeds 65536 scalar limit");
                            }
                            int scalar = text.codePointAt(offset);
                            if (scalar >= 0xD800 && scalar <= 0xDFFF) {
                                throw new IllegalArgumentException("string.codepoints rejects unpaired surrogate");
                            }
                            values.add((long) scalar);
                            offset += Character.charCount(scalar);
                        }
                        return values;
                    };
                }
                if (name.equals("is_identifier") || name.equals("is_route_segment")) {
                    return (Invokable) args -> {
                        requireZero(args, "string." + name);
                        return name.equals("is_identifier")
                            ? text.matches("[A-Za-z_][A-Za-z0-9_]*")
                            : text.matches("(?:[A-Za-z0-9_-]+|\\[[A-Za-z_][A-Za-z0-9_]*\\])");
                    };
                }
                if (name.equals("starts_with") || name.equals("ends_with") || name.equals("contains_literal")) {
                    return (Invokable) args -> {
                        requireOne(args, "string." + name);
                        String needle = requireString(args.getFirst(), "string." + name + " needle");
                        return switch (name) {
                            case "starts_with" -> text.startsWith(needle);
                            case "ends_with" -> text.endsWith(needle);
                            default -> text.contains(needle);
                        };
                    };
                }
                if (!name.equals("replace_literal")) {
                    throw new IllegalArgumentException("unknown string member " + name);
                }
                return (Invokable) args -> {
                    if (args.size() != 2 || !(args.get(0) instanceof String needle)
                            || !(args.get(1) instanceof String replacement)) {
                        throw new IllegalArgumentException("string.replace_literal expects two strings");
                    }
                    if (needle.isEmpty()) {
                        throw new IllegalArgumentException("string.replace_literal needle must not be empty");
                    }
                    // Storage-level operation only: literal, non-recursive, no regex/host interop.
                    // Context-sensitive escaping policy belongs in Oreslang libraries.
                    return text.replace(needle, replacement);
                };
            }
            return hostAndIoMember(receiver, name, env);
        }

        private Object hostAndIoMember(Object receiver, String name, Env env) {
            if (receiver instanceof HostClassFacade host) {
                context.requireCapability(IsolatePolicy.Capability.JAVA_INTEROP,
                        "Java host class " + host.className());
                return hostMember(host.symbol(), host.className(), name);
            }
            if (receiver instanceof HostObjectFacade host) {
                context.requireCapability(IsolatePolicy.Capability.JAVA_INTEROP,
                        "Java host object member " + name);
                return hostMember(host.value(), "host object", name);
            }
            if (receiver instanceof StdioFacade stdio) {
                return switch (name) {
                    case "print", "print_blocking" -> (Invokable) stdio::print;
                    case "println", "println_blocking" -> (Invokable) stdio::println;
                    case "println_async" -> (Invokable) stdio::printlnAsync;
                    case "log" -> (Invokable) stdio::log;
                    case "flush_async_logs" -> (Invokable) args -> {
                        context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.flush_async_logs");
                        requireZero(args, "stdio.flush_async_logs");
                        return context.asyncStdio().flushAsync();
                    };
                    case "stdout", "out" -> new StdoutFacade(stdio.context());
                    case "stdin", "in" -> new StdinFacade(stdio.context());
                    case "stderr", "err" -> new StderrFacade(stdio.context());
                    default -> throw new IllegalArgumentException("unknown stdio member " + name);
                };
            }
            if (receiver instanceof StdoutFacade stdout) {
                return switch (name) {
                    case "write", "write_blocking" -> (Invokable) stdout::write;
                    case "println", "println_blocking" -> (Invokable) stdout::println;
                    case "println_async" -> (Invokable) stdout::printlnAsync;
                    case "log", "log_blocking" -> (Invokable) stdout::log;
                    case "log_async" -> (Invokable) stdout::logAsync;
                    case "logList" -> (Invokable) stdout::logList;
                    case "logList_async" -> (Invokable) stdout::logListAsync;
                    default -> throw new IllegalArgumentException("unknown stdout member " + name);
                };
            }
            if (receiver instanceof StdinFacade stdin) {
                return switch (name) {
                    case "read_line" -> (Invokable) stdin::readLine;
                    default -> throw new IllegalArgumentException("unknown stdin member " + name);
                };
            }
            if (receiver instanceof FileSystemFacade fs) {
                return switch (name) {
                    case "read_text", "read_text_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.readText(values));
                    };
                    case "open_binary_async" -> (Invokable) args -> {
                        requireOne(args, "fs.open_binary_async");
                        String path = requireString(args.getFirst(), "fs.open_binary_async path");
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs.open_binary_async",
                                () -> dev.oreslang.runtime.NativeIo.openBinaryFile(context, path));
                    };
                    case "read_text_bounded_async" -> (Invokable) args -> {
                        requireTwo(args, "fs.read_text_bounded_async");
                        // Capture immutable validated scalar arguments before
                        // handing the I/O operation to the descriptor worker.
                        String path = requireString(args.get(0), "fs.read_text_bounded_async path");
                        if (!(args.get(1) instanceof Number limit) || !isIntegral(limit)) {
                            throw new IllegalArgumentException(
                                    "fs.read_text_bounded_async requires integer max_bytes");
                        }
                        long maxBytes = limit.longValue();
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs.read_text_bounded_async",
                                () -> dev.oreslang.runtime.NativeIo.readTextBounded(context, path, maxBytes));
                    };
                    case "write_text", "write_text_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs." + name, () -> fs.writeText(values));
                    };
                    case "write_text_atomic", "write_text_atomic_blocking", "write_text_atomic_async" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs." + name, () -> fs.writeTextAtomic(values));
                    };
                    case "write_text_durable_atomic_async" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context,
                                dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs.write_text_durable_atomic_async",
                                () -> fs.writeTextDurableAtomic(values));
                    };
                    case "append_text", "append_text_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs." + name, () -> fs.appendText(values));
                    };
                    case "list_dir", "list_dir_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.listDir(values));
                    };
                    case "is_dir", "is_dir_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.isDir(values));
                    };
                    case "is_symlink", "is_symlink_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.isSymlink(values));
                    };
                    case "exists", "exists_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.exists(values));
                    };
                    case "file_size", "file_size_blocking", "file_size_async" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                "fs." + name, () -> fs.fileSize(values));
                    };
                    case "remove", "remove_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs." + name, () -> fs.remove(values));
                    };
                    case "mkdir_all", "mkdir_all_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.WRITE,
                                "fs." + name, () -> fs.mkdirAll(values));
                    };
                    default -> throw new IllegalArgumentException("unknown filesystem member " + name);
                };
            }
            if (receiver instanceof NetworkFacade network) {
                return switch (name) {
                    case "bind_udp" -> (Invokable) args -> {
                        requireTwo(args, "network.bind_udp");
                        String host = requireString(args.get(0), "UDP numeric host");
                        if (!(args.get(1) instanceof Number port) || !isIntegral(port)
                                || port.longValue() < 0 || port.longValue() > 65535) {
                            throw new IllegalArgumentException("UDP bind port must be integer 0..65535");
                        }
                        return dev.oreslang.runtime.AsyncNioUdp.bindAsync(
                                context, host, port.intValue());
                    };
                    case "listen_async" -> (Invokable) args -> {
                        requireTwo(args, "network.listen_async");
                        String host = requireString(args.get(0), "network.listen_async host");
                        if (!(args.get(1) instanceof Number port) || !isIntegral(port)) {
                            throw new IllegalArgumentException("listener port must be integer");
                        }
                        return dev.oreslang.runtime.AsyncNioTcp.listenAsync(
                                context, host, port.intValue());
                    };
                    case "connect", "connect_blocking" -> (Invokable) args -> {
                        requireTwo(args, "network." + name);
                        String host = requireString(args.get(0), "host");
                        if (!(args.get(1) instanceof Number port)) throw new IllegalArgumentException("port must be an integer");
                        List<Object> values = List.of(host, port.intValue());
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.NET,
                                "network." + name, () -> network.connect(values));
                    };
                    default -> {
                        network.context().requireCapability(dev.oreslang.runtime.IsolatePolicy.Capability.NETWORK, "network." + name);
                        throw new IllegalArgumentException("unknown network member " + name);
                    }
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioUdp.Socket udp) {
                return switch (name) {
                    case "local_port" -> (Invokable) args -> {
                        requireZero(args, "udp.local_port");
                        return udp.localPort();
                    };
                    case "send_to" -> (Invokable) args -> {
                        requireTwo(args, "udp.send_to");
                        if (!(args.get(0) instanceof Number port) || !isIntegral(port)
                                || port.longValue() < 1 || port.longValue() > 65535) {
                            throw new IllegalArgumentException("UDP destination port must be integer 1..65535");
                        }
                        if (!(args.get(1) instanceof List<?> octets)) {
                            throw new IllegalArgumentException("UDP payload must be a List<int>");
                        }
                        return udp.sendTo(port.intValue(), octets);
                    };
                    case "recv_from" -> (Invokable) args -> {
                        requireOne(args, "udp.recv_from");
                        if (!(args.getFirst() instanceof Number n) || !isIntegral(n)
                                || n.longValue() < 1 || n.longValue() > 65507) {
                            throw new IllegalArgumentException("UDP receive capacity must be 1..65507");
                        }
                        return udp.receiveFrom(n.intValue());
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "udp.close");
                        return udp.closeAsync();
                    };
                    default -> throw new IllegalArgumentException("unknown UDP socket member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioUdp.Packet packet) {
                return switch (name) {
                    case "bytes" -> (Invokable) args -> {
                        requireZero(args, "udp.packet.bytes");
                        return packet.bytes();
                    };
                    case "source_port" -> (Invokable) args -> {
                        requireZero(args, "udp.packet.source_port");
                        return packet.sourcePort();
                    };
                    default -> throw new IllegalArgumentException("unknown UDP packet member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioTcp.Listener listener) {
                return switch (name) {
                    case "accept_async" -> (Invokable) args -> {
                        requireZero(args, "listener.accept_async");
                        return listener.acceptAsync();
                    };
                    case "local_port_async" -> (Invokable) args -> {
                        requireZero(args, "listener.local_port_async");
                        return dev.oreslang.runtime.OresFuture.completed(listener.port());
                    };
                    case "close_async" -> (Invokable) args -> {
                        requireZero(args, "listener.close_async");
                        return listener.closeAsync();
                    };
                    default -> throw new IllegalArgumentException("unknown async NIO listener member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.NativeBinaryFile file) {
                dev.oreslang.runtime.RuntimePermissions.Permission read =
                        dev.oreslang.runtime.RuntimePermissions.Permission.READ;
                dev.oreslang.runtime.RuntimePermissions.Permission write =
                        dev.oreslang.runtime.RuntimePermissions.Permission.WRITE;
                return switch (name) {
                    case "append_async" -> (Invokable) args -> {
                        requireOne(args, "BinaryFile.append_async");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresBytes data)) {
                            throw new IllegalArgumentException("BinaryFile.append_async needs Bytes");
                        }
                        return context.nativeIo().submit(context, write, "BinaryFile.append_async",
                                () -> file.append(data));
                    };
                    case "sync_async" -> (Invokable) args -> {
                        requireZero(args, "BinaryFile.sync_async");
                        return context.nativeIo().submit(context, write, "BinaryFile.sync_async",
                                () -> { file.sync(); return null; });
                    };
                    case "read_at_async" -> (Invokable) args -> {
                        requireTwo(args, "BinaryFile.read_at_async");
                        long offset = bytesIndex(args.get(0), "BinaryFile.read_at_async offset");
                        int length = bytesIndex(args.get(1), "BinaryFile.read_at_async length");
                        return context.nativeIo().submit(context, read, "BinaryFile.read_at_async",
                                () -> file.readAt(offset, length));
                    };
                    case "size_async" -> (Invokable) args -> {
                        requireZero(args, "BinaryFile.size_async");
                        return context.nativeIo().submit(context, read, "BinaryFile.size_async",
                                file::size);
                    };
                    case "truncate_async" -> (Invokable) args -> {
                        requireOne(args, "BinaryFile.truncate_async");
                        long size = bytesIndex(args.getFirst(), "BinaryFile.truncate_async size");
                        return context.nativeIo().submit(context, write, "BinaryFile.truncate_async",
                                () -> { file.truncate(size); return null; });
                    };
                    case "close_async" -> (Invokable) args -> {
                        requireZero(args, "BinaryFile.close_async");
                        return context.nativeIo().submit(context, write, "BinaryFile.close_async",
                                () -> { file.close(); return null; });
                    };
                    default -> throw new IllegalArgumentException("unknown BinaryFile member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioTcp.ReadHalf reader) {
                return switch (name) {
                    case "read_owned_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "reader.read_owned_bytes_async");
                        return reader.readOwnedBytesAsync(bytesIndex(args.getFirst(), "read limit"));
                    };
                    case "read_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "reader.read_bytes_async");
                        return reader.readBytesAsync(bytesIndex(args.getFirst(), "read limit"));
                    };
                    case "close_async" -> (Invokable) args -> {
                        requireZero(args, "reader.close_async");
                        return reader.closeAsync();
                    };
                    default -> throw new IllegalArgumentException("unknown NioReader member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioTcp.WriteHalf writer) {
                return switch (name) {
                    case "write_owned_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "writer.write_owned_bytes_async");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresBytes bytes)) {
                            throw new IllegalArgumentException("write_owned_bytes_async needs Bytes");
                        }
                        return writer.writeOwnedBytesAsync(bytes);
                    };
                    case "write_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "writer.write_bytes_async");
                        if (!(args.getFirst() instanceof List<?> data)) {
                            throw new IllegalArgumentException("write_bytes_async needs List<int>");
                        }
                        return writer.writeBytesAsync(data);
                    };
                    case "close_async" -> (Invokable) args -> {
                        requireZero(args, "writer.close_async");
                        return writer.closeAsync();
                    };
                    default -> throw new IllegalArgumentException("unknown NioWriter member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.AsyncNioTcp.Connection socket) {
                return switch (name) {
                    case "split" -> (Invokable) args -> {
                        requireZero(args, "socket.split");
                        dev.oreslang.runtime.AsyncNioTcp.Halves halves = socket.split();
                        return List.of(halves.reader(), halves.writer());
                    };
                    case "read_resp2_hex_async" -> (Invokable) args -> {
                        requireZero(args, "socket.read_resp2_hex_async");
                        return socket.readResp2HexAsync();
                    };
                    case "write_resp2_hex_async" -> (Invokable) args -> {
                        requireTwo(args, "socket.write_resp2_hex_async");
                        String status = requireString(args.get(0), "RESP reply kind");
                        String payload = requireString(args.get(1), "RESP reply payload");
                        return socket.writeResp2HexAsync(status, payload);
                    };
                    case "write_resp2_reply_async" -> (Invokable) args -> {
                        requireOne(args, "socket.write_resp2_reply_async");
                        return socket.writeResp2ReplyAsync(
                                requireString(args.getFirst(), "RESP actor reply"));
                    };
                    case "read_owned_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "socket.read_owned_bytes_async");
                        if (!(args.getFirst() instanceof Number n) || !isIntegral(n)) {
                            throw new IllegalArgumentException("read owned byte limit must be integer");
                        }
                        return socket.readOwnedBytesAsync(n.intValue());
                    };
                    case "write_owned_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "socket.write_owned_bytes_async");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresBytes bytes)) {
                            throw new IllegalArgumentException("write_owned_bytes_async needs Bytes");
                        }
                        return socket.writeOwnedBytesAsync(bytes);
                    };
                    case "read_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "socket.read_bytes_async");
                        if (!(args.getFirst() instanceof Number n) || !isIntegral(n)) {
                            throw new IllegalArgumentException("read byte limit must be integer");
                        }
                        return socket.readBytesAsync(n.intValue());
                    };
                    case "write_bytes_async" -> (Invokable) args -> {
                        requireOne(args, "socket.write_bytes_async");
                        if (!(args.getFirst() instanceof List<?> data)) {
                            throw new IllegalArgumentException("write_bytes_async needs a byte list");
                        }
                        return socket.writeBytesAsync(data);
                    };
                    case "close_async" -> (Invokable) args -> {
                        requireZero(args, "socket.close_async");
                        return socket.closeAsync();
                    };
                    default -> throw new IllegalArgumentException("unknown async NIO socket member " + name);
                };
            }
            if (receiver instanceof NativeIo.TcpConnection socket) {
                return switch (name) {
                    case "read_line", "read_line_blocking" -> (Invokable) args -> {
                        requireZero(args, "socket." + name);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.NET,
                                "socket." + name, () -> {
                                    String value = socket.readLine();
                                    return new OptionValue(value != null, value);
                                });
                    };
                    case "write_text", "write_text_blocking" -> (Invokable) args -> {
                        String value = requireStringArg(args, "socket." + name);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.NET,
                                "socket." + name, () -> { socket.writeText(value); return null; });
                    };
                    case "close", "close_blocking" -> (Invokable) args -> {
                        requireZero(args, "socket." + name);
                        return context.nativeIo().submitClose(
                                context, "socket." + name, () -> { socket.close(); return null; });
                    };
                    default -> throw new IllegalArgumentException("unknown network socket member " + name);
                };
            }
            return httpAndProcessMember(receiver, name, env);
        }

        private Object httpAndProcessMember(Object receiver, String name, Env env) {
            if (receiver instanceof NativeHttp.Handler handler) {
                return switch (name) {
                    case "isolated" -> handler.isolated();
                    case "created" -> handler.created();
                    case "reused" -> handler.reused();
                    case "pooled" -> (Invokable) args -> {
                        if (args.size() != 1) throw new IllegalArgumentException("pooled requires worker count");
                        if (!(args.get(0) instanceof Number number) || !isIntegral(number))
                            throw new IllegalArgumentException("pooled requires an integer worker count");
                        long size = number.longValue();
                        if (size < 1 || size > 4096) throw new IllegalArgumentException("HTTP pool size must be 1..4096");
                        return handler.pooled((int) size);
                    };
                    case "scoped" -> (Invokable) args -> {
                        if (args.size() != 3 || !(args.get(2) instanceof Number generation)
                                || !isIntegral(generation)) {
                            throw new IllegalArgumentException(
                                    "HttpHandler.scoped requires binding, authority class and generation");
                        }
                        return handler.scoped(
                                requireString(args.get(0), "binding"),
                                requireString(args.get(1), "authority class"),
                                generation.longValue());
                    };
                    case "dispatch" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof NativeHttp.Exchange exchange))
                            throw new IllegalArgumentException("dispatch requires HTTP exchange");
                        handler.dispatch(exchange); return null;
                    };
                    default -> throw new IllegalArgumentException("unknown HTTP handler member " + name);
                };
            }
            if (receiver instanceof NativeHttp.Server server) {
                return switch (name) {
                    case "port" -> (long) server.port();
                    case "active" -> (long) server.active();
                    case "peak_active" -> (long) server.peakActive();
                    case "accepted" -> server.accepted();
                    case "rejected" -> server.rejected();
                    case "completed" -> server.completed();
                    case "pooled_created" -> server.pooledCreated();
                    case "pooled_reused" -> server.pooledReused();
                    case "accept" -> (Invokable) args -> { requireZero(args, "http.accept"); return server.accept(); };
                    case "serve" -> (Invokable) args -> serveHttp(server, args);
                    case "shutdown" -> (Invokable) args -> {
                        if (args.size() != 1) throw new IllegalArgumentException("shutdown requires grace milliseconds");
                        return server.shutdown(((Number) args.get(0)).intValue());
                    };
                    default -> throw new IllegalArgumentException("unknown HTTP server member " + name);
                };
            }
            if (receiver instanceof NativeHttp.HttpRequestView request) {
                return switch (name) {
                    case "method" -> request.method();
                    case "target" -> request.target();
                    case "request_id" -> request.requestId();
                    case "header" -> (Invokable) args -> request.header(requireStringArg(args, "request.header"));
                    case "query" -> (Invokable) args -> request.query(requireStringArg(args, "request.query"));
                    case "body_text" -> (Invokable) args -> {
                        requireZero(args, "request.body_text");
                        return request.bodyText();
                    };
                    default -> throw new IllegalArgumentException("unknown unary HTTP request member " + name);
                };
            }
            if (receiver instanceof NativeHttp.Exchange exchange) {
                return switch (name) {
                    case "can_respond" -> exchange.canRespond();
                    case "server_timing" -> exchange.serverTiming();
                    case "actor_startup_ns" -> exchange.startupNanos();
                    case "move_to_claim_ns" -> exchange.transferNanos();
                    case "request_id" -> exchange.requestId();
                    case "admitted_ns" -> exchange.admittedNanos();
                    case "http_queued_ns" -> exchange.queuedNanos();
                    case "accept_ready_ns" -> exchange.acceptReadyNanos();
                    case "dispatch_handler" -> exchange.dispatchHandler();
                    case "dispatch_binding" -> exchange.dispatchBinding();
                    case "dispatch_authority_class" -> exchange.dispatchAuthorityClass();
                    case "dispatch_scope_generation" -> exchange.dispatchScopeGeneration();
                    case "dispatch_actor_generation" -> exchange.dispatchActorGeneration();
                    case "dispatch_exchange_generation" -> exchange.dispatchExchangeGeneration();
                    case "dispatch_sequence" -> exchange.dispatchSequence();
                    case "dispatch_receipt_valid" -> (Invokable) args -> {
                        if (args.size() != 4 || !(args.get(3) instanceof Number generation)
                                || !isIntegral(generation)) {
                            throw new IllegalArgumentException(
                                    "dispatch_receipt_valid requires handler, binding, authority class and generation");
                        }
                        return exchange.dispatchReceiptValid(
                                requireString(args.get(0), "handler"),
                                requireString(args.get(1), "binding"),
                                requireString(args.get(2), "authority class"),
                                generation.longValue());
                    };
                    case "completion" -> exchange.completion();
                    case "operation_id" -> exchange.operationId();
                    case "pipeline_id" -> (long) exchange.pipelineId();
                    case "contract_id" -> (long) exchange.contractId();
                    case "set_route" -> (Invokable) args -> {
                        if (args.size() != 3) throw new IllegalArgumentException("set_route requires operation, pipeline, contract");
                        exchange.route(requireString(args.get(0), "operation"), ((Number) args.get(1)).intValue(), ((Number) args.get(2)).intValue()); return null;
                    };
                    case "add_param" -> (Invokable) args -> {
                        requireTwo(args, "add_param"); exchange.addParam(requireString(args.get(0), "name"), requireString(args.get(1), "value")); return null;
                    };
                    case "param" -> (Invokable) args -> exchange.param(requireStringArg(args, "param"));
                    case "param_size" -> (Invokable) args -> (long) exchange.paramSize(requireStringArg(args, "param_size"));
                    case "param_at" -> (Invokable) args -> {
                        requireTwo(args, "param_at"); return exchange.paramAt(requireString(args.get(0), "name"), ((Number) args.get(1)).intValue());
                    };
                    case "cookie" -> (Invokable) args -> exchange.cookie(requireStringArg(args, "cookie"));
                    case "method" -> exchange.method();
                    case "target" -> exchange.target();
                    case "path_size" -> (long) exchange.pathSize();
                    case "path_at" -> (Invokable) args -> {
                        if (args.size() != 1) throw new IllegalArgumentException("path_at requires index");
                        return exchange.pathAt(((Number) args.get(0)).intValue());
                    };
                    case "header" -> (Invokable) args -> exchange.header(requireStringArg(args, "header"));
                    case "query" -> (Invokable) args -> exchange.query(requireStringArg(args, "query"));
                    case "set_header" -> (Invokable) args -> {
                        requireTwo(args, "set_header"); exchange.setHeader(requireString(args.get(0), "name"), requireString(args.get(1), "value")); return null;
                    };
                    case "move_to" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof ActorRuntime.ActorRef<?> ref))
                            throw new IllegalArgumentException("move_to requires actor reference");
                        return exchange.moveTo(ref);
                    };
                    case "read_chunk" -> (Invokable) args -> {
                        if (args.size() != 1) throw new IllegalArgumentException("read_chunk requires maximum byte count");
                        return exchange.readChunk(((Number) args.get(0)).intValue());
                    };
                    case "write_bytes" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof List<?> bytes)) throw new IllegalArgumentException("write_bytes requires byte array");
                        return exchange.writeBytes(bytes);
                    };
                    case "respond_bytes" -> (Invokable) args -> {
                        if (args.size() != 3 || !(args.get(2) instanceof List<?> bytes)) throw new IllegalArgumentException("respond_bytes requires status, content type, byte array");
                        return exchange.respondBytes(((Number) args.get(0)).intValue(), requireString(args.get(1), "content type"), bytes);
                    };
                    case "body_text" -> (Invokable) args -> { requireZero(args, "body_text"); return exchange.bodyText(); };
                    case "respond_response" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof HttpResponseDraft response))
                            throw new IllegalArgumentException("respond_response requires exactly one owned HttpResponseDraft");
                        return exchange.respond(response);
                    };
                    case "respond" -> (Invokable) args -> {
                        if (args.size() != 3) throw new IllegalArgumentException("respond requires status, content type, body");
                        return exchange.respond(((Number) args.get(0)).intValue(), requireString(args.get(1), "content type"), requireString(args.get(2), "body"));
                    };
                    case "start" -> (Invokable) args -> {
                        requireTwo(args, "start"); return exchange.start(((Number) args.get(0)).intValue(), requireString(args.get(1), "content type"));
                    };
                    case "write" -> (Invokable) args -> exchange.write(requireStringArg(args, "write"));
                    case "finish" -> (Invokable) args -> { requireZero(args, "finish"); return exchange.finish(); };
                    case "abort" -> (Invokable) args -> { requireZero(args, "abort"); exchange.abort(); return null; };
                    default -> throw new IllegalArgumentException("unknown HTTP exchange member " + name);
                };
            }
            if (receiver instanceof OutboundHttpRequest.Response response) {
                return switch (name) {
                    case "status" -> response.status();
                    case "header_count" -> response.headerCount();
                    case "header_name_at" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof Number index)
                                || !isIntegral(index)) {
                            throw new IllegalArgumentException(
                                    "HttpClientResponse.header_name_at requires one integral index");
                        }
                        long value = index.longValue();
                        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                            throw new IllegalArgumentException("HTTP header index is outside int range");
                        }
                        return response.headerNameAt((int) value);
                    };
                    case "header_value_at" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof Number index)
                                || !isIntegral(index)) {
                            throw new IllegalArgumentException(
                                    "HttpClientResponse.header_value_at requires one integral index");
                        }
                        long value = index.longValue();
                        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                            throw new IllegalArgumentException("HTTP header index is outside int range");
                        }
                        return response.headerValueAt((int) value);
                    };
                    case "header_values" -> (Invokable) args ->
                            response.headerValues(
                                    requireStringArg(
                                            args,
                                            "HttpClientResponse.header_values"));
                    case "take_body" -> (Invokable) args -> {
                        requireZero(args, "HttpClientResponse.take_body");
                        return response.takeBody();
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "HttpClientResponse.close");
                        return response.closeAsync();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown HttpClientResponse member " + name);
                };
            }
            if (receiver instanceof OutboundHttpRequest.Body body) {
                return switch (name) {
                    case "closed" -> body.closed();
                    case "read_chunk", "read_owned_bytes" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof Number limit)
                                || !isIntegral(limit)) {
                            throw new IllegalArgumentException(
                                    "HttpClientBody.read_chunk requires one integral byte limit");
                        }
                        long value = limit.longValue();
                        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                            throw new IllegalArgumentException(
                                    "HTTP body read limit is outside int range");
                        }
                        return name.equals("read_owned_bytes") ? body.readOwnedBytes((int) value) : body.readChunk((int) value);
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "HttpClientBody.close");
                        return body.closeAsync();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown HttpClientBody member " + name);
                };
            }
            if (receiver instanceof HttpFacade http) {
                return switch (name) {
                    case "handler" -> (Invokable) args -> {
                        String type = requireStringArg(args, "http.handler");
                        Ast.ClassDecl declaration = requireLocalActorClass(type);
                        ActorRuntime.ActorKind kind = switch (declaration.actorKind()) {
                            case SHARED -> ActorRuntime.ActorKind.SHARED;
                            case PRIVATE -> ActorRuntime.ActorKind.PRIVATE;
                            default -> throw new IllegalArgumentException("HTTP handler must be shared or isolated actor");
                        };
                        return context.http().handler(this, type, kind);
                    };
                    case "listen" -> (Invokable) args -> {
                        if (args.size() != 5) throw new IllegalArgumentException("http.listen(host, port, capacity, body_limit, deadline_ms)");
                        return context.http().listen(requireString(args.get(0), "host"),
                            ((Number) args.get(1)).intValue(), ((Number) args.get(2)).intValue(),
                            ((Number) args.get(3)).intValue(), ((Number) args.get(4)).intValue());
                    };
                    case "claim" -> (Invokable) args -> context.http().claim(requireStringArg(args, "http.claim"));
                    case "response_empty" -> (Invokable) args -> {
                        if (args.size() != 1 || !(args.get(0) instanceof Number status) || !isIntegral(status))
                            throw new IllegalArgumentException("http.response_empty requires one integral status");
                        long code = status.longValue();
                        if (code < 200 || code > 599)
                            throw new IllegalArgumentException("HTTP status must be in 200..599");
                        return HttpResponseDraft.empty((int) code, List.of());
                    };
                    case "response" -> (Invokable) args -> {
                        if (args.size() != 3 || !(args.get(0) instanceof Number status) || !isIntegral(status))
                            throw new IllegalArgumentException("http.response requires status, content-type and text body");
                        long code = status.longValue();
                        if (code < 200 || code > 599)
                            throw new IllegalArgumentException("HTTP status must be in 200..599");
                        String contentType = requireString(args.get(1), "content type");
                        String body = requireString(args.get(2), "body");
                        return HttpResponseDraft.text(body, (int) code,
                                List.of(Map.entry("Content-Type", contentType)));
                    };
                    case "request" -> (Invokable) args -> {
                        if ((args.size() != 3 && args.size() != 4)
                                || !(args.get(2) instanceof List<?> headers)) {
                            throw new IllegalArgumentException(
                                    "http.request requires method, URL, List<(String,String)> headers"
                                    + " and optional bounded UTF-8 String/Bytes body");
                        }
                        return OutboundHttpRequest.request(
                                context,
                                requireString(args.get(0), "HTTP method"),
                                requireString(args.get(1), "HTTP URL"),
                                headers,
                                args.size() == 4 ? args.get(3) : null);
                    };
                    case "get_text", "get_text_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.NET,
                                "http." + name, () -> http.getText(values));
                    };
                    case "post_text", "post_text_blocking" -> (Invokable) args -> {
                        List<Object> values = immutableIoStrings(args);
                        return context.nativeIo().submit(context, dev.oreslang.runtime.RuntimePermissions.Permission.NET,
                                "http." + name, () -> http.postText(values));
                    };
                    default -> {
                        // Authority comes from the namespace: deny before reporting the member.
                        http.context().requireCapability(dev.oreslang.runtime.IsolatePolicy.Capability.NETWORK, "http." + name);
                        throw new IllegalArgumentException("unknown http member " + name);
                    }
                };
            }
            if (receiver == StringNamespace.INSTANCE && name.equals("from_codepoints")) {
                return (Invokable) args -> {
                    requireOne(args, "String.from_codepoints");
                    if (!(args.getFirst() instanceof List<?> points)) {
                        throw new IllegalArgumentException("String.from_codepoints requires Array<int>");
                    }
                    NativeAttoSequence sequence = points instanceof NativeAttoSequence s ? s : null;
                    if (sequence != null) sequence.acquireRead();
                    try {
                        return decodeScalars(points);
                    } finally {
                        if (sequence != null) sequence.releaseRead();
                    }
                };
            }
            if (receiver instanceof IntNamespace) {
                if (name.equals("parse")) return (Invokable) args -> {
                    requireOne(args, "int.parse");
                    String text = requireString(args.getFirst(), "int.parse text");
                    if (!text.matches("-?[0-9]{1,19}")) {
                        return new ResultValue(false, new TrapError("ParseError", TrapError.bounded("not a decimal int: " + text)));
                    }
                    try { return new ResultValue(true, Long.parseLong(text)); }
                    catch (NumberFormatException overflow) {
                        return new ResultValue(false, new TrapError("ParseError", "int out of range"));
                    }
                };
                throw new IllegalArgumentException("unknown int member " + name);
            }
            if (receiver instanceof EnvFacade environment) {
                return switch (name) {
                    case "get" -> (Invokable) environment::get;
                    case "has" -> (Invokable) environment::has;
                    default -> throw new IllegalArgumentException("unknown env member " + name);
                };
            }
            if (receiver instanceof StdFacade std) {
                if (name.equals("process")) return new ProcessFacade(std.context());
                throw new IllegalArgumentException("unknown std member " + name);
            }
            if (receiver instanceof ProcessFacade process) {
                return switch (name) {
                    // Non-parking by default. _async suffixes are not the public
                    // convention; any future genuinely blocking API is _blocking.
                    case "spawn" -> (Invokable) args -> {
                        if (args.size() != 3) {
                            throw new IllegalArgumentException(
                                    "process.spawn requires absolute executable, string argv, absolute cwd");
                        }
                        if (ActorRuntime.currentActorId().isPresent()
                                || ActorRuntime.currentActorPolicy() != null) {
                            // Actor termination hooks must own children before
                            // actor process launch can be admitted safely.
                            throw new SecurityException(
                                    "actor-owned child processes await lifecycle supervision");
                        }
                        String executable = requireString(args.get(0), "process.spawn executable");
                        java.util.List<Object> raw =
                                expandArgumentSequence(args.get(1), "process.spawn arguments");
                        java.util.List<String> arguments = new java.util.ArrayList<>(raw.size());
                        for (Object argument : raw) {
                            arguments.add(requireString(argument, "process.spawn argv element"));
                        }
                        String cwd = requireString(args.get(2), "process.spawn cwd");
                        try {
                            return OresFuture.from(context.childProcesses()
                                    .spawn(executable, arguments, cwd, (command, directory) -> {
                                        context.requirePermission(
                                                dev.oreslang.runtime.RuntimePermissions.Permission.RUN,
                                                command, "process.spawn");
                                        context.requirePermission(
                                                dev.oreslang.runtime.RuntimePermissions.Permission.READ,
                                                directory, "process.spawn.cwd");
                                    })
                                    .handle((child, failure) -> failure == null
                                            ? new ResultValue(true, child)
                                            : new ResultValue(false,
                                                    dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                                            .from(failure))));
                        } catch (RuntimeException failure) {
                            // Permission denial, malformed paths, and admission
                            // failures are ordinary typed Err outcomes.
                            return OresFuture.completed(new ResultValue(false,
                                    dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                            .from(failure)));
                        }
                    };
                    case "monotonic_ns" -> (Invokable) args -> { requireZero(args, "process.monotonic_ns"); return System.nanoTime(); };
                    case "sleep_async" -> (Invokable) args -> {
                        requireOne(args, "process.sleep_async");
                        long millis = bytesIndex(args.getFirst(), "process.sleep_async milliseconds");
                        if (millis < 0 || millis > 86_400_000L) {
                            throw new IllegalArgumentException(
                                    "process.sleep_async milliseconds must be 0..86400000");
                        }
                        return context.guestTimers().sleepNanos(
                                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis));
                    };
                    case "unique_id" -> (Invokable) args -> { requireZero(args, "process.unique_id"); return java.util.UUID.randomUUID().toString(); };
                    case "unix_ms" -> (Invokable) args -> { requireZero(args, "process.unix_ms"); return System.currentTimeMillis(); };
                    case "context_id" -> process.contextId();
                    case "descriptor" -> process.descriptor();
                    case "share_readonly" -> (Invokable) process::shareReadonly;
                    case "gc" -> (Invokable) process::gc;
                    case "exit" -> (Invokable) process::exit;
                    default -> throw new IllegalArgumentException("unknown process member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.NativeChildProcesses.Child child) {
                return switch (name) {
                    case "wait" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.wait");
                        return OresFuture.from(child.waitForExit().handle((status, failure) ->
                                failure == null ? new ResultValue(true, status)
                                        : new ResultValue(false,
                                                dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                                        .from(failure))));
                    };
                    case "collect_output" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.collect_output");
                        return OresFuture.from(child.collectOutput().handle((output, failure) ->
                                failure == null ? new ResultValue(true, output)
                                        : new ResultValue(false,
                                                dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                                        .from(failure))));
                    };
                    case "try_wait" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.try_wait");
                        dev.oreslang.runtime.NativeChildProcesses.ExitStatus status = child.tryWait();
                        return status == null ? new OptionValue(false, null)
                                : new OptionValue(true, status);
                    };
                    case "terminate" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.terminate");
                        return OresFuture.from(child.terminate().handle((status, failure) ->
                                failure == null ? new ResultValue(true, status)
                                        : new ResultValue(false,
                                                dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                                        .from(failure))));
                    };
                    case "kill" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.kill");
                        return OresFuture.from(child.kill().handle((status, failure) ->
                                failure == null ? new ResultValue(true, status)
                                        : new ResultValue(false,
                                                dev.oreslang.runtime.NativeChildProcesses.ProcessError
                                                        .from(failure))));
                    };
                    case "alive" -> child.alive();
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "ChildProcess.close");
                        child.close();
                        return null;
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown ChildProcess member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.NativeChildProcesses.ExitStatus status) {
                return switch (name) {
                    case "code" -> (long) status.code();
                    case "signaled" -> status.signaled();
                    case "success" -> (Invokable) args -> {
                        requireZero(args, "ExitStatus.success");
                        return status.success();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown ExitStatus member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.NativeChildProcesses.Output output) {
                return switch (name) {
                    case "stdout" -> output.stdout();
                    case "stderr" -> output.stderr();
                    default -> throw new IllegalArgumentException(
                            "unknown ProcessOutput member " + name);
                };
            }
            if (receiver instanceof SourceTextTail.IoError failure) {
                return switch (name) {
                    case "code" -> failure.code();
                    case "message" -> failure.message();
                    default -> throw new IllegalArgumentException("unknown IoError member " + name);
                };
            }
            if (receiver instanceof dev.oreslang.runtime.NativeChildProcesses.ProcessError failure) {
                return switch (name) {
                    case "kind" -> failure.kind();
                    case "message" -> failure.message();
                    default -> throw new IllegalArgumentException(
                            "unknown ProcessError member " + name);
                };
            }
            return actorAndChannelMember(receiver, name, env);
        }

        private Object actorAndChannelMember(Object receiver, String name, Env env) {
            if (receiver instanceof ActorFacade actor) {
                return switch (name) {
                    case "gc" -> (Invokable) actor::gc;
                    case "group" -> (Invokable) actor::group;
                    default -> throw new IllegalArgumentException("unknown actor member " + name);
                };
            }
            if (receiver instanceof SourceActorPubSub.Group group) {
                return switch (name) {
                    case "name" -> group.name();
                    case "join" -> (Invokable) args -> {
                        requireOne(args, "ActorGroup.join");
                        if (!(args.getFirst() instanceof ActorRuntime.ActorRef<?> ref)) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.join expects ActorRef<T>");
                        }
                        group.join(ref);
                        return null;
                    };
                    case "leave" -> (Invokable) args -> {
                        requireOne(args, "ActorGroup.leave");
                        if (!(args.getFirst() instanceof ActorRuntime.ActorRef<?> ref)) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.leave expects ActorRef<T>");
                        }
                        group.leave(ref);
                        return null;
                    };
                    case "contains" -> (Invokable) args -> {
                        requireOne(args, "ActorGroup.contains");
                        if (!(args.getFirst() instanceof ActorRuntime.ActorRef<?> ref)) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.contains expects ActorRef<T>");
                        }
                        return group.contains(ref);
                    };
                    case "member_count" -> (Invokable) args -> {
                        requireZero(args, "ActorGroup.member_count");
                        return (long) group.memberCount();
                    };
                    case "topic" -> (Invokable) args -> {
                        if (args.size() == 1) {
                            return group.topic(
                                    requireString(args.getFirst(), "ActorGroup.topic name"));
                        }
                        if (args.size() != 3) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.topic<T> expects name or name, policy, capacity");
                        }
                        String topicName =
                                requireString(args.get(0), "ActorGroup.topic name");
                        String policy =
                                requireString(args.get(1), "ActorGroup.topic policy");
                        if (!(args.get(2) instanceof Number number) || !isIntegral(number)) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.topic capacity must be an integer");
                        }
                        long capacity = number.longValue();
                        if (capacity < 1 || capacity > Integer.MAX_VALUE) {
                            throw new IllegalArgumentException(
                                    "ActorGroup.topic capacity must be 1..2147483647");
                        }
                        return group.topic(topicName, policy, (int) capacity);
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "ActorGroup.close");
                        group.close();
                        return null;
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown ActorGroup member " + name);
                };
            }
            if (receiver instanceof SourceActorPubSub.Topic topic) {
                return switch (name) {
                    case "name" -> topic.name();
                    case "publish" -> (Invokable) args -> {
                        requireOne(args, "Topic.publish");
                        return topic.publish(args.getFirst());
                    };
                    case "subscribe" -> (Invokable) args -> {
                        requireZero(args, "Topic.subscribe");
                        return topic.subscribe();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown Topic member " + name);
                };
            }
            if (receiver instanceof SourceActorPubSub.Subscription subscription) {
                return switch (name) {
                    case "next" -> (Invokable) args -> {
                        requireZero(args, "Subscription.next");
                        return subscription.next();
                    };
                    case "try_read" -> (Invokable) args -> {
                        requireZero(args, "Subscription.try_read");
                        java.util.Optional<Object> value = subscription.tryRead();
                        return value.isPresent()
                                ? new OptionValue(true, value.get())
                                : new OptionValue(false, null);
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "Subscription.close");
                        subscription.close();
                        return null;
                    };
                    case "closed" -> (Invokable) args -> {
                        requireZero(args, "Subscription.closed");
                        return subscription.closed();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown Subscription member " + name);
                };
            }
            if (receiver instanceof ChannelRuntime.Channel<?> channel) {
                return switch (name) {
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "Channel.close");
                        channel.close();
                        return null;
                    };
                    case "is_closed" -> (Invokable) args -> {
                        requireZero(args, "Channel.is_closed");
                        return channel.isClosed();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown Channel member " + name);
                };
            }
            if (receiver == ByteBufferFactory.INSTANCE) {
                if (!name.equals("allocate")) throw new IllegalArgumentException("unknown ByteBuffer constructor " + name);
                return (Invokable) args -> {
                    requireOne(args, "ByteBuffer.allocate");
                    long size = bytesIndex(args.getFirst(), "ByteBuffer.allocate size");
                    if (size > GuestByteBuffer.MAX_SIZE) {
                        throw new IllegalArgumentException("ByteBuffer.allocate size exceeds " + GuestByteBuffer.MAX_SIZE);
                    }
                    return new GuestByteBuffer(new byte[(int) size]);
                };
            }
            if (receiver instanceof GuestByteBuffer buffer) {
                if (name.equals("size")) return (Invokable) args -> { requireZero(args, "ByteBuffer.size"); return (long) buffer.bytes().length; };
                java.util.regex.Matcher op = java.util.regex.Pattern.compile("(read|write)_u(8|16|32)(_le|_be)?").matcher(name);
                if (!op.matches()) throw new IllegalArgumentException("unknown ByteBuffer member " + name);
                boolean write = op.group(1).equals("write");
                int width = Integer.parseInt(op.group(2)) / 8;
                boolean little = "_le".equals(op.group(3));
                return (Invokable) args -> {
                    if (args.size() != (write ? 2 : 1)) throw new IllegalArgumentException("ByteBuffer." + name + " arity mismatch");
                    long offset = bytesIndex(args.getFirst(), "ByteBuffer." + name + " offset");
                    if (offset + width > buffer.bytes().length) {
                        throw new IndexOutOfBoundsException("ByteBuffer." + name + " offset " + offset + " out of bounds");
                    }
                    if (write) {
                        if (!(args.get(1) instanceof Long value) || value < 0 || value > (1L << (8 * width)) - 1) {
                            throw new IllegalArgumentException("ByteBuffer." + name + " value must fit u" + (8 * width));
                        }
                        for (int i = 0; i < width; i++) {
                            int shift = 8 * (little ? i : width - 1 - i);
                            buffer.bytes()[(int) offset + i] = (byte) (value >>> shift);
                        }
                        return null;
                    }
                    long result = 0;
                    for (int i = 0; i < width; i++) {
                        int shift = 8 * (little ? i : width - 1 - i);
                        result |= (buffer.bytes()[(int) offset + i] & 0xFFL) << shift;
                    }
                    return result;
                };
            }
            if (receiver == BytesFactory.INSTANCE) {
                return switch (name) {
                    case "empty" -> (Invokable) args -> {
                        requireZero(args, "Bytes.empty");
                        return dev.oreslang.runtime.OresBytes.empty();
                    };
                    case "from_list" -> (Invokable) args -> {
                        requireOne(args, "Bytes.from_list");
                        if (!(args.getFirst() instanceof List<?> values)) {
                            throw new IllegalArgumentException("Bytes.from_list requires List<int>");
                        }
                        return dev.oreslang.runtime.OresBytes.fromList(values);
                    };
                    case "from_string" -> (Invokable) args -> {
                        requireOne(args, "Bytes.from_string");
                        return dev.oreslang.runtime.OresBytes.fromString(
                                requireString(args.getFirst(), "Bytes.from_string"));
                    };
                    case "from_u8", "from_u16_be", "from_i16_be", "from_u32_be", "from_i32_be",
                            "from_i64_be", "from_uvarint", "from_zigzag_varint" -> (Invokable) args -> {
                        requireOne(args, "Bytes." + name);
                        if (!(args.getFirst() instanceof Number number)
                                || number.doubleValue() != Math.rint(number.doubleValue())) {
                            throw new IllegalArgumentException("Bytes." + name + " needs an integer");
                        }
                        long v = number.longValue();
                        return switch (name) {
                            case "from_u8" -> dev.oreslang.runtime.OresBytes.fromU8(v);
                            case "from_u16_be" -> dev.oreslang.runtime.OresBytes.fromU16Be(v);
                            case "from_i16_be" -> dev.oreslang.runtime.OresBytes.fromI16Be(v);
                            case "from_u32_be" -> dev.oreslang.runtime.OresBytes.fromU32Be(v);
                            case "from_i32_be" -> dev.oreslang.runtime.OresBytes.fromI32Be(v);
                            case "from_i64_be" -> dev.oreslang.runtime.OresBytes.fromI64Be(v);
                            case "from_uvarint" -> dev.oreslang.runtime.OresBytes.fromUvarint(v);
                            default -> dev.oreslang.runtime.OresBytes.fromZigzagVarint(v);
                        };
                    };
                    case "join" -> (Invokable) args -> {
                        requireOne(args, "Bytes.join");
                        if (!(args.getFirst() instanceof List<?> parts)) {
                            throw new IllegalArgumentException("Bytes.join requires List<Bytes>");
                        }
                        return dev.oreslang.runtime.OresBytes.joinConsumed(parts);
                    };
                    default -> throw new IllegalArgumentException("unknown Bytes constructor " + name);
                };
            }
            if (receiver instanceof ChannelFactory factory) {
                if (!name.equals("new")) {
                    throw new IllegalArgumentException("unknown Channel factory member " + name);
                }
                return (Invokable) factory::create;
            }
            if (receiver instanceof BoundedQueueFactory) {
                throw new IllegalArgumentException("BoundedQueue.new<T> is direct-call-only");
            }
            if (receiver instanceof LocalScalarQueue local) {
                BoundedQueueRuntime<Object> queue = local.queue();
                return switch (name) {
                    case "new_ticket" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.new_ticket");
                        return queue.newTicket();
                    };
                    case "try_push" -> (Invokable) args -> {
                        requireTwo(args, "BoundedQueue.try_push");
                        if (!(args.get(1) instanceof BoundedQueueRuntime.Ticket ticket)) {
                            throw new IllegalArgumentException(
                                    "BoundedQueue.try_push expects QueueTicket as second argument");
                        }
                        Object payload = args.getFirst();
                        local.requirePayload(payload);
                        return queue.tryPush(payload, ticket);
                    };
                    case "try_pop" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.try_pop");
                        return queue.tryPop();
                    };
                    case "close" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.close");
                        return queue.closeQueue();
                    };
                    case "is_closed" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.is_closed");
                        return queue.isClosed();
                    };
                    case "capacity" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.capacity");
                        return (long) queue.capacity();
                    };
                    case "generation" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.generation");
                        return queue.generation();
                    };
                    case "pending_registrations" -> (Invokable) args -> {
                        requireZero(args, "BoundedQueue.pending_registrations");
                        return (long) queue.pendingRegistrations();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown BoundedQueue member " + name);
                };
            }
            if (receiver instanceof BoundedQueueRuntime.Ticket ticket) {
                return switch (name) {
                    case "cancel" -> (Invokable) args -> {
                        requireZero(args, "QueueTicket.cancel");
                        return ticket.cancel();
                    };
                    case "is_cancelled" -> (Invokable) args -> {
                        requireZero(args, "QueueTicket.is_cancelled");
                        return ticket.isCancelled();
                    };
                    case "is_settled" -> (Invokable) args -> {
                        requireZero(args, "QueueTicket.is_settled");
                        return ticket.isSettled();
                    };
                    case "generation" -> (Invokable) args -> {
                        requireZero(args, "QueueTicket.generation");
                        return ticket.generation();
                    };
                    case "id" -> (Invokable) args -> {
                        requireZero(args, "QueueTicket.id");
                        return ticket.sequence();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown QueueTicket member " + name);
                };
            }
            if (receiver instanceof BoundedQueueRuntime.PushResult<?> pushed) {
                return switch (name) {
                    case "status" -> pushed.status().symbol();
                    case "take_value" -> (Invokable) args -> {
                        requireZero(args, "QueuePush.take_value");
                        return pushed.status() == BoundedQueueRuntime.PushStatus.ADMITTED
                                ? new OptionValue(false, null)
                                : new OptionValue(true, pushed.rejectedValue());
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown QueuePush member " + name);
                };
            }
            if (receiver instanceof BoundedQueueRuntime.PopResult<?> popped) {
                return switch (name) {
                    case "status" -> popped.status().symbol();
                    case "take_value" -> (Invokable) args -> {
                        requireZero(args, "QueuePop.take_value");
                        return popped.status() == BoundedQueueRuntime.PopStatus.VALUE
                                ? new OptionValue(true, popped.value())
                                : new OptionValue(false, null);
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown QueuePop member " + name);
                };
            }
            if (receiver instanceof SelectCaseFactory factory) {
                return switch (name) {
                    case "read" -> (Invokable) factory::read;
                    case "write" -> (Invokable) factory::write;
                    case "future" -> (Invokable) factory::future;
                    case "default" -> (Invokable) factory::defaultCase;
                    default -> throw new IllegalArgumentException(
                            "unknown SelectCase factory member " + name);
                };
            }
            if (receiver instanceof SelectSetFactory factory) {
                if (!name.equals("new")) {
                    throw new IllegalArgumentException("unknown SelectSet factory member " + name);
                }
                return (Invokable) factory::create;
            }
            if (receiver instanceof SelectPlanFactory factory) {
                if (!name.equals("new")) {
                    throw new IllegalArgumentException("unknown select plan factory member " + name);
                }
                return (Invokable) factory::create;
            }
            if (receiver instanceof SelectResultValue selected) {
                return switch (name) {
                    case "index" -> (long) selected.index();
                    case "operation" -> selected.operation();
                    case "value" -> selected.value();
                    default -> throw new IllegalArgumentException(
                            "unknown SelectResult member " + name);
                };
            }
            if (receiver instanceof ChannelRuntime.SelectResult selected) {
                return switch (name) {
                    case "index" -> (long) selected.index();
                    case "operation" -> selected.operation().name().toLowerCase(java.util.Locale.ROOT);
                    case "value" -> selected.value();
                    default -> throw new IllegalArgumentException(
                            "unknown SelectResult member " + name);
                };
            }
            if (receiver instanceof AtomicFactory factory) {
                if (!name.equals("new")) throw new IllegalArgumentException("unknown Atomic factory member " + name);
                return (Invokable) factory::create;
            }
            if (receiver instanceof MutexFactory factory) {
                if (!name.equals("new")) throw new IllegalArgumentException("unknown mutex factory member " + name);
                return (Invokable) factory::create;
            }
            if (receiver instanceof ActorRuntime.ActorRef<?> actorRef) {
                @SuppressWarnings("unchecked")
                ActorRuntime.ActorRef<Object> typedRef =
                        (ActorRuntime.ActorRef<Object>) actorRef;
                return switch (name) {
                    case "get_ready" -> (Invokable) args -> {
                        requireZero(args, "ActorRef.get_ready");
                        return actorRef.getReady();
                    };
                    case "get_done" -> (Invokable) args -> {
                        requireZero(args, "ActorRef.get_done");
                        return actorRef.getDone();
                    };
                    case "outputs" -> actorRef.outputs();
                    case "id" -> actorRef.id();
                    case "kind" -> actorRef.kind();
                    case "send" -> (Invokable) args -> {
                        requireOne(args, "ActorRef.send");
                        typedRef.send(args.getFirst());
                        return null;
                    };
                    case "try_send" -> (Invokable) args -> {
                        requireOne(args, "ActorRef.try_send");
                        return typedRef.trySend(args.getFirst());
                    };
                    case "send_async" -> (Invokable) args -> {
                        requireOne(args, "ActorRef.send_async");
                        return context.actors().ownCurrentActorFuture(
                                typedRef.sendAsync(args.getFirst()));
                    };
                    case "stop" -> (Invokable) args -> {
                        requireZero(args, "ActorRef.stop");
                        actorRef.stop();
                        return null;
                    };
                    case "cancel" -> (Invokable) args -> {
                        requireZero(args, "ActorRef.cancel");
                        return actorRef.cancel();
                    };
                    case "kill" -> (Invokable) args -> {
                        requireZero(args, "ActorRef.kill");
                        return actorRef.kill();
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown ActorRef member " + name);
                };
            }
            if (receiver instanceof ActorRuntime.ActorOutputStream<?> outputs) {
                return switch (name) {
                    case "next" -> (Invokable) args -> {
                        requireZero(args, "ActorOutputStream.next");
                        return outputs.next();
                    };
                    case "is_done" -> outputs.isDone();
                    default -> throw new IllegalArgumentException(
                            "unknown ActorOutputStream member " + name);
                };
            }
            if (receiver instanceof ActorRuntime.ActorOutput<?> output) {
                return switch (name) {
                    case "actor_id" -> output.actorId();
                    case "sequence" -> output.sequence();
                    case "value" -> output.value();
                    default -> throw new IllegalArgumentException(
                            "unknown ActorOutput member " + name);
                };
            }
            if (receiver instanceof ActorRuntime.ActorInboxMail<?> mail) {
                return switch (name) {
                    case "value" -> mail.value();
                    case "recipient" -> mail.recipient();
                    case "sender" -> mail.sender().isPresent()
                            ? new OptionValue(true, mail.sender().orElseThrow())
                            : new OptionValue(false, null);
                    case "sequence" -> mail.sequence();
                    default -> throw new IllegalArgumentException(
                            "unknown ActorMail member " + name);
                };
            }
            return futureAndCollectionMember(receiver, name, env);
        }

        private Object futureAndCollectionMember(Object receiver, String name, Env env) {
            if (receiver instanceof OresFuture<?> future) {
                return switch (name) {
                    case "map" -> (Invokable) args -> {
                        requireOne(args, "Future.map");
                        if (!(args.getFirst() instanceof Invokable callback)) {
                            throw new IllegalArgumentException(
                                    "Future.map expects one callable");
                        }
                        return chainFuture(future, callback, false, false);
                    };
                    case "compose", "flatMap", "flat_map" -> (Invokable) args -> {
                        requireOne(args, "Future." + name);
                        if (!(args.getFirst() instanceof Invokable callback)) {
                            throw new IllegalArgumentException(
                                    "Future." + name + " expects one callable");
                        }
                        return chainFuture(future, callback, true, false);
                    };
                    case "flatten" -> (Invokable) args -> {
                        requireZero(args, "Future.flatten");
                        // Use the owned scheduler's continuation path.  In particular,
                        // a producer callback must never execute guest code inline.
                        return chainFuture(future, values -> values.getFirst(), true, false);
                    };
                    case "onSuccess" -> (Invokable) args -> {
                        requireOne(args, "Future.onSuccess");
                        if (!(args.getFirst() instanceof Invokable callback)) {
                            throw new IllegalArgumentException(
                                    "Future.onSuccess expects one callable");
                        }
                        return chainFuture(future, callback, false, true);
                    };
                    case "get_ready" -> (Invokable) args -> {
                        requireZero(args, "TaskFuture.get_ready");
                        return SourceTaskHandles.getReady(future, context);
                    };
                    case "cancel_task" -> (Invokable) args -> {
                        requireZero(args, "TaskFuture.cancel_task");
                        SourceTaskHandles.cancelTask(future, context);
                        return null;
                    };
                    case "cancel" -> (Invokable) args -> {
                        requireZero(args, "Future.cancel");
                        if (future.isSourceTaskPrincipal()) {
                            SourceTaskHandles.cancelTask(future, context);
                            return null;
                        }
                        return requireOwnedTask(future, "cancel").cancel("cancelled");
                    };
                    case "cancel_with" -> (Invokable) args -> {
                        requireOne(args, "Future.cancel_with");
                        if (!(args.getFirst() instanceof dev.oreslang.runtime.OresSymbol reason)) {
                            throw new IllegalArgumentException(
                                    "Future.cancel_with expects a Symbol reason");
                        }
                        return requireOwnedTask(future, "cancel_with").cancel(reason.name());
                    };
                    case "cancel_after" -> (Invokable) args -> {
                        requireOne(args, "Future.cancel_after");
                        if (!(args.getFirst() instanceof Number millis)) {
                            throw new IllegalArgumentException(
                                    "Future.cancel_after expects an int number of milliseconds");
                        }
                        return SourceTaskHandles.cancelAfter(
                                requireOwnedTask(future, "cancel_after"), millis.longValue());
                    };
                    case "is_cancel_requested" -> (Invokable) args -> {
                        requireZero(args, "Future.is_cancel_requested");
                        return requireOwnedTask(future, "is_cancel_requested")
                                .isCancellationRequested();
                    };
                    case "get_done" -> (Invokable) args -> {
                        requireZero(args, "Future.get_done");
                        return SourceTaskHandles.outcomeSymbol(
                                requireOwnedTask(future, "get_done"));
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown Future instance member " + name);
                };
            }
            if (receiver instanceof FutureFactory) {
                return switch (name) {
                    case "from_task" -> (Invokable) args -> {
                        requireOne(args, "Future.from_task");
                        // TypeChecker admits only an inline task { } on this
                        // source slice; the evaluator sees its already-created
                        // OresFuture. Never re-execute it or leak its raw
                        // producer cancellation authority across the adapter.
                        if (!(args.getFirst() instanceof OresFuture<?> source)) {
                            throw new IllegalArgumentException(
                                    "Future.from_task requires one compiler-admitted task { } result");
                        }
                        if (source.isSourceTaskPrincipal()) return SourceTaskHandles.getReady(source, context);
                        return OresFuture.observe(source);
                    };
                    case "all" -> (Invokable) args -> {
                        requireOne(args, "Future.all");
                        List<?> inputs = asSequence(args.getFirst());
                        for (Object input : inputs) {
                            if (input instanceof OresFuture<?> future) SourceTaskHandles.claimAwait(future, context);
                        }
                        return OresFutures.all(inputs);
                    };
                    case "race" -> (Invokable) args -> {
                        requireOne(args, "Future.race");
                        List<?> inputs = asSequence(args.getFirst());
                        for (Object input : inputs) {
                            if (input instanceof OresFuture<?> future) SourceTaskHandles.claimAwait(future, context);
                        }
                        return OresFutures.race(inputs);
                    };
                    case "first" -> (Invokable) args -> {
                        requireOne(args, "Future.first");
                        List<?> inputs = asSequence(args.getFirst());
                        for (Object input : inputs) {
                            if (input instanceof OresFuture<?> future) SourceTaskHandles.claimAwait(future, context);
                        }
                        return SourceTaskHandles.first(inputs);
                    };
                    default -> throw new IllegalArgumentException("unknown Future member " + name);
                };
            }
            if (receiver instanceof GeneratorRuntime.Generator<?> generator) {
                return switch (name) {
                    case "next" -> (Invokable) args -> { requireZero(args, "Iterator.next"); return generator.nextStep(); };
                    case "close" -> (Invokable) args -> { requireZero(args, "Iterator.close"); generator.close(); return null; };
                    default -> throw new IllegalArgumentException("unknown Iterator member " + name);
                };
            }
            if (receiver instanceof GeneratorRuntime.AsyncGenerator<?> generator) {
                return switch (name) {
                    case "next" -> (Invokable) args -> { requireZero(args, "AsyncIterator.next"); return generator.nextStep(); };
                    case "close" -> (Invokable) args -> { requireZero(args, "AsyncIterator.close"); return generator.closeAsync(); };
                    default -> throw new IllegalArgumentException("unknown AsyncIterator member " + name);
                };
            }
            if (receiver instanceof GeneratorRuntime.Step<?> step) {
                return switch (name) {
                    case "done" -> step.done();
                    case "value" -> new OptionValue(!step.done(), step.value());
                    default -> throw new IllegalArgumentException("unknown IteratorResult member " + name);
                };
            }
            if (receiver instanceof OptionValue option) return optionMember(option, name);
            if (receiver instanceof ResultValue result) return resultMember(result, name);
            if (receiver instanceof AtomicI64Cell cell) return atomicMember(cell, name);
            if (receiver instanceof GuestShardedCounter counter) return shardedCounterMember(counter, name);
            if (receiver instanceof AtomicI64Cell.CompareExchange result) {
                return switch (name) {
                    case "exchanged" -> result.exchanged();
                    case "observed" -> result.observed();
                    default -> throw new IllegalArgumentException("unknown AtomicCompareExchange member " + name);
                };
            }
            if (receiver instanceof OresMutex.Lock<?> lock) return mutexMember(lock, name);
            if (receiver instanceof OresMutex.Guard<?> guard) {
                return switch (name) {
                    case "release" -> (Invokable) args -> { requireZero(args, "MutexGuard.release"); guard.release(); return null; };
                    case "is_released" -> (Invokable) args -> { requireZero(args, "MutexGuard.is_released"); return guard.released(); };
                    default -> member(guard.value(), name, env);
                };
            }
            if (receiver == BooleanOpsNamespace.INSTANCE && isBooleanIntrinsicName(name)) {
                throw new IllegalArgumentException(
                        "overloaded builtin BooleanOps." + name
                                + " must be called so arity can select the scalar or list overload");
            }
            if (receiver instanceof ImportedNamespace namespace) return namespace.owner().exportValue(namespace.kind(), name);
            if (receiver instanceof ModuleFacade namespace) return namespace.owner().moduleMember(namespace.module(), name);
            if (receiver instanceof ClassFacade klass) {
                List<Ast.MethodDecl> functions = klass.owner().findStaticFunctionsByName(klass.klass(), name, classVisitSet());
                if (functions.size() == 1) {
                    Ast.MethodDecl fn = functions.getFirst();
                    klass.owner().requireClassMemberVisible(
                            fn.visibility(),
                            klass.owner().declaringClass(fn),
                            env == null ? null : env.accessClass(),
                            "static function",
                            fn.name());
                    if (!fn.genericParameters().isEmpty()) {
                        throw new IllegalArgumentException(
                                "generic static fnc '" + klass.klass().name() + "." + name
                                        + "' must be specialized by a direct call; "
                                        + "polymorphic function values are not supported yet");
                    }
                }
                if (!functions.isEmpty()) {
                    return new StaticFunctionValue(klass.owner(), klass.klass(), name, env == null ? null : env.accessClass());
                }
                throw new IllegalArgumentException("unknown static member " + klass.klass().name() + "." + name);
            }
            if (receiver instanceof List<?> rawList) {
                return switch (name) {
                    // Run the matching, checked guest .atto function body.
                    // Its result type is never Future, so a scheduled body is
                    // awaited by the calling source continuation.
                    case "map", "filter", "reduce" -> new TailCallable(this, args ->
                            invokeNativeAttoCollectionMethod(name, rawList, args), false, false);
                    // TypeChecker admits length as a read-only scalar property.
                    // Keep its runtime value identical to the canonical size.
                    case "size", "length" -> (long) rawList.size();
                    case "get" -> (Invokable) args -> {
                        requireOne(args, "List.get");
                        Object index = args.getFirst();
                        return rawList.get(checkedSequenceIndex(index, rawList.size()));
                    };
                    case "get_copy" -> (Invokable) args -> {
                        requireOne(args, "List.get_copy");
                        // Check signed i64 before ANY narrowing to a 32-bit
                        // slot. Unlike legacy get(), a miss is tagged None.
                        // Invalid host values must not be coerced into indices.
                        Object input = args.getFirst();
                        if (!(input instanceof Byte || input instanceof Short
                                || input instanceof Integer || input instanceof Long)) {
                            throw new IllegalArgumentException(
                                    "List.get_copy index must be an integer");
                        }
                        long index = ((Number) input).longValue();
                        if (index < 0 || index >= rawList.size()) {
                            return new OptionValue(false, null);
                        }
                        Object value = rawList.get((int) index);
                        if (!(value instanceof Byte || value instanceof Short
                                || value instanceof Integer || value instanceof Long)) {
                            throw new IllegalArgumentException(
                                    "List.get_copy requires a Copy<int> element");
                        }
                        // Canonical source int is signed i64. Never leak a
                        // host boxed Byte/Short/Integer identity or infer a
                        // smaller scalar type from the list's representation.
                        // Only the immutable scalar VALUE crosses this call;
                        // no interior array pointer or ReadLoan escapes.
                        return new OptionValue(true, ((Number) value).longValue());
                    };
                    case "sort", "sort_desc" -> (Invokable) args -> {
                        requireZero(args, "Array<int>." + name);
                        if (!(rawList instanceof NativeAttoSequence sequence)) {
                            throw new IllegalArgumentException("bounded sort requires native owned Array<int> storage");
                        }
                        sequence.sortSignedI64(name.equals("sort_desc"));
                        return null;
                    };
                    case "appended", "prepended", "updated" -> (Invokable) args -> {
                        List<Object> copy = new ArrayList<>(rawList);
                        if (name.equals("updated")) {
                            requireTwo(args, "List.updated");
                            long index = ((Number) args.getFirst()).longValue();
                            if (index < 0 || index >= copy.size()) {
                                throw new IndexOutOfBoundsException("List.updated index " + index + " out of bounds");
                            }
                            copy.set((int) index, args.get(1));
                        } else {
                            requireOne(args, "List." + name);
                            if (name.equals("appended")) copy.add(args.getFirst()); else copy.add(0, args.getFirst());
                        }
                        return copy;
                    };
                    case "add" -> (Invokable) args -> {
                        requireOne(args, "List.add");
                        @SuppressWarnings("unchecked")
                        List<Object> list = (List<Object>) rawList;
                        list.add(args.getFirst());
                        return null;
                    };
                    case "push" -> (Invokable) args -> {
                        requireOne(args, "Vector.push");
                        @SuppressWarnings("unchecked")
                        List<Object> list = (List<Object>) rawList;
                        list.add(args.getFirst());
                        return null;
                    };
                    case "pop" -> (Invokable) args -> {
                        requireZero(args, "Vector.pop");
                        if (rawList.isEmpty()) return new OptionValue(false, null);
                        @SuppressWarnings("unchecked")
                        List<Object> list = (List<Object>) rawList;
                        return new OptionValue(true, list.remove(list.size() - 1));
                    };
                    case "reserve" -> (Invokable) args -> {
                        requireOne(args, "Vector.reserve");
                        int required = sequenceIndex(args.getFirst());
                        if (required < 0 || required > OresVector.MAX_CAPACITY) {
                            throw new IllegalArgumentException(
                                    "Vector reserve capacity is outside supported range");
                        }
                        if (rawList instanceof OresVector vector) {
                            vector.reserve(required);
                        } else if (rawList instanceof ArrayList<?> array) {
                            array.ensureCapacity(required);
                        } else {
                            throw new IllegalArgumentException(
                                    "collection cannot reserve backing storage");
                        }
                        return null;
                    };
                    case "set" -> (Invokable) args -> {
                        if (args.size() != 2) {
                            throw new IllegalArgumentException(
                                    "List.set expects exactly 2 argument(s)");
                        }
                        Object index = args.getFirst();
                        @SuppressWarnings("unchecked")
                        List<Object> list = (List<Object>) rawList;
                        list.set(checkedSequenceIndex(index, list.size()), args.get(1));
                        return null;
                    };
                    case "utf8_string" -> (Invokable) args -> {
                        requireZero(args, "List<int>.utf8_string");
                        final int size = rawList.size();
                        if (size > 131072) {
                            throw new IllegalArgumentException("UTF-8 snapshot exceeds 131072 byte limit");
                        }
                        byte[] bytes = new byte[size];
                        for (int index = 0; index < size; index++) {
                            Object value = rawList.get(index);
                            if (!(value instanceof Number number)
                                    || !isIntegral(number)
                                    || number.longValue() < 0 || number.longValue() > 255) {
                                throw new IllegalArgumentException(
                                        "List<int>.utf8_string bytes must be integers in 0..255");
                            }
                            bytes[index] = (byte) number.intValue();
                        }
                        return dev.oreslang.runtime.Utf8StringAbi.decode(bytes, size);
                    };
                    default -> throw new IllegalArgumentException(
                            "unknown List member " + name);
                };
            }
            if (receiver instanceof OresKeyedMap<?, ?> guestMap) {
                // Explicit scalar Map operations only: this never exports a
                // host Map, iterator, transport lease or mutable backing view.
                return switch (name) {
                    case "size" -> (long) guestMap.size();
                    case "set", "put" -> (Invokable) args -> {
                        if (args.size() != 2) {
                            throw new IllegalArgumentException(
                                    "Map." + name + " expects exactly 2 arguments");
                        }
                        @SuppressWarnings("unchecked")
                        OresKeyedMap<Object, Object> typed =
                                (OresKeyedMap<Object, Object>) guestMap;
                        // Exactly the same synchronized, fail-atomic storage
                        // mutation used by Map indexed assignment.
                        Object previous = typed.put(args.get(0), args.get(1));
                        return name.equals("put")
                                ? new OptionValue(previous != null, previous)
                                : null;
                    };
                    case "delete" -> (Invokable) args -> {
                        requireOne(args, "Map.delete");
                        return guestMap.take(args.getFirst()).present();
                    };
                    case "get_optional" -> (Invokable) args -> {
                        requireOne(args, "Map.get_optional");
                        // Atomic lookup: no contains/get interleaving on shared maps.
                        OresKeyedMap.Lookup<?> found = guestMap.lookup(args.getFirst());
                        return new OptionValue(found.present(), found.value());
                    };
                    default -> throw new IllegalArgumentException(
                            "guest Map member '" + name
                                    + "' is not admitted before typed ownership lowering");
                };
            }
            if (receiver instanceof Map<?, ?> map) {
                if (!map.containsKey(name)) throw new IllegalArgumentException("unknown struct/map member " + name);
                Object value = map.get(name);
                if (value == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "explicit struct field '" + name + "' is read before initialization");
                }
                return value;
            }
            InteropLibrary foreign = InteropLibrary.getUncached(receiver);
            if (foreign.hasMembers(receiver)) {
                context.requireCapability(IsolatePolicy.Capability.JAVA_INTEROP,
                        "Java host object member " + name);
                return hostMember(receiver, "host object", name);
            }
            throw new IllegalArgumentException("cannot access member '" + name + "' on " + receiver);
        }

        private Object hostMember(Object receiver, String ownerName, String name) {
            InteropLibrary interop = InteropLibrary.getUncached(receiver);
            if (interop.isMemberInvocable(receiver, name)) {
                return (Invokable) args -> {
                    context.requireCapability(
                            IsolatePolicy.Capability.JAVA_INTEROP,
                            "Java host member " + ownerName + "." + name);
                    return invokeHostMember(receiver, name, args);
                };
            }
            if (interop.isMemberReadable(receiver, name)) {
                try {
                    return normalizeHostResult(interop.readMember(receiver, name));
                } catch (Exception failure) {
                    throw hostInteropError("read Java member " + ownerName + "." + name, failure);
                }
            }
            throw new IllegalArgumentException(
                    "Java member is not exported by HostAccess: " + ownerName + "." + name);
        }

        private Object invokeHostMember(Object receiver, String name, List<Object> args) {
            try {
                Object[] unwrapped = args.stream().map(this::unwrapHostArgument).toArray();
                Object result = InteropLibrary.getUncached(receiver).invokeMember(receiver, name, unwrapped);
                return normalizeHostResult(result);
            } catch (Exception failure) {
                throw hostInteropError("invoke Java member " + name, failure);
            }
        }

        private Object instantiateHost(HostClassFacade hostClass, List<Object> args) {
            InteropLibrary interop = InteropLibrary.getUncached(hostClass.symbol());
            if (!interop.isInstantiable(hostClass.symbol())) {
                throw new IllegalArgumentException(
                        "allowlisted Java host class is not constructible: " + hostClass.className());
            }
            try {
                Object[] unwrapped = args.stream().map(this::unwrapHostArgument).toArray();
                Object value = interop.instantiate(hostClass.symbol(), unwrapped);
                return new HostObjectFacade(value);
            } catch (Exception failure) {
                throw hostInteropError("construct Java host class " + hostClass.className(), failure);
            }
        }

        private Object normalizeHostResult(Object value) {
            value = context.unwrapHostRuntimeValue(value);
            if (value == null) return new OptionValue(false, null);
            if (value instanceof ChannelRuntime.Channel<?>) return value;
            if (value instanceof CompletionStage<?> stage) {
                return OresFuture.from(stage);
            }
            if (value instanceof String text) {
                // A JVM String can contain unpaired UTF-16 surrogates. Do not
                // admit such host values as Oreslang Unicode strings.
                Utf8StringAbi.encode(text);
                return text;
            }
            if (value instanceof Number || value instanceof Boolean
                    || value instanceof Character || value instanceof OresFuture<?>) {
                return value;
            }
            return new HostObjectFacade(value);
        }

        private Object unwrapHostArgument(Object value) {
            if (value instanceof HostObjectFacade host) return host.value();
            if (value instanceof String text) {
                Utf8StringAbi.encode(text);
                return text;
            }
            if (value instanceof Map<?, ?> map) {
                // Never hand Java a mutable alias to anonymous struct storage.
                // A host call may observe the snapshot, but cannot add/remove
                // fields behind the compiler's closed-shape invariant.
                LinkedHashMap<Object, Object> snapshot = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getValue() == UNINITIALIZED_FIELD) {
                        throw new IllegalArgumentException(
                                "cannot pass a partially initialized explicit struct to Java interop");
                    }
                    snapshot.put(entry.getKey(), entry.getValue());
                }
                return context.asGuestHostValue(java.util.Collections.unmodifiableMap(snapshot));
            }
            return value;
        }

        private RuntimeException hostInteropError(String operation, Exception failure) {
            return new IllegalArgumentException(operation + " failed: " + failure.getMessage(), failure);
        }

        private boolean requireSumCallback(List<Object> args, String operation) {
            requireOne(args, operation);
            if (!(args.getFirst() instanceof Invokable)) {
                throw new IllegalArgumentException(operation + " requires a callable");
            }
            return true;
        }

        private Object sumCallback(List<Object> args, String operation, Object... values) {
            requireSumCallback(args, operation);
            return invoke(invokableInvocation((Invokable) args.getFirst(), List.of(values)));
        }

        private Object unwrapOptionAtDepth(OptionValue option, int depth) {
            Object current = option;
            for (int level = 0; level < depth; level++) {
                if (!(current instanceof OptionValue layer)) {
                    throw new IllegalStateException(
                            "Option.unwrap_all runtime value violates checked nesting depth");
                }
                if (!layer.present()) {
                    throw new OresPanic("called Option::unwrap_all() on a None value");
                }
                current = layer.value();
            }
            // The checked leaf is returned intact, even when its runtime
            // representation happens to be another OptionValue.
            return current;
        }

        private Object optionMember(OptionValue option, String name) {
            return switch (name) {
                case "is_some" -> (Invokable) args -> { requireZero(args, "Option.is_some"); return option.present(); };
                case "is_none" -> (Invokable) args -> { requireZero(args, "Option.is_none"); return !option.present(); };
                case "unwrap" -> (Invokable) args -> {
                    requireZero(args, "Option.unwrap");
                    if (!option.present()) throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                            dev.oreslang.runtime.GuestErrorValue.optionUnwrap());
                    return option.value();
                };
                case "unwrap_all" -> (Invokable) args -> {
                    requireZero(args, "Option.unwrap_all");
                    throw new IllegalStateException(
                            "Option.unwrap_all requires a statically checked direct invocation");
                };
                case "flatten" -> (Invokable) args -> {
                    requireZero(args, "Option.flatten");
                    if (!option.present()) return option;
                    if (!(option.value() instanceof OptionValue nested)) {
                        throw new IllegalArgumentException(
                                "Option.flatten requires an inner Option value");
                    }
                    return nested;
                };
                case "unwrap_safe" -> (Invokable) args -> {
                    requireZero(args, "Option.unwrap_safe");
                    return option.present()
                            ? new ResultValue(true, option.value())
                            : new ResultValue(false, new OptionUnwrapError("None"));
                };
                case "expect" -> (Invokable) args -> {
                    String message = requireStringArg(args, "Option.expect");
                    if (!option.present()) throw new OresPanic(message);
                    return option.value();
                };
                case "unwrap_or" -> (Invokable) args -> {
                    requireOne(args, "Option.unwrap_or");
                    return option.present() ? option.value() : args.getFirst();
                };
                case "unwrap_or_else" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.unwrap_or_else");
                    return option.present() ? option.value()
                            : sumCallback(args, "Option.unwrap_or_else");
                };
                case "or_else" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.or_else");
                    if (option.present()) return option;
                    Object fallback = sumCallback(args, "Option.or_else");
                    if (!(fallback instanceof OptionValue)) {
                        throw new IllegalArgumentException("Option.or_else callback must return Option");
                    }
                    return fallback;
                };
                case "ok_or" -> (Invokable) args -> {
                    requireOne(args, "Option.ok_or");
                    return option.present()
                            ? new ResultValue(true, option.value())
                            : new ResultValue(false, args.getFirst());
                };
                case "map" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.map");
                    return option.present()
                            ? new OptionValue(true, sumCallback(args, "Option.map", option.value()))
                            : option;
                };
                case "and_then" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.and_then");
                    if (!option.present()) return option;
                    Object mapped = sumCallback(args, "Option.and_then", option.value());
                    if (!(mapped instanceof OptionValue)) {
                        throw new IllegalArgumentException("Option.and_then callback must return Option");
                    }
                    return mapped;
                };
                case "filter" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.filter");
                    if (!option.present()) return option;
                    Object keep = sumCallback(args, "Option.filter", option.value());
                    if (!(keep instanceof Boolean value)) {
                        throw new IllegalArgumentException("Option.filter callback must return bool");
                    }
                    return value ? option : new OptionValue(false, null);
                };
                case "ok_or_else" -> (Invokable) args -> {
                    requireSumCallback(args, "Option.ok_or_else");
                    return option.present()
                            ? new ResultValue(true, option.value())
                            : new ResultValue(false, sumCallback(args, "Option.ok_or_else"));
                };
                case "transpose" -> (Invokable) args -> {
                    requireZero(args, "Option.transpose");
                    if (!option.present()) return new ResultValue(true, option);
                    if (!(option.value() instanceof ResultValue inner)) {
                        throw new IllegalArgumentException("Option.transpose requires Option<Result<T,E>>");
                    }
                    return inner.ok()
                            ? new ResultValue(true, new OptionValue(true, inner.value()))
                            : new ResultValue(false, inner.value());
                };
                default -> throw new IllegalArgumentException("unknown Option member " + name);
            };
        }

        private Object resultMember(ResultValue result, String name) {
            return switch (name) {
                case "is_ok" -> (Invokable) args -> { requireZero(args, "Result.is_ok"); return result.ok(); };
                case "is_err" -> (Invokable) args -> { requireZero(args, "Result.is_err"); return !result.ok(); };
                case "unwrap" -> (Invokable) args -> {
                    requireZero(args, "Result.unwrap");
                    if (!result.ok()) {
                        throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                dev.oreslang.runtime.GuestErrorValue.resultUnwrap(result.value()));
                    }
                    return result.value();
                };
                case "unwrap_safe" -> (Invokable) args -> {
                    requireZero(args, "Result.unwrap_safe");
                    return result;
                };
                case "expect" -> (Invokable) args -> {
                    String message = requireStringArg(args, "Result.expect");
                    if (!result.ok()) throw new OresPanic(message + ": " + display(result.value()));
                    return result.value();
                };
                case "unwrap_or" -> (Invokable) args -> {
                    requireOne(args, "Result.unwrap_or");
                    return result.ok() ? result.value() : args.getFirst();
                };
                case "unwrap_or_else" -> (Invokable) args -> {
                    requireSumCallback(args, "Result.unwrap_or_else");
                    return result.ok() ? result.value()
                            : sumCallback(args, "Result.unwrap_or_else", result.value());
                };
                case "map" -> (Invokable) args -> {
                    requireSumCallback(args, "Result.map");
                    return result.ok()
                            ? new ResultValue(true, sumCallback(args, "Result.map", result.value()))
                            : result;
                };
                case "map_err" -> (Invokable) args -> {
                    requireSumCallback(args, "Result.map_err");
                    return result.ok()
                            ? result
                            : new ResultValue(false, sumCallback(args, "Result.map_err", result.value()));
                };
                case "and_then" -> (Invokable) args -> {
                    requireSumCallback(args, "Result.and_then");
                    if (!result.ok()) return result;
                    Object mapped = sumCallback(args, "Result.and_then", result.value());
                    if (!(mapped instanceof ResultValue)) {
                        throw new IllegalArgumentException("Result.and_then callback must return Result");
                    }
                    return mapped;
                };
                case "or_else" -> (Invokable) args -> {
                    requireSumCallback(args, "Result.or_else");
                    if (result.ok()) return result;
                    Object mapped = sumCallback(args, "Result.or_else", result.value());
                    if (!(mapped instanceof ResultValue)) {
                        throw new IllegalArgumentException("Result.or_else callback must return Result");
                    }
                    return mapped;
                };
                case "ok" -> (Invokable) args -> {
                    requireZero(args, "Result.ok");
                    return result.ok()
                            ? new OptionValue(true, result.value()) : new OptionValue(false, null);
                };
                case "transpose" -> (Invokable) args -> {
                    requireZero(args, "Result.transpose");
                    // Result<Option<T>,E> -> Option<Result<T,E>>.
                    // An Err remains present in the Option; only Ok(None) is absent.
                    if (!result.ok()) return new OptionValue(true, result);
                    if (!(result.value() instanceof OptionValue inner)) {
                        throw new IllegalStateException(
                                "Result.transpose requires a statically checked Option payload");
                    }
                    return inner.present()
                            ? new OptionValue(true, new ResultValue(true, inner.value()))
                            : new OptionValue(false, null);
                };
                case "flatten" -> (Invokable) args -> {
                    requireZero(args, "Result.flatten");
                    // Result<Result<T,E>,E> -> Result<T,E>; never cross or erase E.
                    if (!result.ok()) return result;
                    if (!(result.value() instanceof ResultValue inner)) {
                        throw new IllegalStateException(
                                "Result.flatten requires a statically checked Result payload");
                    }
                    return inner;
                };
                default -> throw new IllegalArgumentException("unknown Result member " + name);
            };
        }

        private static long atomicArgument(List<Object> args, int index, String operation) {
            Object value = args.get(index);
            if (!(value instanceof Long number)) {
                throw new IllegalArgumentException(operation + " expects signed int arguments");
            }
            return number;
        }

        private Object atomicMember(AtomicI64Cell cell, String name) {
            return switch (name) {
                case "load" -> (Invokable) args -> {
                    requireZero(args, "Atomic.load");
                    return cell.load();
                };
                case "store" -> (Invokable) args -> {
                    requireOne(args, "Atomic.store");
                    cell.store(atomicArgument(args, 0, "Atomic.store"));
                    return null;
                };
                case "swap" -> (Invokable) args -> {
                    requireOne(args, "Atomic.swap");
                    return cell.swap(atomicArgument(args, 0, "Atomic.swap"));
                };
                case "fetch_add" -> (Invokable) args -> {
                    requireOne(args, "Atomic.fetch_add");
                    return cell.fetch_add(atomicArgument(args, 0, "Atomic.fetch_add"));
                };
                case "fetch_sub" -> (Invokable) args -> {
                    requireOne(args, "Atomic.fetch_sub");
                    return cell.fetch_sub(atomicArgument(args, 0, "Atomic.fetch_sub"));
                };
                case "fetch_and" -> (Invokable) args -> {
                    requireOne(args, "Atomic.fetch_and");
                    return cell.fetch_and(atomicArgument(args, 0, "Atomic.fetch_and"));
                };
                case "fetch_or" -> (Invokable) args -> {
                    requireOne(args, "Atomic.fetch_or");
                    return cell.fetch_or(atomicArgument(args, 0, "Atomic.fetch_or"));
                };
                case "fetch_xor" -> (Invokable) args -> {
                    requireOne(args, "Atomic.fetch_xor");
                    return cell.fetch_xor(atomicArgument(args, 0, "Atomic.fetch_xor"));
                };
                case "compare_exchange" -> (Invokable) args -> {
                    requireTwo(args, "Atomic.compare_exchange");
                    return cell.compare_exchange(
                            atomicArgument(args, 0, "Atomic.compare_exchange"),
                            atomicArgument(args, 1, "Atomic.compare_exchange"));
                };
                default -> throw new IllegalArgumentException("unknown Atomic member " + name);
            };
        }

        private static long shardedCounterInteger(Object value, String argument) {
            if (value instanceof Long number) return number;
            throw new IllegalArgumentException("ShardedCounter " + argument + " must be int");
        }

        private Object shardedCounterMember(GuestShardedCounter guest, String name) {
            ShardedCounter counter = guest.counter();
            String operation = "ShardedCounter." + name;
            return switch (name) {
                case "add" -> (Invokable) args -> {
                    requireOne(args, operation);
                    guest.requireAccess(context, operation);
                    Object delta = args.getFirst();
                    if (counter.floatingPoint()) {
                        if (delta instanceof Double || delta instanceof Long) {
                            counter.addDouble(((Number) delta).doubleValue());
                        } else {
                            throw new IllegalArgumentException("ShardedCounter delta must be float");
                        }
                    } else {
                        counter.addLong(shardedCounterInteger(delta, "delta"));
                    }
                    return null;
                };
                case "value" -> (Invokable) args -> {
                    requireZero(args, operation);
                    guest.requireAccess(context, operation);
                    if (counter.floatingPoint()) return counter.doubleValue();
                    return counter.longValue();
                };
                case "set_parallelism" -> (Invokable) args -> {
                    requireOne(args, operation);
                    guest.requireAccess(context, operation);
                    counter.setParallelism(shardedCounterInteger(args.getFirst(), "parallelism"));
                    return null;
                };
                default -> throw new IllegalArgumentException("unknown ShardedCounter member '" + name + "'");
            };
        }

        @SuppressWarnings("unchecked")
        private Object mutexMember(OresMutex.Lock<?> rawLock, String name) {
            if (rawLock instanceof OresMutex.Shared<?>) {
                context.requireCapability(IsolatePolicy.Capability.SHARED_MEMORY, "SharedMutex." + name);
            }
            OresMutex.Lock<Object> lock = (OresMutex.Lock<Object>) rawLock;
            return switch (name) {
                case "lock" -> (Invokable) args -> { requireZero(args, "Mutex.lock"); return lock.lock(); };
                case "try_lock" -> (Invokable) args -> {
                    requireZero(args, "Mutex.try_lock");
                    var guard = lock.tryLock();
                    return guard.isPresent() ? new OptionValue(true, guard.get()) : new OptionValue(false, null);
                };
                case "lock_async" -> (Invokable) args -> { requireZero(args, "Mutex.lock_async"); return lock.lockAsync(); };
                case "with_lock" -> (Invokable) args -> {
                    requireOne(args, "Mutex.with_lock");
                    if (!(args.getFirst() instanceof Invokable callback)) {
                        throw new IllegalArgumentException("Mutex.with_lock expects a one-argument lambda/function");
                    }
                    return lock.withLock(value -> {
                        Object result = invoke(invokableInvocation(callback, List.of(value)));
                        if (result != null) {
                            throw new IllegalArgumentException(
                                    "Mutex.with_lock callback must return void");
                        }
                        return null;
                    });
                };
                case "is_poisoned" -> (Invokable) args -> { requireZero(args, "Mutex.is_poisoned"); return lock.isPoisoned(); };
                case "recover" -> {
                    if (!(lock instanceof OresMutex.Shared<?> sharedRaw)) {
                        throw new IllegalArgumentException("recover is only available on SharedMutex<T>");
                    }
                    OresMutex.Shared<Object> shared = (OresMutex.Shared<Object>) sharedRaw;
                    yield (Invokable) args -> {
                        requireOne(args, "SharedMutex.recover");
                        if (!(args.getFirst() instanceof Invokable callback)) {
                            throw new IllegalArgumentException("SharedMutex.recover expects a one-argument lambda/function");
                        }
                        return shared.recover(value -> {
                            Object result = invoke(invokableInvocation(callback, List.of(value)));
                            if (result != null) {
                                throw new IllegalArgumentException(
                                        "SharedMutex.recover callback must return void");
                            }
                            return null;
                        });
                    };
                }
                default -> throw new IllegalArgumentException("unknown mutex member " + name);
            };
        }

        private Invocation prepareBoundMethodInvocation(OresObject receiver, String name, List<Object> args, Ast.ClassDecl accessClass) {
            CallableSelector selector = CallableSelector.instance(name, args.size());
            Ast.MethodDecl method = findMethod(receiver.klass, selector);
            if (method == null) throw new IllegalArgumentException("no method " + receiver.klass.name() + "." + name + " with arity " + args.size());
            requireClassMemberVisible(method.visibility(), declaringClass(method), accessClass, "method", name);
            if (!method.genericParameters().isEmpty()) throw new IllegalArgumentException("generic method values require direct-call specialization");
            return methodInvocation(receiver, method, args);
        }

        private Invocation prepareStaticValueInvocation(Ast.ClassDecl klass, String name, List<Object> args, Ast.ClassDecl accessClass) {
            CallableSelector selector = CallableSelector.staticFunction(name, args.size());
            Ast.MethodDecl fn = findStaticFunction(klass, selector);
            if (fn == null) throw new IllegalArgumentException("no static function " + klass.name() + "." + name + " with arity " + args.size());
            requireClassMemberVisible(fn.visibility(), declaringClass(fn), accessClass, "static function", name);
            if (!fn.genericParameters().isEmpty()) throw new IllegalArgumentException("generic static function values require direct-call specialization");
            return staticFunctionInvocation(fn, args);
        }

        private Object callStaticFunction(Ast.ClassDecl klass, Ast.MethodDecl fn, List<?> args) {
            if (!fn.isStatic()) throw new IllegalArgumentException("not a static class function: " + klass.name() + "." + fn.name());
            return invoke(staticFunctionInvocation(fn, args));
        }

        private Object callStaticFunctionRaw(Ast.MethodDecl fn, List<?> args) {
            if (!fn.isStatic()) {
                throw new IllegalArgumentException(
                        "not a static class function: " + fn.name());
            }
            if (args.size() != fn.arity()) {
                throw new IllegalArgumentException(
                        "static function " + fn.name() + " arity mismatch");
            }
            if (fn.async() || methodContainsPotentialSuspension(fn)) {
                OresFuture<Object> future =
                        startSourceMethodTask(
                                fn,
                                null,
                                fn.async()
                                        ? detachAsyncArguments(args, fn.parameters())
                                        : args);
                if (!fn.async() && fn.returnType().name().equals("Future")) {
                    return chainFuture(future, values -> values.getFirst(), true, false);
                }
                return returnSourceTaskResult(future, fn.async());
            }
            return callStaticFunctionBodyRaw(fn, args);
        }

        private Object callStaticFunctionBodyRaw(Ast.MethodDecl fn, List<?> args) {
            Env env = new Env(null, false, declaringClass(fn));
            bindSyncReadonlyShapeArguments(env, fn.parameters(), args, "static function " + fn.name());
            try {
                executeBlock(fn.body(), env);
                return null;
            } catch (TailCallSignal signal) {
                return new TailCall(signal.invocation);
            } catch (ReturnSignal signal) {
                return shapeReturnedValue(fn.returnType(), signal.value, "static function " + fn.name());
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException("loop control cannot cross a static function boundary", signal);
            } finally {
                env.revokeReadonlyShapeLoans();
            }
        }

        /**
         * Go-style method value: method code remains shared in the class method
         * table.  Extraction materializes only the receiver identity plus the
         * statically known method-name family; callback arity selects the same
         * closed-world CallableSelector slot used by direct calls.
         *
         * <p>Direct receiver.method(...) calls bypass this object entirely, so
         * ordinary method invocation has no bound-method allocation.  An AOT
         * backend may lower a non-escaping value to a register/stack "fat
         * pointer" (receiver + resolved slot) instead of heap allocating it.
         */
        /**
         * First-class static callable counterpart to BoundMethod.  No receiver
         * is captured; only the owning class and shared static slot family are
         * retained.  Invocation arity selects the closed-world static selector.
         */
        private static final class StaticFunctionValue implements Invokable {
            private final Evaluator owner;
            private final Ast.ClassDecl klass;
            private final String functionName;
            private final Ast.ClassDecl accessClass;

            private StaticFunctionValue(Evaluator owner, Ast.ClassDecl klass, String functionName, Ast.ClassDecl accessClass) {
                this.owner = owner;
                this.klass = klass;
                this.functionName = functionName;
                this.accessClass = accessClass;
            }

            @Override public Object call(List<Object> arguments) {
                return owner.invoke(owner.prepareStaticValueInvocation(klass, functionName, arguments, accessClass));
            }
        }

        private static final class BoundMethod implements Invokable {
            private final OresObject receiver;
            private final String methodName;
            private final Ast.ClassDecl accessClass;

            private BoundMethod(OresObject receiver, String methodName, Ast.ClassDecl accessClass) {
                this.receiver = receiver;
                this.methodName = methodName;
                this.accessClass = accessClass;
            }

            @Override public Object call(List<Object> arguments) {
                return receiver.owner.invoke(receiver.owner.prepareBoundMethodInvocation(receiver, methodName, arguments, accessClass));
            }
        }

        /**
         * Resolve a checked class import by its exact binding, or an explicitly
         * imported module's public class. A dotted constructor type is NOT a
         * local class name and must never fall through to an unrelated class
         * in the current unit or another imported module.
         *
         * Qualified resolution deliberately permits one imported module
         * boundary only: this does not invent new nested namespace aliases,
         * turn type-only imports into runtime values, or bypass visibility.
         */
        private ClassFacade importedConstructibleClass(String name) {
            Object direct = importedValue(name);
            if (direct instanceof ClassFacade klass) return klass;

            int separator = name.indexOf('.');
            if (separator <= 0 || separator != name.lastIndexOf('.')
                    || separator == name.length() - 1) {
                return null;
            }
            String binding = name.substring(0, separator);
            String className = name.substring(separator + 1);
            Object namespace = importedValue(binding);
            Object exported;
            if (namespace instanceof ModuleFacade module) {
                // moduleMember enforces public export visibility by declaration
                // identity inside the owning (already linked) code unit.
                exported = module.owner().moduleMember(module.module(), className);
            } else if (namespace instanceof ImportedNamespace star
                    && star.kind() == Ast.ImportKind.ALL) {
                exported = star.owner().exportValue(Ast.ImportKind.ALL, className);
            } else {
                return null;
            }
            return exported instanceof ClassFacade klass ? klass : null;
        }

        private Object importedValue(String name) {
            ImportedBinding direct = namedImports.get(name);
            if (direct != null) {
                return importedTarget(direct.declaration())
                        .exportValue(direct.declaration().kind(), direct.sourceName());
            }
            Ast.ImportDecl namespace = namespaceImports.get(name);
            if (namespace != null) return new ImportedNamespace(importedTarget(namespace), namespace.kind());
            return Env.MISSING;
        }

        private Evaluator importedTarget(Ast.ImportDecl imported) {
            String targetId = resolveImportUnitId(imported.path());
            Object target = context.linkedCodeUnit(targetId);
            if (!(target instanceof Evaluator evaluator)) {
                throw new IllegalStateException(
                        "import target '" + imported.path() + "' for '" + codeUnitId
                                + "' is not linked yet; all members of an import cycle must be linked before init");
            }
            return evaluator;
        }

        private String resolveImportUnitId(String rawPath) {
            String hostResolved = context.resolvedLinkedImport(codeUnitId, rawPath);

            // Runtime defense in depth: even a direct or legacy single-unit
            // evaluation must not resolve compiler-owned std/core/alloc names
            // through ambient files, package roots or an attacker-selected
            // linked source ID. The authenticated loader must bind them to
            // exactly the compiler's closed registry identity.
            String expectedBuiltin =
                    CoreLibrarySources.requiredRegisteredBuiltinUnitId(rawPath);
            if (expectedBuiltin != null) {
                if (hostResolved == null) {
                    throw new SecurityException(
                            "compiler-owned import has no linked registered source: " + rawPath);
                }
                if (!expectedBuiltin.equals(normalizeUnitId(hostResolved))) {
                    throw new SecurityException(
                            "compiler-owned import identity mismatch: " + rawPath);
                }
                return expectedBuiltin;
            }
            if (hostResolved != null) return hostResolved;

            String raw = rawPath.replace('\\', '/');
            Path parent = Path.of(codeUnitId).getParent();
            Path candidatePath = raw.startsWith(".")
                    ? (parent == null ? Path.of(raw) : parent.resolve(raw)).normalize()
                    : Path.of(raw).normalize();
            return ImportRules.selectSourceUnit(codeUnitId, normalizeUnitId(candidatePath.toString()),
                    context::hasLinkedCodeUnit);
        }

        /**
         * A public declaration inside a private module is not a cross-unit
         * export. Use the exact checked AST declaration identity so an
         * unrelated equal-named public declaration cannot confer authority.
         */
        private boolean isPubliclyExportableDeclaration(Ast.Decl declaration) {
            for (Ast.ModuleDecl ownerModule : program.modules()) {
                if (!ownerModule.name().equals(Parser.ROOT_MODULE)
                        && ownerModule.visibility() != Ast.Visibility.PUBLIC) continue;
                for (Ast.Decl member : ownerModule.declarations()) {
                    if (member == declaration) return true;
                }
            }
            return false;
        }

        /** The {@code export pub <kind> name from ...} binding of this unit, or null. */
        private ImportedBinding reexport(Ast.ImportKind kind, String name) {
            ImportedBinding bound = namedImports.get(ImportRules.REEXPORT_PREFIX + name);
            return bound != null && (kind == Ast.ImportKind.ALL || kind == bound.declaration().kind())
                    ? bound : null;
        }

        private Invocation prepareImportedInvocation(Ast.ImportKind kind, String name, List<Object> args) {
            ImportedBinding reexported = reexport(kind, name);
            if (reexported != null && reexported.declaration().kind() == Ast.ImportKind.FUNCTION) {
                return importedTarget(reexported.declaration()).prepareImportedInvocation(
                        Ast.ImportKind.FUNCTION, reexported.sourceName(), args);
            }
            Ast.FunctionDecl fn = findFunction(name, args.size());
            if (fn == null || fn.visibility() != Ast.Visibility.PUBLIC
                    || !isPubliclyExportableDeclaration(fn)) {
                throw new IllegalArgumentException("code unit '" + codeUnitId
                        + "' does not export callable '" + name + "'");
            }
            if (kind == Ast.ImportKind.FUNCTION) {
                if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException("import fnc requires a reifiable non-actor fnc; '" + name
                            + "' is direct-call-only or actor-scheduled");
                }
                if (!fn.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "import fnc requires a reifiable non-generic fnc; '" + name
                                    + "' requires direct-call specialization");
                }
                return functionInvocation(fn, args);
            }
            if (kind == Ast.ImportKind.ALL) {
                return functionInvocation(fn, args);
            }
            throw new IllegalArgumentException("import namespace kind " + kind
                    + " does not expose direct callable '" + name + "'");
        }

        private Object invokeImportedCallable(Ast.ImportKind kind, String name, List<Object> args) {
            return invoke(prepareImportedInvocation(kind, name, args));
        }

        private Object exportValue(Ast.ImportKind kind, String name) {
            ImportedBinding reexported = reexport(kind, name);
            if (reexported != null) {
                return importedTarget(reexported.declaration())
                        .exportValue(reexported.declaration().kind(), reexported.sourceName());
            }
            return switch (kind) {
                case FUNCTION -> {
                    Ast.FunctionDecl fn = findSingleFunction(name);
                    if (fn == null || fn.visibility() != Ast.Visibility.PUBLIC
                            || !isPubliclyExportableDeclaration(fn)) {
                        throw new IllegalArgumentException("code unit '" + codeUnitId + "' does not export function '" + name + "'");
                    }
                    if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException("import fnc requires a reifiable non-actor fnc; '" + name
                                + "' is direct-call-only or actor-scheduled");
                    }
                    if (!fn.genericParameters().isEmpty()) {
                        throw new IllegalArgumentException(
                                "generic fnc '" + name
                                        + "' must be specialized by a direct call; "
                                        + "polymorphic function values are not supported yet");
                    }
                    yield namedFunctionValue(fn);
                }
                case CLASS -> {
                    Ast.ClassDecl klass = findClass(name);
                    if (klass == null
                            || klass.actorKind() != Ast.ActorKind.NONE
                            || klass.visibility() != Ast.Visibility.PUBLIC
                            || !isPubliclyExportableDeclaration(klass)) {
                        throw new IllegalArgumentException(
                                "code unit '" + codeUnitId
                                        + "' does not export public ordinary class '" + name + "'");
                    }
                    yield new ClassFacade(this, klass);
                }
                case ACTOR, INTERFACE, CONTRACT, TRAIT, STRUCT, TYPE, TYPES ->
                        throw new IllegalArgumentException(
                                "import " + kind.name().toLowerCase()
                                        + " is a type-only selector and cannot be evaluated as a runtime value");
                case MODULE -> {
                    Ast.ModuleDecl module = modules.get(name);
                    if (module == null || module.name().equals(Parser.ROOT_MODULE)
                            || module.visibility() != Ast.Visibility.PUBLIC) {
                        throw new IllegalArgumentException(
                                "code unit '" + codeUnitId + "' does not export public module '" + name + "'");
                    }
                    yield new ModuleFacade(this, module);
                }
                case ALL -> exportAny(name);
            };
        }

        private Object exportAny(String name) {
            Ast.ModuleDecl module = modules.get(name);
            if (module != null && !module.name().equals(Parser.ROOT_MODULE)) {
                if (module.visibility() != Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "code unit '" + codeUnitId + "' does not export public module '" + name + "'");
                }
                return new ModuleFacade(this, module);
            }
            Ast.ClassDecl klass = findClass(name);
            if (klass != null && klass.visibility() == Ast.Visibility.PUBLIC
                    && isPubliclyExportableDeclaration(klass)) {
                return new ClassFacade(this, klass);
            }
            Ast.FunctionDecl fn = findSingleFunction(name);
            if (fn != null && fn.visibility() == Ast.Visibility.PUBLIC
                    && isPubliclyExportableDeclaration(fn)) {
                if (fn.kind() == Ast.CallableKind.ROUTINE) {
                    throw new IllegalArgumentException(
                            "routine '" + name
                                    + "' is direct-call-only and cannot be extracted through a wildcard import namespace");
                }
                if (fn.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "actor callable '" + name
                                    + "' is scheduler-dispatched and cannot be extracted as a first-class callable value");
                }
                if (!fn.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "generic fnc '" + name
                                    + "' must be specialized by a direct call; "
                                    + "polymorphic function values are not supported yet");
                }
                return namedFunctionValue(fn);
            }
            for (Ast.ModuleDecl candidate : program.modules()) {
                if (!candidate.name().equals(Parser.ROOT_MODULE)
                        && candidate.visibility() != Ast.Visibility.PUBLIC) continue;
                for (Ast.Decl decl : candidate.declarations()) {
                    if (decl instanceof Ast.FieldDecl field
                            && field.visibility() == Ast.Visibility.PUBLIC
                            && field.name().equals(name)) {
                        if (field.initializer() == null) throw new IllegalArgumentException("exported binding has no initializer: " + name);
                        return eval(field.initializer(), new Env(null));
                    }
                }
            }
            throw new IllegalArgumentException("code unit '" + codeUnitId + "' does not export '" + name + "'");
        }

        private OresObject instantiate(
                Ast.ClassDecl klass,
                List<Object> args,
                boolean externalConstruction) {
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalStateException("actor '" + klass.name()
                        + "' cannot be constructed with new; actor state must be initialized inside ActorRuntime");
            }
            if (externalConstruction && klass.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException(
                        "class '" + klass.name() + "' is private and cannot be constructed outside its file/module");
            }

            Ast.ConstructorDecl constructor = klass.constructor();
            if (constructor == null) {
                // Compatibility path for classes authored before explicit
                // constructor syntax: positional fields form a synthesized
                // constructor whose visibility follows the class.
                List<Ast.FieldDecl> classFields = effectiveFields(klass, classVisitSet());
                if (args.size() > classFields.size()) {
                    throw new IllegalArgumentException(
                            "too many constructor arguments for " + klass.name());
                }
                LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
                OresObject object = new OresObject(this, klass, fields);
                for (int i = 0; i < classFields.size(); i++) {
                    Ast.FieldDecl field = classFields.get(i);
                    Object value;
                    if (i < args.size()) {
                        // Runtime defense in depth: reject fixed-slot injection
                        // even if this path is reached through a linked program
                        // or an AST that skipped the static type checker.
                        if (field.initializer() != null
                                && field.bindingKind() != Ast.BindingKind.LET) {
                            throw new IllegalArgumentException(
                                    "positional construction cannot override initialized final class field '"
                                            + klass.name() + "." + field.name() + "'");
                        }
                        value = args.get(i);
                    } else if (field.initializer() != null) {
                        OwnedField owned = findField(klass, field.name(), classVisitSet());
                        Ast.ClassDecl fieldOwner = owned == null ? klass : owned.owner();
                        // The object must remain unobservable while fields
                        // are being initialized. Static analysis never binds
                        // self in field initializer scope; the runtime must
                        // enforce that same boundary for linked/unchecked code.
                        Env initializerEnv = new Env(null, false, fieldOwner);
                        value = eval(field.initializer(), initializerEnv);
                    } else {
                        throw new IllegalArgumentException(
                                "missing constructor field " + klass.name() + "." + field.name());
                    }
                    fields.put(field.name(), value);
                }
                return object;
            }

            if (externalConstruction && constructor.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException(
                        "constructor for class '" + klass.name()
                                + "' is private to its declaring module");
            }
            if (args.size() != constructor.arity()) {
                throw new IllegalArgumentException(
                        "constructor for " + klass.name() + " expects "
                                + constructor.arity() + " argument(s), got " + args.size());
            }

            List<Ast.FieldDecl> classFields = effectiveFields(klass, classVisitSet());
            LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
            for (Ast.FieldDecl field : classFields) {
                fields.put(field.name(), UNINITIALIZED_FIELD);
            }
            OresObject object = new OresObject(this, klass, fields);

            // Bind constructor parameters before evaluating field initializers.
            // The object is not returned or published until all initializers
            // and constructor-body validation have completed.
            Env constructorEnv = new Env(null, false, klass, object);
            constructorEnv.define("self", object, Ast.BindingKind.VAL, klass);
            bindCallableArguments(
                    constructorEnv,
                    constructor.parameters(),
                    args,
                    "constructor " + klass.name());

            // Deliberately narrower than the constructor-body environment.
            // A reference, borrow or move-only parameter cannot be injected
            // into a declaration initializer without a checked transfer
            // proof. The implicit arguments tuple is likewise unavailable.
            // Initializer parameter frames carry no constructor authority:
            // they cannot authorize a write to an uninitialized object slot.
            Env scalarInitializerArgs = new Env(null, false, klass);
            for (int i = 0; i < constructor.parameters().size(); i++) {
                Ast.Param param = constructor.parameters().get(i);
                Ast.TypeRef parameterType = param.type();
                String typeName = parameterType.name();
                if (!parameterType.isBorrow()
                        && parameterType.arguments().isEmpty()
                        && !param.structural()
                        && (typeName.equals("int") || typeName.equals("bool")
                                || typeName.equals("float") || typeName.equals("string"))) {
                    scalarInitializerArgs.define(
                            param.name(), args.get(i),
                            param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
                }
            }

            // Field initializers run before the constructor body and with the
            // declaring class's private-member authority. Only the declaring
            // class may read its own constructor arguments, not inherited
            // parent-field initializers.
            for (Ast.FieldDecl field : classFields) {
                if (field.initializer() == null) continue;
                OwnedField owned = findField(klass, field.name(), classVisitSet());
                Ast.ClassDecl fieldOwner = owned == null ? klass : owned.owner();
                // Do not bind self. Constructor parameters are scalar-only,
                // and the partly built instance is not an initializer value.
                Env initializerEnv = new Env(
                        fieldOwner == klass ? scalarInitializerArgs : null,
                        false, fieldOwner, null);
                fields.put(field.name(), eval(field.initializer(), initializerEnv));
            }

            try {
                executeBlock(constructor.body(), constructorEnv);
            } catch (ReturnSignal signal) {
                if (signal.value != null) {
                    throw new IllegalArgumentException(
                            "constructor for " + klass.name() + " cannot return a value");
                }
            } catch (BreakSignal | ContinueSignal signal) {
                throw new IllegalStateException(
                        "loop control cannot cross a constructor boundary", signal);
            }

            for (Map.Entry<String, Object> field : fields.entrySet()) {
                if (field.getValue() == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "constructor for " + klass.name()
                                    + " did not initialize field '" + field.getKey() + "'");
                }
            }
            return object;
        }

        private static String normalizeUnitId(String id) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("code unit id cannot be blank");
            return Path.of(id).normalize().toString().replace('\\', '/');
        }

        private Object moduleMember(Ast.ModuleDecl module, String name) {
            List<Ast.FunctionDecl> callableFamily = module.declarations().stream()
                    .filter(Ast.FunctionDecl.class::isInstance)
                    .map(Ast.FunctionDecl.class::cast)
                    .filter(fn -> fn.name().equals(name) && fn.visibility() == Ast.Visibility.PUBLIC)
                    .toList();
            if (callableFamily.size() > 1) {
                throw new IllegalArgumentException(
                        "overloaded callable '" + module.name() + "." + name
                                + "' must be called so name + arity can select a slot");
            }
            if (callableFamily.size() == 1) {
                Ast.FunctionDecl fn = callableFamily.getFirst();
                if (fn.kind() == Ast.CallableKind.ROUTINE || fn.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException("callable '" + module.name() + "." + name
                            + "' is direct-call-only and cannot be extracted as a value");
                }
                if (!fn.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "generic fnc '" + module.name() + "." + name
                                    + "' must be specialized by a direct call; "
                                    + "polymorphic function values are not supported yet");
                }
                return namedFunctionValue(fn);
            }

            for (Ast.Decl decl : module.declarations()) {
                if (decl instanceof Ast.ClassDecl klass
                        && klass.name().equals(name)
                        && klass.visibility() == Ast.Visibility.PUBLIC) {
                    return new ClassFacade(this, klass);
                }
                if (decl instanceof Ast.FieldDecl field && field.name().equals(name) && field.visibility() == Ast.Visibility.PUBLIC) {
                    if (field.initializer() == null) throw new IllegalArgumentException("module field has no initializer: " + module.name() + "." + name);
                    return eval(field.initializer(), new Env(null));
                }
            }
            throw new IllegalArgumentException("module '" + module.name() + "' does not export '" + name + "'");
        }

        private Invocation prepareModuleInvocation(Ast.ModuleDecl module, String name, List<Object> args) {
            Ast.FunctionDecl match = null;
            for (Ast.Decl decl : module.declarations()) {
                if (decl instanceof Ast.FunctionDecl fn
                        && fn.name().equals(name)
                        && fn.parameters().size() == args.size()
                        && fn.visibility() == Ast.Visibility.PUBLIC) {
                    if (match != null) {
                        throw new IllegalArgumentException(
                                "duplicate callable slot '" + module.name() + "." + name
                                        + "' at arity " + args.size());
                    }
                    match = fn;
                }
            }
            if (match != null) return functionInvocation(match, args);
            throw new IllegalArgumentException("module '" + module.name()
                    + "' does not export callable '" + name + "' at arity " + args.size());
        }

        private Object invokeModuleFunction(Ast.ModuleDecl module, String name, List<Object> args) {
            return invoke(prepareModuleInvocation(module, name, args));
        }

        private boolean hasInstanceMethodNamed(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
            if (!seen.add(klass)) return false;
            for (Ast.MethodDecl method : klass.methods()) {
                if (!method.isStatic() && method.name().equals(name)) {
                    seen.remove(klass);
                    return true;
                }
            }
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent != null && hasInstanceMethodNamed(parent, name, seen)) {
                    seen.remove(klass);
                    return true;
                }
            }
            seen.remove(klass);
            return false;
        }

        private List<Ast.FieldDecl> effectiveFields(Ast.ClassDecl klass, Set<Ast.ClassDecl> seen) {
            if (!seen.add(klass)) throw new IllegalArgumentException("inheritance cycle involving " + klass.name());
            LinkedHashMap<String, Ast.FieldDecl> result = new LinkedHashMap<>();
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent == null) throw new IllegalArgumentException("unknown parent class " + parentRef.name());
                for (Ast.FieldDecl field : effectiveFields(parent, seen)) result.putIfAbsent(field.name(), field);
            }
            for (Ast.FieldDecl field : klass.fields()) result.put(field.name(), field);
            seen.remove(klass);
            return List.copyOf(result.values());
        }

        private record OwnedField(Ast.ClassDecl owner, Ast.FieldDecl field) { }

        private Ast.ClassDecl declaringClass(Ast.MethodDecl method) {
            Ast.ClassDecl owner = methodOwners.get(method);
            if (owner == null) {
                throw new IllegalStateException(
                        "cannot find declaring class for method '" + method.name() + "'");
            }
            return owner;
        }

        private void requireClassMemberVisible(
                Ast.Visibility visibility,
                Ast.ClassDecl owner,
                Ast.ClassDecl accessClass,
                String kind,
                String name) {
            if (visibility == Ast.Visibility.PRIVATE && accessClass != owner) {
                throw new IllegalArgumentException(
                        "private " + kind + " '" + owner.name() + "." + name
                                + "' is accessible only from code declared in class " + owner.name());
            }
        }

        private OwnedField findField(
                Ast.ClassDecl klass,
                String name,
                Set<Ast.ClassDecl> seen) {
            if (!seen.add(klass)) {
                throw new IllegalArgumentException("inheritance cycle involving " + klass.name());
            }
            for (Ast.FieldDecl field : klass.fields()) {
                if (field.name().equals(name)) {
                    seen.remove(klass);
                    return new OwnedField(klass, field);
                }
            }
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent == null) continue;
                OwnedField candidate = findField(parent, name, seen);
                if (candidate != null) {
                    seen.remove(klass);
                    return candidate;
                }
            }
            seen.remove(klass);
            return null;
        }

        private Ast.MethodDecl findMethod(
                Ast.ClassDecl klass,
                CallableSelector selector) {
            if (selector.kind() != CallableSelector.Kind.INSTANCE) {
                throw new IllegalArgumentException("instance dispatch requires an INSTANCE selector");
            }
            Map<CallableSelector, Ast.MethodDecl> slots = callableSlots.get(klass);
            if (slots == null) {
                throw new IllegalStateException("class method dispatch table not linked: " + klass.name());
            }
            return slots.get(selector);
        }

        private Ast.MethodDecl findStaticFunction(
                Ast.ClassDecl klass,
                CallableSelector selector) {
            if (selector.kind() != CallableSelector.Kind.STATIC) {
                throw new IllegalArgumentException("static dispatch requires a STATIC selector");
            }
            Map<CallableSelector, Ast.MethodDecl> slots = callableSlots.get(klass);
            if (slots == null) {
                throw new IllegalStateException("class method dispatch table not linked: " + klass.name());
            }
            return slots.get(selector);
        }

        private List<Ast.MethodDecl> findStaticFunctionsByName(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
            if (!seen.add(klass)) return List.of();
            LinkedHashMap<Integer, Ast.MethodDecl> result = new LinkedHashMap<>();
            for (Ast.MethodDecl fn : klass.methods()) {
                if (fn.isStatic() && fn.name().equals(name)) result.put(fn.arity(), fn);
            }
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent == null) continue;
                for (Ast.MethodDecl fn : findStaticFunctionsByName(parent, name, seen)) result.putIfAbsent(fn.arity(), fn);
            }
            seen.remove(klass);
            return List.copyOf(result.values());
        }

        private Iterable<?> iterableValues(Object value, Env env) {
            if (value instanceof List<?> list) return list;
            if (value instanceof Object[] array) return List.of(array);
            if (value instanceof GeneratorRuntime.Generator<?> generator) return generator;
            if (value instanceof GeneratorRuntime.AsyncGenerator<?>) {
                throw new IllegalArgumentException(
                        "AsyncGenerator values require 'for await ... of ...'");
            }
            if (value instanceof OresObject object) {
                Ast.MethodDecl iterator = findMethod(
                        object.klass,
                        CallableSelector.instance("Symbol.iterator", 0));
                if (iterator == null) throw new IllegalArgumentException("value has no [Symbol.iterator]()");
                object.owner.requireClassMemberVisible(
                        iterator.visibility(),
                        object.owner.declaringClass(iterator),
                        env == null ? null : env.accessClass(),
                        "method",
                        iterator.name());
                Object produced = callMethod(object, iterator, List.of());
                return iterableValues(produced, env);
            }
            throw new IllegalArgumentException("value is not synchronously iterable");
        }

        private Iterable<?> asyncIterableValues(Object value, Env env) {
            if (value instanceof OresObject object) {
                Ast.MethodDecl iterator =
                        findMethod(object.klass, CallableSelector.instance("Symbol.asyncIterator", 0));
                if (iterator == null) {
                    return asyncSynchronousIterableValues(value, env);
                }
                object.owner.requireClassMemberVisible(
                        iterator.visibility(),
                        object.owner.declaringClass(iterator),
                        env == null ? null : env.accessClass(),
                        "method",
                        iterator.name());
                return asyncIterableValues(callMethod(object, iterator, List.of()), env);
            }
            if (!(value instanceof GeneratorRuntime.AsyncGenerator<?> generator)) {
                return asyncSynchronousIterableValues(value, env);
            }

            final class AsyncPullIterable implements Iterable<Object>, AutoCloseable {
                @Override
                public java.util.Iterator<Object> iterator() {
                    return new java.util.Iterator<>() {
                        private GeneratorRuntime.Step<?> buffered;

                        @Override
                        public boolean hasNext() {
                            if (buffered == null) {
                                buffered = AsyncRuntime.await(generator.nextStep());
                            }
                            return !buffered.done();
                        }

                        @Override
                        public Object next() {
                            if (!hasNext()) throw new java.util.NoSuchElementException();
                            Object result = buffered.value();
                            buffered = null;
                            return result;
                        }
                    };
                }

                @Override
                public void close() {
                    generator.close();
                }
            }
            return new AsyncPullIterable();
        }

        private Iterable<?> asyncSynchronousIterableValues(Object value, Env env) {
            Iterable<?> synchronous = iterableValues(value, env);
            GeneratorRuntime.AsyncGenerator<Object> adapter = GeneratorRuntime.asyncGenerator(
                    context.asyncRuntime(), emitter -> {
                        try {
                            for (Object item : synchronous) emitter.emit(item);
                        } finally {
                            closeIterable(synchronous);
                        }
                    });
            return asyncIterableValues(adapter, env);
        }

        private void closeIterable(Iterable<?> iterable) {
            if (!(iterable instanceof AutoCloseable closeable)) return;
            try {
                closeable.close();
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("failed to close generator activation", failure);
            }
        }

        private ConditionResult evalCondition(Ast.Expr condition, Env env) {
            if (condition instanceof Ast.BinaryExpr binary && binary.operator().equals("&&")) {
                ConditionResult left = evalCondition(binary.left(), env);
                if (!left.matched()) return ConditionResult.noMatch();
                Env rightEnv = new Env(env);
                left.bindings().forEach((name, value) ->
                        rightEnv.define(name, value, Ast.BindingKind.VAL));
                ConditionResult right = evalCondition(binary.right(), rightEnv);
                if (!right.matched()) return ConditionResult.noMatch();
                return mergeConditionBindings(left, right);
            }
            if (condition instanceof Ast.TypeTestExpr test) {
                Object value = eval(test.value(), env);
                if (!oresTypeMatches(value, test.targetType())) return ConditionResult.noMatch();
                if (test.binding() == null) return ConditionResult.match();
                return new ConditionResult(true, java.util.Collections.singletonMap(test.binding(), value));
            }
            if (condition instanceof Ast.PatternTestExpr test) {
                Object value = eval(test.value(), env);
                LinkedHashMap<String, Object> bindings = new LinkedHashMap<>();
                return patternMatches(test.pattern(), value, bindings)
                        ? new ConditionResult(true, immutableBindings(bindings))
                        : ConditionResult.noMatch();
            }
            return truth(eval(condition, env)) ? ConditionResult.match() : ConditionResult.noMatch();
        }

        private boolean patternMatches(Ast.Pattern pattern, Object value, Map<String, Object> bindings) {
            if (pattern instanceof Ast.SequencePattern sequence) {
                Map<String, Object> captures =
                        dev.oreslang.runtime.OresByteBitPatternMatcher.captures(sequence, value);
                if (captures == null) return false;
                // Never publish a partial set of pattern captures.
                for (String name : captures.keySet())
                    if (bindings.containsKey(name))
                        throw new IllegalStateException(
                                "duplicate sequence pattern capture: " + name);
                bindings.putAll(captures);
                return true;
            }
            if (pattern instanceof Ast.WildcardPattern) return true;
            if (pattern instanceof Ast.BindingPattern binding) {
                if (bindings.containsKey(binding.name())) {
                    throw new IllegalStateException("pattern binds '" + binding.name() + "' more than once");
                }
                bindings.put(binding.name(), value);
                return true;
            }
            if (pattern instanceof Ast.LiteralPattern literal) {
                return valueEquals(literal.value(), value);
            }
            if (pattern instanceof Ast.TypePattern typed) {
                if (!oresTypeMatches(value, typed.type())) return false;
                if (typed.binding() != null) {
                    if (bindings.containsKey(typed.binding())) {
                        throw new IllegalStateException("pattern binds '" + typed.binding() + "' more than once");
                    }
                    bindings.put(typed.binding(), value);
                }
                return true;
            }
            if (pattern instanceof Ast.StructuralPattern structural) {
                if (!structuralPatternMatches(value, structural.target())) return false;
                if (structural.binding() != null) {
                    if (bindings.containsKey(structural.binding())) {
                        throw new IllegalStateException(
                                "pattern binds '" + structural.binding() + "' more than once");
                    }
                    bindings.put(structural.binding(), value);
                }
                return true;
            }
            if (pattern instanceof Ast.RecordPattern recordPattern) {
                // Never project host Map, class/actor fields or mutable runtime
                // capabilities by shape. Only guest record and concrete struct
                // representations admitted by static checker are observable.
                for (Ast.RecordFieldPattern field : recordPattern.fields()) {
                    Object fieldValue;
                    if (value instanceof ReadonlyRecordValue record) {
                        if (!record.containsKey(field.name())) return false;
                        fieldValue = record.get(field.name());
                    } else if (value instanceof MutableStructValue struct) {
                        if (!recordPattern.structural()
                                || !struct.containsKey(field.name())) return false;
                        fieldValue = struct.get(field.name());
                    } else {
                        return false;
                    }
                    if (fieldValue == UNINITIALIZED_FIELD) {
                        throw new IllegalStateException(
                                "record pattern observed an uninitialized field");
                    }
                    if (!patternMatches(field.value(), fieldValue, bindings)) return false;
                }
                return true;
            }
            if (pattern instanceof Ast.TuplePattern tuplePattern) {
                if (!(value instanceof List<?> tuple)
                        || tuple.size() != tuplePattern.elements().size()) return false;
                for (int i = 0; i < tuplePattern.elements().size(); i++) {
                    if (!patternMatches(
                            tuplePattern.elements().get(i),
                            tuple.get(i),
                            bindings)) return false;
                }
                return true;
            }
            if (pattern instanceof Ast.ConstructorPattern constructor) {
                String name = constructor.constructor();
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(name);
                if (enumCase != null) {
                    if (!(value instanceof NominalEnumValue nominal)
                            || !nominal.ownerUnitId().equals(codeUnitId)
                            || !nominal.enumName().equals(enumCase.owner())
                            || !nominal.variant().equals(enumCase.name())
                            || nominal.tag() != enumCase.tag()) {
                        return false;
                    }
                    int expected = enumCase.payload() == null ? 0 : 1;
                    if (constructor.arguments().size() != expected) {
                        return false;
                    }
                    return expected == 0
                            || patternMatches(
                                    constructor.arguments().getFirst(),
                                    nominal.payload(),
                                    bindings);
                }
                if (name.equals("Some")) {
                    if (!(value instanceof OptionValue option) || !option.present() || constructor.arguments().size() != 1) return false;
                    return patternMatches(constructor.arguments().getFirst(), option.value(), bindings);
                }
                if (name.equals("None")) {
                    return value instanceof OptionValue option && !option.present() && constructor.arguments().isEmpty();
                }
                if (name.equals("Ok")) {
                    if (!(value instanceof ResultValue result) || !result.ok()) return false;
                    if (constructor.arguments().isEmpty()) return result.value() == null;
                    if (constructor.arguments().size() != 1) return false;
                    return patternMatches(constructor.arguments().getFirst(), result.value(), bindings);
                }
                if (name.equals("Err")) {
                    if (!(value instanceof ResultValue result) || result.ok() || constructor.arguments().size() != 1) return false;
                    return patternMatches(constructor.arguments().getFirst(), result.value(), bindings);
                }
                if (name.equals("Accepted")) {
                    return value instanceof ChannelRuntime.TryWriteResult.Accepted<?>
                            && constructor.arguments().isEmpty();
                }
                if (name.equals("Full")) {
                    return value instanceof ChannelRuntime.TryWriteResult.Full<?> full
                            && constructor.arguments().size() == 1
                            && patternMatches(constructor.arguments().getFirst(), full.value(), bindings);
                }
                if (name.equals("Closed")) {
                    return value instanceof ChannelRuntime.TryWriteResult.Closed<?> closed
                            && constructor.arguments().size() == 1
                            && patternMatches(constructor.arguments().getFirst(), closed.value(), bindings);
                }
                return false;
            }
            return false;
        }

        private boolean structuralPatternMatches(Object value, Ast.TypeRef target) {
            if (target.isRecordType()) return structuralRecordMatches(value, target);

            Ast.TypeAliasDecl alias = findTypeAlias(target.name());
            if (alias != null && alias.genericParameters().isEmpty()) {
                return structuralPatternMatches(value, alias.target());
            }

            Ast.InterfaceDecl iface = findInterface(target.name());
            if (iface == null || iface.moduleContract()) return false;
            if (iface.genericParameters().size() != target.arguments().size()) return false;

            Map<String, Ast.TypeRef> bindings = new LinkedHashMap<>();
            for (int i = 0; i < iface.genericParameters().size(); i++) {
                bindings.put(iface.genericParameters().get(i), target.arguments().get(i));
            }
            return structuralInterfaceMatches(
                    value,
                    iface,
                    bindings,
                    new LinkedHashSet<>());
        }

        private boolean structuralRecordMatches(Object value, Ast.TypeRef recordType) {
            for (Map.Entry<String, Ast.TypeRef> required : recordType.recordMembers().entrySet()) {
                Object member = publicStructuralMember(value, required.getKey());
                if (member == Env.MISSING || !oresTypeMatches(member, required.getValue())) {
                    return false;
                }
            }
            return true;
        }

        private Object publicStructuralMember(Object value, String name) {
            if (value instanceof Map<?, ?> map) {
                return map.containsKey(name) ? map.get(name) : Env.MISSING;
            }
            if (value instanceof OresObject object) {
                // Actors are mailbox/capability identities and must never be
                // erased into an ordinary structural object view.
                if (object.klass.actorKind() != Ast.ActorKind.NONE) return Env.MISSING;
                OwnedField owned = object.owner.findField(
                        object.klass, name, classVisitSet());
                if (owned == null
                        || owned.field().visibility() != Ast.Visibility.PUBLIC) {
                    return Env.MISSING;
                }
                Object member = object.fields.get(name);
                return member == null || member == UNINITIALIZED_FIELD
                        ? Env.MISSING
                        : member;
            }
            return Env.MISSING;
        }

        private boolean structuralInterfaceMatches(
                Object value,
                Ast.InterfaceDecl iface,
                Map<String, Ast.TypeRef> bindings,
                Set<Ast.InterfaceDecl> seen) {
            if (!seen.add(iface)) return true;

            for (Ast.TypeRef parentRef : iface.parents()) {
                Ast.TypeRef concreteParent = substituteStructuralType(parentRef, bindings);
                Ast.InterfaceDecl parent = findInterface(concreteParent.name());
                if (parent == null || parent.moduleContract()
                        || parent.genericParameters().size() != concreteParent.arguments().size()) {
                    return false;
                }
                Map<String, Ast.TypeRef> parentBindings = new LinkedHashMap<>();
                for (int i = 0; i < parent.genericParameters().size(); i++) {
                    parentBindings.put(
                            parent.genericParameters().get(i),
                            concreteParent.arguments().get(i));
                }
                if (!structuralInterfaceMatches(value, parent, parentBindings, seen)) {
                    return false;
                }
            }

            for (Ast.InterfaceMember member : iface.members()) {
                if (member instanceof Ast.InterfaceFieldDecl field) {
                    Object actual = publicStructuralMember(value, field.name());
                    Ast.TypeRef expected = substituteStructuralType(field.type(), bindings);
                    if (actual == Env.MISSING || !oresTypeMatches(actual, expected)) {
                        return false;
                    }
                    continue;
                }

                Ast.InterfaceFunctionDecl fn = (Ast.InterfaceFunctionDecl) member;
                if (!(value instanceof OresObject object)
                        || object.klass.actorKind() != Ast.ActorKind.NONE) {
                    return false;
                }
                Ast.MethodDecl method = object.owner.findMethod(
                        object.klass,
                        CallableSelector.instance(fn.name(), fn.parameters().size()));
                if (method == null
                        || method.visibility() != Ast.Visibility.PUBLIC
                        || method.isStatic()
                        || method.isAbstract()
                        || method.async()
                        || method.genericParameters().size() != fn.genericParameters().size()) {
                    return false;
                }
                for (int i = 0; i < fn.parameters().size(); i++) {
                    Ast.Param required = fn.parameters().get(i);
                    Ast.Param actual = method.parameters().get(i);
                    if (required.mutable() != actual.mutable()) return false;
                    Ast.TypeRef expectedType =
                            substituteStructuralType(required.type(), bindings);
                    if (!actual.type().equals(expectedType)) return false;
                }
                Ast.TypeRef expectedReturn =
                        substituteStructuralType(fn.returnType(), bindings);
                if (!method.returnType().equals(expectedReturn)) return false;
            }
            return true;
        }

        private Ast.TypeRef substituteStructuralType(
                Ast.TypeRef type,
                Map<String, Ast.TypeRef> bindings) {
            Ast.TypeRef replacement = bindings.get(type.name());
            if (replacement != null
                    && type.arguments().isEmpty()
                    && !type.inferArguments()) {
                return replacement;
            }
            if (type.arguments().isEmpty()) return type;
            return new Ast.TypeRef(
                    type.name(),
                    type.arguments().stream()
                            .map(argument ->
                                    substituteStructuralType(argument, bindings))
                            .toList(),
                    type.inferArguments());
        }

        /**
         * Host-neutral Oreslang type relation. The Truffle bootstrap evaluator reads Oreslang
         * metadata here; native lowering must use the same relation against native type tags
         * (directly or through the narrow JNI bridge), never JVM Class.isInstance/instanceof.
         */
        private boolean oresTypeMatches(Object value, Ast.TypeRef target) {
            if (target.isComplement()) {
                return !oresTypeMatches(value, target.complementedType());
            }
            if (target.isUnion()) {
                for (Ast.TypeRef option : target.arguments()) {
                    if (oresTypeMatches(value, option)) return true;
                }
                return false;
            }
            if (target.isTupleType()) {
                if (!(value instanceof List<?> tuple)
                        || tuple.size() != target.arguments().size()) return false;
                for (int i = 0; i < tuple.size(); i++) {
                    if (!oresTypeMatches(tuple.get(i), target.arguments().get(i))) {
                        return false;
                    }
                }
                return true;
            }
            if (target.isRecordType()) {
                return structuralRecordMatches(value, target);
            }
            String name = target.name();
            if (value instanceof dev.oreslang.runtime.GuestErrorValue error
                    && target.arguments().isEmpty()
                    && (name.equals("Error") || name.equals(error.nominalType()))) return true;
            if (name.equals("ArithmeticOverflowError") || name.equals("DivisionByZeroError")) return false;
            if (name.equals("int") || name.equals("i8") || name.equals("i16") || name.equals("i32")
                    || name.equals("i64") || name.equals("u8") || name.equals("u16")
                    || name.equals("u32") || name.equals("u64") || name.equals("uint")
                    || name.equals("bigint")) return value instanceof Byte || value instanceof Short
                            || value instanceof Integer || value instanceof Long;
            if (name.equals("float") || name.equals("f32") || name.equals("f64")
                    || name.equals("decimal")) return value instanceof Float || value instanceof Double;
            if (name.equals("bool") || name.equals("Bool")) return value instanceof Boolean;
            if (name.equals("string") || name.equals("String")) return value instanceof String;
            if (name.equals("Bytes")) return value instanceof dev.oreslang.runtime.OresBytes;
            if (name.equals("Symbol") && findClass("Symbol") == null)
                return value instanceof dev.oreslang.runtime.OresSymbol;
            if (name.equals("complex") || name.equals("complex64") || name.equals("complex128")) return value instanceof Complex;
            if (name.equals("Option")) return value instanceof OptionValue;
            if (name.equals("Result")) return value instanceof ResultValue;
            if (name.equals("Array") || name.equals("List")) return value instanceof List<?>;
            if (name.equals("Generator") || name.equals("Iterator")) return value instanceof GeneratorRuntime.Generator<?>;
            if (name.equals("AsyncGenerator") || name.equals("AsyncIterator")) return value instanceof GeneratorRuntime.AsyncGenerator<?>;
            if (name.equals("IteratorResult")) return value instanceof GeneratorRuntime.Step<?>;
            if (name.equals("HttpRequest")) return value instanceof NativeHttp.HttpRequestView;
            if (name.equals("HttpResponse")) return value instanceof HttpResponseDraft;
            if (name.equals("HttpClientResponse"))
                return value instanceof OutboundHttpRequest.Response;
            if (name.equals("HttpClientBody"))
                return value instanceof OutboundHttpRequest.Body;

            NominalEnumRegistry.EnumType enumeration =
                    nominalEnums.enums().get(name);
            if (enumeration != null) {
                if (!(value instanceof NominalEnumValue nominal)
                        || !nominal.ownerUnitId().equals(codeUnitId)
                        || !nominal.enumName().equals(name)) {
                    return false;
                }
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(
                                nominal.enumName() + "." + nominal.variant());
                if (enumCase == null || enumCase.tag() != nominal.tag()) {
                    return false;
                }
                if (enumCase.payload() == null) {
                    return nominal.payload() == null;
                }
                return nominal.payload() != null
                        && oresTypeMatches(
                                nominal.payload(),
                                enumCase.payload());
            }

            if (value instanceof OresObject object) {
                Ast.ClassDecl targetClass = findClass(name);
                if (targetClass != null) return object.owner.classIsA(object.klass, targetClass, classVisitSet());
                Ast.InterfaceDecl targetInterface = findInterface(name);
                if (targetInterface != null) {
                    return object.owner.classImplements(object.klass, targetInterface, new LinkedHashSet<>(), new LinkedHashSet<>());
                }
            }

            Ast.TypeAliasDecl alias = findTypeAlias(name);
            if (alias != null && alias.genericParameters().isEmpty()) {
                return oresTypeMatches(value, alias.target());
            }

            // Java host objects are intentionally not part of Oreslang nominal type identity.
            // Interop must cross an explicit capability/adapter boundary.
            return false;
        }

        private String oresRuntimeTypeName(Object value) {
            if (value instanceof dev.oreslang.runtime.GuestErrorValue error) return error.nominalType();
            if (value instanceof OresObject object) return object.klass.name();
            if (value instanceof OptionValue) return "Option";
            if (value instanceof ResultValue) return "Result";
            if (value instanceof NominalEnumValue nominal) return nominal.enumName();
            if (value instanceof ActorRuntime.ActorOutput<?>) return "ActorOutput";
            if (value instanceof ActorRuntime.ActorOutputStream<?>) return "ActorOutputStream";
            if (value instanceof GeneratorRuntime.Generator<?>) return "Iterator";
            if (value instanceof GeneratorRuntime.AsyncGenerator<?>) return "AsyncIterator";
            if (value instanceof GeneratorRuntime.Step<?>) return "IteratorResult";
            if (value instanceof OutboundHttpRequest.Response) return "HttpClientResponse";
            if (value instanceof OutboundHttpRequest.Body) return "HttpClientBody";
            if (value instanceof List<?>) return "List";
            if (value instanceof String) return "string";
            if (value instanceof Boolean) return "bool";
            if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) return "int";
            if (value instanceof Float || value instanceof Double) return "float";
            if (value instanceof Complex) return "complex";
            if (value instanceof HostObjectFacade) return "<host-object>";
            return "<unknown>";
        }

        private boolean classIsA(Ast.ClassDecl actual, Ast.ClassDecl target, Set<Ast.ClassDecl> seen) {
            if (actual == target) return true;
            if (!seen.add(actual)) return false;
            for (Ast.TypeRef parentRef : actual.parents()) {
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent != null && classIsA(parent, target, seen)) return true;
            }
            return false;
        }

        private boolean classImplements(
                Ast.ClassDecl actual,
                Ast.InterfaceDecl target,
                Set<Ast.ClassDecl> seenClasses,
                Set<Ast.InterfaceDecl> seenInterfaces) {
            if (!seenClasses.add(actual)) return false;
            for (Ast.TypeRef interfaceRef : actual.interfaces()) {
                Ast.InterfaceDecl iface = findInterface(interfaceRef.name());
                if (iface != null && (iface == target
                        || interfaceExtends(iface, target, seenInterfaces))) return true;
            }
            for (Ast.TypeRef parentRef : actual.parents()) {
                Ast.ClassDecl parent = findClass(parentRef.name());
                if (parent != null && classImplements(parent, target, seenClasses, seenInterfaces)) return true;
            }
            return false;
        }

        private boolean interfaceExtends(
                Ast.InterfaceDecl actual, Ast.InterfaceDecl target, Set<Ast.InterfaceDecl> seen) {
            if (actual == target) return true;
            if (!seen.add(actual)) return false;
            for (Ast.TypeRef parentRef : actual.parents()) {
                Ast.InterfaceDecl parent = findInterface(parentRef.name());
                if (parent != null && interfaceExtends(parent, target, seen)) return true;
            }
            return false;
        }

        private record ConditionResult(boolean matched, Map<String, Object> bindings) {
            private static ConditionResult match() { return new ConditionResult(true, Map.of()); }
            private static ConditionResult noMatch() { return new ConditionResult(false, Map.of()); }
        }

        private Object binary(String op, Object left, Object right) {
            return switch (op) {
                case Ast.VerifiedI64.ADD, Ast.VerifiedI64.SUBTRACT, Ast.VerifiedI64.MULTIPLY,
                        Ast.VerifiedI64.DIVIDE -> verifiedI64(op, integralLong(left), integralLong(right));
                case "+" -> add(left, right); case "-" -> numeric(left, right, '-'); case "*" -> numeric(left, right, '*');
                case "/" -> numeric(left, right, '/'); case "%" -> numeric(left, right, '%');
                case "eq", "==" -> valueEquals(left, right);
                case "neq", "!=" -> !valueEquals(left, right);
                case "is" -> identityEquals(left, right);
                case "<", "<=", ">", ">=" -> orderedCompare(left, right, op);
                case "&" -> integralLong(left) & integralLong(right);
                case "|" -> integralLong(left) | integralLong(right);
                case "^^" -> integralLong(left) ^ integralLong(right);
                case "<<<" -> integralLong(left) << shiftDistance(right);
                case ">>>" -> integralLong(left) >>> shiftDistance(right);
                case "ashr" -> integralLong(left) >> shiftDistance(right);
                // `<<` / `>>` are channel I/O statements, desugared by the parser
                // and rejected anywhere else by the checker: never a shift.
                default -> throw new IllegalArgumentException("unsupported operator " + op);
            };
        }

        private long checkedRefinement(Ast.RuntimeCallExpr cast, Object operand) {
            long value = integralLong(operand);
            long minimum = (Long) ((Ast.LiteralExpr) cast.arguments().get(1)).value();
            long maximum = (Long) ((Ast.LiteralExpr) cast.arguments().get(2)).value();
            if (value < minimum || value > maximum) {
                throw new OresCastError("E_REFINEMENT_CHECK_FAILED: value " + value
                        + " is outside [" + minimum + ", " + maximum + "]");
            }
            return value;
        }

        private long checkedI32(long value) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE)
                throw new ArithmeticException("E_I32_OVERFLOW: checked signed i32 arithmetic");
            return value;
        }

        private long verifiedI64(String op, long left, long right) {
            if (op.equals(Ast.VerifiedI64.DIVIDE) && right == 0)
                throw new ArithmeticException("E_I64_DIV_ZERO: signed division by zero");
            try {
                return switch (op) {
                    case Ast.VerifiedI64.ADD -> Math.addExact(left, right);
                    case Ast.VerifiedI64.SUBTRACT -> Math.subtractExact(left, right);
                    case Ast.VerifiedI64.MULTIPLY -> Math.multiplyExact(left, right);
                    case Ast.VerifiedI64.DIVIDE -> Math.divideExact(left, right);
                    default -> throw new AssertionError("unexpected verified i64 operator");
                };
            } catch (ArithmeticException overflow) {
                throw new ArithmeticException("E_I64_OVERFLOW: checked signed i64 arithmetic");
            }
        }

        private boolean identityEquals(Object left, Object right) {
            if (left == right) return true;
            if (left == null || right == null) return false;

            if (left instanceof dev.oreslang.runtime.OresSymbol
                    || right instanceof dev.oreslang.runtime.OresSymbol) {
                return left instanceof dev.oreslang.runtime.OresSymbol
                        && right instanceof dev.oreslang.runtime.OresSymbol
                        && left.equals(right);
            }
            if (left instanceof ActorRuntime.ActorId && right instanceof ActorRuntime.ActorId) {
                return left.equals(right);
            }
            if (left instanceof ActorRuntime.ActorRef<?> a
                    && right instanceof ActorRuntime.ActorRef<?> b) {
                return a.kind() == b.kind() && a.id().equals(b.id());
            }

            // Other identity-bearing values use guest reference identity.
            // Never delegate identity to host equals().
            return false;
        }

        private boolean valueEquals(Object left, Object right) {
            return valueEquals(left, right, new IdentityHashMap<>());
        }

        private boolean valueEquals(
                Object left,
                Object right,
                IdentityHashMap<Object, IdentityHashMap<Object, Boolean>> seen) {
            // Keep the normal identity fast-path for class and scalar values,
            // but recursively compare sums and generator steps even when the
            // two references are identical. Some(NaN) and Ok(NaN) must not
            // become equal merely because the outer wrapper is reused.
            if (left == right) {
                if (left instanceof Number n) return NumericValueEquality.equals(n, n);
                if (!(left instanceof OptionValue || left instanceof ResultValue
                        || left instanceof GeneratorRuntime.Step<?>)) return true;
            }
            if (left == null || right == null) return false;

            if (left instanceof dev.oreslang.runtime.OresSymbol
                    || right instanceof dev.oreslang.runtime.OresSymbol) {
                return left instanceof dev.oreslang.runtime.OresSymbol
                        && right instanceof dev.oreslang.runtime.OresSymbol
                        && left.equals(right);
            }
            if (left instanceof Number a && right instanceof Number b) {
                return numericValueEquals(a, b);
            }
            if (left instanceof Complex || right instanceof Complex) {
                try {
                    Complex a = asComplex(left);
                    Complex b = asComplex(right);
                    return a.real == b.real && a.imaginary == b.imaginary;
                } catch (IllegalArgumentException ignored) {
                    return false;
                }
            }

            // Class/actor instances have identity equality by default.
            if (left instanceof OresObject || right instanceof OresObject) return false;

            if (left instanceof ActorRuntime.ActorId || right instanceof ActorRuntime.ActorId) {
                return left instanceof ActorRuntime.ActorId
                        && right instanceof ActorRuntime.ActorId
                        && left.equals(right);
            }
            if (left instanceof ActorRuntime.ActorRef<?> || right instanceof ActorRuntime.ActorRef<?>) {
                return left instanceof ActorRuntime.ActorRef<?> a
                        && right instanceof ActorRuntime.ActorRef<?> b
                        && a.kind() == b.kind()
                        && a.id().equals(b.id());
            }

            if (left instanceof NominalEnumValue
                    || right instanceof NominalEnumValue) {
                if (!(left instanceof NominalEnumValue a)
                        || !(right instanceof NominalEnumValue b)) {
                    return false;
                }
                if (!a.ownerUnitId().equals(b.ownerUnitId())
                        || !a.enumName().equals(b.enumName())
                        || !a.variant().equals(b.variant())
                        || a.tag() != b.tag()) {
                    return false;
                }
                if (a.payload() == null || b.payload() == null) {
                    return a.payload() == null && b.payload() == null;
                }
                if (comparisonPairSeen(left, right, seen)) return true;
                return valueEquals(a.payload(), b.payload(), seen);
            }

            if (left instanceof OptionValue || right instanceof OptionValue) {
                if (!(left instanceof OptionValue a) || !(right instanceof OptionValue b)) return false;
                if (a.present() != b.present()) return false;
                if (!a.present()) return true;
                if (comparisonPairSeen(left, right, seen)) return true;
                return valueEquals(a.value(), b.value(), seen);
            }

            if (left instanceof ResultValue || right instanceof ResultValue) {
                if (!(left instanceof ResultValue a) || !(right instanceof ResultValue b)) return false;
                if (a.ok() != b.ok()) return false;
                if (comparisonPairSeen(left, right, seen)) return true;
                return valueEquals(a.value(), b.value(), seen);
            }

            if (left instanceof GeneratorRuntime.Step<?> || right instanceof GeneratorRuntime.Step<?>) {
                if (!(left instanceof GeneratorRuntime.Step<?> a)
                        || !(right instanceof GeneratorRuntime.Step<?> b)) return false;
                if (a.done() != b.done()) return false;
                if (a.done()) return true;
                if (comparisonPairSeen(left, right, seen)) return true;
                return valueEquals(a.value(), b.value(), seen);
            }

            Map<?, ?> leftFields = structuralFields(left);
            Map<?, ?> rightFields = structuralFields(right);
            if (leftFields != null || rightFields != null) {
                if (leftFields == null || rightFields == null || leftFields.size() != rightFields.size()) return false;
                if (comparisonPairSeen(left, right, seen)) return true;
                for (Map.Entry<?, ?> entry : leftFields.entrySet()) {
                    Object key = entry.getKey();
                    if (!rightFields.containsKey(key)) return false;
                    if (!valueEquals(entry.getValue(), rightFields.get(key), seen)) return false;
                }
                return true;
            }

            int leftSize = sequenceSize(left);
            int rightSize = sequenceSize(right);
            if (leftSize >= 0 || rightSize >= 0) {
                if (leftSize < 0 || rightSize < 0 || leftSize != rightSize) return false;
                if (comparisonPairSeen(left, right, seen)) return true;
                for (int i = 0; i < leftSize; i++) {
                    if (!valueEquals(sequenceElement(left, i), sequenceElement(right, i), seen)) return false;
                }
                return true;
            }

            if (isScalarEqualityCarrier(left) && isScalarEqualityCarrier(right)) {
                return Objects.equals(left, right);
            }

            return false;
        }

        private boolean numericValueEquals(Number left, Number right) {
            // The static ADT subsumption checker uses this same exact rule.
            return NumericValueEquality.equals(left, right);
        }

        private boolean isScalarEqualityCarrier(Object value) {
            return value instanceof String
                    || value instanceof Boolean
                    || value instanceof Character
                    || value instanceof Enum<?>
                    || value instanceof java.util.UUID
                    || value instanceof OptionUnwrapError;
        }

        private boolean comparisonPairSeen(
                Object left,
                Object right,
                IdentityHashMap<Object, IdentityHashMap<Object, Boolean>> seen) {
            IdentityHashMap<Object, Boolean> rights =
                    seen.computeIfAbsent(left, ignored -> new IdentityHashMap<>());
            return rights.put(right, Boolean.TRUE) != null;
        }

        private Map<?, ?> structuralFields(Object value) {
            if (value instanceof Map<?, ?> map) return map;
            return null;
        }

        private int sequenceSize(Object value) {
            if (value instanceof List<?> list) return list.size();
            if (value instanceof Object[] array) return array.length;
            return -1;
        }

        private Object sequenceElement(Object value, int index) {
            if (value instanceof List<?> list) return list.get(index);
            return ((Object[]) value)[index];
        }

        private Object add(Object left, Object right) {
            if (left instanceof String && right instanceof String) return ((String) left) + right;
            return numeric(left, right, '+');
        }

        private Object numeric(Object left, Object right, char op) {
            if (left instanceof Complex || right instanceof Complex) {
                Complex a = asComplex(left), b = asComplex(right);
                return switch (op) {
                    case '+' -> a.add(b); case '-' -> a.sub(b); case '*' -> a.mul(b); case '/' -> a.div(b);
                    default -> throw new IllegalArgumentException("operator " + op + " is not supported for complex numbers");
                };
            }
            if (!(left instanceof Number a) || !(right instanceof Number b)) throw new IllegalArgumentException("numeric operator requires numbers");
            boolean integral = isIntegral(a) && isIntegral(b) && (op != '/' || checkedI64Arithmetic);
            if (integral) {
                long x = a.longValue(), y = b.longValue();
                if (op == '/') {
                    if (y == 0) throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                            dev.oreslang.runtime.GuestErrorValue.divisionByZero());
                    if (x == Long.MIN_VALUE && y == -1)
                        throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                dev.oreslang.runtime.GuestErrorValue.arithmeticOverflow());
                    return dev.oreslang.runtime.StrictIntegerArithmetic.div(x, y);
                }
                // An implicit VM fast-throw exception may have suppression disabled,
                // which would discard source-boundary diagnostics after warm-up.
                if (op == '%' && y == 0) throw new ArithmeticException("/ by zero");
                if (checkedI64Arithmetic && (op == '+' || op == '-' || op == '*')) {
                    try {
                        return switch (op) {
                            case '+' -> Math.addExact(x, y);
                            case '-' -> Math.subtractExact(x, y);
                            case '*' -> Math.multiplyExact(x, y);
                            default -> throw new AssertionError("unreachable checked operator");
                        };
                    } catch (ArithmeticException overflow) {
                        throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                dev.oreslang.runtime.GuestErrorValue.arithmeticOverflow());
                    }
                }
                return switch (op) { case '+' -> x + y; case '-' -> x - y; case '*' -> x * y; case '%' -> x % y; default -> throw new IllegalArgumentException("bad numeric operator"); };
            }
            double x = a.doubleValue(), y = b.doubleValue();
            return switch (op) { case '+' -> x + y; case '-' -> x - y; case '*' -> x * y; case '/' -> x / y; case '%' -> x % y; default -> throw new IllegalArgumentException("bad numeric operator"); };
        }

        private long integralLong(Object value) {
            if (!(value instanceof Number number) || !isIntegral(number)) {
                throw new IllegalArgumentException("bitwise operator requires integer operands");
            }
            return number.longValue();
        }

        private int shiftDistance(Object value) {
            long distance = integralLong(value);
            if (distance < 0 || distance > 63) {
                throw new IllegalArgumentException("shift distance must be between 0 and 63");
            }
            return (int) distance;
        }

        private Object negate(Object value) {
            if (value instanceof Complex c) return new Complex(-c.real, -c.imaginary);
            if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
                long operand = ((Number) value).longValue();
                if (checkedI64Arithmetic) {
                    try {
                        return Math.negateExact(operand);
                    } catch (ArithmeticException overflow) {
                        throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                dev.oreslang.runtime.GuestErrorValue.arithmeticOverflow());
                    }
                }
                return -operand;
            }
            if (value instanceof Number number) return -number.doubleValue();
            throw new IllegalArgumentException("unary - requires a number");
        }

        private boolean orderedCompare(Object left, Object right, String op) {
            if (left instanceof Number a && right instanceof Number b) {
                return dev.oreslang.types.NumericValueOrdering.ordered(a, b, op);
            }
            if (left instanceof String a && right instanceof String b) {
                int c = a.compareTo(b);
                return switch (op) {
                    case "<" -> c < 0;
                    case "<=" -> c <= 0;
                    case ">" -> c > 0;
                    case ">=" -> c >= 0;
                    default -> throw new IllegalArgumentException("not an ordering operator");
                };
            }
            throw new IllegalArgumentException("values are not comparable");
        }

        private boolean truth(Object value) { if (value instanceof Boolean b) return b; throw new IllegalArgumentException("condition must be bool"); }
        private boolean isIntegral(Number value) { return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long; }
        private Complex asComplex(Object value) { if (value instanceof Complex c) return c; if (value instanceof Number n) return new Complex(n.doubleValue(),0); throw new IllegalArgumentException("value is not numeric"); }
        private Object shapeReturnedValue(Ast.TypeRef declared, Object value, String callable) {
            if (value instanceof ReadonlyShapeLoan) {
                throw new IllegalArgumentException(
                        "readonly structural view cannot escape its synchronous borrow scope");
            }
            return shapeReturnedValue(declared, value, callable, new LinkedHashSet<>());
        }

        private Object shapeReturnedValue(Ast.TypeRef declared, Object value, String callable, Set<Ast.TypeAliasDecl> resolving) {
            if (declared == null || declared.name().equals("$infer$")) return value;

            Ast.TypeAliasDecl alias = findTypeAlias(declared.name());
            if (alias != null) {
                if (alias.genericParameters().size() != declared.arguments().size()) {
                    throw new IllegalArgumentException("type alias '" + alias.name() + "' expects "
                            + alias.genericParameters().size() + " type argument(s), got " + declared.arguments().size());
                }
                if (!resolving.add(alias)) throw new IllegalArgumentException("type alias cycle involving '" + alias.name() + "'");
                try {
                    Map<String, Ast.TypeRef> substitutions = new HashMap<>();
                    for (int i = 0; i < alias.genericParameters().size(); i++) {
                        substitutions.put(alias.genericParameters().get(i), declared.arguments().get(i));
                    }
                    return shapeReturnedValue(substituteReturnType(alias.target(), substitutions), value, callable, resolving);
                } finally {
                    resolving.remove(alias);
                }
            }

            if (declared.isUnion()) {
                List<String> failures = new ArrayList<>();
                for (Ast.TypeRef option : declared.arguments()) {
                    try {
                        return shapeReturnedValue(option, value, callable, new LinkedHashSet<>(resolving));
                    } catch (IllegalArgumentException error) {
                        failures.add(error.getMessage());
                    }
                }
                throw new IllegalArgumentException(callable + " return value does not match any union alternative: " + failures);
            }

            // A string-literal type is a contract on the returned value, not
            // merely a compile-time hint. This protects host/import boundaries.
            if (declared.isStringLiteral()) {
                if (!(value instanceof String literal) || !literal.equals(declared.stringLiteralValue())) {
                    throw returnTypeMismatch(callable, declared, value);
                }
                return value;
            }

            if (declared.isTupleType()) {
                List<?> items = asSequence(value);
                if (items.size() != declared.arguments().size()) {
                    throw new IllegalArgumentException(callable + " returned " + items.size()
                            + " tuple element(s), expected " + declared.arguments().size());
                }
                Object[] fixed = items.toArray();
                for (int i = 0; i < fixed.length; i++) {
                    fixed[i] = shapeReturnedValue(declared.arguments().get(i), fixed[i], callable + " tuple[" + i + "]", resolving);
                }
                return java.util.Arrays.asList(fixed);
            }

            if (declared.isRecordType()) {
                for (Map.Entry<String, Ast.TypeRef> member : declared.recordMembers().entrySet()) {
                    Object nested = destructureMember(value, member.getKey());
                    shapeReturnedValue(member.getValue(), nested, callable + "." + member.getKey(), resolving);
                }
                return value;
            }

            NominalEnumRegistry.EnumType enumType =
                    nominalEnums.enums().get(declared.name());
            if (enumType != null) {
                if (!(value instanceof NominalEnumValue nominal)
                        || !nominal.ownerUnitId().equals(codeUnitId)
                        || !nominal.enumName().equals(enumType.name())) {
                    throw returnTypeMismatch(callable, declared, value);
                }
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(
                                nominal.enumName() + "." + nominal.variant());
                if (enumCase == null || enumCase.tag() != nominal.tag()) {
                    throw returnTypeMismatch(callable, declared, value);
                }
                if (enumCase.payload() == null) {
                    if (nominal.payload() != null) {
                        throw returnTypeMismatch(callable, declared, value);
                    }
                    return value;
                }
                if (nominal.payload() == null) {
                    throw returnTypeMismatch(callable, declared, value);
                }
                Object payload = shapeReturnedValue(
                        enumCase.payload(),
                        nominal.payload(),
                        callable + " enum payload",
                        resolving);
                return new NominalEnumValue(
                        nominal.ownerUnitId(),
                        nominal.enumName(),
                        nominal.variant(),
                        nominal.tag(),
                        payload);
            }
            if (declared.name().equals("Future") && value instanceof OresFuture<?>
                    || declared.name().equals("Vector") && value instanceof List<?>) {
                return admitDeclaredValue(declared, value);
            }

            if (declared.name().equals("Array") || declared.name().equals("List")) {
                if (declared.arguments().size() != 1) return value;
                List<?> items = asSequence(value);
                ArrayList<Object> shaped = emptySequenceLike(items);
                for (int i = 0; i < items.size(); i++) {
                    shaped.add(shapeReturnedValue(declared.arguments().getFirst(), items.get(i), callable + "[" + i + "]", resolving));
                }
                return shaped;
            }

            // Preserve the exact number of Option layers: no implicit
            // flattening, no untyped payload, and no raw value masquerading
            // as a Some/None result at an unchecked execution boundary.
            if (declared.name().equals("Option")) {
                if (!(value instanceof OptionValue option)) {
                    throw returnTypeMismatch(callable, declared, value);
                }
                if (!option.present() || declared.arguments().isEmpty()) return option;
                return new OptionValue(true, shapeReturnedValue(
                        declared.arguments().getFirst(), option.value(), callable + ".Some", resolving));
            }

            if (declared.name().equals("bool") || declared.name().equals("Bool")) {
                if (!(value instanceof Boolean)) throw returnTypeMismatch(callable, declared, value);
                return value;
            }
            if (declared.name().equals("string") || declared.name().equals("String")) {
                if (!(value instanceof String)) throw returnTypeMismatch(callable, declared, value);
                return value;
            }
            if (java.util.Set.of("i8","i16","i32","i64","u8","u16","u32","u64","int","uint","bigint").contains(declared.name())) {
                if (!(value instanceof Number number) || !isIntegral(number)) throw returnTypeMismatch(callable, declared, value);
                return value;
            }
            if (java.util.Set.of("f32","f64","float","decimal").contains(declared.name())) {
                if (!(value instanceof Number)) throw returnTypeMismatch(callable, declared, value);
                return value;
            }
            if (java.util.Set.of("complex64","complex128","complex").contains(declared.name())) {
                if (!(value instanceof Number) && !(value instanceof Complex)) throw returnTypeMismatch(callable, declared, value);
                return value;
            }
            if (declared.name().equals("void")) {
                if (value != null) throw returnTypeMismatch(callable, declared, value);
                return null;
            }

            return value;
        }

        private Ast.TypeRef substituteReturnType(Ast.TypeRef ref, Map<String, Ast.TypeRef> substitutions) {
            Ast.TypeRef replacement = substitutions.get(ref.name());
            if (replacement != null && ref.arguments().isEmpty() && !ref.inferArguments()) return replacement;
            return new Ast.TypeRef(
                    ref.name(),
                    ref.arguments().stream().map(arg -> substituteReturnType(arg, substitutions)).toList(),
                    ref.inferArguments());
        }

        private IllegalArgumentException returnTypeMismatch(String callable, Ast.TypeRef declared, Object value) {
            return new IllegalArgumentException(callable + " returned " + (value == null ? "null" : value.getClass().getSimpleName())
                    + " but declared " + declared);
        }

        private List<?> asSequence(Object value) { if (value instanceof List<?> l) return l; if (value instanceof Object[] a) return List.of(a); throw new IllegalArgumentException("value is not sequence-destructurable"); }

        private void bindSequenceDestructure(
                Iterable<?> values,
                List<Ast.DestructureBinding> bindings,
                Env destination,
                String label) {
            List<Object> items = new ArrayList<>();
            try {
                for (Object value : values) {
                    context.schedulerSafepoint();
                    items.add(value);
                }
            } finally {
                closeIterable(values);
            }
            int restIndex = -1;
            for (int i = 0; i < bindings.size(); i++) {
                if (bindings.get(i).rest()) {
                    restIndex = i;
                    break;
                }
            }

            int fixedArity = restIndex >= 0 ? restIndex : bindings.size();
            if (restIndex < 0 && items.size() != fixedArity) {
                throw new IllegalArgumentException(label + " arity mismatch: value has " + items.size()
                        + " element(s), pattern has " + fixedArity);
            }
            if (restIndex >= 0 && items.size() < fixedArity) {
                throw new IllegalArgumentException(label + " arity mismatch: value has " + items.size()
                        + " element(s), pattern requires at least " + fixedArity + " before rest");
            }

            for (int i = 0; i < fixedArity; i++) {
                Ast.DestructureBinding binding = bindings.get(i);
                if (!binding.isDiscard()) destination.define(binding.name(), items.get(i), binding.kind());
            }
            if (restIndex >= 0) {
                Ast.DestructureBinding rest = bindings.get(restIndex);
                destination.define(
                        rest.name(),
                        new ArrayList<>(items.subList(restIndex, items.size())),
                        rest.kind());
            }
        }

        private Object destructureRestObject(Object value, Set<String> selectedMembers) {
            if (value instanceof Map<?, ?> map) {
                LinkedHashMap<String, Object> remainder = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) {
                        throw new IllegalArgumentException(
                                "object rest destructuring requires statically named string fields");
                    }
                    if (!selectedMembers.contains(key)) remainder.put(key, entry.getValue());
                }
                return Map.copyOf(remainder);
            }
            throw new IllegalArgumentException(
                    "object rest destructuring requires a statically known record value");
        }

        private Object destructureMember(Object value, String name, Env env) {
            if (value instanceof OresObject object) {
                OwnedField ownedField = object.owner.findField(
                        object.klass, name, classVisitSet());
                if (ownedField != null) {
                    object.owner.requireClassMemberVisible(
                            ownedField.field().visibility(),
                            ownedField.owner(),
                            env == null ? null : env.accessClass(),
                            "field",
                            ownedField.field().name());
                }
            }
            return destructureMember(value, name);
        }

        private Object destructureMember(Object value, String name) {
            if (value instanceof Map<?, ?> map) {
                if (!map.containsKey(name)) throw new IllegalArgumentException("object destructure missing member " + name);
                Object member = map.get(name);
                if (member == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "explicit struct field '" + name + "' is destructured before initialization");
                }
                return member;
            }
            if (value instanceof OresObject object) {
                if (!object.fields.containsKey(name)) throw new IllegalArgumentException("object destructure missing field " + name);
                Object field = object.fields.get(name);
                if (field == UNINITIALIZED_FIELD) {
                    throw new IllegalArgumentException(
                            "field '" + object.klass.name() + "." + name
                                    + "' is read before constructor initialization");
                }
                return field;
            }
            // The scoped view checks liveness, layout generation and field shape
            // itself, exactly as it does for value.name.
            if (value instanceof ReadonlyShapeLoan loan) return loan.read(name);
            throw new IllegalArgumentException("value is not object-destructurable");
        }
        private String display(Object value) { return CycleSafeDisplay.render(value); }
    }

    @FunctionalInterface private interface Invokable { Object call(List<Object> arguments); }
    private interface TailInvokable extends Invokable { }

    private record TailCallable(Evaluator owner, Invokable delegate, boolean declaredFuture, boolean namedSource) implements TailInvokable {
        @Override public Object call(List<Object> arguments) {
            return delegate.call(arguments);
        }
    }

    private static final class ImplicitSourceTaskScope {
        private final dev.oreslang.runtime.ExecutionContext.ExecutionId owner =
                Objects.requireNonNull(OresScheduler.currentExecutionContext(),
                        "source callable execution context").id();
        private TaskScope scope;
        private boolean retired;

        private TaskScope admit() {
            var execution = OresScheduler.currentExecutionContext();
            if (retired || execution == null || !owner.equals(execution.id())) {
                throw new SecurityException("source task scope requires its live owning execution");
            }
            if (scope == null) {
                scope = OresScheduler.requireCurrent().newTaskScope();
                scope.cancelSiblingsOnFailure(true);
            }
            return scope;
        }
    }

    private static final class Env {
        private static final Object MISSING = new Object();
        private static final Object MOVED_TASK_CAPTURE = new Object();
        private static final Object MOVED_MAP = new Object();
        private static final AtomicLong NEXT_SCOPE_EPOCH = new AtomicLong();
        private final long scopeEpoch;
        private final Env parent;
        private Evaluator.GuardCallBudget guardBudget;
        private final boolean descendantsNonLexical;
        private final Ast.ClassDecl accessClass;
        // Authenticated lexical method context, not a user-supplied self name.
        private Ast.ClassDecl instanceMethodOwner;
        // Declaration-origin boundary survives nlex lambdas, which intentionally
        // discard private-member authority but must not acquire file ambient scope.
        private final Ast.ClassDecl lexicalContainerClass;
        private final String lexicalModule;
        private final OresObject constructingObject;
        private final Map<String, Slot> slots = new HashMap<>();
        private final List<Evaluator.ReadonlyShapeLoan> readonlyShapeLoans = new ArrayList<>();
        private void registerReadonlyShapeLoan(Evaluator.ReadonlyShapeLoan loan) {
            readonlyShapeLoans.add(Objects.requireNonNull(loan));
        }
        private void revokeReadonlyShapeLoans() {
            for (Evaluator.ReadonlyShapeLoan loan : readonlyShapeLoans) loan.revoke();
            readonlyShapeLoans.clear();
        }
        // Logical structured scope follows the source continuation and captured
        // child Env across carrier migration; it is never a ThreadLocal token.
        private TaskScope structuredTaskScope;
        private ImplicitSourceTaskScope implicitTaskScope;
        private Env(Env parent) {
            this(
                    parent,
                    parent != null && parent.descendantsNonLexical,
                    parent == null ? null : parent.accessClass,
                    parent == null ? null : parent.constructingObject);
        }
        private Env(Env parent, boolean descendantsNonLexical) {
            this(
                    parent,
                    descendantsNonLexical,
                    parent == null || descendantsNonLexical ? null : parent.accessClass,
                    parent == null || descendantsNonLexical ? null : parent.constructingObject);
        }
        private Env(Env parent, boolean descendantsNonLexical, Ast.ClassDecl accessClass) {
            this(parent, descendantsNonLexical, accessClass, null);
        }
        private Env(
                Env parent,
                boolean descendantsNonLexical,
                Ast.ClassDecl accessClass,
                OresObject constructingObject) {
            this(parent, descendantsNonLexical, accessClass, constructingObject,
                    parent == null ? null : parent.lexicalModule);
        }
        private Env(
                Env parent,
                boolean descendantsNonLexical,
                Ast.ClassDecl accessClass,
                OresObject constructingObject,
                String lexicalModule) {
            this(parent, descendantsNonLexical, accessClass, constructingObject,
                    lexicalModule,
                    accessClass == null
                            ? (parent == null ? null : parent.lexicalContainerClass)
                            : accessClass);
        }

        private Env(
                Env parent,
                boolean descendantsNonLexical,
                Ast.ClassDecl accessClass,
                OresObject constructingObject,
                String lexicalModule,
                Ast.ClassDecl lexicalContainerClass) {
            long nextEpoch = NEXT_SCOPE_EPOCH.incrementAndGet();
            if (nextEpoch <= 0) {
                throw new IllegalStateException(
                        "runtime lexical scope epoch space exhausted");
            }
            this.scopeEpoch = nextEpoch;
            this.parent = parent;
            this.guardBudget = parent == null ? null : parent.guardBudget;
            this.descendantsNonLexical = descendantsNonLexical;
            this.accessClass = accessClass;
            this.instanceMethodOwner =
                    parent == null || descendantsNonLexical
                            ? null : parent.instanceMethodOwner;
            this.lexicalContainerClass = lexicalContainerClass;
            this.lexicalModule = lexicalModule;
            this.constructingObject = constructingObject;
            this.structuredTaskScope =
                    parent == null ? null : parent.structuredTaskScope;
            this.implicitTaskScope =
                    parent == null ? null : parent.implicitTaskScope;
        }

        private Env lexicalBoundaryOnly() {
            // This frame contains no user values and no receiver authority.
            // It preserves only compiler-approved declaration identity.
            return new Env(null, true, null, null, lexicalModule,
                    lexicalContainerClass);
        }
        private long scopeEpoch() { return scopeEpoch; }
        private boolean descendantsNonLexical() { return descendantsNonLexical; }
        private Ast.ClassDecl accessClass() { return accessClass; }
        private Ast.ClassDecl instanceMethodOwner() { return instanceMethodOwner; }
        private Ast.ClassDecl lexicalContainerClass() { return lexicalContainerClass; }
        private String lexicalModule() { return lexicalModule; }
        private boolean isInsideExplicitModule() {
            return lexicalModule != null && !Parser.ROOT_MODULE.equals(lexicalModule);
        }
        private boolean canInitialize(OresObject object) { return constructingObject == object; }
        private Env withStructuredTaskScope(TaskScope scope) {
            Env child = new Env(this);
            child.structuredTaskScope = Objects.requireNonNull(scope, "structured Task scope");
            return child;
        }
        private TaskScope structuredTaskScope() { return structuredTaskScope; }
        private void define(String name, Object value, Ast.BindingKind kind) {
            define(name, value, kind, null);
        }
        private void define(
                String name,
                Object value,
                Ast.BindingKind kind,
                Ast.ClassDecl staticClassView) {
            if (slots.putIfAbsent(name, new Slot(value, kind, staticClassView)) != null) {
                throw new IllegalArgumentException("duplicate binding " + name);
            }
        }
        private void reserve(String name, Ast.BindingKind kind) {
            if (slots.putIfAbsent(name, new Slot(MISSING, kind, null)) != null) throw new IllegalArgumentException("duplicate binding " + name);
        }
        private void initialize(String name, Object value) {
            Slot slot = slots.get(name);
            if (slot == null) throw new IllegalArgumentException("unknown binding " + name);
            slot.value = value;
        }
        private Slot lookupSlot(String name) {
            Slot slot = slots.get(name);
            return slot != null ? slot : parent == null ? null : parent.lookupSlot(name);
        }
        private void moveOwnedMap(String name, OresKeyedMap<?, ?> map) {
            Slot slot = lookupSlot(name);
            if (slot == null || slot.value != map) {
                throw new IllegalStateException("Map rt take requires one live exact source owner");
            }
            slot.value = MOVED_MAP;
        }
        private void requireLiveMapOwner(Ast.Expr receiver, OresKeyedMap<?, ?> map) {
            if (receiver instanceof Ast.MemberExpr field
                    && field.receiver() instanceof Ast.NameExpr actorSelf
                    && actorSelf.name().equals("self")) {
                Object current = lookup("self");
                if (current instanceof OresObject actor
                        && actor.klass.actorKind() != Ast.ActorKind.NONE
                        && actor.fields.get(field.member()) == map) {
                    return; // Actor-owned field within the authenticated turn.
                }
                throw new IllegalStateException("foreign or stale actor Map field denied");
            }
            if (!(receiver instanceof Ast.NameExpr name)) {
                throw new IllegalStateException(
                        "Map mutation requires a direct compiler-checked owner or loan");
            }
            Slot slot = lookupSlot(name.name());
            if (slot == null || slot.value != map) {
                throw new IllegalStateException(
                        "Map mutation through stale, moved, or foreign owner denied");
            }
        }
        private Ast.ClassDecl lookupStaticClassView(String name) {
            Slot slot = lookupSlot(name);
            return slot == null ? null : slot.staticClassView;
        }
        private Object lookup(String name) {
            Slot slot = slots.get(name);
            if (slot != null) {
                if (slot.value == MOVED_TASK_CAPTURE || slot.value == MOVED_MAP) {
                    throw new IllegalStateException(
                            "binding '" + name + "' was moved from this lexical scope");
                }
                return slot.value;
            }
            return parent == null ? MISSING : parent.lookup(name);
        }
        private void assign(String name, Object value) {
            Slot slot = slots.get(name);
            if (slot != null) {
                if (slot.kind != Ast.BindingKind.LET) throw new IllegalArgumentException("cannot reassign " + slot.kind.name().toLowerCase() + " binding " + name);
                slot.value = value;
                return;
            }
            if (parent != null) { parent.assign(name, value); return; }
            throw new IllegalArgumentException("unknown binding " + name);
        }
        private Env snapshot() {
            Env cp = new Env(
                    parent == null ? null : parent.snapshot(),
                    descendantsNonLexical,
                    accessClass,
                    null,
                    lexicalModule);
            cp.structuredTaskScope = structuredTaskScope;
            cp.implicitTaskScope = implicitTaskScope;
            cp.slots.putAll(slots);
            return cp;
        }

        private record MovedTaskSlot(Slot slot, Object value) { }

        private static final class DetachedTaskSnapshot {
            private final Env environment;
            private final ArrayList<MovedTaskSlot> moved;
            private boolean resolved;

            private DetachedTaskSnapshot(
                    Env environment,
                    ArrayList<MovedTaskSlot> moved) {
                this.environment =
                        Objects.requireNonNull(environment, "detached Task environment");
                this.moved = Objects.requireNonNull(moved, "moved Task slots");
            }

            private Env environment() {
                return environment;
            }

            private void commit() {
                if (resolved) {
                    throw new IllegalStateException(
                            "Task capture transfer was already resolved");
                }
                resolved = true;
                moved.clear();
            }

            private void rollback() {
                if (resolved) return;
                for (int i = moved.size() - 1; i >= 0; i--) {
                    MovedTaskSlot movedSlot = moved.get(i);
                    if (movedSlot.slot().value != MOVED_TASK_CAPTURE) {
                        throw new IllegalStateException(
                                "Task capture source changed before admission rollback");
                    }
                    movedSlot.slot().value = movedSlot.value();
                }
                moved.clear();
                resolved = true;
            }
        }

        private DetachedTaskSnapshot detachedTaskSnapshot(
                Map<String, Ast.TaskCaptureTransfer> admissions,
                long expectedParentScopeEpoch) {
            Objects.requireNonNull(admissions, "Task capture admissions");
            if (expectedParentScopeEpoch <= 0
                    || expectedParentScopeEpoch != scopeEpoch) {
                throw new IllegalStateException(
                        "Task capture transfer used a stale parent scope epoch");
            }
            preflightTaskCaptures(admissions);
            ArrayList<MovedTaskSlot> moved = new ArrayList<>();
            try {
                Env detached =
                        detachedTaskSnapshotUnchecked(admissions, moved);
                return new DetachedTaskSnapshot(detached, moved);
            } catch (RuntimeException | Error failure) {
                // Snapshot materialization is part of the submission
                // transaction. Even an allocation/runtime failure after the
                // first MOVE must restore every already-poisoned parent slot.
                for (int i = moved.size() - 1; i >= 0; i--) {
                    MovedTaskSlot movedSlot = moved.get(i);
                    if (movedSlot.slot().value == MOVED_TASK_CAPTURE) {
                        movedSlot.slot().value = movedSlot.value();
                    }
                }
                moved.clear();
                throw failure;
            }
        }

        private void preflightTaskCaptures(
                Map<String, Ast.TaskCaptureTransfer> admissions) {
            for (Map.Entry<String, Ast.TaskCaptureTransfer> entry
                    : admissions.entrySet()) {
                if (entry.getValue() == null) {
                    throw new IllegalStateException(
                            "Task capture admission has no transfer mode for '"
                                    + entry.getKey() + "'");
                }
                Slot source = lookupSlot(entry.getKey());
                if (source == null || source.value == MISSING) {
                    throw new IllegalStateException(
                            "ownership-checked Task capture '"
                                    + entry.getKey()
                                    + "' has no initialized runtime binding");
                }
                if (source.value == MOVED_TASK_CAPTURE) {
                    throw new IllegalStateException(
                            "ownership-checked Task capture '"
                                    + entry.getKey()
                                    + "' was already moved");
                }
            }
        }

        private Env detachedTaskSnapshotUnchecked(
                Map<String, Ast.TaskCaptureTransfer> admissions,
                ArrayList<MovedTaskSlot> moved) {
            LinkedHashMap<String, Ast.TaskCaptureTransfer> unresolvedParents =
                    new LinkedHashMap<>(admissions);
            for (String localName : slots.keySet()) {
                unresolvedParents.remove(localName);
            }

            Env cp = new Env(
                    parent == null
                            ? null
                            : parent.detachedTaskSnapshotUnchecked(
                                    unresolvedParents, moved),
                    descendantsNonLexical,
                    accessClass,
                    null,
                    lexicalModule);
            cp.structuredTaskScope = structuredTaskScope;
            cp.implicitTaskScope = implicitTaskScope;

            for (Map.Entry<String, Slot> entry : slots.entrySet()) {
                Ast.TaskCaptureTransfer transfer =
                        admissions.get(entry.getKey());
                if (transfer == null) continue;
                Slot source = entry.getValue();
                Object captured = source.value;

                // COPY types are statically proven immutable/synchronized
                // handles. MOVE preserves the exact runtime object/authority
                // identity and poisons the parent slot before the child can
                // run. No recursive cloning is used for ownership transfer.
                if (transfer == Ast.TaskCaptureTransfer.MOVE) {
                    moved.add(new MovedTaskSlot(source, captured));
                    source.value = MOVED_TASK_CAPTURE;
                }

                cp.slots.put(
                        entry.getKey(),
                        new Slot(
                                captured,
                                source.kind,
                                source.staticClassView));
            }
            return cp;
        }

        private boolean hasLiveMutexGuards() {
            if (!OresMutex.mayHaveLiveGuards()) return false;
            Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Slot slot : slots.values()) {
                if (containsLiveMutexGuard(slot.value, seen)) return true;
            }
            return parent != null && parent.hasLiveMutexGuards();
        }

        private static boolean containsLiveMutexGuard(Object value, Set<Object> seen) {
            if (value == null) return false;
            if (value instanceof OresMutex.Guard<?> guard) return !guard.released();
            if (!seen.add(value)) return false;

            if (value instanceof OptionValue option) {
                return option.present() && containsLiveMutexGuard(option.value(), seen);
            }
            if (value instanceof ResultValue result) {
                return containsLiveMutexGuard(result.value(), seen);
            }
            if (value instanceof GeneratorRuntime.Step<?> step) {
                return !step.done() && containsLiveMutexGuard(step.value(), seen);
            }
            if (value instanceof OresMutex.GuardFuture<?> future) {
                return future.isDone()
                        && !future.isCancelled()
                        && !future.isCompletedExceptionally()
                        && containsLiveMutexGuard(future.getNow(null), seen);
            }
            if (value instanceof OresObject object) {
                for (Object field : object.fields.values()) {
                    if (containsLiveMutexGuard(field, seen)) return true;
                }
                return false;
            }
            if (value instanceof List<?> list) {
                for (Object item : list) if (containsLiveMutexGuard(item, seen)) return true;
                return false;
            }
            if (value instanceof Set<?> set) {
                for (Object item : set) if (containsLiveMutexGuard(item, seen)) return true;
                return false;
            }
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (containsLiveMutexGuard(entry.getKey(), seen)
                            || containsLiveMutexGuard(entry.getValue(), seen)) return true;
                }
                return false;
            }
            if (value instanceof Object[] array) {
                for (Object item : array) if (containsLiveMutexGuard(item, seen)) return true;
            }
            return false;
        }

        private void releaseMutexGuards(boolean failed) {
            if (!OresMutex.mayHaveLiveGuards()) return;
            Set<Object> seen = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>());
            ArrayList<Throwable> releaseErrors = new ArrayList<>();
            for (Slot slot : slots.values()) {
                try {
                    releaseMutexGuardsInValue(slot.value, failed, seen, releaseErrors);
                } catch (RuntimeException | Error traversalFailure) {
                    // A broken aggregate traversal must not prevent another
                    // independent lexical slot's guards from being retired.
                    releaseErrors.add(traversalFailure);
                }
            }
            if (releaseErrors.isEmpty()) return;

            // Panic/host fatal errors must not be downgraded behind an earlier
            // ordinary release error. Keep every remaining release failure
            // separately as suppressed diagnostics.
            Throwable primary = releaseErrors.get(0);
            for (Throwable failure : releaseErrors) {
                if ((failure instanceof OresPanic || failure instanceof Error)
                        && !(primary instanceof OresPanic || primary instanceof Error)) {
                    primary = failure;
                    break;
                }
            }
            for (Throwable failure : releaseErrors) {
                if (failure != primary) primary.addSuppressed(failure);
            }
            if (primary instanceof RuntimeException runtime) throw runtime;
            if (primary instanceof Error error) throw error;
            throw new IllegalStateException("unexpected checked lock cleanup failure", primary);
        }

        private static void releaseMutexGuardsInValue(
                Object value, boolean failed, Set<Object> seen,
                ArrayList<Throwable> releaseErrors) {
            if (value == null) return;
            if (value instanceof OresMutex.Guard<?> guard) {
                // Even a throwing release must never be attempted twice when
                // another field/Option/list aliases the same guard.
                if (!seen.add(guard)) return;
                if (!guard.released()) {
                    try {
                        if (failed) guard.fail();
                        else guard.release();
                    } catch (RuntimeException | Error releaseFailure) {
                        releaseErrors.add(releaseFailure);
                    }
                }
                return;
            }
            if (!seen.add(value)) return;

            if (value instanceof OptionValue option) {
                if (option.present()) {
                    releaseMutexGuardsInValue(
                            option.value(), failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof ResultValue result) {
                releaseMutexGuardsInValue(
                        result.value(), failed, seen, releaseErrors);
                return;
            }
            if (value instanceof GeneratorRuntime.Step<?> step) {
                if (!step.done()) {
                    releaseMutexGuardsInValue(
                            step.value(), failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof OresMutex.GuardFuture<?> future) {
                if (!future.isDone()) {
                    future.cancel(true);
                    return;
                }
                if (!future.isCancelled() && !future.isCompletedExceptionally()) {
                    releaseMutexGuardsInValue(
                            future.getNow(null), failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof OresObject object) {
                for (Object field : object.fields.values()) {
                    releaseMutexGuardsInValue(
                            field, failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    releaseMutexGuardsInValue(
                            item, failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof Set<?> set) {
                for (Object item : set) {
                    releaseMutexGuardsInValue(
                            item, failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    releaseMutexGuardsInValue(
                            entry.getKey(), failed, seen, releaseErrors);
                    releaseMutexGuardsInValue(
                            entry.getValue(), failed, seen, releaseErrors);
                }
                return;
            }
            if (value instanceof Object[] array) {
                for (Object item : array) {
                    releaseMutexGuardsInValue(
                            item, failed, seen, releaseErrors);
                }
            }
        }
    }

    private static final class Slot {
        private Object value;
        private final Ast.BindingKind kind;
        private final Ast.ClassDecl staticClassView;
        private Slot(
                Object value,
                Ast.BindingKind kind,
                Ast.ClassDecl staticClassView) {
            this.value = value;
            this.kind = kind;
            this.staticClassView = staticClassView;
        }
    }

    private static final class ReturnSignal extends RuntimeException {
        private final Object value;
        private ReturnSignal(Object value) { super(null,null,false,false); this.value=value; }
    }

    private static final class BreakSignal extends RuntimeException {
        private BreakSignal() { super(null, null, false, false); }
    }

    private static final class ContinueSignal extends RuntimeException {
        private ContinueSignal() { super(null, null, false, false); }
    }

    private enum StartupPhase {
        CREATED,
        LINKED,
        INITIALIZING,
        READY,
        FAILED
    }

    private record Complex(double real, double imaginary) implements OresMutex.SharedState {
        @Override public Iterable<?> sharedStateChildren(){return List.of();}
        private Complex add(Complex o){return new Complex(real+o.real,imaginary+o.imaginary);}
        private Complex sub(Complex o){return new Complex(real-o.real,imaginary-o.imaginary);}
        private Complex mul(Complex o){return new Complex(real*o.real-imaginary*o.imaginary,real*o.imaginary+imaginary*o.real);}
        private Complex div(Complex o){double d=o.real*o.real+o.imaginary*o.imaginary;return new Complex((real*o.real+imaginary*o.imaginary)/d,(imaginary*o.real-real*o.imaginary)/d);}
        @Override public String toString(){return real+(imaginary<0?"":"+")+imaginary+"i";}
    }

    /**
     * Runtime representation for structural record values. It behaves as a Map
     * for structural reads while remaining immutable across aliases and async
     * detachment/copy boundaries. Concrete structs use mutable owned maps; the
     * static binding/borrow checker decides whether a particular reference may write.
     */
    /** Runtime tag for closed mutable struct values; never conflated with generic maps. */
    private static final class MutableStructValue
            extends LinkedHashMap<String, Object> {
        private MutableStructValue(Map<String, Object> initial) {
            super(initial);
        }
    }

    private static final class ReadonlyRecordValue
            extends java.util.AbstractMap<String, Object>
            implements OresMutex.SharedState {
        private final Map<String, Object> fields;
        private ReadonlyRecordValue(Map<String, Object> initial) {
            // Preserve declaration/inference order deterministically for AOT
            // layout, diagnostics and structural traversal.
            this.fields = java.util.Collections.unmodifiableMap(
                    new LinkedHashMap<>(initial));
        }
        @Override public Set<Entry<String, Object>> entrySet() { return fields.entrySet(); }
        @Override public Object get(Object key) { return fields.get(key); }
        @Override public boolean containsKey(Object key) { return fields.containsKey(key); }
        @Override public Iterable<?> sharedStateChildren() { return fields.values(); }
        @Override public String toString() { return CycleSafeDisplay.render(this); }
    }

    private record SourceActorState(
            ActorRuntime.ActorId ownerActorId,
            String actorTypeName,
            OresObject object)
            implements ActorRuntime.ActorOwnedGuestState {
        private SourceActorState {
            Objects.requireNonNull(ownerActorId, "ownerActorId");
            if (actorTypeName == null || actorTypeName.isBlank()) {
                throw new IllegalArgumentException(
                        "source actor type name cannot be blank");
            }
            Objects.requireNonNull(object, "object");
        }

        @Override public boolean serialReceive() {
            return object.klass.actorConcurrency().serialReceive();
        }

        @Override public boolean reentrantSourceReceive() {
            return !serialReceive() && object.klass.fields().isEmpty()
                    && object.klass.parents().isEmpty();
        }

        @Override public dev.oreslang.runtime.SealedScalarState sealedScalarState() { return object.sealed; }
        @Override public dev.oreslang.runtime.SealedOwnedState sealedOwnedState() { return object.ownedState; }
        @Override public void releaseState() {
            if (object.sealed != null) object.sealed.close();
            if (object.ownedState != null) object.ownedState.close();
            if (object.fields instanceof dev.oreslang.runtime.AttoActorStateFields words) words.close();
        }
    }

    /** JVM-local frozen owner; the immutable allocation stays live through every shared reference. */
    private static final class FrozenSharedOwner {
        private final OresObject payload;
        private FrozenSharedOwner(OresObject payload) { this.payload = payload; }
    }

    private static final class OresObject implements OresMutex.SharedState {
        private final Evaluator owner;
        private final Object allocationActorDomain;
        private final Ast.ClassDecl klass;
        private final Map<String,Object> fields;
        private dev.oreslang.runtime.SealedScalarState sealed;
        private dev.oreslang.runtime.SealedOwnedState ownedState;
        /** Minted only by HttpDispatchSnapshot after recursively freezing configuration. */
        private final boolean httpDispatchSnapshot;
        private OresObject(Evaluator owner, Ast.ClassDecl klass, Map<String,Object> fields) {
            this(owner, klass, fields, false);
        }
        private OresObject(Evaluator owner, Ast.ClassDecl klass, Map<String,Object> fields,
                           boolean httpDispatchSnapshot) {
            this.owner = owner;
            this.allocationActorDomain = ActorRuntime.currentActorExecutionDomain();
            this.klass = klass;
            this.fields = fields;
            this.httpDispatchSnapshot = httpDispatchSnapshot;
        }
        private boolean inAllocationDomain(OresContext context) {
            return owner.context == context && allocationActorDomain == ActorRuntime.currentActorExecutionDomain();
        }
        @Override public Iterable<?> sharedStateChildren(){return fields.values();}
        @Override public String toString() { return CycleSafeDisplay.render(this); }
    }


    /** Immutable positional tuple value; a List for runtime purposes, rendered as (a, b). */
    static final class TupleList extends java.util.AbstractList<Object> implements java.util.RandomAccess {
        private final List<Object> elements;
        TupleList(List<?> elements) { this.elements = java.util.Collections.unmodifiableList(new ArrayList<>(elements)); }
        @Override public Object get(int index) { return elements.get(index); }
        @Override public int size() { return elements.size(); }
    }

    /** Identity-aware bounded diagnostic rendering; not a serializer. */
    static final class CycleSafeDisplay {
        private static final int MAX_DEPTH = 64;
        private static final int MAX_NODES = 8192;
        private static final int MAX_CHARS = 65536;
        private static final String TRUNCATED = "<truncated>";

        private static boolean isPreludeProduct(OresObject object) {
            if (!(object.klass.name().equals("Pair") || object.klass.name().equals("Entry"))
                    || object.fields.size() != 2) return false;
            List<String> names = List.copyOf(object.fields.keySet());
            return (object.klass.name().equals("Pair") && names.equals(List.of("first", "second")))
                    || (object.klass.name().equals("Entry") && names.equals(List.of("key", "value")));
        }

        static String render(Object value) {
            State state = new State();
            state.append(value, 0);
            return state.output.toString();
        }

        private static final class State {
            private final StringBuilder output = new StringBuilder();
            private final IdentityHashMap<Object, Boolean> visiting = new IdentityHashMap<>();
            private int nodes;

            private void write(String value) {
                if (output.length() >= MAX_CHARS) return;
                int available = MAX_CHARS - output.length();
                if (value.length() > available) {
                    int prefix = Math.max(0, available - TRUNCATED.length());
                    output.append(value, 0, prefix);
                    if (available > prefix) output.append(TRUNCATED, 0, available - prefix);
                } else {
                    output.append(value);
                }
            }

            private void append(Object value, int depth) {
                if (output.length() >= MAX_CHARS) return;
                if (nodes >= MAX_NODES) {
                    write(TRUNCATED);
                    return;
                }
                ++nodes;
                if (depth > MAX_DEPTH) {
                    write(TRUNCATED);
                    return;
                }
                if (!(value instanceof OresObject
                        || value instanceof ReadonlyRecordValue
                        || value instanceof OptionValue
                        || value instanceof ResultValue
                        || value instanceof Map<?, ?>
                        || value instanceof List<?>
                        || value instanceof Set<?>
                        || value instanceof Object[])) {
                    write(value instanceof String str ? str : String.valueOf(value));
                    return;
                }
                if (visiting.put(value, Boolean.TRUE) != null) {
                    write("<cycle>");
                    return;
                }
                try {
                    if (value instanceof OresObject object && isPreludeProduct(object)) {
                        // Prelude products render positionally: Pair(widgets, 2).
                        write(object.klass.name());
                        write("(");
                        boolean first = true;
                        var fields = object.fields.values().iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !fields.hasNext()) break;
                            Object field = fields.next();
                            if (!first) write(", ");
                            first = false;
                            append(field, depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write(")");
                    } else if (value instanceof OresObject object) {
                        write(object.klass.name());
                        write("{");
                        boolean first = true;
                        var entries = object.fields.entrySet().iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !entries.hasNext()) break;
                            Map.Entry<String, Object> entry = entries.next();
                            if (!first) write(", ");
                            first = false;
                            write(entry.getKey());
                            write("=");
                            append(entry.getValue() == Evaluator.UNINITIALIZED_FIELD
                                    ? "<uninitialized>" : entry.getValue(), depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write("}");
                    } else if (value instanceof ReadonlyRecordValue readonly) {
                        write("record");
                        append(readonly.fields, depth + 1);
                    } else if (value instanceof OptionValue option) {
                        if (!option.present()) {
                            write("None");
                        } else {
                            write("Some(");
                            append(option.value(), depth + 1);
                            write(")");
                        }
                    } else if (value instanceof ResultValue result) {
                        write(result.ok() ? "Ok(" : "Err(");
                        if (!(result.ok() && result.value() == null)) append(result.value(), depth + 1);
                        write(")");
                    } else if (value instanceof Map<?, ?> map) {
                        write("{");
                        boolean first = true;
                        var entries = map.entrySet().iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !entries.hasNext()) break;
                            Map.Entry<?, ?> entry = entries.next();
                            if (!first) write(", ");
                            first = false;
                            append(entry.getKey(), depth + 1);
                            write("=");
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS) break;
                            append(entry.getValue(), depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write("}");
                    } else if (value instanceof TupleList tupleList) {
                        write("(");
                        boolean first = true;
                        var elements = tupleList.iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !elements.hasNext()) break;
                            Object element = elements.next();
                            if (!first) write(", ");
                            first = false;
                            append(element, depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write(")");
                    } else if (value instanceof List<?> list) {
                        write("[");
                        boolean first = true;
                        var elements = list.iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !elements.hasNext()) break;
                            Object element = elements.next();
                            if (!first) write(", ");
                            first = false;
                            append(element, depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write("]");
                    } else if (value instanceof Set<?> set) {
                        write("[");
                        boolean first = true;
                        var elements = set.iterator();
                        while (true) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS || !elements.hasNext()) break;
                            Object element = elements.next();
                            if (!first) write(", ");
                            first = false;
                            append(element, depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write("]");
                    } else if (value instanceof Object[] array) {
                        write("[");
                        for (int i = 0; i < array.length; i++) {
                            if (nodes >= MAX_NODES) { write(TRUNCATED); break; }
                            if (output.length() >= MAX_CHARS) break;
                            if (i != 0) write(", ");
                            append(array[i], depth + 1);
                            if (output.length() >= MAX_CHARS) break;
                        }
                        write("]");
                    }
                } finally {
                    visiting.remove(value);
                }
            }
        }
    }

    private record ImportedBinding(Ast.ImportDecl declaration, String sourceName) { }
    private record ImportedNamespace(Evaluator owner, Ast.ImportKind kind) { }
    private record ModuleFacade(Evaluator owner, Ast.ModuleDecl module) { }
    private record ClassFacade(Evaluator owner, Ast.ClassDecl klass) { }
    private record HostClassFacade(String className, Object symbol, boolean constructible) { }
    private record HostObjectFacade(Object value) {
        @Override public String toString() { return String.valueOf(value); }
    }
    /** Static receiver for the Bytes v1 constructors. */
    private static final class ByteBufferFactory {
        static final ByteBufferFactory INSTANCE = new ByteBufferFactory();
        private ByteBufferFactory() { }
    }
    /** Owned fixed-size mutable byte buffer (ByteBuffer.allocate). */
    private record GuestByteBuffer(byte[] bytes) {
        static final long MAX_SIZE = 1L << 20;
    }
    private static final class BytesFactory {
        static final BytesFactory INSTANCE = new BytesFactory();
        private BytesFactory() { }
    }

    private static int bytesIndex(Object value, String what) {
        if (!(value instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
            throw new IllegalArgumentException(what + " must be an integer");
        }
        return Math.toIntExact(n.longValue());
    }

    private static final class ChannelFactory {
        private Object create(List<Object> args) {
            requireOne(args, "Channel.new<T>");
            if (!(args.getFirst() instanceof Number number)) {
                throw new IllegalArgumentException("Channel.new<T> capacity must be an integer");
            }
            int capacity = Math.toIntExact(number.longValue());
            return new ChannelRuntime.Channel<>(capacity);
        }
    }

    private enum LocalQueueKind {
        INT, BOOL, STRING;
        static LocalQueueKind from(Ast.TypeRef type) {
            if (type.isBorrow() || type.inferArguments() || !type.arguments().isEmpty())
                throw new IllegalArgumentException("invalid local queue payload type");
            return switch (type.name()) {
                case "int" -> INT;
                case "bool" -> BOOL;
                case "string", "String" -> STRING;
                default -> throw new IllegalArgumentException("unsupported local queue payload type");
            };
        }
    }

    private record LocalScalarQueue(LocalQueueKind kind, BoundedQueueRuntime<Object> queue) {
        void requirePayload(Object payload) {
            boolean valid = switch (kind) {
                case INT -> payload instanceof Long || payload instanceof Integer
                        || payload instanceof Short || payload instanceof Byte;
                case BOOL -> payload instanceof Boolean;
                case STRING -> payload instanceof String;
            };
            if (!valid) throw new IllegalArgumentException("BoundedQueue payload does not match its construction type");
        }
    }

    private static final class BoundedQueueFactory {
        private Object create(Ast.CallExpr call, String member, List<Object> args) {
            if (!member.equals("new") || !call.typeArgumentsPresent() || call.typeArguments().size() != 1)
                throw new IllegalArgumentException("BoundedQueue.new<T> requires a direct explicit type argument");
            LocalQueueKind kind = LocalQueueKind.from(call.typeArguments().getFirst());
            if (args.size() < 1 || args.size() > 2) {
                throw new IllegalArgumentException(
                        "BoundedQueue.new<T> expects capacity and optional max_pending");
            }
            if (!(args.getFirst() instanceof Number capacityValue) || !(capacityValue instanceof Long || capacityValue instanceof Integer || capacityValue instanceof Short || capacityValue instanceof Byte)) {
                throw new IllegalArgumentException(
                        "BoundedQueue.new<T> capacity must be an integer");
            }
            int capacity = Math.toIntExact(capacityValue.longValue());
            if (args.size() == 1) {
                return new LocalScalarQueue(kind, new BoundedQueueRuntime<>(capacity));
            }
            if (!(args.get(1) instanceof Number maxPendingValue) || !(maxPendingValue instanceof Long || maxPendingValue instanceof Integer || maxPendingValue instanceof Short || maxPendingValue instanceof Byte)) {
                throw new IllegalArgumentException(
                        "BoundedQueue.new<T> max_pending must be an integer");
            }
            int maxPending = Math.toIntExact(maxPendingValue.longValue());
            return new LocalScalarQueue(kind, new BoundedQueueRuntime<>(capacity, maxPending));
        }
    }

    private static final class SelectCaseFactory {
        @SuppressWarnings({"rawtypes", "unchecked"})
        private Object read(List<Object> args) {
            requireOne(args, "SelectCase.read");
            if (!(args.getFirst() instanceof ChannelRuntime.Channel<?> channel)) {
                throw new IllegalArgumentException("SelectCase.read expects Channel<T>");
            }
            return ChannelRuntime.read((ChannelRuntime.Channel) channel);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private Object write(List<Object> args) {
            requireTwo(args, "SelectCase.write");
            if (!(args.getFirst() instanceof ChannelRuntime.Channel<?> channel)) {
                throw new IllegalArgumentException("SelectCase.write expects Channel<T> as first argument");
            }
            return ChannelRuntime.write(
                    (ChannelRuntime.Channel) channel,
                    args.get(1));
        }

        private Object future(List<Object> args) {
            requireOne(args, "SelectCase.future");
            if (!(args.getFirst() instanceof OresFuture<?> pending)) {
                throw new IllegalArgumentException(
                        "SelectCase.future requires an Oreslang Future<T>");
            }
            return ChannelRuntime.await(pending);
        }

        private Object defaultCase(List<Object> args) {
            requireZero(args, "SelectCase.default");
            return ChannelRuntime.defaultCase();
        }
    }

    private record SelectSetFactory(Evaluator owner) {
        private Object create(List<Object> args) {
            requireOne(args, "SelectSet.new");
            return owner.asSelectSet(args.getFirst());
        }
    }

    /** Plan construction copies values before publishing reusable descriptors. */
    private record SelectPlanFactory(Evaluator owner, boolean dynamic) {
        private Object create(List<Object> args) {
            String where = dynamic ? "DynamicSelectPlan.new" : "SelectPlan.new";
            requireOne(args, where);
            Object input = args.getFirst();
            if (input instanceof OresKeyedMap<?, ?> map)
                input = map.shallowSnapshot();
            if (input instanceof List<?> list) {
                ArrayList<ChannelRuntime.SelectCase> cases = new ArrayList<>();
                for (Object item : list) {
                    if (cases.size() == ChannelRuntime.MAX_SELECT_CASES) {
                        throw new ChannelRuntime.SelectAdmissionException(
                                "select plan case count exceeds maximum "
                                        + ChannelRuntime.MAX_SELECT_CASES);
                    }
                    cases.add(owner.requireSelectCase(item));
                }
                return dynamic
                        ? ChannelRuntime.DynamicSelectPlan.fromList(cases)
                        : ChannelRuntime.SelectPlan.from(cases);
            }
            if (input instanceof Map<?, ?> map) {
                LinkedHashMap<Object, ChannelRuntime.SelectCase> cases =
                        new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    Object key = Objects.requireNonNull(entry.getKey(), "select plan key");
                    if (cases.size() == ChannelRuntime.MAX_SELECT_CASES) {
                        throw new ChannelRuntime.SelectAdmissionException(
                                "select plan case count exceeds maximum "
                                        + ChannelRuntime.MAX_SELECT_CASES);
                    }
                    cases.put(key, owner.requireSelectCase(entry.getValue()));
                }
                return dynamic
                        ? new ChannelRuntime.DynamicSelectPlan<>(cases)
                        : ChannelRuntime.SelectPlan.fromMap(cases);
            }
            throw new IllegalArgumentException(
                    where + " requires a list or map of SelectCase values");
        }
    }

    private record SelectResultValue(
            int index,
            String operation,
            Object value) implements OresMutex.SharedState {
        @Override
        public Iterable<?> sharedStateChildren() {
            return value == null ? List.of() : List.of(value);
        }
    }
    /** Guest factory is intentionally limited to the compiler-checked i64 stage. */
    private enum AtomicFactory {
        INSTANCE;

        private Object create(List<Object> args) {
            requireOne(args, "Atomic.new");
            if (!(args.getFirst() instanceof Long value)) {
                throw new IllegalArgumentException("Atomic.new currently requires signed int");
            }
            return new AtomicI64Cell(value);
        }
    }

    private record GuestShardedCounter(OresContext owner, ShardedCounter counter) {
        private void requireAccess(OresContext current, String operation) {
            if (owner != current) throw new SecurityException("ShardedCounter belongs to another context");
            current.requireCapability(IsolatePolicy.Capability.SHARED_MEMORY, operation);
        }
    }

    private enum FutureFactory { INSTANCE }
    private enum BooleanOpsNamespace { INSTANCE }

    private record MutexFactory(boolean shared, OresContext context) {
        private Object create(List<Object> args) {
            requireOne(args, shared ? "SharedMutex.new" : "Mutex.new");
            if (shared) {
                context.requireCapability(IsolatePolicy.Capability.SHARED_MEMORY, "SharedMutex.new");
                Object value = args.getFirst();
                if (!runtimeSharedSafe(value, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))) {
                    throw new IllegalArgumentException(
                            "SharedMutex<T> runtime admission rejected non-shared-safe state");
                }
                return OresMutex.shared(value);
            }
            return OresMutex.local(args.getFirst());
        }

        private static boolean runtimeSharedSafe(Object value, Set<Object> seen) {
            if (value == null || value instanceof String || value instanceof Boolean || value instanceof Character
                    || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                    || value instanceof Float || value instanceof Double || value instanceof java.math.BigInteger
                    || value instanceof java.math.BigDecimal || value instanceof Enum<?> || value instanceof java.util.UUID
                    || value instanceof Complex || value instanceof ActorRuntime.ActorId || value instanceof ActorRuntime.ActorRef<?>) {
                return true;
            }

            if (value instanceof OresMutex.Local<?> || value instanceof OresMutex.Guard<?>
                    || value instanceof CompletionStage<?> || value instanceof Invokable
                    || value instanceof HostClassFacade || value instanceof HostObjectFacade) {
                return false;
            }

            // Nested shared locks require recursive publication and lock-order
            // semantics that are intentionally not part of the current model.
            if (value instanceof OresMutex.Shared<?>) return false;

            if (!seen.add(value)) return true;

            if (value instanceof NominalEnumValue nominal) {
                return nominal.payload() == null
                        || runtimeSharedSafe(nominal.payload(), seen);
            }
            if (value instanceof OptionValue option) {
                return !option.present() || runtimeSharedSafe(option.value(), seen);
            }
            if (value instanceof GeneratorRuntime.Step<?> step) {
                return step.done() || runtimeSharedSafe(step.value(), seen);
            }
            if (value instanceof ResultValue result) {
                return runtimeSharedSafe(result.value(), seen);
            }
            if (value instanceof OptionUnwrapError) return true;
            if (value instanceof ActorRuntime.Shared<?> readonly) {
                return runtimeSharedSafe(readonly.value(), seen);
            }
            if (value instanceof OresObject object) {
                for (Object field : object.fields.values()) {
                    if (!runtimeSharedSafe(field, seen)) return false;
                }
                return true;
            }
            if (value instanceof List<?> list) {
                for (Object item : list) if (!runtimeSharedSafe(item, seen)) return false;
                return true;
            }
            if (value instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!runtimeSharedSafe(entry.getKey(), seen) || !runtimeSharedSafe(entry.getValue(), seen)) return false;
                }
                return true;
            }
            if (value instanceof Object[] array) {
                for (Object item : array) if (!runtimeSharedSafe(item, seen)) return false;
                return true;
            }

            // Guest code has no unrestricted host access. Reject unknown host
            // values rather than silently turning SharedMutex into an escape
            // hatch for Java references.
            return false;
        }
    }
    private record OptionValue(boolean present, Object value) implements OresMutex.SharedState {
        @Override public Iterable<?> sharedStateChildren(){return present ? List.of(value) : List.of();}
        @Override public String toString(){return CycleSafeDisplay.render(this);}
    }
    private record ResultValue(boolean ok, Object value) implements OresMutex.SharedState {
        @Override public Iterable<?> sharedStateChildren(){
            return value == null ? List.of() : List.of(value);
        }
        @Override public String toString(){
            return CycleSafeDisplay.render(this);
        }
    }
    /**
     * Guest-visible value of an ordinary failure caught by `trap`: a bounded,
     * printable kind, type name and message. It never carries the host
     * exception, its cause chain or a stack trace across the trap boundary.
     */
    private record TrapError(String type, String message) {
        private static final int MAX_TEXT = 256;
        static TrapError of(Throwable failure) {
            return new TrapError(bounded(failure.getClass().getSimpleName()),
                    bounded(failure.getMessage() == null ? "" : failure.getMessage()));
        }
        private static String bounded(String text) {
            StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_TEXT));
            for (int i = 0; i < text.length() && out.length() < MAX_TEXT; i++) {
                char c = text.charAt(i);
                out.append(c >= 0x20 && c < 0x7f ? c : '?');
            }
            return out.toString();
        }
        @Override public String toString() { return "Error(" + type + ": " + message + ")"; }
    }
    /** `trap` success: a value that is already a Result is not wrapped again. */
    private static Object trapOk(Object value) {
        return value instanceof ResultValue result ? result : new ResultValue(true, value);
    }
    /** A typed ordinary guest throw preserves the original Error identity;
     *  legacy host failures retain the separately documented sanitizer path.
     *  Strict source admission remains closed until typed throw lowering.
     */
    private static ResultValue trapErr(Throwable failure) {
        // A trapped source throw yields its original Error (trap-result-v1).
        if (failure instanceof GuestThrow thrown) return new ResultValue(false, thrown.payload);
        if (failure instanceof dev.oreslang.runtime.GuestOrdinaryThrow guest) {
            return new ResultValue(false, guest.error());
        }
        return new ResultValue(false, TrapError.of(failure));
    }
    private enum StringNamespace { INSTANCE }

    /** Validate the complete loan before publishing any text. UTF-8 length
     * bounds the required host UTF-16 capacity, including surrogate pairs. */
    private static ResultValue decodeScalars(List<?> points) {
        long bytes = 0;
        int units = 0;
        for (Object item : points) {
            if (!(item instanceof Long || item instanceof Integer)) {
                throw new IllegalArgumentException("String.from_codepoints requires integer scalars");
            }
            long n = ((Number) item).longValue();
            if (n < 0 || n > Character.MAX_CODE_POINT || n >= 0xD800 && n <= 0xDFFF) {
                return new ResultValue(false, new TrapError("UnicodeError", "invalid Unicode scalar"));
            }
            bytes += n < 0x80 ? 1 : n < 0x800 ? 2 : n < 0x10000 ? 3 : 4;
            if (bytes > Integer.MAX_VALUE) {
                return new ResultValue(false, new TrapError("LengthError", "UTF-8 string too large"));
            }
            units += Character.charCount((int) n);
        }
        StringBuilder text = new StringBuilder(units);
        for (Object item : points) text.appendCodePoint(((Number) item).intValue());
        return new ResultValue(true, text.toString());
    }

    private enum IntNamespace { INSTANCE }
    private record OptionUnwrapError(String reason) {
        @Override public String toString(){return "OptionUnwrapError(" + reason + ")";}
    }
    private static final class OresPanic extends RuntimeException
            implements dev.oreslang.runtime.UntrappableTaskFailure {
        private OresPanic(String message) { super(message, null, true, false); }
    }

    /** The message of a guest Error payload (its `message` field), for diagnostics. */
    private static String guestErrorMessage(Object payload) {
        if (payload instanceof OresObject object && object.fields.get("message") instanceof String text) {
            return text;
        }
        return String.valueOf(payload);
    }

    /** Ordinary source `throw`: visits catch and trap boundaries; carries its Error. */
    private static final class GuestThrow extends RuntimeException {
        private final Object payload;
        private GuestThrow(Object payload) {
            super(guestErrorMessage(payload), null, true, false);
            this.payload = payload;
        }
    }

    /** Source `raise`: bypasses catch and trap; only a registered `recover` handles it. */
    private static final class GuestRaise extends RuntimeException
            implements dev.oreslang.runtime.UntrappableTaskFailure {
        private final Object payload;
        private GuestRaise(Object payload) {
            super(guestErrorMessage(payload), null, true, false);
            this.payload = payload;
        }
    }

    /** `cursor.next()` inside a recover handler: delegate to the next older handler. */
    private static final class RecoveryCursorNext extends RuntimeException {
        private RecoveryCursorNext() { super("recover cursor.next()", null, false, false); }
    }

    /** The guest value bound by `catch (e)` / returned by trap for a failure. */
    private static Object guestErrorValue(Throwable failure) {
        if (failure instanceof dev.oreslang.runtime.GuestOrdinaryThrow ordinary) return ordinary.error();
        if (failure instanceof GuestThrow thrown) return thrown.payload;
        if (failure instanceof GuestRaise raised) return raised.payload;
        return failure;
    }
    private static final class OresCastError extends RuntimeException {
        private OresCastError(String message) { super(message, null, false, false); }
    }
    private static List<Object> immutableIoStrings(List<Object> args) {
        // Only immutable host values may cross into an I/O worker.
        return args.stream().map(value -> (Object) requireString(value, "I/O argument")).toList();
    }

    private record FileSystemFacade(OresContext context) {
        private Object readText(List<Object> args) {
            return NativeIo.readText(context, requireStringArg(args, "fs.read_text"));
        }
        private Object writeText(List<Object> args) {
            requireTwo(args, "fs.write_text");
            NativeIo.writeText(
                    context,
                    requireString(args.get(0), "fs.write_text path"),
                    requireString(args.get(1), "fs.write_text value"));
            return null;
        }
        private Object writeTextAtomic(List<Object> args) {
            requireTwo(args, "fs.write_text_atomic");
            NativeIo.writeTextAtomic(
                    context,
                    requireString(args.get(0), "fs.write_text_atomic path"),
                    requireString(args.get(1), "fs.write_text_atomic value"));
            return null;
        }
        private Object writeTextDurableAtomic(List<Object> args) {
            requireTwo(args, "fs.write_text_durable_atomic_async");
            NativeIo.writeTextDurableAtomic(
                    context,
                    requireString(args.get(0), "fs.write_text_durable_atomic_async path"),
                    requireString(args.get(1), "fs.write_text_durable_atomic_async value"));
            return null;
        }
        private Object appendText(List<Object> args) {
            requireTwo(args, "fs.append_text");
            NativeIo.appendText(
                    context,
                    requireString(args.get(0), "fs.append_text path"),
                    requireString(args.get(1), "fs.append_text value"));
            return null;
        }
        private Object exists(List<Object> args) {
            return NativeIo.exists(context, requireStringArg(args, "fs.exists"));
        }
        private Object fileSize(List<Object> args) {
            return NativeIo.fileSize(context, requireStringArg(args, "fs.file_size"));
        }
        private Object listDir(List<Object> args) {
            return NativeIo.listDir(context, requireStringArg(args, "fs.list_dir"));
        }
        private Object isDir(List<Object> args) {
            return NativeIo.isDir(context, requireStringArg(args, "fs.is_dir"));
        }
        private Object isSymlink(List<Object> args) {
            return NativeIo.isSymlink(context, requireStringArg(args, "fs.is_symlink"));
        }
        private Object remove(List<Object> args) {
            NativeIo.remove(context, requireStringArg(args, "fs.remove"));
            return null;
        }
        private Object mkdirAll(List<Object> args) {
            NativeIo.createDirectories(context, requireStringArg(args, "fs.mkdir_all"));
            return null;
        }
    }

    private record NetworkFacade(OresContext context) {
        private Object connect(List<Object> args) {
            requireTwo(args, "network.connect");
            String host = requireString(args.get(0), "network.connect host");
            Object portValue = args.get(1);
            if (!(portValue instanceof Number number)) {
                throw new IllegalArgumentException("network.connect port must be an integer");
            }
            return NativeIo.connect(context, host, number.intValue());
        }
    }

    private record HttpFacade(OresContext context) {
        private Object getText(List<Object> args) {
            return NativeIo.httpGetText(context, requireStringArg(args, "http.get_text"));
        }
        private Object postText(List<Object> args) {
            requireTwo(args, "http.post_text");
            return NativeIo.httpPostText(
                    context,
                    requireString(args.get(0), "http.post_text url"),
                    requireString(args.get(1), "http.post_text body"));
        }
    }

    private record EnvFacade(OresContext context) {
        private Object get(List<Object> args) {
            String value = NativeIo.envGet(context, requireStringArg(args, "env.get"));
            return value == null ? new OptionValue(false, null) : new OptionValue(true, value);
        }
        private Object has(List<Object> args) {
            return NativeIo.envHas(context, requireStringArg(args, "env.has"));
        }
    }

    private record StdioFacade(OresContext context) {
        private Object print(List<Object> args) {
            return emitConsole(context, args, "stdio.print", "", false);
        }
        private Object println(List<Object> args) {
            return emitConsole(context, args, "stdio.println", "", true);
        }
        private Object log(List<Object> args) {
            return emitConsole(context, args, "stdio.log", " ", true);
        }
        private Object printlnAsync(List<Object> args) {
            return emitStdoutAsync(context, args, "stdio.println_async");
        }
    }
    private static Object emitConsole(OresContext context, List<Object> args, String operation, String separator, boolean newline) {
        context.requireCapability(IsolatePolicy.Capability.STDOUT, operation);
        if (args.size() > 32)
            throw new IllegalArgumentException(operation + " accepts at most 32 values");
        // The evaluator has already evaluated every argument in source order.
        // Render the complete record before publishing one output operation.
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) text.append(separator);
            text.append(CycleSafeDisplay.render(args.get(i)));
        }
        if (newline) text.append('\n');
        if (text.isEmpty()) return null;
        long started = dev.oreslang.runtime.CorePerf.start();
        try {
            context.output().print(text);
            context.output().flush();
        } finally {
            dev.oreslang.runtime.CorePerf.end(dev.oreslang.runtime.CorePerf.STDIO_WRITE, started);
        }
        return null;
    }
    private static Object emitStdoutAsync(OresContext context, List<Object> args, String operation) {
        context.requireCapability(IsolatePolicy.Capability.STDOUT, operation);
        requireOne(args, operation);
        // No guest objects cross the worker boundary; render on the owner turn.
        String text = CycleSafeDisplay.render(args.getFirst());
        return context.asyncStdio().logAsync(text + "\n");
    }
    private static Object emitStdout(OresContext context, List<Object> args, String operation, boolean newline) {
        context.requireCapability(IsolatePolicy.Capability.STDOUT, operation);
        requireOne(args, operation);
        String value = CycleSafeDisplay.render(args.getFirst());
        long started = dev.oreslang.runtime.CorePerf.start();
        try {
            if (newline) {
                context.output().println(value);
            } else {
                context.output().print(value);
                context.output().flush();
            }
        } finally {
            dev.oreslang.runtime.CorePerf.end(dev.oreslang.runtime.CorePerf.STDIO_WRITE, started);
        }
        return null;
    }
    private record StdoutFacade(OresContext context) {
        private Object write(List<Object> args) {
            return emitStdout(context, args, "stdio.stdout.write", false);
        }
        private Object println(List<Object> args) {
            return emitStdout(context, args, "stdio.stdout.println", true);
        }
        private Object printlnAsync(List<Object> args) {
            return emitStdoutAsync(context, args, "stdio.stdout.println_async");
        }
        private Object logAsync(List<Object> args) {
            context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.stdout.log_async");
            return context.asyncStdio().logAsync(renderLogLine(args));
        }
        private Object logListAsync(List<Object> args) {
            context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.stdout.logList_async");
            requireOne(args, "stdio.stdout.logList_async");
            return logAsync(expandArgumentSequence(args.getFirst(), "stdio.stdout.logList_async"));
        }
        private Object log(List<Object> args) {
            context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.stdout.log");
            String text = renderLogLine(args);
            long started = dev.oreslang.runtime.CorePerf.start();
            try {
                // One synchronized PrintWriter call per record prevents
                // synchronous and async multi-argument line interleaving.
                context.output().print(text);
                context.output().flush();
            } finally {
                dev.oreslang.runtime.CorePerf.end(dev.oreslang.runtime.CorePerf.STDIO_WRITE, started);
            }
            return null;
        }
        private Object logList(List<Object> args) {
            context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.stdout.logList");
            requireOne(args, "stdio.stdout.logList");
            return log(expandArgumentSequence(args.getFirst(), "stdio.stdout.logList"));
        }
        private static String renderLogLine(List<Object> args) {
            StringBuilder text = new StringBuilder();
            for (Object arg : args) text.append(CycleSafeDisplay.render(arg));
            return text.append('\n').toString();
        }
    }
    /** stdio.err: one-line diagnostic writes to the host error stream. */
    private record StderrFacade(OresContext context) {
        private void println(Object value) {
            context.requireCapability(IsolatePolicy.Capability.STDOUT, "stdio.err");
            System.err.println(CycleSafeDisplay.render(value));
        }
    }

    private record StdinFacade(OresContext context) {
        private Object readLine(List<Object> args) {
            context.requireCapability(IsolatePolicy.Capability.STDIN, "stdio.stdin.read_line");
            requireZero(args, "stdio.stdin.read_line");
            try {
                String value = context.input().readLine();
                return value == null ? new OptionValue(false, null) : new OptionValue(true, value);
            } catch (java.io.IOException failure) {
                throw new IllegalStateException("stdin read failed: " + failure.getMessage(), failure);
            }
        }
    }
    private record StdFacade(OresContext context) { }
    private record ProcessFacade(OresContext context) {
        private Object exit(List<Object> args) {
            requireOne(args, "std.process.exit");
            if (ActorRuntime.currentActorId().isPresent() || ActorRuntime.currentActorPolicy() != null) {
                throw new SecurityException("an actor cannot terminate its owning process");
            }
            context.requireCapability(IsolatePolicy.Capability.PROCESS_EXIT, "std.process.exit");
            Object value = args.getFirst();
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("std.process.exit requires an int");
            }
            long code = number.longValue();
            if (code < 0 || code > 255 || number.doubleValue() != (double) code) {
                throw new IllegalArgumentException("std.process.exit status must be in 0..255");
            }
            throw new ProcessExitSignal((int) code);
        }
        private String contextId(){context.requirePermission(dev.oreslang.runtime.RuntimePermissions.Permission.SYS,"context_id","process.context_id");return context.contextId().toString();}
        private Map<String,Object> descriptor(){context.requirePermission(dev.oreslang.runtime.RuntimePermissions.Permission.SYS,"descriptor","process.descriptor");return context.processDescriptor();}
        private Object shareReadonly(List<Object> args){context.requireCapability(IsolatePolicy.Capability.ACTOR_SHARE_READONLY,"process.share_readonly");requireOne(args,"process.share_readonly");return context.actors().shareReadonly(args.getFirst());}
        private Map<String,Object> gc(List<Object> args){context.requireCapability(IsolatePolicy.Capability.GC_CONTROL,"process.gc");requireZero(args,"process.gc");return context.garbageCollector().collectProcess().asMap();}
    }
    private record ActorFacade(OresContext context) {
        private Map<String,Object> gc(List<Object> args){requireZero(args,"actor.gc");return context.garbageCollector().collectCurrentActor().asMap();}
        private Object group(List<Object> args){
            return context.actorPubSub().group(requireStringArg(args, "actor.group"));
        }
    }
    private static List<Object> expandArgumentSequence(Object value,String name){
        if(value instanceof List<?> list)return new ArrayList<>(list);
        if(value instanceof Object[] array)return new ArrayList<>(java.util.Arrays.asList(array));
        throw new IllegalArgumentException(name+" requires an array/list/tuple value");
    }
    /** Task-handle members apply only to Futures made by a task { } block. */
    private static TaskHandle<?> requireOwnedTask(OresFuture<?> future, String member) {
        TaskHandle<?> handle = SourceTaskHandles.lookup(future);
        if (handle == null) {
            throw new IllegalArgumentException("Future." + member
                    + " is only available on a task { } handle; a borrowed Future cannot be cancelled by an observer");
        }
        return handle;
    }
    private static void requireZero(List<Object> args,String name){if(!args.isEmpty())throw new IllegalArgumentException(name+" expects no arguments");}
    private static void requireOne(List<Object> args,String name){if(args.size()!=1)throw new IllegalArgumentException(name+" expects one argument");}
    private static void requireTwo(List<Object> args,String name){if(args.size()!=2)throw new IllegalArgumentException(name+" expects two arguments");}
    private static String requireString(Object value,String name){if(!(value instanceof String text))throw new IllegalArgumentException(name+" expects a String");return text;}
    private static String requireStringArg(List<Object> args,String name){
        requireOne(args,name);
        if(!(args.getFirst() instanceof String message)) throw new IllegalArgumentException(name+" expects a String message");
        return message;
    }
}
