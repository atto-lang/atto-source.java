package dev.oreslang.types;

import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.compiler.LinkedFunctionContract;
import dev.oreslang.ast.CallableSelector;
import dev.oreslang.ast.CheckedDispatchPlansV1;
import dev.oreslang.compiler.AotDispatchPlannerV1;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.Types.Function;
import dev.oreslang.types.Types.DiscardFunction;
import dev.oreslang.types.Types.Borrow;
import dev.oreslang.types.Types.ClassNamespace;
import dev.oreslang.types.Types.Generic;
import dev.oreslang.types.Types.ListType;
import dev.oreslang.types.Types.Named;
import dev.oreslang.types.Types.Primitive;
import dev.oreslang.types.Types.Record;
import dev.oreslang.types.Types.AggregateKind;
import dev.oreslang.types.Types.SelfType;
import dev.oreslang.types.Types.StringLiteral;
import dev.oreslang.types.Types.Tuple;
import dev.oreslang.types.Types.TupleKind;
import dev.oreslang.types.Types.Union;
import dev.oreslang.types.Types.Type;
import dev.oreslang.types.Types.Unknown;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Static semantic pass run before Oreslang code is lowered/executed. */
public final class TypeChecker {
    // Keep the stage-one default-type allowlist consistent with concrete
    // compiler-known scalar and nominal constructors. Do not allocate it per
    // recursive validation node or admit arbitrary unresolved nominal names.
    private static final Set<String> GENERIC_DEFAULT_BUILTINS = Set.of(
            "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
            "int", "uint", "bigint", "f32", "f64", "float",
            "decimal", "complex64", "complex128", "complex",
            "bool", "Bool", "string", "String", "void", "null",
            "Symbol", "Bytes", "ByteBuffer", "Array", "List", "Vector", "Slice",
            "Tuple", "FixedArray", "FixedList",
            "ActorId", "ActorKind", "ActorMail", "ActorOutput",
            "ActorOutputStream", "Option", "Result", "Box", "Arc", "Weak",
            "Rc", "RefCell", "Mutex", "RwLock", "SharedMutex", "Atomic",
            "Channel", "Future", "Fnc", "Function",
            "HttpClientResponse", "HttpClientBody");

    // These nominal names carry VM-supplied mailbox identity or authority.
    // A user class/alias must not make the type checker treat its fields as
    // trusted ActorMail/ActorOutput metadata or its instances as ActorRef.
    private static final Set<String> SEALED_ACTOR_PROTOCOL_TYPES = Set.of(
            "ActorMail", "ActorOutput", "ActorOutputStream",
            "ActorRef", "ActorId", "ActorKind");

    /** Strict source-profile flag is local to this checker; never process-global. */
    private boolean strictAttoEquality;
    private final Set<Ast.RuntimeCallExpr> checkedCaughtRethrows =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean checkedI64Arithmetic;
    /** Selected lexical prelude profile; defaults to hosted Java for compatibility. */
    private AutomaticPrelude.Profile preludeProfile = AutomaticPrelude.Profile.HOSTED;
    /** Exact return spelling scoped to the checked source callable. */
    private Ast.TypeRef strictCallableReturnSource;

    private record ResolvedMethod(Ast.ClassDecl owner, Named ownerType, Ast.MethodDecl method) { }
    private record ResolvedInterfaceFunction(
            Ast.InterfaceDecl owner,
            Named ownerType,
            Ast.InterfaceFunctionDecl function) { }
    private record ResolvedField(Ast.ClassDecl owner, Named ownerType, Ast.FieldDecl field) { }
    /** Compile-time actor stream ports; not a second actor or scheduler. */
    private record StreamPorts(Type input, Type output) { }

    private record CallableTarget(Ast.ClassDecl owner, Ast.MethodDecl method) { }
    private final Map<String, LinkedHashMap<Integer, Ast.FunctionDecl>> functions = new HashMap<>();
    // Record statically resolved direct calls during type checking. Routines are
    // direct-call-only and may not occur on a recursive call-graph cycle.
    private final IdentityHashMap<Ast.FunctionDecl, Set<Ast.FunctionDecl>> staticFunctionCalls =
            new IdentityHashMap<>();
    private Ast.FunctionDecl currentFunction;

    private final Map<String, String> unqualifiedFunctionOwners = new HashMap<>();
    private final Map<String, Ast.ClassDecl> classes = new HashMap<>();
    private final Map<String, Ast.InterfaceDecl> interfaces = new HashMap<>();
    private final Map<String, Ast.TypeAliasDecl> typeAliases = new HashMap<>();
    // Foreign aliases are visible only while expanding a public field in
    // their declaring class, never as names available to importer source.
    private final IdentityHashMap<Ast.ClassDecl, Map<String, Ast.TypeAliasDecl>> linkedClassAliases = new IdentityHashMap<>();
    // Qualified class names admitted through an explicitly imported module alias.
    // Kept separate from classOwners so foreign class bodies are not revalidated
    // in the importing compilation unit.
    private final IdentityHashMap<Ast.ClassDecl, String> linkedClassNames = new IdentityHashMap<>();
    private Map<String, Ast.TypeAliasDecl> resolvingLinkedFieldAliases = Map.of();
    private final Set<String> hiddenLinkedAliasNames = new HashSet<>();
    private final Map<String, Ast.ModuleDecl> modules = new HashMap<>();
    /** Lexical compile-time type aliases local to the block currently being checked. */
    private Env currentTypeScope;
    /** Names declared by named inference, including aliases not yet initialized. */
    private final Set<String> inferredTypeNames = new HashSet<>();
    /** Short named inference is resolved only for otherwise unbound capitalized row type names. */
    private final IdentityHashMap<Ast.BindingStmt, String> shortInferredTypeNames = new IdentityHashMap<>();
    private NominalEnumRegistry.Registry nominalEnums;

    private final IdentityHashMap<Ast.ClassDecl, String> classOwners = new IdentityHashMap<>();
    private final IdentityHashMap<Ast.InterfaceDecl, String> interfaceOwners = new IdentityHashMap<>();
    private final IdentityHashMap<Ast.TypeAliasDecl, String> typeAliasOwners = new IdentityHashMap<>();
    private final IdentityHashMap<Ast.ClassDecl, Record> classShapeCache = new IdentityHashMap<>();
    // The slot arity inventory depends only on declarations, not specialization.
    // Cache successful results by declaration identity for this checker instance.
    private final IdentityHashMap<Ast.InterfaceDecl, Map<Ast.MethodArity, Integer>> interfaceArityCache = new IdentityHashMap<>();

    private final Set<String> ambiguousFunctions = new HashSet<>();
    private final Set<String> ambiguousClasses = new HashSet<>();
    private final Set<String> ambiguousInterfaces = new HashSet<>();
    private final Set<String> ambiguousTypeAliases = new HashSet<>();
    private final Set<String> importedValues = new HashSet<>();
    /** Imported module aliases whose concrete public functions are typed. */
    private final Set<String> partiallyLinkedModules = new HashSet<>();
    // Linker-proven public direct-only names are denial metadata, never callable slots.
    private final Map<String, String> linkedDirectOnlyValueDiagnostics = new HashMap<>();
    private final Set<String> linkedActorEntryNames = new HashSet<>();
    /** Explicit local import fnc aliases only, never wildcard imports. */
    private final Map<String, Ast.ImportDecl> importedFunctions = new HashMap<>();
    // import fnc bindings whose checked signature is linked; imports::f(...)
    // then types as a call into the synthetic $imports$ module.
    private final Set<String> linkedImportCallables = new HashSet<>();
    // Aliases of imported modules linked from other units: explicit
    // dependencies, so actors may use them (same-file modules they may not).
    private final Set<String> linkedModuleAliases = new HashSet<>();
    /** Both type-only and value imports occupy names short inference may not redefine. */
    private final Set<String> importedNames = new HashSet<>();
    private final Set<Ast.TypeAliasDecl> resolvingAliases = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** Identity guards recursive signature/value type queries across forward declarations. */
    private final Set<Ast.TypeRef> resolvingTypeQueries =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private Ast.ActorKind currentActorKind = Ast.ActorKind.NONE;
    private Ast.ClassDecl currentClassOwner;
    // Compiler-owned lexical instance context, never synthesized from a variable
    // merely named self (constructors and static methods do not qualify).
    private Ast.ClassDecl currentInstanceMethodOwner;
    // Only an actual constructor may initialize an otherwise fixed, initially
    // absent class field. Class methods never inherit constructor privileges.
    private Ast.ClassDecl currentConstructorOwner;
    // Possible writes to initially absent fixed fields. If arms have independent
    // ledgers and join by union. Other regions remain conservative.
    private Set<String> constructorFixedFieldWrites;
    private int repeatedConstructorExpressionDepth;
    // Unlike private-member access, declaration origin must survive nlex.
    private Ast.ClassDecl lexicalClassOrigin;
    // Source modules have their own lexical value namespace. File-level
    // declarations (the synthetic ROOT_MODULE) remain the composition root.
    private String currentLexicalModule;
    private boolean currentGenerator;
    private boolean currentAsyncCallable;
    /** Expected return type of the innermost enclosing callable body (for postfix `?`). */
    private Type currentReturnScope;
    private boolean currentMaySuspend;
    private boolean canonicalStdoutCheckOnly;
    private boolean canonicalStdoutWildcardImport;
    private final Set<Ast.CallExpr> canonicalStdoutSites = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private int loopDepth;
    private boolean inDiscardingSelectArm;
    private final List<String> warnings = new ArrayList<>();
    /** Identity-indexed call proofs, published only on successful type checking. */
    private final IdentityHashMap<Ast.CallExpr, CheckedDispatchPlansV1.Plan> checkedDispatchPlans =
            new IdentityHashMap<>();
    // Source width evidence is bound to the actual checked call identity.
    // Only fresh, exact, nongeneric ordinary class receivers qualify here.
    private final IdentityHashMap<Ast.CallExpr, String> checkedFreshMethodWidths =
            new IdentityHashMap<>();
    // Only a fully checked value match may publish this narrow width witness.
    // The lexical environment identity prevents reuse in another checking scope.
    private final IdentityHashMap<Ast.MatchExpr, Env> checkedIntMatchScopes =
            new IdentityHashMap<>();
    // Exact return-width evidence only after the actual linked call is checked.
    // Bind to the original call identity and lexical environment.
    private final IdentityHashMap<Ast.CallExpr, Env> checkedLinkedIntCallScopes =
            new IdentityHashMap<>();
    private final IdentityHashMap<Ast.CallExpr, Env> checkedTuplePipeIntScopes = new IdentityHashMap<>();

    private void recordCheckedDispatch(
            Ast.CallExpr call, AotDispatchPlannerV1.CallKind kind,
            String name, int arity, Ast.FunctionDecl function,
            Ast.ClassDecl receiverClass, Ast.MethodDecl method) {
        AotDispatchPlannerV1.Strategy strategy = AotDispatchPlannerV1.classify(
                new AotDispatchPlannerV1.Evidence(
                        kind, AotDispatchPlannerV1.ReceiverProof.NONE,
                        AotDispatchPlannerV1.Linkage.FROZEN_CODE_GENERATION, true));
        CheckedDispatchPlansV1.Plan plan = new CheckedDispatchPlansV1.Plan(
                kind, strategy, name, arity, function, receiverClass, method);
        plan.requireCallShape(call);
        CheckedDispatchPlansV1.Plan previous = checkedDispatchPlans.putIfAbsent(call, plan);
        if (previous != null && !plan.sameTargets(previous)) {
            throw new IllegalStateException(
                    "same checker call identity acquired incompatible dispatch targets");
        }
    }


    /** Non-fatal compiler diagnostics, detached from mutable checker state. */
    public record TypeCheckResult(
            Ast.Program program,
            List<String> warnings,
            Map<Ast.BindingStmt, String> shortInferredAliases) {
        public TypeCheckResult {
            warnings = List.copyOf(warnings);
            // BindingStmt is a value record. Two separately declared bindings
            // can compare equal, but they are not the same lexical declaration.
            // Retain AST identity instead of collapsing them in Map.copyOf().
            shortInferredAliases = java.util.Collections.unmodifiableMap(
                    new IdentityHashMap<>(shortInferredAliases));
        }

        public TypeCheckResult(Ast.Program program, List<String> warnings) {
            this(program, warnings, Map.of());
        }
    }
    /** The one explicit struct literal currently permitted to omit declared fields. */
    private Ast.ObjectExpr permittedPartialStructInitializer;

    public static Ast.Program check(Ast.Program program) {
        TypeCheckResult checked = checkTypesWithDiagnostics(program);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        return checked.program();
    }

    /** Type analysis only; executable admission must use OresCompiler.analyze. */
    public static Ast.Program checkTypes(Ast.Program program) {
        return checkTypesWithDiagnostics(program).program();
    }

    /**
     * Parsing effect annotations does not prove effect propagation or handler
     * discharge. Until the nominal Error hierarchy and all call paths carry
     * these rows, reject *before* annotation expansion or linked-type shape
     * projection could silently discard the metadata.
     */
    private static void rejectUnloweredCheckedEffects(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules())
            for (Ast.Decl declaration : module.declarations())
                if (declaration instanceof Ast.AttachedActorStateDecl)
                    throw new IllegalArgumentException("ATTACHED_STATE_LOWERING_UNSUPPORTED: static audit only");
        // Validate external receiver coherence before the still-mandatory
        // executable-lowering rejection. This pass confers no actor authority.
        ActorReceiverBinder.bind(program);
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.InterfaceDecl contract
                        && contract.declarationKind() == Ast.InterfaceKind.ACTOR_CONTRACT) {
                    throw new IllegalArgumentException(
                            "ACTOR_CONTRACT_WITNESS_UNSUPPORTED: '" + contract.name()
                                    + "' requires an actor-only checked contract witness");
                }
                if (declaration instanceof Ast.SingletonDecl) {
                    throw new IllegalArgumentException(
                            "ORES-SINGLETON-UNSUPPORTED: semantic check-only AST is not runtime-lowered");
                }
                if (declaration instanceof Ast.ExternalActorMethodDecl method) {
                    throw new IllegalArgumentException(
                            "EXTERNAL_ACTOR_RECEIVER_LOWERING_UNSUPPORTED: '" + method.name()
                                    + "' on actor '" + method.actorName()
                                    + "' requires actor-context authority, mailbox dispatch "
                                    + "and activation-generation fencing");
                }
                if (declaration instanceof Ast.StandaloneActorDecl actor) {
                    throw new IllegalArgumentException(
                            "STANDALONE_ACTOR_LOWERING_UNSUPPORTED: '" + actor.name()
                                    + "' parsed with receiver binding '" + actor.receiverName()
                                    + "' but requires checked actor context, mailbox dispatch, "
                                    + "state ownership and generation-fenced runtime lowering");
                }
                // Function throws(...)/raises(...)/panics(...) clauses are
                // admitted as declarations (v1: not yet a checked upper bound);
                // throw/raise/panic/recover statements carry the semantics.
                if (declaration instanceof Ast.StateContainerDecl state) {
                    throw new IllegalArgumentException(
                            "STATE_CONTAINER_MIR_UNSUPPORTED: '" + state.name()
                                    + "' is parsed with sealed state metadata but requires "
                                    + "checked ownership and critical read/write MIR lowering");
                }
                if (declaration instanceof Ast.VirtualActorDecl actor) {
                    // Stage-one typed scalar MIR rejects forged/unsafe protected
                    // body tokens before the generic executable-admission gate.
                    // Even a valid plan is NOT a runtime permit: no actor state
                    // loan, code image or typed dispatch is lowered yet.
                    if (!actor.methods().isEmpty()) {
                        try {
                            dev.oreslang.compiler.VirtualActorPortableMirV1.lower(actor).verify();
                            dev.oreslang.compiler.VirtualActorLogicalCallMirV1.lower(
                                    program.namespace(), module.name(), actor);
                        } catch (IllegalArgumentException invalidMir) {
                            throw new IllegalArgumentException(
                                    "VIRTUAL_ACTOR_MIR_UNSUPPORTED: " + invalidMir.getMessage(),
                                    invalidMir);
                        }
                    }
                    throw new IllegalArgumentException(
                            "VIRTUAL_ACTOR_MIR_UNSUPPORTED: '" + actor.name()
                                    + "' is parsed with logical identity metadata but requires "
                                    + "fenced activation, scheduler and CONTROL MIR lowering");
                }
                if (declaration instanceof Ast.GpuActorDecl actor) {
                    // Describe checked signature types for diagnostics, but do
                    // not promote opaque bodies to executable device MIR.
                    dev.oreslang.compiler.GpuActorSignatureHirV0.describe(actor);
                    throw new IllegalArgumentException(
                            "GPU_ACTOR_MIR_UNSUPPORTED: '" + actor.name()
                                    + "' has a distinct sealed GPU actor AST but requires "
                                    + "checked device-resident state ownership, GPU mailbox "
                                    + "scheduling, supervision and physical kernel lowering; "
                                    + "no implicit CPU fallback");
                }
            }
        }
    }

    /** Linked (imported) classes: effect metadata cannot be verified in this unit. */
    private static void rejectUnloweredCheckedClassEffects(Ast.ClassDecl klass) {
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.effects().isEmpty()) {
                throw new IllegalArgumentException(
                        "checked exceptional effect on method '" + klass.name() + "."
                                + method.name()
                                + "' is parsed but not yet enabled for type checking");
            }
        }
    }

    /** Linked (imported) contracts: effect metadata cannot be verified in this unit. */
    private static void rejectUnloweredCheckedInterfaceEffects(Ast.InterfaceDecl iface) {
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn && !fn.effects().isEmpty()) {
                throw new IllegalArgumentException(
                        "checked exceptional effect on interface method '" + iface.name()
                                + "." + fn.name()
                                + "' is parsed but not yet enabled for type checking");
            }
        }
    }

    /**
     * A parsed user method named handle_state is rejected by Parser, but
     * macros, linked ASTs and direct compiler API users can inject ClassDecl
     * objects without passing through Parser. Never allow such a forged
     * method to masquerade as the future compiler-owned state-loan intrinsic.
     */
    private static boolean isStateAccessIntrinsic(String name) {
        return Set.of("handle_state", "handle_state_ro", "handle_state_w", "state_ro", "state_w").contains(name);
    }

    private static void rejectForgedActorStateIntrinsic(Ast.ClassDecl actor) {
        if (actor.actorKind() != Ast.ActorKind.NONE
                && actor.methods().stream().anyMatch(m -> isStateAccessIntrinsic(m.name()))) {
            throw new IllegalArgumentException(
                    "ACTOR_STATE_INTRINSIC_FORGED: actor '" + actor.name()
                            + "' cannot define compiler-owned handle_state or state access aliases");
        }
        if (actor.methods().stream().anyMatch(Ast.MethodDecl::critical)) {
            throw new IllegalArgumentException(
                    "CRITICAL_ACTOR_STATE_LOWERING_UNSUPPORTED: class/actor '"
                            + actor.name() + "' contains an unlowered critical method");
        }
    }

    /**
     * All checked entrypoints MUST reject unlowered sealed state before any
     * macro/annotation expansion can project or rebuild an actor ClassDecl
     * with legacy 11-parameter constructors. This is not runtime lowering.
     */
    private static void rejectUnloweredSealedActorState(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.ClassDecl actor) {
                    rejectForgedActorStateIntrinsic(actor);
                    if (!actor.sealedStateFields().isEmpty()) {
                        throw new IllegalArgumentException(
                                "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: actor '"
                                        + actor.name() + "' requires compiler-sealed state ownership "
                                        + "and handle_state lowering; not yet enabled");
                    }
                }
            }
        }
    }

    /**
     * The canonical syntax reserves an explicit 'infer' result, but this Java
     * compiler cannot yet prove all return-path joins before ABI generation.
     * Reject it at both strict check entrypoints (including imported-unit
     * linking) rather than resolving it as an arbitrary nominal type.
     *
     * Do not inspect lambda expression bodies here: contextual lambda
     * inference has a separate contract and does not authorize named infer.
     */
    private static void rejectUnprovedStrictNamedReturns(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl function) {
                    rejectUnprovedNamedReturn(function.name(), function.returnType());
                } else if (declaration instanceof Ast.ClassDecl klass) {
                    for (Ast.MethodDecl method : klass.methods()) {
                        rejectUnprovedNamedReturn(klass.name() + "." + method.name(),
                                method.returnType());
                    }
                } else if (declaration instanceof Ast.InterfaceDecl iface) {
                    for (Ast.InterfaceMember member : iface.members()) {
                        if (member instanceof Ast.InterfaceFunctionDecl function) {
                            rejectUnprovedNamedReturn(iface.name() + "." + function.name(),
                                    function.returnType());
                        } else if (member instanceof Ast.InterfaceActorMethodDecl method) {
                            rejectUnprovedNamedReturn(iface.name() + "." + method.name(),
                                    method.returnType());
                        }
                    }
                } else if (declaration instanceof Ast.ExternalActorMethodDecl method) {
                    rejectUnprovedNamedReturn(method.actorName() + "." + method.name(),
                            method.returnType());
                }
            }
        }
    }

    private static void rejectUnprovedNamedReturn(String name, Ast.TypeRef result) {
        if (result != null && "infer".equals(result.name())
                && result.arguments().isEmpty() && !result.inferArguments()) {
            throw new IllegalArgumentException("E_RETURN_INFER: named callable '"
                    + name + "' requires a proven static return type before guest emission");
        }
    }

    public static TypeCheckResult checkTypesWithDiagnostics(Ast.Program program) {
        rejectUnloweredSealedActorState(program);
        return checkTypesWithDiagnostics(program, false);
    }

    /**
     * Explicit strict source profile. The normal linked/legacy checker stays
     * unchanged; strict callers must not bypass this path after parsing.
     */
    public static TypeCheckResult checkTypesWithDiagnostics(Ast.Program program, boolean strictAttoEquality) {
        return checkTypesWithDiagnostics(program, strictAttoEquality, AutomaticPrelude.Profile.HOSTED);
    }

    public static TypeCheckResult checkTypesWithDiagnostics(
            Ast.Program program, AutomaticPrelude.Profile preludeProfile) {
        return checkTypesWithDiagnostics(program, false, preludeProfile);
    }

    public static TypeCheckResult checkTypesWithDiagnostics(
            Ast.Program program, boolean strictAttoEquality,
            AutomaticPrelude.Profile preludeProfile) {
        return checkTypesWithDiagnostics(program, strictAttoEquality, preludeProfile, strictAttoEquality);
    }

    public static TypeCheckResult checkTypesWithDiagnostics(
            Ast.Program program, boolean strictAttoEquality,
            AutomaticPrelude.Profile preludeProfile, boolean checkedI64Arithmetic) {
        return checkTypesWithDiagnostics(program, strictAttoEquality, preludeProfile,
                checkedI64Arithmetic, false);
    }

    /** Check-only staging lane. Never returns an executable program capability.
     * Production type admission continues to reject new canonical writes until
     * full continuation, ownership and capability lowering is verified.
     */
    public static void checkCanonicalStdoutTypesAndOwnershipOnly(Ast.Program program) {
        checkTypesWithDiagnostics(program, false,
                AutomaticPrelude.Profile.HOSTED, false, true);
    }

    /** Closed metadata for already type/ownership-checked, unshadowed stdio sites.
     * This is a staging proof only: it does not authorize execution, grant I/O,
     * or attest that the compiler generated a safe continuation.
     */
    public enum BufferedStdioSite {
        STDOUT_WRITE, STDOUT_LINE, STDERR_WRITE, STDERR_LINE, STDMETA_WRITE, STDMETA_LINE
    }

    public static final class BufferedStdioParkingProof {
        private final Ast.Program program;
        private final Map<Ast.CallExpr, BufferedStdioSite> sites;
        private final boolean closedExecutable;

        private BufferedStdioParkingProof(Ast.Program program, Set<Ast.CallExpr> checked, boolean closedExecutable) {
            this.closedExecutable = closedExecutable;
            this.program = program;
            Map<Ast.CallExpr, BufferedStdioSite> identified = new IdentityHashMap<>();
            for (Ast.CallExpr call : checked) {
                // Only classify sites already accepted by the checker. Never
                // use a source spelling to discover or authorize new sites.
                Ast.MemberExpr method = (Ast.MemberExpr) call.callee();
                Ast.MemberExpr endpoint = (Ast.MemberExpr) method.receiver();
                boolean err = endpoint.member().equals("err") || endpoint.member().equals("stderr");
                boolean line = method.member().equals("write_line");
                boolean meta = endpoint.member().equals("meta") || endpoint.member().equals("stdmeta");
                identified.put(call, meta
                        ? (line ? BufferedStdioSite.STDMETA_LINE : BufferedStdioSite.STDMETA_WRITE)
                        : err ? (line ? BufferedStdioSite.STDERR_LINE : BufferedStdioSite.STDERR_WRITE)
                        : (line ? BufferedStdioSite.STDOUT_LINE : BufferedStdioSite.STDOUT_WRITE));
            }
            sites = java.util.Collections.unmodifiableMap(identified);
        }

        /** Lowering must consume the exact checked/expanded program. */
        public Ast.Program program() { return program; }
        public int size() { return sites.size(); }
        public boolean closedExecutable() { return closedExecutable; }

        /** Value-equal or foreign ASTs cannot replay this metadata. */
        public BufferedStdioSite site(Ast.Program candidate, Ast.CallExpr call) {
            return candidate == program ? sites.get(call) : null;
        }
    }

    public static BufferedStdioParkingProof checkCanonicalStdioParkingProof(Ast.Program program) {
        BufferedStdioParkingProof[] checked = new BufferedStdioParkingProof[1];
        checkTypesWithDiagnostics(program, false, AutomaticPrelude.Profile.HOSTED,
                false, true, proof -> checked[0] = proof, false);
        return java.util.Objects.requireNonNull(checked[0]);
    }

    /** Trusted host qualification lane only; ordinary compiler admission is unchanged. */
    public static BufferedStdioParkingProof checkClosedBufferedStdio(Ast.Program program, boolean checkedI64) {
        BufferedStdioParkingProof[] checked = new BufferedStdioParkingProof[1];
        checkTypesWithDiagnostics(program, false, AutomaticPrelude.Profile.HOSTED,
                checkedI64, true, proof -> checked[0] = proof, true);
        return java.util.Objects.requireNonNull(checked[0]);
    }

    private static TypeCheckResult checkTypesWithDiagnostics(
            Ast.Program program, boolean strictAttoEquality,
            AutomaticPrelude.Profile preludeProfile, boolean checkedI64Arithmetic,
            boolean canonicalStdoutCheckOnly) {
        return checkTypesWithDiagnostics(program, strictAttoEquality, preludeProfile,
                checkedI64Arithmetic, canonicalStdoutCheckOnly, null, false);
    }

    private static TypeCheckResult checkTypesWithDiagnostics(
            Ast.Program program, boolean strictAttoEquality,
            AutomaticPrelude.Profile preludeProfile, boolean checkedI64Arithmetic,
            boolean canonicalStdoutCheckOnly,
            java.util.function.Consumer<BufferedStdioParkingProof> proofSink, boolean closedExecutable) {
        if (preludeProfile == null) {
            throw new IllegalArgumentException("prelude profile cannot be null");
        }
        rejectUnloweredCheckedEffects(program);
        program = AnnotationExpander.expand(program);
        // Expansion can synthesize declarations; recheck before type or
        // structural projection can discard newly introduced effect rows.
        rejectUnloweredSealedActorState(program);
        rejectUnloweredCheckedEffects(program);
        if (strictAttoEquality) rejectUnprovedStrictNamedReturns(program);
        ReturnCleanupChecker.check(program);
        TypeChecker checker = new TypeChecker();
        checker.canonicalStdoutCheckOnly = canonicalStdoutCheckOnly;
        checker.strictAttoEquality = strictAttoEquality;
        checker.nominalEnums = NominalEnumRegistry.forProgram(program);
        checker.checkedI64Arithmetic = checkedI64Arithmetic || strictAttoEquality;
        checker.preludeProfile = preludeProfile;
        checker.validateImports(program);
        checker.collect(program);
        checker.validateSealedHierarchies();
        checker.validateDeclaredEffects(program);
        checker.validateSerializableClasses();
        checker.validate(program);
        if (canonicalStdoutCheckOnly) {
            BufferedStdioParkingProof proof = new BufferedStdioParkingProof(
                    program, checker.canonicalStdoutSites, closedExecutable);
            if (closedExecutable) ClosedBufferedStdioV1.validate(proof);
            OwnershipChecker.checkCanonicalStdoutOnly(program, checker.shortInferredTypeNames,
                    checker.canonicalStdoutSites, closedExecutable);
            if (closedExecutable) CheckedDispatchPlansV1.publish(program, checker.checkedDispatchPlans);
            if (proofSink != null) proofSink.accept(proof);
        } else {
            CheckedDispatchPlansV1.publish(program, checker.checkedDispatchPlans);
        }
        return new TypeCheckResult(program, checker.warnings, checker.shortInferredTypeNames);
    }

    /**
     * Checked compiler-owned snapshot of public nominal symbol origins.
     *
     * These are the declarations actually installed in TypeChecker's
     * symbol tables, not a separately guessed set of AST names. Short names
     * that resolve ambiguously across classes and interfaces are removed.
     * Type aliases are intentionally not nominal declarations: their
     * canonical expansion must be handled by a separate checked alias pass.
     */
    public record PublicNominalOrigin(String module, String symbol, boolean isInterface) { }

    /**
     * A verified public-symbol snapshot can only be created by this checker,
     * after its semantic and ownership passes. A public record constructor
     * would allow unverified clients to fabricate an allegedly checked result.
     */
    public static final class CheckedPublicNominals {
        private final Ast.Program program;
        private final Map<String, PublicNominalOrigin> resolvedNames;
        private final List<String> warnings;

        private CheckedPublicNominals(
                Ast.Program program, Map<String, PublicNominalOrigin> resolvedNames,
                List<String> warnings) {
            this.program = java.util.Objects.requireNonNull(program, "checked program");
            this.resolvedNames = Map.copyOf(resolvedNames);
            this.warnings = List.copyOf(warnings);
        }

        public Ast.Program program() { return program; }
        public Map<String, PublicNominalOrigin> resolvedNames() { return resolvedNames; }
        public List<String> warnings() { return warnings; }
    }

    /**
     * Like the standard compiler type pass, but retains the resolved nominal
     * symbol table after full semantic validation and ownership admission.
     * Imported nominal/linker proofs are not accepted by this local-only API.
     */
    public static CheckedPublicNominals checkTypesAndSnapshotPublicNominals(Ast.Program program) {
        if (!program.imports().isEmpty()) {
            throw new IllegalArgumentException(
                    "local nominal snapshot requires a fully linked import environment");
        }
        rejectUnloweredCheckedEffects(program);
        program = AnnotationExpander.expand(program);
        rejectUnloweredCheckedEffects(program);
        ReturnCleanupChecker.check(program);
        TypeChecker checker = new TypeChecker();
        checker.validateImports(program);
        checker.collect(program);
        checker.validate(program);
        OwnershipChecker.check(program);

        Map<String, PublicNominalOrigin> known = new LinkedHashMap<>();
        Set<String> conflicts = new HashSet<>();
        for (Map.Entry<String, Ast.ClassDecl> entry : checker.classes.entrySet()) {
            Ast.ClassDecl klass = entry.getValue();
            if (klass.visibility() != Ast.Visibility.PUBLIC
                    || !checker.classOwners.containsKey(klass)) continue;
            PublicNominalOrigin origin = new PublicNominalOrigin(
                    checker.classOwners.get(klass), klass.name(), false);
            insertNominalOrigin(known, conflicts, entry.getKey(), origin);
        }
        for (Map.Entry<String, Ast.InterfaceDecl> entry : checker.interfaces.entrySet()) {
            Ast.InterfaceDecl iface = entry.getValue();
            if (iface.visibility() != Ast.Visibility.PUBLIC
                    || !checker.interfaceOwners.containsKey(iface)) continue;
            PublicNominalOrigin origin = new PublicNominalOrigin(
                    checker.interfaceOwners.get(iface), iface.name(), true);
            insertNominalOrigin(known, conflicts, entry.getKey(), origin);
        }
        return new CheckedPublicNominals(program, known, checker.warnings);
    }

    private static void insertNominalOrigin(
            Map<String, PublicNominalOrigin> known,
            Set<String> conflicts, String key, PublicNominalOrigin origin) {
        if (conflicts.contains(key)) return;
        PublicNominalOrigin previous = known.putIfAbsent(key, origin);
        if (previous != null && !previous.equals(origin)) {
            known.remove(key);
            conflicts.add(key);
        }
    }

    /**
     * Restricted but real cross-file function type checking.
     *
     * The trusted linker must resolve exactly one public, ordinary,
     * non-generic, non-actor function per imported name before invoking this
     * method. The checker then uses those resolved signatures, not its
     * legacy Unknown import placeholder, to check direct calls and returns.
     * Other import kinds are explicitly unsupported by this admission path.
     */
    public static Ast.Program checkTypesWithLinkedFunctions(
            Ast.Program source, Map<String, Ast.FunctionDecl> linkedFunctions) {
        java.util.Objects.requireNonNull(source, "source");
        java.util.Objects.requireNonNull(linkedFunctions, "linkedFunctions");
        rejectUnloweredCheckedEffects(source);
        source = AnnotationExpander.expand(source);
        rejectUnloweredCheckedEffects(source);
        ReturnCleanupChecker.check(source);
        TypeChecker checker = new TypeChecker();
        checker.validateImports(source);
        checker.collect(source);

        Set<String> expected = new HashSet<>();
        for (Ast.ImportDecl imported : source.imports()) {
            if (imported.kind() != Ast.ImportKind.FUNCTION || imported.wildcard()) {
                throw new IllegalArgumentException(
                        "linked function checker admits explicit function imports only");
            }
            for (String name : imported.names()) {
                String local = ImportRules.localName(imported, name);
                if (!expected.add(local)) {
                    throw new IllegalArgumentException("duplicate linked callable name");
                }
            }
        }
        if (!expected.equals(linkedFunctions.keySet())) {
            throw new IllegalArgumentException(
                    "resolved linked functions must match imported callable bindings exactly");
        }

        for (Map.Entry<String, Ast.FunctionDecl> entry : linkedFunctions.entrySet()) {
            String local = entry.getKey();
            Ast.FunctionDecl fn = entry.getValue();
            LinkedFunctionContract.requirePrimitiveContract(fn);
            // Local declarations cannot override imported bindings. The
            // standard checker already diagnoses those conflicts, but assert
            // it again before adding foreign declarations to the lookup map.
            if (checker.functions.containsKey(local)
                    || checker.ambiguousFunctions.contains(local)) {
                throw new IllegalArgumentException("imported callable conflicts with local function");
            }
            checker.importedValues.remove(local);
            checker.putFunctionSlot(local, fn);
        }
        checker.validate(source);
        OwnershipChecker.check(source);
        return source;
    }

    /**
     * Checked, public, explicitly imported class declarations supply field
     * signatures to this compilation unit without importing foreign bodies.
     * A missing linked signature must remain Unknown (and fail on arithmetic)
     * rather than fabricating an integer or disabling type checking.
     */
    public static Ast.Program checkTypesWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases) {
        return checkTypesWithImportedClassesWithDiagnostics(
                program, linkedClasses, linkedAliases).program();
    }

    /** Proof metadata must cross both type and ownership passes in linked builds. */
    public static TypeCheckResult checkTypesWithImportedClassesWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases) {
        return checkTypesWithLinkedMetadataWithDiagnostics(
                program, linkedClasses, linkedAliases, Map.of());
    }

    /** Linked classes and module contracts share the same admission pipeline. */
    public static TypeCheckResult checkTypesWithLinkedMetadataWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases,
            Map<String, Ast.InterfaceDecl> linkedContracts) {
        return checkTypesWithLinkedMetadataWithDiagnostics(
                program, linkedClasses, linkedAliases, linkedContracts, false);
    }

    /**
     * Source-profile-aware linked type analysis. Strict equality checks must
     * survive the full cross-file metadata and annotation-expansion path.
     */
    public static TypeCheckResult checkTypesWithLinkedMetadataWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases,
            Map<String, Ast.InterfaceDecl> linkedContracts,
            boolean strictAttoEquality) {
        return checkTypesWithLinkedMetadataWithDiagnostics(program, linkedClasses,
                linkedAliases, linkedContracts, Map.of(), strictAttoEquality);
    }

    /**
     * As above, plus checked public signatures of explicitly imported source
     * modules (`import module m from ...`), keyed by local module alias. Their
     * public functions type `m.f(...)` calls exactly like same-file modules;
     * bodies stay in their own unit and private functions stay invisible.
     */
    public static TypeCheckResult checkTypesWithLinkedMetadataWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases,
            Map<String, Ast.InterfaceDecl> linkedContracts,
            Map<String, Ast.ModuleDecl> linkedModules,
            boolean strictAttoEquality) {
        return checkTypesWithLinkedMetadataWithDiagnostics(program, linkedClasses, linkedAliases,
                linkedContracts, linkedModules, Map.of(), strictAttoEquality);
    }

    /**
     * As above, plus the checked declarations behind explicit
     * {@code import fnc f from ...} bindings, keyed by local name. A linkable
     * signature types {@code imports::f(...)} exactly; others stay opaque.
     */
    public static TypeCheckResult checkTypesWithLinkedMetadataWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases,
            Map<String, Ast.InterfaceDecl> linkedContracts,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedImportFunctions,
            boolean strictAttoEquality) {
        return checkTypesWithLinkedMetadataWithDiagnostics(program, linkedClasses, linkedAliases,
                linkedContracts, linkedModules, linkedImportFunctions, strictAttoEquality, strictAttoEquality);
    }

    public static TypeCheckResult checkTypesWithLinkedMetadataWithDiagnostics(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Map<String, Ast.TypeAliasDecl>> linkedAliases,
            Map<String, Ast.InterfaceDecl> linkedContracts,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedImportFunctions,
            boolean strictAttoEquality, boolean checkedI64Arithmetic) {
        if (linkedImportFunctions == null) {
            throw new IllegalArgumentException("linked import functions cannot be null");
        }
        if (linkedModules == null) {
            throw new IllegalArgumentException("linked modules cannot be null");
        }
        if (linkedContracts == null) {
            throw new IllegalArgumentException("linked contracts cannot be null");
        }
        if (linkedClasses == null || linkedAliases == null) {
            throw new IllegalArgumentException("linked public classes/aliases cannot be null");
        }
        rejectUnloweredSealedActorState(program);
        rejectUnloweredCheckedEffects(program);
        for (Ast.ClassDecl linked : linkedClasses.values()) {
            rejectForgedActorStateIntrinsic(linked);
            if (!linked.sealedStateFields().isEmpty())
                throw new IllegalArgumentException(
                        "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: linked actor '"
                                + linked.name() + "' cannot export unlowered state");
            rejectUnloweredCheckedClassEffects(linked);
        }
        for (Ast.InterfaceDecl linked : linkedContracts.values()) {
            if (linked.declarationKind() == Ast.InterfaceKind.ACTOR_CONTRACT)
                throw new IllegalArgumentException(
                        "ACTOR_CONTRACT_WITNESS_UNSUPPORTED: linked actor-only contract '"
                                + linked.name() + "' is not ordinary interface authority");
            if (CoreTypeRegistry.protectedIdentity(linked.name())) {
                throw new IllegalArgumentException("E_PRELUDE_SPOOF: linked contract/trait cannot "
                        + "replace compiler-owned core identity " + linked.name());
            }
            rejectUnloweredCheckedInterfaceEffects(linked);
        }
        program = AnnotationExpander.expand(program);
        // Expansion can synthesize declarations; recheck before type or
        // structural projection can discard newly introduced effect rows.
        rejectUnloweredSealedActorState(program);
        rejectUnloweredCheckedEffects(program);
        if (strictAttoEquality) rejectUnprovedStrictNamedReturns(program);
        ReturnCleanupChecker.check(program);
        TypeChecker checker = new TypeChecker();
        checker.strictAttoEquality = strictAttoEquality;
        checker.nominalEnums = NominalEnumRegistry.forProgram(program);
        checker.checkedI64Arithmetic = checkedI64Arithmetic || strictAttoEquality;
        checker.validateImports(program);
        checker.collect(program);
        for (Map.Entry<String, Ast.ModuleDecl> entry : linkedModules.entrySet()) {
            String alias = entry.getKey();
            Ast.ModuleDecl module = entry.getValue();
            boolean imported = program.imports().stream().anyMatch(use ->
                    (use.kind() == Ast.ImportKind.MODULE && !use.wildcard()
                            && use.names().stream().anyMatch(name ->
                                    ImportRules.localName(use, name).equals(alias)))
                            // `import * as alias from "./file.atto"` links the
                            // file-root public declarations under the alias.
                            || (use.wildcard() && alias.equals(use.namespace())));
            if (!imported || module == null || checker.modules.containsKey(alias)) {
                throw new IllegalArgumentException(
                        "linked module was not uniquely imported: " + alias);
            }
            // Only concrete, effect-free signatures are linked. Anything else
            // (Any/generic/async/annotated callables, e.g. std/assert) keeps the
            // legacy opaque import behavior instead of a nominal mis-typing.
            Set<String> linkedNominals = linkedClasses.keySet();
            boolean allConcrete = module.declarations().stream()
                    .allMatch(d -> (d instanceof Ast.FunctionDecl fn
                            && (fn.visibility() != Ast.Visibility.PUBLIC
                                || linkableSignature(fn, linkedNominals)))
                            // Public module classes are linked as alias.X by
                            // the incremental compiler; private helpers and
                            // aliases are invisible to the importer.
                            || (d instanceof Ast.ClassDecl klass
                                && klass.actorKind() == Ast.ActorKind.NONE
                                && (klass.visibility() != Ast.Visibility.PUBLIC
                                    || linkedNominals.contains(alias + "." + klass.name())))
                            || d instanceof Ast.TypeAliasDecl);
            if (!allConcrete) {
                // Mixed modules (classes, generic or Any signatures) keep the
                // opaque import binding, but their concrete public functions
                // still type `alias.f(...)` calls.
                // Overloaded names stay opaque: a partial view could not
                // select among slots it does not fully know.
                Map<String, Integer> publicArity = new HashMap<>();
                for (Ast.Decl declaration : module.declarations()) {
                    if (declaration instanceof Ast.FunctionDecl fn
                            && fn.visibility() == Ast.Visibility.PUBLIC) {
                        publicArity.merge(fn.name(), 1, Integer::sum);
                    }
                }
                for (Ast.Decl declaration : module.declarations()) {
                    if (declaration instanceof Ast.FunctionDecl fn
                            && fn.visibility() == Ast.Visibility.PUBLIC
                            && publicArity.get(fn.name()) == 1) {
                        // Rejection-only metadata: never register a callable slot
                        // for a routine or scheduler-dispatched actor entry point.
                        String qualified = alias + "." + fn.name();
                        if (fn.actorKind() != Ast.ActorKind.NONE) {
                            checker.linkedActorEntryNames.add(qualified);
                            checker.linkedDirectOnlyValueDiagnostics.put(qualified,
                                    "actor callable '" + qualified
                                            + "' is scheduler-dispatched and cannot be extracted as a function value");
                        } else if (fn.kind() == Ast.CallableKind.ROUTINE) {
                            checker.linkedDirectOnlyValueDiagnostics.put(qualified,
                                    "routine '" + qualified
                                            + "' is direct-call-only and cannot be used as a first-class callable value");
                        }
                    }
                }
                for (Ast.Decl declaration : module.declarations()) {
                    if (declaration instanceof Ast.FunctionDecl fn
                            && fn.visibility() == Ast.Visibility.PUBLIC
                            && publicArity.get(fn.name()) == 1
                            && linkableSignature(fn, linkedNominals)) {
                        checker.putFunctionSlot(alias + "." + fn.name(), fn);
                        checker.partiallyLinkedModules.add(alias);
                    }
                }
                continue;
            }
            checker.importedValues.remove(alias);
            checker.modules.put(alias, module);
            checker.linkedModuleAliases.add(alias);
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn
                        && fn.visibility() == Ast.Visibility.PUBLIC) {
                    checker.putFunctionSlot(alias + "." + fn.name(), fn);
                }
            }
        }
        List<Ast.Decl> importCallables = new ArrayList<>();
        for (Map.Entry<String, Ast.FunctionDecl> entry : linkedImportFunctions.entrySet()) {
            String local = entry.getKey();
            Ast.FunctionDecl fn = entry.getValue();
            if (fn == null || !local.equals(fn.name())
                    || !checker.importedFunctions.containsKey(local)
                    || fn.visibility() != Ast.Visibility.PUBLIC
                    || !linkableSignature(fn, linkedClasses.keySet())) continue;
            checker.putFunctionSlot(Parser.IMPORTS_NAMESPACE + "." + local, fn);
            checker.linkedImportCallables.add(local);
            importCallables.add(fn);
        }
        if (!importCallables.isEmpty()) {
            checker.modules.put(Parser.IMPORTS_NAMESPACE, new Ast.ModuleDecl(
                    Parser.IMPORTS_NAMESPACE, List.of(), List.of(), importCallables));
        }
        for (Map.Entry<String, Ast.InterfaceDecl> entry : linkedContracts.entrySet()) {
            String localName = entry.getKey();
            Ast.InterfaceDecl declaration = entry.getValue();
            if (localName == null || localName.isBlank() || declaration == null
                    || declaration.visibility() != Ast.Visibility.PUBLIC
                    || (declaration.moduleContract() && !declaration.parents().isEmpty())) {
                throw new IllegalArgumentException("invalid linked contract/trait metadata");
            }
            boolean imported = program.imports().stream().anyMatch(use ->
                    !use.wildcard()
                            && switch (declaration.declarationKind()) {
                                case CONTRACT -> use.kind() == Ast.ImportKind.CONTRACT;
                                case TRAIT -> use.kind() == Ast.ImportKind.TRAIT;
                                case INTERFACE -> use.kind() == Ast.ImportKind.INTERFACE;
                                case ACTOR_CONTRACT -> false;
                            }
                            && use.names().contains(declaration.name())
                            && ImportRules.localName(use, declaration.name()).equals(localName));
            // Inherited interface metadata may be carried from the same
            // authenticated source unit by IncrementalCompiler. This does not
            // grant runtime authority or create a guest-callable exported type.
            boolean inherited = !declaration.moduleContract()
                    && localName.equals(declaration.name())
                    && linkedContracts.values().stream().anyMatch(other ->
                            other != declaration && !other.moduleContract()
                                    && other.parents().stream().anyMatch(parent ->
                                            parent.name().equals(declaration.name())));
            if ((!imported && !inherited)
                    || checker.interfaces.containsKey(localName)
                    || checker.ambiguousInterfaces.contains(localName)) {
                throw new IllegalArgumentException(
                        "linked contract/trait was not uniquely imported or inherited: " + localName);
            }
            Ast.InterfaceDecl local = new Ast.InterfaceDecl(
                    localName, declaration.visibility(), declaration.genericParameters(),
                    declaration.parents(), declaration.members(),
                    declaration.moduleContract(), declaration.declarationKind());
            checker.interfaces.put(localName, local);
        }
        for (Map.Entry<String, Ast.ClassDecl> entry : linkedClasses.entrySet()) {
            String name = entry.getKey();
            Ast.ClassDecl declaration = entry.getValue();
            if (name == null || declaration == null
                    || declaration.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException("invalid linked public class: " + name);
            }
            // Check both the import spelling and authenticated source origin;
            // a harmless local alias must not cloak a forged builtin identity.
            if (CoreTypeRegistry.protectedIdentity(name)
                    || CoreTypeRegistry.protectedIdentity(declaration.name())) {
                throw new IllegalArgumentException("E_PRELUDE_SPOOF: linked class identity '"
                        + name + "' / '" + declaration.name()
                        + "' cannot replace a compiler-owned core type");
            }

            String linkedModuleAlias = null;
            boolean importedDirectly = declaration.actorKind() == Ast.ActorKind.NONE
                    && program.imports().stream().anyMatch(use ->
                            use.kind() == Ast.ImportKind.CLASS && !use.wildcard()
                                    && use.names().stream().anyMatch(sourceName ->
                                            sourceName.equals(declaration.name())
                                                    && ImportRules.localName(use, sourceName).equals(name)));
            if (!importedDirectly && declaration.actorKind() == Ast.ActorKind.NONE) {
                int separator = name.lastIndexOf('.');
                if (separator > 0 && separator < name.length() - 1
                        && name.substring(separator + 1).equals(declaration.name())) {
                    String prefix = name.substring(0, separator);
                    boolean importedModule = program.imports().stream().anyMatch(use ->
                            (use.kind() == Ast.ImportKind.MODULE && !use.wildcard()
                                    && use.names().stream().anyMatch(sourceName ->
                                            ImportRules.localName(use, sourceName).equals(prefix)))
                                    || (use.wildcard() && prefix.equals(use.namespace())));
                    if (importedModule) linkedModuleAlias = prefix;
                }
            }

            // A checked actor signature is transport/protocol metadata, not
            // a transferable actor instance. Actor declarations require an
            // exact actor import; module namespaces never turn them into classes.
            Ast.ImportKind expectedKind = declaration.actorKind()
                    == Ast.ActorKind.NONE ? Ast.ImportKind.CLASS : Ast.ImportKind.ACTOR;
            boolean importedActor = declaration.actorKind() != Ast.ActorKind.NONE
                    && name.equals(declaration.name())
                    && program.imports().stream().anyMatch(use ->
                            use.kind() == expectedKind && !use.wildcard()
                                    && use.names().contains(name)
                                    && ImportRules.localName(use, name).equals(name));
            if ((!importedDirectly && linkedModuleAlias == null && !importedActor)
                    || checker.classes.containsKey(name)
                    || checker.ambiguousClasses.contains(name)) {
                throw new IllegalArgumentException(
                        "linked public class was not uniquely imported: " + name);
            }
            checker.classes.put(name, declaration);
            String previousName = checker.linkedClassNames.putIfAbsent(declaration, name);
            // One physical module imported under two module aliases (e.g.
            // canonical and legacy selectors) names one nominal type; a direct
            // class import under a second spelling is still rejected.
            if (previousName != null && !previousName.equals(name)
                    && !(linkedModuleAlias != null && previousName.endsWith("." + declaration.name()))) {
                throw new IllegalArgumentException(
                        "the same linked class cannot be imported through multiple names: "
                                + declaration.name());
            }
            Map<String, Ast.TypeAliasDecl> aliases =
                    linkedAliases.getOrDefault(name, Map.of());
            for (Map.Entry<String, Ast.TypeAliasDecl> alias : aliases.entrySet()) {
                if (alias.getKey() == null || alias.getValue() == null
                        || !alias.getKey().equals(alias.getValue().name())) {
                    throw new IllegalArgumentException("invalid private linked field type alias");
                }
                if (CoreTypeRegistry.protectedIdentity(alias.getKey())) {
                    throw new IllegalArgumentException("E_PRELUDE_SPOOF: linked private alias cannot "
                            + "replace compiler-owned core type " + alias.getKey());
                }
            }
            checker.linkedClassAliases.put(declaration, Map.copyOf(aliases));
            checker.hiddenLinkedAliasNames.addAll(aliases.keySet());
        }
        if (!linkedClasses.keySet().containsAll(linkedAliases.keySet())) {
            throw new IllegalArgumentException("orphaned linked class field alias metadata");
        }
        checker.validateSealedHierarchies();
        checker.validateDeclaredEffects(program);
        checker.validateSerializableClasses();
        checker.validate(program);
        CheckedDispatchPlansV1.publish(program, checker.checkedDispatchPlans);
        return new TypeCheckResult(program, checker.warnings, checker.shortInferredTypeNames);
    }

    private final Set<String> opaqueJsonBindings = new HashSet<>();

    private void validateImports(Ast.Program program) {
        canonicalStdoutWildcardImport = program.imports().stream().anyMatch(Ast.ImportDecl::wildcard);
        Set<String> exposed = new HashSet<>();
        Set<String> rootFunctions = new HashSet<>();
        Set<String> nonFunctionDeclarations = new HashSet<>();
        Set<String> localNames = new HashSet<>(Set.of(
                "stdio", "std", "process", "actor", "fs", "File", "network", "net", "http", "env",
                "print", "Some", "None", "Ok", "Err", "task_context", "task_cancel_requested", "And", "Or", "Xor", "BooleanOps",
                "Box", "Arc", "Weak", "Rc", "RefCell", "Mutex", "RwLock", "ByteBuffer",
                "SharedMutex", "Atomic", "Channel", "BoundedQueue", "QueueTicket", "QueuePush", "QueuePop", "SelectCase", "SelectSet", "SelectPlan", "DynamicSelectPlan", "SelectResult",
                "Object", "List", "Option", "Result", "Future",
                "HttpServer", "HttpExchange", "HttpHandler", "HttpResponse", "TcpConnection",
                "HttpClientResponse", "HttpClientBody",
                "ChildProcess", "ExitStatus", "ProcessOutput", "ProcessError",
                "ActorMail", "ActorOutput", "ActorOutputStream", "ActorId", "ActorKind", "ActorGroup", "Topic", "Subscription", "ActorStream", "StreamOperator",
                "Iterator", "AsyncIterator", "IteratorResult", "Generator", "AsyncGenerator",
                "int", "uint", "float", "decimal", "complex", "bool", "boolean", "String", "Symbol", "void",
                "self", "null"));
        Set<String> builtinNames = Set.copyOf(localNames);
        Set<String> userDeclaredNames = new HashSet<>();

        for (Ast.ModuleDecl module : program.modules()) {
            if (!module.name().equals(Parser.ROOT_MODULE)) {
                { localNames.add(module.name()); userDeclaredNames.add(module.name()); }
                nonFunctionDeclarations.add(module.name());
            }
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    { localNames.add(fn.name()); userDeclaredNames.add(fn.name()); }
                    if (module.name().equals(Parser.ROOT_MODULE)) {
                        rootFunctions.add(fn.name());
                    } else {
                        // Only a true root callable may coexist with an import.
                        // A module-owned declaration does not gain that exception.
                        nonFunctionDeclarations.add(fn.name());
                    }
                }
                else if (declaration instanceof Ast.ClassDecl klass) {
                    if (SEALED_ACTOR_PROTOCOL_TYPES.contains(klass.name())) {
                        throw new IllegalArgumentException(
                                klass.name() + " is a reserved actor protocol type; user classes cannot shadow it");
                    }
                    if (Set.of("HttpResponse", "HttpClientResponse", "HttpClientBody")
                            .contains(klass.name())) {
                        throw new IllegalArgumentException(
                                klass.name() + " is a sealed HTTP transport type; user classes cannot shadow it");
                    }
                    { localNames.add(klass.name()); userDeclaredNames.add(klass.name()); }
                    nonFunctionDeclarations.add(klass.name());
                }
                else if (declaration instanceof Ast.InterfaceDecl iface) {
                    { localNames.add(iface.name()); userDeclaredNames.add(iface.name()); }
                    nonFunctionDeclarations.add(iface.name());
                }
                else if (declaration instanceof Ast.FieldDecl field) {
                    { localNames.add(field.name()); userDeclaredNames.add(field.name()); }
                    nonFunctionDeclarations.add(field.name());
                }
                else if (declaration instanceof Ast.TypeAliasDecl alias) {
                    if (SEALED_ACTOR_PROTOCOL_TYPES.contains(alias.name())) {
                        throw new IllegalArgumentException(
                                alias.name() + " is a reserved actor protocol type; type aliases cannot shadow it");
                    }
                    if (alias.name().equals("HttpResponse")) {
                        throw new IllegalArgumentException(
                                "HttpResponse is a sealed transport response type; type aliases cannot shadow it");
                    }
                    { localNames.add(alias.name()); userDeclaredNames.add(alias.name()); }
                    nonFunctionDeclarations.add(alias.name());
                }
                else if (declaration instanceof Ast.EnumDecl enumeration) localNames.add(enumeration.name());
            }
        }

        for (Ast.ImportDecl imported : program.imports()) {
            ImportRules.validate(imported);
            if (imported.kind() == Ast.ImportKind.CLASS && !imported.wildcard()
                    && Set.of("alloc/json", "alloc/json.atto", "atto.alloc/json", "atto.alloc/json.atto")
                            .contains(imported.path())) {
                for (String selected : imported.names()) {
                    if (selected.equals("Json") || selected.equals("JsonValue")) {
                        opaqueJsonBindings.add(ImportRules.localName(imported, selected));
                    }
                }
            }
            for (String name : ImportRules.exposedBindings(imported)) {
                // An explicit import alias may not redirect a compiler-owned
                // ADT constructor/type to a user package or host interop symbol.
                if (CoreTypeRegistry.protectedIdentity(name)) {
                    throw new IllegalArgumentException("E_PRELUDE_SPOOF: explicit import cannot "
                            + "rebind compiler-owned prelude identity '" + name + "'");
                }
                if (!exposed.add(name)) throw new IllegalArgumentException("duplicate imported name '" + name + "'");
                importedNames.add(name);
                // `import module process from "std/process"` deliberately shadows
                // the builtin namespace of the same name (a user declaration of
                // that name still conflicts).
                boolean stdModuleShadowsBuiltin = imported.kind() == Ast.ImportKind.MODULE
                        && !imported.wildcard()
                        && builtinNames.contains(name)
                        && !userDeclaredNames.contains(name)
                        && dev.oreslang.stdlib.CoreLibrarySources.isStdImport(imported.path())
                        && imported.names().contains(name);
                if (localNames.contains(name) && !stdModuleShadowsBuiltin
                        && !(imported.kind() == Ast.ImportKind.FUNCTION
                                && !imported.wildcard()
                                && rootFunctions.contains(name)
                                && !nonFunctionDeclarations.contains(name)
                                && !builtinNames.contains(name))) {
                    throw new IllegalArgumentException(
                            "imported name '" + name + "' conflicts with a local or builtin name");
                }
                if (imported.kind() == Ast.ImportKind.FUNCTION && !imported.wildcard()) {
                    importedFunctions.put(name, imported);
                }
                // Cross-file imports are opaque to this per-unit typechecker.
                // Runtime-bearing imports enter the value namespace. Oreslang
                // classes also have a value-side constructor/static namespace,
                // but actors/interfaces/traits/structs/type aliases do not.
                if (!ImportRules.isTypeOnlyKind(imported.kind())
                        || imported.kind() == Ast.ImportKind.CLASS
                        || ImportRules.isJavaPath(imported.path())) {
                    importedValues.add(name);
                }
            }
        }
    }

    private void collect(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            if (modules.putIfAbsent(module.name(), module) != null) throw new IllegalArgumentException("duplicate module '" + module.name() + "'");
            for (Ast.Decl decl : module.declarations()) {
                if (decl instanceof Ast.FunctionDecl fn) {
                    putFunction(module.name(), fn);
                } else if (decl instanceof Ast.ClassDecl klass) {
                    rejectReservedSymbolTypeName(klass.name(), "class");
                    putQualified(classes, ambiguousClasses, module.name(), klass.name(), klass, "class");
                    classOwners.put(klass, module.name());
                } else if (decl instanceof Ast.InterfaceDecl iface) {
                    rejectReservedSymbolTypeName(iface.name(), "interface");
                    putQualified(interfaces, ambiguousInterfaces, module.name(), iface.name(), iface, "interface");
                    interfaceOwners.put(iface, module.name());
                } else if (decl instanceof Ast.TypeAliasDecl alias) {
                    rejectReservedSymbolTypeName(alias.name(), "type alias");
                    putQualified(typeAliases, ambiguousTypeAliases, module.name(), alias.name(), alias, "type alias");
                    typeAliasOwners.put(alias, module.name());
                }
            }
        }
    }

    private static void rejectReservedSymbolTypeName(String name, String declarationKind) {
        if (CoreTypeRegistry.protectedIdentity(name)) {
            throw new IllegalArgumentException("E_PRELUDE_SPOOF: compiler-owned prelude identity '"
                    + name + "' cannot be declared as " + declarationKind);
        }
        if ("Symbol".equals(name) || "Newable".equals(name)
                || "Atomic".equals(name) || "AtomicCompareExchange".equals(name)) {
            throw new IllegalArgumentException(name
                    + " is a reserved compiler-owned nominal type; cannot declare "
                    + declarationKind + " " + name);
        }
    }

    private void putFunction(String module, Ast.FunctionDecl fn) {
        if (CoreTypeRegistry.protectedIdentity(fn.name())) {
            throw new IllegalArgumentException("E_PRELUDE_SPOOF: compiler-owned prelude identity '"
                    + fn.name() + "' cannot be declared as a function");
        }
        String qualified = module + "." + fn.name();
        putFunctionSlot(qualified, fn);

        String owner = unqualifiedFunctionOwners.putIfAbsent(fn.name(), module);
        if (owner == null || owner.equals(module)) {
            if (!ambiguousFunctions.contains(fn.name())) putFunctionSlot(fn.name(), fn);
        } else {
            ambiguousFunctions.add(fn.name());
            functions.remove(fn.name());
        }
    }

    private void putFunctionSlot(String key, Ast.FunctionDecl fn) {
        LinkedHashMap<Integer, Ast.FunctionDecl> family =
                functions.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
        Ast.FunctionDecl previous = family.putIfAbsent(fn.parameters().size(), fn);
        if (previous != null) {
            throw new IllegalArgumentException(
                    "callable '" + key + "' already has arity " + fn.parameters().size()
                            + "; module/top-level overload identity is name + arity only; "
                            + "parameter types and return types do not participate");
        }
    }

    private static <T> void putQualified(Map<String, T> map, Set<String> ambiguous, String module, String name, T value, String kind) {
        String qualified = module + "." + name;
        if (map.putIfAbsent(qualified, value) != null) {
            throw new IllegalArgumentException("duplicate " + kind + " '" + qualified + "'; fnc/routine declarations cannot overload");
        }
        T previous = map.putIfAbsent(name, value);
        if (previous != null && previous != value) {
            ambiguous.add(name);
            map.remove(name);
        }
    }

    private void validate(Ast.Program program) {
        // Classes, traits/interfaces and transparent type aliases all occupy
        // the *type* namespace. Keeping them in distinct lookup maps must not
        // permit same-scope spelling collisions or ambiguous nominal identity.
        // Functions/bindings are checked separately in the value namespace.
        for (Ast.ModuleDecl module : program.modules()) {
            Map<String, String> types = new LinkedHashMap<>();
            for (Ast.Decl decl : module.declarations()) {
                String name;
                String category;
                if (decl instanceof Ast.ClassDecl klass) {
                    name = klass.name();
                    category = "class";
                } else if (decl instanceof Ast.InterfaceDecl iface) {
                    name = iface.name();
                    category = iface.moduleContract() ? "contract" : "interface/trait";
                } else if (decl instanceof Ast.TypeAliasDecl alias) {
                    name = alias.name();
                    category = "type alias";
                } else {
                    continue;
                }
                String previous = types.putIfAbsent(name, category);
                if (previous != null) {
                    throw new IllegalArgumentException(
                            "duplicate type namespace name '" + module.name() + "." + name
                                    + "' (" + previous + " versus " + category + ")");
                }
            }
        }
        // Local overload identity must be validated before class-shape
        // construction. Otherwise same-name/same-arity declarations whose
        // types differ can fail later as a generic structural conflict before
        // the language's arity-only overload rule is diagnosed.
        for (Ast.ClassDecl klass : classOwners.keySet()) validateLocalClassOverloads(klass);
        for (Ast.ClassDecl klass : classOwners.keySet()) validateInheritedClassOverloads(klass);
        for (Ast.ClassDecl klass : classOwners.keySet()) validateAbstractMethodSlots(klass);
        for (Ast.InterfaceDecl iface : interfaceOwners.keySet()) validateInterfaceAritySlots(iface, new LinkedHashSet<>());
        for (Ast.ClassDecl klass : classOwners.keySet()) classShape(klass, new LinkedHashSet<>());
        for (Ast.InterfaceDecl iface : interfaceOwners.keySet()) interfaceShape(iface, Set.copyOf(iface.genericParameters()), new LinkedHashSet<>());

        for (Ast.ModuleDecl module : program.modules()) {
            String previousModule = currentLexicalModule;
            currentLexicalModule = module.name();
            try {
                validateModuleValueNamespace(module);
                checkModuleAdherence(module);
                for (Ast.Decl decl : module.declarations()) {
                    if (decl instanceof Ast.FunctionDecl fn) checkFunction(module.name(), fn);
                    else if (decl instanceof Ast.ClassDecl klass) checkClass(module.name(), klass);
                    else if (decl instanceof Ast.InterfaceDecl iface) checkInterface(iface);
                    else if (decl instanceof Ast.TypeAliasDecl alias) {
                        Set<String> aliasGenerics = uniqueGenerics(alias.genericParameters(), "type alias " + alias.name());
                        resolve(alias.target(), aliasGenerics, null);
                    } else if (decl instanceof Ast.EnumDecl enumeration) {
                        for (Ast.EnumCase variant : enumeration.cases()) {
                            if (variant.payload() != null) {
                                Type payload = resolve(variant.payload(), Set.of(), null);
                                if (payload == Primitive.VOID) {
                                    throw new IllegalArgumentException(
                                            "enum case " + enumeration.name() + "." + variant.name()
                                                    + " cannot carry void");
                                }
                            }
                        }
                    }
                    else if (decl instanceof Ast.FieldDecl field) checkModuleBinding(field);
                }
            } finally {
                currentLexicalModule = previousModule;
            }
        }
        rejectRecursiveRoutines(program);
    }

    private void recordStaticFunctionCall(Ast.FunctionDecl target) {
        if (currentFunction == null) return;
        staticFunctionCalls.computeIfAbsent(currentFunction,
                ignored -> java.util.Collections.newSetFromMap(new IdentityHashMap<>())).add(target);
    }

    /**
     * Reject any statically resolved function-call cycle that reenters a routine,
     * including cycles through ordinary fncs. Tail-call lowering cannot make
     * recursive routines legal. Dynamic dispatch needs an additional runtime
     * reentry fence; this pass covers direct, arity-resolved function calls.
     */
    private void rejectRecursiveRoutines(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.FunctionDecl routine)
                        || routine.kind() != Ast.CallableKind.ROUTINE) continue;
                Set<Ast.FunctionDecl> visited =
                        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                java.util.ArrayDeque<Ast.FunctionDecl> pending = new java.util.ArrayDeque<>();
                pending.add(routine);
                visited.add(routine);
                while (!pending.isEmpty()) {
                    Ast.FunctionDecl caller = pending.removeFirst();
                    for (Ast.FunctionDecl callee : staticFunctionCalls.getOrDefault(caller, Set.of())) {
                        if (callee == routine) {
                            throw new IllegalArgumentException(
                                    "routine '" + module.name() + "." + routine.name()
                                            + "' cannot be recursive (directly or indirectly); "
                                            + "declare a fnc for recursive behavior");
                        }
                        if (visited.add(callee)) pending.addLast(callee);
                    }
                }
            }
        }
    }

    private void validateModuleValueNamespace(Ast.ModuleDecl module) {
        Map<String, String> categories = new LinkedHashMap<>();
        for (Ast.Decl decl : module.declarations()) {
            String name;
            String category;
            if (decl instanceof Ast.FunctionDecl fn) {
                name = fn.name();
                // FNC and ROUTINE share the same name+arity callable family.
                // Their kinds affect whether a value can be reified, not the slot key.
                // putFunctionSlot has already rejected any duplicate arity.
                category = "callable";
            } else if (decl instanceof Ast.ClassDecl klass) {
                name = klass.name();
                category = "class";
            } else if (decl instanceof Ast.FieldDecl field) {
                name = field.name();
                category = "binding";
            } else {
                continue; // interfaces and aliases occupy the type namespace
            }

            String previous = categories.putIfAbsent(name, category);
            if (previous != null && !previous.equals(category)) {
                throw new IllegalArgumentException(
                        "module value member '" + module.name() + "." + name
                                + "' is ambiguous between " + previous + " and " + category
                                + "; callable/class/binding names share one runtime value namespace");
            }
        }
    }

    private void checkModuleAdherence(Ast.ModuleDecl module) {
        for (Ast.Annotation annotation : module.annotations()) {
            if (annotation.name().equals("AdheresTo")) {
                throw new IllegalArgumentException("@AdheresTo is no longer valid for modules; use 'conforms <Contract>'");
            }
        }
        if (module.contracts().isEmpty()) return;
        Record actual = moduleShape(module);
        Set<String> seenContracts = new HashSet<>();
        for (Ast.TypeRef ref : module.contracts()) {
            if (!seenContracts.add(ref.name())) {
                throw new IllegalArgumentException("module '" + module.name() + "' lists contract '" + ref.name() + "' more than once");
            }
            Ast.InterfaceDecl contract = findInterface(ref.name());
            if (contract == null || !contract.moduleContract()) {
                throw new IllegalArgumentException("unknown module contract '" + ref.name() + "'");
            }
            Type resolvedRef = resolveModuleContractRef(ref, contract);
            if (!(resolvedRef instanceof Named namedRef)) {
                throw new IllegalArgumentException("module contract target must be a named contract type");
            }
            Record expectedTemplate = interfaceShape(contract, Set.copyOf(contract.genericParameters()), new LinkedHashSet<>());
            Record expected = (Record) substituteGenerics(expectedTemplate,
                    genericBindings(contract.genericParameters(), namedRef.arguments(), "contract " + contract.name()));
            if (!assignable(actual, expected)) {
                throw new IllegalArgumentException("module '" + module.name() + "' does not conform to contract '" + ref.name()
                        + "': expected " + expected + " but got " + actual);
            }
            validateModuleContractFields(module, contract, new LinkedHashSet<>());
        }
    }

    private void validateModuleContractFields(
            Ast.ModuleDecl module,
            Ast.InterfaceDecl contract,
            Set<Ast.InterfaceDecl> stack) {
        if (!stack.add(contract)) {
            throw new IllegalArgumentException("module contract inheritance cycle involving '" + contract.name() + "'");
        }

        for (Ast.TypeRef parentRef : contract.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent == null || !parent.moduleContract()) {
                throw new IllegalArgumentException(
                        "module contract '" + contract.name() + "' has invalid parent '" + parentRef.name() + "'");
            }
            validateModuleContractFields(module, parent, stack);
        }

        Map<String, Ast.FieldDecl> actualFields = new LinkedHashMap<>();
        for (Ast.Decl decl : module.declarations()) {
            if (decl instanceof Ast.FieldDecl field && field.visibility() == Ast.Visibility.PUBLIC) {
                actualFields.put(field.name(), field);
            }
        }

        for (Ast.InterfaceMember member : contract.members()) {
            if (member instanceof Ast.InterfaceActorDecl actorRequirement) {
                Ast.ClassDecl matching = null;
                for (Ast.Decl decl : module.declarations()) {
                    if (decl instanceof Ast.ClassDecl klass
                            && klass.name().equals(actorRequirement.name())) {
                        matching = klass;
                        break;
                    }
                }
                if (matching == null || matching.actorKind() == Ast.ActorKind.NONE
                        || matching.visibility() != Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "module '" + module.name() + "' is missing required public actor '"
                                    + contract.name() + "." + actorRequirement.name() + "'");
                }
                if (!matching.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "module '" + module.name() + "' generic actor '" + matching.name()
                                    + "' cannot satisfy non-generic contract actor requirement '"
                                    + contract.name() + "." + actorRequirement.name() + "'");
                }
                continue;
            }
            if (member instanceof Ast.InterfaceActorMethodDecl required) {
                // Static witness checking only. No implicit receiver body or
                // actor-state capability can be materialized by this contract.
                Ast.ClassDecl receiver = null;
                for (Ast.Decl decl : module.declarations()) {
                    if (decl instanceof Ast.ClassDecl klass
                            && klass.name().equals(required.actorName())) {
                        receiver = klass;
                        break;
                    }
                }
                if (receiver == null || receiver.actorKind() == Ast.ActorKind.NONE
                        || receiver.visibility() != Ast.Visibility.PUBLIC
                        || !receiver.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "module '" + module.name() + "' is missing required public non-generic actor '"
                                    + required.actorName() + "' for receiver method '"
                                    + required.name() + "'");
                }
                Ast.MethodDecl implementation = null;
                for (Ast.MethodDecl method : receiver.methods()) {
                    if (!method.isStatic() && method.name().equals(required.name())
                            && method.arity() == required.parameters().size()) {
                        implementation = method;
                        break;
                    }
                }
                if (implementation == null || implementation.isAbstract()) {
                    throw new IllegalArgumentException(
                            "actor '" + receiver.name() + "' is missing required receiver method '"
                                    + required.name() + "' of arity " + required.parameters().size());
                }
                if (required.visibility() == Ast.Visibility.PUBLIC
                        && implementation.visibility() != Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "actor '" + receiver.name() + "." + required.name()
                                    + "' must be public to satisfy its receiver contract");
                }
                if (implementation.async() || implementation.suspends()
                        || !implementation.genericParameters().isEmpty()
                        || !implementation.effects().isEmpty()
                        || implementation.structural()) {
                    throw new IllegalArgumentException(
                            "actor '" + receiver.name() + "." + required.name()
                                    + "' has unsupported receiver method effects or generics");
                }
                for (int index = 0; index < required.parameters().size(); index++) {
                    Ast.Param expectedParam = required.parameters().get(index);
                    Ast.Param actualParam = implementation.parameters().get(index);
                    if (actualParam.structural() || expectedParam.mutable() != actualParam.mutable()
                            || !resolve(expectedParam.type(), Set.of(), null)
                                    .equals(resolve(actualParam.type(), Set.of(), null))) {
                        throw new IllegalArgumentException(
                                "actor '" + receiver.name() + "." + required.name()
                                        + "' has incompatible parameter " + (index + 1));
                    }
                }
                if (!resolve(required.returnType(), Set.of(), null)
                        .equals(resolve(implementation.returnType(), Set.of(), null))) {
                    throw new IllegalArgumentException(
                            "actor '" + receiver.name() + "." + required.name()
                                    + "' has incompatible receiver contract return type");
                }
                continue;
            }
            if (!(member instanceof Ast.InterfaceFieldDecl required)) continue;
            Ast.FieldDecl actual = actualFields.get(required.name());
            if (actual == null) {
                throw new IllegalArgumentException(
                        "module '" + module.name() + "' is missing required contract field '" + contract.name()
                                + "." + required.name() + "'");
            }
            boolean actualRebindable = actual.bindingKind() == Ast.BindingKind.LET;
            boolean requiredRebindable = required.bindingKind() == Ast.BindingKind.LET;
            if (required.bindingKind() != null
                    && (actualRebindable != requiredRebindable
                            || actual.mutableReferent() != required.mutableReferent())) {
                throw new IllegalArgumentException(
                        "module '" + module.name() + "." + actual.name()
                                + "' has binding capabilities rebindable=" + actualRebindable
                                + ", mutableReferent=" + actual.mutableReferent()
                                + " but contract '" + contract.name()
                                + "' requires rebindable=" + requiredRebindable
                                + ", mutableReferent=" + required.mutableReferent());
            }
        }

        stack.remove(contract);
    }

    private Type resolveModuleContractRef(Ast.TypeRef ref, Ast.InterfaceDecl contract) {
        return resolveModuleContractRef(ref, contract, Set.of());
    }

    private Type resolveModuleContractRef(Ast.TypeRef ref, Ast.InterfaceDecl contract, Set<String> generics) {
        List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                ref, contract.genericParameters(), "contract " + contract.name());
        return new Named(qualifiedInterfaceName(contract),
                ordered.stream().map(arg -> resolve(arg, generics, null)).toList());
    }

    private Record moduleShape(Ast.ModuleDecl module) {
        Map<String, Type> members = new LinkedHashMap<>();
        Map<String, Integer> callableCounts = new HashMap<>();
        for (Ast.Decl decl : module.declarations()) {
            if (decl instanceof Ast.FunctionDecl fn
                    && fn.visibility() == Ast.Visibility.PUBLIC
                    && fn.actorKind() == Ast.ActorKind.NONE) {
                callableCounts.merge(fn.name(), 1, Integer::sum);
            }
        }
        for (Ast.Decl decl : module.declarations()) {
            if (decl instanceof Ast.FunctionDecl fn && fn.visibility() == Ast.Visibility.PUBLIC
                    && fn.actorKind() == Ast.ActorKind.NONE) {
                // Function values/contracts do not yet encode the suspends effect.
                // Keep suspending callables out of structural module shapes rather
                // than silently presenting them as ordinary synchronous slots.
                if (fn.suspends()) continue;
                Type signature = callableContractType(
                        fn.genericParameters(), fn.parameters(), fn.returnType(),
                        fn.async(), fn.suspends(), fn.generator(), Set.of(), null);
                if (fn.trapped() && signature instanceof Function trappedSignature) {
                    signature = new Function(
                            trappedSignature.parameters(),
                            trappedSignature.mutableParameters(),
                            trappedSignature.async(),
                            trapWrappedCallType(fn.async(), trappedSignature.result()),
                            trappedSignature.effects());
                }

                // Only concretely reifiable fnc declarations become raw
                // function-valued namespace members. Routines remain
                // direct-call-only, and generic fnc values still require
                // direct-call specialization because polymorphic function
                // values are not implemented.
                if (fn.kind() == Ast.CallableKind.FNC
                        && fn.genericParameters().isEmpty()
                        && callableCounts.getOrDefault(fn.name(), 0) == 1) {
                    mergeMember(members, fn.name(), signature, "module " + module.name());
                }
                mergeMember(members,
                        methodContractKey(fn.name(), fn.parameters().size(), fn.genericParameters().size()),
                        signature,
                        "module " + module.name());
            } else if (decl instanceof Ast.FieldDecl field && field.visibility() == Ast.Visibility.PUBLIC) {
                Type type = field.type() == null ? typeOf(field.initializer(), new Env(null), Set.of(), null) : resolve(field.type(), Set.of(), null);
                mergeMember(members, field.name(), type, "module " + module.name());
            }
        }
        return new Record(members);
    }

    private void checkInterface(Ast.InterfaceDecl iface) {
        Set<String> generics = uniqueGenerics(iface.genericParameters(), "interface " + iface.name());
        // Awaitability is nominal, never inferred from an arbitrary method
        // named get_future. Reserve the precise generic trait contract.
        if (iface.name().equals("HasFuture") && !iface.moduleContract()) {
            boolean valid = iface.genericParameters().size() == 1
                    && iface.parents().isEmpty() && iface.members().size() == 1
                    && iface.members().getFirst() instanceof Ast.InterfaceFunctionDecl method
                    // awaitability is a nominal capability, never a structural
                    // duck-typed witness inferred from a similarly named method.
                    && !method.structural()
                    && method.name().equals("get_future")
                    && method.parameters().isEmpty()
                    && method.genericParameters().isEmpty()
                    && method.returnType().name().equals("Future")
                    && !method.returnType().inferArguments()
                    && method.returnType().arguments().size() == 1
                    && method.returnType().arguments().getFirst().name()
                            .equals(iface.genericParameters().getFirst())
                    && method.returnType().arguments().getFirst().arguments().isEmpty()
                    && !method.returnType().arguments().getFirst().inferArguments();
            if (!valid) {
                throw new IllegalArgumentException(
                        "HasFuture<T> must declare exactly get_future(): Future<T>");
            }
        }
        Type interfaceSelf = iface.moduleContract() ? null : new SelfType(nominalInterfaceType(iface));

        Set<String> interfaceFieldNames = new LinkedHashSet<>();
        collectInterfaceFieldNames(iface, interfaceFieldNames, new LinkedHashSet<>());
        Set<String> interfaceMethodNames = new LinkedHashSet<>();
        collectInterfaceMethodNames(iface, interfaceMethodNames, new LinkedHashSet<>());
        // Actors occupy the module's nominal type and runtime value namespaces.
        // A contract cannot require both actor A and fnc/field A, even when
        // one of those obligations came from an inherited module contract.
        if (iface.moduleContract()) {
            Set<String> actorNames = new LinkedHashSet<>();
            collectModuleContractActorNames(iface, actorNames, new LinkedHashSet<>());
            for (String actorName : actorNames) {
                if (interfaceFieldNames.contains(actorName)
                        || interfaceMethodNames.contains(actorName)) {
                    throw new IllegalArgumentException(
                            "module contract actor requirement '" + iface.name() + "." + actorName
                                    + "' conflicts with a required field or callable");
                }
            }
        }
        for (String name : interfaceFieldNames) {
            if (interfaceMethodNames.contains(name)) {
                throw new IllegalArgumentException(
                        "interface member '" + iface.name() + "." + name
                                + "' cannot be both a field and a method across inheritance; "
                                + "member-value and direct-call syntax must remain unambiguous");
            }
        }

        Set<String> memberKeys = new HashSet<>();
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent == null) throw new IllegalArgumentException("unknown parent interface '" + parentRef.name() + "' for " + iface.name());
            if (iface.moduleContract() != parent.moduleContract()) {
                throw new IllegalArgumentException("interfaces and module contracts cannot extend each other");
            }
            if (iface.moduleContract()) resolveModuleContractRef(parentRef, parent, generics);
            else resolve(parentRef, generics, null);
        }

        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn) {
                String key = CallableSelector.instance(fn.name(), fn.parameters().size()).mangledName();
                if (!memberKeys.add(key)) throw new IllegalArgumentException("duplicate interface method '" + iface.name() + "." + fn.name() + "' with arity " + fn.parameters().size());
                Set<String> all = new HashSet<>(generics);
                for (String generic : fn.genericParameters()) {
                    if (!all.add(generic)) throw new IllegalArgumentException("duplicate/shadowed generic '" + generic + "' in interface " + iface.name() + "." + fn.name());
                }
                functionType(fn.parameters(), fn.returnType(), false, false, all, interfaceSelf);
            } else if (member instanceof Ast.InterfaceActorMethodDecl method) {
                if (!iface.moduleContract()) {
                    throw new IllegalArgumentException("receiver requirements are permitted only in module contracts");
                }
                if (!generics.isEmpty()) {
                    throw new IllegalArgumentException(
                            "generic module contract receiver methods require type-substitution witness lowering");
                }
                // These names are runtime/control-plane hooks or compiler-owned
                // intrinsics. Matching a source method may not establish a
                // mailbox-callable user API or grant supervisor authority.
                // on_start and tear_down already have checked actor-local
                // implementations. Requiring them is safe only as private,
                // synchronous, zero-argument void hooks: never as exported
                // mailbox-callable APIs. Other control hooks stay reserved.
                if (method.name().equals("on_start") || method.name().equals("tear_down")) {
                    if (method.visibility() != Ast.Visibility.PRIVATE
                            || !method.parameters().isEmpty()
                            || !method.returnType().name().equals("void")
                            || !method.returnType().arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "actor-local lifecycle contract hook '" + method.name()
                                        + "' must be private, zero-argument and return void");
                    }
                } else if (isStateAccessIntrinsic(method.name()) || Set.of("on_panic", "on_throw",
                        "on_throws", "on_raise", "on_recover",
                        "on_stop", "on_restart").contains(method.name())) {
                    throw new IllegalArgumentException(
                            "reserved actor lifecycle/control hook '" + method.name()
                                    + "' is not a mailbox receiver contract method");
                }
                // Unlike public mailbox-dispatched actor APIs, receive is a
                // runtime-owned, actor-local entry point. A module contract
                // must never turn it into a public method or permit an
                // arbitrary argument shape that the scheduler cannot deliver.
                if (method.name().equals("receive")) {
                    if (method.visibility() != Ast.Visibility.PRIVATE
                            || method.parameters().size() != 1
                            || !method.parameters().getFirst().type().name().equals("ActorMail")
                            || method.parameters().getFirst().type().arguments().size() != 1
                            || method.parameters().getFirst().type().inferArguments()
                            || !method.returnType().name().equals("void")
                            || !method.returnType().arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "actor mailbox receiver contract 'receive' must be private, "
                                        + "accept exactly one ActorMail<T>, and return void");
                    }
                }
                Set<String> declaredActors = new LinkedHashSet<>();
                collectModuleContractActorNames(iface, declaredActors, new LinkedHashSet<>());
                if (!declaredActors.contains(method.actorName())) {
                    throw new IllegalArgumentException(
                            "receiver method '" + method.name() + "' refers to unrequired actor '"
                                    + method.actorName() + "'; declare actor " + method.actorName() + ";");
                }
                String key = "actor-mtd:" + method.actorName() + ":" + method.name()
                        + "#" + method.parameters().size();
                if (!memberKeys.add(key)) {
                    throw new IllegalArgumentException(
                            "duplicate contract receiver method slot '" + method.actorName()
                                    + "." + method.name() + "' with arity " + method.parameters().size());
                }
                for (Ast.Param param : method.parameters()) {
                    if (param.structural()) {
                        throw new IllegalArgumentException(
                                "structural argument cannot cross an actor receiver boundary");
                    }
                    resolveParam(param, generics, null);
                }
                resolve(method.returnType(), generics, null);
            } else if (member instanceof Ast.InterfaceActorDecl actor) {
                if (!iface.moduleContract()) {
                    throw new IllegalArgumentException("nominal interfaces cannot require actor declarations");
                }
                if (generics.contains(actor.name())) {
                    throw new IllegalArgumentException(
                            "module contract actor requirement '" + iface.name() + "." + actor.name()
                                    + "' cannot reuse a generic type-parameter name");
                }
                if (!memberKeys.add("actor:" + actor.name())) {
                    throw new IllegalArgumentException(
                            "duplicate contract actor requirement '" + iface.name() + "." + actor.name() + "'");
                }
            } else {
                Ast.InterfaceFieldDecl field = (Ast.InterfaceFieldDecl) member;
                if (!memberKeys.add(field.name())) throw new IllegalArgumentException("duplicate interface member '" + iface.name() + "." + field.name() + "'");
                resolve(field.type(), generics, null);
            }
        }
    }

    private void defineImplicitArguments(Env env, List<Type> parameterTypes) {
        env.define(
                "arguments",
                new Tuple(List.copyOf(parameterTypes), TupleKind.TUPLE),
                Ast.BindingKind.CONST);
    }

    private void requireSuspendableCall(boolean suspends, String label) {
        if (suspends && !currentMaySuspend)
            throw new IllegalArgumentException(
                    "suspends " + label + " requires an async or suspends caller");
    }

    private void checkFunction(String module, Ast.FunctionDecl fn) {
        if (fn.name().endsWith("_blocking") && !fn.suspends())
            throw new IllegalArgumentException(
                    "*_blocking function '" + fn.name() + "' must declare suspends");
        if (fn.trapped()) {
            if (fn.suspends()) {
                throw new IllegalArgumentException("suspending trap callables require a verified inline unwind boundary");
            }
            if (fn.generator()) {
                throw new IllegalArgumentException("trap generators are not enabled until the trap boundary spans generator suspension");
            }
            if (fn.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException("trap actor callables are not enabled until actor supervision preserves the trap effect");
            }
        }
        if (fn.name().equals("init")) {
            Ast.TypeRef initReturn = fn.returnType();
            if (fn.visibility() != Ast.Visibility.PRIVATE
                    || fn.async()
                    || fn.suspends()
                    || fn.generator()
                    || fn.structural()
                    || fn.nonLexical()
                    || fn.trapped()
                    || fn.actorKind() != Ast.ActorKind.NONE
                    || !fn.genericParameters().isEmpty()
                    || !fn.parameters().isEmpty()
                    || initReturn == null
                    || !"void".equals(initReturn.name())
                    || !initReturn.arguments().isEmpty()
                    || initReturn.inferArguments()) {
                throw new IllegalArgumentException(
                        "init hook must be a private synchronous non-generator non-structural non-actor non-generic zero-arity "
                                + "fnc/routine returning void");
            }
        }
        if (fn.name().equals("main") && (fn.actorKind() != Ast.ActorKind.NONE || fn.generator())) {
            throw new IllegalArgumentException(
                    "program entrypoint 'main' cannot be an actor or generator fnc; main must run synchronously and explicitly launch work");
        }
        if (fn.generator() && fn.actorKind() != Ast.ActorKind.NONE) {
            throw new IllegalArgumentException(
                    "actor callables cannot be generators because a generator activation would escape a mailbox turn");
        }
        if (fn.async() && fn.actorKind() != Ast.ActorKind.NONE) {
            throw new IllegalArgumentException(
                    "async actor callables require mailbox continuation lowering; use an ordinary async fnc or a mailbox actor");
        }
        boolean asyncGeneratorProtocol = fn.generator() && (fn.async() || fn.suspends());
        if ((fn.async() || asyncGeneratorProtocol) && !fn.genericParameters().isEmpty()) {
            throw new IllegalArgumentException(
                    "generic continuation-backed callables require an explicit task-safe/sendable generic bound, which is not available yet");
        }

        Set<String> generics = uniqueGenerics(
                fn.genericParameters(),
                (fn.kind() == Ast.CallableKind.ROUTINE ? "routine " : "function ") + fn.name());
        validateFunctionGenericDefaults(fn);
        Env env = new Env(moduleBindingEnv(module), fn.nonLexical());
        List<Type> argumentTypes = new ArrayList<>(fn.parameters().size());
        for (Ast.Param param : fn.parameters()) {
            Type parameterType = resolveParam(param, generics, null);
            argumentTypes.add(parameterType);
            if (param.structural() && fn.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "structural parameter '" + param.name() + "' cannot cross an actor mailbox boundary; "
                                + "pass an owned/sendable nominal value instead");
            }
            if (param.structural() && (fn.async() || fn.suspends() || fn.generator())) {
                throw new IllegalArgumentException(
                        "structural parameter '" + param.name() + "' cannot outlive a synchronous call across await/yield/suspension; "
                                + "pass an owned nominal value or copy the required fields");
            }
            if (fn.actorKind() != Ast.ActorKind.NONE) {
                validateActorCallableBoundaryType(
                        parameterType,
                        fn.actorKind(),
                        false,
                        "parameter '" + param.name() + "' of actor callable '" + module + "." + fn.name() + "'");
            }
            // A suspends frame is not a Task (SUSPENDS_AWAIT_EXECUTION_CONTEXT_V1):
            // it may take a Future it will await. Other non-Send capabilities,
            // such as #2440's ActorGroup/Topic/Subscription handles, still may
            // not cross into a suspendable frame.
            if (fn.async() || asyncGeneratorProtocol
                    || (fn.suspends() && !containsFutureType(parameterType))) {
                validateAsyncBoundaryType(
                        parameterType,
                        false,
                        "parameter '" + param.name() + "' of continuation-backed callable '" + module + "." + fn.name() + "'");
            }
            env.define(
                    param.name(),
                    parameterType,
                    param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
            if (strictAttoEquality) env.defineStrictSourceType(param.name(), param.type());
        }
        defineImplicitArguments(env, argumentTypes);

        // Generator declarations may spell either the yielded element type
        // (: int) or the public iterator protocol (: Iterator<int> /
        // : AsyncIterator<int>). The body always checks yields against the
        // element type and calls expose exactly one iterator wrapper.
        Type declaredReturn = resolveCallableReturnType(
                fn.parameters(), fn.body(), fn.returnType(), generics, null);
        Type returns = fn.generator()
                ? generatorYieldType(fn.async() || fn.suspends(), declaredReturn)
                : declaredReturn;
        if (returns == Primitive.VOID && fn.generator()) {
            throw new IllegalArgumentException(
                    "generator '" + module + "." + fn.name() + "' must declare a non-void yielded element type");
        }
        if (fn.actorKind() != Ast.ActorKind.NONE) {
            validateActorCallableBoundaryType(
                    returns,
                    fn.actorKind(),
                    true,
                    "return type of actor callable '" + module + "." + fn.name() + "'");
        }
        if (fn.async() || asyncGeneratorProtocol
                || (fn.suspends() && !containsFutureType(returns))) {
            validateAsyncBoundaryType(
                    returns,
                    true,
                    (fn.generator() ? "yield type of async/suspend generator '" : "return type of async callable '")
                            + module + "." + fn.name() + "'");
        }

        Ast.ActorKind previousActorKind = currentActorKind;
        boolean previousGenerator = currentGenerator;
        boolean previousAsync = currentAsyncCallable;
        currentActorKind = fn.actorKind();
        currentGenerator = fn.generator();
        currentAsyncCallable = fn.async() || asyncGeneratorProtocol;
        boolean previousMaySuspend = currentMaySuspend;
        Ast.TypeRef previousStrictReturnSource = strictCallableReturnSource;
        strictCallableReturnSource = strictAttoEquality && !fn.generator() ? fn.returnType() : null;
        currentMaySuspend = fn.async() || fn.suspends();
        Ast.FunctionDecl previousFunction = currentFunction;
        currentFunction = fn;
        try {
            checkBlock(fn.body(), env, generics, returns, null);
        } finally {
            currentFunction = previousFunction;
            strictCallableReturnSource = previousStrictReturnSource;
            currentActorKind = previousActorKind;
            currentGenerator = previousGenerator;
            currentAsyncCallable = previousAsync;
            currentMaySuspend = previousMaySuspend;
        }

        if (!fn.generator() && returns != Primitive.VOID && !definitelyReturns(fn.body())) {
            throw new IllegalArgumentException(
                    "non-void " + fn.kind().name().toLowerCase() + " '" + module + "." + fn.name()
                            + "' must explicitly return on every path");
        }
        if (fn.visibility() == Ast.Visibility.PUBLIC && hasInferredArgs(fn.returnType())) {
            throw new IllegalArgumentException(
                    "public callable '" + fn.name() + "' cannot export unresolved <> type arguments");
        }
    }

    private void validateLocalClassOverloads(Ast.ClassDecl klass) {
        Set<Ast.MethodArity> instanceMethodOverloads = new HashSet<>();
        Set<Ast.MethodArity> staticFunctionOverloads = new HashSet<>();
        for (Ast.MethodDecl method : klass.methods()) {
            Set<Ast.MethodArity> overloads = method.isStatic() ? staticFunctionOverloads : instanceMethodOverloads;
            if (!overloads.add(method.overloadIdentity())) {
                String label = method.isStatic() ? "static function" : "method";
                throw new IllegalArgumentException(label + " '" + klass.name() + "." + method.name() + "' already has arity " + method.arity()
                        + "; overload identity is name + arity only; parameter types and return types do not participate");
            }
        }
    }

    private record MethodOrigin(Ast.ClassDecl owner, Named ownerType) { }

    private void validateInheritedClassOverloads(Ast.ClassDecl klass) {
        validateInheritedClassOverloads(klass, false);
        validateInheritedClassOverloads(klass, true);
    }

    private void validateInheritedClassOverloads(Ast.ClassDecl klass, boolean staticNamespace) {
        Set<Ast.MethodArity> locallyResolved = new HashSet<>();
        for (Ast.MethodDecl method : klass.methods()) {
            if (method.isStatic() == staticNamespace) locallyResolved.add(method.overloadIdentity());
        }

        Named classType = nominalClassType(klass);
        Map<Ast.MethodArity, List<MethodOrigin>> inherited =
                inheritedMethodOrigins(klass, classType, staticNamespace, new LinkedHashSet<>());

        for (Map.Entry<Ast.MethodArity, List<MethodOrigin>> entry : inherited.entrySet()) {
            for (Ast.MethodDecl local : klass.methods()) {
                if (local.isStatic() != staticNamespace || !local.overloadIdentity().equals(entry.getKey())) continue;
                for (MethodOrigin origin : entry.getValue()) {
                    for (Ast.MethodDecl parentMethod : origin.owner().methods()) {
                        if (parentMethod.isStatic() != staticNamespace
                                || !parentMethod.overloadIdentity().equals(entry.getKey())) continue;
                        if (parentMethod.genericParameters().size() != local.genericParameters().size()) {
                            throw new IllegalArgumentException("incompatible generic arity for method slot '"
                                    + klass.name() + "." + local.name() + "' with arity " + local.arity());
                        }
                        // Dispatch selects the child's declaration, but inherited public
                        // contracts still advertise this slot to callers (including through
                        // a base-typed receiver). A private override would typecheck as
                        // public and then fail runtime access checks.
                        if (parentMethod.visibility() == Ast.Visibility.PUBLIC
                                && local.visibility() != Ast.Visibility.PUBLIC) {
                            String kind = staticNamespace ? "static function" : "method";
                            throw new IllegalArgumentException("private " + kind + " '"
                                    + klass.name() + "." + local.name() + "' with arity " + local.arity()
                                    + " cannot override inherited public " + kind + " from "
                                    + methodOriginLabel(origin)
                                    + "; keep the overriding declaration public");
                        }
                    }
                }
            }
            if (locallyResolved.contains(entry.getKey())) continue;
            List<MethodOrigin> origins = entry.getValue();
            if (origins.size() <= 1) continue;

            String label = staticNamespace ? "static function" : "method";
            String owners = origins.stream()
                    .map(this::methodOriginLabel)
                    .sorted()
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            throw new IllegalArgumentException("ambiguous inherited " + label + " '" + klass.name() + "."
                    + entry.getKey().name() + "' with arity " + entry.getKey().arity()
                    + " from " + owners
                    + "; add an explicit child declaration for this name + arity slot; argument and return types never select an overload");
        }
    }

    private Map<Ast.MethodArity, List<MethodOrigin>> inheritedMethodOrigins(
            Ast.ClassDecl klass,
            Named klassType,
            boolean staticNamespace,
            Set<Ast.ClassDecl> stack) {
        Map<Ast.MethodArity, List<MethodOrigin>> result = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Named parentType = resolveParentView(klass, klassType, parentRef, parent);
            mergeMethodOrigins(result, effectiveMethodOrigins(parent, parentType, staticNamespace, stack));
        }
        return result;
    }

    private Map<Ast.MethodArity, List<MethodOrigin>> effectiveMethodOrigins(
            Ast.ClassDecl klass,
            Named klassType,
            boolean staticNamespace,
            Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        try {
            Map<Ast.MethodArity, List<MethodOrigin>> result =
                    inheritedMethodOrigins(klass, klassType, staticNamespace, stack);
            for (Ast.MethodDecl method : klass.methods()) {
                if (method.isStatic() != staticNamespace) continue;
                result.put(method.overloadIdentity(),
                        new ArrayList<>(List.of(new MethodOrigin(klass, canonicalClassView(klass, klassType)))));
            }
            return result;
        } finally {
            stack.remove(klass);
        }
    }

    private void mergeMethodOrigins(
            Map<Ast.MethodArity, List<MethodOrigin>> target,
            Map<Ast.MethodArity, List<MethodOrigin>> source) {
        for (Map.Entry<Ast.MethodArity, List<MethodOrigin>> entry : source.entrySet()) {
            List<MethodOrigin> origins = target.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>());
            for (MethodOrigin candidate : entry.getValue()) {
                boolean alreadyPresent = origins.stream().anyMatch(existing ->
                        existing.owner() == candidate.owner() && existing.ownerType().equals(candidate.ownerType()));
                if (!alreadyPresent) origins.add(candidate);
            }
        }
    }

    private Named resolveParentView(
            Ast.ClassDecl child,
            Named childType,
            Ast.TypeRef parentRef,
            Ast.ClassDecl parent) {
        Map<String, Type> bindings = classGenericBindings(child, childType);
        Type rawParent = resolve(parentRef, Set.copyOf(child.genericParameters()), childType);
        Type substituted = substituteGenerics(rawParent, bindings);
        if (!(substituted instanceof Named named)) {
            throw new IllegalArgumentException("parent class view for '" + parentRef.name() + "' is not nominal");
        }
        if (named.arguments().size() != parent.genericParameters().size()) {
            throw new IllegalArgumentException("parent class '" + qualifiedClassName(parent) + "' expects "
                    + parent.genericParameters().size() + " type argument(s), got " + named.arguments().size());
        }
        return new Named(qualifiedClassName(parent), named.arguments());
    }

    private Named canonicalClassView(Ast.ClassDecl klass, Named view) {
        if (view.arguments().size() != klass.genericParameters().size()) {
            throw new IllegalArgumentException("class '" + qualifiedClassName(klass) + "' expects "
                    + klass.genericParameters().size() + " type argument(s), got " + view.arguments().size());
        }
        return new Named(qualifiedClassName(klass), view.arguments());
    }

    private String methodOriginLabel(MethodOrigin origin) {
        String owner = qualifiedClassName(origin.owner());
        if (origin.ownerType().arguments().isEmpty()) return owner;
        return owner + origin.ownerType().arguments();
    }

    private Map<Ast.MethodArity, Integer> validateInterfaceAritySlots(
            Ast.InterfaceDecl iface, Set<Ast.InterfaceDecl> stack) {
        if (stack.contains(iface)) throw new IllegalArgumentException("interface inheritance cycle involving '" + iface.name() + "'");
        Map<Ast.MethodArity, Integer> cached = interfaceArityCache.get(iface);
        if (cached != null) return cached;
        stack.add(iface);
        try {
            Map<Ast.MethodArity, Integer> slots = new LinkedHashMap<>();
            for (Ast.TypeRef parentRef : iface.parents()) {
                Ast.InterfaceDecl parent = findInterface(parentRef.name());
                if (parent == null) continue; // interfaceShape diagnoses unknown parents.
                for (var entry : validateInterfaceAritySlots(parent, stack).entrySet()) {
                    Integer existing = slots.putIfAbsent(entry.getKey(), entry.getValue());
                    if (existing != null && !existing.equals(entry.getValue())) {
                        throw new IllegalArgumentException("incompatible generic arity for interface method slot '"
                                + iface.name() + "." + entry.getKey().name() + "'");
                    }
                }
            }
            Set<Ast.MethodArity> localSlots = new HashSet<>();
            for (Ast.InterfaceMember member : iface.members()) {
                if (!(member instanceof Ast.InterfaceFunctionDecl fn)) continue;
                Ast.MethodArity slot = new Ast.MethodArity(fn.name(), fn.parameters().size());
                if (!localSlots.add(slot)) {
                    throw new IllegalArgumentException("interface method '" + iface.name() + "." + fn.name()
                            + "' already has arity " + fn.parameters().size() + "; overload identity is name + arity only");
                }
                Integer inheritedCount = slots.putIfAbsent(slot, fn.genericParameters().size());
                if (inheritedCount != null && inheritedCount != fn.genericParameters().size()) {
                    throw new IllegalArgumentException("incompatible generic arity for interface method slot '"
                            + iface.name() + "." + fn.name() + "'");
                }
            }
            Map<Ast.MethodArity, Integer> result = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(slots));
            interfaceArityCache.put(iface, result);
            return result;
        } finally {
            stack.remove(iface);
        }
    }

    private void validateAbstractMethodSlots(Ast.ClassDecl klass) {
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isAbstract()) continue;
            if (method.isStatic()) {
                throw new IllegalArgumentException(
                        "static class functions cannot be abstract: " + klass.name() + "." + method.name());
            }
            if (method.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException(
                        "abstract method '" + klass.name() + "." + method.name()
                                + "' with arity " + method.arity()
                                + " must be public so subclasses can satisfy the slot");
            }
        }

        if (klass.isAbstract()) return;

        Map<Ast.MethodArity, Ast.MethodDecl> effective =
                effectiveInstanceMethods(klass, new LinkedHashSet<>());
        for (Map.Entry<Ast.MethodArity, Ast.MethodDecl> entry : effective.entrySet()) {
            if (!entry.getValue().isAbstract()) continue;
            throw new IllegalArgumentException(
                    "concrete class '" + klass.name() + "' has unresolved abstract method '"
                            + entry.getKey().name() + "' with arity " + entry.getKey().arity()
                            + "; implement that exact name + arity slot or declare the class abstract");
        }
    }

    private Map<Ast.MethodArity, Ast.MethodDecl> effectiveInstanceMethods(
            Ast.ClassDecl klass,
            Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) {
            throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        }
        try {
            Map<Ast.MethodArity, Ast.MethodDecl> result = new LinkedHashMap<>();
            for (Ast.TypeRef parentRef : klass.parents()) {
                Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
                if (parent == null) continue;
                for (Map.Entry<Ast.MethodArity, Ast.MethodDecl> inherited :
                        effectiveInstanceMethods(parent, stack).entrySet()) {
                    result.putIfAbsent(inherited.getKey(), inherited.getValue());
                }
            }
            for (Ast.MethodDecl method : klass.methods()) {
                if (!method.isStatic()) result.put(method.overloadIdentity(), method);
            }
            return result;
        } finally {
            stack.remove(klass);
        }
    }
    /**
     * Conservative proof that an actor emits no outbound message: no
     * send/tell/reply member call, no channel write, no spawn, no inherited
     * parent, and no call to a free function or non-stdio method that could
     * send transitively. Any unknown call fails the proof (fail closed).
     */
    private static boolean provablySendsNothing(Ast.ClassDecl klass) {
        if (!klass.parents().isEmpty()) return false;
        for (Ast.MethodDecl method : klass.methods()) {
            if (!sendsNothing(method.body())) return false;
        }
        return true;
    }

    private static boolean sendsNothing(Object node) {
        if (node instanceof Ast.ChannelOpExpr || node instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("spawn")) return false;
        if (node instanceof Ast.CallExpr call) {
            if (!(call.callee() instanceof Ast.MemberExpr member)) return false;
            boolean stdio = member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("stdio")
                    || member.receiver() instanceof Ast.MemberExpr stream
                        && stream.receiver() instanceof Ast.NameExpr root && root.name().equals("stdio");
            if (!stdio) return false;
        }
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (!sendsNothing(item)) return false;
            return true;
        }
        // java.lang.Record: in this package `Record` is the structural Types.Record.
        if (node instanceof java.lang.Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (!sendsNothing(component.getAccessor().invoke(record))) return false;
                } catch (ReflectiveOperationException ignored) {
                    return false;
                }
            }
        }
        return true;
    }

    private void checkClass(String module, Ast.ClassDecl klass) {
        // State metadata must NEVER be typechecked as ordinary actor fields.
        // Only a compiler-issued, turn/incarnation-bound physical state region
        // and verified non-suspending critical loan may lower these fields.
        if (!klass.sealedStateFields().isEmpty())
            throw new IllegalArgumentException(
                    "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: actor '"
                    + klass.name() + "' requires compiler-sealed state ownership "
                    + "and handle_state lowering; not yet enabled");
        Ast.ActorMessageContract protocol = klass.actorMessageContract();
        if (protocol.sends() != null && !provablySendsNothing(klass)) {
            // Direct calls are already checked against the receiver's
            // ActorRef<ActorClass>, but a complete sends effect must also
            // account for helper calls, callbacks, inherited methods and
            // dynamic dispatch. Do not claim an enforced outbound bound until
            // transitive effect summaries and CONTROL separation are proven.
            // (An actor that provably sends nothing satisfies any bound.)
            throw new IllegalArgumentException(
                    "ACTOR_SENDS_EFFECT_UNSUPPORTED: actor '" + klass.name()
                    + "' requires transitive outbound message effect checking");
        }
        if (protocol.receives() != null) {
            if (protocol.receives().name().equals("never"))
                throw new IllegalArgumentException(
                        "ACTOR_RECEIVES_NEVER_UNSUPPORTED: actor '" + klass.name()
                        + "' requires a verified CONTROL-only mailbox path");
            Type declared = resolve(protocol.receives(),
                    Set.copyOf(klass.genericParameters()), nominalClassType(klass));
            Type handler = actorMailboxPayloadType(
                    new Named("ActorRef", List.of(nominalClassType(klass))));
            // The existing typed ActorMail<T> handler and outbound ActorRef
            // checks already enforce the receiving boundary. Require exact
            // equivalence, not a widening that could hide another payload.
            requireAssignable(handler, declared,
                    "receives contract of actor '" + klass.name() + "'");
            requireAssignable(declared, handler,
                    "receive(ActorMail<T>) of actor '" + klass.name() + "'");
        }
        Ast.ClassDecl previousLexicalClass = lexicalClassOrigin;
        lexicalClassOrigin = klass;
        try {
            checkClassBody(module, klass);
        } finally {
            lexicalClassOrigin = previousLexicalClass;
        }
    }

    /**
     * Ordinary class construction is synchronous. Reject suspension anywhere
     * in an eager initializer expression, including nested call operands,
     * collection elements and branches. A stored lambda is not executed
     * during construction; directly invoking a lambda initializer remains
     * rejected until its body has a verified non-suspending effect bound.
     */
    /**
     * Cross-file callable signatures the importer can type exactly (typed
     * linked IR v1): concrete or generic, sync, async or suspends, with owned
     * or borrowed parameters over built-in, collection and linked nominal
     * types. Nominals must already be qualified to their linked alias.X name.
     * Anything else stays an opaque import, never a guessed type.
     */
    private static boolean linkableSignature(Ast.FunctionDecl fn, Set<String> linkedNominals) {
        if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                || fn.generator() || fn.structural() || fn.nonLexical() || fn.trapped()
                || !fn.annotations().isEmpty()) {
            return false;
        }
        Set<String> generics = Set.copyOf(fn.genericParameters());
        if (!linkableType(fn.returnType(), generics, linkedNominals, true)) return false;
        for (Ast.Param param : fn.parameters()) {
            if (param == null || param.structural()
                    || !linkableType(param.type(), generics, linkedNominals, false)) return false;
        }
        return true;
    }

    private static boolean linkableType(Ast.TypeRef ref, Set<String> generics,
                                        Set<String> linkedNominals, boolean allowVoid) {
        if (ref == null || ref.name() == null || ref.inferArguments()) return false;
        if (ref.isBorrow()) {
            return linkableType(ref.borrowedTarget(), generics, linkedNominals, false);
        }
        List<Ast.TypeRef> args = ref.arguments();
        if (args.stream().anyMatch(arg -> arg.isSequenceShape() || arg.isNamedParameter())) return false;
        java.util.function.IntPredicate arity = n -> args.size() == n
                && args.stream().allMatch(arg -> linkableType(arg, generics, linkedNominals, false));
        if (generics.contains(ref.name())) return args.isEmpty();
        return switch (ref.name()) {
            case "int", "float", "bool", "String", "string" -> args.isEmpty();
            case "void" -> allowVoid && args.isEmpty();
            // Future<void> is the result of an awaited side effect.
            case "Future" -> args.size() == 1 && linkableType(args.get(0), generics, linkedNominals, true);
            case "Option", "Array", "List", "Set" -> arity.test(1);
            case "Result", "Map" -> arity.test(2);
            default -> args.stream().allMatch(arg -> linkableType(arg, generics, linkedNominals, false))
                    && (linkedNominals.contains(ref.name()) || builtinNominal(ref));
        };
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> BUILTIN_NOMINALS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * A compiler-provided nominal (ChildProcess, Channel<T>, Duration, ...):
     * it resolves in a checker that has no user declarations at all, so the
     * importer's own declarations can never be what it names.
     */
    private static boolean builtinNominal(Ast.TypeRef ref) {
        // Dynamic top types keep the legacy opaque import (e.g. std/assert's
        // Any parameters accept every value through runtime equality).
        if (Set.of("Any", "Object", "Unknown", "Dynamic").contains(ref.name())) return false;
        Ast.TypeRef probe = new Ast.TypeRef(ref.name(),
                ref.arguments().stream().map(ignored -> Ast.TypeRef.simple("int")).toList(), false);
        return BUILTIN_NOMINALS.computeIfAbsent(probe.toString(), ignored -> {
            try {
                Type resolved = new TypeChecker().resolve(probe, Set.of(), null);
                return resolved != null && resolved != Unknown.INSTANCE;
            } catch (RuntimeException unresolved) {
                return false;
            }
        });
    }

    private static boolean concreteLinkedSignature(Ast.FunctionDecl fn) {
        if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                || fn.nonLexical() || fn.trapped() || !fn.genericParameters().isEmpty()
                || !fn.annotations().isEmpty() || !concreteLinkedType(fn.returnType(), true)) {
            return false;
        }
        for (Ast.Param param : fn.parameters()) {
            if (param == null || param.structural() || param.mutable()
                    || !concreteLinkedType(param.type(), false)) return false;
        }
        return true;
    }

    private static boolean concreteLinkedType(Ast.TypeRef ref, boolean allowVoid) {
        if (ref == null || ref.name() == null || ref.inferArguments()) return false;
        List<Ast.TypeRef> args = ref.arguments();
        return switch (ref.name()) {
            case "int", "float", "bool", "String", "string" -> args.isEmpty();
            case "void" -> allowVoid && args.isEmpty();
            case "Option" -> args.size() == 1 && concreteLinkedType(args.get(0), false);
            case "Result" -> args.size() == 2 && concreteLinkedType(args.get(0), false)
                    && concreteLinkedType(args.get(1), false);
            default -> false;
        };
    }

    /** `with` changes have no constructor-argument scope. */
    private boolean fieldInitializerMaySuspend(Ast.Expr expr) {
        return fieldInitializerMaySuspend(expr, new Env(null));
    }

    private boolean fieldInitializerMaySuspend(Ast.Expr expr, Env scalarInitializerArgs) {
        if (expr instanceof Ast.AwaitExpr
                || expr instanceof Ast.TaskExpr
                || expr instanceof Ast.ChannelOpExpr
                || expr instanceof Ast.DynamicSelectExpr
                || expr instanceof Ast.SelectExpr
                || expr instanceof Ast.AssignExpr) return true;
        if (expr instanceof Ast.RuntimeCallExpr) {
            // All runtime intrinsics carry semantics beyond an ordinary
            // scalar expression. In particular rt fail may unwind after
            // earlier fields have acquired resources, rt take can move
            // storage, and borrow/share/copy need an initializer-specific
            // lifetime or ownership proof. Such proofs and failure cleanup
            // are not established here, so do not infer safety from the
            // operands alone. This also rejects new intrinsics by default.
            return true;
        }
        if (expr instanceof Ast.BinaryExpr op) {
            // Division/remainder can fail even when both operands are pure.
            // Shift operations also invoke runtime shiftDistance(), which
            // throws when an integral shift count is negative or above 63.
            // No rollback proof exists for fields initialized before these
            // exceptions, so fail closed on every potentially failing
            // arithmetic operator until a constructor effect summary proves
            // its exact argument range and unwinding behavior.
            if (op.operator().equals("/") || op.operator().equals("%")
                    || op.operator().equals("<<") || op.operator().equals(">>")
                    || op.operator().equals(">>>")) return true;
            return fieldInitializerMaySuspend(op.left(), scalarInitializerArgs) || fieldInitializerMaySuspend(op.right(), scalarInitializerArgs);
        }
        if (expr instanceof Ast.UnaryExpr op) {
            // Borrowing a constructor parameter is a lifetime operation, not
            // a pure scalar read. A nested internal borrow marker must not bypass the
            // partial-construction ownership boundary.
            if (op.operator().equals("&") || op.operator().equals("&mut")) return true;
            return fieldInitializerMaySuspend(op.operand(), scalarInitializerArgs);
        }
        if (expr instanceof Ast.ConditionalExpr op) {
            return fieldInitializerMaySuspend(op.condition(), scalarInitializerArgs)
                    || fieldInitializerMaySuspend(op.whenTrue(), scalarInitializerArgs)
                    || fieldInitializerMaySuspend(op.whenFalse(), scalarInitializerArgs);
        }
        if (expr instanceof Ast.CallExpr call) {
            // Constructor-safe calls must resolve to a statically known,
            // synchronous zero-argument function whose *entire* body is one
            // return of a primitive scalar expression. No user callbacks,
            // mutations, dynamic dispatch, suspension or partial-self escape.
            return !isConstructorSafeScalarCall(call, scalarInitializerArgs);
        }
        if (expr instanceof Ast.NewExpr created) {
            // Nested construction is itself a transitive initialization
            // effect. Until class-constructor effect summaries exist, permit
            // only zero-argument ctorless objects with literal-only fields:
            // no methods execute, no owned resources are acquired, and no
            // partially initialized child can escape into user callbacks.
            if (created.type().name().equals("Array") && created.arguments().isEmpty()
                    && !created.type().inferArguments()
                    && !importedValues.contains("Array")
                    && findClass("Array") == null)
                return false; // only the unshadowed built-in zero-arg allocator
            if (!created.arguments().isEmpty() || !created.type().arguments().isEmpty())
                return true;
            Ast.ClassDecl nested = findClass(created.type().name());
            if (importedValues.contains(created.type().name())
                    || nested == null || nested.constructor() != null || !nested.parents().isEmpty()
                    || nested.actorKind() != Ast.ActorKind.NONE) return true;
            return nested.fields().stream().anyMatch(field ->
                    !(field.initializer() instanceof Ast.LiteralExpr));
        }
        if (expr instanceof Ast.MemberExpr) {
            // Evaluating a member is not merely evaluating its receiver.
            // Module exports, imported namespaces and host objects can
            // resolve members by executing user or host code; even ordinary
            // records can fail on a missing member. We do not yet have
            // transitive member-resolution effects or failed-construction
            // resource cleanup, so eager initialization must fail closed.
            return true;
        }
        if (expr instanceof Ast.IndexExpr) {
            // Even pure operands do not establish a safe indexing operation.
            // Bounds failure (and any future index dispatch) may unwind after
            // earlier fields have acquired resources. Partial-construction
            // failure cleanup is not proven, so reject indexing by default.
            return true;
        }
        if (expr instanceof Ast.TypeTestExpr test) {
            // A runtime type test is not just an operand read. Structural,
            // union, complement and nominal type tests can recursively
            // inspect object shape/type metadata. Admit only a direct
            // primitive tag check until constructor-time matching effects
            // and failure cleanup are established.
            return !constructorSafePrimitiveTypeTest(test.targetType())
                    || fieldInitializerMaySuspend(test.value(), scalarInitializerArgs);
        }
        if (expr instanceof Ast.PatternTestExpr test) {
            // Structural/tuple/constructor patterns may recursively inspect
            // user values. A safe operand alone does not prove their effect.
            return !constructorSafeScalarPattern(test.pattern())
                    || fieldInitializerMaySuspend(test.value(), scalarInitializerArgs);
        }
        if (expr instanceof Ast.CastExpr) {
            // Checked casts can fail independently of their source expression;
            // permitting one could unwind a partially constructed instance.
            return true;
        }
        if (expr instanceof Ast.SpreadExpr spread) return fieldInitializerMaySuspend(spread.expression(), scalarInitializerArgs);
        if (expr instanceof Ast.ListExpr list)
            return list.elements().stream().anyMatch(value -> fieldInitializerMaySuspend(value, scalarInitializerArgs));
        if (expr instanceof Ast.TupleExpr tuple)
            return tuple.elements().stream().anyMatch(value -> fieldInitializerMaySuspend(value, scalarInitializerArgs));
        if (expr instanceof Ast.ObjectExpr object)
            return object.fields().stream().anyMatch(field ->
                    fieldInitializerMaySuspend(field.value(), scalarInitializerArgs));
        // These are the only effect-free leaf expressions. In particular a
        // lambda is stored, not invoked, and the initializer environment has
        // no self or reference-valued constructor arguments to capture.
        // New expression AST variants are unsafe until reviewed explicitly.
        if (expr instanceof Ast.NameExpr name) {
            // Imported values may be lazily evaluated by Evaluator.exportValue,
            // which can execute an arbitrary declaration initializer. That
            // code is outside this class's checked constructor effect bound.
            // Only the constructor's already checked scalar parameters are
            // value leaves in this lexical frame. Otherwise runtime name
            // resolution can bind a global, imported, host or module value,
            // which has no transitive eager-initializer effect proof.
            return scalarInitializerArgs.lookup(name.name()) == null;
        }
        return !(expr instanceof Ast.LiteralExpr || expr instanceof Ast.LambdaExpr);
    }

    /** Only direct primitive runtime tag checks are bounded during initialization. */
    private boolean constructorSafePrimitiveTypeTest(Ast.TypeRef target) {
        return !target.isRecordType() && !target.isTupleType()
                && !target.isUnion() && !target.isComplement()
                && !target.inferArguments() && !target.isBorrow()
                && target.arguments().isEmpty()
                && (target.name().equals("int")
                        || target.name().equals("bool")
                        || target.name().equals("float")
                        || target.name().equals("string")
                        || target.name().equals("String"));
    }

    /**
     * The only admitted pattern predicates are identity-free scalar checks.
     * Reject recursive, structural and constructor patterns: they may walk
     * nested values and lack a transitive constructor-time failure proof.
     */
    private boolean constructorSafeScalarPattern(Ast.Pattern pattern) {
        return pattern instanceof Ast.WildcardPattern
                || pattern instanceof Ast.LiteralPattern
                || pattern instanceof Ast.TypePattern typed
                        && constructorSafePrimitiveTypeTest(typed.type());
    }

    /**
     * Narrow constructor-effect proof: a known zero-argument function may
     * initialize a scalar only when its complete body is a single primitive
     * return expression. This is independent of the function's name or
     * visibility; it never assumes that a routine is pure by default.
     */
    private boolean isConstructorSafeScalarCall(Ast.CallExpr call, Env scalarInitializerArgs) {
        if (!call.arguments().isEmpty() || call.typeArgumentsPresent()) return false;
        List<Ast.Stmt> body = null;
        Ast.TypeRef returnType = null;
        if (call.callee() instanceof Ast.NameExpr name) {
            // Runtime invocation resolves bound constructor arguments before
            // ordinary top-level functions. Do not authorize a function by
            // its spelling when a scalar parameter shadows its name.
            if (scalarInitializerArgs.lookup(name.name()) != null
                    || importedValues.contains(name.name())) return false;
            Ast.FunctionDecl fn = findFunction(name.name(), 0);
            // A literal-looking body is not enough if the callable's
            // invocation contract is trapped or actor-dispatched. Keep the
            // initializer proof restricted to ordinary synchronous callables.
            if (fn == null || fn.trapped() || fn.actorKind() != Ast.ActorKind.NONE
                    || fn.async() || fn.suspends() || fn.generator()
                    || !fn.parameters().isEmpty() || !fn.genericParameters().isEmpty()) return false;
            body = fn.body();
            returnType = fn.returnType();
        } else if (call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr name) {
            // A scalar constructor parameter can shadow a class namespace,
            // and an imported class has not been proven local to this frame.
            if (scalarInitializerArgs.lookup(name.name()) != null
                    || importedValues.contains(name.name())
                    || modules.containsKey(name.name())) return false;
            // Runtime NameExpr resolves module namespaces before class
            // namespaces. A same-named module can dispatch arbitrary code
            // even when the class static method body passes the scalar proof.
            Ast.ClassDecl owner = findClass(name.name());
            if (owner == null) return false;
            Ast.MethodDecl candidate = null;
            for (Ast.MethodDecl method : owner.methods()) {
                if (!method.isStatic() || !method.name().equals(member.member())
                        || !method.parameters().isEmpty()) continue;
                if (candidate != null) return false;
                candidate = method;
            }
            if (candidate == null || candidate.isAbstract()
                    || candidate.async() || candidate.suspends()
                    || !candidate.genericParameters().isEmpty()) return false;
            body = candidate.body();
            returnType = candidate.returnType();
        } else {
            return false;
        }
        if (returnType == null || returnType.isBorrow()
                || !returnType.arguments().isEmpty()
                || !(returnType.name().equals("int") || returnType.name().equals("bool")
                        || returnType.name().equals("float")
                        || returnType.name().equals("string")
                        || returnType.name().equals("String"))) return false;
        return body.size() == 1 && body.getFirst() instanceof Ast.ReturnStmt returned
                && constructorSafeScalarExpression(returned.value());
    }

    private boolean constructorSafeScalarExpression(Ast.Expr expr) {
        if (expr instanceof Ast.LiteralExpr) return true;
        if (expr instanceof Ast.UnaryExpr unary)
            return (unary.operator().equals("-") || unary.operator().equals("+"))
                    && constructorSafeScalarExpression(unary.operand());
        if (expr instanceof Ast.BinaryExpr binary)
            return (binary.operator().equals("+") || binary.operator().equals("-")
                        || binary.operator().equals("*"))
                    && constructorSafeScalarExpression(binary.left())
                    && constructorSafeScalarExpression(binary.right());
        return false;
    }

    private void checkClassBody(String module, Ast.ClassDecl klass) {
        Ast.ActorConcurrency concurrency = klass.actorConcurrency();
        if (klass.actorKind() == Ast.ActorKind.NONE
                && concurrency.transport() != Ast.ActorTransport.GENERIC) {
            throw new IllegalArgumentException("only actors may declare a transport concurrency policy");
        }
        // The VM currently holds one logical actor-state lease across await.
        // Do not admit a concurrency policy the ActorCell scheduler cannot
        // enforce merely because a configuration literal type-checks.
        if (concurrency.requestConcurrency() > 1 || concurrency.messageConcurrency() > 1) {
            throw new IllegalArgumentException(
                    "actor '" + klass.name() + "' requests concurrency ("
                            + concurrency.requestConcurrency() + ","
                            + concurrency.messageConcurrency() + ") but the current ActorRuntime "
                            + "enforces one logical receive at a time across await/rt cooperate; "
                            + "parallel handlers require a new per-request/per-message admission "
                            + "scheduler plus exclusive state loans. Refusing unsafe configuration.");
        }
        Set<String> classGenerics = uniqueGenerics(klass.genericParameters(), "class " + klass.name());
        Type self = nominalClassType(klass);

        Set<String> parentNames = new HashSet<>();
        for (Ast.TypeRef parent : klass.parents()) {
            if (!parentNames.add(parent.name())) throw new IllegalArgumentException("duplicate parent class '" + parent.name() + "' on " + klass.name());
            if (parent.name().equals("Object") || parent.name().equals("List")) {
                if (parent.inferArguments() || !parent.arguments().isEmpty()) {
                    throw new IllegalArgumentException("built-in inheritance marker '" + parent.name() + "' does not take type arguments");
                }
                resolveClassParent(parent, klass);
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException("actor '" + klass.name()
                            + "' cannot extend built-in class '" + parent.name()
                            + "'; actor inheritance must preserve the actor isolation domain");
                }
                continue;
            }
            resolve(parent, classGenerics, self);
            Ast.ClassDecl resolvedParent = resolveClassParent(parent, klass);
            if (resolvedParent != null && klass.actorKind() != resolvedParent.actorKind()) {
                throw new IllegalArgumentException("actor isolation kind must be preserved across inheritance: "
                        + klass.name() + " is " + klass.actorKind() + " but parent "
                        + resolvedParent.name() + " is " + resolvedParent.actorKind());
            }
            if (resolvedParent != null
                    && klass.actorKind() != Ast.ActorKind.NONE
                    && !klass.actorConcurrency().equals(resolvedParent.actorConcurrency())) {
                throw new IllegalArgumentException("actor transport and concurrency policy must "
                        + "be preserved across inheritance: " + klass.name() + " has "
                        + klass.actorConcurrency() + " but parent "
                        + resolvedParent.name() + " has " + resolvedParent.actorConcurrency());
            }
            if (resolvedParent != null && resolvedParent.constructor() != null) {
                throw new IllegalArgumentException(
                        "class '" + klass.name() + "' cannot extend '" + resolvedParent.name()
                                + "' while the parent declares an explicit constructor; "
                                + "explicit super-constructor chaining is not implemented yet");
            }
        }

        validateFieldLayout(klass);

        Set<String> effectiveFieldNames = new LinkedHashSet<>();
        for (ResolvedField field : effectiveFieldTargets(
                klass, nominalClassType(klass), new LinkedHashSet<>())) {
            effectiveFieldNames.add(field.field().name());
        }
        Set<String> effectiveInstanceMethodNames = new LinkedHashSet<>();
        collectInstanceMethodNames(klass, effectiveInstanceMethodNames, new LinkedHashSet<>());
        for (String name : effectiveFieldNames) {
            if (effectiveInstanceMethodNames.contains(name)) {
                throw new IllegalArgumentException(
                        "class member '" + klass.name() + "." + name
                                + "' cannot be both a field and an instance method across inheritance; "
                                + "member-value and direct-call syntax must remain unambiguous");
            }
        }
        // Every effective (kind, name, arity) slot must have one statically
        // determined implementation. This is the vtable/static-table contract
        // shared by AOT and JIT. Multiple-inheritance collisions require the
        // child to declare an explicit local override/hide for that slot.
        effectiveCallableTargets(klass, new LinkedHashSet<>());

        // Declaration-site initialization may read constructor arguments in
        // the declaring class. Unlike constructor-body assignment, the
        // initialized final slot becomes immutable before any body executes.
        // This scope is local to klass; inherited initializers are validated
        // against their own declaring class and cannot capture child params.
        Ast.ConstructorDecl constructor = klass.constructor();
        Env fieldInitializerEnv = new Env(null);
        if (constructor != null) {
            // The field-initializer ownership checker does not yet prove
            // moves, borrows or alias lifetime across the constructor boundary.
            // Admit only independent scalar argument values here. In
            // particular, never expose the implicit `arguments` tuple:
            // it can contain an unchecked reference-valued constructor arg.
            for (Ast.Param param : constructor.parameters()) {
                Ast.TypeRef paramRef = param.type();
                String paramName = paramRef.name();
                boolean scalar = !paramRef.isBorrow()
                        && paramRef.arguments().isEmpty()
                        && !param.structural()
                        && (paramName.equals("int") || paramName.equals("bool")
                                || paramName.equals("float") || paramName.equals("string"));
                if (scalar) {
                    Type parameterType = resolveParam(param, classGenerics, self);
                    fieldInitializerEnv.define(
                            param.name(), parameterType,
                            param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
                }
            }
        }

        for (Ast.FieldDecl field : klass.fields()) {
            // Canonical class 'const' has a constexpr contract, unlike 'val'
            // and 'final'. Reject every effectful or non-provable initializer
            // before construction, even if ordinary field typing could accept
            // its runtime value. Never borrow constructor parameters or guest
            // capabilities while evaluating compile-time constants.
            if (strictAttoEquality && field.bindingKind() == Ast.BindingKind.CONST) {
                if (field.initializer() == null) {
                    throw new IllegalArgumentException(
                            "E_CONST: class constant '" + klass.name() + "." + field.name()
                                    + "' requires a compile-time initializer");
                }
                Object constant;
                try {
                    constant = evaluateScalarConstant(field.initializer(), new Env(null), 0);
                } catch (ArithmeticException overflow) {
                    throw new IllegalArgumentException(
                            "E_CONST_OVERFLOW: class constant '" + klass.name() + "."
                                    + field.name() + "' overflows during compile-time evaluation", overflow);
                }
                if (constant == null) {
                    throw new IllegalArgumentException(
                            "E_CONST: class constant '" + klass.name() + "." + field.name()
                                    + "' must be provably compile-time evaluable; runtime calls, "
                                    + "constructor parameters, effects, and unsupported values are forbidden");
                }
            }
            if (klass.actorKind() == Ast.ActorKind.NONE
                    && field.initializer() != null
                    && fieldInitializerMaySuspend(field.initializer(), fieldInitializerEnv)) {
                throw new IllegalArgumentException("class field initializer '"
                        + klass.name() + "." + field.name()
                        + "' cannot await, select, call, or suspend during object construction "
                        + "without a proven transitive effect bound");
            }
            if (klass.actorKind() != Ast.ActorKind.NONE && field.visibility() == Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException("actor state field '" + klass.name() + "." + field.name()
                        + "' cannot be public; expose state through mailbox-dispatched methods");
            }
            Type fieldType = classFieldType(klass, field);
            if (field.initializer() != null && field.type() != null) {
                Ast.ClassDecl previousClassOwner = currentClassOwner;
                Ast.ClassDecl previousLexicalClass = lexicalClassOrigin;
                currentClassOwner = klass;
                lexicalClassOrigin = klass;
                try {
                    Type actual = typeOf(field.initializer(), fieldInitializerEnv, classGenerics, self);
                    requireReadonlyCapabilityPreserved(
                            actual,
                            fieldType,
                            "field initializer " + klass.name() + "." + field.name());
                    requireMutableReferentCompatible(
                            actual,
                            field.mutableReferent(),
                            "field '" + klass.name() + "." + field.name() + "'");
                    requireAssignable(actual, fieldType, "field initializer " + klass.name() + "." + field.name());
                } finally {
                    currentClassOwner = previousClassOwner;
                    lexicalClassOrigin = previousLexicalClass;
                }
            }
        }

        if (constructor != null) {
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "actor '" + klass.name() + "' cannot declare a class constructor");
            }
            if (constructor.visibility() == Ast.Visibility.PUBLIC
                    && klass.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException(
                        "public constructor on private class '" + klass.name()
                                + "' is unreachable; make the module class public or keep the constructor private");
            }

            Env constructorEnv = new Env(null);
            constructorEnv.define("self", self, Ast.BindingKind.VAL);
            List<Type> constructorArgumentTypes = new ArrayList<>(constructor.parameters().size());
            for (Ast.Param param : constructor.parameters()) {
                Type parameterType = resolveParam(param, classGenerics, self);
                constructorArgumentTypes.add(parameterType);
                constructorEnv.define(
                        param.name(),
                        parameterType,
                        param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
                if (strictAttoEquality) constructorEnv.defineStrictSourceType(param.name(), param.type());
            }
            defineImplicitArguments(constructorEnv, constructorArgumentTypes);

            Ast.ActorKind previousActorKind = currentActorKind;
            Ast.ClassDecl previousClassOwner = currentClassOwner;
            Ast.ClassDecl previousLexicalClass = lexicalClassOrigin;
            Ast.ClassDecl previousConstructorOwner = currentConstructorOwner;
            Set<String> previousFixedWrites = constructorFixedFieldWrites;
            currentActorKind = Ast.ActorKind.NONE;
            currentClassOwner = klass;
            currentConstructorOwner = klass;
            constructorFixedFieldWrites = new HashSet<>();
            lexicalClassOrigin = klass;
            try {
                checkBlock(constructor.body(), constructorEnv, classGenerics, Primitive.VOID, self);
                ConstructorValInitialization.check(klass);
            } finally {
                currentActorKind = previousActorKind;
                currentClassOwner = previousClassOwner;
                currentConstructorOwner = previousConstructorOwner;
                constructorFixedFieldWrites = previousFixedWrites;
                lexicalClassOrigin = previousLexicalClass;
            }
        }

        for (Ast.MethodDecl method : klass.methods()) {
            // The static Newable[T] witness is checked at the owning class,
            // never inferred from a similarly named method or normal
            // instance-interface structural conformance.
            if (method.name().equals("new")) {
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "actor '" + klass.name() + "' cannot expose new(); "
                                    + "actor activation requires runtime-owned spawn/virtual-actor admission");
                }
                if (klass.interfaces().stream().noneMatch(ref -> ref.name().equals("Newable"))) {
                    throw new IllegalArgumentException(
                            "class '" + klass.name() + "' declares new() without implementing Newable; "
                                    + "T.new() is never an implicit constructor");
                }
            }
            if (klass.actorKind() != Ast.ActorKind.NONE
                    && !method.isStatic()
                    && (method.name().equals("send")
                            || method.name().equals("end")
                            || method.name().equals("endWithCleanup"))) {
                throw new IllegalArgumentException(
                        "actor method name '" + method.name()
                                + "' is reserved by the non-overridable actor transport/lifecycle API");
            }

            boolean actorStartupHook = method.name().equals("on_start");
            boolean actorReceiveHook = klass.actorKind() != Ast.ActorKind.NONE
                    && method.name().equals("receive");
            if (actorStartupHook) {
                if (klass.actorKind() == Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "reserved lifecycle hook 'on_start' may only be declared by an actor class");
                }
                if (method.isStatic()) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' must be an instance method");
                }
                if (method.visibility() == Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' is actor-local and cannot be public");
                }
                if (method.isAbstract()) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' must have an implementation");
                }
                if (method.async() || method.suspends()) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' must be synchronous; "
                                    + "readiness settles only after startup completes on the actor execution domain");
                }
                if (!method.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' cannot declare generic parameters");
                }
                if (!method.parameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "actor lifecycle hook '" + klass.name() + ".on_start' must take zero arguments");
                }
            }

            if (actorReceiveHook) {
                if (method.isStatic()) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name() + ".receive' must be an instance method");
                }
                if (method.visibility() == Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name() + ".receive' is actor-local and cannot be public");
                }
                if (method.isAbstract()) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name() + ".receive' must have an implementation");
                }
                if (method.async()) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name() + ".receive' uses actor-turn suspension; "
                                    + "declare it synchronously and use explicit await/rt cooperate safepoints");
                }
                if (!method.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name() + ".receive' cannot declare generic parameters");
                }
                if (method.parameters().size() != 1) {
                    throw new IllegalArgumentException(
                            "actor mailbox handler '" + klass.name()
                                    + ".receive' must take exactly one ActorMail<T> parameter");
                }
            }

            if (method.name().endsWith("_blocking") && !method.suspends())
                throw new IllegalArgumentException(
                        "*_blocking method '" + method.name() + "' must declare suspends");
            if (method.async() && !method.isStatic()) {
                throw new IllegalArgumentException(
                        "async instance method '" + klass.name() + "." + method.name()
                                + "' requires moving/borrowing the receiver into the task; use an async static fnc for now");
            }
            if (method.async() && !method.genericParameters().isEmpty()) {
                throw new IllegalArgumentException(
                        "generic async static functions require an explicit task-safe/sendable generic bound");
            }
            Set<String> generics = new HashSet<>();
            if (!method.isStatic()) generics.addAll(classGenerics);
            for (String generic : method.genericParameters()) {
                if (classGenerics.contains(generic) || !generics.add(generic)) {
                    throw new IllegalArgumentException("duplicate/shadowed generic '" + generic + "' in " + klass.name() + "." + method.name());
                }
            }

            if (method.isStatic()) {
                for (Ast.Param param : method.parameters()) {
                    rejectStaticClassGenericReference(param.type(), classGenerics, klass, method);
                }
                rejectStaticClassGenericReference(method.returnType(), classGenerics, klass, method);
                for (Ast.Annotation annotation : method.annotations()) {
                    for (Ast.TypeRef argument : annotation.arguments()) {
                        rejectStaticClassGenericReference(argument, classGenerics, klass, method);
                    }
                }
                rejectStaticClassGenericReferences(method.body(), classGenerics, klass, method);
            }

            if (method.explicitReceiverType() != null) {
                Ast.TypeRef receiverRef = method.explicitReceiverType();
                Ast.TypeRef receiverTarget =
                        receiverRef.isBorrow() ? receiverRef.borrowedTarget() : receiverRef;
                boolean namesEnclosingClass =
                        receiverTarget.name().equals(klass.name())
                                || receiverTarget.name().equals(qualifiedClassName(klass))
                                || receiverTarget.name().equals("self");
                if (!namesEnclosingClass) {
                    Type receiver = resolve(receiverTarget, generics, self);
                    requireAssignable(
                            self,
                            receiver,
                            "explicit self receiver in "
                                    + klass.name() + "." + method.name());
                }
            }

            // The value binding and the type-level spelling `self` carry the
            // receiver-polymorphic type, not merely the enclosing nominal class.
            // This rejects `return new Foo()` because the runtime receiver may
            // be a subtype, while allowing values already typed as `self`.
            Type callableSelf = method.isStatic() ? null : new SelfType(self);
            Env env = new Env(null);
            if (!method.isStatic()) env.define("self", callableSelf, Ast.BindingKind.VAL);
            List<Type> methodArgumentTypes = new ArrayList<>(method.parameters().size());
            for (Ast.Param param : method.parameters()) {
                Type parameterType = resolveParam(param, generics, callableSelf);
                methodArgumentTypes.add(parameterType);
                if (param.structural() && klass.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "structural parameter '" + param.name() + "' cannot cross actor method mailbox boundaries; "
                                    + "actor APIs require owned/sendable nominal message values");
                }
                if (param.structural() && (method.async() || method.suspends())) {
                    throw new IllegalArgumentException(
                            "structural parameter '" + param.name() + "' cannot outlive a synchronous call across await/suspension; "
                                    + "pass an owned nominal value or copy the required fields");
                }
                if (method.async()) {
                    validateAsyncBoundaryType(
                            parameterType,
                            false,
                            "parameter '" + param.name() + "' of async static function '" + klass.name() + "." + method.name() + "'");
                }
                if (actorReceiveHook) {
                    if (!(parameterType instanceof Named mail)
                            || !mail.name().equals("ActorMail")
                            || mail.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "actor mailbox handler '" + klass.name()
                                        + ".receive' parameter must be ActorMail<T>");
                    }
                    validateActorCallableBoundaryType(
                            mail.arguments().getFirst(),
                            klass.actorKind(),
                            false,
                            "mailbox payload of actor '" + klass.name() + ".receive'");
                }
                env.define(param.name(), parameterType, param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
                if (strictAttoEquality) env.defineStrictSourceType(param.name(), param.type());
            }
            defineImplicitArguments(env, methodArgumentTypes);
            Type returns = resolveCallableReturnType(
                    method.parameters(), method.body(), method.returnType(), generics, callableSelf);
            if (actorStartupHook && returns != Primitive.VOID) {
                throw new IllegalArgumentException(
                        "actor lifecycle hook '" + klass.name() + ".on_start' must return void");
            }
            if (actorReceiveHook && returns != Primitive.VOID) {
                throw new IllegalArgumentException(
                        "actor mailbox handler '" + klass.name() + ".receive' must return void");
            }
            if (method.async()) {
                validateAsyncBoundaryType(
                        returns,
                        true,
                        "return type of async static function '" + klass.name() + "." + method.name() + "'");
            }
            Ast.ActorKind previousActorKind = currentActorKind;
            Ast.ClassDecl previousClassOwner = currentClassOwner;
            Ast.ClassDecl previousInstanceMethodOwner = currentInstanceMethodOwner;
            Ast.ClassDecl previousLexicalClass = lexicalClassOrigin;
            currentActorKind = method.isStatic() ? Ast.ActorKind.NONE : klass.actorKind();
            currentClassOwner = klass;
            currentInstanceMethodOwner = method.isStatic() ? null : klass;
            lexicalClassOrigin = klass;
            boolean previousMaySuspend = currentMaySuspend;
            Ast.TypeRef previousStrictReturnSource = strictCallableReturnSource;
            strictCallableReturnSource = strictAttoEquality ? method.returnType() : null;
            currentMaySuspend = method.async() || method.suspends();
            try {
                checkBlock(method.body(), env, generics, returns, callableSelf);
            } finally {
                strictCallableReturnSource = previousStrictReturnSource;
                currentActorKind = previousActorKind;
                currentClassOwner = previousClassOwner;
                currentInstanceMethodOwner = previousInstanceMethodOwner;
                lexicalClassOrigin = previousLexicalClass;
                currentMaySuspend = previousMaySuspend;
            }
            if (!method.isAbstract() && returns != Primitive.VOID && !definitelyReturns(method.body())) {
                String label = method.isStatic() ? "static function" : "method";
                throw new IllegalArgumentException("non-void " + label + " '" + module + "." + klass.name() + "." + method.name() + "' must explicitly return on every path");
            }
        }

        Set<String> implemented = new HashSet<>();
        for (Ast.TypeRef interfaceRef : klass.interfaces()) {
            if (!implemented.add(interfaceRef.name())) throw new IllegalArgumentException("duplicate implemented interface '" + interfaceRef.name() + "' on " + klass.name());
            if (interfaceRef.name().equals("Newable")) {
                validateNewableFactory(klass, interfaceRef, classGenerics, self);
                continue; // Static factory witness is not an instance shape.
            }
            if (interfaceRef.name().equals("StreamOperator")) {
                streamPortsForClass(klass, nominalClassType(klass));
                continue;
            }
            Ast.InterfaceDecl iface = findInterface(interfaceRef.name());
            if (iface == null) throw new IllegalArgumentException("unknown interface '" + interfaceRef.name() + "' implemented by " + klass.name());
            if (iface.moduleContract()) throw new IllegalArgumentException("module contract '" + interfaceRef.name() + "' cannot be implemented by class '" + klass.name() + "'");
            if (iface.name().equals("HasFuture")) {
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "actor classes cannot implement HasFuture<T>; use ActorRef<T> readiness instead");
                }
                ResolvedMethod projection = findMethodTarget(
                        klass, nominalClassType(klass), "get_future", 0,
                        new LinkedHashSet<>());
                if (projection == null || projection.method().isStatic()
                        || projection.method().async() || projection.method().suspends()
                        || projection.method().isAbstract()
                        || !projection.method().genericParameters().isEmpty()
                        || (projection.method().explicitReceiverType() != null
                            && projection.method().explicitReceiverType().mutableBorrow())) {
                    throw new IllegalArgumentException(
                            "HasFuture.get_future() must be a concrete synchronous zero-argument method");
                }
            }
            Type resolvedInterface = resolve(interfaceRef, classGenerics, self);
            if (!(resolvedInterface instanceof Named interfaceType)) throw new IllegalArgumentException("implemented interface must resolve to a named type");
            Record expectedTemplate = interfaceShape(iface, Set.copyOf(iface.genericParameters()), new LinkedHashSet<>());
            // ActorRef is the only transferable actor capability. A structural
            // interface/trait with inherited or local callable/field members
            // could otherwise expose direct object dispatch, bypassing mailbox
            // admission. Check the transitive interface shape, not merely the
            // leaf declaration, to prevent an empty child marker from laundering
            // callable ancestors. StreamOperator uses its own checked path.
            if (klass.actorKind() != Ast.ActorKind.NONE && !expectedTemplate.members().isEmpty()) {
                throw new IllegalArgumentException(
                        "actor '" + klass.name() + "' may implement only marker traits/interfaces "
                                + "or compiler-owned StreamOperator until actor-ref-safe protocol "
                                + "dispatch and sealed state are lowered; '" + iface.name()
                                + "' has callable or field members, including inherited members");
            }
            Record expected = (Record) substituteGenerics(expectedTemplate,
                    genericBindings(iface.genericParameters(), interfaceType.arguments(), "interface " + iface.name()));
            Record actual = publicClassShape(klass, new LinkedHashSet<>());
            if (!assignable(actual, expected)) {
                throw new IllegalArgumentException("class '" + klass.name() + "' does not implement interface '" + interfaceRef.name() + "': expected " + expected + " but got " + actual);
            }
        }
        // An inherited HasFuture<T> witness constrains the effective
        // implementation slot even when the child never says 'implements'.
        // In particular, a child override cannot substitute Future<U>
        // for the parent's specialized Future<T> (Future is invariant).
        Type projected = hasFutureResult(nominalClassType(klass), new LinkedHashSet<>());
        if (projected != null) {
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "actor classes cannot implement inherited HasFuture<T>");
            }
            ResolvedMethod method = findMethodTarget(
                    klass, nominalClassType(klass), "get_future", 0, new LinkedHashSet<>());
            if (method == null || method.method().isStatic()
                    || method.method().async() || method.method().suspends()
                    || method.method().isAbstract()
                    || !method.method().genericParameters().isEmpty()
                    || method.method().visibility() != Ast.Visibility.PUBLIC
                    || (method.method().explicitReceiverType() != null
                        && method.method().explicitReceiverType().mutableBorrow())) {
                throw new IllegalArgumentException(
                        "effective HasFuture.get_future() must be a public non-mutating synchronous method");
            }
            Type pattern = resolve(
                    method.method().returnType(),
                    Set.copyOf(method.owner().genericParameters()),
                    new SelfType(method.ownerType()));
            Type concrete = substituteGenerics(
                    pattern, classGenericBindings(method.owner(), method.ownerType()));
            Type required = new Named("Future", List.of(projected));
            if (!concrete.equals(required)) {
                throw new IllegalArgumentException(
                        "effective HasFuture.get_future() returns " + concrete
                        + " but inherited capability requires " + required);
            }
        }
    }

    /**
     * First executable AOT-safe Newable slice: a compiler-owned static factory
     * witness with no source-created nominal trait that could spoof it.
     * One public, zero-argument, synchronous new() produces exactly this
     * concrete class type. Variadic and generic static factories require a
     * separately versioned witness ABI, so they reject rather than degrade.
     */
    private void validateNewableFactory(
            Ast.ClassDecl klass, Ast.TypeRef marker, Set<String> classGenerics, Type self) {
        if (klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract()) {
            throw new IllegalArgumentException("Newable requires a concrete non-actor class: "
                    + klass.name());
        }
        if (!klass.genericParameters().isEmpty()) {
            throw new IllegalArgumentException(
                    "Newable static factory on generic class '" + klass.name()
                            + "' requires specialized AOT static witness lowering");
        }
        if (marker.inferArguments() || marker.arguments().size() != 1
                || marker.arguments().getFirst().isNamedParameter()
                || marker.arguments().getFirst().isSequenceShape()) {
            throw new IllegalArgumentException(
                    "Newable[T] requires exactly one concrete class type argument");
        }
        Type expected = nominalClassType(klass);
        Type declared = resolve(marker.arguments().getFirst(), classGenerics, self);
        if (!declared.equals(expected)) {
            throw new IllegalArgumentException(
                    "Newable[T] target must be the implementing class '" + klass.name()
                            + "', not " + marker.arguments().getFirst());
        }
        List<Ast.MethodDecl> factories = klass.methods().stream()
                .filter(method -> method.name().equals("new")).toList();
        if (factories.size() != 1) {
            throw new IllegalArgumentException(
                    "Newable[" + klass.name()
                            + "] requires exactly one user-defined new() factory");
        }
        Ast.MethodDecl factory = factories.getFirst();
        if (!factory.isStatic()
                || factory.visibility() != Ast.Visibility.PUBLIC
                || factory.isAbstract() || factory.async() || factory.suspends()
                || factory.structural()
                || factory.explicitReceiverType() != null
                || !factory.genericParameters().isEmpty()
                || !factory.parameters().isEmpty()
                || !factory.effects().isEmpty()) {
            throw new IllegalArgumentException(
                    "Newable[" + klass.name()
                            + "] requires public synchronous static new(): "
                            + klass.name() + " with no receiver or parameters");
        }
        Type returned = resolve(factory.returnType(), classGenerics, self);
        if (!returned.equals(expected)) {
            throw new IllegalArgumentException(
                    "Newable[" + klass.name()
                            + "].new() must return exactly " + klass.name()
                            + "; got " + factory.returnType());
        }
    }

    /**
     * Ordinary modules/classes retain normal same-source-unit visibility.
     * Actor classes are the hard executable dependency boundary: actor code may
     * use only actor-owned declarations, explicit cross-unit imports and
     * compiler/runtime intrinsics admitted by policy.
     */
    private boolean insideActorLexicalBoundary() {
        return lexicalClassOrigin != null
                && lexicalClassOrigin.actorKind() != Ast.ActorKind.NONE;
    }

    private String lexicalContainerLabel() {
        if (lexicalClassOrigin == null) return "class";
        return lexicalClassOrigin.actorKind() == Ast.ActorKind.NONE ? "class" : "actor";
    }

    private void rejectImplicitClassCallable(String name) {
        if (!insideActorLexicalBoundary()) return;
        throw new IllegalArgumentException(
                "actor '" + lexicalClassOrigin.name()
                        + "' cannot implicitly access file/module callable '" + name
                        + "'; move the dependency to another source unit and import it explicitly");
    }

    private void rejectUnimportedModuleNamespace(String name) {
        // An explicitly imported (linked) module is a declared dependency.
        if (!insideActorLexicalBoundary() || linkedModuleAliases.contains(name)) return;
        throw new IllegalArgumentException(
                "actor '" + lexicalClassOrigin.name()
                        + "' cannot implicitly access module '" + name
                        + "'; same-file placement does not grant actor dependency authority");
    }

    /** Compiler-injected prelude products (Error, Pair, Entry) are not user siblings. */
    public static boolean isPreludeClass(Ast.ClassDecl klass) {
        return hasClassMarker(klass, "$Prelude");
    }

    private void rejectUnimportedClassNamespace(Ast.ClassDecl target) {
        if (!insideActorLexicalBoundary() || lexicalClassOrigin == target
                // A same-file sibling ACTOR may be spawned/messaged: spawning creates an
                // isolated mailbox and shares no state (ACTOR_SPAWN still gates it).
                // Compiler prelude products are builtins, not sibling dependencies.
                || target.actorKind() != Ast.ActorKind.NONE || isPreludeClass(target)) return;
        // The linker admits a class identity only after checking a unique
        // explicit cross-unit import. Never infer authority from its spelling.
        if (linkedClassNames.containsKey(target)) return;
        throw new IllegalArgumentException(
                "actor '" + lexicalClassOrigin.name()
                        + "' cannot implicitly access sibling "
                        + (target.actorKind() == Ast.ActorKind.NONE ? "class '" : "actor '")
                        + target.name()
                        + "'; move the dependency to another source unit and import it explicitly");
    }

    private void rejectUnimportedTypeDependency(String name) {
        if (!insideActorLexicalBoundary()) return;

        Ast.ClassDecl localClass = findClass(name);
        if (localClass != null) {
            if (localClass == lexicalClassOrigin || isExplicitActorParent(localClass)
                    || localClass.actorKind() != Ast.ActorKind.NONE || isPreludeClass(localClass)) return;
            if (linkedClassNames.containsKey(localClass)) return;
            throw new IllegalArgumentException(
                    "actor '" + lexicalClassOrigin.name()
                            + "' cannot use same-file type '" + name
                            + "'; move the type to another source unit and import it explicitly");
        }

        Ast.InterfaceDecl localInterface = findInterface(name);
        if (localInterface != null) {
            throw new IllegalArgumentException(
                    "actor '" + lexicalClassOrigin.name()
                            + "' cannot use same-file "
                            + (localInterface.moduleContract() ? "module contract '" : "interface '")
                            + name + "'; move the type to another source unit and import it explicitly");
        }

        Ast.TypeAliasDecl localAlias = findTypeAlias(name);
        if (localAlias != null) {
            throw new IllegalArgumentException(
                    "actor '" + lexicalClassOrigin.name()
                            + "' cannot use same-file type alias '" + name
                            + "'; move the type to another source unit and import it explicitly");
        }

        if (nominalEnums != null
                && nominalEnums.enums().containsKey(name)) {
            // An exact, directly declared receives family is an explicit
            // type-only protocol dependency. It grants no access to sibling
            // functions, classes, type aliases, state, or unrelated enums.
            Ast.TypeRef receives = lexicalClassOrigin.actorMessageContract().receives();
            if (receives != null && name.equals(receives.name())
                    && receives.arguments().isEmpty() && !receives.inferArguments()
                    && !receives.isBorrow()
                    && isLocalScalarEnumFamily(nominalEnums.requireEnum(name))
                    && lexicalClassOrigin.actorKind() != Ast.ActorKind.UNTRUSTED) return;
            throw new IllegalArgumentException(
                    "actor '" + lexicalClassOrigin.name()
                            + "' cannot use same-file nominal enum '" + name
                            + "'; move the enum to another source unit and import it explicitly");
        }
    }

    /**
     * An extends clause is a declaration-time dependency edge, not an ambient
     * lexical lookup. Permit the directly named parent so actor inheritance can
     * be typechecked, then let the actor-kind/inheritance rules below reject
     * unsafe cross-domain inheritance.
     */
    private boolean isExplicitActorParent(Ast.ClassDecl candidate) {
        if (!insideActorLexicalBoundary() || candidate == null) return false;
        for (Ast.TypeRef parent : lexicalClassOrigin.parents()) {
            if (parent.name().equals(candidate.name())
                    || parent.name().equals(qualifiedClassName(candidate))) {
                return true;
            }
        }
        return false;
    }

    private Env moduleBindingEnv(String moduleName) {
        Env env = new Env(null);
        Ast.ModuleDecl module = modules.get(moduleName);
        if (module == null) return env;
        for (Ast.Decl declaration : module.declarations()) {
            if (!(declaration instanceof Ast.FieldDecl field) || field.initializer() == null) continue;
            Type type = field.type() == null
                    ? typeOf(field.initializer(), env, Set.of(), null)
                    : resolve(field.type(), Set.of(), null);
            env.define(field.name(), type, field.bindingKind());
        }
        return env;
    }

    private void checkModuleBinding(Ast.FieldDecl field) {
        if (field.initializer() == null) throw new IllegalArgumentException("module binding '" + field.name() + "' requires an initializer");
        Type actual = typeOf(field.initializer(), new Env(null), Set.of(), null);
        requireMutableReferentCompatible(
                actual,
                field.mutableReferent(),
                "module binding '" + field.name() + "'");
        if (field.type() != null) {
            Type expected = resolve(field.type(), Set.of(), null);
            requireReadonlyCapabilityPreserved(
                    actual,
                    expected,
                    "initializer for module binding " + field.name());
            requireAssignable(actual, expected, "initializer for " + field.name());
            if (strictAttoEquality) {
                requireStrictNumericSourceAssignment(field.type(),
                        field.initializer(), new Env(null),
                        "module initializer for " + field.name());
            }
        }
    }

    private void checkBlock(List<Ast.Stmt> body, Env parent, Set<String> generics, Type expectedReturn, Type self) {
        Env env = new Env(parent);
        Env previousTypeScope = currentTypeScope;
        currentTypeScope = env;
        Type previousReturnScope = currentReturnScope;
        currentReturnScope = expectedReturn;
        try {
            // Reserve names before checking any initializer, so a use before the
            // declaration cannot silently resolve as an unrelated nominal type.
            for (Ast.Stmt stmt : body) {
                if (stmt instanceof Ast.BindingStmt binding && binding.inferredTypeName() != null) {
                    inferredTypeNames.add(binding.inferredTypeName());
                    env.reserveInferredType(binding.inferredTypeName());
                }
            }
            // Short-form aliases are lexical declarations, so reserve them
            // in statement order. Pre-reserving every later short alias would
            // let a future declaration interfere with an earlier nested block
            // and invert lexical scope. Explicit infer<T> declarations above
            // remain pre-reserved because their name is stated explicitly and
            // must reject forward use before initialization.
            for (Ast.Stmt stmt : body) {
                if (stmt instanceof Ast.BindingStmt binding
                        && isShortNamedAggregateInference(binding, env, generics)) {
                    String name = binding.declaredType().name();
                    shortInferredTypeNames.put(binding, name);
                    inferredTypeNames.add(name);
                    env.reserveInferredType(name);
                }
                checkStatement(stmt, env, generics, expectedReturn, self);
            }
        } finally {
            currentReturnScope = previousReturnScope;
            currentTypeScope = previousTypeScope;
        }
    }


    /**
     * Check statements in an already-created lexical environment. Value-match
     * block prefixes use this so locals declared before the terminal ARM_RESULT
     * remain visible to that result expression.
     */
    private void checkStatementsInExistingScope(
            List<Ast.Stmt> body,
            Env env,
            Set<String> generics,
            Type expectedReturn,
            Type self) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.BindingStmt binding && binding.inferredTypeName() != null) {
                inferredTypeNames.add(binding.inferredTypeName());
                env.reserveInferredType(binding.inferredTypeName());
            }
        }
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.BindingStmt binding
                    && isShortNamedAggregateInference(binding, env, generics)) {
                String name = binding.declaredType().name();
                shortInferredTypeNames.put(binding, name);
                inferredTypeNames.add(name);
                env.reserveInferredType(name);
            }
            checkStatement(stmt, env, generics, expectedReturn, self);
        }
    }

    /**
     * A short name introduces an alias only when the name is truly absent.
     * Existing aliases, class/interface names, generics, builtins, and an
     * explicitly reserved forward alias use the ordinary declared-type path.
     * Limiting the implicit form to uppercase-starting names prevents a typo
     * in lowercase builtins from silently manufacturing a type.
     */
    private boolean isShortNamedAggregateInference(
            Ast.BindingStmt binding, Env env, Set<String> generics) {
        if (binding.inferredTypeName() != null || binding.kind() != Ast.BindingKind.CONST
                || binding.mutableReferent()
                || !(binding.initializer() instanceof Ast.ObjectExpr object && object.inferredAggregate())) {
            return false;
        }
        Ast.TypeRef ref = binding.declaredType();
        if (ref == null || ref.name() == null || ref.name().isEmpty()
                || !Character.isUpperCase(ref.name().codePointAt(0))
                || ref.name().contains(".") || ref.isRecordType()
                || ref.inferArguments() || !ref.arguments().isEmpty()) {
            return false;
        }
        String name = ref.name();
        if (generics.contains(name) || GENERIC_DEFAULT_BUILTINS.contains(name)
                || Set.of("Object", "Any", "Unknown", "Error", "ArithmeticOverflowError", "DivisionByZeroError", "Symbol",
                        "Ref", "WeakRef", "Map", "OrderedMap", "DynamicStruct").contains(name)
                || findClass(name) != null || findInterface(name) != null
                || findTypeAlias(name) != null || modules.containsKey(name)
                || importedNames.contains(name)
                || env.hasReservedInferredType(name) || env.lookupInferredType(name) != null
                || env.hasSeenInferredType(name)
                || hiddenLinkedAliasNames.contains(name)) {
            return false;
        }
        // Do not turn a missing import into an inferred alias.
        rejectUnimportedTypeDependency(name);
        return true;
    }

    private void checkLoopBlock(List<Ast.Stmt> body, Env parent, Set<String> generics, Type expectedReturn, Type self) {
        loopDepth++;
        try {
            checkBlock(body, parent, generics, expectedReturn, self);
        } finally {
            loopDepth--;
        }
    }

    private void checkCallableBlock(List<Ast.Stmt> body, Env parent, Set<String> generics, Type expectedReturn, Type self) {
        checkIsolatedArmBlock(body, parent, generics, expectedReturn, self, false);
    }

    private void checkIsolatedArmBlock(List<Ast.Stmt> body, Env parent, Set<String> generics,
                                       Type expectedReturn, Type self, boolean discardReturn) {
        int previousLoopDepth = loopDepth;
        boolean previousGenerator = currentGenerator;
        boolean previousAsync = currentAsyncCallable;
        boolean previousDiscard = inDiscardingSelectArm;
        Ast.TypeRef previousStrictReturnSource = strictCallableReturnSource;
        strictCallableReturnSource = null; // isolated task/lambda/select arm has its own return contract
        loopDepth = 0;
        currentGenerator = false;
        currentAsyncCallable = false;
        inDiscardingSelectArm = discardReturn;
        try {
            checkBlock(body, parent, generics, expectedReturn, self);
        } finally {
            loopDepth = previousLoopDepth;
            currentGenerator = previousGenerator;
            currentAsyncCallable = previousAsync;
            inDiscardingSelectArm = previousDiscard;
            strictCallableReturnSource = previousStrictReturnSource;
        }
    }

    private void checkStatement(Ast.Stmt stmt, Env env, Set<String> generics, Type expectedReturn, Type self) {
        if (stmt instanceof Ast.LocalTypeDeclStmt declaration) {
            throw new IllegalArgumentException(
                    "local type '" + declaration.name() + "' is parsed but requires checked "
                            + "lexical identity, callable signature metadata and backend lowering");
        }
        // Parse into a dedicated lexical node, but do not authorize execution
        // until RequestHandle provenance, scoped-loan fencing, suspension,
        // cancellation and unwind behavior have all been implemented. This
        // prevents the evaluator's generic statement fallback from silently
        // treating a borrow as a no-op or a normal heap-backed local.
        if (stmt instanceof Ast.UsingBorrowStmt loan) {
            ScopedRequestBorrowPreflight.verify(loan);
            throw new IllegalArgumentException(
                    "using request.borrow() as view requires verified transport-loan "
                            + "lifetime checking and evaluator lowering; feature is not enabled");
        }
        if (stmt instanceof Ast.UsingTelemetrySpanStmt scope) {
            // A compiler intrinsic, not a guest-callable global namespace.
            if (env.lookup("telemetry") != null) {
                throw new IllegalArgumentException(
                        "telemetry.span scope cannot be shadowed by a guest binding");
            }
            requireAssignable(typeOf(scope.name(), env, generics, self),
                    Primitive.STRING, "telemetry.span name");
            Env spanEnv = new Env(env);
            spanEnv.define(scope.binding(), new Named("$TelemetrySpan", List.of()),
                    Ast.BindingKind.CONST);
            checkBlock(scope.body(), spanEnv, generics, expectedReturn, self);
            return;
        }
        if (stmt instanceof Ast.BindingStmt binding) {
            if ("_".equals(binding.name())) {
                throw new IllegalArgumentException(
                        "E_WILDCARD_BINDING: '_' is a pattern wildcard, not a whole local binding");
            }
            String inferredName = binding.inferredTypeName() != null
                    ? binding.inferredTypeName() : shortInferredTypeNames.get(binding);
            boolean namedInference = inferredName != null;
            Type declaredAhead = namedInference || binding.declaredType() == null
                    ? null : resolve(binding.declaredType(), generics, self);
            if (binding.declaredType() != null && binding.initializer() instanceof Ast.ListExpr listLiteral) {
                validateSequenceLiteralAgainstDeclared(binding.declaredType(), listLiteral, env, generics, self);
            }
            boolean recursiveLambda = binding.initializer() instanceof Ast.LambdaExpr;
            if (recursiveLambda && declaredAhead instanceof Function) {
                env.define(binding.name(), declaredAhead, binding.kind());
            }
            if (binding.initializer() instanceof Ast.LambdaExpr lambda && declaredAhead instanceof Function expectedFunction) {
                validateLambdaAgainstExpected(lambda, expectedFunction, env, generics, self);
            }

            Ast.ObjectExpr explicitInitializer =
                    binding.initializer() instanceof Ast.ObjectExpr object && object.explicitStruct()
                            ? object
                            : null;
            Set<String> missingExplicitFields = explicitInitializer == null
                    ? Set.of()
                    : explicitStructMissingFields(explicitInitializer);
            if (!missingExplicitFields.isEmpty() && !binding.mutableReferent()) {
                throw new IllegalArgumentException(
                        "explicit struct bound read-only must initialize every declared field; missing "
                                + missingExplicitFields);
            }

            Ast.ObjectExpr previousPartial = permittedPartialStructInitializer;
            if (explicitInitializer != null && binding.mutableReferent()) {
                permittedPartialStructInitializer = explicitInitializer;
            }
            Type actual;
            try {
                actual = typeOfAgainstExpected(binding.initializer(), declaredAhead, env, generics, self);
            } finally {
                permittedPartialStructInitializer = previousPartial;
            }
            if (actual instanceof Named named && named.name().equals("$TelemetrySpan")) {
                throw new IllegalArgumentException(
                        "lexical telemetry span cannot be rebound or captured as a value");
            }
            // A fresh record literal has no other alias, so `val` may bind it (its
            // readonly type still rejects every write); an existing readonly record
            // must not gain a writable-referent binding.
            if (actual instanceof Record record && record.readOnly() && binding.mutableReferent()
                    && !(binding.initializer() instanceof Ast.ObjectExpr)) {
                throw new IllegalArgumentException(
                        "readonly record values cannot be bound with mutable referent access");
            }

            if (namedInference) {
                String name = inferredName;
                if (generics.contains(name)
                        || Set.of(
                                "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
                                "int", "uint", "bigint", "f32", "f64", "float", "decimal",
                                "complex64", "complex128", "complex", "bool", "Bool",
                                "boolean", "string", "String", "void", "null", "self",
                                "Tuple", "Array", "List", "Vector", "Slice",
                                "FixedArray", "FixedList", "DynamicStruct", "Option",
                                "Result", "Future", "ActorId", "ActorKind",
                                "ActorMail", "ActorOutput", "ActorOutputStream",
                                "MutexGuard", "Mutex", "SharedMutex", "Channel",
                                "Generator", "AsyncGenerator", "Iterator", "AsyncIterator",
                                "IteratorResult", "Fnc", "Function").contains(name)
                        || findClass(name) != null || findInterface(name) != null
                        || findTypeAlias(name) != null || modules.containsKey(name)
                        || importedNames.contains(name)) {
                    throw new IllegalArgumentException(
                            "inferred type name '" + name + "' conflicts with an existing type or namespace");
                }
                if (!(actual instanceof Record || actual instanceof Tuple)) {
                    throw new IllegalArgumentException(
                            "infer<" + name + "> requires an inferred struct, inferred record, or finite tuple");
                }
                // String literals infer their general field/slot type, not a
                // value-dependent singleton. Preserve all nested ownership/readonly
                // qualifiers; only widen the top-level string literal slots.
                if (actual instanceof Tuple tuple) {
                    actual = new Tuple(
                            tuple.elements().stream().map(this::widenCollectionElement).toList(),
                            tuple.kind());
                }
                env.defineInferredType(name, actual);
            }
            // A bare, unshadowed Record local is a shape-inferred record
            // annotation, not an erased dynamic map or a nominal class.
            // Keep the initializer's closed field types and readonly capability.
            // Do not extend this rule to aliases, generic parameters, structs,
            // interfaces, callable signatures, or explicit structural types.
            boolean inferBareRecordShape = binding.declaredType() != null
                    && binding.declaredType().name().equals("Record")
                    && binding.declaredType().arguments().isEmpty()
                    && declaredAhead instanceof Named namedRecord
                    && namedRecord.name().equals("Record")
                    && namedRecord.arguments().isEmpty()
                    && actual instanceof Record recordShape
                    && recordShape.kind() == AggregateKind.RECORD
                    && !generics.contains("Record")
                    && !importedNames.contains("Record")
                    && findClass("Record") == null
                    && findInterface("Record") == null
                    && findTypeAlias("Record") == null;
            Type declared = declaredAhead == null || inferBareRecordShape
                    ? actual
                    : overlayReadonlyCapabilities(actual, declaredAhead);
            requireAssignable(actual, declared, "initializer for " + binding.name());
            if (strictAttoEquality && binding.declaredType() != null) {
                requireStrictNumericSourceAssignment(binding.declaredType(),
                        binding.initializer(), env, "initializer for " + binding.name());
            }

            // Local bindings v2 (2026-11-27): a typed scalar CONST is a
            // fixed, once-initialized binding, not a mandatory constexpr.
            // Preserve the declared type and immutable binding kind; folding
            // supplies optional metadata only. Explicit compile-time contexts
            // (class/module constants and selectors) remain independently checked.
            // Retain existing overflow/budget diagnostics pending their separate
            // migration; aggregate const and const mut are outside this slice.
            Object scalarConstant = null;
            Object untypedScalarConstant = null;
            if (binding.kind() == Ast.BindingKind.CONST && isScalarConstLocal(binding)) {
                if (binding.mutableReferent()) {
                    throw new IllegalArgumentException(
                            "E_CONST_MUT_UNSUPPORTED: mutable scalar constant has no interior storage");
                }
                try {
                    scalarConstant = evaluateScalarConstant(binding.initializer(), env, 0);
                } catch (ArithmeticException overflow) {
                    throw new IllegalArgumentException(
                            "E_CONST_OVERFLOW: constant initializer for '" + binding.name() + "'", overflow);
                }
                // A null fold result means runtime initialization. The ordinary
                // type/effect/ownership checks above still apply.
            } else if (binding.kind() == Ast.BindingKind.CONST && binding.declaredType() == null
                    && !binding.mutableReferent()) {
                // Preserve the inferred fixed-binding route. Record a value
                // only when it folds; otherwise use ordinary runtime initialization.
                try {
                    untypedScalarConstant = evaluateScalarConstant(binding.initializer(), env, 0);
                } catch (ArithmeticException | IllegalArgumentException notConstant) {
                    untypedScalarConstant = null;
                }
            }

            // Resolve CONST selector metadata before defining the new binding so
            // an initializer alias refers to the lexical source, not to the just-
            // declared name in a shadowing scope.
            Long constantInteger = null;
            String constantString = null;
            Boolean constantBoolean = null;
            if (binding.kind() == Ast.BindingKind.CONST) {
                constantInteger = scalarConstant instanceof Long value
                        ? value : constantTupleIndex(binding.initializer(), env);
                constantString = scalarConstant instanceof String value
                        ? value : constantStringKey(binding.initializer(), env);
                constantBoolean = scalarConstant instanceof Boolean value ? value : null;
            }

            // A direct aggregate literal has an exact runtime field set. An
            // exact alias preserves it only when its declared type does not
            // erase fields through structural-row width subtyping.
            boolean exactAggregate = actual instanceof Record actualRow
                    && declared instanceof Record declaredRow
                    && actualRow.kind() == declaredRow.kind()
                    && actualRow.members().keySet().equals(declaredRow.members().keySet())
                    && (binding.initializer() instanceof Ast.ObjectExpr
                        || (binding.initializer() instanceof Ast.NameExpr sourceName
                                && env.lookup(sourceName.name()) != null
                                && env.lookup(sourceName.name()).exactAggregate()));
            // Collect source widths before installing the new lexical binding.
            // Only closed readonly records carry this proof; no erased INT/FLOAT
            // member type is treated as a source-width witness.
            Map<String, String> recordWidths = strictAttoEquality
                    && declared instanceof Record row && row.readOnly()
                    && row.kind() == AggregateKind.RECORD
                    ? strictRecordFieldWidths(binding.initializer(), env) : Map.of();
            // Exact source-width proof for immutable, explicitly typed
            // finite tuple literals. The erased runtime INT/FLOAT type is
            // not evidence, and mutable/rebound or aliased values do not
            // acquire a proof from their annotation alone.
            Map<Integer, String> tupleWidths = new HashMap<>();
            if (strictAttoEquality && binding.kind() != Ast.BindingKind.LET
                    && !binding.mutableReferent()
                    && binding.declaredType() != null && binding.declaredType().isTupleType()
                    && binding.initializer() instanceof Ast.TupleExpr literalTuple
                    && declared instanceof Tuple tupleShape && tupleShape.kind() == TupleKind.TUPLE) {
                List<Ast.TypeRef> slots = positionalTypeArguments(binding.declaredType());
                if (slots.size() == literalTuple.elements().size()) {
                    for (int i = 0; i < slots.size(); i++) {
                        String width = strictNumericName(slots.get(i));
                        if (width != null && width.equals(strictNumericSource(literalTuple.elements().get(i), env))) {
                            tupleWidths.put(i, width);
                        }
                    }
                }
            }
            // Capture provenance in the initializer's lexical environment before
            // the new binding can shadow an outer name. A Channel factory or
            // a known numeric Channel alias preserves its exact payload tag.
            Ast.TypeRef inferredChannelSource = null;
            if (strictAttoEquality && binding.declaredType() == null
                    && !generics.contains("Channel")
                    && declared instanceof Named channel && channel.name().equals("Channel")
                    && channel.arguments().size() == 1) {
                Ast.TypeRef payload = strictChannelPayloadRef(binding.initializer(), env);
                if (payload != null && !generics.contains(payload.name())) {
                    inferredChannelSource = new Ast.TypeRef("Channel", List.of(payload), false);
                }
            }
            if (recursiveLambda && declaredAhead instanceof Function) env.replace(binding.name(), declared, binding.kind());
            else env.define(binding.name(), declared, binding.kind(), missingExplicitFields);
            // This witness belongs to the new immutable lexical binding, not
            // its spelling or its potentially width-erased resolved type.
            if (binding.kind() == Ast.BindingKind.CONST && !binding.mutableReferent()
                    && binding.declaredType() == null && !namedInference
                    && binding.initializer() instanceof Ast.LambdaExpr lambda
                    && actual instanceof Function) {
                env.lookup(binding.name()).closedCallableSource =
                        closedPureLambdaSignature(lambda, generics);
            }
            if (exactAggregate) env.lookup(binding.name()).setExactAggregate(true);
            env.lookup(binding.name()).strictRecordWidths = Map.copyOf(recordWidths);
            env.lookup(binding.name()).strictTupleWidths = Map.copyOf(tupleWidths);
            if (strictAttoEquality) {
                Ast.TypeRef sourceType = binding.declaredType();
                if (sourceType == null) sourceType = inferredChannelSource;
                if (sourceType == null) {
                    String inferred = strictNumericSource(binding.initializer(), env);
                    if (inferred != null) sourceType = Ast.TypeRef.simple(inferred);
                }
                if (sourceType != null) env.defineStrictSourceType(binding.name(), sourceType);
            }
            if (binding.kind() == Ast.BindingKind.CONST) {
                if (constantInteger != null) {
                    env.defineConstantInteger(binding.name(), constantInteger);
                }
                if (constantString != null) {
                    env.defineConstantString(binding.name(), constantString);
                }
                if (constantBoolean != null) {
                    env.defineConstantBoolean(binding.name(), constantBoolean);
                }
                Object evaluated = scalarConstant != null ? scalarConstant : untypedScalarConstant;
                if (evaluated != null) env.defineScalarConstant(binding.name(), evaluated);
            }
            return;
        }
        if (stmt instanceof Ast.DestructureStmt destructure) {
            Type original = typeOf(destructure.initializer(), env, generics, self);
            if (dev.oreslang.parser.Parser.isTuplePipePatternRoot(destructure.initializer())) {
                if (!(original instanceof Tuple tuple) || tuple.kind() != TupleKind.TUPLE
                        || tuple.elements().size() != destructure.bindings().size()
                        || tuple.elements().stream().anyMatch(t -> t != Primitive.INT)
                        || destructure.kind() != Ast.DestructureKind.SEQUENCE
                        || destructure.bindings().stream().anyMatch(b -> b.rest() || b.mutableReferent()
                                || (!b.isDiscard() && b.kind() != Ast.BindingKind.VAL)))
                    throw new IllegalArgumentException("E_TUPLE_PATTERN: exact flat int tuple required");
            }
            Type source = deref(original);
            if (destructure.kind() == Ast.DestructureKind.SEQUENCE) {
                List<Type> elementTypes = sequenceDestructureTypes(source, destructure.bindings());
                for (int i = 0; i < destructure.bindings().size(); i++) {
                    Ast.DestructureBinding binding = destructure.bindings().get(i);
                    defineDestructureBinding(env, binding, elementTypes.get(i));
                    if (strictAttoEquality && dev.oreslang.parser.Parser.isTuplePipePatternRoot(destructure.initializer())
                            && !binding.isDiscard()) {
                        Ast.TypeRef root = strictSourceRef(destructure.initializer(), env);
                        if (root == null || !root.isTupleType() || root.arguments().size() != elementTypes.size()
                                || !"int".equals(strictNumericName(root.arguments().get(i)))) {
                            throw new IllegalArgumentException("E_TUPLE_PATTERN: missing exact leaf width");
                        }
                        env.defineStrictSourceType(binding.name(), root.arguments().get(i));
                    }
                }
            } else {
                Set<String> selectedMembers = new LinkedHashSet<>();
                for (Ast.DestructureBinding binding : destructure.bindings()) {
                    if (!binding.isDiscard() && !binding.rest()) selectedMembers.add(binding.name());
                }
                for (Ast.DestructureBinding binding : destructure.bindings()) {
                    if (binding.isDiscard()) continue;
                    Type bindingType = binding.rest()
                            ? objectDestructureRestType(source, selectedMembers)
                            : objectDestructureMemberType(source, binding.name());
                    requireMutableReferentCompatible(
                            bindingType, binding.mutableReferent(),
                            "destructure binding '" + binding.name() + "'");
                    env.define(binding.name(), bindingType, binding.kind());
                }
            }
            return;
        }
        if (stmt instanceof Ast.BlockStmt block) {
            checkBlock(block.body(), env, generics, expectedReturn, self);
            return;
        }
        if (stmt instanceof Ast.TaskScopeStmt taskScope) {
            if (currentActorKind != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "task scope is not enabled inside actor execution until "
                                + "actor quota/hot-reload structured lifetime authority is proven");
            }
            if (!currentMaySuspend) {
                throw new IllegalArgumentException(
                        "task scope exit is a physical-quiescence suspension point; "
                                + "declare the enclosing callable async or suspends");
            }
            if (taskScope.deadlineMillis() != null) {
                Type deadline = typeOf(taskScope.deadlineMillis(), env, generics, self);
                if (deadline != Primitive.INT) {
                    throw new IllegalArgumentException(
                            "task scope deadline(ms) requires an int number of milliseconds, got "
                                    + deadline);
                }
            }
            checkBlock(taskScope.body(), env, generics, expectedReturn, self);
            return;
        }
        if (stmt instanceof Ast.BreakStmt) {
            if (loopDepth == 0) throw new IllegalArgumentException("'break' may only appear inside loop or for");
            return;
        }
        if (stmt instanceof Ast.ContinueStmt) {
            if (loopDepth == 0) throw new IllegalArgumentException("'continue' may only appear inside loop or for");
            return;
        }
        if (stmt instanceof Ast.ReturnStmt ret) {
            if (inDiscardingSelectArm) {
                warnings.add(ret.value() == null
                        ? "W-SELECT-RETURN: legacy do nb select return; exits only the detached arm"
                        : "W-SELECT-RETURN: legacy do nb select return value is arm-local and discarded");
            }
            if (currentGenerator) {
                if (ret.value() != null) {
                    throw new IllegalArgumentException(
                            "generator return cannot carry a value; use 'yield value' and bare 'return;' to finish");
                }
                return;
            }
            if (ret.value() instanceof Ast.LambdaExpr lambda && expectedReturn instanceof Function expectedFunction) {
                validateLambdaAgainstExpected(lambda, expectedFunction, env, generics, self);
            }
            Type actual = ret.value() == null
                    ? Primitive.VOID
                    : typeOfAgainstExpected(ret.value(), expectedReturn, env, generics, self);
            if (actual instanceof Named named && named.name().equals("$TelemetrySpan")) {
                throw new IllegalArgumentException("lexical telemetry span cannot escape via return");
            }
            requireReadonlyCapabilityPreserved(actual, expectedReturn, "return value");
            requireAssignable(actual, expectedReturn, "return value");
            if (strictAttoEquality && ret.value() != null && strictCallableReturnSource != null) {
                requireStrictNumericSourceAssignment(
                        strictCallableReturnSource, ret.value(), env, "return value");
            }
            return;
        }
        if (stmt instanceof Ast.YieldStmt yielded) {
            if (!currentGenerator) {
                throw new IllegalArgumentException("'yield' may only appear inside a generator fnc or routine");
            }
            if (yielded.delegated()) {
                Type iterable = typeOf(yielded.value(), env, generics, self);
                Type element = currentAsyncCallable
                        ? asyncIterableElementType(iterable)
                        : iterableElementType(iterable);
                requireAssignable(element, expectedReturn, "yield* element");
            } else {
                Type actual = typeOfAgainstExpected(yielded.value(), expectedReturn, env, generics, self);
                requireAssignable(actual, expectedReturn, "yield value");
            }
            return;
        }
        if (stmt instanceof Ast.ExprStmt expression) {
            Type value = typeOf(expression.expression(), env, generics, self);
            requireRuntimeValue(value, "expression statement");
            // A checked Result is not an ordinary unused expression value.
            // This is the direct statement gate; path-sensitive disposition
            // of named locals, aggregate projections and transfers is separate.
            // Assignment publishes the RHS to a binding/storage location.
            // Its expression value is not a second error occurrence. A later
            // path-sensitive pass must still reject unresolved overwrites.
            if (!(expression.expression() instanceof Ast.AssignExpr)
                    && value instanceof Named named && named.name().equals("Result")
                    && named.arguments().size() == 2) {
                throw new IllegalArgumentException(
                        "fallible Result cannot be discarded as an expression statement; "
                                + "handle or propagate it explicitly");
            }
            return;
        }
        if (stmt instanceof Ast.DeferStmt defer) {
            Ast.CallExpr factory = defer.boundFactory();
            if (factory != null) {
                Ast.LambdaExpr outer = (Ast.LambdaExpr) factory.callee();
                Ast.LambdaExpr inner = (Ast.LambdaExpr) outer.expressionBody();
                if (self != null || currentClassOwner != null || env.descendantsNonLexical()
                        || outer.nonLexical() || inner.nonLexical()
                        || inner.blockBody() == null || !inner.parameters().isEmpty()
                        || factory.arguments().size() != outer.parameters().size()) {
                    throw new IllegalArgumentException(
                            "defer factory requires a top-level callable, scalar bindings and a nullary braced cleanup");
                }
                List<Type> params = new ArrayList<>();
                for (Ast.Param param : outer.parameters()) {
                    Type type = resolveParam(param, generics, self);
                    if (param.mutable() || param.structural() || param.type().isBorrow()
                            || !(type == Primitive.INT || type == Primitive.BOOL
                                || type == Primitive.STRING || type == Primitive.FLOAT)) {
                        throw new IllegalArgumentException(
                                "defer factory parameters must be immutable scalar values");
                    }
                    params.add(type);
                }
                // Contextually validate both lambda bodies: the outer
                // expression must produce an actual synchronous () => void.
                validateLambdaAgainstExpected(outer,
                        new Function(params, new Function(List.of(), Primitive.VOID)),
                        env, generics, self);
                // These expressions run now, not during cleanup; their
                // ordinary initialization/effect rules apply at registration.
                for (int i = 0; i < params.size(); i++) {
                    Ast.Expr arg = factory.arguments().get(i);
                    if (arg instanceof Ast.NamedArgExpr || arg instanceof Ast.SpreadExpr) {
                        throw new IllegalArgumentException("defer factory requires fixed positional arguments");
                    }
                    Type actual = typeOfAgainstExpected(arg, params.get(i), env, generics, self);
                    if (containsUnknown(actual) || actual instanceof Borrow) {
                        throw new IllegalArgumentException("defer factory requires proven owned scalar arguments");
                    }
                    requireAssignable(actual, params.get(i), "defer factory argument " + (i + 1));
                }
                return;
            }
            if (defer.expression() instanceof Ast.LambdaExpr lambda && !lambda.parameters().isEmpty()) {
                throw new IllegalArgumentException(
                        "defer cleanup lambda must accept zero parameters");
            }
            Map<Env.Binding, Set<String>> beforeDefer = env.initializationSnapshot();
            try {
                if (defer.expression() instanceof Ast.LambdaExpr lambda) {
                    // Check the entire body against a known void signature.
                    // Inferring Unknown for a multi-statement block could
                    // otherwise hide a nested value-return from deferred
                    // cleanup, and defer must not publish any result.
                    validateLambdaAgainstExpected(lambda,
                            new Function(List.of(), Primitive.VOID), env, generics, self);
                } else {
                    Type result = typeOf(defer.expression(), env, generics, self);
                    // The current evaluator delays ordinary expressions. It
                    // cannot bind a callable result at registration or invoke
                    // that result on exit. Never silently drop such a callback.
                    if (result instanceof Function) {
                        throw new IllegalArgumentException(
                                "defer callable values and factories require checked registration-time lowering");
                    }
                    if (result instanceof Named named && named.name().equals("Result")) {
                        throw new IllegalArgumentException(
                                "defer must handle a fallible Result explicitly");
                    }
                }
            } finally {
                // Defer executes later; checking its expression now must not
                // establish definite-initialization facts for following code.
                env.restoreInitialization(beforeDefer);
            }
            return;
        }
        if (stmt instanceof Ast.IfStmt conditional) {
            boolean trackFixed = currentConstructorOwner != null && constructorFixedFieldWrites != null;
            Set<String> entryFixed = trackFixed ? new HashSet<>(constructorFixedFieldWrites) : null;
            Set<String> joinedFixed = trackFixed ? new HashSet<>(entryFixed) : null;
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            List<Map<Env.Binding, Set<String>>> exits = new ArrayList<>();
            for (Ast.IfBranch branch : conditional.branches()) {
                env.restoreInitialization(before);
                if (trackFixed) constructorFixedFieldWrites = new HashSet<>(entryFixed);
                dev.oreslang.ast.ConditionCaptures.validate(branch.condition());
                Env conditionEnv = new Env(env);
                conditionEnv.conditionCaptures = true;
                requireAssignable(typeOfCondition(branch.condition(), conditionEnv, generics, self), Primitive.BOOL, "if condition");
                Env branchEnv = new Env(conditionEnv);
                defineConditionBindings(branch.condition(), branchEnv, conditionEnv, generics, self);
                if (trackFixed && !constructorFixedFieldWrites.equals(entryFixed)) {
                    throw new IllegalArgumentException("fixed constructor field initialization in an if condition is not supported");
                }
                checkBlock(branch.body(), branchEnv, generics, expectedReturn, self);
                if (trackFixed) joinedFixed.addAll(constructorFixedFieldWrites);
                exits.add(env.initializationSnapshot());
            }
            env.restoreInitialization(before);
            if (trackFixed) constructorFixedFieldWrites = new HashSet<>(entryFixed);
            checkBlock(conditional.elseBody(), env, generics, expectedReturn, self);
            if (trackFixed) {
                joinedFixed.addAll(constructorFixedFieldWrites);
                constructorFixedFieldWrites = joinedFixed;
            }
            exits.add(env.initializationSnapshot());
            env.mergeInitialization(exits);
            return;
        }
        if (stmt instanceof Ast.MatchStmt matched) {
            Type subject = deref(typeOf(matched.subject(), env, generics, self));
            Map<Env.Binding, Set<String>> afterSubject = env.initializationSnapshot();
            checkMatch(matched, subject, env, generics, expectedReturn, self);
            // Match-arm flow is checked independently by checkMatch. Until it
            // returns per-arm state, do not let one arm establish definite
            // initialization for code after the match.
            env.restoreInitialization(afterSubject);
            return;
        }
        if (stmt instanceof Ast.SwitchStmt switched) {
            Type subject = deref(typeOf(switched.subject(), env, generics, self));
            Map<Env.Binding, Set<String>> beforeCases = env.initializationSnapshot();
            List<Map<Env.Binding, Set<String>>> exits = new ArrayList<>();
            Set<Object> seen = new HashSet<>();
            for (Ast.SwitchCase arm : switched.cases()) {
                env.restoreInitialization(beforeCases);
                if (arm.constants().isEmpty()) throw new IllegalArgumentException("switch case requires at least one constant");
                for (Ast.Expr constant : arm.constants()) {
                    if (!constant(constant)) throw new IllegalArgumentException("switch case must be a compile-time constant");
                    Type actual = typeOf(constant, env, generics, self);
                    if (!assignable(actual, subject) && !assignable(subject, actual)) {
                        throw new IllegalArgumentException("switch case type " + actual + " is incompatible with " + subject);
                    }
                    // Display text cannot be used for identity: String "#x" and
                    // Symbol #x can render alike, while #x and #"x" are equal.
                    Object key = constant instanceof Ast.LiteralExpr literal
                            ? new SwitchLiteralCaseKey(literal.value().getClass(), literal.value())
                            : constant.toString();
                    if (!seen.add(key)) throw new IllegalArgumentException("duplicate switch case: " + constant);
                }
                checkBlock(arm.body(), env, generics, expectedReturn, self);
                exits.add(env.initializationSnapshot());
            }
            env.restoreInitialization(beforeCases);
            checkBlock(switched.defaultBody(), env, generics, expectedReturn, self);
            exits.add(env.initializationSnapshot());
            env.mergeInitialization(exits);
            return;
        }
        if (stmt instanceof Ast.TryStmt attempted) {
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            env.restoreInitialization(before);
            checkBlock(attempted.body(), env, generics, expectedReturn, self);
            Map<Env.Binding, Set<String>> normalExit = env.initializationSnapshot();

            env.restoreInitialization(before);
            Map<Env.Binding, Set<String>> caughtExit = before;
            if (attempted.hasCatch()) {
                Env caught = new Env(env);
                caught.define(attempted.errorName(), Unknown.INSTANCE, Ast.BindingKind.VAL);
                Ast.RuntimeCallExpr rethrow = boundedCaughtRethrow(attempted);
                if (rethrow != null) checkedCaughtRethrows.add(rethrow);
                try {
                    checkBlock(attempted.catchBody(), caught, generics, expectedReturn, self);
                } finally {
                    if (rethrow != null) checkedCaughtRethrows.remove(rethrow);
                }
                caughtExit = env.initializationSnapshot();
            }

            env.mergeInitialization(List.of(normalExit, caughtExit));
            checkBlock(attempted.finallyBody(), env, generics, expectedReturn, self);
            return;
        }
        if (stmt instanceof Ast.SelectStmt selected) {
            if (selected.mode() == Ast.WaitMode.NONBLOCKING
                    && currentActorKind == Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "static 'nb select { ... }' requires an actor execution domain "
                                + "because its selected branch executes later; "
                                + "use 'nb select from cases' when only a Future<SelectResult> is needed");
            }
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            List<Map<Env.Binding, Set<String>>> exits = new ArrayList<>();
            for (Ast.SelectArm arm : selected.arms()) {
                env.restoreInitialization(before);
                Env armEnv = selected.mode() == Ast.WaitMode.NONBLOCKING
                        ? new Env(env, env.descendantsNonLexical(), true)
                        : new Env(env);
                if (arm.operation() != Ast.ChannelOperation.DEFAULT) {
                    Type source = typeOf(arm.channel(), env, generics, self);
                    Type element;
                    if (arm.operation() == Ast.ChannelOperation.AWAIT) {
                        if (!(source instanceof Named future)
                                || !future.name().equals("Future")
                                || future.arguments().size() != 1) {
                            throw new IllegalArgumentException(
                                    "when await requires Future<T>, got " + source);
                        }
                        element = future.arguments().getFirst();
                    } else {
                        element = channelElementType(
                                source, "select " + arm.operation().name().toLowerCase());
                    }
                    if (arm.operation() == Ast.ChannelOperation.WRITE) {
                        requireAssignable(
                                typeOf(arm.value(), env, generics, self),
                                element, "writech select value");
                        requireStrictChannelWriteWidth(arm.channel(), arm.value(), env);
                    } else if (arm.bindingName() != null) {
                        Type bound = element;
                        if (arm.bindingType() != null) {
                            bound = resolve(arm.bindingType(), generics, self);
                            // A type annotation cannot strip the readonly
                            // capability of a selected infer-struct event.
                            // Apply the same capability check used for
                            // assignments, parameters and return values.
                            requireReadonlyCapabilityPreserved(
                                    element, bound,
                                    "typed select binding '" + arm.bindingName() + "'");
                            requireAssignable(element, bound,
                                    "typed select binding '" + arm.bindingName() + "'");
                        }
                        requireMutableReferentCompatible(
                                bound, arm.mutableReferent(),
                                "select binding '" + arm.bindingName() + "'");
                        armEnv.define(arm.bindingName(), bound, arm.bindingKind());
                        preserveStrictSelectReadWidth(arm, env, armEnv);
                    }
                }
                if (selected.explicitDo() && selected.mode() == Ast.WaitMode.NONBLOCKING) {
                    // Legacy detached do-nb-select arms cannot return from an
                    // already-continued enclosing callable.
                    checkIsolatedArmBlock(arm.body(), armEnv, generics,
                            Unknown.INSTANCE, self, true);
                } else if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                    // Compatibility: detached legacy nb select arms cannot return a value.
                    checkCallableBlock(arm.body(), armEnv, generics, Primitive.VOID, self);
                } else {
                    checkBlock(arm.body(), armEnv, generics, expectedReturn, self);
                    exits.add(env.initializationSnapshot());
                }
            }
            if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                env.restoreInitialization(before);
            } else {
                env.mergeInitialization(exits);
            }
            return;
        }
        if (stmt instanceof Ast.ForOfDestructureStmt loop) {
            Type iterable = typeOf(loop.iterable(), env, generics, self);
            Map<Env.Binding, Set<String>> afterIterable = env.initializationSnapshot();
            Type element;
            if (loop.asyncIteration()) {
                if (!currentAsyncCallable && !currentMaySuspend) {
                    throw new IllegalArgumentException("'for await' is only valid inside an async fnc/routine or async generator");
                }
                element = asyncIterableElementType(iterable);
            } else {
                element = iterableElementType(iterable);
            }
            List<Type> elementTypes = sequenceDestructureTypes(element, loop.bindings());
            Env loopEnv = new Env(env);
            for (int i = 0; i < loop.bindings().size(); i++) {
                defineDestructureBinding(loopEnv, loop.bindings().get(i), elementTypes.get(i));
            }
            checkLoopBlock(loop.body(), loopEnv, generics, expectedReturn, self);
            env.restoreInitialization(afterIterable);
            return;
        }
        if (stmt instanceof Ast.ForOfStmt loop) {
            Type iterable = typeOf(loop.iterable(), env, generics, self);
            Map<Env.Binding, Set<String>> afterIterable = env.initializationSnapshot();
            Type element;
            if (loop.asyncIteration()) {
                if (!currentAsyncCallable && !currentMaySuspend) {
                    throw new IllegalArgumentException("'for await' is only valid inside an async fnc/routine or async generator");
                }
                element = asyncIterableElementType(iterable);
            } else {
                element = iterableElementType(iterable);
            }
            Env loopEnv = new Env(env);
            requireMutableReferentCompatible(
                    element, loop.mutableReferent(),
                    "for-of binding '" + loop.bindingName() + "'");
            loopEnv.define(loop.bindingName(), element, loop.bindingKind());
            checkLoopBlock(loop.body(), loopEnv, generics, expectedReturn, self);
            env.restoreInitialization(afterIterable);
            return;
        }
        if (stmt instanceof Ast.ForStmt loop) {
            Env loopEnv = new Env(env);
            if (loop.initializer() != null) checkStatement(loop.initializer(), loopEnv, generics, expectedReturn, self);
            Map<Env.Binding, Set<String>> afterEntryCheck;
            repeatedConstructorExpressionDepth++;
            try {
                if (loop.condition() != null) requireAssignable(typeOf(loop.condition(), loopEnv, generics, self), Primitive.BOOL, "for condition");
                afterEntryCheck = env.initializationSnapshot();
                if (loop.update() != null) typeOf(loop.update(), loopEnv, generics, self);
            } finally {
                repeatedConstructorExpressionDepth--;
            }
            checkLoopBlock(loop.body(), loopEnv, generics, expectedReturn, self);
            env.restoreInitialization(afterEntryCheck);
            return;
        }
        if (stmt instanceof Ast.DoWhileStmt loop) {
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            checkLoopBlock(loop.body(), env, generics, expectedReturn, self);
            repeatedConstructorExpressionDepth++;
            try {
                requireAssignable(typeOf(loop.condition(), env, generics, self), Primitive.BOOL, "do-while condition");
            } finally {
                repeatedConstructorExpressionDepth--;
            }
            env.restoreInitialization(before);
            return;
        }
        if (stmt instanceof Ast.LoopStmt loop) {
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            checkLoopBlock(loop.body(), env, generics, expectedReturn, self);
            env.restoreInitialization(before);
        }
    }

    private Set<String> explicitStructMissingFields(Ast.ObjectExpr object) {
        if (!object.explicitStruct()) return Set.of();
        Set<String> declared = new LinkedHashSet<>();
        for (Ast.StructFieldSpec field : object.declaredFields()) declared.add(field.name());
        for (Ast.ObjectField field : object.fields()) {
            declared.remove(field.name());
        }
        return java.util.Collections.unmodifiableSet(declared);
    }

    /**
     * Narrow derived copy-contract for the first nominal with slice:
     * immutable, non-actor, ctorless products of builtin Copy scalar fields.
     * This is an explicit rt copy operation, NOT implicit Copy for classes.
     */
    /**
     * A with receiver may be an explicit copy/take or a chained with value.
     * Those wrappers do not authorize suspending or effectful original sources.
     * Inspect the underlying expression rather than blanket-rejecting the
     * copy/take syntax that v1 explicitly supports.
     */
    private boolean withReceiverMaySuspend(Ast.Expr source) {
        if (source instanceof Ast.RuntimeCallExpr runtime
                && (runtime.operation().equals("copy") || runtime.operation().equals("take"))) {
            return runtime.arguments().size() != 1
                    || withReceiverMaySuspend(runtime.arguments().getFirst());
        }
        if (source instanceof Ast.WithExpr nested) {
            return withReceiverMaySuspend(nested.source())
                    || nested.changes().stream().anyMatch(
                            change -> fieldInitializerMaySuspend(change.value()));
        }
        return fieldInitializerMaySuspend(source);
    }

    private boolean withCopyEligibleClass(Ast.ClassDecl klass) {
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE
                || klass.constructor() != null || klass.isAbstract()
                || !klass.parents().isEmpty()
                || !klass.genericParameters().isEmpty()
                || klass.fields().isEmpty()) return false;
        for (Ast.FieldDecl field : klass.fields()) {
            Ast.TypeRef slot = field.type();
            if (field.bindingKind() == Ast.BindingKind.LET
                    || field.mutableReferent()
                    || slot == null || slot.isBorrow() || slot.inferArguments()
                    || !slot.arguments().isEmpty()
                    || !Set.of("int", "bool", "float", "string", "String").contains(slot.name())
                    || findClass(slot.name()) != null
                    || findTypeAlias(slot.name()) != null
                    || linkedClassAliases.getOrDefault(klass, Map.of()).containsKey(slot.name())) {
                return false;
            }
            Type resolved = classFieldType(klass, field);
            if (resolved != Primitive.INT && resolved != Primitive.BOOL
                    && resolved != Primitive.FLOAT && resolved != Primitive.STRING) {
                return false;
            }
        }
        return true;
    }

    private static String calleeLabel(Ast.Expr callee) {
        if (callee instanceof Ast.NameExpr name) return "'" + name.name() + "'";
        if (callee instanceof Ast.MemberExpr member) return "'" + calleeLabel(member.receiver()).replace("'", "")
                + "." + member.member() + "'";
        return "function value";
    }

    private Type typeOf(Ast.Expr expr, Env env, Set<String> generics, Type self) {
        if (expr instanceof Ast.ClosedRecurExpr) {
            if (currentFunction == null || !currentFunction.name().equals("main")
                    || currentClassOwner != null || currentActorKind != Ast.ActorKind.NONE
                    || currentGenerator || currentAsyncCallable || currentMaySuspend)
                throw new IllegalArgumentException("E_VALUE_LOOP_PROFILE: closed recur requires synchronous free main");
            return Primitive.INT;
        }
        if (expr instanceof Ast.NamedArgExpr) {
            throw new IllegalArgumentException(
                    "NAMED_ARGUMENT_OUTSIDE_CALL: a named argument must remain attached to its call site");
        }
        if (expr instanceof Ast.WithExpr update) {
            if (withReceiverMaySuspend(update.source())) {
                throw new IllegalArgumentException(
                        "with receiver must be a synchronous, effect-safe value source; "
                                + "await, calls with unproven effects and side effects are not admitted");
            }
            Type receiver = typeOf(update.source(), env, generics, self);
            Type projected = receiver instanceof SelfType receiverSelf
                    ? receiverSelf.bound() : receiver;
            Record record = projected instanceof Record row
                    && row.kind() == AggregateKind.RECORD && row.readOnly()
                            ? row : null;
            Ast.ClassDecl copyClass = null;
            if (record == null && projected instanceof Named named) {
                copyClass = findClass(named.name());
                if (!withCopyEligibleClass(copyClass)) copyClass = null;
            }
            if (record == null && copyClass == null) {
                throw new IllegalArgumentException(
                        "with requires a readonly structural record or a "
                                + "compiler-certified immutable scalar-field class; "
                                + "mutable classes, structs, actors and borrowed updates are disabled");
            }
            if (copyClass != null) {
                if (!(update.source() instanceof Ast.RuntimeCallExpr ownership)
                        || (!ownership.operation().equals("copy")
                                && !ownership.operation().equals("take"))) {
                    throw new IllegalArgumentException(
                            "nominal class with updates require explicit rt copy or rt take");
                }
            }
            for (Ast.WithField change : update.changes()) {
                Type expected;
                if (record != null) {
                    expected = record.members().get(change.name());
                } else {
                    Ast.FieldDecl matched = null;
                    for (Ast.FieldDecl field : copyClass.fields()) {
                        if (field.name().equals(change.name())) matched = field;
                    }
                    if (matched == null) {
                        throw new IllegalArgumentException(
                                "unknown with field '" + change.name() + "'");
                    }
                    requireClassMemberVisible(matched.visibility(),
                            copyClass, "field", matched.name());
                    expected = classFieldType(copyClass, matched);
                }
                if (expected == null) {
                    throw new IllegalArgumentException(
                            "unknown with field '" + change.name() + "'");
                }
                // Only synchronous/pure RHSs may participate in the first
                // class/record reconstruction slice.
                if (fieldInitializerMaySuspend(change.value())) {
                    throw new IllegalArgumentException(
                            "with field '" + change.name()
                                    + "' requires a non-suspending, effect-safe value expression");
                }
                Type actual = typeOf(change.value(), env, generics, self);
                requireReadonlyCapabilityPreserved(
                        actual, expected, "with field '" + change.name() + "'");
                requireAssignable(actual, expected,
                        "with field '" + change.name() + "'");
            }
            return receiver;
        }
        if (expr instanceof Ast.LocalAggregateConstructExpr construct) {
            throw new IllegalArgumentException(
                    "local aggregate constructor '" + construct.typeName()
                            + "{...}' requires verified type identity, layout and executable lowering");
        }
        if (expr instanceof Ast.LiteralExpr literal) {
            Object value = literal.value();
            if (value == null) throw new IllegalArgumentException("standalone null values are forbidden; use Option<T>");
            if (value instanceof Long) return Primitive.INT;
            if (value instanceof Double) return Primitive.FLOAT;
            if (value instanceof Boolean) return Primitive.BOOL;
            if (value instanceof String s) return new StringLiteral(s);
            if (value instanceof dev.oreslang.runtime.OresSymbol symbol) {
                // Userland identities need tenant-scoped exports before an untrusted
                // actor may compile a reference to them. Never silently intern them.
                if (currentActorKind == Ast.ActorKind.UNTRUSTED
                        && !symbol.publicToUntrustedCoreV1()) {
                    throw new SecurityException("Symbol is not exported to untrusted actor");
                }
                return new Named("$builtin$Symbol", List.of());
            }
            if (value instanceof Ast.Imaginary) return Primitive.COMPLEX;
            return Unknown.INSTANCE;
        }
        if (expr instanceof Ast.NameExpr name) {
            if (name.name().equals(Parser.PKG_ROOT_NAMESPACE)
                    || name.name().equals(Parser.IMPORTS_NAMESPACE)) {
                throw new IllegalArgumentException("pkg/imports are compiler qualification-only namespaces");
            }
            Env.Binding local = env.lookup(name.name());
            if (local != null) {
                if (local.hasUninitializedFields()) {
                    throw new IllegalArgumentException(
                            "explicit struct binding '" + name.name()
                                    + "' cannot be used before declared fields are initialized: "
                                    + local.uninitializedFields());
                }
                return local.type();
            }
            // A linked lowercase 'process' module is a lexical module
            // namespace, not the ambient process intrinsic. std.process
            // remains the explicit intrinsic inside its implementation.
            if (name.name().equals("process") && modules.containsKey("process")) {
                rejectUnimportedModuleNamespace("process");
                return moduleShape(modules.get("process"));
            }
            if (name.name().equals("stdio")
                    || name.name().equals("std")
                    || name.name().equals("process")
                    || name.name().equals("actor")
                    || name.name().equals("fs")
                    || name.name().equals("File")
                    || name.name().equals("network")
                    || name.name().equals("net")
                    || name.name().equals("http")
                    || name.name().equals("env")) {
                return new Named(name.name(), List.of());
            }
            if (name.name().equals("Mutex") || name.name().equals("SharedMutex")
                    || name.name().equals("Atomic")
                    || name.name().equals("Channel") || name.name().equals("SelectCase")
                    || name.name().equals("SelectSet") || name.name().equals("SelectPlan")
                    || name.name().equals("DynamicSelectPlan"))
                return new Named("$" + name.name() + "Factory", List.of());
            if (name.name().equals("Future")) return new Named("$FutureFactory", List.of());
            if (name.name().equals("BooleanOps") && !modules.containsKey("BooleanOps")) {
                return new Named("$BooleanOps", List.of());
            }
            if (name.name().equals("print")) return new Function(List.of(Unknown.INSTANCE), Primitive.VOID);
            if (name.name().equals("None")) return new Named("Option", List.of(Unknown.INSTANCE));
            Ast.ModuleDecl moduleNamespace = modules.get(name.name());
            if (moduleNamespace != null) {
                rejectUnimportedModuleNamespace(name.name());
                return moduleShape(moduleNamespace);
            }
            // A nominal declaration is available to type resolution, never to a
            // value expression. ClassNamespace below is a compiler-only receiver
            // for static member lookup; it must not escape as a runtime value.
            if (findInterface(name.name()) != null || findTypeAlias(name.name()) != null) {
                throw new IllegalArgumentException(
                        "E_TYPE_NOT_VALUE: type declaration '" + name.name()
                                + "' is not a runtime value");
            }
            Ast.ClassDecl classNamespace = findClass(name.name());
            if (classNamespace != null) {
                // Imported actors are linked only as protocol metadata so method
                // and mailbox-ingress checks can resolve them; the actor class
                // itself is never an (unspawnable) runtime value.
                if (classNamespace.actorKind() != Ast.ActorKind.NONE
                        && linkedClassNames.containsKey(classNamespace)) {
                    throw new IllegalArgumentException("unknown name '" + name.name() + "'");
                }
                rejectUnimportedClassNamespace(classNamespace);
                return new ClassNamespace(qualifiedClassName(classNamespace));
            }
            // File-root callable identity wins when an imported fnc has the
            // same local spelling; imports::name explicitly selects the import.
            if (importedValues.contains(name.name())
                    && !importedFunctions.containsKey(name.name())) return Unknown.INSTANCE;
            Ast.FunctionDecl fn = findSingleFunction(name.name());
            if (fn != null) {
                rejectImplicitClassCallable(name.name());
                if (fn.actorKind() != Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException("actor callable '" + fn.name()
                            + "' is an actor entry point, not an ordinary function value; spawn it through the actor runtime");
                }
                if (fn.kind() == Ast.CallableKind.ROUTINE) {
                    throw new IllegalArgumentException("routine '" + fn.name()
                            + "' is direct-call-only and cannot be used as a first-class callable value; "
                            + "wrap the call in an explicit lambda when a callback is required");
                }
                // A Function value records async but not suspends. Reifying
                // this declaration would silently erase the suspension effect
                // and make a synchronous Option/Result callback unsafe.
                if (fn.suspends()) {
                    throw new IllegalArgumentException(
                            "suspends function '" + fn.name()
                            + "' cannot be used as a first-class callable until Fnc types encode suspension; "
                            + "invoke it directly from an async or suspends callable");
                }
                if (!fn.genericParameters().isEmpty()) {
                    throw new IllegalArgumentException(
                            "generic callable '" + fn.name()
                                    + "' must be specialized by a direct call; polymorphic function values are not supported yet");
                }
                return trapFunctionType(fn, Set.of(), null);
            }
            if (name.name().equals("to_string")) {
                throw new IllegalArgumentException(
                        "to_string is a direct-call-only primitive conversion: use to_string(value)");
            }
            throw new UnresolvedValueDiagnostic(name.name());
        }
        if (expr instanceof Ast.AssignExpr assignment) {
            if (assignment.target() instanceof Ast.NameExpr wildcard && "_".equals(wildcard.name())) {
                throw new IllegalArgumentException(
                        "E_WILDCARD_ASSIGNMENT: '_' is a pattern wildcard, not an assignment target");
            }
            if (strictAttoEquality) {
                requireStrictNumericSourceAssignment(
                        strictSourceRef(assignment.target(), env),
                        assignment.value(), env, "assignment");
            }
            Type targetType;
            List<Type> dynamicFixedSlots = List.of();
            String initializedIndexedField = null;
            String where;
            if (assignment.target() instanceof Ast.NameExpr name) {
                Env.Binding binding = env.lookup(name.name());
                if (binding == null) throw new IllegalArgumentException("cannot assign unknown name '" + name.name() + "'");
                if (binding.kind() != Ast.BindingKind.LET) throw new IllegalArgumentException("E_IMMUTABLE_REBIND: cannot reassign " + binding.kind().name().toLowerCase() + " binding '" + name.name() + "'");
                if (strictAttoEquality && !binding.strictRecordWidths.isEmpty()) {
                    Map<String, String> replacement = strictRecordFieldWidths(assignment.value(), env);
                    for (var field : binding.strictRecordWidths.entrySet()) {
                        if (!field.getValue().equals(replacement.get(field.getKey()))) {
                            throw new IllegalArgumentException(
                                    "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH: record reassignment requires exact "
                                    + field.getValue() + " source provenance for field " + field.getKey());
                        }
                    }
                }
                targetType = binding.type();
                where = name.name();
            } else if (assignment.target() instanceof Ast.MemberExpr member) {
                targetType = memberType(member, env, generics, self, true);
                where = member.member();
            } else if (assignment.target() instanceof Ast.IndexExpr indexed) {
                if (indexed.receiver() instanceof Ast.NameExpr namespace
                        && modules.containsKey(namespace.name())) {
                    throw new IllegalArgumentException(
                            "module namespace '" + namespace.name()
                                    + "' does not support indexed assignment");
                }
                String constantKey = constantStringKey(indexed.index(), env);
                Type receiverSource;
                if (indexed.receiver() instanceof Ast.NameExpr receiverName) {
                    Env.Binding receiverBinding = env.lookup(receiverName.name());
                    if (receiverBinding != null && receiverBinding.hasUninitializedFields()) {
                        if (constantKey == null) {
                            throw new IllegalArgumentException(
                                    "dynamic indexed assignment cannot target partially initialized explicit struct '"
                                            + receiverName.name()
                                            + "'; initialize a statically known missing field first");
                        }
                        receiverSource = receiverBinding.type();
                    } else {
                        receiverSource = typeOf(indexed.receiver(), env, generics, self);
                    }
                } else {
                    receiverSource = typeOf(indexed.receiver(), env, generics, self);
                }
                Type receiver = receiverDispatchType(deref(receiverSource));
                Type index = typeOf(indexed.index(), env, generics, self);
                if (receiver instanceof Named map
                        && map.name().equals("Map") && map.arguments().size() == 2
                        && findClass("Map") == null) {
                    if (!closedScalarMapDomains(map)) {
                        throw new IllegalArgumentException(
                                "Map indexed assignment requires a closed, proven key/value domain");
                    }
                    // Identical mutable authority gate for map[key] = value and map.put(key,value).
                    requireMapMutablePlace(indexed.receiver(), env, "put");
                    requireAssignable(index, map.arguments().get(0), "typed Map index key");
                    targetType = map.arguments().get(1);
                } else if (receiver instanceof Record record) {
                    requireAssignable(index, Primitive.STRING, "record/struct field key");
                    Map<String, Type> indexableMembers = indexableRecordMembers(record);
                    if (record.kind() == AggregateKind.CONTRACT) {
                        throw new IllegalArgumentException(
                                "cannot mutate through a structural contract view");
                    }
                    if (record.readOnly()) {
                        throw new IllegalArgumentException(
                                "cannot mutate a readonly structural record through indexed access");
                    }
                    if (constantKey != null) {
                        initializedIndexedField = constantKey;
                        targetType = indexableMembers.get(constantKey);
                        if (targetType == null) {
                            throw new IllegalArgumentException(
                                    "unknown record/struct field key '" + constantKey + "'");
                        }
                    } else {
                        if (indexableMembers.isEmpty()) {
                            throw new IllegalArgumentException(
                                    "cannot dynamically assign through an empty record/struct shape");
                        }
                        targetType = indexedElementUnion(indexableMembers.values());
                        dynamicFixedSlots = List.copyOf(indexableMembers.values());
                    }
                } else if (receiver instanceof Named named && findClass(named.name()) != null) {
                    requireAssignable(index, Primitive.STRING, "class field key");
                    Ast.ClassDecl klass = findClass(named.name());
                    if (klass.actorKind() != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException("computed indexing is not supported for this receiver kind");
                    }
                    Ast.CheckedClassView.record(indexed.receiver(), named.name());
                    if (constantKey != null) {
                        ResolvedField field = findFieldTarget(
                                klass, named, constantKey, new LinkedHashSet<>());
                        if (field == null) {
                            throw new IllegalArgumentException(
                                    "unknown class field key '" + constantKey + "' on " + named.name());
                        }
                        requireClassMemberVisible(
                                field.field().visibility(), field.owner(), "field", field.field().name());
                        if (field.field().bindingKind() != Ast.BindingKind.LET) {
                            throw new IllegalArgumentException(
                                    "field '" + field.owner().name() + "." + field.field().name()
                                            + "' is immutable/final; indexed assignment cannot initialize fixed class fields");
                        }
                        Type pattern = classFieldType(field.owner(), field.field());
                        targetType = substituteGenerics(
                                pattern, classGenericBindings(field.owner(), field.ownerType()));
                    } else {
                        List<Type> writableFields = new ArrayList<>();
                        for (ResolvedField field : effectiveFieldTargets(
                                klass, named, new LinkedHashSet<>())) {
                            requireClassMemberVisible(
                                    field.field().visibility(), field.owner(), "field", field.field().name());
                            if (field.field().bindingKind() != Ast.BindingKind.LET) {
                                throw new IllegalArgumentException(
                                        "dynamic class field assignment requires every reachable field to be mutable; '"
                                                + field.owner().name() + "." + field.field().name()
                                                + "' is immutable/final");
                            }
                            Type pattern = classFieldType(field.owner(), field.field());
                            writableFields.add(substituteGenerics(
                                    pattern, classGenericBindings(field.owner(), field.ownerType())));
                        }
                        if (writableFields.isEmpty()) {
                            throw new IllegalArgumentException(
                                    "class '" + named.name() + "' has no indexable instance fields");
                        }
                        targetType = indexedElementUnion(writableFields);
                        dynamicFixedSlots = List.copyOf(writableFields);
                    }
                } else {
                    requireAssignable(index, Primitive.INT, "array/list/tuple index");
                    if (receiver instanceof ListType list) {
                        targetType = list.element();
                    } else if (receiver instanceof Tuple tuple) {
                        if (tuple.kind() == TupleKind.TUPLE) {
                            throw new IllegalArgumentException(
                                    "Tuple values are positional immutable products; indexed assignment is not allowed");
                        }
                        // FixedArray/FixedList retain their existing indexed mutation contract.
                        Long constant = constantTupleIndex(indexed.index(), env);
                        if (tuple.elements().isEmpty() || (constant != null
                                && (constant < 0 || constant >= tuple.elements().size()))) {
                            throw new IllegalArgumentException("fixed collection index outside arity "
                                    + tuple.elements().size());
                        }
                        if (constant != null) {
                            targetType = tuple.elements().get(constant.intValue());
                        } else {
                            targetType = indexedElementUnion(tuple.elements());
                            dynamicFixedSlots = tuple.elements();
                        }
                    } else {
                        throw new IllegalArgumentException(
                                "indexed assignment requires a mutable array/list/fixed collection, mutable struct, or class field");
                    }
                }
                where = "index";
            } else throw new IllegalArgumentException("unsupported assignment target");
            Type value = typeOf(assignment.value(), env, generics, self);
            requireReadonlyCapabilityPreserved(value, targetType, "assignment to " + where);
            requireAssignable(value, targetType, "assignment to " + where);
            for (Type slot : dynamicFixedSlots) {
                requireReadonlyCapabilityPreserved(value, slot, "dynamic indexed target assignment");
                requireAssignable(value, slot, "dynamic indexed target assignment");
            }
            if (assignment.target() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr owner) {
                env.markInitialized(owner.name(), member.member());
            }
            if (initializedIndexedField != null
                    && assignment.target() instanceof Ast.IndexExpr indexed
                    && indexed.receiver() instanceof Ast.NameExpr owner) {
                env.markInitialized(owner.name(), initializedIndexedField);
            }
            if (assignment.target() instanceof Ast.NameExpr rebound) {
                // Even a statically compatible row can have extra hidden
                // runtime fields after a reassignment. Invalidate the shape
                // certificate on any assignment to a rebindable name.
                env.lookup(rebound.name()).setExactAggregate(false);
            }
            return targetType;
        }
        if (expr instanceof Ast.ConditionalExpr conditional) {
            requireAssignable(typeOf(conditional.condition(), env, generics, self), Primitive.BOOL, "ternary condition");
            Map<Env.Binding, Set<String>> afterCondition = env.initializationSnapshot();

            env.restoreInitialization(afterCondition);
            Type left = typeOf(conditional.whenTrue(), env, generics, self);
            requireRuntimeValue(left, "conditional true arm");
            Map<Env.Binding, Set<String>> leftExit = env.initializationSnapshot();

            env.restoreInitialization(afterCondition);
            Type right = typeOf(conditional.whenFalse(), env, generics, self);
            requireRuntimeValue(right, "conditional false arm");
            Map<Env.Binding, Set<String>> rightExit = env.initializationSnapshot();

            env.mergeInitialization(List.of(leftExit, rightExit));
            Type joined = commonType(left, right);
            // Unknown is assignable everywhere, so returning it for mismatched arms would
            // let a String pass as an int. Their union is checked at each use instead.
            if (joined == Unknown.INSTANCE && !containsUnknown(left) && !containsUnknown(right)) {
                return Types.unionOf(left, right);
            }
            return joined;
        }
        if (expr instanceof Ast.TypeTestExpr test) {
            requireRuntimeReifiableType(test.targetType(), "is");
            Type source = deref(typeOf(test.value(), env, generics, self));
            Type target = deref(resolve(test.targetType(), generics, self));
            if (!typesMayOverlap(source, target)) {
                throw new IllegalArgumentException("impossible type test: " + source + " cannot be " + target);
            }
            return Primitive.BOOL;
        }
        if (expr instanceof Ast.PatternTestExpr test) {
            Type subject = deref(typeOf(test.value(), env, generics, self));
            checkPattern(test.pattern(), subject, new Env(env), generics, self);
            return Primitive.BOOL;
        }
        if (expr instanceof Ast.CaptureExpr capture) {
            if (!env.conditionCaptures) {
                throw new IllegalArgumentException("as let captures are only allowed on unconditional evaluation paths in if/while conditions");
            }
            Type ready = env.captureTypes.get(capture);
            if (ready != null) return ready;
            Type value = typeOf(capture.value(), env, generics, self);
            requireRuntimeValue(value, "capture value");
            if (value == Primitive.VOID) throw new IllegalArgumentException("cannot capture a void expression");
            env.define(capture.name(), value, Ast.BindingKind.LET);
            env.captureTypes.put(capture, value);
            return value;
        }
        if (expr instanceof Ast.CastExpr cast) {
            if (cast.mode() == Ast.CastMode.STATIC_CALLABLE) {
                // First closed profile: an explicitly typed fresh lambda and an
                // exact, synchronous, effect-compatible scalar signature.
                // Never treat an erased dynamic callable as runtime-reifiable.
                Ast.TypeRef ref = cast.targetType();
                if (!ref.name().equals("Fnc") || ref.inferArguments() || ref.arguments().isEmpty()
                        || ref.arguments().stream().anyMatch(t -> !t.arguments().isEmpty()
                                || t.inferArguments()
                                || !Set.of("int", "bool", "string", "void").contains(t.name()))) {
                    throw new IllegalArgumentException("E_PREFIX_CONVERSION_TARGET: requires a closed scalar callable signature");
                }
                if (cast.value() instanceof Ast.NameExpr name) {
                    // First variable profile: only a same-scope inferred const
                    // with an independently proven capture-free source signature.
                    Env.Binding binding = env.bindings.get(name.name());
                    if (binding == null || binding.kind() != Ast.BindingKind.CONST
                            || binding.closedCallableSource == null) {
                        throw new IllegalArgumentException("E_PREFIX_CONVERSION_OPERAND: requires a proven immutable local callable");
                    }
                    if (!ref.equals(binding.closedCallableSource)) {
                        throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: source signature mismatch");
                    }
                    Type source = typeOf(name, env, generics, self);
                    Type target = resolve(ref, generics, self);
                    if (!(source instanceof Function actual) || !(target instanceof Function expected)
                            || containsUnknown(actual) || !actual.equals(expected)) {
                        throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: incompatible callable contract");
                    }
                    return source;
                }
                if (!(cast.value() instanceof Ast.LambdaExpr lambda) || lambda.discardsRest()) {
                    throw new IllegalArgumentException("E_PREFIX_CONVERSION_OPERAND: requires a fresh explicitly typed lambda");
                }
                if (lambda.parameters().size() != ref.arguments().size() - 1) {
                    throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: arity mismatch");
                }
                for (int i = 0; i < lambda.parameters().size(); i++) {
                    Ast.Param parameter = lambda.parameters().get(i);
                    if (parameter.mutable() || parameter.structural()
                            || !parameter.type().equals(ref.arguments().get(i))) {
                        throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: parameter mismatch");
                    }
                }
                if (lambda.declaredReturnType() != null
                        && !lambda.declaredReturnType().equals(ref.arguments().getLast())) {
                    throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: explicit result mismatch");
                }
                Type source = typeOf(lambda, env, generics, self);
                Type target = resolve(ref, generics, self);
                if (!(source instanceof Function actual) || !(target instanceof Function expected)
                        || containsUnknown(actual) || !actual.equals(expected)) {
                    throw new IllegalArgumentException("E_PREFIX_CONVERSION_SIGNATURE: incompatible callable contract");
                }
                return source;
            }
            requireRuntimeReifiableType(cast.targetType(), cast.mode() == Ast.CastMode.OPTIONAL ? "as?" : "as");
            Type source = deref(typeOf(cast.value(), env, generics, self));
            Type target = deref(resolve(cast.targetType(), generics, self));
            if (!typesMayOverlap(source, target)) {
                throw new IllegalArgumentException("impossible cast: " + source + " cannot be cast to " + target);
            }
            Type narrowed = overlayReadonlyCapabilities(source, target);
            return cast.mode() == Ast.CastMode.OPTIONAL
                    ? new Named("Option", List.of(narrowed))
                    : narrowed;
        }
        if (expr instanceof Ast.TrapExpr trapped) {
            // A trap expression cannot safely unwind a suspending or unknown
            // callback without continuation-owned cleanup.
            if (hasSuspendingSumCallbackSyntax(trapped.expression())) {
                throw new IllegalArgumentException(
                        "trap expression cannot contain suspension until its continuation and cleanup are verified");
            }
            Type inner = typeOf(trapped.expression(), env, generics, self);
            requireRuntimeValue(inner, "trap operand");
            if (inner instanceof Named named && named.name().equals("Future")) {
                throw new IllegalArgumentException(
                        "trap expression cannot wrap Future<T>; asynchronous failure capture is unsupported");
            }
            if (inner instanceof Borrow)
                throw new IllegalArgumentException(
                        "trap cannot wrap a borrowed value without a proven Result loan lifetime");
            return trapResultType(inner);
        }
        if (expr instanceof Ast.UnaryExpr unary) {
            Type operand = typeOf(unary.operand(), env, generics, self);
            requireRuntimeValue(operand, "unary operand");
            if (unary.operator().equals("&")) {
                // Reborrow an existing loan; borrowing the wrapper must not
                // create Borrow<Borrow<T>> or erase the source lifetime.
                if (operand instanceof Borrow existing)
                    return new Borrow(existing.target(), false);
                return new Borrow(operand, false);
            }
            if (unary.operator().equals("&mut")) {
                if (operand instanceof Borrow existing) {
                    // Shared loans cannot be escalated into exclusive loans.
                    if (!existing.mutable())
                        throw new IllegalArgumentException("cannot mutably reborrow a shared borrow");
                    return new Borrow(existing.target(), true);
                }
                return new Borrow(operand, true);
            }
            if (unary.operator().equals("!")) {
                requireAssignable(operand, Primitive.BOOL, "! operand");
                return Primitive.BOOL;
            }
            if (unary.operator().equals("~")) {
                requireInteger(operand, "~ operand");
                return Primitive.INT;
            }
            if (!Types.isNumeric(operand)) throw new IllegalArgumentException("unary " + unary.operator() + " needs a numeric operand");
            return operand;
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            if (binary.operator().equals("pipe")) {
                checkPipeTopology(binary, env, generics, self);
                // Still fail closed: the current actor mailbox send() is void
                // and lacks awaitable bounded admission. Do not silently spawn
                // actors or build an unbackpressured bridge.
                throw new IllegalArgumentException(
                        "typed pipe ports are compatible, but ActorStream runtime "
                        + "with bounded delivery/startup/cancellation is not implemented yet");
            }
            if (Ast.IoShorthand.isDirectionOperator(binary.operator())) {
                // The parser desugars the I/O statements; a `<<`/`>>` left in an
                // expression is a nested, chained or would-be shift use.
                throw new IllegalArgumentException("'" + binary.operator()
                        + "' is channel I/O, only valid as a statement: 'sink << value;',"
                        + " 'source >> val name;' or 'val name << source;'."
                        + " Chains and nested uses are rejected; use '<<<', '>>>' or 'ashr' for bit shifts");
            }
            Type left = typeOf(binary.left(), env, generics, self);
            requireRuntimeValue(left, "binary left operand");
            if (binary.operator().equals("&&") || binary.operator().equals("||")) {
                requireAssignable(left, Primitive.BOOL, "logical operand");
                Map<Env.Binding, Set<String>> afterLeft = env.initializationSnapshot();
                Type right = typeOf(binary.right(), env, generics, self);
                requireAssignable(right, Primitive.BOOL, "logical operand");
                // RHS is short-circuited, so it cannot establish definite
                // initialization for subsequent code.
                env.restoreInitialization(afterLeft);
                return Primitive.BOOL;
            }
            Type right = typeOf(binary.right(), env, generics, self);
            requireRuntimeValue(right, "binary right operand");
            return switch (binary.operator()) {
                case "^^" -> {
                    // Owner decision 2026-11-20: ^^ is integer XOR only.
                    if (left == Primitive.BOOL || right == Primitive.BOOL) {
                        throw new IllegalArgumentException(
                                "boolean '^^' operator is not allowed: '^^' is integer XOR; use Xor(bool, bool)");
                    }
                    requireInteger(left, "integer XOR left operand");
                    requireInteger(right, "integer XOR right operand");
                    yield Primitive.INT;
                }
                case "&", "|", "^", "<<<", ">>>", "ashr" -> {
                    requireInteger(left, "bitwise left operand");
                    requireInteger(right, "bitwise right operand");
                    yield Primitive.INT;
                }
                case "eq", "neq", "==", "!=" -> {
                    // Revalidate the typed AST: future macro/annotation expansion
                    // must not synthesize a legacy operator past lexical admission.
                    if (strictAttoEquality
                            && (binary.operator().equals("==") || binary.operator().equals("!="))) {
                        throw new IllegalArgumentException(
                                "ATTO_STRICT_INVALID_EQUALITY_TOKEN: use eq / neq / !eq");
                    }
                    requireEqualityComparable(left, right);
                    if (strictAttoEquality && Types.isNumeric(deref(left))
                            && Types.isNumeric(deref(right))) {
                        requireStrictNumericEqualitySourceTypes(
                                binary.left(), binary.right(), env);
                    }
                    yield Primitive.BOOL;
                }
                case "is" -> {
                    requireIdentityBearing(left, "left operand of 'is'");
                    requireIdentityBearing(right, "right operand of 'is'");
                    if (!typesMayOverlap(deref(left), deref(right))) {
                        throw new IllegalArgumentException(
                                "identity operands have disjoint runtime domains: " + left + " and " + right);
                    }
                    yield Primitive.BOOL;
                }
                case "<", "<=", ">", ">=" -> {
                    boolean sameNumeric = Types.isNumeric(left) && left.equals(right);
                    if (!sameNumeric && !(isStringLike(left) && isStringLike(right))) {
                        throw new IllegalArgumentException(
                                "comparison requires the same numeric type or two strings; "
                                + "use an explicit checked conversion");
                    }
                    yield Primitive.BOOL;
                }
                case "+" -> isStringLike(left) && isStringLike(right) ? Primitive.STRING : numericJoin(left, right, "+");
                case "-", "*", "%" -> numericJoin(left, right, binary.operator());
                case "/" -> {
                    Type result = numericJoin(left, right, "/");
                    // Preserve historical .ores real division; canonical checked
                    // i64 uses signed truncation and the same integral carrier.
                    yield result == Primitive.INT && !checkedI64Arithmetic ? Primitive.FLOAT : result;
                }
                default -> Unknown.INSTANCE;
            };
        }
        if (expr instanceof Ast.SpreadExpr) {
            throw new IllegalArgumentException(
                    "spread expressions are only valid as arguments to a variadic callable");
        }
        if (expr instanceof Ast.RuntimeCallExpr runtime) {
            if (runtime.operation().equals("spawn")) {
                if (runtime.arguments().size() != 1
                        || !(runtime.arguments().getFirst() instanceof Ast.NewExpr created)) {
                    throw new IllegalArgumentException(
                            "internal spawn intrinsic requires exactly one actor target");
                }
                Ast.ClassDecl actorClass = findClass(created.type().name());
                if (actorClass == null) {
                    throw new IllegalArgumentException(
                            "spawn target '" + created.type().name()
                                    + "' is not a source actor visible to this compilation unit");
                }
                rejectUnimportedClassNamespace(actorClass);
                if (actorClass.actorKind() == Ast.ActorKind.NONE) {
                    throw new IllegalArgumentException(
                            "spawn requires an actor class; '" + actorClass.name()
                                    + "' is an ordinary class");
                }
                if (actorClass.isAbstract()) {
                    throw new IllegalArgumentException(
                            "cannot spawn abstract actor '" + actorClass.name() + "'");
                }
                if (actorClass.actorConcurrency().transport() != Ast.ActorTransport.GENERIC) {
                    throw new IllegalArgumentException(
                            "actor '" + actorClass.name() + "' is a "
                                    + actorClass.actorConcurrency().transport()
                                    + " transport actor; generic spawn has no HTTP/TCP/WebSocket "
                                    + "request-dispatch adapter yet. Use an explicit transport "
                                    + "binding once the runtime provides one.");
                }
                if (!created.arguments().isEmpty()) {
                    throw new IllegalArgumentException(
                            "actor '" + actorClass.name()
                                    + "' does not accept constructor/startup arguments; "
                                    + "initialize actor-local state with fields and on_start()");
                }
                Type actorType = resolve(created.type(), generics, self);
                return new Named("ActorRef", List.of(actorType));
            }
            if (runtime.operation().equals("workflow_request")) {
                if (runtime.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "rt workflow_request requires one fixed-shape scalar list");
                }
                if (currentActorKind == Ast.ActorKind.UNTRUSTED) {
                    throw new IllegalArgumentException(
                            "untrusted actors cannot invoke workflow host services");
                }
                Type input = typeOf(runtime.arguments().getFirst(), env, generics, self);
                if (!(input instanceof ListType) && input != Unknown.INSTANCE) {
                    throw new IllegalArgumentException(
                            "rt workflow_request requires a List payload");
                }
                // Runtime validates all 15 scalar fields and sends the result
                // through a VM-owned Future; exact nominal types follow later.
                return new Named("Future", List.of(new ListType(Unknown.INSTANCE)));
            }
            if (runtime.operation().equals("cooperate")) {
                if (!runtime.arguments().isEmpty()) {
                    throw new IllegalArgumentException("rt cooperate takes no arguments");
                }
                if (currentActorKind == Ast.ActorKind.UNTRUSTED) {
                    throw new IllegalArgumentException(
                            "rt cooperate is not enabled for untrusted actors until continuation quotas preserve fuel/deadline state across scheduler handoffs");
                }
                return Primitive.VOID;
            }
            if (runtime.operation().equals("propagate")) {
                // `e?`: unwrap Ok/Some, or return the Err/None from the enclosing
                // callable, which must itself return a compatible Result/Option.
                Type operand = runtime.arguments().size() == 1
                        ? deref(typeOf(runtime.arguments().getFirst(), env, generics, self)) : null;
                Type enclosing = currentReturnScope == null ? null : deref(currentReturnScope);
                if (operand instanceof Named result && result.name().equals("Result") && result.arguments().size() == 2) {
                    if (!(enclosing instanceof Named outer && outer.name().equals("Result") && outer.arguments().size() == 2)) {
                        throw new IllegalArgumentException("'?' on a Result needs an enclosing callable that returns Result");
                    }
                    requireAssignable(result.arguments().get(1), outer.arguments().get(1), "'?' propagated error");
                    return result.arguments().get(0);
                }
                if (operand instanceof Named option && option.name().equals("Option") && option.arguments().size() == 1) {
                    if (!(enclosing instanceof Named outer && outer.name().equals("Option"))) {
                        throw new IllegalArgumentException("'?' on an Option needs an enclosing callable that returns Option");
                    }
                    return option.arguments().getFirst();
                }
                throw new IllegalArgumentException("'?' applies only to Result or Option values; got " + operand);
            }
            if (runtime.operation().equals("detach")) {
                Type detached = runtime.arguments().size() == 1
                        ? typeOf(runtime.arguments().getFirst(), env, generics, self) : null;
                if (!(detached instanceof Named future && future.name().equals("Future"))) {
                    throw new IllegalArgumentException("do task detaches only a task Future");
                }
                return Primitive.VOID;
            }
            if (runtime.operation().equals("typeof")) {
                if (runtime.arguments().size() != 1) throw new IllegalArgumentException("typeof expects one operand");
                typeOf(runtime.arguments().getFirst(), env, generics, self);
                return new Named("TypeInfo", List.of());
            }
            if (runtime.operation().equals("$caught_rethrow")) {
                if (!checkedCaughtRethrows.contains(runtime) || runtime.arguments().size() != 1
                        || typeOf(runtime.arguments().getFirst(), env, generics, self) != Unknown.INSTANCE)
                    throw new IllegalArgumentException("strict rethrow requires the original checked catch binding");
                return Primitive.VOID;
            }
            if (isExceptionalEffect(runtime) || runtime.operation().equals("recover")) {
                if (runtime.arguments().size() != 1) {
                    throw new IllegalArgumentException(runtime.operation() + " expects exactly one operand");
                }
                Type payload = typeOf(runtime.arguments().getFirst(), env, generics, self);
                if (runtime.operation().equals("recover")) {
                    // `recover handler;` takes a two-parameter (err, cursor) callback.
                    if (!(payload instanceof Function handler) || handler.parameters().size() != 2) {
                        throw new IllegalArgumentException(
                                "recover requires a |err, cursor| -> { ... } handler");
                    }
                    return Primitive.VOID;
                }
                // throw/raise/panic operands must be a statically validated Error.
                if (!isErrorType(payload)) {
                    throw new IllegalArgumentException(runtime.operation()
                            + " requires an Error value; got " + payload);
                }
                return Primitive.VOID;
            }
            if (runtime.arguments().size() != 1) {
                throw new IllegalArgumentException(
                        "rt " + runtime.operation() + " expects exactly one argument");
            }
            Type operand = typeOf(runtime.arguments().getFirst(), env, generics, self);
            if (runtime.operation().equals("fail")) {
                requireAssignable(operand, Primitive.STRING, "rt fail message");
                return Primitive.VOID;
            }
            return switch (runtime.operation()) {
                // Canonical rt borrow must preserve the same reborrow type
                // as the internal unary form, without nesting loan wrappers.
                case "borrow" -> operand instanceof Borrow existing
                        ? new Borrow(existing.target(), false) : new Borrow(operand, false);
                case "take" -> {
                    if (operand instanceof Borrow) {
                        throw new IllegalArgumentException(
                                "Atto ownership error: E_BORROW: rt take requires owned data; a borrow cannot regain ownership");
                    }
                    yield operand;
                }
                case "copy!!" -> {
                    if (operand != Primitive.INT && operand != Primitive.BOOL
                            && !(operand instanceof Types.BoolLiteral)) {
                        throw new IllegalArgumentException(
                                "E_COPY_GRAPH_UNPROVEN: copy!! requires an int or bool value");
                    }
                    yield operand;
                }
                case "copy", "share" -> {
                    if (containsUnprovenAtomicCell(operand, 0)) {
                        throw new IllegalArgumentException(
                                "rt " + runtime.operation()
                                        + " cannot duplicate or share Atomic<int> before "
                                        + "shared-domain ownership and lifetime lowering");
                    }
                    // A copied primitive is a detached value, not a retained loan.
                    // Keep nominal/container capabilities intact: their deep-copy
                    // and lifetime contracts require separate proofs.
                    if (runtime.operation().equals("copy")
                            && operand instanceof Borrow borrow
                            && borrow.target() instanceof Primitive primitive
                            && primitive != Primitive.VOID) {
                        yield primitive;
                    }
                    yield operand;
                }
                default -> throw new IllegalArgumentException(
                        "unknown runtime ownership operation 'rt " + runtime.operation() + "'");
            };
        }
        if (expr instanceof Ast.CallExpr call) {
            // Direct bare declaration names are not runtime call arguments, even
            // on builtin/variadic paths that do not invoke requireAssignable.
            // Lexical value bindings still take precedence over type names.
            for (Ast.Expr argument : call.arguments()) {
                if (argument instanceof Ast.NameExpr name
                        && env.lookup(name.name()) == null
                        && (findClass(name.name()) != null
                            || findInterface(name.name()) != null
                            || findTypeAlias(name.name()) != null)) {
                    throw new IllegalArgumentException(
                            "E_TYPE_NOT_VALUE: call argument cannot use type declaration '"
                                    + name.name() + "' as a runtime value");
                }
            }
            if (call.callee() instanceof Ast.MemberExpr shadowMember
                    && shadowMember.receiver() instanceof Ast.NameExpr shadowOwner
                    && env.lookup(shadowOwner.name()) != null
                    && nominalEnums != null
                    && nominalEnums.enums().containsKey(shadowOwner.name())) {
                throw new IllegalArgumentException("local binding '" + shadowOwner.name()
                        + "' shadows nominal enum namespace; enum cases cannot be reached through it");
            }
            if (call.callee() instanceof Ast.MemberExpr parseMember
                    && parseMember.receiver() instanceof Ast.NameExpr intOwner
                    && intOwner.name().equals("int") && parseMember.member().equals("parse")
                    && env.lookup("int") == null) {
                // int.parse(text): Ok(value) for a canonical decimal int, else Err(Error).
                if (call.arguments().size() != 1) throw new IllegalArgumentException("int.parse expects one string");
                requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self), Primitive.STRING, "int.parse text");
                return new Named("Result", List.of(Primitive.INT, new Named("Error", List.of())));
            }
            if (call.callee() instanceof Ast.MemberExpr enumMember
                    && enumMember.receiver() instanceof Ast.NameExpr enumOwner
                    && env.lookup(enumOwner.name()) == null
                    && nominalEnums != null) {
                NominalEnumRegistry.Case enumCase =
                        nominalEnums.caseOrNull(
                                enumOwner.name() + "." + enumMember.member());
                if (enumCase != null) {
                    rejectUnimportedTypeDependency(enumCase.owner());
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "enum constructors do not accept type arguments");
                    }
                    if (call.arguments().stream()
                            .anyMatch(argument -> argument instanceof Ast.SpreadExpr)) {
                        throw new IllegalArgumentException(
                                "enum constructors do not accept spread arguments");
                    }
                    int expected = enumCase.payload() == null ? 0 : 1;
                    if (call.arguments().size() != expected) {
                        throw new IllegalArgumentException(
                                "enum constructor " + enumCase.qualifiedName()
                                        + " expects " + expected + " argument(s)");
                    }
                    if (expected == 1) {
                        Type actual = typeOf(
                                call.arguments().getFirst(),
                                env,
                                generics,
                                self);
                        Type payload = resolve(
                                enumCase.payload(),
                                generics,
                                self);
                        requireAssignable(
                                actual,
                                payload,
                                "payload for " + enumCase.qualifiedName());
                    }
                    return new Named(enumCase.owner(), List.of());
                }
            }

            if (DirectNamedCallV1.hasNamed(call)) {
                return checkDirectNamedCallV1(call, env, generics, self);
            }
            // A host/compiler-side type_of query table exists, but the guest
            // intrinsic has no typed HIR or AOT machine-code lowering yet.
            // Fail closed rather than resolving a user-defined generic
            // function or silently falling back to runtime reflection.
            if (call.callee() instanceof Ast.NameExpr intrinsic
                    && intrinsic.name().equals("type_of")
                    && call.typeArgumentsPresent()) {
                throw new IllegalArgumentException(
                        "type_of<T>() requires compiler-backed guest AOT lowering; "
                        + "static descriptor query admission is not guest execution");
            }
            // Native .atto collection functions back these direct member calls.
            // Never fabricate an Unknown-valued polymorphic method signature.
            if (call.callee() instanceof Ast.MemberExpr collectionMethod
                    && Set.of("map", "filter", "reduce").contains(collectionMethod.member())) {
                Type collectionReceiver = deref(
                        typeOf(collectionMethod.receiver(), env, generics, self));
                if (collectionReceiver instanceof ListType list) {
                    return checkNativeCollectionCombinator(
                            call, list, collectionMethod.member(), env, generics, self);
                }
            }
            if (call.origin() == Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                    && call.callee() instanceof Ast.LambdaExpr inlineLambda) {
                if (call.typeArgumentsPresent() || call.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "inline pipeline lambda requires exactly one upstream argument and no type arguments");
                }
                // Infer the lambda input from the upstream value before
                // checking its body. A generic Unknown parameter would hide
                // invalid operations and corrupt downstream pipeline typing.
                Type upstream = typeOf(call.arguments().getFirst(), env, generics, self);
                checkedTuplePipeIntScopes.remove(call);
                return inferValuePipelineLambda(call, inlineLambda, upstream, env, generics, self);
            }
            if (call.callee() instanceof Ast.MemberExpr sumMethod
                    && Set.of("map", "map_err", "and_then", "or_else", "filter",
                              "ok_or_else", "unwrap_or_else", "ok_or", "transpose", "flatten", "ok").contains(sumMethod.member())) {
                Type sumReceiver = deref(typeOf(sumMethod.receiver(), env, generics, self));
                if (sumReceiver instanceof Named sum
                        && (sum.name().equals("Option") || sum.name().equals("Result"))) {
                    return checkTypedSumCombinator(call, sum, sumMethod.member(),
                            env, generics, self);
                }
            }
            if (canonicalStdoutCall(call, env)) {
                if (call.typeArgumentsPresent() || call.arguments().size() != 1
                        || call.arguments().getFirst() instanceof Ast.SpreadExpr
                        || call.arguments().getFirst() instanceof Ast.NamedArgExpr) {
                    throw new IllegalArgumentException("canonical buffered stdio requires one positional string");
                }
                Type actual = typeOf(call.arguments().getFirst(), env, generics, self);
                // String literals retain their precise type until contextual
                // widening. Do not accept unknown, borrowed or arbitrary
                // string-convertible values at this parking boundary.
                if (!isStringLike(actual)) {
                    throw new IllegalArgumentException("canonical buffered stdio requires owned string");
                }
                if (!canonicalStdoutCheckOnly) {
                    throw new IllegalArgumentException("STDOUT_RUNTIME_PARK_LOWERING_UNVERIFIED: canonical buffered stdio write/write_line is check-only");
                }
                canonicalStdoutSites.add(call);
                return Primitive.VOID;
            }
            if (call.callee() instanceof Ast.MemberExpr console
                    && console.receiver() instanceof Ast.NameExpr namespace
                    && namespace.name().equals("stdio") && env.lookup("stdio") == null
                    && (console.member().equals("print") || console.member().equals("println"))) {
                if (call.typeArgumentsPresent() || call.arguments().isEmpty()
                        || call.arguments().size() > 32) {
                    throw new IllegalArgumentException("stdio." + console.member()
                            + " requires 1 to 32 positional values and no type arguments");
                }
                for (Ast.Expr argument : call.arguments()) {
                    if (argument instanceof Ast.SpreadExpr) {
                        throw new IllegalArgumentException("stdio console spread is unsupported; use stdio.stdout.log");
                    }
                    requireRuntimeValue(typeOf(argument, env, generics, self), "stdio console argument");
                }
                return Primitive.VOID;
            }
            if (isBuiltinStdoutCall(call, "log", env) || isBuiltinStdoutCall(call, "log_blocking", env)
                    || isBuiltinStdoutCall(call, "log_async", env)) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException("stdio.stdout.log does not accept call-site type arguments");
                }
                for (Ast.Expr argument : call.arguments()) {
                    if (argument instanceof Ast.SpreadExpr spread) {
                        requireSpreadable(typeOf(spread.expression(), env, generics, self), "stdio.stdout.log spread");
                    } else {
                        requireRuntimeValue(typeOf(argument, env, generics, self), "stdio log argument");
                    }
                }
                return isBuiltinStdoutCall(call, "log_async", env)
                        ? new Named("Future", List.of(Primitive.VOID)) : Primitive.VOID;
            }
            if (isBuiltinStdoutCall(call, "logList", env)
                    || isBuiltinStdoutCall(call, "logList_async", env)) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException("stdio.stdout.logList does not accept call-site type arguments");
                }
                if (call.arguments().size() != 1 || call.arguments().getFirst() instanceof Ast.SpreadExpr) {
                    throw new IllegalArgumentException("stdio.stdout.logList expects exactly one array/list/tuple argument");
                }
                requireSpreadable(typeOf(call.arguments().getFirst(), env, generics, self), "stdio.stdout.logList");
                return isBuiltinStdoutCall(call, "logList_async", env)
                        ? new Named("Future", List.of(Primitive.VOID)) : Primitive.VOID;
            }
            // An actor's receive method is scheduler-owned ingress, not an
            // implicitly callable self method. Check the enclosing actor
            // symbol so unrelated top-level functions named receive remain legal.
            if (call.callee() instanceof Ast.NameExpr bareReceive
                    && bareReceive.name().equals("receive")
                    // A lexical callable shadows the method name. Never
                    // mistake that distinct symbol for mailbox ingress.
                    && env.lookup(bareReceive.name()) == null
                    && currentActorKind != Ast.ActorKind.NONE
                    && currentClassOwner != null
                    && findMethodsByName(
                            currentClassOwner, "receive", new LinkedHashSet<>()).stream()
                            .anyMatch(method -> !method.isStatic())) {
                throw new IllegalArgumentException(
                        "actor mailbox handler '" + currentClassOwner.name()
                                + ".receive' is runtime-only and cannot be called directly; "
                                + "send an owned message through ActorRef.send(...)");
            }
            if (call.callee() instanceof Ast.NameExpr name
                    && name.name().equals("init")) {
                throw new IllegalArgumentException(
                        "init is a lifecycle hook and cannot be called directly; startup invokes it exactly once");
            }
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.member().equals("init")
                    && member.receiver() instanceof Ast.NameExpr namespace
                    && modules.containsKey(namespace.name())) {
                throw new IllegalArgumentException(
                        "module init is a lifecycle hook and cannot be called directly; startup invokes it exactly once");
            }
            // Distinguish a prohibited synchronous actor invocation from
            // extraction of a scheduler-dispatched callable value.
            if (currentActorKind != Ast.ActorKind.NONE
                    && call.origin() == Ast.CallOrigin.DIRECT
                    && call.callee() instanceof Ast.MemberExpr importedActor
                    && importedActor.receiver() instanceof Ast.NameExpr importedNamespace
                    && env.lookup(importedNamespace.name()) == null) {
                String qualified = importedNamespace.name() + "." + importedActor.member();
                if (linkedActorEntryNames.contains(qualified)) {
                    throw new IllegalArgumentException(
                            "actor callable '" + qualified
                                    + "' cannot be synchronously invoked from another actor turn; "
                                    + "use mailbox-oriented actor composition");
                }
            }
            // Until compiler-owned sealed-state MIR exists on main, a bare
            // actor handle_state cannot bind an imported/root function. The
            // explicit imports::handle_state target remains a different symbol.
            if (call.origin() == Ast.CallOrigin.DIRECT
                    && currentInstanceMethodOwner != null
                    && currentInstanceMethodOwner.actorKind() != Ast.ActorKind.NONE
                    && call.callee() instanceof Ast.NameExpr reservedState
                    && isStateAccessIntrinsic(reservedState.name())) {
                throw new IllegalArgumentException(
                        "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: bare " + reservedState.name() + " "
                                + "requires the compiler-owned current-actor critical loan; "
                                + "use imports::handle_state(...) for an imported ordinary fnc");
            }
            // A direct unqualified call selects the entire *lexical* method
            // family before arity selection or file-root/import fallback.
            // The explicit self.method checker enforces all inherited visibility,
            // generic, actor-turn, loan and suspension requirements.
            if (call.callee() instanceof Ast.NameExpr implicit
                    && lexicalMethodOwnsCallName(call, env, implicit.name())) {
                return typeOf(call.rewrite(
                                new Ast.MemberExpr(new Ast.NameExpr("self"), implicit.name()),
                                call.typeArguments(), call.typeArgumentsPresent(), call.arguments()),
                        env, generics, self);
            }
            // A lexical value shadows all method overloads. A non-callable
            // shadow is an error, not a reason to search another namespace.
            if (currentInstanceMethodOwner != null
                    && call.origin() == Ast.CallOrigin.DIRECT
                    && call.callee() instanceof Ast.NameExpr shadowing
                    && env.lookup(shadowing.name()) != null
                    && !CallableSelector.reservedImplicitReceiverCallName(shadowing.name())
                    && !(typeOf(shadowing, env, generics, self) instanceof Function)
                    && !findMethodsByName(
                            currentInstanceMethodOwner, shadowing.name(),
                            new LinkedHashSet<>()).isEmpty()) {
                throw new IllegalArgumentException(
                        "local '" + shadowing.name() + "' shadows an instance method "
                                + "and is not callable; write self." + shadowing.name() + "(...)");
            }
            // Import aliases never become arity fallbacks for a same-name
            // file-root family. Call imports::name(...) to select the import.
            if (call.callee() instanceof Ast.NameExpr localName
                    && env.lookup(localName.name()) == null
                    && importedFunctions.containsKey(localName.name())
                    && functions.containsKey(Parser.ROOT_MODULE + "." + localName.name())) {
                int arity = fixedCallArity(call.arguments(), env, generics, self,
                        "file-root function " + localName.name());
                if (findQualifiedFunction(
                        Parser.ROOT_MODULE + "." + localName.name(), arity) == null) {
                    throw new IllegalArgumentException(
                            "file-root callable '" + localName.name() + "' has no matching arity; "
                                    + "use imports::" + localName.name() + "(...) for the imported binding");
                }
            }
            if (call.callee() instanceof Ast.NameExpr functionName
                    && env.lookup(functionName.name()) == null) {
                int arity = fixedCallArity(
                        call.arguments(), env, generics, self,
                        "function " + functionName.name());
                Ast.FunctionDecl target = findFunction(functionName.name(), arity);
                if (target != null) {
                    rejectImplicitClassCallable(functionName.name());
                    if (target.actorKind() != Ast.ActorKind.NONE
                            && currentActorKind != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException(
                                "actor callable '" + target.name()
                                        + "' cannot be synchronously invoked from another actor turn; "
                                        + "use mailbox-oriented actor composition");
                    }
                    String label = "function " + functionName.name();
                    validateCallTypeArgumentMarker(call, target.genericParameters(), label);
                    Type result = checkGenericCallable(
                            target.genericParameters(),
                            target.parameters(),
                            target.returnType(),
                            call.arguments(),
                            env, generics, self,
                            null,
                            explicitGenericBindings(target.genericParameters(), call.typeArguments(), generics, self, label),
                            label, target.genericSpecs(),
                            GenericCallArguments.bind(
                                    target.genericParameters(), call.typeArguments(), label).inferenceHoles());
                    if (strictAttoEquality) {
                        checkStrictNumericCallArguments(target, call.arguments(), env);
                        checkStrictGenericChannelArguments(target, call, env, label);
                    }
                    requireSuspendableCall(target.suspends() && !target.generator(), "function '" + target.name() + "'");
                    recordStaticFunctionCall(target);
                    // This target is a checked local function declaration in the
                    // immutable, macro-expanded program. A runtime lexical value
                    // still wins if the identifier is shadowed.
                    if (target.genericParameters().isEmpty()
                            && CheckedDispatchPlansV1.fixedSourceArity(call)) {
                        recordCheckedDispatch(call, AotDispatchPlannerV1.CallKind.FREE_FUNCTION,
                                target.name(), arity, target, null, null);
                    }
                    return trappedCallableResult(target.trapped(), target.async(), target.suspends(), target.generator(), result);
                }
            }
            // A uniquely linked, concrete named import can be invoked
            // directly when no lexical/local callable family owns the name.
            // Reuse the explicit-import type/effect path, not a local AOT slot
            // or an opaque first-class callable. Actor calls remain explicit.
            if (currentActorKind == Ast.ActorKind.NONE
                    && call.origin() == Ast.CallOrigin.DIRECT
                    && call.callee() instanceof Ast.NameExpr importedName
                    && env.lookup(importedName.name()) == null
                    && !functions.containsKey(importedName.name())
                    && !functions.containsKey(Parser.ROOT_MODULE + "." + importedName.name())
                    && linkedImportCallables.contains(importedName.name())) {
                int arity = fixedCallArity(call.arguments(), env, generics, self,
                        "imported function " + importedName.name());
                Ast.FunctionDecl target = findQualifiedFunction(
                        Parser.IMPORTS_NAMESPACE + "." + importedName.name(), arity);
                if (target == null) {
                    throw new IllegalArgumentException("imported function '" + importedName.name()
                            + "' has no matching arity");
                }
                checkedLinkedIntCallScopes.remove(call);
                Type result = typeOf(call.rewrite(
                                new Ast.MemberExpr(new Ast.NameExpr(Parser.IMPORTS_NAMESPACE), importedName.name()),
                                call.typeArguments(), call.typeArgumentsPresent(), call.arguments()),
                        env, generics, self);
                // Deliberately limited to the closed synchronous int ABI.
                // Never manufacture width from an erased result or opaque import.
                if (strictAttoEquality && checkedI64Arithmetic && result == Primitive.INT
                        && !call.typeArgumentsPresent() && target.genericParameters().isEmpty()
                        && target.genericSpecs().isEmpty() && target.effects().isEmpty()
                        && target.kind() == Ast.CallableKind.FNC
                        && target.actorKind() == Ast.ActorKind.NONE
                        && !target.async() && !target.suspends() && !target.generator()
                        && !target.trapped() && !target.structural() && !target.nonLexical()
                        && Ast.TypeRef.simple("int").equals(target.returnType())
                        && target.parameters().size() == call.arguments().size()
                        && target.parameters().stream().allMatch(p ->
                                Ast.TypeRef.simple("int").equals(p.type())
                                        && !p.structural() && !p.mutable() && !p.consuming())
                        && call.arguments().stream().noneMatch(Ast.SpreadExpr.class::isInstance)) {
                    checkStrictNumericCallArguments(target, call.arguments(), env);
                    checkedLinkedIntCallScopes.put(call, env);
                }
                return result;
            }
            // Primitive display is explicit, deterministic, and not a host
            // Object.toString() escape hatch. Declared user functions win at
            // their exact arity; custom classes must call their own method.
            if (call.callee() instanceof Ast.NameExpr converter
                    && converter.name().equals("to_string")
                    && env.lookup("to_string") == null) {
                if (call.typeArgumentsPresent() || call.arguments().size() != 1
                        || call.arguments().getFirst() instanceof Ast.SpreadExpr) {
                    throw new IllegalArgumentException(
                            "to_string expects exactly one primitive value with no type arguments");
                }
                Type argument = deref(typeOf(call.arguments().getFirst(), env, generics, self));
                if (argument != Primitive.INT && argument != Primitive.BOOL && !isStringLike(argument)) {
                    throw new IllegalArgumentException(
                            "to_string requires int, bool or String; call a declared class to_string() method explicitly");
                }
                return Primitive.STRING;
            }
            String integerIntrinsic = integerIntrinsicName(call, env);
            if (integerIntrinsic != null) {
                return typeIntegerIntrinsicCall("Integer", integerIntrinsic, call, env, generics, self);
            }
            String mathIntrinsic = mathIntrinsicName(call, env);
            if (mathIntrinsic != null) {
                return typeMathIntrinsicCall(mathIntrinsic, call, env, generics, self);
            }
            String booleanIntrinsic = booleanIntrinsicName(call, env);
            if (booleanIntrinsic != null) {
                return typeBooleanIntrinsicCall(booleanIntrinsic, call, env, generics, self);
            }
            if (call.callee() instanceof Ast.MemberExpr importedCall
                    && importedCall.receiver() instanceof Ast.NameExpr namespace
                    && namespace.name().equals(Parser.IMPORTS_NAMESPACE)
                    && !linkedImportCallables.contains(importedCall.member())) {
                if (!importedFunctions.containsKey(importedCall.member())) {
                    throw new IllegalArgumentException(
                            "imports::" + importedCall.member()
                                    + " requires an explicitly named import fnc binding");
                }
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException(
                            "imports::" + importedCall.member()
                                    + " cannot specialize an opaque imported fnc");
                }
                fixedCallArity(call.arguments(), env, generics, self,
                        "imports::" + importedCall.member());
                return Unknown.INSTANCE;
            }
            if (call.callee() instanceof Ast.MemberExpr qualifiedCall
                    && qualifiedCall.receiver() instanceof Ast.NameExpr namespace
                    && (namespace.name().equals(Parser.PKG_ROOT_NAMESPACE)
                            || env.lookup(namespace.name()) == null)
                    && modules.containsKey(namespace.name().equals(Parser.PKG_ROOT_NAMESPACE)
                            ? Parser.ROOT_MODULE : namespace.name())) {
                boolean pkgRoot = namespace.name().equals(Parser.PKG_ROOT_NAMESPACE);
                String moduleName = pkgRoot ? Parser.ROOT_MODULE : namespace.name();
                if (pkgRoot && qualifiedCall.member().equals("init")) {
                    throw new IllegalArgumentException("pkg::init is a lifecycle hook, not a callable");
                }
                // Only a linker-checked named function in the synthetic import
                // namespace is an explicit cross-unit dependency. pkg:: and
                // all ambient same-file namespaces remain forbidden.
                if (!(moduleName.equals(Parser.IMPORTS_NAMESPACE)
                        && linkedImportCallables.contains(qualifiedCall.member())
                        && importedFunctions.containsKey(qualifiedCall.member()))) {
                    rejectUnimportedModuleNamespace(moduleName);
                }
                int arity = fixedCallArity(
                        call.arguments(), env, generics, self,
                        "function " + (pkgRoot ? "pkg::" : moduleName + ".") + qualifiedCall.member());
                Ast.FunctionDecl target = findQualifiedFunction(
                        moduleName + "." + qualifiedCall.member(), arity);
                if (target != null) {
                    if (pkgRoot && target.actorKind() != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException(
                                "pkg::" + target.name() + " cannot invoke an actor entry point");
                    }
                    if (target.actorKind() != Ast.ActorKind.NONE
                            && currentActorKind != Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException(
                                "actor callable '" + namespace.name() + "." + target.name()
                                        + "' cannot be synchronously invoked from another actor turn; "
                                        + "use mailbox-oriented actor composition");
                    }
                    String label = "function " + (pkgRoot ? "pkg::" : moduleName + ".")
                            + qualifiedCall.member();
                    validateCallTypeArgumentMarker(call, target.genericParameters(), label);
                    Type result = checkGenericCallable(
                            target.genericParameters(),
                            target.parameters(),
                            target.returnType(),
                            call.arguments(),
                            env, generics, self,
                            null,
                            explicitGenericBindings(target.genericParameters(), call.typeArguments(), generics, self, label),
                            label, target.genericSpecs(),
                            GenericCallArguments.bind(
                                    target.genericParameters(), call.typeArguments(), label).inferenceHoles());
                    requireSuspendableCall(target.suspends() && !target.generator(), "function '" + target.name() + "'");
                    recordStaticFunctionCall(target);
                    return trappedCallableResult(target.trapped(), target.async(), target.suspends(), target.generator(), result);
                }
                if (pkgRoot) {
                    throw new IllegalArgumentException(
                            "pkg::" + qualifiedCall.member()
                                    + " has no file-root function/routine at arity " + arity);
                }
            }
            if (call.callee() instanceof Ast.MemberExpr bufferCall
                    && bufferCall.receiver() instanceof Ast.NameExpr bufferFactory
                    && bufferFactory.name().equals("ByteBuffer")
                    && env.lookup("ByteBuffer") == null && findClass("ByteBuffer") == null) {
                if (!bufferCall.member().equals("allocate") || call.typeArgumentsPresent() || call.arguments().size() != 1) {
                    throw new IllegalArgumentException("ByteBuffer is created only by ByteBuffer.allocate(int size)");
                }
                requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self), Primitive.INT,
                        "ByteBuffer.allocate size");
                return new Named("ByteBuffer", List.of());
            }
            if (call.callee() instanceof Ast.MemberExpr bytesCall
                    && bytesCall.receiver() instanceof Ast.NameExpr bytesFactory
                    && bytesFactory.name().equals("Bytes")
                    && env.lookup("Bytes") == null
                    && findClass("Bytes") == null) {
                // Bytes v1 constructors (spec chapter 26). Each returns a
                // fresh immutable owned value.
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException("Bytes constructors take no type arguments");
                }
                switch (bytesCall.member()) {
                    case "empty" -> {
                        if (!call.arguments().isEmpty()) {
                            throw new IllegalArgumentException("Bytes.empty() takes no arguments");
                        }
                    }
                    case "from_list" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("Bytes.from_list expects one List<int>");
                        }
                        requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self),
                                new ListType(Primitive.INT), "Bytes.from_list argument");
                    }
                    case "from_string" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("Bytes.from_string expects one string");
                        }
                        requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self),
                                Primitive.STRING, "Bytes.from_string argument");
                    }
                    case "from_u8", "from_u16_be", "from_i16_be", "from_u32_be", "from_i32_be",
                            "from_i64_be", "from_uvarint", "from_zigzag_varint" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("Bytes." + bytesCall.member() + " expects one int");
                        }
                        requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self),
                                Primitive.INT, "Bytes." + bytesCall.member() + " argument");
                    }
                    case "join" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("Bytes.join expects one List<Bytes>");
                        }
                        requireAssignable(typeOf(call.arguments().getFirst(), env, generics, self),
                                new ListType(new Named("Bytes", List.of())), "Bytes.join argument");
                    }
                    default -> throw new IllegalArgumentException(
                            "unknown Bytes constructor " + bytesCall.member()
                                    + "; use Bytes.empty(), Bytes.from_list(List<int>) or Bytes.from_string(string)");
                }
                return new Named("Bytes", List.of());
            }
            if (call.callee() instanceof Ast.MemberExpr channelCall
                    && channelCall.receiver() instanceof Ast.NameExpr factory
                    && factory.name().equals("Channel")
                    && channelCall.member().equals("new")) {
                if (!call.typeArgumentsPresent() || call.typeArguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "Channel.new<T>(capacity) requires exactly one explicit element type");
                }
                if (call.arguments().size() != 1) {
                    throw new IllegalArgumentException("Channel.new<T> expects exactly one capacity");
                }
                requireAssignable(
                        typeOf(call.arguments().getFirst(), env, generics, self),
                        Primitive.INT,
                        "Channel.new capacity");
                Ast.TypeRef channelArgument = call.typeArguments().getFirst();
                if (channelArgument.isNamedParameter()
                        || (channelArgument.name().equals("_")
                                && channelArgument.arguments().isEmpty()
                                && !channelArgument.inferArguments())) {
                    throw new IllegalArgumentException(
                            "Channel.new<T> requires one positional concrete payload type");
                }
                Type element = resolve(channelArgument, generics, self);
                validateChannelPayloadType(element, "Channel.new");
                return new Named("Channel", List.of(element));
            }

            if (call.callee() instanceof Ast.MemberExpr queueCall
                    && queueCall.receiver() instanceof Ast.NameExpr factory
                    && factory.name().equals("BoundedQueue")
                    && env.lookup("BoundedQueue") == null
                    && findClass("BoundedQueue") == null && findTypeAlias("BoundedQueue") == null
                    && queueCall.member().equals("new")) {
                if (!call.typeArgumentsPresent() || call.typeArguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "BoundedQueue.new<T>(capacity[, max_pending]) requires exactly one explicit element type");
                }
                if (call.arguments().size() < 1 || call.arguments().size() > 2) {
                    throw new IllegalArgumentException(
                            "BoundedQueue.new<T> expects capacity and optional max_pending");
                }
                requireAssignable(
                        typeOf(call.arguments().getFirst(), env, generics, self),
                        Primitive.INT,
                        "BoundedQueue.new capacity");
                if (call.arguments().size() == 2) {
                    requireAssignable(
                            typeOf(call.arguments().get(1), env, generics, self),
                            Primitive.INT,
                            "BoundedQueue.new max_pending");
                }
                Ast.TypeRef queueArgument = call.typeArguments().getFirst();
                if (queueArgument.isNamedParameter()
                        || (queueArgument.name().equals("_")
                                && queueArgument.arguments().isEmpty()
                                && !queueArgument.inferArguments())) {
                    throw new IllegalArgumentException(
                            "BoundedQueue.new<T> requires one positional concrete payload type");
                }
                Type element = resolve(queueArgument, generics, self);
                requireLocalQueueScalar(queueArgument, element);
                for (String queueName : List.of("BoundedQueue", "QueueTicket", "QueuePush", "QueuePop")) {
                    if (findClass(queueName) != null || findTypeAlias(queueName) != null)
                        throw new IllegalArgumentException("BOUNDED_QUEUE_SCALAR_TRIAL: shadowed queue identity " + queueName);
                }
                return new Named("BoundedQueue", List.of(element));
            }

            if (call.callee() instanceof Ast.MemberExpr selectCaseCall
                    && selectCaseCall.receiver() instanceof Ast.NameExpr factory
                    && factory.name().equals("SelectCase")) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException(
                            "SelectCase constructors infer channel element types");
                }
                return switch (selectCaseCall.member()) {
                    case "read" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("SelectCase.read expects one Channel<T>");
                        }
                        channelElementType(
                                typeOf(call.arguments().getFirst(), env, generics, self),
                                "SelectCase.read");
                        yield new Named("SelectCase", List.of());
                    }
                    case "write" -> {
                        if (call.arguments().size() != 2) {
                            throw new IllegalArgumentException(
                                    "SelectCase.write expects Channel<T>, value");
                        }
                        Type element = channelElementType(
                                typeOf(call.arguments().get(0), env, generics, self),
                                "SelectCase.write");
                        requireAssignable(
                                typeOf(call.arguments().get(1), env, generics, self),
                                element,
                                "SelectCase.write value");
                        requireStrictChannelWriteWidth(call.arguments().get(0), call.arguments().get(1), env);
                        yield new Named("SelectCase", List.of());
                    }
                    case "future" -> {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException("SelectCase.future expects one Future<T>");
                        }
                        Type pending = typeOf(call.arguments().getFirst(), env, generics, self);
                        if (!(pending instanceof Named future)
                                || !future.name().equals("Future")
                                || future.arguments().size() != 1) {
                            throw new IllegalArgumentException(
                                    "SelectCase.future requires Future<T>, got " + pending);
                        }
                        yield new Named("SelectCase", List.of());
                    }
                    case "default" -> {
                        if (!call.arguments().isEmpty()) {
                            throw new IllegalArgumentException("SelectCase.default expects no arguments");
                        }
                        yield new Named("SelectCase", List.of());
                    }
                    default -> throw new IllegalArgumentException(
                            "unknown SelectCase constructor '" + selectCaseCall.member() + "'");
                };
            }

            if (call.callee() instanceof Ast.MemberExpr selectSetCall
                    && selectSetCall.receiver() instanceof Ast.NameExpr factory
                    && factory.name().equals("SelectSet")
                    && selectSetCall.member().equals("new")) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException("SelectSet.new does not accept type arguments");
                }
                if (call.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "SelectSet.new expects one list/map of SelectCase values");
                }
                requireSelectCaseInput(
                        typeOf(call.arguments().getFirst(), env, generics, self),
                        false, "SelectSet.new");
                return new Named("SelectSet", List.of());
            }

            if (call.callee() instanceof Ast.MemberExpr planCall
                    && planCall.receiver() instanceof Ast.NameExpr factory
                    && (factory.name().equals("SelectPlan")
                            || factory.name().equals("DynamicSelectPlan"))
                    && planCall.member().equals("new")) {
                String kind = factory.name();
                if (call.typeArgumentsPresent() || call.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            kind + ".new expects one list/map of SelectCase values");
                }
                requireSelectCaseInput(
                        typeOf(call.arguments().getFirst(), env, generics, self),
                        false, kind + ".new");
                return new Named(kind, List.of());
            }

            if (call.callee() instanceof Ast.MemberExpr futureCall
                    && futureCall.receiver() instanceof Ast.NameExpr futureFactory
                    && futureFactory.name().equals("Future")
                    && (futureCall.member().equals("all") || futureCall.member().equals("race")
                        || futureCall.member().equals("first"))) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException(
                            "Future." + futureCall.member() + " does not accept call-site type arguments");
                }
                if (call.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "Future." + futureCall.member() + " expects exactly one list of Future values");
                }
                Type input = deref(typeOf(call.arguments().getFirst(), env, generics, self));
                if (!(input instanceof ListType list)) {
                    throw new IllegalArgumentException(
                            "Future." + futureCall.member() + " expects List<Future<T>>; got " + input);
                }
                Type child = list.element();
                Type value;
                if (child == Unknown.INSTANCE) {
                    value = Unknown.INSTANCE;
                } else if (child instanceof Named named
                        && named.name().equals("Future")
                        && named.arguments().size() == 1) {
                    value = named.arguments().getFirst();
                } else {
                    throw new IllegalArgumentException(
                            "Future." + futureCall.member() + " expects List<Future<T>>; got List<" + child + ">");
                }
                return futureCall.member().equals("all")
                        ? new Named("Future", List.of(new ListType(value)))
                        : new Named("Future", List.of(value));
            }
            // Stage-one AttoLang guest atomic: only signed i64, sequentially
            // consistent, with compiler-checked methods. Never infer a shared
            // pointer or capability from merely seeing the Atomic name.
            if (call.callee() instanceof Ast.MemberExpr atomicCall
                    && atomicCall.receiver() instanceof Ast.NameExpr atomicFactory
                    && atomicFactory.name().equals("Atomic")
                    && atomicCall.member().equals("new")) {
                if (env.lookup("Atomic") != null) {
                    throw new IllegalArgumentException("Atomic factory cannot be shadowed");
                }
                if (call.typeArgumentsPresent() || call.arguments().size() != 1) {
                    throw new IllegalArgumentException("Atomic.new expects exactly one signed int and no type arguments");
                }
                Type initial = typeOf(call.arguments().getFirst(), env, generics, self);
                requireAssignable(initial, Primitive.INT, "Atomic.new initial value");
                return new Named("Atomic", List.of(Primitive.INT));
            }
            if (call.callee() instanceof Ast.MemberExpr factoryCall
                    && factoryCall.receiver() instanceof Ast.NameExpr factory
                    && (factory.name().equals("Mutex") || factory.name().equals("SharedMutex"))
                    && factoryCall.member().equals("new")) {
                if (call.typeArgumentsPresent()) throw new IllegalArgumentException(factory.name() + ".new does not accept call-site type arguments");
                if (call.arguments().size() != 1) throw new IllegalArgumentException(factory.name() + ".new expects exactly one value");
                Type element = typeOf(call.arguments().getFirst(), env, generics, self);
                if (element instanceof Borrow) {
                    throw new IllegalArgumentException(
                            factory.name() + "<T> requires owned data; borrowed values cannot become mutex state");
                }
                if (factory.name().equals("SharedMutex") && !isSharedMutexPayloadSafe(element, new LinkedHashSet<>(), Map.of())) {
                    throw new IllegalArgumentException(
                            "SharedMutex<T> requires shared-safe owned data; borrows, Mutex, MutexGuard, Future, closures, and unresolved generic/dynamic values are not shareable");
                }
                return new Named(factory.name(), List.of(element));
            }
            if (call.callee() instanceof Ast.NameExpr contextCall
                    && (contextCall.name().equals("task_context")
                        || contextCall.name().equals("task_cancel_requested")
                        || contextCall.name().equals("$task_context_enter")
                        || contextCall.name().equals("$task_context_exit"))) {
                Type symbol = new Named("$builtin$Symbol", List.of());
                List<Type> arguments = call.arguments().stream()
                        .map(argument -> typeOf(argument, env, generics, self)).toList();
                switch (contextCall.name()) {
                    case "task_cancel_requested" -> {
                        if (!arguments.isEmpty()) {
                            throw new IllegalArgumentException("task_cancel_requested() takes no arguments");
                        }
                        return Primitive.BOOL;
                    }
                    case "task_context" -> {
                        if (arguments.size() != 1 || !arguments.getFirst().equals(symbol)) {
                            throw new IllegalArgumentException("task_context(#key) expects one Symbol key");
                        }
                        return new Named("Option", List.of(Primitive.STRING));
                    }
                    case "$task_context_enter" -> {
                        if (arguments.size() != 2 || !arguments.get(0).equals(symbol)
                                || !(arguments.get(1) == Primitive.STRING
                                        || arguments.get(1) instanceof StringLiteral)) {
                            throw new IllegalArgumentException(
                                    "task context(#key, value) requires a Symbol key and a String value");
                        }
                        return Primitive.VOID;
                    }
                    default -> {
                        return Primitive.VOID;
                    }
                }
            }
            if (call.callee() instanceof Ast.NameExpr name
                    && (name.name().equals("Some") || name.name().equals("Ok") || name.name().equals("Err"))) {
                if (call.typeArgumentsPresent()) {
                    throw new IllegalArgumentException(name.name() + " does not accept call-site type arguments");
                }
                // Zero-payload Ok() is legal only when the expected T is
                // void. Its inferred type remains Result<void, Unknown>,
                // so a Result<int,E> target rejects it without coercion.
                if (name.name().equals("Ok") && call.arguments().isEmpty()) {
                    return new Named("Result", List.of(Primitive.VOID, Unknown.INSTANCE));
                }
                if (call.arguments().size() != 1) {
                    throw new IllegalArgumentException(name.name() + " expects exactly one value");
                }
                Type value = widenCollectionElement(typeOf(call.arguments().getFirst(), env, generics, self));
                return switch (name.name()) {
                    case "Some" -> new Named("Option", List.of(value));
                    case "Ok" -> new Named("Result", List.of(value, Unknown.INSTANCE));
                    case "Err" -> new Named("Result", List.of(Unknown.INSTANCE, value));
                    default -> throw new IllegalStateException("unreachable sum constructor");
                };
            }
            if (call.callee() instanceof Ast.MemberExpr member) {
                Type receiver = deref(typeOf(member.receiver(), env, generics, self));
                Type receiverValueType = receiver;
                receiver = receiverDispatchType(receiver);
                if (member.member().equals("serve") && receiver instanceof Named server
                        && server.name().equals("HttpServer") && findClass("HttpServer") == null) {
                    return checkHttpServe(call, env, generics, self);
                }
                if (receiver instanceof Named enumReceiver && nominalEnums != null
                        && nominalEnums.enums().containsKey(enumReceiver.name())) {
                    // Enum body methods are lowered to `Enum$method(Enum self, ...)`.
                    String lowered = enumReceiver.name() + "$" + member.member();
                    if (findSingleFunction(lowered) == null) {
                        throw new IllegalArgumentException("enum " + enumReceiver.name()
                                + " has no method '" + member.member() + "'");
                    }
                    List<Ast.Expr> bound = new ArrayList<>();
                    bound.add(member.receiver());
                    bound.addAll(call.arguments());
                    return typeOf(new Ast.CallExpr(new Ast.NameExpr(lowered), call.typeArguments(),
                            call.typeArgumentsPresent(), bound, call.origin()), env, generics, self);
                }
                if (member.member().equals("unwrap_all")
                        && receiver instanceof Named outer
                        && outer.name().equals("Option")
                        && outer.arguments().size() == 1) {
                    int depth = 0;
                    Type current = receiver;
                    while (current instanceof Named layer
                            && layer.name().equals("Option")
                            && layer.arguments().size() == 1) {
                        if (++depth > 4096) {
                            throw new IllegalArgumentException(
                                    "Option.unwrap_all static depth exceeds 4096");
                        }
                        current = layer.arguments().getFirst();
                    }
                    // The compiler has already resolved the receiver's
                    // lexical type. Store an immutable call-site proof; the
                    // evaluator must not infer depth from OptionValue tags.
                    Ast.CheckedOptionDepth.record(call, depth);
                }

                // Nested extraction has no user-visible generic or value
                // arguments. Diagnose at the built-in boundary instead of
                // reporting an opaque first-class "call arity mismatch".
                if (receiver instanceof Named builtin
                        && ((builtin.name().equals("Future")
                                && member.member().equals("flatten"))
                            || (builtin.name().equals("Option")
                                && (member.member().equals("flatten")
                                    || member.member().equals("unwrap_all"))))) {
                    String operator = builtin.name() + "." + member.member();
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                operator + " does not accept call-site type arguments");
                    }
                    if (!call.arguments().isEmpty()) {
                        throw new IllegalArgumentException(operator + " expects no arguments");
                    }
                    // Direct invocation must NOT fall through to
                    // typeOf(call.callee()): that route intentionally rejects
                    // consuming nested extraction as a first-class member.
                    // The call-site has already been checked for arity, and
                    // unwrap_all has its static-depth proof attached above.
                    Type checkedOperation = builtin.name().equals("Option")
                            ? builtinOptionResultMember(receiver, member.member())
                            : builtinFutureMember(receiver, member.member());
                    if (!(checkedOperation instanceof Function checkedFunction)) {
                        throw new IllegalArgumentException(
                                operator + " requires a correctly typed receiver");
                    }
                    return checkedFunction.result();
                }

                // P0: Future callback combinators are direct-call typed operations.
                // Returning Future<U> from map produces Future<Future<U>>; only
                // explicitly invoked compose/flatMap removes that inner layer.
                // The old synthetic Future<Unknown> member signature allowed an
                // incompatible callback result to masquerade as any Future<T>.
                if (receiver instanceof Named typedFuture
                        && typedFuture.name().equals("Future")
                        && typedFuture.arguments().size() == 1
                        && Set.of("map", "compose", "flatMap", "flat_map", "onSuccess")
                                .contains(member.member())) {
                    String operation = "Future." + member.member();
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                operation + " does not accept call-site type arguments");
                    }
                    if (call.arguments().size() != 1
                            || call.arguments().getFirst() instanceof Ast.SpreadExpr) {
                        throw new IllegalArgumentException(
                                operation + " expects exactly one callable");
                    }
                    Type element = typedFuture.arguments().getFirst();
                    Ast.Expr callbackArgument = call.arguments().getFirst();
                    Type callbackType;
                    if (member.member().equals("onSuccess")
                            && callbackArgument instanceof Ast.LambdaExpr lambda) {
                        // Multi-statement observer callbacks are valid, but
                        // they must statically return void, never a payload.
                        Function expected = new Function(List.of(element), Primitive.VOID);
                        validateLambdaAgainstExpected(lambda, expected, env, generics, self);
                        callbackType = expected;
                    } else {
                        callbackType = typeOf(callbackArgument, env, generics, self);
                    }
                    if (!(callbackType instanceof Function callback)
                            || callback.parameters().size() != 1
                            || callback.async()
                            || callback.mutableParameters().contains(true)) {
                        throw new IllegalArgumentException(
                                operation + " expects a synchronous non-mutating one-argument callable");
                    }
                    requireAssignable(element, callback.parameters().getFirst(),
                            operation + " callback input");
                    requireAssignable(callback.parameters().getFirst(), element,
                            operation + " callback input");
                    Type mapped = callback.result();
                    if (member.member().equals("onSuccess")) {
                        if (mapped != Primitive.VOID) {
                            throw new IllegalArgumentException(
                                    "Future.onSuccess callback must return void");
                        }
                        return typedFuture;
                    }
                    // Unknown generic results cannot prove either wrapper
                    // identity or the callback's declared future layer count.
                    if (containsUnknown(mapped)) {
                        throw new IllegalArgumentException(
                                operation + " callback result is not statically known");
                    }
                    if (member.member().equals("map")) {
                        return new Named("Future", List.of(mapped));
                    }
                    if (!(mapped instanceof Named nested)
                            || !nested.name().equals("Future")
                            || nested.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                operation + " callback must return Future<T>");
                    }
                    // Flatten exactly the Future layer explicitly returned by
                    // this callback; deeper Future layers remain intact.
                    return mapped;
                }

                boolean actorSelf = currentActorKind != Ast.ActorKind.NONE
                        && member.receiver() instanceof Ast.NameExpr selfName
                        && selfName.name().equals("self");
                if (actorSelf && (member.member().equals("on_start")
                        || member.member().equals("receive"))) {
                    throw new IllegalArgumentException(
                            member.member()
                                    + " is a reserved actor lifecycle hook and cannot be called directly");
                }
                if (actorSelf
                        && (member.member().equals("send")
                            || member.member().equals("end")
                            || member.member().equals("endWithCleanup"))) {
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "self." + member.member()
                                        + " does not accept call-site type arguments");
                    }
                    if (member.member().equals("send")) {
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException(
                                    "self.send expects exactly one outbound value");
                        }
                        Type payload = typeOf(call.arguments().getFirst(), env, generics, self);
                        validateActorCallableBoundaryType(
                                payload,
                                currentActorKind,
                                false,
                                "self.send outbound value");
                        if (currentClassOwner != null) {
                            StreamPorts ports = streamPortsForClass(
                                    currentClassOwner, nominalClassType(currentClassOwner));
                            if (ports != null) {
                                if (ports.output() == Primitive.VOID)
                                    throw new IllegalArgumentException(
                                            "StreamOperator sink '" + currentClassOwner.name()
                                            + "' cannot emit a value with self.send");
                                requireAssignable(payload, ports.output(),
                                        "StreamOperator output of actor '" + currentClassOwner.name() + "'");
                            }
                        }
                        return Primitive.VOID;
                    }
                    if (member.member().equals("end")) {
                        if (!call.arguments().isEmpty()) {
                            throw new IllegalArgumentException(
                                    "self.end expects no arguments; use self.endWithCleanup(...) for final cleanup");
                        }
                        return Primitive.VOID;
                    }

                    if (call.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "self.endWithCleanup expects exactly one final cleanup function");
                    }
                    Ast.Expr cleanup = call.arguments().getFirst();
                    Function expectedCleanup =
                            new Function(List.of(), Primitive.VOID);
                    if (cleanup instanceof Ast.LambdaExpr lambda) {
                        validateLambdaAgainstExpected(
                                lambda,
                                expectedCleanup,
                                env,
                                generics,
                                self);
                    } else {
                        Type cleanupType =
                                typeOf(cleanup, env, generics, self);
                        if (!(cleanupType instanceof Function function)
                                || function.async()
                                || !function.parameters().isEmpty()
                                || function.result() != Primitive.VOID) {
                            throw new IllegalArgumentException(
                                    "self.endWithCleanup cleanup must be a synchronous zero-argument function returning void");
                        }
                    }
                    return Primitive.VOID;
                }

                if (receiver instanceof Named actorNamespace
                        && actorNamespace.name().equals("actor")
                        && member.member().equals("group")) {
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "actor.group does not accept type arguments");
                    }
                    if (call.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "actor.group expects exactly one group name");
                    }
                    requireAssignable(
                            typeOf(call.arguments().getFirst(), env, generics, self),
                            Primitive.STRING,
                            "actor.group name");
                    return new Named("ActorGroup", List.of());
                }

                if (receiver instanceof Named actorGroup
                        && actorGroup.name().equals("ActorGroup")) {
                    return switch (member.member()) {
                        case "join", "leave", "contains" -> {
                            if (call.typeArgumentsPresent()) {
                                throw new IllegalArgumentException(
                                        "ActorGroup." + member.member()
                                                + " does not accept type arguments");
                            }
                            if (call.arguments().size() != 1) {
                                throw new IllegalArgumentException(
                                        "ActorGroup." + member.member()
                                                + " expects exactly one ActorRef");
                            }
                            Type target = deref(typeOf(
                                    call.arguments().getFirst(), env, generics, self));
                            if (!(target instanceof Named ref)
                                    || !ref.name().equals("ActorRef")) {
                                throw new IllegalArgumentException(
                                        "ActorGroup." + member.member()
                                                + " expects ActorRef<T>");
                            }
                            actorClassForRef(ref);
                            if ((member.member().equals("join")
                                    || member.member().equals("leave"))
                                    && currentActorKind != Ast.ActorKind.NONE) {
                                throw new IllegalArgumentException(
                                        "ActorGroup." + member.member()
                                                + " is a root/supervisor authority operation; "
                                                + "actor code cannot grant or revoke membership");
                            }
                            yield member.member().equals("contains")
                                    ? Primitive.BOOL : Primitive.VOID;
                        }
                        case "member_count" -> {
                            if (call.typeArgumentsPresent()
                                    || !call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.member_count expects no arguments or type arguments");
                            }
                            yield Primitive.INT;
                        }
                        case "close" -> {
                            if (call.typeArgumentsPresent()
                                    || !call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.close expects no arguments or type arguments");
                            }
                            if (currentActorKind != Ast.ActorKind.NONE) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.close is a root/supervisor authority operation");
                            }
                            yield Primitive.VOID;
                        }
                        case "topic" -> {
                            if (!call.typeArgumentsPresent()
                                    || call.typeArguments().size() != 1) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.topic<T> requires exactly one explicit payload type");
                            }
                            if (call.arguments().size() != 1
                                    && call.arguments().size() != 3) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.topic<T> expects name or name, policy, capacity");
                            }
                            Ast.TypeRef topicArgument = call.typeArguments().getFirst();
                            if (topicArgument.isNamedParameter()
                                    || (topicArgument.name().equals("_")
                                            && topicArgument.arguments().isEmpty()
                                            && !topicArgument.inferArguments())) {
                                throw new IllegalArgumentException(
                                        "ActorGroup.topic<T> requires one positional concrete payload type");
                            }
                            Type payload = resolve(topicArgument, generics, self);
                            if (payload == Primitive.VOID) {
                                throw new IllegalArgumentException(
                                        "Topic<void> is invalid");
                            }
                            validateActorCallableBoundaryType(
                                    payload,
                                    Ast.ActorKind.SHARED,
                                    false,
                                    "Topic payload");
                            requireAssignable(
                                    typeOf(call.arguments().getFirst(), env, generics, self),
                                    Primitive.STRING,
                                    "ActorGroup.topic name");
                            if (call.arguments().size() == 3) {
                                if (currentActorKind != Ast.ActorKind.NONE) {
                                    throw new IllegalArgumentException(
                                            "actor code may resolve an existing Topic<T> but cannot define one");
                                }
                                requireAssignable(
                                        typeOf(call.arguments().get(1), env, generics, self),
                                        Primitive.STRING,
                                        "ActorGroup.topic policy");
                                requireAssignable(
                                        typeOf(call.arguments().get(2), env, generics, self),
                                        Primitive.INT,
                                        "ActorGroup.topic capacity");
                            }
                            yield new Named("Topic", List.of(payload));
                        }
                        default -> throw new IllegalArgumentException(
                                "unknown ActorGroup callable member '"
                                        + member.member() + "'");
                    };
                }

                if (receiver instanceof Named topic
                        && topic.name().equals("Topic")
                        && topic.arguments().size() == 1) {
                    Type payload = topic.arguments().getFirst();
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "Topic." + member.member()
                                        + " does not accept call-site type arguments");
                    }
                    return switch (member.member()) {
                        case "publish" -> {
                            if (call.arguments().size() != 1) {
                                throw new IllegalArgumentException(
                                        "Topic.publish expects exactly one value");
                            }
                            Type actual = typeOf(
                                    call.arguments().getFirst(), env, generics, self);
                            requireAssignable(actual, payload, "Topic.publish value");
                            yield new Named("Future", List.of(Primitive.VOID));
                        }
                        case "subscribe" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "Topic.subscribe expects no arguments");
                            }
                            if (currentActorKind != Ast.ActorKind.SHARED) {
                                throw new IllegalArgumentException(
                                        "Topic.subscribe currently requires a shared actor; "
                                                + "private/untrusted actors must use mailbox delivery");
                            }
                            yield new Named("Subscription", List.of(payload));
                        }
                        default -> throw new IllegalArgumentException(
                                "unknown Topic callable member '"
                                        + member.member() + "'");
                    };
                }

                if (receiver instanceof Named subscription
                        && subscription.name().equals("Subscription")
                        && subscription.arguments().size() == 1) {
                    Type payload = subscription.arguments().getFirst();
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "Subscription." + member.member()
                                        + " does not accept call-site type arguments");
                    }
                    return switch (member.member()) {
                        case "next" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "Subscription.next expects no arguments");
                            }
                            yield new Named("Future", List.of(payload));
                        }
                        case "try_read" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "Subscription.try_read expects no arguments");
                            }
                            yield new Named("Option", List.of(payload));
                        }
                        case "close" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "Subscription.close expects no arguments");
                            }
                            yield Primitive.VOID;
                        }
                        case "closed" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "Subscription.closed expects no arguments");
                            }
                            yield Primitive.BOOL;
                        }
                        default -> throw new IllegalArgumentException(
                                "unknown Subscription callable member '"
                                        + member.member() + "'");
                    };
                }

                if (receiver instanceof Named actorRef
                        && actorRef.name().equals("ActorRef")) {
                    Ast.ClassDecl actorClass = actorClassForRef(actorRef);
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "ActorRef." + member.member()
                                        + " does not accept call-site type arguments");
                    }
                    return switch (member.member()) {
                        case "send", "try_send", "send_async" -> {
                            if (call.arguments().size() != 1) {
                                throw new IllegalArgumentException(
                                        "ActorRef." + member.member()
                                                + " expects exactly one mailbox value");
                            }
                            Type payload = typeOf(
                                    call.arguments().getFirst(), env, generics, self);
                            validateActorCallableBoundaryType(
                                    payload,
                                    actorClass.actorKind(),
                                    false,
                                    "ActorRef." + member.member() + " mailbox value");
                            Type expectedPayload = actorMailboxPayloadType(actorRef);
                            requireAssignable(
                                    payload,
                                    expectedPayload,
                                    "ActorRef." + member.member() + " mailbox value for actor '"
                                            + actorClass.name() + "'");
                            yield switch (member.member()) {
                                case "try_send" -> Primitive.BOOL;
                                case "send_async" -> new Named("Future", List.of(Primitive.VOID));
                                default -> Primitive.VOID;
                            };
                        }
                        case "stop" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "ActorRef.stop expects no arguments");
                            }
                            yield Primitive.VOID;
                        }
                        case "cancel", "kill" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "ActorRef." + member.member()
                                                + " expects no arguments");
                            }
                            yield Primitive.BOOL;
                        }
                        case "get_ready", "get_done" -> {
                            if (!call.arguments().isEmpty()) {
                                throw new IllegalArgumentException(
                                        "ActorRef." + member.member()
                                                + " expects no arguments");
                            }
                            yield new Named("Future", List.of(Primitive.VOID));
                        }
                        case "ready", "done" -> throw new IllegalArgumentException(
                                "ActorRef lifecycle futures are methods: use get_ready() or get_done()");
                        case "outputs", "id", "kind" ->
                                throw new IllegalArgumentException(
                                        "ActorRef." + member.member()
                                                + " is a property and is not callable");
                        default -> throw new IllegalArgumentException(
                                "unknown ActorRef callable member '"
                                        + member.member() + "'");
                    };
                }

                if (receiver instanceof Named outputStream
                        && outputStream.name().equals("ActorOutputStream")) {
                    if (outputStream.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "ActorOutputStream<T> requires exactly one payload type");
                    }
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "ActorOutputStream." + member.member()
                                        + " does not accept call-site type arguments");
                    }
                    if (member.member().equals("next")) {
                        if (!call.arguments().isEmpty()) {
                            throw new IllegalArgumentException(
                                    "ActorOutputStream.next expects no arguments");
                        }
                        Type output = new Named(
                                "ActorOutput",
                                List.of(outputStream.arguments().getFirst()));
                        return new Named(
                                "Future",
                                List.of(new Named(
                                        "IteratorResult",
                                        List.of(output))));
                    }
                    throw new IllegalArgumentException(
                            "unknown ActorOutputStream callable member '"
                                    + member.member() + "'");
                }

                Type collectionBuiltin = builtinCollectionMember(receiver, member.member());
                if (collectionBuiltin != null) {
                    if (Set.of("sort", "sort_desc").contains(member.member())
                            && !(member.receiver() instanceof Ast.NameExpr)) {
                        throw new IllegalArgumentException(
                                "bounded sort requires a named mutable builtin Array<int> receiver");
                    }
                    if (member.member().equals("get_copy")
                            && !(member.receiver() instanceof Ast.NameExpr)) {
                        // The first scalar Copy lane requires an explicit
                        // compiler-checked named owner. Nested projections
                        // and temporaries need stronger root provenance.
                        throw new IllegalArgumentException(
                                "get_copy requires a named builtin Array<int>/List<int> receiver");
                    }
                    if (receiver instanceof Named map && map.name().equals("Map")
                            && (member.member().equals("set")
                                    || member.member().equals("put")
                                    || member.member().equals("delete"))) {
                        requireMapMutablePlace(member.receiver(), env, "put");
                    }
                    if (!(collectionBuiltin instanceof Function builtin)) {
                        throw new IllegalArgumentException(
                                "collection member '" + member.member() + "' is not callable");
                    }
                    if (call.typeArgumentsPresent()) {
                        throw new IllegalArgumentException(
                                "collection member '" + member.member()
                                        + "' does not accept call-site type arguments");
                    }
                    if (builtin.parameters().size() != call.arguments().size()) {
                        throw new IllegalArgumentException(
                                "collection member '" + member.member() + "' call arity mismatch");
                    }
                    for (int i = 0; i < builtin.parameters().size(); i++) {
                        Type actualArgument =
                                typeOf(call.arguments().get(i), env, generics, self);
                        requireReadonlyCapabilityPreserved(
                                actualArgument,
                                builtin.parameters().get(i),
                                "collection member argument " + (i + 1));
                        requireAssignable(
                                actualArgument,
                                builtin.parameters().get(i),
                                "collection member argument " + (i + 1));
                    }
                    return builtin.result();
                }
                if (receiver instanceof ListType || receiver instanceof Tuple) {
                    throw new IllegalArgumentException(
                            "unknown collection member '" + member.member() + "'");
                }

                if (receiver instanceof Named guard
                        && guard.name().equals("MutexGuard")
                        && guard.arguments().size() == 1) {
                    Type guardBuiltin = builtinMutexMember(receiver, member.member());
                    if (guardBuiltin instanceof Function builtin) {
                        if (call.typeArgumentsPresent()) {
                            throw new IllegalArgumentException("MutexGuard." + member.member()
                                    + " does not accept call-site type arguments");
                        }
                        if (builtin.parameters().size() != call.arguments().size()) {
                            throw new IllegalArgumentException("MutexGuard." + member.member() + " call arity mismatch");
                        }
                        for (int i = 0; i < builtin.parameters().size(); i++) {
                            Type actualArgument =
                                    typeOf(call.arguments().get(i), env, generics, self);
                            requireReadonlyCapabilityPreserved(
                                    actualArgument,
                                    builtin.parameters().get(i),
                                    "MutexGuard argument " + (i + 1));
                            requireAssignable(
                                    actualArgument,
                                    builtin.parameters().get(i),
                                    "argument " + (i + 1));
                        }
                        return builtin.result();
                    }
                    // Non-builtin members are direct calls on the protected value.
                    // Unwrap only for call resolution; plain guard.method remains
                    // non-reifiable through the ordinary MemberExpr path.
                    receiver = unwrapMutexGuard(receiver);
                    receiverValueType = receiver;
                }

                if (receiver instanceof Record record) {
                    List<ExpandedCallArgument> structuralArguments =
                            expandFixedCallArguments(
                                    call.arguments(), env, generics, self,
                                    "structural method " + member.member());
                    int structuralArity = structuralArguments.size();
                    String prefix = CallableSelector.instance(member.member(), structuralArity).mangledName() + "$generics";
                    List<Map.Entry<String, Type>> candidates = record.members().entrySet().stream()
                            .filter(entry -> entry.getKey().startsWith(prefix))
                            .toList();
                    if (candidates.size() > 1) {
                        throw new IllegalArgumentException(
                                "ambiguous structural method '" + member.member()
                                        + "' with arity " + structuralArity);
                    }
                    if (candidates.size() == 1) {
                        Map.Entry<String, Type> candidate = candidates.getFirst();
                        int genericArity = Integer.parseInt(candidate.getKey().substring(prefix.length()));
                        if (!(candidate.getValue() instanceof Function rawFunction)) {
                            throw new IllegalArgumentException(
                                    "structural method contract for '" + member.member() + "' is not callable");
                        }
                        Function fn = (Function) bindReceiverSelf(rawFunction, receiverValueType);

                        String label = "structural method " + member.member();
                        List<String> canonicalNames =
                                GenericCallArguments.canonicalStructuralNames(genericArity);
                        Set<String> canonicalGenerics = new LinkedHashSet<>(canonicalNames);
                        // Structural callable contracts retain only alpha-normalized
                        // generic slots, not their original source names. Never
                        // interpret caller-provided named arguments as these slots.
                        if (call.typeArguments().stream().anyMatch(Ast.TypeRef::isNamedParameter)) {
                            throw new IllegalArgumentException(
                                    label + " cannot use named generic arguments because structural "
                                            + "method contracts do not preserve source parameter names");
                        }
                        if (call.typeArgumentsPresent() && genericArity == 0) {
                            throw new IllegalArgumentException(
                                    label + " is not generic and cannot be called with <...> or <>");
                        }
                        Map<String, Type> bindings = explicitGenericBindings(
                                canonicalNames, call.typeArguments(), generics, self, label);
                        Set<String> fixedBindings = new HashSet<>(bindings.keySet());

                        List<Type> actuals = new ArrayList<>(structuralArguments.size());
                        for (int i = 0; i < structuralArguments.size(); i++) {
                            Type actual = expandedCallArgumentType(
                                    structuralArguments.get(i),
                                    fn.parameters().get(i),
                                    env, generics, self);
                            actuals.add(actual);
                            inferGenericBindings(
                                    fn.parameters().get(i),
                                    actual,
                                    bindings,
                                    fixedBindings,
                                    label);
                        }

                        Set<String> unbound = new HashSet<>(canonicalGenerics);
                        unbound.removeAll(bindings.keySet());
                        if (!unbound.isEmpty()) {
                            throw new IllegalArgumentException("cannot infer generic parameter(s) "
                                    + unbound.stream().sorted().toList() + " for " + label);
                        }
                        for (int i = 0; i < structuralArguments.size(); i++) {
                            Type expected = substituteGenerics(fn.parameters().get(i), bindings);
                            if (containsGenericNamed(expected, unbound)) {
                                throw new IllegalArgumentException(
                                        "cannot infer all generic parameters for "
                                                + label + " from argument " + (i + 1));
                            }
                            ExpandedCallArgument argument = structuralArguments.get(i);
                            if (argument.expression() != null) {
                                validateLambdaArgument(
                                        argument.expression(), expected, env, generics, self);
                            }
                            requireReadonlyCapabilityPreserved(
                                    actuals.get(i),
                                    expected,
                                    "argument " + (i + 1) + " to structural method");
                            requireMutableReferentCompatible(
                                    actuals.get(i),
                                    fn.mutableParameters().get(i),
                                    "argument " + (i + 1) + " to mutable structural method parameter");
                            requireAssignable(
                                    actuals.get(i),
                                    expected,
                                    "argument " + (i + 1));
                        }

                        Type result = substituteGenerics(fn.result(), bindings);
                        if (containsGenericNamed(result, unbound)) {
                            throw new IllegalArgumentException(
                                    "cannot infer generic return type for " + label
                                            + "; provide explicit type arguments or an inferable value parameter");
                        }
                        return result;
                    }
                }

                if (receiver instanceof ClassNamespace classNamespace) {
                    Ast.ClassDecl klass = findClass(classNamespace.className());
                    if (klass == null) throw new IllegalArgumentException("unknown class namespace '" + classNamespace.className() + "'");
                    int staticArity = fixedCallArity(
                            call.arguments(), env, generics, self,
                            "static function " + klass.name() + "." + member.member());
                    Ast.MethodDecl fn = findStaticFunction(klass, member.member(), staticArity, new LinkedHashSet<>());
                    if (fn == null) throw new IllegalArgumentException("no static function '" + member.member() + "' with arity " + staticArity + " on " + klass.name());
                    Ast.ClassDecl fnOwner = findDeclaringClass(klass, fn, new LinkedHashSet<>());
                    requireClassMemberVisible(fn.visibility(), fnOwner, "static function", fn.name());
                    validateCallTypeArgumentMarker(call, fn.genericParameters(), "static function " + fnOwner.name() + "." + fn.name());
                    List<String> callableGenerics = new ArrayList<>(fn.genericParameters());
                    String label = "static function " + klass.name() + "." + fn.name();
                    Type result = checkGenericCallable(
                            callableGenerics,
                            fn.parameters(),
                            fn.returnType(),
                            call.arguments(),
                            env, generics, self,
                            null,
                            explicitGenericBindings(fn.genericParameters(), call.typeArguments(), generics, self, label),
                            label);
                    requireSuspendableCall(fn.suspends(), "static function '" + fn.name() + "'");
                    // Only the exact class identity can consume this direct
                    // target: a new code generation has different AST owners.
                    if (klass.genericParameters().isEmpty() && fn.genericParameters().isEmpty()
                            && CheckedDispatchPlansV1.fixedSourceArity(call)) {
                        recordCheckedDispatch(call, AotDispatchPlannerV1.CallKind.STATIC_METHOD,
                                fn.name(), staticArity, null, klass, fn);
                    }
                    return callableResult(fn.async(), false, result);
                }
                if (receiver instanceof Named named) {
                    if (named.name().equals("SharedMutex")
                            && currentActorKind != Ast.ActorKind.NONE
                            && member.member().equals("with_lock")) {
                        throw new IllegalArgumentException(
                                "actor code cannot use blocking SharedMutex.with_lock(); use try_lock() or await lock_async()");
                    }
                    if ((named.name().equals("Mutex") || named.name().equals("SharedMutex"))
                            && named.arguments().size() == 1
                            && (member.member().equals("with_lock") || member.member().equals("recover"))) {
                        if (member.member().equals("recover") && !named.name().equals("SharedMutex")) {
                            throw new IllegalArgumentException("recover is only available on SharedMutex<T>");
                        }
                        if (call.arguments().size() != 1) {
                            throw new IllegalArgumentException(member.member() + " expects exactly one callback");
                        }
                        Ast.Expr callback = call.arguments().getFirst();
                        if (!(callback instanceof Ast.LambdaExpr lambda)) {
                            throw new IllegalArgumentException(
                                    member.member() + " requires an inline one-argument lambda so the protected borrow cannot escape");
                        }
                        validateMutexCallback(lambda, named.arguments().getFirst(), env, generics, self);
                        return Primitive.VOID;
                    }
                    Ast.ClassDecl klass = findClass(named.name());
                    if (klass != null) {
                        int methodArity = fixedCallArity(
                                call.arguments(), env, generics, self,
                                "method " + named.name() + "." + member.member());
                        ResolvedMethod target = findMethodTarget(
                                klass, named, member.member(), methodArity, new LinkedHashSet<>());
                        if (target == null) {
                            ResolvedField field = findFieldTarget(
                                    klass, named, member.member(), new LinkedHashSet<>());
                            if (field != null) {
                                requireClassMemberVisible(
                                        field.field().visibility(), field.owner(), "field", field.field().name());
                                if (call.typeArgumentsPresent()) {
                                    throw new IllegalArgumentException(
                                            "function-valued field '" + member.member()
                                                    + "' does not accept call-site type arguments");
                                }
                                Type fieldType = substituteGenerics(
                                        classFieldType(field.owner(), field.field()),
                                        classGenericBindings(field.owner(), field.ownerType()));
                                if (!(fieldType instanceof Function fn)) {
                                    throw new IllegalArgumentException(
                                            "field '" + member.member() + "' on " + named.name()
                                                    + " is not callable");
                                }
                                List<ExpandedCallArgument> fieldArguments =
                                        expandFixedCallArguments(
                                                call.arguments(), env, generics, self,
                                                "function-valued field " + member.member());
                                if (fn.parameters().size() != fieldArguments.size()) {
                                    throw new IllegalArgumentException(
                                            "function-valued field '" + member.member() + "' call arity mismatch");
                                }
                                for (int i = 0; i < fn.parameters().size(); i++) {
                                    ExpandedCallArgument argument = fieldArguments.get(i);
                                    if (argument.expression() != null) {
                                        validateLambdaArgument(
                                                argument.expression(), fn.parameters().get(i), env, generics, self);
                                    }
                                    Type actualArgument =
                                            expandedCallArgumentType(
                                                    argument, fn.parameters().get(i), env, generics, self);
                                    requireReadonlyCapabilityPreserved(
                                            actualArgument,
                                            fn.parameters().get(i),
                                            "argument " + (i + 1) + " to function-valued field");
                                    requireMutableReferentCompatible(
                                            actualArgument,
                                            fn.mutableParameters().get(i),
                                            "argument " + (i + 1) + " to mutable function-valued field parameter");
                                    requireAssignable(
                                            actualArgument,
                                            fn.parameters().get(i),
                                            "argument " + (i + 1));
                                }
                                return fn.result();
                            }
                            throw new IllegalArgumentException(
                                    "no method or callable field '" + member.member()
                                            + "' with arity " + methodArity
                                            + " on " + named.name());
                        }
                        Ast.MethodDecl method = target.method();
                        // A lexical self check is insufficient: a receiver may
                        // be an alias, an inherited actor type or a value from
                        // another compilation unit. Guard the resolved symbol.
                        if (klass.actorKind() != Ast.ActorKind.NONE
                                && !method.isStatic()
                                && method.name().equals("receive")) {
                            throw new IllegalArgumentException(
                                    "actor mailbox handler '" + klass.name()
                                            + ".receive' is runtime-only and cannot be called directly; "
                                            + "send an owned message through ActorRef.send(...)");
                        }
                        requireSuspendableCall(method.suspends(), "method '" + method.name() + "'");
                        Ast.ClassDecl owner = target.owner();
                        Named ownerType = target.ownerType();
                        requireClassMemberVisible(method.visibility(), owner, "method", method.name());
                        validateCallTypeArgumentMarker(call, method.genericParameters(), "method " + owner.name() + "." + method.name());
                        List<String> callableGenerics = new ArrayList<>(owner.genericParameters());
                        callableGenerics.addAll(method.genericParameters());
                        String label = "method " + owner.name() + "." + method.name();
                        Map<String, Type> bindings = new HashMap<>(classGenericBindings(owner, ownerType));
                        bindings.putAll(explicitGenericBindings(method.genericParameters(), call.typeArguments(), generics, self, label));
                        Type callableReceiver = receiverValueType instanceof SelfType
                                ? receiverValueType
                                : named;
                        Type result = checkGenericCallable(
                                callableGenerics,
                                method.parameters(),
                                method.returnType(),
                                call.arguments(),
                                env, generics, self,
                                callableReceiver,
                                bindings,
                                label);
                        // No sealed/final proof exists here. Record an open
                        // method slot, not a direct-call assertion. Runtime may
                        // skip the slot lookup only if the receiver's *actual*
                        // class identity equals the checked class identity.
                        if (klass.genericParameters().isEmpty() && method.genericParameters().isEmpty()
                                && CheckedDispatchPlansV1.fixedSourceArity(call)) {
                            recordCheckedDispatch(call, AotDispatchPlannerV1.CallKind.INSTANCE_METHOD,
                                    method.name(), methodArity, null, klass, method);
                            // A direct new of this concrete class cannot select a
                            // subclass override; no erased receiver or speculative
                            // name lookup is used. Inherited, generic, actor, and
                            // effectful calls keep their conservative width gate.
                            if (strictAttoEquality && member.receiver() instanceof Ast.NewExpr fresh
                                    && findClass(fresh.type().name()) == klass
                                    && !fresh.type().inferArguments() && fresh.type().arguments().isEmpty()
                                    && owner == klass && klass.actorKind() == Ast.ActorKind.NONE
                                    && !method.isAbstract() && !method.async() && !method.suspends()
                                    && method.effects().isEmpty()
                                    && !method.returnType().isBorrow()
                                    && method.returnType().arguments().isEmpty()
                                    && !method.returnType().inferArguments()
                                    && Set.of("int","i8","i16","i32","i64","u8","u16","u32","u64","uint",
                                            "float","f32","f64").contains(method.returnType().name())) {
                                String width = method.returnType().name();
                                String previous = checkedFreshMethodWidths.putIfAbsent(call, width);
                                if (previous != null && !previous.equals(width)) {
                                    throw new IllegalStateException("checked fresh method width changed");
                                }
                            }
                        }
                        return result;
                    }

                    Ast.InterfaceDecl iface = findInterface(named.name());
                    if (iface != null) {
                        int interfaceArity = fixedCallArity(
                                call.arguments(), env, generics, self,
                                "interface method " + named.name() + "." + member.member());
                        ResolvedInterfaceFunction target = findInterfaceFunctionTarget(
                                iface, named, member.member(), interfaceArity, new LinkedHashSet<>());
                        if (target == null) {
                            throw new IllegalArgumentException(
                                    "no interface method '" + member.member() + "' with arity "
                                            + interfaceArity + " on " + named.name());
                        }
                        Ast.InterfaceFunctionDecl method = target.function();
                        Ast.InterfaceDecl owner = target.owner();
                        Named ownerType = target.ownerType();
                        String label = "interface method " + owner.name() + "." + method.name();
                        validateCallTypeArgumentMarker(call, method.genericParameters(), label);

                        List<String> callableGenerics = new ArrayList<>(owner.genericParameters());
                        callableGenerics.addAll(method.genericParameters());
                        Map<String, Type> bindings = new HashMap<>(genericBindings(
                                owner.genericParameters(), ownerType.arguments(), "interface " + owner.name()));
                        bindings.putAll(explicitGenericBindings(
                                method.genericParameters(), call.typeArguments(), generics, self, label));

                        Type callableReceiver = receiverValueType instanceof SelfType
                                ? receiverValueType
                                : named;
                        return checkGenericCallable(
                                callableGenerics,
                                method.parameters(),
                                method.returnType(),
                                call.arguments(),
                                env, generics, self,
                                callableReceiver,
                                bindings,
                                label);
                    }
                }
            }
            if (call.typeArgumentsPresent()) {
                throw new IllegalArgumentException("call-site type arguments require a declared generic function or method");
            }
            Type callee = typeOf(call.callee(), env, generics, self);
            if (callee instanceof DiscardFunction discard) {
                for (Ast.Expr argument : call.arguments()) {
                    if (argument instanceof Ast.SpreadExpr) {
                        throw new IllegalArgumentException("a discard lambda needs a statically resolved arity; spread is not allowed");
                    }
                    typeOf(argument, env, generics, self);
                }
                return discard.result();
            }
            if (!(callee instanceof Function fn)) return Unknown.INSTANCE;
            List<ExpandedCallArgument> expanded =
                    expandFixedCallArguments(
                            call.arguments(), env, generics, self,
                            "function value call");
            // http.request(method, url, headers[, body]): the runtime accepts an
            // optional bounded String or Bytes body as a fourth argument.
            if (fn.parameters().size() == 3 && expanded.size() == 4
                    && call.callee() instanceof Ast.MemberExpr httpCall
                    && httpCall.member().equals("request")
                    && httpCall.receiver() instanceof Ast.NameExpr httpName
                    && httpName.name().equals("http") && env.lookup("http") == null) {
                Type body = expandedCallArgumentType(expanded.get(3), Unknown.INSTANCE, env, generics, self);
                Type expectedBody = body instanceof Named bytes && bytes.name().equals("Bytes")
                        ? body : Primitive.STRING;
                List<Type> withBody = new ArrayList<>(fn.parameters());
                withBody.add(expectedBody);
                List<Boolean> mutability = new ArrayList<>(fn.mutableParameters());
                mutability.add(false);
                fn = new Function(withBody, mutability, fn.async(), fn.result(), fn.effects());
            }
            if (fn.parameters().size() != expanded.size()) {
                throw new IllegalArgumentException("call arity mismatch: " + calleeLabel(call.callee())
                        + " takes " + fn.parameters().size() + " argument(s), got " + expanded.size());
            }
            for (int i = 0; i < fn.parameters().size(); i++) {
                ExpandedCallArgument argument = expanded.get(i);
                if (argument.expression() != null) {
                    validateLambdaArgument(argument.expression(), fn.parameters().get(i), env, generics, self);
                }
                Type actualArgument = expandedCallArgumentType(
                        argument, fn.parameters().get(i), env, generics, self);
                requireReadonlyCapabilityPreserved(
                        actualArgument,
                        fn.parameters().get(i),
                        "argument " + (i + 1) + " to function");
                requireMutableReferentCompatible(
                        actualArgument,
                        fn.mutableParameters().get(i),
                        "argument " + (i + 1) + " to mutable function parameter");
                requireAssignable(actualArgument, fn.parameters().get(i), "argument " + (i + 1));
            }
            return fn.result();
        }
        if (expr instanceof Ast.MemberExpr member) {
            // Nullary enum variants are immutable, nominal values. A payload-bearing
            // variant remains a constructor and cannot be referenced as a constant.
            // Resolve only a free enum namespace, never a shadowing local binding.
            if (member.receiver() instanceof Ast.NameExpr enumOwner
                    && env.lookup(enumOwner.name()) == null
                    && nominalEnums != null) {
                NominalEnumRegistry.Case enumCase = nominalEnums.caseOrNull(
                        enumOwner.name() + "." + member.member());
                if (enumCase != null) {
                    rejectUnimportedTypeDependency(enumCase.owner());
                    if (enumCase.payload() != null) {
                        throw new IllegalArgumentException(
                                "enum case " + enumCase.qualifiedName()
                                        + " requires a payload argument");
                    }
                    // A nullary case value has its enum type, so `let l = E.A; l = E.B;` is valid.
                    return new Named(enumCase.owner(), List.of());
                }
            }
            if (member.receiver() instanceof Ast.NameExpr importedNamespace
                    && env.lookup(importedNamespace.name()) == null) {
                String diagnostic = linkedDirectOnlyValueDiagnostics.get(
                        importedNamespace.name() + "." + member.member());
                if (diagnostic != null) throw new IllegalArgumentException(diagnostic);
            }
            if (member.receiver() instanceof Ast.NameExpr namespace
                    && (namespace.name().equals(Parser.PKG_ROOT_NAMESPACE)
                            || namespace.name().equals(Parser.IMPORTS_NAMESPACE))) {
                // Neither namespace grants an arbitrary callback value. An
                // imported fnc has no linked lifetime/effect signature yet.
                throw new IllegalArgumentException(
                        (namespace.name().equals(Parser.PKG_ROOT_NAMESPACE)
                                ? "pkg::" : "imports::")
                                + member.member() + " is direct-call-only");
            }
            if (member.receiver() instanceof Ast.NameExpr namespace
                    && namespace.name().equals("BooleanOps")
                    && !modules.containsKey("BooleanOps")
                    && isBooleanIntrinsicName(member.member())) {
                throw new IllegalArgumentException(
                        "overloaded builtin BooleanOps." + member.member()
                                + " must be called so arity can select the scalar or list overload");
            }
            if (member.receiver() instanceof Ast.NameExpr namespace
                    && env.lookup(namespace.name()) == null
                    && modules.containsKey(namespace.name())) {
                rejectUnimportedModuleNamespace(namespace.name());
                Ast.FunctionDecl moduleFunction = findSingleQualifiedFunction(
                        namespace.name() + "." + member.member());
                if (moduleFunction != null) {
                    if (moduleFunction.kind() == Ast.CallableKind.ROUTINE) {
                        throw new IllegalArgumentException("routine '" + namespace.name() + "." + member.member()
                                + "' is direct-call-only and cannot be used as a first-class callable value; "
                                + "invoke it directly or wrap the call in an explicit lambda");
                    }
                    if (moduleFunction.suspends()) {
                        throw new IllegalArgumentException(
                                "suspends function '" + namespace.name() + "." + member.member()
                                        + "' cannot be used as a first-class callable until Fnc types encode suspension; "
                                        + "invoke it directly from an async or suspends callable");
                    }
                    if (!moduleFunction.genericParameters().isEmpty()) {
                        throw new IllegalArgumentException(
                                "generic callable '" + namespace.name() + "." + member.member()
                                        + "' must be specialized by a direct call; polymorphic function values are not supported yet");
                    }
                    return trapFunctionType(moduleFunction, Set.of(), null);
                }
                Ast.ClassDecl memberClass = classes.get(namespace.name() + "." + member.member());
                if (memberClass != null) return new ClassNamespace(qualifiedClassName(memberClass));
            }
            if (member.receiver() instanceof Ast.NameExpr stdName && stdName.name().equals("std")
                    && env.lookup("std") == null && member.member().equals("process")) {
                return new Named("process", List.of());
            }
            if (member.member().equals("exit")
                    && ((member.receiver() instanceof Ast.NameExpr processName
                             && processName.name().equals("process") && env.lookup("process") == null)
                        || (member.receiver() instanceof Ast.MemberExpr namespace
                             && namespace.member().equals("process")
                             && namespace.receiver() instanceof Ast.NameExpr root
                             && root.name().equals("std") && env.lookup("std") == null))) {
                return new Function(List.of(Primitive.INT), Primitive.VOID);
            }
            if (member.member().equals("spawn")
                    && ((member.receiver() instanceof Ast.NameExpr processName
                             && processName.name().equals("process")
                             && env.lookup("process") == null)
                        || (member.receiver() instanceof Ast.MemberExpr namespace
                             && namespace.member().equals("process")
                             && namespace.receiver() instanceof Ast.NameExpr root
                             && root.name().equals("std")
                             && env.lookup("std") == null))) {
                // One restricted, explicit-cwd JVM host call. It cannot be
                // confused with the source actor spawn keyword. No shell,
                // environment inheritance, actor ownership or raw PID.
                Type child = new Named("ChildProcess", List.of());
                Type error = new Named("ProcessError", List.of());
                Type result = new Named("Result", List.of(child, error));
                return new Function(List.of(
                        Primitive.STRING, new ListType(Primitive.STRING),
                        Primitive.STRING), new Named("Future", List.of(result)));
            }
            if (member.receiver() instanceof Ast.NameExpr idName && idName.name().equals("process")
                    && env.lookup("process") == null && member.member().equals("unique_id")) {
                return new Function(List.of(), Primitive.STRING);
            }
            if (member.receiver() instanceof Ast.NameExpr sleepName && sleepName.name().equals("process")
                    && env.lookup("process") == null && member.member().equals("sleep_async")) {
                // Nonblocking timer: suspends the caller, never a scheduler thread.
                return new Function(List.of(Primitive.INT), new Named("Future", List.of(Primitive.VOID)));
            }
            if (member.receiver() instanceof Ast.NameExpr clockName && clockName.name().equals("process")
                    && env.lookup("process") == null
                    && (member.member().equals("monotonic_ns") || member.member().equals("unix_ms"))) {
                return new Function(List.of(), Primitive.INT);
            }
            if (member.receiver() instanceof Ast.NameExpr root
                    && canonicalStdoutRoot(root.name(), env)
                    && (canonicalStdoutEndpoint(root.name(), member.member())
                        || root.name().equals("stdio") && member.member().equals("meta")
                        || root.name().equals("process") && member.member().equals("stdmeta"))) {
                throw new IllegalArgumentException("canonical stdout endpoint is direct-write-only");
            }
            if (member.receiver() instanceof Ast.NameExpr name && name.name().equals("stdio")
                    && env.lookup("stdio") == null) {
                if (member.member().equals("print") || member.member().equals("print_blocking")
                        || member.member().equals("println") || member.member().equals("println_blocking"))
                    return new Function(List.of(Unknown.INSTANCE), Primitive.VOID);
                if (member.member().equals("println_async"))
                    return new Function(List.of(Unknown.INSTANCE), new Named("Future", List.of(Primitive.VOID)));
                if (member.member().equals("flush_async_logs"))
                    return new Function(List.of(), new Named("Future", List.of(Primitive.VOID)));
                if (member.member().equals("stdout") || member.member().equals("out")) return new Named("stdio.stdout", List.of());
                if (member.member().equals("stdin") || member.member().equals("in")) return new Named("stdio.stdin", List.of());
                if (member.member().equals("stderr") || member.member().equals("err")) return new Named("stdio.stderr", List.of());
            }
            Type receiver = typeOf(member.receiver(), env, generics, self);
            if (receiver instanceof Named typeInfo && typeInfo.name().equals("TypeInfo")
                    && typeInfo.arguments().isEmpty() && findClass("TypeInfo") == null) {
                if (member.member().equals("name")) return Primitive.STRING;
                if (member.member().equals("to_string")) return new Function(List.of(), Primitive.STRING);
                throw new IllegalArgumentException("TypeInfo has no member '" + member.member() + "'");
            }
            if (receiver instanceof Named named && named.name().equals("$TelemetrySpan")) {
                return switch (member.member()) {
                    case "attribute", "set_attribute" -> new Function(
                            List.of(Primitive.STRING, Unknown.INSTANCE), Primitive.VOID);
                    case "add_event" -> new Function(
                            List.of(Primitive.STRING), Primitive.VOID);
                    case "trace_id", "span_id" ->
                            new Function(List.of(), Primitive.STRING);
                    case "recording" ->
                            new Function(List.of(), Primitive.BOOL);
                    default -> throw new IllegalArgumentException(
                            "unknown telemetry span member " + member.member());
                };
            }
            Type sumReceiver = receiverDispatchType(deref(receiver));
            if (sumReceiver instanceof Named processType
                    && processType.arguments().isEmpty()) {
                if (processType.name().equals("ChildProcess")) {
                    Type error = new Named("ProcessError", List.of());
                    Type status = new Named("ExitStatus", List.of());
                    Type output = new Named("ProcessOutput", List.of());
                    return switch (member.member()) {
                        case "wait", "terminate", "kill" ->
                                new Function(List.of(), new Named("Future", List.of(
                                        new Named("Result", List.of(status, error)))));
                        case "collect_output" ->
                                new Function(List.of(), new Named("Future", List.of(
                                        new Named("Result", List.of(output, error)))));
                        case "try_wait" -> new Function(List.of(),
                                new Named("Option", List.of(status)));
                        case "alive" -> Primitive.BOOL;
                        case "close" -> new Function(List.of(), Primitive.VOID);
                        default -> throw new IllegalArgumentException(
                                "unknown ChildProcess member '" + member.member() + "'");
                    };
                }
                if (processType.name().equals("ExitStatus")) {
                    return switch (member.member()) {
                        case "code" -> Primitive.INT;
                        case "signaled" -> Primitive.BOOL;
                        case "success" -> new Function(List.of(), Primitive.BOOL);
                        default -> throw new IllegalArgumentException(
                                "unknown ExitStatus member '" + member.member() + "'");
                    };
                }
                if (processType.name().equals("ProcessOutput")) {
                    return switch (member.member()) {
                        case "stdout", "stderr" -> Primitive.STRING;
                        default -> throw new IllegalArgumentException(
                                "unknown ProcessOutput member '" + member.member() + "'");
                    };
                }
                if (processType.name().equals("ProcessError")) {
                    return switch (member.member()) {
                        case "kind", "message" -> Primitive.STRING;
                        default -> throw new IllegalArgumentException(
                                "unknown ProcessError member '" + member.member() + "'");
                    };
                }
            }
            // Nested extraction consumes the receiver. unwrap_all also
            // requires a checked static-depth proof bound to the CallExpr's
            // identity. A first-class method value would bypass both direct
            // call checks, potentially duplicating an affine payload.
            if (sumReceiver instanceof Named extractionReceiver
                    && extractionReceiver.arguments().size() == 1
                    && ((extractionReceiver.name().equals("Option")
                            && (member.member().equals("unwrap_all")
                                    || member.member().equals("flatten")))
                        || (extractionReceiver.name().equals("Future")
                            && member.member().equals("flatten")))) {
                throw new IllegalArgumentException(
                        extractionReceiver.name() + "." + member.member()
                                + " is a consuming nested extraction operation; "
                                + "invoke it directly rather than capturing a method value");
            }
            // Channels are actor-local capabilities, but their lifecycle can
            // be controlled by the owning source code without Java interop.
            if (sumReceiver instanceof Named channelType
                    && channelType.name().equals("Channel")
                    && channelType.arguments().size() == 1) {
                return switch (member.member()) {
                    case "close" -> new Function(List.of(), Primitive.VOID);
                    case "is_closed" -> new Function(List.of(), Primitive.BOOL);
                    default -> throw new IllegalArgumentException(
                            "unknown Channel member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named queueType
                    && queueType.name().equals("BoundedQueue")
                    && findClass("BoundedQueue") == null && findTypeAlias("BoundedQueue") == null
                    && queueType.arguments().size() == 1) {
                Type element = queueType.arguments().getFirst();
                Type ticket = new Named("QueueTicket", List.of());
                Type push = new Named("QueuePush", List.of(element));
                Type pop = new Named("QueuePop", List.of(element));
                return switch (member.member()) {
                    case "new_ticket" -> new Function(List.of(), ticket);
                    case "try_push" -> new Function(
                            List.of(element, ticket), push);
                    case "try_pop" -> new Function(List.of(), pop);
                    case "close" -> new Function(List.of(), Primitive.BOOL);
                    case "is_closed" -> new Function(List.of(), Primitive.BOOL);
                    case "capacity", "generation", "pending_registrations" ->
                            new Function(List.of(), Primitive.INT);
                    default -> throw new IllegalArgumentException(
                            "unknown BoundedQueue member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named ticketType
                    && ticketType.name().equals("QueueTicket")
                    && findClass("QueueTicket") == null && findTypeAlias("QueueTicket") == null
                    && ticketType.arguments().isEmpty()) {
                return switch (member.member()) {
                    case "cancel", "is_cancelled", "is_settled" ->
                            new Function(List.of(), Primitive.BOOL);
                    case "generation", "id" ->
                            new Function(List.of(), Primitive.INT);
                    default -> throw new IllegalArgumentException(
                            "unknown QueueTicket member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named pushType
                    && pushType.name().equals("QueuePush")
                    && findClass("QueuePush") == null && findTypeAlias("QueuePush") == null
                    && pushType.arguments().size() == 1) {
                return switch (member.member()) {
                    case "status" -> new Named("$builtin$Symbol", List.of());
                    case "take_value" -> new Function(
                            List.of(),
                            new Named("Option", List.of(pushType.arguments().getFirst())));
                    default -> throw new IllegalArgumentException(
                            "unknown QueuePush member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named popType
                    && popType.name().equals("QueuePop")
                    && findClass("QueuePop") == null && findTypeAlias("QueuePop") == null
                    && popType.arguments().size() == 1) {
                return switch (member.member()) {
                    case "status" -> new Named("$builtin$Symbol", List.of());
                    case "take_value" -> new Function(
                            List.of(),
                            new Named("Option", List.of(popType.arguments().getFirst())));
                    default -> throw new IllegalArgumentException(
                            "unknown QueuePop member '" + member.member() + "'");
                };
            }
            Type ioMember = builtinIoMember(sumReceiver, member.member());
            if (ioMember != null) return ioMember;
            Type httpMember = builtinHttpMember(sumReceiver, member.member());
            if (httpMember != null) return httpMember;
            Type futureMember = builtinFutureMember(sumReceiver, member.member());
            if (futureMember != null) return futureMember;
            if (sumReceiver instanceof Named actorRef
                    && actorRef.name().equals("ActorRef")) {
                actorClassForRef(actorRef);
                return switch (member.member()) {
                    case "get_ready", "get_done" ->
                            throw new IllegalArgumentException(
                                    "ActorRef." + member.member()
                                            + " is a method; invoke it with ()");
                    case "ready", "done" ->
                            throw new IllegalArgumentException(
                                    "ActorRef lifecycle futures are methods: use get_ready() or get_done()");
                    case "outputs" -> new Named(
                            "ActorOutputStream",
                            List.of(Unknown.INSTANCE));
                    case "id" -> new Named("ActorId", List.of());
                    case "kind" -> new Named("ActorKind", List.of());
                    case "send", "try_send", "send_async", "stop", "cancel", "kill" ->
                            throw new IllegalArgumentException(
                                    "ActorRef." + member.member()
                                            + " is direct-call-only; invoke it with (...)");
                    default -> throw new IllegalArgumentException(
                            "unknown ActorRef member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named outputStream
                    && outputStream.name().equals("ActorOutputStream")) {
                if (outputStream.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "ActorOutputStream<T> requires exactly one payload type");
                }
                return switch (member.member()) {
                    case "is_done" -> Primitive.BOOL;
                    case "next" -> throw new IllegalArgumentException(
                            "ActorOutputStream.next is direct-call-only; invoke it with ()");
                    default -> throw new IllegalArgumentException(
                            "unknown ActorOutputStream member '"
                                    + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named output
                    && output.name().equals("ActorOutput")) {
                if (output.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "ActorOutput<T> requires exactly one payload type");
                }
                return switch (member.member()) {
                    case "actor_id" -> new Named("ActorId", List.of());
                    case "sequence" -> Primitive.INT;
                    case "value" -> output.arguments().getFirst();
                    default -> throw new IllegalArgumentException(
                            "unknown ActorOutput member '" + member.member() + "'");
                };
            }
            if (sumReceiver instanceof Named mail
                    && mail.name().equals("ActorMail")) {
                if (mail.arguments().size() != 1) {
                    throw new IllegalArgumentException("ActorMail<T> requires exactly one payload type");
                }
                return switch (member.member()) {
                    case "value" -> mail.arguments().getFirst();
                    case "recipient" -> new Named("ActorId", List.of());
                    case "sender" -> new Named(
                            "Option",
                            List.of(new Named("ActorId", List.of())));
                    case "sequence" -> Primitive.INT;
                    default -> throw new IllegalArgumentException(
                            "unknown ActorMail member '" + member.member() + "'");
                };
            }
            // Array/list and tuple lengths are native integer properties.
            // Returning Unknown here makes safe bounds checks and subtraction
            // fail typechecking even when the receiver is statically typed.
            if ((sumReceiver instanceof ListType || sumReceiver instanceof Tuple)
                    && member.member().equals("length")) {
                return Primitive.INT;
            }
            // string.length counts Unicode codepoints (codepoints().length), never host UTF-16 units.
            if ((sumReceiver == Primitive.STRING || sumReceiver instanceof StringLiteral)
                    && member.member().equals("length")) {
                return Primitive.INT;
            }
            if (sumReceiver instanceof Function) {
                throw new IllegalArgumentException("unknown function member '" + member.member()
                        + "'; invoke directly or spread a statically known tuple with f(...args)");
            }
            if (sumReceiver instanceof ListType
                    && Set.of("map", "filter", "reduce", "sort", "sort_desc").contains(member.member())) {
                throw new IllegalArgumentException(
                        "collection." + member.member()
                                + " is a direct-call-only generic method; "
                                + "use values." + member.member() + "(...)");
            }
            if (member.member().equals("to_string")
                    && (sumReceiver == Primitive.INT || sumReceiver == Primitive.BOOL)) {
                return new Function(List.of(), Primitive.STRING);
            }
            Type collectionMember = builtinCollectionMember(sumReceiver, member.member());
            if (collectionMember != null
                    && sumReceiver instanceof Named map && map.name().equals("Map")
                    && (member.member().equals("set") || member.member().equals("put")
                            || member.member().equals("delete")
                            || member.member().equals("get_optional"))) {
                throw new IllegalArgumentException(
                        "Map." + member.member() + " is direct-call-only: "
                                + "mutable Map method values cannot be captured or transported");
            }
            if (isStringLike(sumReceiver)) {
                return switch (member.member()) {
                    case "to_string" -> new Function(List.of(), Primitive.STRING);
                    case "replace_literal" -> new Function(List.of(Primitive.STRING, Primitive.STRING), Primitive.STRING);
                    case "split_literal" -> new Function(List.of(Primitive.STRING), new ListType(Primitive.STRING));
                    case "utf8_bytes" -> new Function(List.of(), new ListType(Primitive.INT));
                    case "trim" -> new Function(List.of(), Primitive.STRING);
                    case "is_identifier", "is_route_segment" -> new Function(List.of(), Primitive.BOOL);
                    case "codepoints" -> new Function(List.of(), new ListType(Primitive.INT));
                    case "starts_with", "ends_with", "contains_literal" ->
                            new Function(List.of(Primitive.STRING), Primitive.BOOL);
                    default -> throw new IllegalArgumentException("unknown string member '" + member.member() + "'");
                };
            }
            if (collectionMember != null) return collectionMember;
            if (sumReceiver instanceof ListType || sumReceiver instanceof Tuple) {
                throw new IllegalArgumentException(
                        "unknown collection member '" + member.member() + "'");
            }
            Type iteratorMember = builtinIteratorMember(sumReceiver, member.member());
            if (iteratorMember != null) return iteratorMember;
            Type sumMember = builtinOptionResultMember(sumReceiver, member.member());
            if (sumMember != null) {
                // The synthetic callback signatures for combinators are not
                // first-class polymorphic function values. Reifying them would
                // expose Unknown result parameters and bypass direct-call
                // inference, allowing unsound generic widening.
                if (Set.of("map", "map_err", "and_then", "or_else",
                           "filter", "ok_or_else", "unwrap_or_else", "ok_or",
                           "transpose", "flatten").contains(member.member())) {
                    throw new IllegalArgumentException(
                            "Option/Result combinators require a direct call; "
                            + "first-class extraction is not yet type-safe");
                }
                return sumMember;
            }
            if (sumReceiver instanceof Named sumNamed
                    && (sumNamed.name().equals("Option") || sumNamed.name().equals("Result"))) {
                throw new IllegalArgumentException(
                        "unknown " + sumNamed.name() + " member '" + member.member() + "'");
            }
            Type mutexMember = builtinMutexMember(receiver, member.member());
            if (mutexMember != null) return mutexMember;
            Type atomicMember = builtinAtomicMember(receiver, member.member());
            if (atomicMember != null) return atomicMember;

            Type selectedReceiver = deref(receiver);

            if (selectedReceiver instanceof Named selected
                    && selected.name().equals("SelectResult")) {
                return switch (member.member()) {
                    case "index" -> Primitive.INT;
                    case "operation" -> Primitive.STRING;
                    case "value" -> Unknown.INSTANCE;
                    default -> throw new IllegalArgumentException(
                            "unknown SelectResult member '" + member.member() + "'");
                };
            }

            receiver = receiverDispatchType(unwrapMutexGuard(deref(receiver)));
            if (receiver instanceof Named named && named.name().equals("stdio.stdout")) {
                if (member.member().equals("write") || member.member().equals("write_blocking")
                        || member.member().equals("println") || member.member().equals("println_blocking")
                        || member.member().equals("logList")) {
                    return new Function(List.of(Unknown.INSTANCE), Primitive.VOID);
                }
                if (member.member().equals("println_async") || member.member().equals("logList_async")) {
                    return new Function(List.of(Unknown.INSTANCE), new Named("Future", List.of(Primitive.VOID)));
                }
                if (member.member().equals("log") || member.member().equals("log_blocking")
                        || member.member().equals("log_async")) {
                    throw new IllegalArgumentException(
                            "variadic stdio.stdout.log is direct-call-only; wrap it in an explicit lambda to reify logging behavior");
                }
            }
            if (receiver instanceof Named named
                    && named.name().equals("stdio.stdin")
                    && member.member().equals("read_line")) {
                // StdinFacade.readLine returns Some(line) or None at EOF.
                // An implicit Option<T> -> T conversion would hide EOF and
                // break the guest's explicit Option.is_none()/unwrap() guard.
                return new Function(
                        List.of(), new Named("Option", List.of(Primitive.STRING)));
            }
            if (member.receiver() instanceof Ast.NameExpr name
                    && (name.name().equals("process")
                        || name.name().equals("actor")
                        || name.name().equals("fs")
                        || name.name().equals("File")
                        || name.name().equals("network")
                        || name.name().equals("net")
                        || name.name().equals("http")
                        || name.name().equals("env"))) return Unknown.INSTANCE;
            if (member.receiver() instanceof Ast.NameExpr name && importedValues.contains(name.name())) {
                if (partiallyLinkedModules.contains(name.name())) {
                    Ast.FunctionDecl linked =
                            findSingleQualifiedFunction(name.name() + "." + member.member());
                    if (linked != null) return trapFunctionType(linked, Set.of(), null);
                }
                return Unknown.INSTANCE;
            }

            if (receiver instanceof ClassNamespace classNamespace) {
                Ast.ClassDecl klass = findClass(classNamespace.className());
                if (klass == null) throw new IllegalArgumentException("unknown class namespace '" + classNamespace.className() + "'");
                List<Ast.MethodDecl> functions = findStaticFunctionsByName(klass, member.member(), new LinkedHashSet<>());
                if (functions.size() == 1) {
                    Ast.MethodDecl fn = functions.getFirst();
                    Ast.ClassDecl fnOwner = findDeclaringClass(klass, fn, new LinkedHashSet<>());
                    requireClassMemberVisible(fn.visibility(), fnOwner, "static function", fn.name());
                    if (!fn.genericParameters().isEmpty()) {
                        throw new IllegalArgumentException(
                                "generic static function '" + klass.name() + "." + fn.name()
                                        + "' must be specialized by a direct call; polymorphic function values are not supported yet");
                    }
                    // Generator declarations are deliberately restricted to top-level/module
                    // callables, so class static functions cannot produce generator activations.
                    return functionType(fn.parameters(), fn.returnType(), fn.async(), false, Set.of(), null);
                }
                if (functions.size() > 1) throw new IllegalArgumentException("overloaded static function '" + member.member() + "' must be called so arity can select the overload");
                throw new IllegalArgumentException("unknown static member '" + member.member() + "' on " + klass.name());
            }

            if (receiver instanceof Record record) {
                Type result = record.members().get(member.member());
                if (result != null) return result;

                String methodPrefix = CallableSelector.instance(member.member(), 0).mangledName().replace("$arity0", "$arity");
                boolean structuralMethod = record.members().keySet().stream()
                        .anyMatch(key -> key.startsWith(methodPrefix) && key.contains("$generics"));
                if (structuralMethod) {
                    throw new IllegalArgumentException(
                            "structural method '" + member.member()
                                    + "' is direct-call-only and cannot be used as a first-class callable value; "
                                    + "invoke it directly or wrap that call in an explicit lambda");
                }
                throw new IllegalArgumentException("unknown structural member '" + member.member() + "'");
            }
            if (receiver instanceof Named named) {
                Ast.ClassDecl klass = findClass(named.name());
                if (klass != null) {
                    ResolvedField field = findFieldTarget(klass, named, member.member(), new LinkedHashSet<>());
                    if (field != null) {
                        requireClassMemberVisible(
                                field.field().visibility(), field.owner(), "field", field.field().name());
                        Type pattern = classFieldType(field.owner(), field.field());
                        return substituteGenerics(pattern, classGenericBindings(field.owner(), field.ownerType()));
                    }
                    List<Ast.MethodDecl> methods = findMethodsByName(klass, member.member(), new LinkedHashSet<>());
                    if (!methods.isEmpty()) {
                        // No first-class reference may bypass actor mailbox ingress,
                        // even if the receiver is not syntactically named self.
                        if (klass.actorKind() != Ast.ActorKind.NONE
                                && member.member().equals("receive")) {
                            throw new IllegalArgumentException(
                                    "actor mailbox handler '" + klass.name()
                                            + ".receive' is runtime-only and cannot be captured; "
                                            + "send an owned message through ActorRef.send(...)");
                        }
                        throw new IllegalArgumentException(
                                "instance method '" + klass.name() + "." + member.member()
                                        + "' is direct-call-only and cannot be used as a first-class callable value; "
                                        + "invoke it as receiver." + member.member()
                                        + "(...) or wrap that call in an explicit lambda");
                    }
                }

                Ast.InterfaceDecl iface = findInterface(named.name());
                if (iface != null && hasInterfaceFunctionNamed(
                        iface, member.member(), new LinkedHashSet<>())) {
                    throw new IllegalArgumentException(
                            "interface method '" + iface.name() + "." + member.member()
                                    + "' is direct-call-only and cannot be used as a first-class callable value; "
                                    + "invoke it as receiver." + member.member()
                                    + "(...) or wrap that call in an explicit lambda");
                }
            }
            return Unknown.INSTANCE;
        }
        if (expr instanceof Ast.IndexExpr indexed) {
            if (indexed.receiver() instanceof Ast.NameExpr namespace
                    && modules.containsKey(namespace.name())) {
                throw new IllegalArgumentException(
                        "module namespace '" + namespace.name()
                                + "' does not support computed property access; use a declared member name");
            }
            Type receiver = receiverDispatchType(deref(typeOf(indexed.receiver(), env, generics, self)));
            Type index = typeOf(indexed.index(), env, generics, self);
            String constantKey = constantStringKey(indexed.index(), env);
            Env.Binding indexedOwner = indexed.receiver() instanceof Ast.NameExpr ownerName
                    ? env.lookup(ownerName.name()) : null;
            // Indexed read of the compiler-owned scalar Map<K,V> is a checked
            // key lookup, not integer array indexing or dynamic host reflection.
            // Keep the narrow String/Symbol key and copyable scalar value gate
            // used by Map literal construction. All broader Map operations and
            // move-only value graphs remain explicitly unsupported.
            if (receiver instanceof Named typedMap
                    && typedMap.name().equals("Map")
                    && typedMap.arguments().size() == 2
                    && findClass("Map") == null) {
                Type mapKey = typedMap.arguments().get(0);
                Type mapValue = typedMap.arguments().get(1);
                if (!closedScalarMapDomains(typedMap)) {
                    throw new IllegalArgumentException(
                            "Map indexed read requires a proven String/Symbol/Bytes key and copyable scalar value");
                }
                requireAssignable(index, mapKey, "typed Map index key");
                return mapValue;
            }
            if (receiver instanceof Record record) {
                requireAssignable(index, Primitive.STRING, "record/struct field key");
                Map<String, Type> indexableMembers = indexableRecordMembers(record);
                if (record.kind() == AggregateKind.CONTRACT) {
                    Ast.CheckedStructuralFieldDomain.record(
                            indexed.receiver(), indexableMembers.keySet());
                }
                if (indexedOwner != null && indexedOwner.hasUninitializedFields()) {
                    if (constantKey != null) {
                        if (indexedOwner.isUninitialized(constantKey)) {
                            throw new IllegalArgumentException(
                                    "explicit struct field '" + constantKey
                                            + "' is read before initialization on '"
                                            + ((Ast.NameExpr) indexed.receiver()).name() + "'");
                        }
                    } else {
                        throw new IllegalArgumentException(
                                "dynamic indexed read cannot select from partially initialized struct '"
                                        + ((Ast.NameExpr) indexed.receiver()).name()
                                        + "'; initialize every field or use an exact initialized key");
                    }
                }
                if (constantKey != null) {
                    Type member = indexableMembers.get(constantKey);
                    if (member == null) {
                        throw new IllegalArgumentException(
                                "unknown record/struct field key '" + constantKey + "'");
                    }
                    return member;
                }
                if (indexableMembers.isEmpty()) {
                    throw new IllegalArgumentException(
                            "structural value has no indexable data fields");
                }
                return indexedElementUnion(indexableMembers.values());
            }
            if (receiver instanceof Named named) {
                Ast.ClassDecl klass = findClass(named.name());
                if (klass != null) {
                    requireAssignable(index, Primitive.STRING, "class field key");
                    if (!klass.actorKind().equals(Ast.ActorKind.NONE)) {
                        throw new IllegalArgumentException(
                                "computed indexing requires an ordinary class instance");
                    }
                    Ast.CheckedClassView.record(indexed.receiver(), named.name());
                    if (constantKey != null) {
                        ResolvedField field = findFieldTarget(
                                klass, named, constantKey, new LinkedHashSet<>());
                        if (field == null) {
                            throw new IllegalArgumentException(
                                    "unknown class field key '" + constantKey + "' on " + named.name());
                        }
                        requireClassMemberVisible(
                                field.field().visibility(), field.owner(), "field", field.field().name());
                        Type pattern = classFieldType(field.owner(), field.field());
                        return substituteGenerics(
                                pattern, classGenericBindings(field.owner(), field.ownerType()));
                    }
                    List<Type> fields = new ArrayList<>();
                    for (ResolvedField field : effectiveFieldTargets(
                            klass, named, new LinkedHashSet<>())) {
                        // Arbitrary dynamic keys must not become a private-field
                        // side channel. Outside the declaring class, fail closed
                        // if the runtime key could select an inaccessible field.
                        requireClassMemberVisible(
                                field.field().visibility(), field.owner(), "field", field.field().name());
                        Type pattern = classFieldType(field.owner(), field.field());
                        fields.add(substituteGenerics(
                                pattern, classGenericBindings(field.owner(), field.ownerType())));
                    }
                    if (fields.isEmpty()) {
                        throw new IllegalArgumentException(
                                "class '" + named.name() + "' has no indexable instance fields");
                    }
                    return indexedElementUnion(fields);
                }
            }
            requireAssignable(index, Primitive.INT, "array/list/tuple index");
            if (receiver instanceof ListType list) return list.element();
            if (receiver instanceof Tuple tuple) {
                if (tuple.elements().isEmpty()) {
                    throw new IllegalArgumentException("cannot index an empty finite tuple");
                }
                Long constant = constantTupleIndex(indexed.index(), env);
                if (constant != null) {
                    if (constant < 0 || constant >= tuple.elements().size()) {
                        throw new IllegalArgumentException(
                                "tuple index " + constant + " outside arity " + tuple.elements().size());
                    }
                    return tuple.elements().get(constant.intValue());
                }
                return indexedElementUnion(tuple.elements());
            }
            throw new IllegalArgumentException(
                    "indexing requires an array/list, tuple, record/struct, or class instance field");
        }
        if (expr instanceof Ast.NewExpr created) {
            if (opaqueJsonBindings.contains(created.type().name())) {
                throw new IllegalArgumentException("canonical Json and JsonValue are opaque; use Json.parse");
            }
            if (created.arguments().stream().anyMatch(Ast.NamedArgExpr.class::isInstance)) {
                throw new IllegalArgumentException(
                        "NAMED_CONSTRUCTOR_BINDING_UNSUPPORTED: named constructor arguments require "
                                + "the checked call-plan ABI and constructor runtime lowering");
            }
            if (created.type().name().equals("HttpResponse") && findClass("HttpResponse") == null) {
                if (created.type().inferArguments() || !created.type().arguments().isEmpty()
                        || created.arguments().size() > 1) {
                    throw new IllegalArgumentException(
                            "HttpResponse constructor currently accepts zero or one string body; "
                            + "status/headers/streams need the checked Fetch response initializer");
                }
                if (!created.arguments().isEmpty()) {
                    requireAssignable(typeOf(created.arguments().getFirst(), env, generics, self),
                            Primitive.STRING, "HttpResponse body");
                }
                return new Named("HttpResponse", List.of());
            }
            // Guest Symbols are immutable keys, not fresh reference capabilities.
            // Do not silently reinterpret the historical STABLE constructor.
            if (created.type().name().equals("Symbol")) {
                throw new IllegalArgumentException("new Symbol(...) is not supported; use #name or Symbol.stable(uuid)");
            }
            if (created.type().name().equals("DynamicStruct")) {
                throw new IllegalArgumentException(
                        "DynamicStruct has been removed; use infer struct{...}, "
                                + "struct{field: Type,...}{...}, or an explicit Map<K,V> collection");
            }
            Ast.ClassDecl klass = findClass(created.type().name());
            if (klass == null) return resolve(created.type(), generics, self);
            rejectUnimportedClassNamespace(klass);
            if (klass.isAbstract()) {
                throw new IllegalArgumentException("cannot instantiate abstract class '" + klass.name() + "'");
            }
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException("actor '" + klass.name()
                        + "' cannot be constructed with new; actor instances must be created through the actor runtime");
            }

            klass.annotations().stream().filter(a -> a.name().equals("Deprecated")).findFirst()
                    .ifPresent(deprecated -> warnings.add("W_DEPRECATED: class '" + klass.name() + "' is deprecated"
                            + (deprecated.arguments().isEmpty() ? ""
                                : ": " + deprecated.arguments().getFirst().stringLiteralValue())));
            Named nominal;
            if (created.type().inferArguments()) {
                if (!created.type().arguments().isEmpty()) {
                    throw new IllegalArgumentException("inferred constructor type arguments must use an empty <> marker");
                }
                nominal = inferConstructedClassType(klass, created.arguments(), env, generics, self);
            } else {
                Type resolvedCreated = resolve(created.type(), generics, self);
                if (!(resolvedCreated instanceof Named named)) {
                    throw new IllegalArgumentException("constructor target must resolve to a named class type");
                }
                nominal = named;
            }

            Ast.ConstructorDecl constructor = klass.constructor();
            if (constructor != null) {
                if (linkedClassAliases.containsKey(klass)
                        && constructor.visibility() != Ast.Visibility.PUBLIC) {
                    throw new IllegalArgumentException(
                            "constructor for imported class '" + qualifiedClassName(klass)
                                    + "' is private to its declaring module");
                }
                if (created.arguments().size() != constructor.arity()) {
                    throw new IllegalArgumentException(
                            "constructor for " + klass.name() + " expects "
                                    + constructor.arity() + " argument(s), got "
                                    + created.arguments().size());
                }
                Map<String, Type> classBindings = classGenericBindings(klass, nominal);
                Set<String> classGenerics = Set.copyOf(klass.genericParameters());
                Type constructorSelf = nominalClassType(klass);
                for (int i = 0; i < constructor.parameters().size(); i++) {
                    Ast.Param param = constructor.parameters().get(i);
                    Type expectedPattern = resolveParam(param, classGenerics, constructorSelf);
                    Type expected = substituteGenerics(expectedPattern, classBindings);
                    Type actualArgument =
                            typeOf(created.arguments().get(i), env, generics, self);
                    requireReadonlyCapabilityPreserved(
                            actualArgument,
                            expected,
                            "constructor parameter " + param.name());
                    requireMutableReferentCompatible(
                            actualArgument,
                            param.mutable(),
                            "constructor parameter '" + param.name() + "'");
                    requireAssignable(
                            actualArgument,
                            expected,
                            "constructor parameter " + param.name());
                }
                return nominal;
            }

            // Backward-compatible synthesized constructor: when no explicit
            // constructor exists, positional arguments still initialize fields
            // in effective storage order and remaining fields use initializers.
            List<ResolvedField> fields = effectiveFieldTargets(klass, nominal, new LinkedHashSet<>());
            if (created.arguments().size() > fields.size()) throw new IllegalArgumentException("constructor for " + klass.name() + " received too many positional fields");
            for (int i = 0; i < fields.size(); i++) {
                ResolvedField resolvedField = fields.get(i);
                Ast.FieldDecl field = resolvedField.field();
                if (i < created.arguments().size()) {
                    Type fieldPattern = classFieldType(resolvedField.owner(), field);
                    Type expected = substituteGenerics(
                            fieldPattern,
                            classGenericBindings(resolvedField.owner(), resolvedField.ownerType()));
                    Type actualArgument =
                            typeOf(created.arguments().get(i), env, generics, self);
                    requireReadonlyCapabilityPreserved(
                            actualArgument,
                            expected,
                            "constructor field " + field.name());
                    requireAssignable(
                            actualArgument,
                            expected,
                            "constructor field " + field.name());
                } else if (field.initializer() == null) {
                    throw new IllegalArgumentException("constructor for " + klass.name() + " is missing field '" + field.name() + "'");
                }
            }
            return nominal;
        }
        if (expr instanceof Ast.TaskExpr task) {
            if (task.payloadType() != null)
                return checkTaskExpression(task, resolve(task.payloadType(), generics, self), env, generics, self);
            if (task.typedCountedSelectI64())
                return checkTaskExpression(task, new ListType(Primitive.INT), env, generics, self);
            if (task.typedDefaultSelectI64())
                return checkTaskExpression(task, Primitive.INT, env, generics, self);
            // A value-producing task needs contextual Future<T> information so
            // every return path can be checked without guessing a result type.
            // A no-value task is unambiguously Future<void>.
            if (taskHasValueReturn(task.body())
                    && task.body().size() == 1
                    && task.body().getFirst() instanceof Ast.ReturnStmt only
                    && only.value() != null) {
                // Canonical `task { return expr; }` infers Future<typeof expr>,
                // typed in the task's own suspendable scope.
                boolean previousMaySuspend = currentMaySuspend;
                Type inferred;
                try {
                    currentMaySuspend = true;
                    inferred = typeOf(only.value(), new Env(env, env.descendantsNonLexical(), true),
                            generics, self);
                } finally {
                    currentMaySuspend = previousMaySuspend;
                }
                if (inferred != Unknown.INSTANCE) {
                    Type result = inferred == Primitive.VOID ? Primitive.VOID : inferred;
                    return checkTaskExpression(task, result, env, generics, self);
                }
            }
            if (taskHasValueReturn(task.body())) {
                throw new IllegalArgumentException(
                        "value-producing task blocks require a contextual Future<T> type; "
                                + "for example: let Future<int> t = cpu task { return 42; }");
            }
            checkTaskExpression(task, Primitive.VOID, env, generics, self);
            return new Named("Future", List.of(Primitive.VOID));
        }
        if (expr instanceof Ast.AwaitExpr awaited) {
            if (awaited.coreAdapter() && env.lookup("std") != null) {
                throw new IllegalArgumentException(
                        "std.await core adapter cannot resolve through a shadowed 'std' binding");
            }
            Type awaitedType = typeOf(awaited.expression(), env, generics, self);
            if (awaited.coreAdapter()
                    && !(awaitedType instanceof Named future
                        && future.name().equals("Future")
                        && future.arguments().size() == 1)) {
                // Ordinary 'await actor_ref' is a readiness operation, but
                // std.await is intentionally the unary Future<T> adapter.
                throw new IllegalArgumentException(
                        "std.await requires exactly one Future<T>; got " + awaitedType);
            }
            if (awaitedType instanceof Named named
                    && named.name().equals("Future")
                    && named.arguments().size() == 1) {
                return named.arguments().getFirst();
            }
            Type projectedResult = hasFutureResult(awaitedType, new LinkedHashSet<>());
            if (projectedResult != null) {
                if (awaitedType instanceof Named wrapper) {
                    Ast.ClassDecl concrete = findClass(wrapper.name());
                    if (concrete != null) {
                        if (concrete.actorKind() != Ast.ActorKind.NONE) {
                            throw new IllegalArgumentException(
                                    "await of actor HasFuture<T> is forbidden; use ActorRef<T>");
                        }
                        ResolvedMethod method = findMethodTarget(
                                concrete, wrapper, "get_future", 0, new LinkedHashSet<>());
                        if (method == null || method.method().isStatic()
                                || method.method().async() || method.method().suspends()
                                || method.method().isAbstract()
                                || !method.method().genericParameters().isEmpty()
                                || (method.method().explicitReceiverType() != null
                                    && method.method().explicitReceiverType().mutableBorrow())
                                || method.method().visibility() != Ast.Visibility.PUBLIC) {
                            throw new IllegalArgumentException(
                                    "await requires a public synchronous HasFuture.get_future() projection");
                        }
                    }
                }
                return projectedResult;
            }
            if (awaitedType instanceof Named actorRef
                    && actorRef.name().equals("ActorRef")) {
                // await spawn Actor() is a readiness barrier, not a termination
                // barrier. The expression retains its ActorRef<T> type.
                actorClassForRef(actorRef);
                return actorRef;
            }
            // Immediate int values already use the non-suspending identity
            // path in both guest evaluators. Canonical explicit `await f()` of a
            // suspends callable already completes in this suspendable scope, so
            // await is identity too. Anything else must be a Future.
            if (!awaited.coreAdapter() && (awaitedType == Primitive.INT
                    || (currentMaySuspend && awaited.expression() instanceof Ast.CallExpr))) {
                return awaitedType;
            }
            throw new IllegalArgumentException(
                    "await requires Future<T>, HasFuture<T>, or ActorRef<T>; got " + awaitedType);
        }
        if (expr instanceof Ast.ChannelOpExpr channelOp) {
            // A direct `writech stdio.out, v` / `readch stdio.in` names the endpoint without
            // reifying it (canonical stdout endpoints are direct-write-only).
            Type sink = channelOp.channel() instanceof Ast.MemberExpr endpoint
                    && endpoint.receiver() instanceof Ast.NameExpr stdioRoot
                    && stdioRoot.name().equals("stdio") && canonicalStdoutRoot("stdio", env)
                    && Set.of("out", "err", "in").contains(endpoint.member())
                    ? new Named(endpoint.member().equals("in") ? "stdio.stdin"
                            : endpoint.member().equals("err") ? "stdio.stderr" : "stdio.stdout", List.of())
                    : typeOf(channelOp.channel(), env, generics, self);
            if (sink instanceof Named stream && stream.name().startsWith("stdio.")) {
                // stdio streams are line channels: write a value to stdout/stderr,
                // read one line (string) from stdin.
                boolean write = channelOp.operation() == Ast.ChannelOperation.WRITE;
                if (write && (stream.name().equals("stdio.stdout") || stream.name().equals("stdio.stderr"))) {
                    typeOf(channelOp.value(), env, generics, self);
                    return Primitive.VOID;
                }
                if (!write && stream.name().equals("stdio.stdin")
                        && channelOp.mode() == Ast.WaitMode.BLOCKING) {
                    return Primitive.STRING;
                }
                throw new IllegalArgumentException((write ? "writech" : "readch")
                        + " is not supported on " + stream.name());
            }
            if (Ast.IoShorthand.isShorthandWrite(channelOp) && !isChannelType(sink)) {
                throw new IllegalArgumentException(
                        "'<<' writes to a Channel<T> sink; got " + sink + ". Use '<<<' for a bit shift");
            }
            Type element = channelElementType(
                    sink,
                    channelOp.operation() == Ast.ChannelOperation.READ ? "readch" : "writech");

            if (channelOp.operation() == Ast.ChannelOperation.WRITE) {
                requireAssignable(
                        typeOf(channelOp.value(), env, generics, self),
                        element,
                        "writech value");
                requireStrictChannelWriteWidth(channelOp.channel(), channelOp.value(), env);
                if (channelOp.callback()) {
                    if (channelOp.mode() != Ast.WaitMode.NONBLOCKING) {
                        throw new IllegalArgumentException(
                                "channel callbacks require nonblocking writech");
                    }
                    if (currentActorKind == Ast.ActorKind.NONE) {
                        throw new IllegalArgumentException(
                                "nb cb writech requires an actor execution domain because its callback runs later");
                    }
                    checkBlock(
                            channelOp.callbackBody(),
                            new Env(env, env.descendantsNonLexical(), true),
                            generics,
                            Primitive.VOID,
                            self);
                    return Primitive.VOID;
                }
                return switch (channelOp.mode()) {
                    case BLOCKING -> Primitive.VOID;
                    case NONBLOCKING -> new Named("Future", List.of(Primitive.VOID));
                    case IMMEDIATE -> new Named("TryWriteResult", List.of(element));
                };
            }

            return switch (channelOp.mode()) {
                case BLOCKING -> element;
                case NONBLOCKING -> new Named("Future", List.of(element));
                case IMMEDIATE -> new Named("Option", List.of(element));
            };
        }
        if (expr instanceof Ast.MatchExpr valueMatch) {
            checkedIntMatchScopes.remove(valueMatch);
            Type subject = deref(typeOf(valueMatch.subject(), env, generics, self));
            requireRuntimeValue(subject, "value match subject");
            Type declaredResult = valueMatch.resultType() == null ? null
                    : resolve(valueMatch.resultType(), generics, self);
            if (declaredResult == Primitive.VOID || declaredResult == Unknown.INSTANCE) {
                throw new IllegalArgumentException(
                        "value match result parameter must be a known, non-void value type");
            }
            if (declaredResult instanceof Borrow) {
                throw new IllegalArgumentException(
                        "value match cannot produce an explicit borrowed result until loan escape is proven");
            }
            Type result = declaredResult;
            boolean allExactInt = strictAttoEquality && !valueMatch.arms().isEmpty()
                    && (valueMatch.resultType() == null
                        || "int".equals(strictNumericName(valueMatch.resultType())));
            Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
            try {
                for (Ast.MatchValueArm arm : valueMatch.arms()) {
                    env.restoreInitialization(before);
                    Env armEnv = new Env(env);
                    checkPattern(arm.pattern(), subject, armEnv, generics, self);
                    narrowSubjectName(valueMatch.subject(), arm.pattern(), armEnv, generics, self);
                    if (arm.guard() != null) {
                        requireAssignable(
                                typeOfCondition(arm.guard(), armEnv, generics, self),
                                Primitive.BOOL,
                                "value match guard");
                    }

                    // V1 rejects earlier arm returns at AST admission. Check the
                    // statement prefix as an isolated control region so a
                    // break/continue cannot target a loop outside MatchExpr,
                    // while preserving async/suspends authority of the caller.
                    int previousLoopDepth = loopDepth;
                    Env previousTypeScope = currentTypeScope;
                    loopDepth = 0;
                    currentTypeScope = armEnv;
                    Type actual;
                    try {
                        Type armDeclared = arm.resultType() == null ? null
                                : resolve(arm.resultType(), generics, self);
                        if (armDeclared == Primitive.VOID || armDeclared == Unknown.INSTANCE
                                || armDeclared instanceof Borrow) {
                            throw new IllegalArgumentException(
                                    "value match arm result must be a known, non-void, non-borrowed value type");
                        }
                        if (armDeclared != null && declaredResult != null) {
                            requireReadonlyCapabilityPreserved(armDeclared, declaredResult, "value match arm annotation");
                            requireAssignable(armDeclared, declaredResult, "value match arm annotation");
                            requireAssignable(declaredResult, armDeclared, "value match arm annotation");
                            String armNumeric = strictNumericName(arm.resultType());
                            String matchNumeric = strictNumericName(valueMatch.resultType());
                            if (armNumeric != null && matchNumeric != null
                                    && !armNumeric.equals(matchNumeric)) {
                                throw new IllegalArgumentException(
                                        "value match arm annotation conflicts with explicit match result width");
                            }
                        }
                        Type expected = armDeclared != null ? armDeclared : declaredResult;
                        checkStatementsInExistingScope(
                                arm.prefixStatements(),
                                armEnv,
                                generics,
                                Primitive.VOID,
                                self);
                        actual = expected == null
                                ? typeOf(arm.value(), armEnv, generics, self)
                                : typeOfAgainstExpected(
                                        arm.value(), expected, armEnv, generics, self);
                        if (armDeclared != null) {
                            requireStrictNumericSourceAssignment(arm.resultType(), arm.value(),
                                    armEnv, "value match arm annotation");
                            if (actual == Primitive.VOID || actual == Unknown.INSTANCE) {
                                throw new IllegalArgumentException("value match arm must produce a known non-void value");
                            }
                            requireReadonlyCapabilityPreserved(actual, armDeclared, "value match arm result");
                            requireAssignable(actual, armDeclared, "value match arm result");
                        }
                        if (allExactInt) {
                            // Do not infer from the erased actual type or a result annotation.
                            // A direct explicitly typed arm-local binding has passed its
                            // own strict initializer check in this exact lexical scope.
                            Ast.Expr value = arm.value();
                            boolean eligible = exactIntMatchArmValue(value, arm, armEnv);
                            allExactInt = eligible && "int".equals(strictNumericSource(value, armEnv));
                        }
                        // The arm contributes its checked declared type to the
                        // join, not the pre-ascription expression type.
                        if (armDeclared != null) actual = armDeclared;
                    } finally {
                        currentTypeScope = previousTypeScope;
                        loopDepth = previousLoopDepth;
                    }

                    if (actual == Primitive.VOID || actual == Unknown.INSTANCE) {
                        throw new IllegalArgumentException(
                                "value match arms must return a statically known non-void value");
                    }
                    if (declaredResult != null) {
                        requireReadonlyCapabilityPreserved(
                                actual, declaredResult, "value match arm");
                        requireAssignable(actual, declaredResult, "value match arm");
                    } else if (result == null) {
                        result = actual;
                    } else {
                        requireReadonlyCapabilityPreserved(actual, result, "value match arm");
                        requireAssignable(actual, result, "value match arm");
                        requireAssignable(result, actual, "value match arm");
                    }

                }

                checkValueMatchCoverage(
                        valueMatch.arms(), subject, generics, self, valueMatch.first());
                if (allExactInt && result == Primitive.INT) {
                    checkedIntMatchScopes.put(valueMatch, env);
                }
                return result;
            } finally {
                // Only the selected arm executes at runtime. Type-checking all
                // branches cannot establish outer definite-initialization facts.
                env.restoreInitialization(before);
            }
        }
        if (expr instanceof Ast.SelectExpr valueSelect) {
            Ast.SelectStmt selected = valueSelect.select();
            Type result = null;
            for (int i = 0; i < selected.arms().size(); i++) {
                Ast.SelectArm arm = selected.arms().get(i);
                Env armEnv = new Env(env);
                if (arm.operation() != Ast.ChannelOperation.DEFAULT) {
                    Type source = typeOf(arm.channel(), env, generics, self);
                    Type element;
                    if (arm.operation() == Ast.ChannelOperation.AWAIT) {
                        if (!(deref(source) instanceof Named future)
                                || !future.name().equals("Future")
                                || future.arguments().size() != 1) {
                            throw new IllegalArgumentException("when await requires Future<T>, got " + source);
                        }
                        element = future.arguments().getFirst();
                    } else {
                        element = channelElementType(source, "select " + arm.operation().name().toLowerCase());
                    }
                    if (arm.operation() == Ast.ChannelOperation.WRITE) {
                        requireAssignable(typeOf(arm.value(), env, generics, self), element, "writech select value");
                        requireStrictChannelWriteWidth(arm.channel(), arm.value(), env);
                    } else if (arm.bindingName() != null) {
                        Type bound = element;
                        if (arm.bindingType() != null) {
                            bound = resolve(arm.bindingType(), generics, self);
                            requireReadonlyCapabilityPreserved(element, bound,
                                    "typed select binding '" + arm.bindingName() + "'");
                            requireAssignable(element, bound, "typed select binding '" + arm.bindingName() + "'");
                        }
                        requireMutableReferentCompatible(bound, arm.mutableReferent(),
                                "select binding '" + arm.bindingName() + "'");
                        armEnv.define(arm.bindingName(), bound, arm.bindingKind());
                        preserveStrictSelectReadWidth(arm, env, armEnv);
                    }
                }
                Ast.TypeRef annotation = valueSelect.armResultTypes().get(i).orElse(null);
                Type expected = annotation == null ? null : resolve(annotation, generics, self);
                if (expected == Primitive.VOID || expected == Unknown.INSTANCE || expected instanceof Borrow) {
                    throw new IllegalArgumentException(
                            "select arm result must be a known, non-void, non-borrowed payload type");
                }
                Ast.Expr armValue = valueSelect.armValues().get(i);
                Type actual = expected == null
                        ? typeOf(armValue, armEnv, generics, self)
                        : typeOfAgainstExpected(armValue, expected, armEnv, generics, self);
                if (actual == Primitive.VOID || (expected != null && actual == Unknown.INSTANCE)) {
                    throw new IllegalArgumentException(
                            "value select arm must produce a value; use 'do select { ... }' for effects only");
                }
                if (expected != null) {
                    // Existing braced select lowering checks its declared lambda
                    // return statements; a direct expression needs its own
                    // strict scalar provenance check.
                    if (!(armValue instanceof Ast.CallExpr call
                            && call.callee() instanceof Ast.LambdaExpr lambda
                            && annotation.equals(lambda.declaredReturnType())
                            && call.arguments().isEmpty() && lambda.parameters().isEmpty()
                            && lambda.blockBody() != null)) {
                        requireStrictNumericSourceAssignment(annotation, armValue, armEnv,
                                "select arm annotation");
                    }
                    requireReadonlyCapabilityPreserved(actual, expected, "select arm result");
                    requireAssignable(actual, expected, "select arm result");
                    actual = expected;
                }
                if (result == null) {
                    result = actual;
                } else {
                    requireReadonlyCapabilityPreserved(actual, result, "select arm");
                    requireAssignable(actual, result, "select arm");
                    requireAssignable(result, actual, "select arm");
                }
            }
            return switch (selected.mode()) {
                case BLOCKING -> result;
                case NONBLOCKING -> new Named("Future", List.of(result));
                case IMMEDIATE -> new Named("Option", List.of(result));
            };
        }
        if (expr instanceof Ast.DynamicSelectExpr selected) {
            // Dynamic select accepts a SelectSet directly or a runtime
            // list/map of SelectCase values. The exact case element type may
            // remain Unknown until collection generic constraints are richer.
            requireSelectCaseInput(
                    typeOf(selected.cases(), env, generics, self),
                    true, "select from");
            Type result = new Named("SelectResult", List.of());
            Type optional = new Named("Option", List.of(result));
            return switch (selected.mode()) {
                case BLOCKING, IMMEDIATE -> optional;
                case NONBLOCKING -> new Named("Future", List.of(optional));
            };
        }
        if (expr instanceof Ast.ListExpr list) {
            if (list.elements().isEmpty()) return new ListType(Unknown.INSTANCE);
            Type element = widenCollectionElement(typeOf(list.elements().getFirst(), env, generics, self));
            for (int i = 1; i < list.elements().size(); i++) {
                element = collectionElementJoin(element, widenCollectionElement(typeOf(list.elements().get(i), env, generics, self)));
            }
            Type result = new ListType(element);
            requireRuntimeValue(result, "list element");
            return result;
        }
        if (expr instanceof Ast.MapLiteralExpr mapLiteral) {
            Ast.TypeRef witness = mapLiteral.mapType();
            if (witness == null) {
                throw new IllegalArgumentException(
                        "nonempty Map literal requires a directly declared Map<K,V> "
                                + "or explicit Map.of<K,V>(...) type witness");
            }
            // Use the same narrow, compiler-owned typed-map proof as the
            // already admitted empty constructor. This rejects aliases,
            // nominal shadowing, unknown K/V and unsupported value graphs.
            Type result = typeOf(new Ast.TypedEmptyAggregateExpr(witness),
                    env, generics, self);
            if (!(result instanceof Named named)
                    || !named.name().equals("Map")
                    || named.arguments().size() != 2) {
                throw new IllegalArgumentException(
                        "nonempty map literal did not resolve to Map<K,V>");
            }
            Type expectedKey = named.arguments().get(0);
            Type expectedValue = named.arguments().get(1);
            for (Ast.MapLiteralEntry entry : mapLiteral.entries()) {
                Type actualKey = typeOf(entry.key(), env, generics, self);
                Type actualValue = typeOf(entry.value(), env, generics, self);
                if (actualKey == Unknown.INSTANCE
                        || actualValue == Unknown.INSTANCE) {
                    throw new IllegalArgumentException(
                            "Map literal cannot admit unresolved key/value expression types");
                }
                requireAssignable(actualKey, expectedKey, "Map literal key");
                requireAssignable(actualValue, expectedValue, "Map literal value");
            }
            return result;
        }
        if (expr instanceof Ast.ContextualEmptyMapExpr) {
            throw new IllegalArgumentException(
                    "Map.of() requires a directly declared Map<K,V> type; "
                            + "unresolved contextual map literals cannot be lowered");
        }
        if (expr instanceof Ast.TypedEmptyAggregateExpr typed) {
            // First proven slice: syntactically concrete, zero-field readonly
            // records and zero-arity tuples. Both use the canonical existing
            // type/layout and runtime representations. Do not accept aliases,
            // nominal types, generic placeholders or Maps until their
            // compile-time kind and zero-construction proofs are implemented.
            Ast.TypeRef witness = typed.aggregateType();
            if (witness.isReadonlyRecordType() && witness.recordMembers().isEmpty()) {
                return new Record(Map.of(), true, AggregateKind.RECORD);
            }
            if (witness.isTupleType() && witness.arguments().isEmpty()) {
                return new Tuple(List.of(), TupleKind.TUPLE);
            }
            if (witness.name().equals("Map") && !witness.inferArguments()
                    && witness.arguments().size() == 2) {
                if (findClass("Map") != null) {
                    throw new IllegalArgumentException(
                            "typed empty Map requires the canonical built-in Map<K,V>, not a shadowing class");
                }
                Ast.TypeRef key = witness.arguments().get(0);
                Ast.TypeRef value = witness.arguments().get(1);
                if (!isAdmittedEmptyMapScalarKey(key)
                        || !isAdmittedEmptyMapScalarValue(value)) {
                    throw new IllegalArgumentException(
                            "typed empty Map is currently limited to String/Symbol/Bytes keys "
                                    + "and primitive int/bool/string/Symbol/Bytes values; "
                                    + "unverified key/value domain " + witness);
                }
                Type map = resolve(witness, generics, self);
                if (!(map instanceof Named named) || !named.name().equals("Map")
                        || named.arguments().size() != 2) {
                    throw new IllegalArgumentException(
                            "typed empty Map must resolve to canonical Map<K,V>");
                }
                return map;
            }
            if (witness.isRecordType() && !witness.recordMembers().isEmpty()
                    || witness.isTupleType() && !witness.arguments().isEmpty()) {
                throw new IllegalArgumentException(
                        "typed empty aggregate cannot synthesize required record fields "
                                + "or tuple elements: " + witness);
            }
            throw new IllegalArgumentException(
                    "typed empty aggregate requires compile-time aggregate-kind and "
                            + "zero-initialization proof plus typed guest lowering; "
                            + "unresolved or unsupported witness " + witness);
        }
        if (expr instanceof Ast.TupleExpr tuple) {
            Type result = new Tuple(tuple.elements().stream()
                    .map(item -> typeOf(item, env, generics, self)).toList());
            requireRuntimeValue(result, "tuple element");
            return result;
        }
        if (expr instanceof Ast.ObjectExpr object) {
            if (object.fields().stream().anyMatch(Ast.ObjectField::spread)) {
                if (object.explicitStruct()) {
                    throw new IllegalArgumentException(
                            "explicit struct spread requires exact declared-field initialization proof");
                }
                // An aggregate spread is a static row expansion, not dynamic Map
                // reflection. The first executable slice admits only immutable
                // scalar fields whose copying cannot carry a borrow, actor
                // capability or mutable reference across ownership domains.
                Map<String, Type> expanded = new LinkedHashMap<>();
                for (Ast.ObjectField field : object.fields()) {
                    if (field.spread()) {
                        Type sourceType = deref(typeOf(field.value(), env, generics, self));
                        if (!(sourceType instanceof Record source)
                                || source.kind() == AggregateKind.CONTRACT) {
                            throw new IllegalArgumentException(
                                    "aggregate spread requires a closed record or struct, not "
                                            + sourceType);
                        }
                        if (source.kind() == AggregateKind.RECORD
                                && !(field.value() instanceof Ast.ObjectExpr)
                                && !(field.value() instanceof Ast.NameExpr name
                                        && env.lookup(name.name()) != null
                                        && env.lookup(name.name()).exactAggregate())) {
                            // Readonly record row compatibility permits width
                            // narrowing. Without an exact provenance proof, a
                            // runtime row can contain keys absent from its
                            // static type. Never silently copy hidden keys.
                            throw new IllegalArgumentException(
                                    "record spread requires a proven exact source shape; "
                                            + "project narrowed rows with explicit field initializers");
                        }
                        for (Map.Entry<String, Type> entry : source.members().entrySet()) {
                            Type member = entry.getValue();
                            if (!(member == Primitive.INT || member == Primitive.FLOAT
                                    || member == Primitive.BOOL || member == Primitive.STRING
                                    || member instanceof StringLiteral
                                    || member instanceof Types.BoolLiteral)) {
                                throw new IllegalArgumentException(
                                        "aggregate spread field '" + entry.getKey()
                                                + "' is not a proven copyable scalar: " + member);
                            }
                            expanded.put(entry.getKey(),
                                    object.inferredFieldTypes()
                                            ? widenCollectionElement(member) : member);
                        }
                    } else {
                        Type type = typeOf(field.value(), env, generics, self);
                        expanded.put(field.name(), object.inferredFieldTypes()
                                ? widenCollectionElement(type) : type);
                    }
                }
                if (object.structuralRecord()) {
                    return new Record(expanded, true, AggregateKind.RECORD);
                }
                if (object.inferredStruct()) return Record.struct(expanded);
                throw new IllegalArgumentException(
                        "unsupported aggregate spread target kind " + object.kind());
            }
            if (object.explicitStruct()) {
                Map<String, Type> members = new LinkedHashMap<>();
                for (Ast.StructFieldSpec field : object.declaredFields()) {
                    Type declared = resolve(field.type(), generics, self);
                    if (declared == Primitive.VOID) {
                        throw new IllegalArgumentException(
                                "explicit struct field '" + field.name() + "' cannot have type void");
                    }
                    if (members.putIfAbsent(field.name(), declared) != null) {
                        throw new IllegalArgumentException(
                                "duplicate explicit struct field '" + field.name() + "'");
                    }
                }

                Set<String> initialized = new LinkedHashSet<>();
                for (Ast.ObjectField field : object.fields()) {
                    Type expected = members.get(field.name());
                    if (expected == null) {
                        throw new IllegalArgumentException(
                                "explicit struct initializer contains undeclared field '" + field.name() + "'");
                    }
                    if (!initialized.add(field.name())) {
                        throw new IllegalArgumentException(
                                "duplicate explicit struct initializer field '" + field.name() + "'");
                    }
                    Type actualField =
                            typeOf(field.value(), env, generics, self);
                    requireReadonlyCapabilityPreserved(
                            actualField,
                            expected,
                            "explicit struct field '" + field.name() + "'");
                    requireAssignable(
                            actualField,
                            expected,
                            "explicit struct field '" + field.name() + "'");
                }

                Set<String> missing = new LinkedHashSet<>(members.keySet());
                missing.removeAll(initialized);
                if (!missing.isEmpty() && object != permittedPartialStructInitializer) {
                    throw new IllegalArgumentException(
                            "explicit struct literal is missing declared fields " + missing
                                    + "; partial initialization is only allowed as the direct initializer "
                                    + "of a mutable binding");
                }
                return Record.struct(members);
            }

            Map<String, Type> members = new LinkedHashMap<>();
            for (Ast.ObjectField field : object.fields()) {
                Type exactValueType = typeOf(field.value(), env, generics, self);
                requireRuntimeValue(exactValueType, "aggregate field '" + field.name() + "'");
                if (members.putIfAbsent(
                        field.name(),
                        object.inferredFieldTypes()
                                ? widenCollectionElement(exactValueType)
                                : exactValueType) != null) {
                    throw new IllegalArgumentException(
                            "duplicate struct field '" + field.name() + "'");
                }
            }
            if (object.structuralRecord()) return new Record(members, true, AggregateKind.RECORD);
            if (object.inferredStruct()) return Record.struct(members);
            throw new IllegalArgumentException("unknown anonymous aggregate kind " + object.kind());
        }
        if (expr instanceof Ast.LambdaExpr discard && discard.discardsRest()) {
            Type body = typeOf(new Ast.LambdaExpr(List.of(), discard.expressionBody(), discard.blockBody(),
                    discard.nonLexical(), discard.declaredReturnType()), env, generics, self);
            return new DiscardFunction(body instanceof Function fn ? fn.result() : Unknown.INSTANCE);
        }
        if (expr instanceof Ast.LambdaExpr lambda) {
            boolean nonLexical = lambda.nonLexical() || env.descendantsNonLexical();
            Env lambdaEnv = new Env(nonLexical ? null : env, nonLexical, !nonLexical);
            List<Type> parameters = new ArrayList<>();
            // Scalar lambda profile: `|n| : int -> n * k` with no contextual
            // callable type infers each untyped parameter as the declared scalar result.
            Type scalarParamDefault = null;
            if (lambda.declaredReturnType() != null) {
                Type declaredScalar = resolve(lambda.declaredReturnType(), generics, self);
                if (declaredScalar == Primitive.INT || declaredScalar == Primitive.FLOAT) {
                    scalarParamDefault = declaredScalar;
                }
            }
            for (Ast.Param param : lambda.parameters()) {
                if (param.type().isBorrow()
                        && param.type().borrowedTarget().name().equals("$infer$")) {
                    throw new IllegalArgumentException(
                            "inferred borrow parameter '" + param.name()
                                    + "' requires a proven typed callable contract; "
                                    + "use '|borrow mut T name|' when standalone");
                }
                if (param.mutable() && param.type().name().equals("$infer$")) {
                    throw new IllegalArgumentException(
                            "inferred mutable binding '" + param.name()
                                    + "' requires a typed callable contract");
                }
                Type type = resolveParam(param, generics, self);
                if (type == Unknown.INSTANCE && scalarParamDefault != null
                        && param.type().name().equals("$infer$")) {
                    type = scalarParamDefault;
                }
                if (type == Unknown.INSTANCE && param.type().name().equals("$infer$")) {
                    Type peer = literalPeerType(lambda.expressionBody() != null
                            ? lambda.expressionBody() : lambda.blockBody(), param.name());
                    if (peer != null) type = peer;
                }
                parameters.add(type);
                lambdaEnv.define(param.name(), type, param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
            }
            defineImplicitArguments(lambdaEnv, parameters);
            Ast.ClassDecl previousClassOwner = currentClassOwner;
            Ast.ClassDecl previousConstructorOwner = currentConstructorOwner;
            // A synchronous lambda does not inherit suspension authority
            // from its enclosing async/suspends function.
            boolean previousMaySuspend = currentMaySuspend;
            Map<Env.Binding, Set<String>> outerInitialization = env.initializationSnapshot();
            if (nonLexical) currentClassOwner = null;
            // A lambda checked within a constructor runs on invocation, not
            // necessarily during initialization. It must never inherit the
            // constructor's one-time fixed-field initialization privilege.
            currentConstructorOwner = null;
            Type result;
            Type declaredLambdaResult = lambda.declaredReturnType() == null
                    ? null : resolve(lambda.declaredReturnType(), generics, self);
            try {
                currentMaySuspend = false;
                if (lambda.expressionBody() != null) {
                    if (declaredLambdaResult != null) {
                        Type actual = typeOfAgainstExpected(lambda.expressionBody(),
                                declaredLambdaResult, lambdaEnv, generics, self);
                        requireReadonlyCapabilityPreserved(actual, declaredLambdaResult,
                                "lambda expression body");
                        requireAssignable(actual, declaredLambdaResult, "lambda expression body");
                        result = declaredLambdaResult;
                    } else {
                        result = typeOf(lambda.expressionBody(), lambdaEnv, generics, self);
                    }
                } else if (declaredLambdaResult != null) {
                    checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, declaredLambdaResult, self);
                    if (declaredLambdaResult != Primitive.VOID
                            && !definitelyReturns(lambda.blockBody())) {
                        throw new IllegalArgumentException(
                                "non-void block lambda must explicitly return on every path");
                    }
                    result = declaredLambdaResult;
                } else {
                    // A one-expression return block has an unambiguous result
                    // type. Infer it without inventing a return type for more
                    // complex control flow, and still check the complete block.
                    // This preserves source-level |args| -> { return expr; }
                    // as a callable whose result can be used in typed code.
                    if (lambda.blockBody().size() == 1
                            && lambda.blockBody().getFirst() instanceof Ast.ReturnStmt returned
                            && returned.value() != null) {
                        Type inferredReturn = typeOf(returned.value(), lambdaEnv, generics, self);
                        checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, inferredReturn, self);
                        result = inferredReturn;
                    } else if (lambda.blockBody().size() == 1
                            && lambda.blockBody().getFirst() instanceof Ast.ReturnStmt bareReturn
                            && bareReturn.value() == null) {
                        // Bare return is a known void result, not Unknown. In
                        // particular this must agree with |...| -> void { }
                        // and |...| : void -> { } for the same signature.
                        checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, Primitive.VOID, self);
                        result = Primitive.VOID;
                    } else {
                        checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, Unknown.INSTANCE, self);
                        result = Unknown.INSTANCE;
                    }
                }
            } finally {
                // Lambda bodies are checked now but execute later. Never let
                // assignments inside a closure establish definite-init facts
                // for the enclosing flow merely because the closure exists.
                env.restoreInitialization(outerInitialization);
                currentMaySuspend = previousMaySuspend;
                currentClassOwner = previousClassOwner;
                currentConstructorOwner = previousConstructorOwner;
            }
            return new Function(parameters, result);
        }
        return Unknown.INSTANCE;
    }

    // A deliberately closed source witness: only explicit scalar parameter
    // types, a capture-free expression, and no width-changing annotation.
    // The caller has already type-checked the initializer. Never infer a
    // source width from Primitive.INT or a binding's declared target type.
    private static Ast.TypeRef closedPureLambdaSignature(Ast.LambdaExpr lambda, Set<String> generics) {
        if (lambda.discardsRest() || lambda.nonLexical() || lambda.expressionBody() == null) return null;
        Map<String, Ast.TypeRef> params = new HashMap<>();
        List<Ast.TypeRef> ordered = new ArrayList<>();
        for (Ast.Param p : lambda.parameters()) {
            Ast.TypeRef type = p.type();
            if (p.mutable() || p.structural() || generics.contains(type.name())
                    || !Set.of("int", "bool", "string").contains(type.name())
                    || !type.equals(Ast.TypeRef.simple(type.name()))
                    || params.putIfAbsent(p.name(), type) != null) return null;
            ordered.add(type);
        }
        Ast.TypeRef result = closedPureScalarSource(lambda.expressionBody(), params, 0);
        if (result == null || generics.contains(result.name())
                || (lambda.declaredReturnType() != null && !result.equals(lambda.declaredReturnType()))) return null;
        return Ast.TypeRef.functionType(ordered, result);
    }

    private static Ast.TypeRef closedPureScalarSource(Ast.Expr expr, Map<String, Ast.TypeRef> params, int depth) {
        if (depth > 64) return null;
        if (expr instanceof Ast.NameExpr name) return params.get(name.name());
        if (expr instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof Long) return Ast.TypeRef.simple("int");
            if (literal.value() instanceof Boolean) return Ast.TypeRef.simple("bool");
            if (literal.value() instanceof String) return Ast.TypeRef.simple("string");
            return null;
        }
        if (expr instanceof Ast.BinaryExpr binary && Set.of("+", "-", "*").contains(binary.operator())) {
            Ast.TypeRef left = closedPureScalarSource(binary.left(), params, depth + 1);
            Ast.TypeRef right = closedPureScalarSource(binary.right(), params, depth + 1);
            Ast.TypeRef integer = Ast.TypeRef.simple("int");
            return integer.equals(left) && integer.equals(right) ? integer : null;
        }
        return null;
    }

    private boolean isChannelType(Type type) {
        Type resolved = deref(type);
        return resolved == Unknown.INSTANCE
                || resolved instanceof Named named && named.name().equals("Channel")
                        && named.arguments().size() == 1;
    }

    // Preserve only explicit source-level numeric payload spellings. The
    // resolved Named<Primitive.INT> representation is not width evidence.
    // Use lexical witnesses, concrete module return types, and the checked
    // builtin constructor. Polymorphic calls and casts carry no witness here.
    private Ast.TypeRef strictChannelPayloadRef(Ast.Expr channel, Env env) {
        if (!strictAttoEquality) return null;
        if (channel instanceof Ast.NameExpr name) {
            return strictNumericChannelArgument(env.lookupStrictSourceType(name.name()));
        }
        if (channel instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr) {
            Ast.TypeRef direct = strictNumericChannelArgument(strictDirectCallReturnRef(call, env));
            if (direct != null) return direct;
            return strictGenericChannelCallPayloadRef(call, env);
        }
        if (channel instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr factory
                && factory.name().equals("Channel") && env.lookup("Channel") == null
                && member.member().equals("new") && call.typeArgumentsPresent()
                && call.typeArguments().size() == 1 && call.arguments().size() == 1) {
            Ast.TypeRef payload = call.typeArguments().getFirst();
            return strictNumericName(payload) == null ? null : payload;
        }
        return null;
    }

    private boolean lexicalMethodOwnsCallName(Ast.CallExpr call, Env env, String name) {
        return currentInstanceMethodOwner != null && currentClassOwner == currentInstanceMethodOwner
                && call.origin() == Ast.CallOrigin.DIRECT && env.lookup(name) == null
                && env.lookup("self") != null
                && !CallableSelector.reservedImplicitReceiverCallName(name)
                && !findMethodsByName(currentInstanceMethodOwner, name, new LinkedHashSet<>()).isEmpty();
    }

    // Recover the source-width witness for the narrow, invariant identity
    // transport shape fnc f<T>(Channel<T>): Channel<T>. The ordinary type
    // representation intentionally erases i8/i16/i32/int to Primitive.INT;
    // without this source-level substitution a generic call can retag an i8
    // channel as Channel<int> and admit an out-of-range write. Do not infer
    // through arbitrary generic functions: effects, multiple parameters and
    // transformed return types require their own explicit refinement rules.
    private Ast.TypeRef strictGenericChannelCallPayloadRef(Ast.CallExpr call, Env env) {
        if (!(call.callee() instanceof Ast.NameExpr fn) || env.lookup(fn.name()) != null
                || lexicalMethodOwnsCallName(call, env, fn.name())) return null;
        Ast.FunctionDecl target = findFunction(fn.name(), call.arguments().size());
        if (target == null || target.genericParameters().isEmpty()
                || target.parameters().size() != call.arguments().size()) return null;

        Ast.TypeRef returned = target.returnType();
        if (returned == null || returned.isBorrow() || returned.inferArguments()
                || !returned.name().equals("Channel") || returned.arguments().size() != 1) return null;
        Ast.TypeRef returnedPayload = returned.arguments().getFirst();
        String generic = returnedPayload.name();
        if (!returnedPayload.arguments().isEmpty() || !target.genericParameters().contains(generic)) return null;

        Ast.TypeRef witness = null;
        for (int i = 0; i < target.parameters().size(); i++) {
            Ast.TypeRef parameter = target.parameters().get(i).type();
            if (parameter == null || parameter.isBorrow() || parameter.inferArguments()
                    || !parameter.name().equals("Channel") || parameter.arguments().size() != 1) continue;
            Ast.TypeRef pattern = parameter.arguments().getFirst();
            if (!pattern.name().equals(generic) || !pattern.arguments().isEmpty()) continue;
            Ast.TypeRef actual = strictChannelPayloadRef(call.arguments().get(i), env);
            if (actual == null) return null;
            if (witness != null && !strictNumericName(witness).equals(strictNumericName(actual))) return null;
            witness = actual;
        }
        return witness;
    }

    private Ast.TypeRef strictNumericChannelArgument(Ast.TypeRef ref) {
        Ast.TypeRef payload = channelSourcePayloadArgument(ref);
        return strictNumericName(payload) == null ? null : payload;
    }

    private static Ast.TypeRef channelSourcePayloadArgument(Ast.TypeRef ref) {
        if (ref == null || ref.isBorrow() || ref.inferArguments()
                || !ref.name().equals("Channel") || ref.arguments().size() != 1) return null;
        return ref.arguments().getFirst();
    }

    private void checkStrictGenericChannelArguments(
            Ast.FunctionDecl target, Ast.CallExpr call, Env env, String label) {
        List<String> slots = target.genericParameters();
        if (slots.isEmpty() || target.parameters().size() != call.arguments().size()
                || !CheckedDispatchPlansV1.fixedSourceArity(call)
                || target.parameters().stream().noneMatch(p -> channelSourcePayloadArgument(p.type()) != null)) {
            return;
        }
        Map<String, Ast.TypeRef> explicit = GenericCallArguments.bind(slots, call.typeArguments(), label).explicitTypes();
        Map<String, String> inferredWidths = new HashMap<>();
        for (int i = 0; i < target.parameters().size(); i++) {
            Ast.TypeRef payload = channelSourcePayloadArgument(target.parameters().get(i).type());
            if (payload == null || !payload.arguments().isEmpty() || payload.inferArguments()
                    || !slots.contains(payload.name())) continue;

            String actual = strictNumericName(strictChannelPayloadRef(call.arguments().get(i), env));
            if (actual == null) continue;

            String slot = payload.name();
            // The erased generic binding can merge several numeric spellings.
            // Compare exact source witnesses at each direct Channel<T> input.
            String expected = explicit.containsKey(slot)
                    ? strictNumericName(explicit.get(slot)) : inferredWidths.putIfAbsent(slot, actual);
            requireSameChannelPayloadWidth(expected, actual, "argument " + (i + 1) + " to " + target.name());
        }
    }

    // Do not silently retag a known numeric Channel<T> through erased generic
    // assignability. Other producer expressions/aliases remain outside this
    // narrow proof and must be addressed by a separate generic contract audit.
    private void requireKnownChannelAssignmentWidth(
            Ast.TypeRef expectedType, Ast.Expr value, Env env, String where) {
        Ast.TypeRef expected = strictNumericChannelArgument(expectedType);
        if (expected == null) return;
        Ast.TypeRef actual = strictChannelPayloadRef(value, env);
        requireSameChannelPayloadWidth(strictNumericName(expected), strictNumericName(actual), where);
    }

    private static void requireSameChannelPayloadWidth(String expected, String actual, String where) {
        if (expected != null && actual != null && !actual.equals(expected)) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES: numeric Channel payload "
                    + actual + " cannot flow to " + expected + " in " + where);
        }
    }

    private void requireStrictChannelWriteWidth(Ast.Expr channel, Ast.Expr value, Env env) {
        Ast.TypeRef payload = strictChannelPayloadRef(channel, env);
        if (payload != null) {
            requireStrictNumericSourceAssignment(payload, value, env, "channel payload");
        }
    }

    private void preserveStrictSelectReadWidth(Ast.SelectArm arm, Env env, Env armEnv) {
        if (arm.operation() != Ast.ChannelOperation.READ) return;
        Ast.TypeRef payload = strictChannelPayloadRef(arm.channel(), env);
        if (payload == null) return;
        String width = strictNumericName(payload);
        if (arm.bindingType() != null
                && !width.equals(strictNumericName(arm.bindingType()))) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES: numeric channel payload "
                    + width + " cannot bind to " + arm.bindingType()
                    + " without an explicit conversion");
        }
        armEnv.defineStrictSourceType(arm.bindingName(), Ast.TypeRef.simple(width));
    }

    private Type channelElementType(Type channel, String where) {
        channel = deref(channel);
        if (channel == Unknown.INSTANCE) return Unknown.INSTANCE;
        if (channel instanceof Named named
                && named.name().equals("Channel")
                && named.arguments().size() == 1) {
            Type element = named.arguments().getFirst();
            validateChannelPayloadType(element, where);
            return element;
        }
        throw new IllegalArgumentException(
                where + " requires Channel<T>; got " + channel);
    }

    private static void requireLocalQueueScalar(Ast.TypeRef ref, Type resolved) {
        boolean admitted = !ref.isBorrow() && !ref.inferArguments() && ref.arguments().isEmpty()
                && switch (ref.name()) {
                    case "int" -> resolved == Primitive.INT;
                    case "bool" -> resolved == Primitive.BOOL;
                    case "string", "String" -> resolved == Primitive.STRING;
                    default -> false;
                };
        if (!admitted) throw new IllegalArgumentException(
                "BOUNDED_QUEUE_SCALAR_TRIAL: only explicit int, bool or string payloads");
    }

    private void validateChannelPayloadType(Type element, String where) {
        if (element == Primitive.VOID) {
            throw new IllegalArgumentException(
                    "Channel<void> cannot carry a value; use an explicit signal/unit type");
        }
        // Ordinary Channel<T> is an execution-domain-local capability, not a
        // mailbox. Owned function values and objects containing callables may
        // move through local channels. Actor message types are checked by
        // validateActorCallableBoundaryType/isSharedSafe instead and remain
        // strictly non-callable. Borrows cannot inhabit buffered channels
        // until channel-bound lifetimes are expressible and checked.
        if (containsChannelBorrow(element, new LinkedHashSet<>(), Map.of())) {
            throw new IllegalArgumentException(
                    where + " cannot transport borrowed payloads, including nested fields: "
                            + "channel storage may outlive their owners");
        }
        // #2440: a function, bound method, closure or object holding one must
        // never carry its lexical environment into channel storage or select
        // registrations. (#2440's broader Send-only payload rule is not
        // adopted here: it rejects programs main's channel tests accept.)
        if (containsChannelCallable(element, new LinkedHashSet<>(), Map.of())) {
            throw new IllegalArgumentException(
                    where + " cannot transport functions, bound methods, closures, or nested callable fields; "
                            + "send Sendable data instead");
        }
        if (element == Unknown.INSTANCE) {
            throw new IllegalArgumentException(where + " requires a statically resolved channel payload type");
        }
    }

    private boolean containsChannelCallable(
            Type type,
            Set<Ast.ClassDecl> seen,
            Map<String, Type> genericBindings) {
        type = deref(type);
        if (type instanceof Function) return true;
        if (type instanceof SelfType receiverSelf) {
            return containsChannelCallable(receiverSelf.bound(), seen, genericBindings);
        }
        if (type instanceof Borrow borrow) {
            return containsChannelCallable(borrow.target(), seen, genericBindings);
        }
        if (type instanceof ListType list) {
            return containsChannelCallable(list.element(), seen, genericBindings);
        }
        if (type instanceof Tuple tuple) {
            return tuple.elements().stream()
                    .anyMatch(element -> containsChannelCallable(element, seen, genericBindings));
        }
        if (type instanceof Union union) {
            return union.options().stream()
                    .anyMatch(option -> containsChannelCallable(option, seen, genericBindings));
        }
        if (type instanceof Record record) {
            return record.members().values().stream()
                    .anyMatch(member -> containsChannelCallable(member, seen, genericBindings));
        }
        if (type instanceof Generic generic) {
            Type bound = genericBindings.get(generic.name());
            return bound != null
                    && bound != type
                    && containsChannelCallable(bound, seen, genericBindings);
        }
        if (!(type instanceof Named named)) return false;

        for (Type argument : named.arguments()) {
            if (containsChannelCallable(argument, seen, genericBindings)) return true;
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null || !seen.add(klass)) return false;
        try {
            if (named.arguments().size() != klass.genericParameters().size()) return false;
            Map<String, Type> classBindings = new HashMap<>(genericBindings);
            for (int i = 0; i < klass.genericParameters().size(); i++) {
                classBindings.put(
                        klass.genericParameters().get(i),
                        resolveSharedGeneric(named.arguments().get(i), genericBindings));
            }

            for (Ast.FieldDecl field : klass.fields()) {
                Type fieldType = resolveSharedGeneric(classFieldType(klass, field), classBindings);
                if (containsChannelCallable(fieldType, seen, classBindings)) return true;
            }

            Set<String> classGenerics = Set.copyOf(klass.genericParameters());
            Type nominal = nominalClassType(klass);
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Type parentType = resolveSharedGeneric(
                        resolve(parentRef, classGenerics, nominal),
                        classBindings);
                if (containsChannelCallable(parentType, seen, classBindings)) return true;
            }
            return false;
        } finally {
            seen.remove(klass);
        }
    }

    /** Traverses nested channel payloads, including class fields and generic substitutions.
     * A local channel cannot retain any borrowed value while its buffer/registration
     * may outlive the borrow's lexical scope.
     */
    private boolean containsChannelBorrow(
            Type type,
            Set<Ast.ClassDecl> seen,
            Map<String, Type> genericBindings) {
        // Check the borrow wrapper BEFORE deref can erase lifetime metadata.
        if (type instanceof Borrow) return true;
        type = deref(type);
        if (type instanceof SelfType receiverSelf) {
            return containsChannelBorrow(receiverSelf.bound(), seen, genericBindings);
        }
        if (type instanceof ListType list) {
            return containsChannelBorrow(list.element(), seen, genericBindings);
        }
        if (type instanceof Tuple tuple) {
            return tuple.elements().stream()
                    .anyMatch(element -> containsChannelBorrow(element, seen, genericBindings));
        }
        if (type instanceof Union union) {
            return union.options().stream()
                    .anyMatch(option -> containsChannelBorrow(option, seen, genericBindings));
        }
        if (type instanceof Record record) {
            return record.members().values().stream()
                    .anyMatch(member -> containsChannelBorrow(member, seen, genericBindings));
        }
        if (type instanceof Generic generic) {
            Type bound = genericBindings.get(generic.name());
            return bound != null
                    && bound != type
                    && containsChannelBorrow(bound, seen, genericBindings);
        }
        if (!(type instanceof Named named)) return false;

        for (Type argument : named.arguments()) {
            if (containsChannelBorrow(argument, seen, genericBindings)) return true;
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null || !seen.add(klass)) return false;
        try {
            if (named.arguments().size() != klass.genericParameters().size()) return false;
            Map<String, Type> classBindings = new HashMap<>(genericBindings);
            for (int i = 0; i < klass.genericParameters().size(); i++) {
                classBindings.put(
                        klass.genericParameters().get(i),
                        resolveSharedGeneric(named.arguments().get(i), genericBindings));
            }

            for (Ast.FieldDecl field : klass.fields()) {
                Type fieldType = resolveSharedGeneric(classFieldType(klass, field), classBindings);
                if (containsChannelBorrow(fieldType, seen, classBindings)) return true;
            }

            Set<String> classGenerics = Set.copyOf(klass.genericParameters());
            Type nominal = nominalClassType(klass);
            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object") || parentRef.name().equals("List")) continue;
                Type parentType = resolveSharedGeneric(
                        resolve(parentRef, classGenerics, nominal),
                        classBindings);
                if (containsChannelBorrow(parentType, seen, classBindings)) return true;
            }
            return false;
        } finally {
            seen.remove(klass);
        }
    }

    // Retain the existing check-only lane and its identity-indexed parking sites.
    // Resolve only canonical built-in names; never grant a shadowed receiver
    // an ambient process I/O capability or bypass ordinary method checking.
    private boolean canonicalStdoutCall(Ast.CallExpr call, Env env) {
        if (!(call.callee() instanceof Ast.MemberExpr write)
                || !Set.of("write", "write_line").contains(write.member())
                || !(write.receiver() instanceof Ast.MemberExpr endpoint)
                || !(endpoint.receiver() instanceof Ast.NameExpr root)
                || env.lookup(root.name()) != null) return false;
        return canonicalStdoutRoot(root.name(), env)
                && (canonicalStdoutEndpoint(root.name(), endpoint.member())
                    || root.name().equals("stdio") && endpoint.member().equals("err")
                    || root.name().equals("process") && endpoint.member().equals("stderr")
                    || root.name().equals("stdio") && endpoint.member().equals("meta")
                    || root.name().equals("process") && endpoint.member().equals("stdmeta"));
    }

    private boolean canonicalStdoutRoot(String name, Env env) {
        return env.lookup(name) == null && !canonicalStdoutWildcardImport
                && !importedNames.contains(name) && !modules.containsKey(name)
                && !classes.containsKey(name) && !ambiguousClasses.contains(name)
                && !functions.containsKey(name) && !ambiguousFunctions.contains(name)
                && !interfaces.containsKey(name) && !ambiguousInterfaces.contains(name)
                && !typeAliases.containsKey(name) && !ambiguousTypeAliases.contains(name);
    }

    private static boolean canonicalStdoutEndpoint(String name, String member) {
        return name.equals("stdio") && member.equals("out")
                || name.equals("process") && member.equals("stdout");
    }

    private static boolean isBuiltinStdoutCall(Ast.CallExpr call, String memberName, Env env) {
        if (!(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals(memberName)) return false;
        if (!(member.receiver() instanceof Ast.MemberExpr stdout) || !stdout.member().equals("stdout")) return false;
        return stdout.receiver() instanceof Ast.NameExpr stdio
                && stdio.name().equals("stdio")
                && env.lookup("stdio") == null;
    }

    private void requireSpreadable(Type type, String operation) {
        type = deref(type);
        if (type instanceof ListType || type instanceof Tuple) return;
        throw new IllegalArgumentException(operation + " requires an array/list/tuple value");
    }

    private static boolean isBooleanIntrinsicName(String name) {
        return name.equals("And") || name.equals("Or") || name.equals("Xor");
    }

    private String booleanIntrinsicName(Ast.CallExpr call, Env env) {
        if (call.callee() instanceof Ast.NameExpr name
                && isBooleanIntrinsicName(name.name())
                && env.lookup(name.name()) == null
                && !hasFunctionFamily(name.name())) {
            return name.name();
        }
        if (call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals("BooleanOps")
                && isBooleanIntrinsicName(member.member())
                && env.lookup("BooleanOps") == null
                && !modules.containsKey("BooleanOps")) {
            return member.member();
        }
        return null;
    }

    /**
     * Guest named arithmetic is a sealed intrinsic namespace, not Java interop.
     * A lexical binding, user class/module or explicit import named Integer
     * takes precedence, so the compiler cannot capture a user-provided value.
     */
    private String integerIntrinsicName(Ast.CallExpr call, Env env) {
        if (!(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !owner.name().equals("Integer")
                || env.lookup("Integer") != null
                || importedNames.contains("Integer")
                || modules.containsKey("Integer")
                || findClass("Integer") != null) return null;
        return switch (member.member()) {
            case "rem", "mod", "pow", "bitXor", "toFloatExact", "abs", "neg" -> member.member();
            default -> null;
        };
    }

    /** Sealed Math unary namespace; lexical/imported/user Math always wins. */
    private String mathIntrinsicName(Ast.CallExpr call, Env env) {
        if (!(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !owner.name().equals("Math")
                || env.lookup("Math") != null
                || importedNames.contains("Math")
                || modules.containsKey("Math")
                || findClass("Math") != null) return null;
        return switch (member.member()) {
            case "abs", "neg" -> member.member();
            default -> null;
        };
    }

    private Type typeMathIntrinsicCall(
            String name,
            Ast.CallExpr call,
            Env env,
            Set<String> generics,
            Type self) {
        if (call.typeArgumentsPresent()) {
            throw new IllegalArgumentException(
                    "Math." + name + " does not accept type arguments");
        }
        if (call.arguments().size() != 1
                || call.arguments().getFirst() instanceof Ast.SpreadExpr) {
            throw new IllegalArgumentException(
                    "Math." + name + " expects exactly one numeric argument");
        }
        Type operand = deref(typeOf(call.arguments().getFirst(), env, generics, self));
        if (operand == Primitive.INT || operand == Primitive.FLOAT) {
            return operand;
        }
        throw new IllegalArgumentException(
                "Math." + name + " requires int or float; exact BigInt/Decimal "
                        + "overloads are unavailable until their source types are enabled");
    }

    private Type typeIntegerIntrinsicCall(
            String owner,
            String name,
            Ast.CallExpr call,
            Env env,
            Set<String> generics,
            Type self) {
        if (call.typeArgumentsPresent()) {
            throw new IllegalArgumentException(
                    owner + "." + name + " does not accept type arguments");
        }
        if (name.equals("toFloatExact") || name.equals("abs") || name.equals("neg")) {
            if (call.arguments().size() != 1
                    || call.arguments().getFirst() instanceof Ast.SpreadExpr) {
                throw new IllegalArgumentException(
                        owner + "." + name + " expects exactly one int argument");
            }
            requireInteger(
                    deref(typeOf(call.arguments().getFirst(), env, generics, self)),
                    owner + "." + name + " argument");
            return name.equals("toFloatExact") ? Primitive.FLOAT : Primitive.INT;
        }
        if (call.arguments().size() != 2) {
            throw new IllegalArgumentException(
                    owner + "." + name + " expects exactly two int arguments");
        }
        for (int i = 0; i < 2; i++) {
            Ast.Expr argument = call.arguments().get(i);
            if (argument instanceof Ast.SpreadExpr) {
                throw new IllegalArgumentException(
                        owner + "." + name + " does not admit spreads");
            }
            requireInteger(
                    deref(typeOf(argument, env, generics, self)),
                    owner + "." + name + " argument " + (i + 1));
        }
        return Primitive.INT;
    }

    private Type typeBooleanIntrinsicCall(
            String name,
            Ast.CallExpr call,
            Env env,
            Set<String> generics,
            Type self) {
        if (call.typeArgumentsPresent()) {
            throw new IllegalArgumentException(name + " does not accept call-site type arguments");
        }
        List<Ast.Expr> arguments = call.arguments();
        if (arguments.size() == 1) {
            Type aggregate = deref(typeOf(arguments.getFirst(), env, generics, self));
            if (!(aggregate instanceof ListType list)) {
                throw new IllegalArgumentException(
                        name + " arity 1 selects the List<bool> overload; got " + aggregate);
            }
            Type element = deref(list.element());
            if (element != Unknown.INSTANCE) {
                requireAssignable(element, Primitive.BOOL, name + " list element");
            }
            return Primitive.BOOL;
        }
        if (arguments.size() < 2) {
            throw new IllegalArgumentException(
                    name + " expects either one List<bool> argument or at least two bool arguments");
        }
        for (int i = 0; i < arguments.size(); i++) {
            requireAssignable(
                    typeOf(arguments.get(i), env, generics, self),
                    Primitive.BOOL,
                    name + " scalar argument " + (i + 1));
        }
        return Primitive.BOOL;
    }

    private Type checkTaskExpression(
            Ast.TaskExpr task,
            Type result,
            Env env,
            Set<String> generics,
            Type self) {
        if (task.domain() == Ast.ExecutionDomain.GPU) {
            throw new IllegalArgumentException(
                    "gpu task is parsed and typed as an execution-domain boundary, "
                            + "but physical GPU dispatch is not enabled on this backend; "
                            + "no implicit CPU fallback");
        }
        if (currentActorKind == Ast.ActorKind.UNTRUSTED) {
            // Untrusted logical Tasks require the actor's timed/fuel quota
            // cohort; a tracked TaskHandle cannot bypass that admission.
            throw new IllegalArgumentException(
                    "untrusted actor task blocks require quota-aware tracked task admission");
        }
        if (task.typedCountedSelectI64()) {
            // Every source must be a checked lexical scalar capability.
            // Global/imported lookups and wider payloads remain fail-closed.
            var witnesses = task.zeroCountWitnesses();
            Ast.SelectStmt countedRound = null;
            if (!witnesses.isEmpty()) {
                if (task.body().size() != 1
                        || !(task.body().getFirst() instanceof Ast.ReturnStmt returned)
                        || !(returned.value() instanceof Ast.NewExpr empty)
                        || !empty.type().equals(new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false))
                        || !empty.arguments().isEmpty()
                        || findClass("Array") != null || importedValues.contains("Array"))
                    throw new IllegalArgumentException("invalid zero-count select lowering");
            } else if (task.dynamicCountName() != null) {
                int offset = 0;
                if (task.dynamicCountName().equals(dev.oreslang.ast.CountedSelectCount.SNAPSHOT)) {
                    if (task.body().size() != 5
                            || !(task.body().getFirst() instanceof Ast.BindingStmt snapshot)
                            || snapshot.kind() != Ast.BindingKind.VAL || snapshot.mutableReferent()
                            || !snapshot.name().equals(task.dynamicCountName())
                            || !Ast.TypeRef.simple("int").equals(snapshot.declaredType()))
                        throw new IllegalArgumentException("invalid counted select count snapshot");
                    for (String name : dev.oreslang.ast.CountedSelectCount.names(snapshot.initializer())) {
                        Env.Binding binding = env.lookup(name);
                        if (binding == null || binding.type() != Primitive.INT)
                            throw new IllegalArgumentException("counted select requires lexical int count operands");
                    }
                    offset = 1;
                } else {
                    Env.Binding countBinding = env.lookup(task.dynamicCountName());
                    if (countBinding == null || countBinding.type() != Primitive.INT)
                        throw new IllegalArgumentException("counted select requires lexical int count");
                }
                if (task.body().size() != 4 + offset
                        || !(task.body().get(2 + offset) instanceof Ast.LoopStmt loop)
                        || loop.body().size() != 2
                        || !(loop.body().get(1) instanceof Ast.SelectStmt selected)
                        || selected.arms().isEmpty() || selected.arms().size() > 8
                        || findClass("Array") != null || importedValues.contains("Array"))
                    throw new IllegalArgumentException("invalid dynamic counted select lowering");
                countedRound = selected;
            } else {
                if (task.body().size() < 3
                        || !(task.body().get(1) instanceof Ast.SelectStmt selected)
                        || selected.arms().isEmpty() || selected.arms().size() > 8)
                    throw new IllegalArgumentException("invalid restricted counted select lowering");
                countedRound = selected;
            }
            if (!witnesses.isEmpty()) {
                for (var witness : witnesses) {
                    String kind = witness.operation() == Ast.ChannelOperation.READ ? "Channel" : "Future";
                    Env.Binding binding = env.lookup(witness.name());
                    if (binding == null || !new Named(kind, List.of(Primitive.INT)).equals(binding.type()))
                        throw new IllegalArgumentException("restricted counted select requires lexical " + kind + "<int>");
                }
            } else {
                for (var arm : countedRound.arms()) {
                    if (!(arm.channel() instanceof Ast.NameExpr source)
                            || (arm.operation() != Ast.ChannelOperation.READ
                                && arm.operation() != Ast.ChannelOperation.AWAIT))
                        throw new IllegalArgumentException("invalid checked counted select arm");
                    String kind = arm.operation() == Ast.ChannelOperation.READ ? "Channel" : "Future";
                    Env.Binding binding = env.lookup(source.name());
                    if (binding == null || !new Named(kind, List.of(Primitive.INT)).equals(binding.type()))
                        throw new IllegalArgumentException("restricted counted select requires lexical " + kind + "<int>");
                }
            }
        }
        validateAsyncBoundaryType(result, true, "CPU task result");

        Map<Env.Binding, Set<String>> before = env.initializationSnapshot();
        boolean previousGenerator = currentGenerator;
        boolean previousAsync = currentAsyncCallable;
        boolean previousMaySuspend = currentMaySuspend;
        Ast.ActorKind previousActorKind = currentActorKind;
        try {
            Env taskEnv = new Env(env, env.descendantsNonLexical(), true);
            // A task spawned by an actor runs on its actor carrier, but it is
            // NOT another mailbox turn with implicit actor-state authority.
            // Only independently checked Send/COPY/MOVE captures may enter.
            currentActorKind = Ast.ActorKind.NONE;
            currentGenerator = false;
            currentAsyncCallable = true;
            currentMaySuspend = true;
            checkBlock(task.body(), taskEnv, generics, result, self);
            if (result != Primitive.VOID && !definitelyReturns(task.body())) {
                throw new IllegalArgumentException(
                        "non-void CPU task must explicitly return on every path");
            }
        } finally {
            env.restoreInitialization(before);
            currentActorKind = previousActorKind;
            currentGenerator = previousGenerator;
            currentAsyncCallable = previousAsync;
            currentMaySuspend = previousMaySuspend;
        }
        return new Named("Future", List.of(result));
    }

    private boolean taskHasValueReturn(List<Ast.Stmt> body) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.ReturnStmt ret && ret.value() != null) return true;
            if (stmt instanceof Ast.BlockStmt block && taskHasValueReturn(block.body())) return true;
            if (stmt instanceof Ast.TaskScopeStmt scope && taskHasValueReturn(scope.body())) return true;
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope
                    && taskHasValueReturn(scope.body())) return true;
            if (stmt instanceof Ast.LoopStmt loop && taskHasValueReturn(loop.body())) return true;
            if (stmt instanceof Ast.IfStmt conditional) {
                for (Ast.IfBranch branch : conditional.branches()) {
                    if (taskHasValueReturn(branch.body())) return true;
                }
                if (taskHasValueReturn(conditional.elseBody())) return true;
            } else if (stmt instanceof Ast.MatchStmt matched) {
                for (Ast.MatchArm arm : matched.arms()) {
                    if (taskHasValueReturn(arm.body())) return true;
                }
            } else if (stmt instanceof Ast.SwitchStmt switched) {
                for (Ast.SwitchCase arm : switched.cases()) {
                    if (taskHasValueReturn(arm.body())) return true;
                }
                if (taskHasValueReturn(switched.defaultBody())) return true;
            } else if (stmt instanceof Ast.TryStmt attempted) {
                if (taskHasValueReturn(attempted.body())
                        || taskHasValueReturn(attempted.catchBody())
                        || taskHasValueReturn(attempted.finallyBody())) return true;
            }
        }
        return false;
    }

    /** Transitional statically typed Map constructor gate. No inferred/alias
     * key or value kind is accepted before the compiler-owned descriptor and
     * zero-copy/ownership representation have been proven end-to-end. */
    private static boolean isAdmittedEmptyMapScalarKey(Ast.TypeRef type) {
        return !type.inferArguments() && type.arguments().isEmpty()
                && (type.name().equals("string") || type.name().equals("String")
                        || type.name().equals("Symbol") || type.name().equals("Bytes"));
    }

    private static boolean isAdmittedEmptyMapScalarValue(Ast.TypeRef type) {
        return !type.inferArguments() && type.arguments().isEmpty()
                && (type.name().equals("int") || type.name().equals("bool")
                        || type.name().equals("Bool") || type.name().equals("string")
                        || type.name().equals("String") || type.name().equals("Symbol")
                        || type.name().equals("Bytes"));
    }

    private Type typeOfAgainstExpected(Ast.Expr expr, Type expected, Env env, Set<String> generics, Type self) {
        if (expr instanceof Ast.TaskExpr task
                && expected instanceof Named future
                && future.name().equals("Future")
                && future.arguments().size() == 1) {
            Type result = future.arguments().getFirst();
            if (task.payloadType() != null) {
                Type actual = typeOf(task, env, generics, self);
                requireAssignable(actual, future, "declared task payload");
                return actual;
            }
            if (task.typedDefaultSelectI64() && result != Primitive.INT)
                throw new IllegalArgumentException("select<int> has result Future<int>; contextual result cannot change it");
            if (task.typedCountedSelectI64() && !new ListType(Primitive.INT).equals(result))
                throw new IllegalArgumentException("counted select<int> has result Future<Array<int>>; contextual result cannot change it");
            checkTaskExpression(task, result, env, generics, self);
            return future;
        }
        if (expr instanceof Ast.LambdaExpr lambda && expected instanceof Function fn) {
            validateLambdaAgainstExpected(lambda, fn, env, generics, self);
            return fn;
        }
        if (expr instanceof Ast.MemberExpr member && expected instanceof Function fn) {
            Type contextual = contextualCallableMemberType(member, fn, env, generics, self);
            if (contextual != null) return contextual;
        }
        if (expr instanceof Ast.ListExpr list && !list.explicitArrayConstructor()) {
            // A fresh literal can be constructed directly at its expected
            // string-tuple element type. Do not widen existing mutable lists
            // or grant variance to arbitrary tuple/collection payloads.
            if (expected instanceof ListType sequence
                    && sequence.element() instanceof Tuple header
                    && header.kind() == TupleKind.TUPLE
                    && !header.elements().isEmpty()
                    && header.elements().stream().allMatch(t -> t == Primitive.STRING)) {
                for (Ast.Expr item : list.elements()) {
                    Type actual = typeOf(item, env, generics, self);
                    if (!(actual instanceof Tuple tuple)
                            || tuple.kind() != TupleKind.TUPLE
                            || tuple.elements().size() != header.elements().size()
                            || !tuple.elements().stream().allMatch(t ->
                                    t == Primitive.STRING || t instanceof StringLiteral)) {
                        throw new IllegalArgumentException(
                                "string tuple list literal element must match " + header
                                        + "; got " + actual);
                    }
                }
                return expected;
            }
            if (expected instanceof Tuple tupleExpected) {
                return new Tuple(list.elements().stream().map(item -> typeOf(item, env, generics, self)).toList(),
                        tupleExpected.kind());
            }
            if (expected instanceof Union union
                    && union.options().stream().allMatch(option -> option instanceof Tuple)) {
                List<TupleKind> kinds = union.options().stream()
                        .map(option -> ((Tuple) option).kind())
                        .distinct()
                        .toList();
                if (kinds.size() == 1) {
                    return new Tuple(
                            list.elements().stream().map(item -> typeOf(item, env, generics, self)).toList(),
                            kinds.getFirst());
                }
            }
        }
        return typeOf(expr, env, generics, self);
    }

    /**
     * Resolve only static class functions as first-class callable values
     * against an expected function type. Instance methods require a receiver
     * and are never implicitly reified as callbacks, even with expected arity.
     * Callers wanting capture semantics must write an explicit lambda.
     */
    private Type contextualCallableMemberType(
            Ast.MemberExpr member,
            Function expected,
            Env env,
            Set<String> generics,
            Type self) {
        Type receiver = typeOf(member.receiver(), env, generics, self);
        Type receiverValueType = deref(unwrapMutexGuard(receiver));
        Type normalized = receiverDispatchType(receiverValueType);
        int arity = expected.parameters().size();

        if (normalized instanceof ClassNamespace classNamespace) {
            Ast.ClassDecl klass = findClass(classNamespace.className());
            if (klass == null) return null;
            Ast.MethodDecl fn = findStaticFunction(
                    klass, member.member(), arity, new LinkedHashSet<>());
            if (fn == null) {
                if (!findStaticFunctionsByName(klass, member.member(), new LinkedHashSet<>()).isEmpty()) {
                    throw new IllegalArgumentException(
                            "no overload of static function '" + klass.name() + "." + member.member()
                                    + "' matches callback arity " + arity);
                }
                return null;
            }
            if (!fn.genericParameters().isEmpty()) {
                throw new IllegalArgumentException(
                        "generic static function '" + klass.name() + "." + fn.name()
                                + "' must be specialized by a direct call; polymorphic function values are not supported yet");
            }
            requireClassMemberVisible(fn.visibility(), findDeclaringClass(klass, fn, new LinkedHashSet<>()), "static function", fn.name());
            return functionType(fn.parameters(), fn.returnType(), fn.async(), false, Set.of(), null);
        }

        // An instance method always requires its receiver. Even an expected
        // Function type must not implicitly capture self or turn a method into
        // a bound callback. An explicit lambda is the opt-in capture mechanism.

        return null;
    }

    private boolean containsReadonlyRecordCapability(Type type) {
        Type concrete = deref(type);
        if (concrete instanceof Record record) return record.readOnly();
        if (concrete instanceof Union union) {
            return union.options().stream().anyMatch(this::containsReadonlyRecordCapability);
        }
        return false;
    }

    private Type overlayReadonlyCapabilities(Type actual, Type expected) {
        if (actual instanceof Borrow actualBorrow && expected instanceof Borrow expectedBorrow) {
            return new Borrow(
                    overlayReadonlyCapabilities(actualBorrow.target(), expectedBorrow.target()),
                    expectedBorrow.mutable());
        }
        Type source = deref(actual);
        Type target = deref(expected);

        if (source instanceof Record sourceRecord && target instanceof Record targetRecord) {
            Map<String, Type> members = new LinkedHashMap<>();
            for (Map.Entry<String, Type> entry : targetRecord.members().entrySet()) {
                Type sourceMember = sourceRecord.members().get(entry.getKey());
                members.put(
                        entry.getKey(),
                        sourceMember == null
                                ? entry.getValue()
                                : overlayReadonlyCapabilities(sourceMember, entry.getValue()));
            }
            if (!aggregateKindsCompatible(sourceRecord.kind(), targetRecord.kind())) return expected;
            return new Record(
                    members,
                    sourceRecord.readOnly() || targetRecord.readOnly(),
                    targetRecord.kind());
        }
        if (source instanceof ListType sourceList && target instanceof ListType targetList) {
            return new ListType(overlayReadonlyCapabilities(sourceList.element(), targetList.element()));
        }
        if (source instanceof Tuple sourceTuple && target instanceof Tuple targetTuple
                && sourceTuple.kind() == targetTuple.kind()
                && sourceTuple.elements().size() == targetTuple.elements().size()) {
            List<Type> elements = new ArrayList<>(targetTuple.elements().size());
            for (int i = 0; i < targetTuple.elements().size(); i++) {
                elements.add(overlayReadonlyCapabilities(
                        sourceTuple.elements().get(i), targetTuple.elements().get(i)));
            }
            return new Tuple(elements, targetTuple.kind());
        }
        if (source instanceof Named sourceNamed && target instanceof Named targetNamed
                && sourceNamed.name().equals(targetNamed.name())
                && sourceNamed.arguments().size() == targetNamed.arguments().size()) {
            List<Type> arguments = new ArrayList<>(targetNamed.arguments().size());
            for (int i = 0; i < targetNamed.arguments().size(); i++) {
                arguments.add(overlayReadonlyCapabilities(
                        sourceNamed.arguments().get(i), targetNamed.arguments().get(i)));
            }
            return new Named(targetNamed.name(), arguments);
        }
        if (target instanceof Union targetUnion) {
            List<Type> options = new ArrayList<>(targetUnion.options().size());
            for (Type targetOption : targetUnion.options()) {
                Type overlaid = targetOption;
                if (source instanceof Union sourceUnion) {
                    for (Type sourceOption : sourceUnion.options()) {
                        if (typesMayOverlap(sourceOption, targetOption)) {
                            overlaid = overlayReadonlyCapabilities(sourceOption, overlaid);
                        }
                    }
                } else if (typesMayOverlap(source, targetOption)) {
                    overlaid = overlayReadonlyCapabilities(source, targetOption);
                }
                options.add(overlaid);
            }
            return Types.unionOf(options);
        }
        if (source instanceof Function sourceFunction && target instanceof Function targetFunction
                && sourceFunction.parameters().size() == targetFunction.parameters().size()) {
            return new Function(
                    targetFunction.parameters(),
                    targetFunction.mutableParameters(),
                    targetFunction.async(),
                    overlayReadonlyCapabilities(sourceFunction.result(), targetFunction.result()));
        }
        return expected;
    }

    private boolean readonlyCapabilityErased(Type actual, Type expected) {
        if (actual instanceof Borrow actualBorrow && expected instanceof Borrow expectedBorrow) {
            return readonlyCapabilityErased(actualBorrow.target(), expectedBorrow.target());
        }
        Type source = deref(actual);
        Type target = deref(expected);

        if (source instanceof Record sourceRecord && target instanceof Record targetRecord) {
            if (sourceRecord.readOnly() && !targetRecord.readOnly()) return true;
            for (Map.Entry<String, Type> entry : targetRecord.members().entrySet()) {
                Type sourceMember = sourceRecord.members().get(entry.getKey());
                if (sourceMember != null
                        && readonlyCapabilityErased(sourceMember, entry.getValue())) return true;
            }
            return false;
        }
        if (source instanceof ListType sourceList && target instanceof ListType targetList) {
            return readonlyCapabilityErased(sourceList.element(), targetList.element());
        }
        if (source instanceof Tuple sourceTuple && target instanceof Tuple targetTuple
                && sourceTuple.kind() == targetTuple.kind()
                && sourceTuple.elements().size() == targetTuple.elements().size()) {
            for (int i = 0; i < sourceTuple.elements().size(); i++) {
                if (readonlyCapabilityErased(
                        sourceTuple.elements().get(i), targetTuple.elements().get(i))) return true;
            }
            return false;
        }
        if (source instanceof Named sourceNamed && target instanceof Named targetNamed
                && sourceNamed.name().equals(targetNamed.name())
                && sourceNamed.arguments().size() == targetNamed.arguments().size()) {
            for (int i = 0; i < sourceNamed.arguments().size(); i++) {
                if (readonlyCapabilityErased(
                        sourceNamed.arguments().get(i), targetNamed.arguments().get(i))) return true;
            }
            return false;
        }
        if (source instanceof Union sourceUnion) {
            return sourceUnion.options().stream()
                    .anyMatch(option -> readonlyCapabilityErased(option, target));
        }
        if (target instanceof Union targetUnion) {
            return targetUnion.options().stream()
                    .filter(option -> typesMayOverlap(source, option))
                    .anyMatch(option -> readonlyCapabilityErased(source, option));
        }
        if (source instanceof Function sourceFunction && target instanceof Function targetFunction
                && sourceFunction.parameters().size() == targetFunction.parameters().size()) {
            if (readonlyCapabilityErased(sourceFunction.result(), targetFunction.result())) return true;
            for (int i = 0; i < sourceFunction.parameters().size(); i++) {
                if (readonlyCapabilityErased(
                        targetFunction.parameters().get(i), sourceFunction.parameters().get(i))) return true;
            }
        }
        return false;
    }

    private void requireReadonlyCapabilityPreserved(Type actual, Type expected, String where) {
        if (readonlyCapabilityErased(actual, expected)) {
            throw new IllegalArgumentException(
                    where + " would erase readonly record capability; "
                            + "use a generic/capability-preserving type or an explicit mutable struct instead");
        }
    }

    private void requireMutableReferentCompatible(
            Type type,
            boolean mutableReferent,
            String where) {
        if (!mutableReferent) return;
        Type concrete = deref(type);
        if (concrete instanceof Record record && record.readOnly()) {
            throw new IllegalArgumentException(
                    where + " cannot request mutable access to a readonly record value; "
                            + "records are readonly structural values");
        }
        if (concrete instanceof Union union
                && union.options().stream().anyMatch(option ->
                        deref(option) instanceof Record record && record.readOnly())) {
            throw new IllegalArgumentException(
                    where + " cannot request mutable access because the value may be a readonly record");
        }
    }

    private void defineDestructureBinding(Env env, Ast.DestructureBinding binding, Type type) {
        if (binding.isDiscard()) return;
        requireMutableReferentCompatible(
                type, binding.mutableReferent(),
                "destructure binding '" + binding.name() + "'");
        env.define(binding.name(), type, binding.kind());
    }

    private List<Type> sequenceDestructureTypes(Type source, List<Ast.DestructureBinding> bindings) {
        source = sequenceDestructureSourceType(deref(source));
        int restIndex = restBindingIndex(bindings);
        int fixedArity = restIndex >= 0 ? restIndex : bindings.size();

        if (source instanceof Tuple tuple) {
            if (restIndex < 0 && tuple.elements().size() != fixedArity) {
                throw new IllegalArgumentException("destructure arity mismatch: tuple has " + tuple.elements().size()
                        + " element(s), pattern has " + fixedArity);
            }
            if (restIndex >= 0 && tuple.elements().size() < fixedArity) {
                throw new IllegalArgumentException("destructure arity mismatch: tuple has " + tuple.elements().size()
                        + " element(s), pattern requires at least " + fixedArity + " before rest");
            }

            List<Type> result = new ArrayList<>(bindings.size());
            for (int i = 0; i < fixedArity; i++) result.add(tuple.elements().get(i));
            if (restIndex >= 0) {
                result.add(new Tuple(tuple.elements().subList(fixedArity, tuple.elements().size()), tuple.kind()));
            }
            return List.copyOf(result);
        }

        if (source instanceof ListType list) {
            List<Type> result = new ArrayList<>(bindings.size());
            for (int i = 0; i < fixedArity; i++) result.add(list.element());
            if (restIndex >= 0) result.add(new ListType(list.element()));
            return List.copyOf(result);
        }

        if (source instanceof Union union) {
            List<List<Type>> alternatives = new ArrayList<>(union.options().size());
            for (Type option : union.options()) {
                alternatives.add(sequenceDestructureTypes(option, bindings));
            }
            List<Type> joined = new ArrayList<>(bindings.size());
            for (int i = 0; i < bindings.size(); i++) {
                final int slot = i;
                joined.add(Types.unionOf(alternatives.stream().map(items -> items.get(slot)).toList()));
            }
            return List.copyOf(joined);
        }

        throw new IllegalArgumentException(
                "sequence destructuring requires a tuple, array/list, or statically typed iterable value");
    }

    private Type sequenceDestructureSourceType(Type source) {
        if (!(source instanceof Named named)) return source;
        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null) return source;

        ResolvedMethod iteratorTarget =
                findMethodTarget(klass, named, "Symbol.iterator", 0, new LinkedHashSet<>());
        if (iteratorTarget == null) return source;

        Ast.MethodDecl iterator = iteratorTarget.method();
        requireClassMemberVisible(
                iterator.visibility(),
                iteratorTarget.owner(),
                "method",
                iterator.name());

        Set<String> iteratorGenerics = new HashSet<>(iteratorTarget.owner().genericParameters());
        iteratorGenerics.addAll(iterator.genericParameters());
        Type result = resolve(iterator.returnType(), iteratorGenerics, iteratorTarget.ownerType());
        result = substituteGenerics(
                result,
                classGenericBindings(iteratorTarget.owner(), iteratorTarget.ownerType()));

        if (result instanceof ListType || result instanceof Tuple) return result;
        throw new IllegalArgumentException(
                "[Symbol.iterator]() used for destructuring must return Array<T>, List<T>, or a finite tuple");
    }

    private int restBindingIndex(List<Ast.DestructureBinding> bindings) {
        for (int i = 0; i < bindings.size(); i++) {
            if (bindings.get(i).rest()) return i;
        }
        return -1;
    }

    private Type objectDestructureMemberType(Type source, String memberName) {
        source = deref(source);
        if (source instanceof Record record) {
            Type member = record.members().get(memberName);
            if (member == null) throw new IllegalArgumentException("object destructure requires member '" + memberName + "'");
            return member;
        }
        if (source instanceof Named named) {
            Ast.ClassDecl klass = findClass(named.name());
            if (klass == null) throw new IllegalArgumentException("object destructuring requires a record/map-like value");
            ResolvedField field = findFieldTarget(
                    klass, named, memberName, new LinkedHashSet<>());
            if (field == null) {
                throw new IllegalArgumentException(
                        "object destructure requires field '" + memberName + "'");
            }
            requireClassMemberVisible(
                    field.field().visibility(), field.owner(), "field", field.field().name());
            Type pattern = classFieldType(field.owner(), field.field());
            return substituteGenerics(
                    pattern,
                    classGenericBindings(field.owner(), field.ownerType()));
        }
        if (source instanceof Union union) {
            List<Type> alternatives = new ArrayList<>(union.options().size());
            for (Type option : union.options()) alternatives.add(objectDestructureMemberType(option, memberName));
            return Types.unionOf(alternatives);
        }
        if (source == Unknown.INSTANCE) return Unknown.INSTANCE;
        throw new IllegalArgumentException("object destructuring requires a record/map-like value");
    }

    private Type objectDestructureRestType(Type source, Set<String> selectedMembers) {
        source = deref(source);
        if (source instanceof Record record) {
            Map<String, Type> remainder = new LinkedHashMap<>();
            for (Map.Entry<String, Type> member : indexableRecordMembers(record).entrySet()) {
                if (!selectedMembers.contains(member.getKey())) {
                    remainder.put(member.getKey(), member.getValue());
                }
            }
            if (record.kind() == AggregateKind.STRUCT
                    || record.kind() == AggregateKind.CONTRACT) {
                // Removing fields destroys concrete struct identity, and an
                // internal method-bearing contract must never escape as data.
                return new Record(remainder, true, AggregateKind.RECORD);
            }
            return new Record(remainder, record.readOnly(), AggregateKind.RECORD);
        }
        if (source instanceof Union union) {
            List<Type> alternatives = new ArrayList<>(union.options().size());
            for (Type option : union.options()) {
                alternatives.add(objectDestructureRestType(option, selectedMembers));
            }
            return Types.unionOf(alternatives);
        }
        throw new IllegalArgumentException(
                "object rest destructuring requires a statically known record type");
    }

    private void validateMutexCallback(Ast.LambdaExpr lambda, Type expectedParameter, Env parent, Set<String> generics, Type self) {
        if (lambda.parameters().size() != 1) {
            throw new IllegalArgumentException("mutex callback must accept exactly one protected-value parameter");
        }
        Ast.Param param = lambda.parameters().getFirst();
        Type declared = param.type().name().equals("$infer$") ? expectedParameter : resolveParam(param, generics, self);
        requireAssignable(expectedParameter, declared, "mutex callback parameter " + param.name());
        requireAssignable(declared, expectedParameter, "mutex callback parameter " + param.name());
        boolean nonLexical = lambda.nonLexical() || parent.descendantsNonLexical();
        Env lambdaEnv = new Env(nonLexical ? null : parent, nonLexical, !nonLexical);
        lambdaEnv.define(param.name(), declared, param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
        defineImplicitArguments(lambdaEnv, List.of(declared));
        Ast.ClassDecl previousClassOwner = currentClassOwner;
        Ast.ClassDecl previousConstructorOwner = currentConstructorOwner;
        // Callback signatures are synchronous even inside suspends callers.
        // A borrowed state view cannot authorize an indirect suspending call.
        boolean previousMaySuspend = currentMaySuspend;
        currentMaySuspend = false;
        if (nonLexical) currentClassOwner = null;
        currentConstructorOwner = null;
        try {
            if (lambda.expressionBody() != null) {
                Type actual = typeOfAgainstExpected(
                        lambda.expressionBody(), Primitive.VOID, lambdaEnv, generics, self);
                requireAssignable(actual, Primitive.VOID, "mutex callback expression body");
            } else {
                checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, Primitive.VOID, self);
            }
        } finally {
            currentMaySuspend = previousMaySuspend;
            currentClassOwner = previousClassOwner;
            currentConstructorOwner = previousConstructorOwner;
        }
    }


    /**
     * Pipeline inputs remain a SINGLE value. A one-parameter lambda binds that
     * entire value (even if it is a tuple). Two or more parameters explicitly
     * destructure one statically known Tuple[T1,...,Tn], never a List/Array,
     * a FixedArray or an implicit multi-value function return. Exact arity and
     * slot types are checked before the lambda can be invoked.
     */
    private Type inferValuePipelineLambda(
            Ast.CallExpr call, Ast.LambdaExpr lambda, Type upstream,
            Env parent, Set<String> generics, Type self) {
        final int arity = lambda.parameters().size();
        if (arity < 1) {
            throw new IllegalArgumentException(
                    "inline pipeline lambda must accept at least one parameter");
        }
        if (containsUnknown(upstream)) {
            throw new IllegalArgumentException(
                    "inline pipeline lambda requires a statically known upstream type");
        }
        final List<Type> inputs;
        if (arity == 1) {
            inputs = List.of(upstream);
        } else if (upstream instanceof Tuple tuple && tuple.kind() == TupleKind.TUPLE) {
            if (tuple.elements().size() != arity) {
                throw new IllegalArgumentException(
                        "pipeline tuple arity mismatch: expected " + arity
                                + " element(s), got " + tuple.elements().size());
            }
            inputs = tuple.elements();
        } else {
            throw new IllegalArgumentException(
                    "multi-parameter pipeline lambda requires a statically known Tuple "
                            + "of matching arity; received " + upstream);
        }

        boolean nonLexical = lambda.nonLexical() || parent.descendantsNonLexical();
        Env bodyEnv = new Env(nonLexical ? null : parent, nonLexical, !nonLexical);
        List<Type> checkedInputs = new ArrayList<>(arity);
        for (int i = 0; i < arity; i++) {
            Ast.Param parameter = lambda.parameters().get(i);
            if (parameter.mutable() || parameter.structural()) {
                throw new IllegalArgumentException(
                        "pipeline lambda parameter " + (i + 1)
                                + " cannot request mutable or structural input");
            }
            Type actual = inputs.get(i);
            Type declared = parameter.type().name().equals("$infer$")
                    ? actual : resolveParam(parameter, generics, self);
            requireReadonlyCapabilityPreserved(
                    actual, declared, "pipeline lambda input " + (i + 1));
            requireAssignable(actual, declared, "pipeline lambda input " + (i + 1));
            requireAssignable(declared, actual, "pipeline lambda input " + (i + 1));
            checkedInputs.add(declared);
            bodyEnv.define(parameter.name(), declared, Ast.BindingKind.VAL);
        }
        defineImplicitArguments(bodyEnv, checkedInputs);

        Map<Env.Binding, Set<String>> initialized = parent.initializationSnapshot();
        Ast.ClassDecl previousClassOwner = currentClassOwner;
        Ast.ClassDecl previousConstructorOwner = currentConstructorOwner;
        if (nonLexical) currentClassOwner = null;
        currentConstructorOwner = null;
        try {
            Type declaredResult = lambda.declaredReturnType() == null
                    ? null : resolve(lambda.declaredReturnType(), generics, self);
            Type result;
            if (lambda.expressionBody() != null) {
                result = declaredResult == null
                        ? typeOf(lambda.expressionBody(), bodyEnv, generics, self)
                        : typeOfAgainstExpected(lambda.expressionBody(), declaredResult, bodyEnv, generics, self);
            } else if (declaredResult != null) {
                checkCallableBlock(lambda.blockBody(), bodyEnv, generics, declaredResult, self);
                if (declaredResult != Primitive.VOID && !definitelyReturns(lambda.blockBody())) {
                    throw new IllegalArgumentException(
                            "non-void pipeline block lambda must explicitly return on every path");
                }
                result = declaredResult;
            } else if (dev.oreslang.parser.Parser.hasTuplePipePatternReturn(lambda.blockBody())) {
                if (arity != 1) throw new IllegalArgumentException("E_TUPLE_PATTERN: one root required");
                if (strictAttoEquality) {
                    // This initial slice accepts only immediate tuple literals with
                    // independently proven source widths. Erased INT is insufficient.
                    if (!(call.arguments().getFirst() instanceof Ast.TupleExpr literal)
                            || literal.elements().stream().anyMatch(e -> !"int".equals(strictNumericSource(e, parent)))) {
                        throw new IllegalArgumentException("E_TUPLE_PATTERN: exact int source provenance required");
                    }
                    bodyEnv.defineStrictSourceType(lambda.parameters().getFirst().name(),
                            Ast.TypeRef.tupleType(literal.elements().stream()
                                    .map(e -> Ast.TypeRef.simple("int")).toList()));
                }
                Env patternEnv = new Env(bodyEnv);
                checkStatementsInExistingScope(lambda.blockBody().subList(0,1), patternEnv, generics, Primitive.VOID, self);
                Ast.ReturnStmt returned = (Ast.ReturnStmt) lambda.blockBody().getLast();
                result = typeOf(returned.value(), patternEnv, generics, self);
                if (strictAttoEquality && (result != Primitive.INT
                        || !"int".equals(strictNumericSource(returned.value(), patternEnv)))) {
                    throw new IllegalArgumentException("E_TUPLE_PATTERN: exact int result provenance required");
                }
                checkCallableBlock(lambda.blockBody(), bodyEnv, generics, result, self);
                if (strictAttoEquality) checkedTuplePipeIntScopes.put(call, parent);
            } else if (lambda.blockBody().size() == 1
                    && lambda.blockBody().getFirst() instanceof Ast.ReturnStmt returned
                    && returned.value() != null) {
                result = typeOf(returned.value(), bodyEnv, generics, self);
                checkCallableBlock(lambda.blockBody(), bodyEnv, generics, result, self);
            } else {
                throw new IllegalArgumentException(
                        "pipeline block lambda needs an explicit result type or a single return expression");
            }
            if (declaredResult != null) {
                requireReadonlyCapabilityPreserved(result, declaredResult, "pipeline lambda result");
                requireAssignable(result, declaredResult, "pipeline lambda result");
            }
            if (result == Unknown.INSTANCE) {
                throw new IllegalArgumentException(
                        "inline pipeline lambda result type cannot be unknown");
            }
            return result;
        } finally {
            // The callback is checked in a child scope, not executed during
            // type checking. Its assignments cannot initialize outer locals.
            parent.restoreInitialization(initialized);
            currentClassOwner = previousClassOwner;
            currentConstructorOwner = previousConstructorOwner;
        }
    }

    private void validateLambdaArgument(Ast.Expr argument, Type expected, Env env, Set<String> generics, Type self) {
        if (argument instanceof Ast.LambdaExpr lambda && expected instanceof Function fn) {
            validateLambdaAgainstExpected(lambda, fn, env, generics, self);
        }
    }

    private Type resolveExpectedLambdaParameter(
            Ast.Param param, Type expected, Set<String> generics, Type self) {
        if (param.type().name().equals("$infer$")) return expected;
        if (param.type().isBorrow()
                && param.type().borrowedTarget().name().equals("$infer$")) {
            if (!(expected instanceof Borrow borrow)
                    || borrow.mutable() != param.type().mutableBorrow()
                    || borrow.target() == Unknown.INSTANCE) {
                throw new IllegalArgumentException(
                        "lambda parameter '" + param.name()
                                + "' requires an explicit matching borrowed callable parameter type");
            }
            // Context determines the referent type, not a forged Unknown loan.
            return expected;
        }
        return resolveParam(param, generics, self);
    }

    private void validateLambdaAgainstExpected(Ast.LambdaExpr lambda, Function expected, Env parent, Set<String> generics, Type self) {
        if (lambda.parameters().size() != expected.parameters().size()) {
            throw new IllegalArgumentException("lambda arity " + lambda.parameters().size() + " does not match expected function arity " + expected.parameters().size());
        }
        boolean nonLexical = lambda.nonLexical() || parent.descendantsNonLexical();
        Env lambdaEnv = new Env(nonLexical ? null : parent, nonLexical, !nonLexical);
        List<Type> lambdaArgumentTypes = new ArrayList<>(lambda.parameters().size());
        for (int i = 0; i < lambda.parameters().size(); i++) {
            Ast.Param param = lambda.parameters().get(i);
            Type expectedParam = expected.parameters().get(i);
            boolean expectedMutable = expected.mutableParameters().get(i);
            if (param.mutable() != expectedMutable) {
                throw new IllegalArgumentException(
                        "lambda parameter '" + param.name() + "' mutability does not match expected callable contract");
            }
            Type declared = resolveExpectedLambdaParameter(param, expectedParam, generics, self);
            lambdaArgumentTypes.add(declared);
            requireAssignable(expectedParam, declared, "lambda parameter " + param.name());
            requireAssignable(declared, expectedParam, "lambda parameter " + param.name());
            lambdaEnv.define(param.name(), declared, param.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
            if (strictAttoEquality && !param.type().name().equals("$infer$")) {
                lambdaEnv.defineStrictSourceType(param.name(), param.type());
            }
        }
        defineImplicitArguments(lambdaEnv, lambdaArgumentTypes);
        Type declaredLambdaResult = lambda.declaredReturnType() == null
                ? null : resolve(lambda.declaredReturnType(), generics, self);
        if (declaredLambdaResult != null) {
            requireReadonlyCapabilityPreserved(
                    declaredLambdaResult, expected.result(), "lambda declared return type");
            requireAssignable(declaredLambdaResult, expected.result(),
                    "lambda declared return type");
        }
        Type bodyReturn = declaredLambdaResult == null ? expected.result() : declaredLambdaResult;
        Ast.ClassDecl previousClassOwner = currentClassOwner;
        Ast.ClassDecl previousConstructorOwner = currentConstructorOwner;
        // Callback signatures are synchronous even inside suspends callers.
        // A borrowed state view cannot authorize an indirect suspending call.
        boolean previousMaySuspend = currentMaySuspend;
        currentMaySuspend = false;
        if (nonLexical) currentClassOwner = null;
        currentConstructorOwner = null;
        try {
            if (lambda.expressionBody() != null) {
                Type actual = typeOfAgainstExpected(
                        lambda.expressionBody(), bodyReturn, lambdaEnv, generics, self);
                requireReadonlyCapabilityPreserved(
                        actual,
                        bodyReturn,
                        "lambda expression body");
                requireAssignable(actual, bodyReturn, "lambda expression body");
            } else {
                checkCallableBlock(lambda.blockBody(), lambdaEnv, generics, bodyReturn, self);
            }
        } finally {
            currentMaySuspend = previousMaySuspend;
            currentClassOwner = previousClassOwner;
            currentConstructorOwner = previousConstructorOwner;
        }
        if (lambda.blockBody() != null
                && bodyReturn != Primitive.VOID
                && !definitelyReturns(lambda.blockBody())) {
            throw new IllegalArgumentException("non-void block lambda must explicitly return on every path");
        }
    }

    private Type deref(Type type) {
        return type instanceof Borrow borrow ? borrow.target() : type;
    }

    /** Nominal/structural view used only to resolve members on a polymorphic receiver. */
    private Type receiverDispatchType(Type type) {
        return type instanceof SelfType receiverSelf ? receiverSelf.bound() : type;
    }

    /**
     * Replace receiver-polymorphic markers in a signature/result with the
     * actual static receiver type.  This also supports nested forms such as
     * Option<self> without turning an arbitrary nominal value into SelfType.
     */
    private Type bindReceiverSelf(Type type, Type receiver) {
        if (type instanceof SelfType) return receiver;
        if (type instanceof Borrow borrow) return new Borrow(bindReceiverSelf(borrow.target(), receiver), borrow.mutable());
        if (type instanceof ListType list) return new ListType(bindReceiverSelf(list.element(), receiver));
        if (type instanceof Tuple tuple) return new Tuple(tuple.elements().stream().map(t -> bindReceiverSelf(t, receiver)).toList(), tuple.kind());
        if (type instanceof Union union) return Types.unionOf(union.options().stream().map(t -> bindReceiverSelf(t, receiver)).toList());
        if (type instanceof Named named) return new Named(
                named.name(), named.arguments().stream().map(t -> bindReceiverSelf(t, receiver)).toList());
        if (type instanceof Function fn) return new Function(
                fn.parameters().stream().map(t -> bindReceiverSelf(t, receiver)).toList(),
                fn.mutableParameters(), fn.async(),
                bindReceiverSelf(fn.result(), receiver),
                mapFunctionEffects(fn.effects(), t -> bindReceiverSelf(t, receiver)));
        if (type instanceof Record record) {
            Map<String, Type> members = new LinkedHashMap<>();
            record.members().forEach((name, member) -> members.put(name, bindReceiverSelf(member, receiver)));
            return new Record(members, record.readOnly(), record.kind());
        }
        return type;
    }

    private StreamPorts streamPortsForClass(Ast.ClassDecl actor, Type actorType) {
        Ast.TypeRef marker = null;
        for (Ast.TypeRef iface : actor.interfaces()) {
            if (!iface.name().equals("StreamOperator")) continue;
            if (marker != null)
                throw new IllegalArgumentException(
                        "duplicate StreamOperator on actor '" + actor.name() + "'");
            marker = iface;
        }
        if (marker == null) return null;
        if (actor.actorKind() == Ast.ActorKind.NONE)
            throw new IllegalArgumentException(
                    "StreamOperator<I,O> can only be implemented by actors");
        if (marker.inferArguments() || marker.arguments().size() != 2)
            throw new IllegalArgumentException(
                    "StreamOperator requires exactly two explicit port type arguments");
        Set<String> ownerGenerics = Set.copyOf(actor.genericParameters());
        Type rawInput = resolve(marker.arguments().get(0), ownerGenerics, actorType);
        Type rawOutput = resolve(marker.arguments().get(1), ownerGenerics, actorType);
        Map<String, Type> bindings = actorType instanceof Named concrete
                ? classGenericBindings(actor, concrete) : Map.of();
        Type input = substituteGenerics(rawInput, bindings);
        Type output = substituteGenerics(rawOutput, bindings);
        if (input != Primitive.VOID)
            validateActorCallableBoundaryType(input, actor.actorKind(), false,
                    "StreamOperator input for actor '" + actor.name() + "'");
        if (output != Primitive.VOID)
            validateActorCallableBoundaryType(output, actor.actorKind(), false,
                    "StreamOperator output for actor '" + actor.name() + "'");
        if (input != Primitive.VOID) {
            Type declared = actorMailboxPayloadType(new Named("ActorRef", List.of(actorType)));
            if (!input.equals(declared))
                throw new IllegalArgumentException(
                        "StreamOperator input for actor '" + actor.name()
                        + "' is " + input + ", but receive(ActorMail<T>) uses " + declared);
        } else {
            for (Ast.MethodDecl method : actor.methods()) {
                if (method.name().equals("receive") && !method.isStatic())
                    throw new IllegalArgumentException(
                            "StreamOperator source actor '" + actor.name()
                            + "' has void input and cannot declare receive");
            }
        }
        return new StreamPorts(input, output);
    }

    private StreamPorts checkPipeTopology(
            Ast.Expr expression, Env env, Set<String> generics, Type self) {
        if (expression instanceof Ast.BinaryExpr binary
                && binary.operator().equals("pipe")) {
            StreamPorts from = checkPipeTopology(binary.left(), env, generics, self);
            StreamPorts into = checkPipeTopology(binary.right(), env, generics, self);
            if (from.output() == Primitive.VOID || into.input() == Primitive.VOID)
                throw new IllegalArgumentException(
                        "pipe cannot attach stages through a void output/input port");
            if (!from.output().equals(into.input()))
                throw new IllegalArgumentException(
                        "pipe port type mismatch: producer emits " + from.output()
                        + " but consumer requires " + into.input());
            return new StreamPorts(from.input(), into.output());
        }
        return streamPortsForPipeOperand(
                typeOf(expression, env, generics, self), "stage");
    }

    private StreamPorts streamPortsForPipeOperand(Type value, String side) {
        Type type = receiverDispatchType(deref(value));
        if (!(type instanceof Named named))
            throw new IllegalArgumentException("pipe " + side + " operand must be a typed actor stage/graph");
        if (named.name().equals("ActorStream") && named.arguments().size() == 2)
            return new StreamPorts(named.arguments().get(0), named.arguments().get(1));
        if (!named.name().equals("ActorRef") || named.arguments().size() != 1)
            throw new IllegalArgumentException("pipe " + side + " operand must be ActorRef<StreamOperator<I,O>> or ActorStream<I,O>");
        Ast.ClassDecl actor = actorClassForRef(named);
        StreamPorts ports = streamPortsForClass(actor, named.arguments().get(0));
        if (ports == null)
            throw new IllegalArgumentException(
                    "pipe " + side + " actor '" + actor.name()
                    + "' must explicitly implement StreamOperator<I,O>");
        return ports;
    }

    private Type actorMailboxPayloadType(Named actorRef) {
        if (actorRef.arguments().size() != 1) {
            throw new IllegalArgumentException(
                    "ActorRef requires exactly one actor type argument");
        }
        Type target = receiverDispatchType(deref(actorRef.arguments().getFirst()));
        if (!(target instanceof Named concreteActor)) {
            throw new IllegalArgumentException(
                    "ActorRef target must be a concrete actor class; got " + target);
        }
        Ast.ClassDecl actorClass = findClass(concreteActor.name());
        if (actorClass == null || actorClass.actorKind() == Ast.ActorKind.NONE) {
            throw new IllegalArgumentException(
                    "ActorRef target '" + concreteActor.name() + "' is not a known actor class");
        }
        ResolvedMethod receive = findMethodTarget(
                actorClass,
                concreteActor,
                "receive",
                1,
                new LinkedHashSet<>());
        if (receive == null) {
            throw new IllegalArgumentException(
                    "actor '" + actorClass.name()
                            + "' has no receive(ActorMail<T>) mailbox handler");
        }
        Ast.MethodDecl handler = receive.method();
        if (handler.parameters().size() != 1) {
            throw new IllegalArgumentException(
                    "actor '" + actorClass.name() + ".receive' has invalid mailbox arity");
        }
        Set<String> ownerGenerics = Set.copyOf(receive.owner().genericParameters());
        Type mailType = resolve(
                handler.parameters().getFirst().type(),
                ownerGenerics,
                receive.ownerType());
        mailType = substituteGenerics(
                mailType,
                classGenericBindings(receive.owner(), receive.ownerType()));
        if (!(mailType instanceof Named mail)
                || !mail.name().equals("ActorMail")
                || mail.arguments().size() != 1) {
            throw new IllegalArgumentException(
                    "actor '" + actorClass.name()
                            + ".receive' must accept ActorMail<T>");
        }
        return mail.arguments().getFirst();
    }

    private Ast.ClassDecl actorClassForRef(Named actorRef) {
        if (!actorRef.name().equals("ActorRef") || actorRef.arguments().size() != 1) {
            throw new IllegalArgumentException(
                    "ActorRef requires exactly one actor type argument");
        }
        Type target = receiverDispatchType(deref(actorRef.arguments().getFirst()));
        if (!(target instanceof Named namedTarget)) {
            throw new IllegalArgumentException(
                    "ActorRef target must be a concrete actor class; got " + target);
        }
        Ast.ClassDecl actorClass = findClass(namedTarget.name());
        if (actorClass == null || actorClass.actorKind() == Ast.ActorKind.NONE) {
            throw new IllegalArgumentException(
                    "ActorRef target '" + namedTarget.name()
                            + "' is not a known actor class");
        }
        return actorClass;
    }

    private static Type builtinIoMember(Type receiver, String name) {
        if (!(receiver instanceof Named named)) return null;
        if (named.name().equals("ByteBuffer")) {
            // Fixed-size mutable byte buffer; offsets are bounds-checked at runtime.
            if (name.equals("size")) return new Function(List.of(), Primitive.INT);
            if (name.matches("read_u(8|16|32)(_le|_be)?")) return new Function(List.of(Primitive.INT), Primitive.INT);
            if (name.matches("write_u(8|16|32)(_le|_be)?")) return new Function(List.of(Primitive.INT, Primitive.INT), Primitive.VOID);
            return null;
        }
        // Bytes methods are synchronous: never mis-type them as Future<T>.
        if (named.name().equals("Bytes")) {
            return switch (name) {
                case "size" -> new Function(List.of(), Primitive.INT);
                case "byte_at" -> new Function(List.of(Primitive.INT), Primitive.INT);
                case "take" -> new Function(List.of(), new Named("Bytes", List.of()));
                case "slice" -> new Function(
                        List.of(Primitive.INT, Primitive.INT), new Named("Bytes", List.of()));
                case "index_of" -> new Function(
                        List.of(Primitive.INT, Primitive.INT), Primitive.INT);
                case "concat" -> new Function(
                        List.of(new Named("Bytes", List.of())), new Named("Bytes", List.of()));
                case "equals" -> new Function(
                        List.of(new Named("Bytes", List.of())), Primitive.BOOL);
                case "copy" -> new Function(List.of(), new Named("Bytes", List.of()));
                case "read_u16_be", "read_i16_be", "read_u32_be", "read_i32_be", "read_i64_be" ->
                        new Function(List.of(Primitive.INT), Primitive.INT);
                case "read_uvarint", "read_zigzag_varint" -> new Function(List.of(Primitive.INT),
                        new Tuple(List.of(Primitive.INT, Primitive.INT), TupleKind.TUPLE));
                case "crc32c", "crc32" ->
                        new Function(List.of(Primitive.INT, Primitive.INT), Primitive.INT);
                case "to_list" -> new Function(List.of(), new ListType(Primitive.INT));
                case "to_utf8" -> new Function(
                        List.of(), new Named("Option", List.of(Primitive.STRING)));
                case "close" -> new Function(List.of(), Primitive.VOID);
                default -> throw new IllegalArgumentException("unknown Bytes member " + name);
            };
        }
        // UDP packet reads are immediate immutable snapshots. Socket guest
        // methods return Future<T>; full compiler-proven affine ownership
        // still needs a separate move/alias audit (the runtime denies
        // cross-task detachment of the host socket).
        if (named.name().equals("UdpPacket")) {
            return switch (name) {
                case "bytes" -> new Function(List.of(), new ListType(Primitive.INT));
                case "source_port" -> new Function(List.of(), Primitive.INT);
                default -> throw new IllegalArgumentException("unknown UdpPacket member " + name);
            };
        }
        if (named.name().equals("UdpSocket") && name.equals("local_port")) {
            return new Function(List.of(), Primitive.INT);
        }
        // Async TCP v1.1: split is synchronous and consumes the connection.
        if (named.name().equals("NioConnection") && name.equals("split")) {
            return new Function(List.of(), new Tuple(
                    List.of(new Named("NioReader", List.of()), new Named("NioWriter", List.of())),
                    TupleKind.TUPLE));
        }
        if (named.name().equals("env")) {
            switch (name) {
                case "get": return new Function(List.of(Primitive.STRING),
                        new Named("Option", List.of(Primitive.STRING)));
                case "has": return new Function(List.of(Primitive.STRING), Primitive.BOOL);
                default: break;
            }
        }
        Type result;
        List<Type> parameters;
        switch (named.name()) {
            case "fs", "File" -> {
                switch (name) {
                    case "read_text", "read_text_blocking" -> {
                        result = Primitive.STRING; parameters = List.of(Primitive.STRING);
                    }
                    case "read_text_bounded_async" -> {
                        result = Primitive.STRING;
                        parameters = List.of(Primitive.STRING, Primitive.INT);
                    }
                    case "open_binary_async" -> {
                        result = new Named("BinaryFile", List.of());
                        parameters = List.of(Primitive.STRING);
                    }
                    case "exists", "exists_blocking", "is_dir", "is_dir_blocking",
                            "is_symlink", "is_symlink_blocking" -> {
                        result = Primitive.BOOL; parameters = List.of(Primitive.STRING);
                    }
                    case "file_size", "file_size_blocking", "file_size_async" -> {
                        result = Primitive.INT; parameters = List.of(Primitive.STRING);
                    }
                    case "list_dir", "list_dir_blocking" -> {
                        result = new ListType(Primitive.STRING);
                        parameters = List.of(Primitive.STRING);
                    }
                    case "write_text", "write_text_blocking",
                            "write_text_atomic", "write_text_atomic_blocking", "write_text_atomic_async",
                            "write_text_durable_atomic_async",
                            "append_text", "append_text_blocking" -> {
                        result = Primitive.VOID;
                        parameters = List.of(Primitive.STRING, Primitive.STRING);
                    }
                    case "remove", "remove_blocking", "mkdir_all", "mkdir_all_blocking" -> {
                        result = Primitive.VOID; parameters = List.of(Primitive.STRING);
                    }
                    default -> { return null; }
                }
            }
            case "network", "net" -> {
                switch (name) {
                    case "bind_udp" -> {
                        result = new Named("UdpSocket", List.of());
                        parameters = List.of(Primitive.STRING, Primitive.INT);
                    }
                    case "listen_async" -> {
                        result = new Named("NioListener", List.of());
                        parameters = List.of(Primitive.STRING, Primitive.INT);
                    }
                    case "connect", "connect_blocking" -> {
                        result = new Named("TcpConnection", List.of());
                        parameters = List.of(Primitive.STRING, Primitive.INT);
                    }
                    default -> { return null; }
                }
            }
            case "BinaryFile" -> {
                switch (name) {
                    case "append_async" -> {
                        result = Primitive.INT; parameters = List.of(new Named("Bytes", List.of()));
                    }
                    case "read_at_async" -> {
                        result = new Named("Bytes", List.of());
                        parameters = List.of(Primitive.INT, Primitive.INT);
                    }
                    case "size_async" -> {
                        result = Primitive.INT; parameters = List.of();
                    }
                    case "truncate_async" -> {
                        result = Primitive.VOID; parameters = List.of(Primitive.INT);
                    }
                    case "sync_async", "close_async" -> {
                        result = Primitive.VOID; parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown BinaryFile member " + name);
                }
            }
            case "UdpSocket" -> {
                switch (name) {
                    case "send_to" -> {
                        result = Primitive.INT;
                        parameters = List.of(Primitive.INT, new ListType(Primitive.INT));
                    }
                    case "recv_from" -> {
                        result = new Named("UdpPacket", List.of());
                        parameters = List.of(Primitive.INT);
                    }
                    case "close" -> {
                        result = Primitive.VOID;
                        parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown UdpSocket member " + name);
                }
            }
            case "NioListener" -> {
                switch (name) {
                    case "accept_async" -> {
                        result = new Named("NioConnection", List.of()); parameters = List.of();
                    }
                    case "local_port_async" -> {
                        result = Primitive.INT; parameters = List.of();
                    }
                    case "close_async" -> {
                        result = Primitive.VOID; parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown NioListener member " + name);
                }
            }
            case "NioReader" -> {
                switch (name) {
                    case "read_owned_bytes_async" -> {
                        result = new Named("Bytes", List.of()); parameters = List.of(Primitive.INT);
                    }
                    case "read_bytes_async" -> {
                        result = new ListType(Primitive.INT); parameters = List.of(Primitive.INT);
                    }
                    case "close_async" -> {
                        result = Primitive.VOID; parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown NioReader member " + name);
                }
            }
            case "NioWriter" -> {
                switch (name) {
                    case "write_owned_bytes_async" -> {
                        result = Primitive.VOID; parameters = List.of(new Named("Bytes", List.of()));
                    }
                    case "write_bytes_async" -> {
                        result = Primitive.VOID; parameters = List.of(new ListType(Primitive.INT));
                    }
                    case "close_async" -> {
                        result = Primitive.VOID; parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown NioWriter member " + name);
                }
            }
            case "NioConnection" -> {
                switch (name) {
                    case "read_bytes_async" -> {
                        result = new ListType(Primitive.INT); parameters = List.of(Primitive.INT);
                    }
                    case "read_owned_bytes_async" -> {
                        result = new Named("Bytes", List.of()); parameters = List.of(Primitive.INT);
                    }
                    case "write_owned_bytes_async" -> {
                        result = Primitive.VOID; parameters = List.of(new Named("Bytes", List.of()));
                    }
                    case "read_resp2_hex_async" -> {
                        result = new ListType(Primitive.STRING); parameters = List.of();
                    }
                    case "write_resp2_hex_async" -> {
                        result = Primitive.VOID;
                        parameters = List.of(Primitive.STRING, Primitive.STRING);
                    }
                    case "write_resp2_reply_async" -> {
                        result = Primitive.VOID;
                        parameters = List.of(Primitive.STRING);
                    }
                    case "write_bytes_async" -> {
                        result = Primitive.VOID; parameters = List.of(new ListType(Primitive.INT));
                    }
                    case "close_async" -> {
                        result = Primitive.VOID; parameters = List.of();
                    }
                    default -> throw new IllegalArgumentException("unknown NioConnection member " + name);
                }
            }
            case "TcpConnection" -> {
                switch (name) {
                    case "read_line", "read_line_blocking" -> {
                        result = new Named("Option", List.of(Primitive.STRING)); parameters = List.of();
                    }
                    case "write_text", "write_text_blocking" -> {
                        result = Primitive.VOID; parameters = List.of(Primitive.STRING);
                    }
                    case "close", "close_blocking" -> { result = Primitive.VOID; parameters = List.of(); }
                    default -> { return null; }
                }
            }
            case "http" -> {
                switch (name) {
                    case "get_text", "get_text_blocking" -> {
                        result = Primitive.STRING; parameters = List.of(Primitive.STRING);
                    }
                    case "post_text", "post_text_blocking" -> {
                        result = Primitive.STRING; parameters = List.of(Primitive.STRING, Primitive.STRING);
                    }
                    case "request" -> {
                        result = new Named("HttpClientResponse", List.of());
                        Type header = new Tuple(
                                List.of(Primitive.STRING, Primitive.STRING),
                                TupleKind.TUPLE);
                        parameters = List.of(
                                Primitive.STRING,
                                Primitive.STRING,
                                new ListType(header));
                    }
                    default -> { return null; }
                }
            }
            default -> { return null; }
        }
        return new Function(parameters, new Named("Future", List.of(result)));
    }

    private Type checkHttpServe(Ast.CallExpr call, Env env, Set<String> generics, Type self) {
        if (call.typeArgumentsPresent() || call.arguments().size() != 3
                || !(call.arguments().get(1) instanceof Ast.LiteralExpr literal)
                || !(literal.value() instanceof String methodName)) {
            throw new IllegalArgumentException(
                    "HttpServer.serve requires a dispatcher, literal method name and lane count");
        }
        Type target = receiverDispatchType(deref(typeOf(call.arguments().getFirst(), env, generics, self)));
        if (!(target instanceof Named nominal))
            throw new IllegalArgumentException("HttpServer.serve requires a concrete dispatcher class");
        Ast.ClassDecl klass = findClass(nominal.name());
        ResolvedMethod callback = klass == null || klass.actorKind() != Ast.ActorKind.NONE ? null
                : findMethodTarget(klass, nominal, methodName, 1, new LinkedHashSet<>());
        if (callback == null || !isHttpDispatchMethod(callback.method()))
            throw new IllegalArgumentException(
                    "HTTP dispatcher requires a public synchronous method with readonly self and take! HttpExchange returning void");
        requireAssignable(typeOf(call.arguments().getLast(), env, generics, self),
                Primitive.INT, "HTTP dispatch lane count");
        return new Named("Future", List.of(Primitive.VOID));
    }

    /** The evaluator repeats this check for the method on the actual receiver. */
    public static boolean isHttpDispatchMethod(Ast.MethodDecl method) {
        return !method.isStatic() && !method.isAbstract() && !method.async() && !method.suspends()
                && method.visibility() == Ast.Visibility.PUBLIC && method.genericParameters().isEmpty()
                && (method.explicitReceiverType() == null || !method.explicitReceiverType().mutableBorrow())
                && method.annotations().stream().anyMatch(a -> a.name().equals("$ReadonlySelf"))
                && method.parameters().size() == 1
                && method.parameters().getFirst().consuming() && !method.parameters().getFirst().structural()
                && method.parameters().getFirst().type().equals(Ast.TypeRef.simple("HttpExchange"))
                && method.returnType().equals(Ast.TypeRef.simple("void"));
    }

    private static Type builtinHttpMember(Type receiver, String name) {
        if (!(receiver instanceof Named named)) return null;
        Type exchange = new Named("HttpExchange", List.of());
        Type server = new Named("HttpServer", List.of());
        Type voidFuture = new Named("Future", List.of(Primitive.VOID));
        return switch (named.name()) {
            case "http" -> switch (name) {
                case "handler" -> new Function(List.of(Primitive.STRING), new Named("HttpHandler", List.of()));
                case "listen" -> new Function(List.of(Primitive.STRING, Primitive.INT, Primitive.INT, Primitive.INT, Primitive.INT), server);
                case "claim" -> new Function(List.of(Primitive.STRING), exchange);
                case "response" -> new Function(List.of(Primitive.INT, Primitive.STRING, Primitive.STRING), new Named("HttpResponse", List.of()));
                case "response_empty" -> new Function(List.of(Primitive.INT), new Named("HttpResponse", List.of()));
                default -> null;
            };
            case "HttpHandler" -> switch (name) {
                case "isolated" -> Primitive.BOOL;
                case "created", "reused" -> Primitive.INT;
                case "pooled" -> new Function(List.of(Primitive.INT), new Named("HttpHandler", List.of()));
                case "scoped" -> new Function(
                        List.of(Primitive.STRING, Primitive.STRING, Primitive.INT),
                        new Named("HttpHandler", List.of()));
                case "dispatch" -> new Function(List.of(new Borrow(exchange, true)), Primitive.VOID);
                default -> throw new IllegalArgumentException("unknown HTTP handler member " + name);
            };
            case "HttpServer" -> switch (name) {
                case "port", "active", "peak_active", "accepted", "rejected", "completed",
                     "pooled_created", "pooled_reused" -> Primitive.INT;
                case "accept" -> new Function(List.of(), new Named("Future", List.of(exchange)));
                case "serve" -> throw new IllegalArgumentException(
                        "HttpServer.serve must be called directly with a literal method name");
                case "shutdown" -> new Function(List.of(Primitive.INT), voidFuture);
                default -> throw new IllegalArgumentException("unknown HTTP server member " + name);
            };
            case "HttpClientResponse" -> switch (name) {
                case "status", "header_count" -> Primitive.INT;
                case "header_name_at", "header_value_at" ->
                        new Function(List.of(Primitive.INT), Primitive.STRING);
                case "header_values" ->
                        new Function(
                                List.of(Primitive.STRING),
                                new ListType(Primitive.STRING));
                case "take_body" ->
                        new Function(
                                List.of(),
                                new Named("HttpClientBody", List.of()));
                case "close" -> new Function(List.of(), voidFuture);
                default -> throw new IllegalArgumentException(
                        "unknown HttpClientResponse member " + name);
            };
            case "HttpClientBody" -> switch (name) {
                case "closed" -> Primitive.BOOL;
                case "read_owned_bytes" -> new Function(List.of(Primitive.INT),
                        new Named("Future", List.of(new Named("Bytes", List.of()))));
                case "read_chunk" ->
                        new Function(
                                List.of(Primitive.INT),
                                new Named(
                                        "Future",
                                        List.of(new ListType(Primitive.INT))));
                case "close" -> new Function(List.of(), voidFuture);
                default -> throw new IllegalArgumentException(
                        "unknown HttpClientBody member " + name);
            };
            case "HttpExchange" -> switch (name) {
                case "can_respond" -> Primitive.BOOL;
                case "method", "target", "request_id", "operation_id", "server_timing",
                     "dispatch_handler", "dispatch_binding", "dispatch_authority_class" -> Primitive.STRING;
                case "pipeline_id", "contract_id", "actor_startup_ns", "move_to_claim_ns", "admitted_ns",
                     "http_queued_ns", "accept_ready_ns",
                     "dispatch_scope_generation", "dispatch_actor_generation",
                     "dispatch_exchange_generation", "dispatch_sequence" -> Primitive.INT;
                case "dispatch_receipt_valid" -> new Function(
                        List.of(Primitive.STRING, Primitive.STRING, Primitive.STRING, Primitive.INT),
                        Primitive.BOOL);
                case "completion" -> new Named("Future", List.of(Primitive.INT));
                case "set_route" -> new Function(List.of(Primitive.STRING, Primitive.INT, Primitive.INT), Primitive.VOID);
                case "add_param" -> new Function(List.of(Primitive.STRING, Primitive.STRING), Primitive.VOID);
                case "param_size" -> new Function(List.of(Primitive.STRING), Primitive.INT);
                case "param_at" -> new Function(List.of(Primitive.STRING, Primitive.INT), Primitive.STRING);
                case "path_size" -> Primitive.INT;
                case "path_at" -> new Function(List.of(Primitive.INT), Primitive.STRING);
                case "header", "query", "param", "cookie" -> new Function(List.of(Primitive.STRING), Primitive.STRING);
                case "set_header" -> new Function(List.of(Primitive.STRING, Primitive.STRING), Primitive.VOID);
                case "read_chunk" -> new Function(List.of(Primitive.INT), new Named("Future", List.of(new ListType(Primitive.INT))));
                case "write_bytes" -> new Function(List.of(new ListType(Primitive.INT)), voidFuture);
                case "respond_bytes" -> new Function(List.of(Primitive.INT, Primitive.STRING, new ListType(Primitive.INT)), voidFuture);
                case "body_text" -> new Function(List.of(), new Named("Future", List.of(Primitive.STRING)));
                case "respond" -> new Function(List.of(Primitive.INT, Primitive.STRING, Primitive.STRING), voidFuture);
                case "respond_response" -> new Function(List.of(new Named("HttpResponse", List.of())), voidFuture);
                case "start" -> new Function(List.of(Primitive.INT, Primitive.STRING), voidFuture);
                case "write" -> new Function(List.of(Primitive.STRING), voidFuture);
                case "finish" -> new Function(List.of(), voidFuture);
                case "abort" -> new Function(List.of(), Primitive.VOID);
                case "move_to" -> new Function(List.of(Unknown.INSTANCE), Primitive.STRING);
                default -> throw new IllegalArgumentException("unknown HTTP exchange member " + name);
            };
            default -> null;
        };
    }

    private Type memberType(Ast.MemberExpr member, Env env, Set<String> generics, Type self) {
        return memberType(member, env, generics, self, false);
    }

    private Type memberType(
            Ast.MemberExpr member,
            Env env,
            Set<String> generics,
            Type self,
            boolean writing) {
        Type rawReceiver;
        if (member.receiver() instanceof Ast.NameExpr name && env.lookup(name.name()) != null) {
            Env.Binding binding = env.lookup(name.name());
            if (!writing && binding.isUninitialized(member.member())) {
                throw new IllegalArgumentException(
                        "explicit struct field '" + member.member()
                                + "' is read before initialization on '" + name.name() + "'");
            }
            rawReceiver = binding.type();
        } else {
            rawReceiver = typeOf(member.receiver(), env, generics, self);
        }
        Type receiver = receiverDispatchType(
                unwrapMutexGuard(deref(rawReceiver)));
        if (writing && receiver instanceof Record record && record.readOnly()) {
            throw new IllegalArgumentException(
                    "cannot mutate a read-only structural record value");
        }
        if (receiver instanceof Record record) {
            Type result = record.members().get(member.member());
            if (result == null) throw new IllegalArgumentException("unknown structural member '" + member.member() + "'");
            return result;
        }
        if (receiver instanceof Named named) {
            Ast.ClassDecl klass = findClass(named.name());
            if (klass != null) {
                ResolvedField field = findFieldTarget(klass, named, member.member(), new LinkedHashSet<>());
                if (field != null) {
                    requireClassMemberVisible(
                            field.field().visibility(), field.owner(), "field", field.field().name());
                    if (writing && field.field().bindingKind() != Ast.BindingKind.LET) {
                        // Preserve the pre-existing constructor assignment path
                        // for fields declared without an initializer. A field
                        // initialized in its declaration is NEVER writable
                        // through that exception (including new 'final' fields).
                        boolean initializingInConstructor =
                                currentConstructorOwner == klass
                                && field.field().initializer() == null
                                && member.receiver() instanceof Ast.NameExpr root
                                && root.name().equals("self");
                        if (!initializingInConstructor) {
                            throw new IllegalArgumentException(
                                    (strictAttoEquality ? "E_IMMUTABLE: " : "")
                                            + "field '" + field.owner().name() + "." + field.field().name()
                                            + "' is immutable/final; cannot reassign fixed class field");
                        }
                        // A single syntactic write may execute repeatedly at a loop backedge.
                        // Until constructor CFG initialization is checked, do not admit it.
                        if (loopDepth > 0 || repeatedConstructorExpressionDepth > 0) {
                            throw new IllegalArgumentException(
                                    "field '" + field.owner().name() + "." + field.field().name()
                                            + "' is immutable/final; constructor initialization in a loop body requires a single-execution proof");
                        }
                        if (constructorFixedFieldWrites == null
                                || !constructorFixedFieldWrites.add(field.field().name())) {
                            throw new IllegalArgumentException(
                                    "field '" + field.owner().name() + "." + field.field().name()
                                            + "' is immutable/final; constructor must initialize it at most once");
                        }
                    }
                    Type pattern = classFieldType(field.owner(), field.field());
                    return substituteGenerics(pattern, classGenericBindings(field.owner(), field.ownerType()));
                }
            }
        }
        throw new IllegalArgumentException("assignment target '" + member.member() + "' is not a mutable data field");
    }

    /** True when the type is or contains a Future (through generic arguments). */
    private static boolean containsFutureType(Type type) {
        if (!(type instanceof Named named)) return false;
        if (named.name().equals("Future")) return true;
        for (Type argument : named.arguments()) {
            if (containsFutureType(argument)) return true;
        }
        return false;
    }

    private void validateAsyncBoundaryType(
            Type type,
            boolean returnPosition,
            String where) {
        if (returnPosition && type == Primitive.VOID) return;
        // A typed channel handle is an Ores-owned synchronized transport, not
        // an actor/mailbox capability. Async tasks may receive the handle when
        // its payload is concrete, owned and task-safe. Actor boundaries retain
        // their stricter rule and continue to reject Channel<T> entirely.
        if (type instanceof Named named && named.name().equals("Channel")
                && named.arguments().size() == 1
                && isSendSafe(named.arguments().getFirst(), new LinkedHashSet<>(), Map.of())) {
            return;
        }
        if (type == Primitive.VOID
                || !isSendSafe(type, new LinkedHashSet<>(), Map.of())) {
            throw new IllegalArgumentException(
                    where + " must be concrete owned task-safe data; borrows, futures, mutexes, functions, actor values, host capabilities, and unresolved generics cannot cross an async task boundary");
        }
    }

    private void validateActorCallableBoundaryType(
            Type type,
            Ast.ActorKind actorKind,
            boolean returnPosition,
            String where) {
        if (returnPosition && type == Primitive.VOID) return;
        if (type == Primitive.VOID) {
            throw new IllegalArgumentException(where + " cannot be void");
        }
        if (type == Unknown.INSTANCE || type instanceof Generic || type instanceof SelfType
                || type instanceof Borrow || type instanceof Function || type instanceof ClassNamespace) {
            throw new IllegalArgumentException(
                    where + " must be a concrete owned/sendable data type; borrows, functions, and unresolved types cannot cross an actor boundary");
        }
        if (type instanceof Primitive || type instanceof StringLiteral) return;
        if (type instanceof ListType list) {
            validateActorCallableBoundaryType(list.element(), actorKind, false, where + " element");
            return;
        }
        if (type instanceof Tuple tuple) {
            for (int i = 0; i < tuple.elements().size(); i++) {
                validateActorCallableBoundaryType(tuple.elements().get(i), actorKind, false, where + " tuple element " + i);
            }
            return;
        }
        if (type instanceof Union union) {
            for (Type option : union.options()) {
                validateActorCallableBoundaryType(option, actorKind, false, where + " union member");
            }
            return;
        }
        if (type instanceof Record record) {
            for (Map.Entry<String, Type> member : record.members().entrySet()) {
                validateActorCallableBoundaryType(member.getValue(), actorKind, false, where + " field '" + member.getKey() + "'");
            }
            return;
        }
        if (!(type instanceof Named named)) {
            throw new IllegalArgumentException(where + " is not actor-boundary sendable: " + type);
        }
        if (named.name().equals("Map")) {
            throw new IllegalArgumentException(
                    where + " cannot transfer affine Map<K,V> through actor mail in V1");
        }

        if (named.name().equals("UdpSocket") || named.name().equals("UdpPacket")
                || named.name().equals("TcpConnection") || named.name().equals("HttpExchange") || named.name().equals("HttpServer") || named.name().equals("HttpHandler") || named.name().equals("HttpResponse") || named.name().equals("HttpResponseDraft")
                || named.name().equals("HttpClientResponse") || named.name().equals("HttpClientBody")
                || named.name().equals("Box") || named.name().equals("Arc")
                || named.name().equals("Weak") || named.name().equals("Rc")
                || named.name().equals("RefCell") || named.name().equals("RwLock")
                || named.name().equals("Mutex") || named.name().equals("MutexGuard") || named.name().equals("Future")
                || named.name().equals("Atomic") || named.name().equals("AtomicCompareExchange")
                || named.name().equals("ActorStream") || named.name().equals("StreamOperator")
                || named.name().equals("ActorGroup") || named.name().equals("Topic")
                || named.name().equals("Subscription")
                || Set.of("BoundedQueue", "QueueTicket", "QueuePush", "QueuePop").contains(named.name())
                || named.name().equals("Channel") || named.name().equals("SelectCase")
                || named.name().equals("SelectSet") || named.name().equals("SelectPlan")
                || named.name().equals("DynamicSelectPlan")
                || named.name().equals("SelectResult")
                || named.name().equals("Iterator") || named.name().equals("AsyncIterator")) {
            throw new IllegalArgumentException(
                    where + " cannot use " + named.name()
                            + " across an actor boundary; actor communication uses ActorRef/mailbox transport");
        }
        if (named.name().equals("ActorRef")) {
            actorClassForRef(named);
            return;
        }
        if (named.name().equals("SharedMutex")) {
            if (actorKind == Ast.ActorKind.PRIVATE || actorKind == Ast.ActorKind.UNTRUSTED) {
                throw new IllegalArgumentException(
                        where + " cannot use SharedMutex<T> with isoactor/private actors");
            }
            if (named.arguments().size() != 1
                    || !isSharedMutexPayloadSafe(named.arguments().getFirst(), new LinkedHashSet<>(), Map.of())) {
                throw new IllegalArgumentException(
                        where + " requires SharedMutex<T> to contain shared-safe owned data");
            }
            return;
        }

        for (Type argument : named.arguments()) {
            validateActorCallableBoundaryType(argument, actorKind, false, where + " type argument");
        }

        // A declared enum is not an opaque runtime capability. Only closed
        // families with exact immutable scalar payloads are candidates for
        // trusted local transport; check every case, even inactive cases.
        if (nominalEnums != null && named.arguments().isEmpty()) {
            NominalEnumRegistry.EnumType enumeration =
                    nominalEnums.enums().get(named.name());
            if (enumeration == null) {
                NominalEnumRegistry.Case variant = nominalEnums.caseOrNull(named.name());
                if (variant != null) enumeration = nominalEnums.requireEnum(variant.owner());
            }
            if (enumeration != null) {
                if (!isLocalScalarEnumFamily(enumeration)) {
                    throw new IllegalArgumentException(
                            "ACTOR_ADT_PAYLOAD_TRANSPORT_UNSUPPORTED: " + where
                                    + " cannot use non-scalar enum family '" + enumeration.name()
                                    + "' across an actor boundary until its transport is verified");
                }
                // Untrusted inbound transport rejects even nominal enum
                // symbols, pending authenticated schema/capability import.
                if (actorKind == Ast.ActorKind.UNTRUSTED) {
                    throw new IllegalArgumentException(
                            "ACTOR_ADT_UNTRUSTED_TRANSPORT_UNSUPPORTED: " + where
                                    + " cannot use enum '" + enumeration.name()
                                    + "' across an untrusted actor boundary");
                }
                return;
            }
        }

        // Built-in sum/container values are data-only when their arguments pass.
        if (named.name().equals("Option") || named.name().equals("Result")
                || named.name().equals("OptionUnwrapError")) {
            return;
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null) {
            // Runtime capability types (for example ActorId/ActorRef) are
            // validated again by transport. Do not silently admit known
            // mutable/suspending primitives above, but avoid rejecting opaque
            // capability types solely because they have no source class body.
            return;
        }
        if (klass.actorKind() != Ast.ActorKind.NONE) {
            throw new IllegalArgumentException(
                    where + " cannot transport an actor instance by value; pass an actor capability/reference");
        }

        /*
         * Ordinary class instances are mutable identity-bearing objects. The
         * runtime transport deliberately rejects OresObject/unknown host
         * objects instead of sharing their identity or inventing an implicit
         * deep copy. Keep the compiler aligned with that fail-closed runtime
         * rule. A future explicit serializer/copy trait may opt a class in;
         * until then actor mail/output must use data-only records/tuples/lists,
         * scalars or explicit capabilities.
         */
        throw new IllegalArgumentException(
                where + " cannot transport class instance '" + klass.name()
                        + "' by value; actor boundaries require data-only values "
                        + "or an explicit serialization/copy contract");
    }

    /** The initial guest transport slice uses exactly the same immutable
     * payload domain as runtime NominalEnumValue, not a structural guess.
     * Explicit built-in spellings only; aliases, generics and wrappers wait
     * for their independently checked transfer profiles.
     */
    private static boolean isLocalScalarEnumFamily(NominalEnumRegistry.EnumType enumeration) {
        return enumeration.cases().stream().allMatch(variant -> {
            Ast.TypeRef payload = variant.payload();
            return payload == null || (!payload.isBorrow() && !payload.inferArguments()
                    && payload.arguments().isEmpty()
                    && Set.of("int", "bool", "String", "string").contains(payload.name()));
        });
    }

    private boolean isSharedMutexPayloadSafe(
            Type type,
            Set<Ast.ClassDecl> seen,
            Map<String, Type> genericBindings) {
        if (type == Unknown.INSTANCE || type instanceof SelfType
                || type instanceof Borrow || type instanceof Function
                || type instanceof ClassNamespace) {
            return false;
        }
        if (type instanceof Primitive primitive) {
            return primitive != Primitive.VOID;
        }
        if (type instanceof StringLiteral) return true;
        if (type instanceof Generic generic) {
            Type bound = genericBindings.get(generic.name());
            return bound != null
                    && bound != type
                    && isSharedMutexPayloadSafe(
                            bound, seen, genericBindings);
        }
        if (type instanceof ListType list) {
            return isSharedMutexPayloadSafe(
                    list.element(), seen, genericBindings);
        }
        if (type instanceof Union union) {
            for (Type option : union.options()) {
                if (!isSharedMutexPayloadSafe(
                        option, seen, genericBindings)) {
                    return false;
                }
            }
            return true;
        }
        if (type instanceof Tuple tuple) {
            for (Type element : tuple.elements()) {
                if (!isSharedMutexPayloadSafe(
                        element, seen, genericBindings)) {
                    return false;
                }
            }
            return true;
        }
        if (type instanceof Record record) {
            for (Type member : record.members().values()) {
                if (!isSharedMutexPayloadSafe(
                        member, seen, genericBindings)) {
                    return false;
                }
            }
            return true;
        }
        if (!(type instanceof Named named)) return false;

        if (named.arguments().isEmpty() && nominalEnums != null) {
            NominalEnumRegistry.EnumType enumeration =
                    nominalEnums.enums().get(named.name());
            if (enumeration != null) {
                return enumeration.cases().stream().allMatch(
                        variant -> variant.payload() == null
                                || isSharedMutexPayloadSafe(
                                        resolve(variant.payload(), Set.of(), null),
                                        seen,
                                        genericBindings));
            }
            NominalEnumRegistry.Case enumCase =
                    nominalEnums.caseOrNull(named.name());
            if (enumCase != null) {
                return enumCase.payload() == null
                        || isSharedMutexPayloadSafe(
                                resolve(enumCase.payload(), Set.of(), null),
                                seen,
                                genericBindings);
            }
        }

        // This is storage-admission policy, not another auto trait. Keep
        // runtime-domain capabilities out of SharedMutex payloads even when
        // some of them are independently Send.
        if (Set.of(
                "Box", "Arc", "Weak", "Rc", "RefCell", "RwLock",
                "Mutex", "MutexGuard", "SharedMutex",
                "Future", "Iterator", "AsyncIterator", "ActorStream", "StreamOperator",
                "Channel", "BoundedQueue", "QueueTicket", "QueuePush", "QueuePop", "SelectCase", "SelectSet", "SelectPlan",
                "DynamicSelectPlan", "SelectResult")
                .contains(named.name())) {
            return false;
        }
        if (named.name().equals("OptionUnwrapError")) {
            return named.arguments().isEmpty();
        }
        if (named.name().equals("Option")
                || named.name().equals("IteratorResult")) {
            return named.arguments().size() == 1
                    && isSharedMutexPayloadSafe(
                            named.arguments().getFirst(),
                            seen,
                            genericBindings);
        }
        if (named.name().equals("Result")) {
            return named.arguments().size() == 2
                    && isSharedMutexPayloadSafe(
                            named.arguments().get(0),
                            seen,
                            genericBindings)
                    && isSharedMutexPayloadSafe(
                            named.arguments().get(1),
                            seen,
                            genericBindings);
        }

        for (Type argument : named.arguments()) {
            if (!isSharedMutexPayloadSafe(
                    argument, seen, genericBindings)) {
                return false;
            }
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE) {
            return false;
        }
        if (!seen.add(klass)) return true;

        try {
            Map<String, Type> classBindings = new HashMap<>(genericBindings);
            if (named.arguments().size()
                    != klass.genericParameters().size()) {
                return false;
            }
            for (int i = 0; i < klass.genericParameters().size(); i++) {
                classBindings.put(
                        klass.genericParameters().get(i),
                        resolveSharedGeneric(
                                named.arguments().get(i),
                                genericBindings));
            }

            Type nominal = nominalClassType(klass);
            Set<String> classGenerics =
                    Set.copyOf(klass.genericParameters());

            for (Ast.FieldDecl field : klass.fields()) {
                Type fieldType = resolveSharedGeneric(
                        resolve(
                                field.type(),
                                classGenerics,
                                nominal),
                        classBindings);
                if (!isSharedMutexPayloadSafe(
                        fieldType, seen, classBindings)) {
                    return false;
                }
            }

            for (Ast.TypeRef parentRef : klass.parents()) {
                if (parentRef.name().equals("Object")
                        || parentRef.name().equals("List")) {
                    continue;
                }
                Type parentType = resolveSharedGeneric(
                        resolve(
                                parentRef,
                                classGenerics,
                                nominal),
                        classBindings);
                if (!isSharedMutexPayloadSafe(
                        parentType, seen, classBindings)) {
                    return false;
                }
            }

            return true;
        } finally {
            seen.remove(klass);
        }
    }

    private boolean isSendSafe(
            Type type,
            Set<Ast.ClassDecl> seen,
            Map<String, Type> genericBindings) {
        return inferBoundaryAutoTraits(type, seen, genericBindings).send();
    }

    private AutoTraitRules.Capabilities inferBoundaryAutoTraits(
            Type type,
            Set<Ast.ClassDecl> seen,
            Map<String, Type> genericBindings) {
        if (type instanceof Generic generic) {
            Type bound = genericBindings.get(generic.name());
            if (bound == null || bound == type) {
                return new AutoTraitRules.Capabilities(false, false, false);
            }
            return inferBoundaryAutoTraits(bound, seen, genericBindings);
        }

        // Privileged native UDP handles are never task/actor Send just
        // because a guest declares an unrelated nominal class with the same
        // spelling. Packet snapshots stay non-transferable until their ABI
        // and ownership semantics have a separate compiler-backed proof.
        if (type instanceof Named nativeUdp
                && (nativeUdp.name().equals("UdpSocket")
                    || nativeUdp.name().equals("UdpPacket"))) {
            return new AutoTraitRules.Capabilities(false, false, false);
        }
        java.util.Optional<AutoTraitRules.Capabilities> builtin =
                TypeAutoTraits.inferBuiltin(
                        type,
                        nested -> inferBoundaryAutoTraits(
                                nested, seen, genericBindings));
        if (builtin.isPresent()) return builtin.get();

        if (!(type instanceof Named named)) {
            return new AutoTraitRules.Capabilities(false, false, false);
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE) {
            return new AutoTraitRules.Capabilities(false, false, false);
        }

        // A recursive nominal edge does not introduce a new unsafe capability
        // by itself; the outer traversal still checks every concrete field.
        if (!seen.add(klass)) {
            return new AutoTraitRules.Capabilities(true, false, false);
        }

        try {
            if (named.arguments().size() != klass.genericParameters().size()) {
                return new AutoTraitRules.Capabilities(false, false, false);
            }

            Map<String, Type> classBindings = new HashMap<>(genericBindings);
            for (int i = 0; i < klass.genericParameters().size(); i++) {
                classBindings.put(
                        klass.genericParameters().get(i),
                        resolveSharedGeneric(
                                named.arguments().get(i),
                                genericBindings));
            }

            Type nominal = nominalClassType(klass);
            Set<String> classGenerics = Set.copyOf(klass.genericParameters());
            boolean send = true;

            for (Ast.FieldDecl field : klass.fields()) {
                Type fieldType = resolveSharedGeneric(
                        resolve(field.type(), classGenerics, nominal),
                        classBindings);
                if (!inferBoundaryAutoTraits(
                        fieldType, seen, classBindings).send()) {
                    send = false;
                    break;
                }
            }

            if (send) {
                for (Ast.TypeRef parentRef : klass.parents()) {
                    if (parentRef.name().equals("Object")
                            || parentRef.name().equals("List")) {
                        continue;
                    }
                    Type parentType = resolveSharedGeneric(
                            resolve(parentRef, classGenerics, nominal),
                            classBindings);
                    if (!inferBoundaryAutoTraits(
                            parentType, seen, classBindings).send()) {
                        send = false;
                        break;
                    }
                }
            }

            // Ordinary nominal class identity is movable between task domains
            // when its graph is Send, but it is not implicitly Sync/Share.
            return new AutoTraitRules.Capabilities(send, false, false);
        } finally {
            seen.remove(klass);
        }
    }

    private Type typeOfCondition(Ast.Expr expr, Env env, Set<String> generics, Type self) {
        if (expr instanceof Ast.BinaryExpr binary && binary.operator().equals("&&")) {
            requireAssignable(typeOfCondition(binary.left(), env, generics, self), Primitive.BOOL, "logical operand");
            Env rightEnv = new Env(env);
            defineConditionBindings(binary.left(), rightEnv, env, generics, self);
            requireAssignable(typeOfCondition(binary.right(), rightEnv, generics, self), Primitive.BOOL, "logical operand");
            return Primitive.BOOL;
        }
        return typeOf(expr, env, generics, self);
    }

    private void defineConditionBindings(
            Ast.Expr condition, Env destination, Env sourceEnv, Set<String> generics, Type self) {
        if (condition instanceof Ast.TypeTestExpr test && test.binding() == null
                && test.value() instanceof Ast.NameExpr) {
            narrowSubjectName(test.value(),
                    new Ast.TypePattern(test.targetType(), null), destination, generics, self);
            return;
        }
        if (condition instanceof Ast.TypeTestExpr test && test.binding() != null) {
            Type source = deref(typeOf(test.value(), sourceEnv, generics, self));
            Type target = deref(resolve(test.targetType(), generics, self));
            if (!typesMayOverlap(source, target)) {
                throw new IllegalArgumentException("impossible type refinement: " + source + " cannot be " + target);
            }
            destination.define(
                    test.binding(),
                    overlayReadonlyCapabilities(source, target),
                    Ast.BindingKind.VAL);
            return;
        }
        if (condition instanceof Ast.PatternTestExpr test) {
            Type subject = deref(typeOf(test.value(), sourceEnv, generics, self));
            checkPattern(test.pattern(), subject, destination, generics, self);
            return;
        }
        if (condition instanceof Ast.BinaryExpr binary && binary.operator().equals("&&")) {
            defineConditionBindings(binary.left(), destination, sourceEnv, generics, self);
            defineConditionBindings(binary.right(), destination, destination, generics, self);
        }
    }

    /**
     * A positive binder-less type test on a plain local name (`on is int`,
     * `x is int && ...`) narrows that name to the tested type inside the arm
     * or the guarded conjunction. The narrowed binding is read-only.
     */
    private void narrowSubjectName(
            Ast.Expr subjectExpr, Ast.Pattern pattern, Env armEnv, Set<String> generics, Type self) {
        if (!(subjectExpr instanceof Ast.NameExpr name)) return;
        if (!(pattern instanceof Ast.TypePattern typed) || typed.binding() != null
                || typed.type().isComplement()) return;
        if (armEnv.bindings.containsKey(name.name())) return;
        Type target = deref(resolve(typed.type(), generics, self));
        armEnv.define(name.name(), target, Ast.BindingKind.VAL);
    }

    private void checkMatch(
            Ast.MatchStmt matched,
            Type subject,
            Env env,
            Set<String> generics,
            Type expectedReturn,
            Type self) {
        List<Ast.MatchArm> arms = matched.arms();
        for (int i = 0; i < arms.size(); i++) {
            Ast.MatchArm arm = arms.get(i);

            // Multiple earlier arms may collectively cover the domain even
            // when no single arm subsumes this one (e.g. true, false, then _).
            // Guards do not count toward unconditional reachability.
            if (i > 0 && patternsProvablyExhaustive(
                    arms.subList(0, i).stream()
                            .filter(previous -> previous.guard() == null)
                            .map(Ast.MatchArm::pattern)
                            .toList(),
                    subject, generics, self, 0)) {
                throw new IllegalArgumentException(
                        "unreachable match arm " + (i + 1)
                                + ": earlier arms already exhaust " + subject);
            }

            Env armEnv = new Env(env);
            checkPattern(arm.pattern(), subject, armEnv, generics, self);
            narrowSubjectName(matched.subject(), arm.pattern(), armEnv, generics, self);
            if (arm.guard() != null) {
                requireAssignable(typeOfCondition(arm.guard(), armEnv, generics, self), Primitive.BOOL, "match guard");
            }
            checkBlock(arm.body(), armEnv, generics, expectedReturn, self);

            // Match is ordered. Overlap is valid, but an earlier unguarded arm
            // that completely contains a later pattern makes that arm dead.
            for (int j = 0; j < i; j++) {
                Ast.MatchArm previous = arms.get(j);
                if (previous.guard() != null) continue;
                if (patternSubsumes(previous.pattern(), arm.pattern(), subject, generics, self)) {
                    throw new IllegalArgumentException(
                            "unreachable match arm " + (i + 1)
                                    + ": earlier arm " + (j + 1)
                                    + " already matches every value accepted by it");
                }
            }
        }

        if (!matchProvablyExhaustive(arms, subject, generics, self)) {
            throw new IllegalArgumentException(
                    "non-exhaustive match for " + subject
                            + "; add an unguarded 'on _ -> { ... }' arm or cover every provable case");
        }
    }

    /**
     * Coverage/reachability for MatchExpr after each arm has already been
     * type-checked in its own isolated environment. This routine is pure with
     * respect to expression flow: it never re-types guards or executes body
     * checks, so definite-initialization state cannot leak between arms.
     */
    private void checkValueMatchCoverage(
            List<Ast.MatchValueArm> arms,
            Type subject,
            Set<String> generics,
            Type self,
            boolean first) {
        // Ordinary match is a proof-checked partition. A final, unguarded
        // wildcard, default or binding arm is the fallback and never counts as an overlapping explicit
        // pattern. 'match first' explicitly chooses ordered priority and may
        // overlap; both still require exhaustive coverage.
        if (!first) {
            int explicitEnd = arms.size();
            Ast.MatchValueArm last = arms.getLast();
            if (last.guard() == null && (last.pattern() instanceof Ast.WildcardPattern
                    || last.pattern() instanceof Ast.BindingPattern)) {
                // An unguarded final binding (on x -> ...) is irrefutable: it is the
                // catch-all fallback exactly like `_ ->` and `default ->`.
                explicitEnd--;
            }
            for (int i = 0; i < explicitEnd; i++) {
                Ast.MatchValueArm arm = arms.get(i);
                for (int j = 0; j < i; j++) {
                    Ast.MatchValueArm previous = arms.get(j);
                    boolean patternDisjoint = patternsProvablyDisjoint(
                            previous.pattern(), arm.pattern(), subject, generics, self);
                    boolean guardDisjoint = previous.guard() != null && arm.guard() != null
                            && guardsProvablyDisjoint(previous.guard(), arm.guard());
                    boolean literalExcluded = literalExcludedByGuard(previous, arm)
                            || literalExcludedByGuard(arm, previous);
                    // Refinement then fallback (an earlier guarded arm, a later unguarded
                    // arm) is resolved by source order. Two overlapping unguarded arms,
                    // or two overlapping guarded arms, still need 'match first'.
                    boolean guardedOrder = previous.guard() != null && arm.guard() == null;
                    // A literal before a nominal type pattern is an ordered
                    // specialization, regardless of whether its type arm used 'on is'.
                    // Keep the general disjointness and dead-arm checks intact.
                    boolean literalSpecialization = previous.pattern() instanceof Ast.LiteralPattern
                            && arm.pattern() instanceof Ast.TypePattern typed
                            && !typed.type().isComplement();
                    if (!patternDisjoint && !guardDisjoint && !literalExcluded && !guardedOrder
                            && !literalSpecialization) {
                        throw new IllegalArgumentException(
                                "ordinary match requires provably disjoint explicit patterns "
                                        + (j + 1) + " and " + (i + 1)
                                        + "; use 'match first' for ordered overlap");
                    }
                }
            }
        }
        for (int i = 0; i < arms.size(); i++) {
            Ast.MatchValueArm arm = arms.get(i);

            if (i > 0 && patternsProvablyExhaustive(
                    arms.subList(0, i).stream()
                            .filter(previous -> previous.guard() == null)
                            .map(Ast.MatchValueArm::pattern)
                            .toList(),
                    subject, generics, self, 0)) {
                throw new IllegalArgumentException(
                        "unreachable match arm " + (i + 1)
                                + ": earlier arms already exhaust " + subject);
            }

            for (int j = 0; j < i; j++) {
                Ast.MatchValueArm previous = arms.get(j);
                if (previous.guard() != null) continue;
                if (patternSubsumes(
                        previous.pattern(), arm.pattern(),
                        subject, generics, self)) {
                    throw new IllegalArgumentException(
                            "unreachable match arm " + (i + 1)
                                    + ": earlier arm " + (j + 1)
                                    + " already matches every value accepted by it");
                }
            }
        }

        List<Ast.Pattern> unguarded = arms.stream()
                .filter(arm -> arm.guard() == null)
                .map(Ast.MatchValueArm::pattern)
                .toList();
        if (!patternsProvablyExhaustive(
                unguarded, subject, generics, self, 0)) {
            throw new IllegalArgumentException(
                    "non-exhaustive match for " + subject
                            + "; add an unguarded 'on _' arm or cover every provable case");
        }
    }

    private void checkPattern(
            Ast.Pattern pattern, Type subject, Env bindings, Set<String> generics, Type self) {
        if (pattern instanceof Ast.WildcardPattern) return;
        if (pattern instanceof Ast.BindingPattern binding) {
            bindings.define(binding.name(), subject, Ast.BindingKind.VAL);
            return;
        }
        if (pattern instanceof Ast.SequencePattern sequence) {
            if (!isBuiltinBytes(subject)) {
                throw new IllegalArgumentException(
                        "bytes[]/bits[] patterns require a built-in immutable Bytes subject, got " + subject);
            }
            // The AST revalidates ranges, duplicate bindings and arity even if
            // a generated producer bypasses the source lexer.
            for (Ast.SequenceElement element : sequence.elements()) {
                if (element.binding() != null && !element.binding().equals("_")) {
                    bindings.define(element.binding(),
                            sequence.unit() == Ast.SequenceUnit.BYTE
                                    ? Primitive.INT : Primitive.BOOL, Ast.BindingKind.VAL);
                }
            }
            if (sequence.tail() != null && !sequence.tail().equals("_")) {
                // The current evaluator cannot yet guarantee destruction of
                // a copied suffix on guard failure, and a borrowed suffix
                // requires a fully checked lifetime across matches/await.
                // Reject both byte and bit names rather than leaking a
                // partially constructed Bytes or creating unsafe BitView.
                throw new IllegalArgumentException(
                        "named byte/bit tail requires checked ByteView/BitView "
                                + "lifetime and guard-failure cleanup lowering");
            }
            return;
        }
        if (pattern instanceof Ast.LiteralPattern literal) {
            Type literalType = typeOf(new Ast.LiteralExpr(literal.value()), bindings, generics, self);
            // Historical numeric match uses exact cross-width runtime equality,
            // not numeric assignment or a lossy conversion. Strict source mode
            // retains its separate admission fence.
            boolean legacyMixedNumeric = !strictAttoEquality
                    && (literalType == Primitive.INT && subject == Primitive.FLOAT
                        || literalType == Primitive.FLOAT && subject == Primitive.INT);
            if (!legacyMixedNumeric && !assignable(literalType, subject) && !assignable(subject, literalType)) {
                throw new IllegalArgumentException("literal pattern type " + literalType + " is incompatible with " + subject);
            }
            return;
        }
        if (pattern instanceof Ast.TypePattern typed) {
            requireRuntimeReifiableType(typed.type(), "type pattern");
            requireKnownRuntimePatternTarget(typed.type(), new LinkedHashSet<>());
            if (typed.type().isComplement()) {
                Type excluded = deref(resolve(typed.type().complementedType(), generics, self));
                if (runtimeValueTypeCovered(subject, excluded, 0)) {
                    throw new IllegalArgumentException(
                            "unreachable negative type pattern: " + subject + " is contained in " + excluded);
                }
                if (typed.binding() != null) {
                    // A negative test does not prove a concrete positive
                    // nominal type; retain the subject's static capabilities.
                    bindings.define(typed.binding(), subject, Ast.BindingKind.VAL);
                }
                return;
            }
            Type target = deref(resolve(typed.type(), generics, self));
            if (!typesMayOverlap(subject, target)) {
                throw new IllegalArgumentException("unreachable type pattern: " + subject + " cannot be " + target);
            }
            if (typed.binding() != null) {
                bindings.define(
                        typed.binding(),
                        overlayReadonlyCapabilities(subject, target),
                        Ast.BindingKind.VAL);
            }
            return;
        }
        if (pattern instanceof Ast.StructuralPattern structural) {
            Type resolvedTarget = deref(resolve(structural.target(), generics, self));
            Record targetShape = structuralPatternShape(
                    structural.target(), resolvedTarget, generics);
            if (!structuralPatternMayMatch(subject, targetShape)) {
                throw new IllegalArgumentException(
                        "unreachable structural pattern: " + subject
                                + " cannot satisfy " + structural.target());
            }
            if (structural.binding() != null) {
                // Structural pattern matching proves shape only, NEVER
                // mutable field authority. Keep the current-main structural
                // CONTRACT kind, including public method slots, rather than
                // exposing the nominal subject or a writable record alias.
                Type bindingType = new Record(
                        targetShape.members(), true, AggregateKind.CONTRACT);
                bindingType = overlayReadonlyCapabilities(subject, bindingType);
                bindings.define(structural.binding(), bindingType, Ast.BindingKind.VAL);
            }
            return;
        }
        if (pattern instanceof Ast.RecordPattern fields) {
            if (!(subject instanceof Record record)
                    || record.kind() == AggregateKind.CONTRACT
                    || record.kind() == AggregateKind.STRUCT && !fields.structural()) {
                throw new IllegalArgumentException(
                        "record field pattern requires a checked readonly record or explicit "
                                + "'structural' projection of a concrete struct; "
                                + "nominal classes and actor state remain sealed");
            }
            for (Ast.RecordFieldPattern field : fields.fields()) {
                Type fieldType = record.members().get(field.name());
                if (fieldType == null) {
                    throw new IllegalArgumentException(
                            "record pattern field '" + field.name()
                                    + "' is not statically visible");
                }
                // Copyable scalar-only field projection prevents a match from
                // moving resources, manufacturing a loan, or reading sealed state.
                boolean safeScalar = fieldType == Primitive.INT
                        || fieldType == Primitive.BOOL
                        || fieldType == Primitive.STRING
                        || fieldType instanceof StringLiteral
                        || fieldType instanceof Named symbol
                        && symbol.name().equals("$builtin$Symbol")
                        && symbol.arguments().isEmpty();
                if (!safeScalar) {
                    throw new IllegalArgumentException(
                            "record pattern field '" + field.name()
                                    + "' is not a proven copyable scalar");
                }
                checkPattern(field.value(), fieldType, bindings, generics, self);
            }
            return;
        }
        if (pattern instanceof Ast.TuplePattern tuplePattern) {
            if (!(subject instanceof Tuple tuple) || tuple.kind() != TupleKind.TUPLE) {
                throw new IllegalArgumentException(
                        "tuple pattern requires a Tuple value, got " + subject
                                + "; List/Array patterns are intentionally unsupported");
            }
            if (tuple.elements().size() != tuplePattern.elements().size()) {
                throw new IllegalArgumentException(
                        "tuple pattern arity " + tuplePattern.elements().size()
                                + " does not match tuple arity " + tuple.elements().size());
            }
            for (int i = 0; i < tuplePattern.elements().size(); i++) {
                checkPattern(
                        tuplePattern.elements().get(i),
                        tuple.elements().get(i),
                        bindings,
                        generics,
                        self);
            }
            return;
        }
        if (pattern instanceof Ast.ConstructorPattern constructor) {
            if (!(subject instanceof Named named)) {
                throw new IllegalArgumentException("constructor pattern " + constructor.constructor() + " requires a sum/constructor type, got " + subject);
            }
            NominalEnumRegistry.Case enumCase =
                    nominalEnums == null ? null
                            : nominalEnums.caseOrNull(constructor.constructor());
            if (enumCase != null) {
                if (!named.arguments().isEmpty()
                        || !named.name().equals(enumCase.owner())) {
                    throw new IllegalArgumentException(
                            "enum case " + enumCase.qualifiedName()
                                    + " does not belong to match subject " + subject);
                }
                List<Type> enumArgs = enumCase.payload() == null
                        ? List.of()
                        : List.of(resolve(enumCase.payload(), generics, self));
                if (enumArgs.size() != constructor.arguments().size()) {
                    throw new IllegalArgumentException(
                            "constructor pattern " + enumCase.qualifiedName()
                                    + " expects " + enumArgs.size()
                                    + " argument(s), got "
                                    + constructor.arguments().size());
                }
                for (int i = 0; i < enumArgs.size(); i++) {
                    checkPattern(
                            constructor.arguments().get(i),
                            enumArgs.get(i),
                            bindings,
                            generics,
                            self);
                }
                return;
            }
            List<Type> args = switch (constructor.constructor()) {
                case "Some" -> named.name().equals("Option") && named.arguments().size() == 1
                        ? List.of(named.arguments().getFirst()) : null;
                case "None" -> named.name().equals("Option") && named.arguments().size() == 1
                        ? List.of() : null;
                case "Ok" -> named.name().equals("Result") && named.arguments().size() == 2
                        ? (named.arguments().get(0) == Primitive.VOID
                                ? List.of() : List.of(named.arguments().get(0)))
                        : null;
                case "Err" -> named.name().equals("Result") && named.arguments().size() == 2
                        ? List.of(named.arguments().get(1)) : null;
                case "Accepted" -> named.name().equals("TryWriteResult") && named.arguments().size() == 1
                        ? List.of() : null;
                case "Full", "Closed" -> named.name().equals("TryWriteResult") && named.arguments().size() == 1
                        ? List.of(named.arguments().getFirst()) : null;
                default -> null;
            };
            if (args == null) {
                throw new IllegalArgumentException("constructor " + constructor.constructor() + " is not valid for " + subject);
            }
            if (args.size() != constructor.arguments().size()) {
                throw new IllegalArgumentException("constructor pattern " + constructor.constructor()
                        + " expects " + args.size() + " argument(s), got " + constructor.arguments().size());
            }
            for (int i = 0; i < args.size(); i++) {
                checkPattern(constructor.arguments().get(i), args.get(i), bindings, generics, self);
            }
            return;
        }
        throw new IllegalArgumentException("unsupported pattern " + pattern);
    }

    private Record structuralPatternShape(
            Ast.TypeRef sourceTarget,
            Type resolvedTarget,
            Set<String> generics) {
        if (resolvedTarget instanceof Record record) {
            if (record.kind() == AggregateKind.STRUCT) {
                throw new IllegalArgumentException(
                        "structural pattern target must be a structural record, interface, or trait; concrete struct shapes require exact type matching");
            }
            // 'structural { ... }' is a contract view. Converting only the
            // pattern target keeps ordinary RECORD and STRUCT values distinct.
            if (record.kind() == AggregateKind.RECORD) {
                return new Record(record.members(), true, AggregateKind.CONTRACT);
            }
            return record;
        }
        if (!(resolvedTarget instanceof Named named)) {
            throw new IllegalArgumentException(
                    "structural pattern target must be an inline record shape or named interface/trait, got "
                            + sourceTarget);
        }

        Ast.ClassDecl klass = findClass(named.name());
        if (klass != null) {
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "actor identity cannot be used as a structural match target: " + sourceTarget);
            }
            if (klass.genericParameters().size() != named.arguments().size()) {
                throw new IllegalArgumentException(
                        "structural pattern target '" + sourceTarget + "' has invalid generic arity");
            }
            Type specialized = substituteGenerics(
                    publicClassShape(klass, new LinkedHashSet<>()),
                    classGenericBindings(klass, named));
            if (!(specialized instanceof Record record)) {
                throw new IllegalStateException("structural class shape did not remain a record");
            }
            return record;
        }

        Ast.InterfaceDecl iface = findInterface(named.name());
        if (iface == null || iface.moduleContract()) {
            throw new IllegalArgumentException(
                    "structural pattern target '" + sourceTarget
                            + "' must name a class/interface/trait value contract, not a module contract");
        }
        if (iface.genericParameters().size() != named.arguments().size()) {
            throw new IllegalArgumentException(
                    "structural pattern target '" + sourceTarget + "' has invalid generic arity");
        }

        Record raw = interfaceShape(
                iface,
                Set.copyOf(iface.genericParameters()),
                new LinkedHashSet<>());
        Type specialized = substituteGenerics(
                raw,
                genericBindings(
                        iface.genericParameters(),
                        named.arguments(),
                        "structural pattern " + iface.name()));
        if (!(specialized instanceof Record record)) {
            throw new IllegalStateException("structural interface shape did not remain a record");
        }
        return record;
    }

    private boolean structuralPatternMayMatch(Type subject, Record targetShape) {
        if (subject == Unknown.INSTANCE || subject instanceof Generic) return true;
        if (subject instanceof Union union) {
            return union.options().stream()
                    .anyMatch(option -> structuralPatternMayMatch(option, targetShape));
        }
        if (subject instanceof SelfType selfType) {
            return structuralPatternMayMatch(selfType.bound(), targetShape);
        }
        if (subject instanceof Record sourceRecord) {
            return assignable(sourceRecord,
                    new Record(targetShape.members(), true, AggregateKind.CONTRACT));
        }
        if (subject instanceof Named named) {
            Ast.ClassDecl klass = findClass(named.name());
            if (klass != null) {
                // Open nominal classes may have a runtime subtype with a wider
                // public shape. Actors are the exception: structural erasure is
                // forbidden for the entire actor hierarchy.
                return klass.actorKind() == Ast.ActorKind.NONE;
            }
            Ast.InterfaceDecl iface = findInterface(named.name());
            if (iface != null && !iface.moduleContract()) return true;
        }
        return false;
    }

    /**
     * Keep static literal subsumption consistent with valueEquals in the
     * evaluator. In particular, do not collapse large integral literals to
     * double: 2^53+1 is not equal to the rounded float 2^53.
     */
    private boolean literalPatternRuntimeEquals(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            // Keep static arm reachability aligned with guest ADT payload equality.
            return NumericValueEquality.equals(a, b);
        }
        return java.util.Objects.equals(left, right);
    }

    private boolean patternSubsumes(
            Ast.Pattern earlier,
            Ast.Pattern later,
            Type subject,
            Set<String> generics,
            Type self) {
        if (earlier instanceof Ast.WildcardPattern || earlier instanceof Ast.BindingPattern) return true;
        if (later instanceof Ast.WildcardPattern || later instanceof Ast.BindingPattern) return false;

        if (earlier instanceof Ast.LiteralPattern a && later instanceof Ast.LiteralPattern b) {
            // Runtime patterns use numeric value equality, not Java boxed
            // identity: 1 and 1.0 match the same input. A second literal
            // representing the same runtime value is unreachable.
            return literalPatternRuntimeEquals(a.value(), b.value());
        }

        if (earlier instanceof Ast.TypePattern a && later instanceof Ast.TypePattern b) {
            Type earlierType = deref(resolve(a.type(), generics, self));
            Type laterType = deref(resolve(b.type(), generics, self));
            return runtimeValueTypeCovered(laterType, earlierType, 0);
        }
        if (earlier instanceof Ast.TypePattern a && later instanceof Ast.LiteralPattern b) {
            Type earlierType = deref(resolve(a.type(), generics, self));
            Type literalType = typeOf(new Ast.LiteralExpr(b.value()), new Env(null), generics, self);
            return runtimeValueTypeCovered(literalType, earlierType, 0);
        }

        if (earlier instanceof Ast.StructuralPattern a && later instanceof Ast.StructuralPattern b) {
            Type ar = deref(resolve(a.target(), generics, self));
            Type br = deref(resolve(b.target(), generics, self));
            Record earlierShape = structuralPatternShape(a.target(), ar, generics);
            Record laterShape = structuralPatternShape(b.target(), br, generics);
            return runtimeRecordShapeCovered(laterShape, earlierShape);
        }
        if (earlier instanceof Ast.StructuralPattern a && later instanceof Ast.TypePattern b) {
            Type ar = deref(resolve(a.target(), generics, self));
            Record earlierShape = structuralPatternShape(a.target(), ar, generics);
            Type laterType = deref(resolve(b.type(), generics, self));
            return laterType instanceof Record laterRecord
                    && runtimeRecordShapeCovered(laterRecord, earlierShape);
        }

        if (earlier instanceof Ast.TuplePattern a && later instanceof Ast.TuplePattern b) {
            if (!(subject instanceof Tuple tuple)
                    || tuple.kind() != TupleKind.TUPLE
                    || a.elements().size() != b.elements().size()
                    || a.elements().size() != tuple.elements().size()) return false;
            for (int i = 0; i < a.elements().size(); i++) {
                if (!patternSubsumes(
                        a.elements().get(i),
                        b.elements().get(i),
                        tuple.elements().get(i),
                        generics,
                        self)) return false;
            }
            return true;
        }

        if (earlier instanceof Ast.ConstructorPattern a && later instanceof Ast.ConstructorPattern b) {
            if (!a.constructor().equals(b.constructor())
                    || a.arguments().size() != b.arguments().size()) return false;
            NominalEnumRegistry.Case enumCase = nominalEnums == null ? null
                    : nominalEnums.caseOrNull(a.constructor());
            if (enumCase != null && enumConstructorCoversPayload(a, enumCase, generics, self)) {
                return true;
            }
            for (int i = 0; i < a.arguments().size(); i++) {
                if (!patternSubsumes(
                        a.arguments().get(i),
                        b.arguments().get(i),
                        Unknown.INSTANCE,
                        generics,
                        self)) return false;
            }
            return true;
        }
        return false;
    }

    private boolean patternsProvablyDisjoint(
            Ast.Pattern left, Ast.Pattern right, Type subject, Set<String> generics, Type self) {
        if (left instanceof Ast.WildcardPattern || right instanceof Ast.WildcardPattern
                || left instanceof Ast.BindingPattern || right instanceof Ast.BindingPattern) return false;
        if (left instanceof Ast.RecordPattern a && right instanceof Ast.RecordPattern b
                && subject instanceof Record record) {
            // A single provably disjoint shared field is sufficient to prove
            // these two record patterns cannot both match the same value.
            for (Ast.RecordFieldPattern x : a.fields()) {
                for (Ast.RecordFieldPattern y : b.fields()) {
                    if (!x.name().equals(y.name())) continue;
                    Type fieldType = record.members().get(x.name());
                    if (fieldType != null && patternsProvablyDisjoint(
                            x.value(), y.value(), fieldType, generics, self)) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (left instanceof Ast.LiteralPattern a && right instanceof Ast.LiteralPattern b) {
            // Do not certify 1 and 1.0 as disjoint: runtime equality
            // intentionally permits equal values across numeric types.
            return !literalPatternRuntimeEquals(a.value(), b.value());
        }
        if (left instanceof Ast.ConstructorPattern a && right instanceof Ast.ConstructorPattern b) {
            if (!a.constructor().equals(b.constructor())) {
                if ((a.constructor().equals("Some") && b.constructor().equals("None"))
                        || (a.constructor().equals("None") && b.constructor().equals("Some"))
                        || (a.constructor().equals("Ok") && b.constructor().equals("Err"))
                        || (a.constructor().equals("Err") && b.constructor().equals("Ok"))
                        || (java.util.Set.of("Accepted", "Full", "Closed").contains(a.constructor())
                            && java.util.Set.of("Accepted", "Full", "Closed").contains(b.constructor()))) return true;
                if (nominalEnums != null) {
                    NominalEnumRegistry.Case leftCase =
                            nominalEnums.caseOrNull(a.constructor());
                    NominalEnumRegistry.Case rightCase =
                            nominalEnums.caseOrNull(b.constructor());
                    if (leftCase != null
                            && rightCase != null
                            && leftCase.owner().equals(rightCase.owner())) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (left instanceof Ast.TypePattern a && right instanceof Ast.TypePattern b) {
            Type at = deref(resolve(a.type(), generics, self));
            Type bt = deref(resolve(b.type(), generics, self));
            return !typesMayOverlap(at, bt);
        }
        return false;
    }

    /**
     * An unguarded integer literal arm is disjoint from a guarded binding arm
     * `on n when n OP k` (OP one of > >= < <= == !=, k an integer literal)
     * when the literal provably fails that guard.
     */
    private static boolean literalExcludedByGuard(Ast.MatchValueArm literalArm, Ast.MatchValueArm guardedArm) {
        if (literalArm.guard() != null || guardedArm.guard() == null) return false;
        if (!(literalArm.pattern() instanceof Ast.LiteralPattern literal)
                || !(literal.value() instanceof Long value)) return false;
        String bound = guardedArm.pattern() instanceof Ast.BindingPattern binding ? binding.name()
                : guardedArm.pattern() instanceof Ast.TypePattern typed ? typed.binding() : null;
        if (bound == null || !(guardedArm.guard() instanceof Ast.BinaryExpr comparison)) return false;
        Long limit;
        String op = comparison.operator();
        if (comparison.left() instanceof Ast.NameExpr name && name.name().equals(bound)
                && comparison.right() instanceof Ast.LiteralExpr k && k.value() instanceof Long l) {
            limit = l;
        } else {
            return false;
        }
        boolean satisfied = switch (op) {
            case ">" -> value > limit;
            case ">=" -> value >= limit;
            case "<" -> value < limit;
            case "<=" -> value <= limit;
            case "eq", "==" -> value.longValue() == limit.longValue();
            case "neq", "!=" -> value.longValue() != limit.longValue();
            default -> true;
        };
        return !satisfied;
    }

    private boolean guardsProvablyDisjoint(Ast.Expr left, Ast.Expr right) {
        GuardRange a = guardRange(left);
        GuardRange b = guardRange(right);
        if (a == null || b == null || !a.variable().equals(b.variable())) return false;
        return a.max() < b.min() || b.max() < a.min()
                || (a.max() == b.min() && (!a.maxInclusive() || !b.minInclusive()))
                || (b.max() == a.min() && (!b.maxInclusive() || !a.minInclusive()));
    }

    private GuardRange guardRange(Ast.Expr guard) {
        if (!(guard instanceof Ast.BinaryExpr binary)
                || !(binary.left() instanceof Ast.NameExpr name)
                || !(binary.right() instanceof Ast.LiteralExpr literal)
                || !(literal.value() instanceof Number number)) return null;
        double v = number.doubleValue();
        return switch (binary.operator()) {
            case "<" -> new GuardRange(name.name(), Double.NEGATIVE_INFINITY, false, v, false);
            case "<=" -> new GuardRange(name.name(), Double.NEGATIVE_INFINITY, false, v, true);
            case ">" -> new GuardRange(name.name(), v, false, Double.POSITIVE_INFINITY, false);
            case ">=" -> new GuardRange(name.name(), v, true, Double.POSITIVE_INFINITY, false);
            case "eq", "==" -> new GuardRange(name.name(), v, true, v, true);
            default -> null;
        };
    }

    private record GuardRange(
            String variable, double min, boolean minInclusive, double max, boolean maxInclusive) { }

    private boolean isFallbackArm(Ast.MatchArm arm) {
        return arm.guard() == null
                && (arm.pattern() instanceof Ast.WildcardPattern
                    || arm.pattern() instanceof Ast.BindingPattern);
    }

    private boolean matchProvablyExhaustive(
            List<Ast.MatchArm> arms, Type subject, Set<String> generics, Type self) {
        // A constructor name does not cover its entire variant when the
        // payload pattern is refutable: Some(0) + None leaves Some(1).
        // Guards never contribute to an exhaustiveness proof.
        List<Ast.Pattern> unguarded = arms.stream()
                .filter(arm -> arm.guard() == null)
                .map(Ast.MatchArm::pattern)
                .toList();
        return patternsProvablyExhaustive(unguarded, subject, generics, self, 0);
    }

    private boolean patternsProvablyExhaustive(
            List<Ast.Pattern> patterns,
            Type subject,
            Set<String> generics,
            Type self,
            int depth) {
        // Recursive user-defined types must not exhaust the checker stack.
        // A failed proof is a compile-time rejection, never runtime coverage.
        if (depth >= 32) return false;
        for (Ast.Pattern pattern : patterns) {
            if (patternCoversType(pattern, subject, generics, self)) return true;
        }
        // Every runtime value either satisfies a reifiable type predicate or
        // its exact complement. The caller filtered guarded arms already.
        // Matching TypeRef identities here avoids unsound subtype guesses.
        for (Ast.Pattern a : patterns) {
            if (!(a instanceof Ast.TypePattern positive) || positive.type().isComplement()) continue;
            for (Ast.Pattern b : patterns) {
                if (b instanceof Ast.TypePattern negative
                        && negative.type().isComplement()
                        && negative.type().complementedType().equals(positive.type())) {
                    return true;
                }
            }
        }

        if (subject instanceof Named enumSubject
                && enumSubject.arguments().isEmpty()
                && nominalEnums != null
                && nominalEnums.enums().containsKey(enumSubject.name())) {
            NominalEnumRegistry.EnumType enumeration =
                    nominalEnums.requireEnum(enumSubject.name());
            return enumeration.cases().stream().allMatch(enumCase ->
                    patterns.stream().anyMatch(pattern ->
                            pattern instanceof Ast.ConstructorPattern constructor
                                    && constructor.constructor().equals(enumCase.qualifiedName())
                                    && enumConstructorCoversPayload(
                                            constructor,
                                            enumCase,
                                            generics,
                                            self)));
        }

        // Finite unions are exhaustively covered when every alternative is
        // completely covered by at least one unguarded arm.
        if (subject instanceof Union union) {
            return union.options().stream().allMatch(option ->
                    patternsProvablyExhaustive(patterns, option, generics, self, depth + 1));
        }

        if (subject == Primitive.BOOL) {
            boolean yes = false, no = false;
            for (Ast.Pattern pattern : patterns) {
                if (pattern instanceof Ast.LiteralPattern literal) {
                    if (Boolean.TRUE.equals(literal.value())) yes = true;
                    if (Boolean.FALSE.equals(literal.value())) no = true;
                }
            }
            return yes && no;
        }

        if (subject instanceof Named named
                && named.name().equals("Option") && named.arguments().size() == 1) {
            boolean none = false;
            List<Ast.Pattern> somePayloads = new ArrayList<>();
            for (Ast.Pattern pattern : patterns) {
                if (!(pattern instanceof Ast.ConstructorPattern ctor)) continue;
                if (ctor.constructor().equals("None") && ctor.arguments().isEmpty()) none = true;
                if (ctor.constructor().equals("Some") && ctor.arguments().size() == 1) {
                    somePayloads.add(ctor.arguments().getFirst());
                }
            }
            return none && patternsProvablyExhaustive(
                    somePayloads, named.arguments().getFirst(), generics, self, depth + 1);
        }

        if (subject instanceof Named named
                && named.name().equals("Result") && named.arguments().size() == 2) {
            List<Ast.Pattern> okPayloads = new ArrayList<>();
            List<Ast.Pattern> errPayloads = new ArrayList<>();
            boolean unitOk = false;
            for (Ast.Pattern pattern : patterns) {
                if (!(pattern instanceof Ast.ConstructorPattern ctor)) continue;
                if (ctor.constructor().equals("Ok") && ctor.arguments().isEmpty()
                        && named.arguments().get(0) == Primitive.VOID) unitOk = true;
                if (ctor.arguments().size() != 1) continue;
                if (ctor.constructor().equals("Ok")) okPayloads.add(ctor.arguments().getFirst());
                if (ctor.constructor().equals("Err")) errPayloads.add(ctor.arguments().getFirst());
            }
            return (named.arguments().get(0) == Primitive.VOID ? unitOk : patternsProvablyExhaustive(
                    okPayloads, named.arguments().get(0), generics, self, depth + 1))
                    && patternsProvablyExhaustive(
                            errPayloads, named.arguments().get(1), generics, self, depth + 1);
        }

        if (subject instanceof Named named
                && named.name().equals("TryWriteResult") && named.arguments().size() == 1) {
            boolean accepted = false;
            List<Ast.Pattern> fullPayloads = new ArrayList<>();
            List<Ast.Pattern> closedPayloads = new ArrayList<>();
            for (Ast.Pattern pattern : patterns) {
                if (!(pattern instanceof Ast.ConstructorPattern ctor)) continue;
                if (ctor.constructor().equals("Accepted") && ctor.arguments().isEmpty()) {
                    accepted = true;
                }
                if (ctor.arguments().size() != 1) continue;
                if (ctor.constructor().equals("Full")) fullPayloads.add(ctor.arguments().getFirst());
                if (ctor.constructor().equals("Closed")) closedPayloads.add(ctor.arguments().getFirst());
            }
            Type payload = named.arguments().getFirst();
            return accepted
                    && patternsProvablyExhaustive(fullPayloads, payload, generics, self, depth + 1)
                    && patternsProvablyExhaustive(closedPayloads, payload, generics, self, depth + 1);
        }

        // Open/infinite domains require an irrefutable pattern. More elaborate
        // coverage proofs (e.g. multiple partially covering tuple rows) can
        // be added without weakening this soundness boundary.
        return false;
    }

    private boolean enumConstructorCoversPayload(
            Ast.ConstructorPattern constructor,
            NominalEnumRegistry.Case enumCase,
            Set<String> generics,
            Type self) {
        if (enumCase.payload() == null) {
            return constructor.arguments().isEmpty();
        }
        if (constructor.arguments().size() != 1) return false;
        Type payload = resolve(enumCase.payload(), generics, self);
        if (constructor.arguments().getFirst() instanceof Ast.RecordPattern fields
                && payload instanceof Record record && record.kind() == AggregateKind.RECORD
                && !fields.structural()) {
            // Only irrefutable, statically visible scalar captures cover a case.
            // Literal, nested, hidden and move-only fields cannot prove coverage.
            return fields.fields().stream().allMatch(field -> {
                Type type = record.members().get(field.name());
                boolean copyScalar = type == Primitive.INT || type == Primitive.BOOL
                        || type == Primitive.STRING || type instanceof StringLiteral
                        || type instanceof Named symbol && symbol.name().equals("$builtin$Symbol")
                        && symbol.arguments().isEmpty();
                return copyScalar && (field.value() instanceof Ast.BindingPattern
                        || field.value() instanceof Ast.WildcardPattern);
            });
        }
        return patternCoversType(
                constructor.arguments().getFirst(),
                payload,
                generics,
                self);
    }

    private boolean patternCoversType(
            Ast.Pattern pattern,
            Type subject,
            Set<String> generics,
            Type self) {
        if (pattern instanceof Ast.WildcardPattern || pattern instanceof Ast.BindingPattern) {
            return true;
        }
        // Unknown/generic subjects cannot be exhausted by a particular
        // nominal or structural type pattern. Assignment compatibility with
        // Unknown is deliberately permissive, but coverage must not be.
        if (subject == Unknown.INSTANCE || subject instanceof Generic) return false;
        // A union is completely covered only if each runtime alternative is
        // covered. Assignability alone is unsafe here: int can widen to float,
        // but an int runtime value does not satisfy an 'is float' pattern.
        if (subject instanceof Union union) {
            return union.options().stream().allMatch(option ->
                    patternCoversType(pattern, option, generics, self));
        }
        if (pattern instanceof Ast.TypePattern typed) {
            // A negative type test is not an irrefutable positive coverage proof.
            // The checker handles complementary T / !T partitions separately.
            if (typed.type().isComplement()) return false;
            Type target = deref(resolve(typed.type(), generics, self));
            // Assignment compatibility is not runtime membership. In
            // particular, numeric conversions and structural compatibility
            // must not make a nominal Error/interface pattern exhaustive.
            // Use the same conservative runtime relation as arm subsumption.
            return runtimeValueTypeCovered(subject, target, 0);
        }
        if (pattern instanceof Ast.StructuralPattern structural) {
            Type resolved = deref(resolve(structural.target(), generics, self));
            Record shape = structuralPatternShape(structural.target(), resolved, generics);
            // Runtime structural patterns check every field with oresTypeMatches,
            // not assignability. int -> float widening (including nested
            // record fields) must never prove structural coverage.
            return subject instanceof Record record
                    && runtimeRecordShapeCovered(record, shape);
        }
        if (pattern instanceof Ast.TuplePattern tuplePattern
                && subject instanceof Tuple tuple
                && tuple.kind() == TupleKind.TUPLE
                && tuple.elements().size() == tuplePattern.elements().size()) {
            for (int i = 0; i < tuple.elements().size(); i++) {
                if (!patternCoversType(
                        tuplePattern.elements().get(i),
                        tuple.elements().get(i),
                        generics,
                        self)) return false;
            }
            return true;
        }
        if (pattern instanceof Ast.LiteralPattern literal
                && subject instanceof StringLiteral stringLiteral
                && literal.value() instanceof String value) {
            return stringLiteral.value().equals(value);
        }
        return false;
    }

    private boolean runtimeRecordShapeCovered(Record source, Record target) {
        return runtimeRecordShapeCovered(source, target, 0);
    }

    private boolean runtimeRecordShapeCovered(Record source, Record target, int depth) {
        if (depth >= 32) return false;
        if (!aggregateKindsCompatible(source.kind(), target.kind())) return false;
        if (target.kind() == AggregateKind.STRUCT
                && source.members().size() != target.members().size()) return false;
        for (Map.Entry<String, Type> required : target.members().entrySet()) {
            Type actual = source.members().get(required.getKey());
            if (actual == null || !runtimeValueTypeCovered(actual, required.getValue(), depth + 1)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Sufficient (not necessary) condition that every runtime value of source
     * matches the target field type test. This is intentionally stricter than
     * assignment compatibility; unknown, generic and callable field shapes
     * require a fallback unless a future verified runtime descriptor proves
     * otherwise.
     */
    private boolean runtimeValueTypeCovered(Type source, Type target, int depth) {
        if (depth >= 32) return false;
        if (source == Unknown.INSTANCE || target == Unknown.INSTANCE
                || source instanceof Generic || target instanceof Generic) return false;
        if (source instanceof Union union) {
            return union.options().stream().allMatch(option -> runtimeValueTypeCovered(option, target, depth + 1));
        }
        if (target instanceof Union union) {
            return union.options().stream().anyMatch(option -> runtimeValueTypeCovered(source, option, depth + 1));
        }
        if (source instanceof Primitive left && target instanceof Primitive right) {
            if (left == Primitive.VOID || left == Primitive.NULL
                    || right == Primitive.VOID || right == Primitive.NULL) return false;
            return left == right
                    || (left == Primitive.FLOAT && right == Primitive.DECIMAL)
                    || (left == Primitive.DECIMAL && right == Primitive.FLOAT);
        }
        if (source instanceof StringLiteral && target == Primitive.STRING) return true;
        if (source instanceof Record left && target instanceof Record right) {
            return runtimeRecordShapeCovered(left, right, depth + 1);
        }
        if (source instanceof Tuple left && target instanceof Tuple right) {
            if (left.kind() != TupleKind.TUPLE || right.kind() != TupleKind.TUPLE
                    || left.elements().size() != right.elements().size()) return false;
            for (int i = 0; i < left.elements().size(); i++) {
                if (!runtimeValueTypeCovered(left.elements().get(i), right.elements().get(i), depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        // Runtime List/Array and Option/Result tests currently erase element
        // parameters. Reified generic payload predicates are not assumed.
        if (source instanceof ListType && target instanceof ListType) return true;
        if (source instanceof Named left && target instanceof Named right) {
            if (left.name().equals(right.name())) return true;
            // A proven nominal subtype is also a runtime subtype; unrelated
            // nominal values cannot be certified from structural assignability.
            if (findClass(left.name()) != null && (findClass(right.name()) != null
                    || findInterface(right.name()) != null)) {
                return assignable(source, target);
            }
        }
        return false;
    }

    /**
     * Runtime-domain intersection, deliberately stricter than assignment
     * compatibility. Numeric widening (int -> float) is not a runtime type
     * identity relation, while open nominal types may share a future/common
     * subtype and therefore cannot be declared disjoint without a proof.
     */
    private static boolean isAnyTop(Type t) {
        return t instanceof Named n && n.arguments().isEmpty() && n.name().equals("Any");
    }

    private static boolean isNumericErrorName(String name) {
        return name.equals("ArithmeticOverflowError") || name.equals("DivisionByZeroError");
    }

    private boolean typesMayOverlap(Type a, Type b) {
        if (a == Unknown.INSTANCE || b == Unknown.INSTANCE
                || a instanceof Generic || b instanceof Generic) return true;
        // Any is the open top type: every runtime type test may succeed.
        if (isAnyTop(a) || isAnyTop(b)) return true;
        if (a instanceof Union union) return union.options().stream().anyMatch(option -> typesMayOverlap(option, b));
        if (b instanceof Union union) return union.options().stream().anyMatch(option -> typesMayOverlap(a, option));

        if (a instanceof StringLiteral && (b instanceof StringLiteral || b == Primitive.STRING)) return true;
        if (b instanceof StringLiteral && (a instanceof StringLiteral || a == Primitive.STRING)) return true;

        if (a instanceof Primitive ap && b instanceof Primitive bp) {
            if (ap == bp) return true;
            // FLOAT and DECIMAL currently share the same runtime scalar domain.
            return (ap == Primitive.FLOAT && bp == Primitive.DECIMAL)
                    || (ap == Primitive.DECIMAL && bp == Primitive.FLOAT);
        }

        if (a instanceof Named an && b instanceof Named bn) {
            if (checkedI64Arithmetic && an.arguments().isEmpty() && bn.arguments().isEmpty()
                    && ((an.name().equals("Error") && isNumericErrorName(bn.name()))
                        || (bn.name().equals("Error") && isNumericErrorName(an.name())))) return true;
            boolean aNominal = findClass(an.name()) != null || findInterface(an.name()) != null;
            boolean bNominal = findClass(bn.name()) != null || findInterface(bn.name()) != null;
            if (aNominal && bNominal) {
                // Oreslang permits interface composition and multiple class
                // parents. Without sealed/final proof metadata, unrelated open
                // nominal types are not safely disjoint.
                return true;
            }
            if (aNominal != bNominal) return false;
            return an.name().equals(bn.name());
        }

        if (a instanceof ListType && b instanceof ListType) return true;
        if (a instanceof Tuple at && b instanceof Tuple bt) {
            if (at.kind() != bt.kind()) return false;
            if (at.elements().size() != bt.elements().size()) return false;
            for (int i = 0; i < at.elements().size(); i++) {
                if (!typesMayOverlap(at.elements().get(i), bt.elements().get(i))) return false;
            }
            return true;
        }
        if (a instanceof Record ar && b instanceof Record br) {
            return aggregateKindsCompatible(ar.kind(), br.kind());
        }
        return a.equals(b);
    }

    /**
     * Exhaustiveness may use T and !T as a logical partition only if T has
     * a concrete runtime predicate. Unknown nominal names and unreified
     * aliases cannot silently become a predicate that always returns false.
     */
    private void requireKnownRuntimePatternTarget(Ast.TypeRef ref, Set<String> aliases) {
        if (ref.isComplement()) {
            requireKnownRuntimePatternTarget(ref.complementedType(), aliases);
            return;
        }
        if (ref.isUnion()) {
            for (Ast.TypeRef member : ref.arguments()) {
                requireKnownRuntimePatternTarget(member, aliases);
            }
            return;
        }
        String name = ref.name();
        if (Set.of(
                "int", "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "uint", "bigint",
                "float", "f32", "f64", "decimal", "bool", "Bool", "string", "String",
                "Symbol", "complex", "complex64", "complex128",
                "Option", "Result", "Array", "List", "Generator", "Iterator",
                "AsyncGenerator", "AsyncIterator", "IteratorResult").contains(name)
                || findClass(name) != null || findInterface(name) != null) {
            return;
        }
        Ast.TypeAliasDecl alias = findTypeAlias(name);
        if (alias != null && alias.genericParameters().isEmpty()) {
            if (!aliases.add(name)) {
                throw new IllegalArgumentException("cyclic type alias in runtime pattern '" + name + "'");
            }
            try {
                requireRuntimeReifiableType(alias.target(), "type pattern alias");
                requireKnownRuntimePatternTarget(alias.target(), aliases);
            } finally {
                aliases.remove(name);
            }
            return;
        }
        throw new IllegalArgumentException(
                "type pattern '" + name + "' has no known runtime identity; "
                        + "declare/import a reifiable nominal type or use a supported scalar");
    }

    private void requireRuntimeReifiableType(Ast.TypeRef ref, String operator) {
        if (ref == null) throw new IllegalArgumentException(operator + " requires a runtime-reifiable type");
        if (ref.isComplement()) {
            requireRuntimeReifiableType(ref.complementedType(), operator);
            return;
        }
        if (ref.isUnion()) {
            for (Ast.TypeRef option : ref.arguments()) requireRuntimeReifiableType(option, operator);
            return;
        }
        if (ref.isBorrow() || ref.isTupleType() || ref.isRecordType() || ref.isStringLiteral()
                || ref.name().equals("$infer$") || ref.name().equals("self")
                || ref.name().equals("Fnc") || ref.name().equals("Function")) {
            throw new IllegalArgumentException(
                    operator + " requires a nominal/runtime-reifiable type; use 'matches' for structural patterns");
        }
        if (ref.inferArguments() || !ref.arguments().isEmpty()) {
            throw new IllegalArgumentException(
                    operator + " cannot test parameterized type '" + ref
                            + "' until generic runtime type arguments are reified; match constructors/structure instead");
        }
    }

    private Type resolveSharedGeneric(Type type, Map<String, Type> bindings) {
        if (type instanceof Generic generic) {
            Type bound = bindings.get(generic.name());
            return bound == null || bound == type ? type : resolveSharedGeneric(bound, bindings);
        }
        if (type instanceof Named named) {
            return new Named(named.name(), named.arguments().stream()
                    .map(argument -> resolveSharedGeneric(argument, bindings)).toList());
        }
        if (type instanceof ListType list) return new ListType(resolveSharedGeneric(list.element(), bindings));
        if (type instanceof Tuple tuple) {
            return new Tuple(tuple.elements().stream().map(element -> resolveSharedGeneric(element, bindings)).toList(), tuple.kind());
        }
        if (type instanceof Union union) {
            return Types.unionOf(union.options().stream()
                    .map(option -> resolveSharedGeneric(option, bindings))
                    .toList());
        }
        if (type instanceof Types.Not not) {
            return Types.notOf(resolveSharedGeneric(not.excluded(), bindings));
        }
        if (type instanceof Function fn) {
            return new Function(
                    fn.parameters().stream()
                            .map(parameter -> resolveSharedGeneric(parameter, bindings))
                            .toList(),
                    fn.mutableParameters(),
                    fn.async(),
                    resolveSharedGeneric(fn.result(), bindings),
                    mapFunctionEffects(fn.effects(), t -> resolveSharedGeneric(t, bindings)));
        }
        if (type instanceof Record record) {
            Map<String, Type> members = new LinkedHashMap<>();
            for (Map.Entry<String, Type> entry : record.members().entrySet()) {
                members.put(entry.getKey(), resolveSharedGeneric(entry.getValue(), bindings));
            }
            return new Record(members, record.readOnly(), record.kind());
        }
        return type;
    }

    private Type builtinFutureMember(Type receiver, String member) {
        if (!(receiver instanceof Named named)
                || !named.name().equals("Future")
                || named.arguments().size() != 1) {
            return null;
        }

        Type element = named.arguments().getFirst();
        Type unknownFuture = new Named("Future", List.of(Unknown.INSTANCE));
        return switch (member) {
            case "map" -> new Function(
                    List.of(new Function(List.of(element), Unknown.INSTANCE)),
                    unknownFuture);
            case "compose", "flatMap", "flat_map" -> new Function(
                    List.of(new Function(List.of(element), unknownFuture)),
                    unknownFuture);
            case "onSuccess" -> new Function(
                    List.of(new Function(List.of(element), Primitive.VOID)),
                    named);
            // Task-handle members. Valid only on a Future produced by a
            // `task { }` block; the runtime rejects borrowed producers.
            case "cancel" -> new Function(List.of(), Primitive.BOOL);
            case "cancel_with" -> new Function(
                    List.of(new Named("$builtin$Symbol", List.of())), Primitive.BOOL);
            case "is_cancel_requested" -> new Function(List.of(), Primitive.BOOL);
            case "cancel_after" -> new Function(List.of(Primitive.INT), Primitive.BOOL);
            case "get_done" -> new Function(
                    List.of(),
                    new Named("Future", List.of(new Named("$builtin$Symbol", List.of()))));
            case "flatten" -> {
                if (!(element instanceof Named inner)
                        || !inner.name().equals("Future")
                        || inner.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            "Future.flatten requires Future<Future<T>>, got " + named);
                }
                yield new Function(List.of(), element);
            }
            default -> null;
        };
    }

    /**
     * Unlike the old Unknown-returning synthetic Function descriptors, these
     * combinators must propagate the callback's *actual* return type. Otherwise
     * Option<int> can silently widen to Option<String> and Result.and_then
     * can change its error domain without a checked conversion.
     *
     * This v1 path requires a statically typed callable result. Lambdas whose
     * return type cannot be inferred are rejected, never treated as safe.
     */
    /**
     * Contextually type an inline pipe lambda from the sum payload, rather
     * than turning unannotated pipe parameters into Unknown or $infer$.
     * Only expression-bodied lambdas have an inferable return value in v1;
     * block-bodied callbacks require an explicitly typed named function.
     *
     * As for ordinary lambdas, checking the body must not leak definite
     * initialization into its surrounding lexical scope.
     */
    /**
     * An eager sum callback is not an async/suspending continuation.
     * Inspect nested expressions as well as the top level: a containing
     * async fnc must not implicitly authorize await or blocking channel
     * operations inside a callback typed as a synchronous Function.
     * Future expression variants fail closed until their effects are audited.
     */
    private static boolean hasSuspendingSumCallbackSyntax(Ast.Expr expr) {
        if (expr instanceof Ast.AwaitExpr || expr instanceof Ast.ChannelOpExpr
                || expr instanceof Ast.DynamicSelectExpr || expr instanceof Ast.SelectExpr) return true;
        if (expr instanceof Ast.LiteralExpr || expr instanceof Ast.NameExpr) return false;
        if (expr instanceof Ast.BinaryExpr binary)
            return hasSuspendingSumCallbackSyntax(binary.left())
                    || hasSuspendingSumCallbackSyntax(binary.right());
        if (expr instanceof Ast.UnaryExpr unary)
            return hasSuspendingSumCallbackSyntax(unary.operand());
        if (expr instanceof Ast.AssignExpr assignment)
            return hasSuspendingSumCallbackSyntax(assignment.target())
                    || hasSuspendingSumCallbackSyntax(assignment.value());
        if (expr instanceof Ast.ConditionalExpr conditional)
            return hasSuspendingSumCallbackSyntax(conditional.condition())
                    || hasSuspendingSumCallbackSyntax(conditional.whenTrue())
                    || hasSuspendingSumCallbackSyntax(conditional.whenFalse());
        if (expr instanceof Ast.MatchExpr match) {
            if (hasSuspendingSumCallbackSyntax(match.subject())) return true;
            for (Ast.MatchValueArm arm : match.arms()) {
                // Inline sum callbacks do not yet audit arbitrary statement
                // blocks. Fail closed instead of ignoring a block prefix.
                if (!arm.prefixStatements().isEmpty()) return true;
                if ((arm.guard() != null && hasSuspendingSumCallbackSyntax(arm.guard()))
                        || hasSuspendingSumCallbackSyntax(arm.value())) return true;
            }
            return false;
        }
        if (expr instanceof Ast.TypeTestExpr test)
            return hasSuspendingSumCallbackSyntax(test.value());
        if (expr instanceof Ast.PatternTestExpr test)
            return hasSuspendingSumCallbackSyntax(test.value());
        if (expr instanceof Ast.CastExpr cast)
            return hasSuspendingSumCallbackSyntax(cast.value());
        if (expr instanceof Ast.SpreadExpr spread)
            return hasSuspendingSumCallbackSyntax(spread.expression());
        if (expr instanceof Ast.NamedArgExpr named)
            return hasSuspendingSumCallbackSyntax(named.value());
        if (expr instanceof Ast.CallExpr call)
            return hasSuspendingSumCallbackSyntax(call.callee())
                    || call.arguments().stream().anyMatch(TypeChecker::hasSuspendingSumCallbackSyntax);
        if (expr instanceof Ast.RuntimeCallExpr runtime)
            return runtime.operation().equals("cooperate")
                    || runtime.operation().equals("yield")
                    || runtime.arguments().stream().anyMatch(TypeChecker::hasSuspendingSumCallbackSyntax);
        if (expr instanceof Ast.MemberExpr member)
            return hasSuspendingSumCallbackSyntax(member.receiver());
        if (expr instanceof Ast.IndexExpr index)
            return hasSuspendingSumCallbackSyntax(index.receiver())
                    || hasSuspendingSumCallbackSyntax(index.index());
        if (expr instanceof Ast.NewExpr created)
            return created.arguments().stream().anyMatch(TypeChecker::hasSuspendingSumCallbackSyntax);
        if (expr instanceof Ast.TrapExpr trap)
            return hasSuspendingSumCallbackSyntax(trap.expression());
        if (expr instanceof Ast.ListExpr list)
            return list.elements().stream().anyMatch(TypeChecker::hasSuspendingSumCallbackSyntax);
        if (expr instanceof Ast.TupleExpr tuple)
            return tuple.elements().stream().anyMatch(TypeChecker::hasSuspendingSumCallbackSyntax);
        if (expr instanceof Ast.ObjectExpr object)
            return object.fields().stream()
                    .anyMatch(field -> hasSuspendingSumCallbackSyntax(field.value()));
        if (expr instanceof Ast.LambdaExpr nested)
            return nested.expressionBody() == null
                    || hasSuspendingSumCallbackSyntax(nested.expressionBody());
        throw new IllegalArgumentException(
                "sum callback contains an unaudited expression form: " + expr.getClass().getSimpleName());
    }

    private Function inferSumLambda(
            Ast.LambdaExpr lambda, Type input, boolean zeroArg,
            Env parent, Set<String> generics, Type self, String operation) {
        int expected = zeroArg ? 0 : 1;
        if (lambda.parameters().size() != expected) {
            throw new IllegalArgumentException(
                    operation + " lambda expects " + expected + " parameter(s)");
        }
        if (lambda.expressionBody() == null) {
            throw new IllegalArgumentException(
                    operation + " block lambda result cannot be inferred safely");
        }
        if (hasSuspendingSumCallbackSyntax(lambda.expressionBody())) {
            throw new IllegalArgumentException(
                    operation + " inline callback cannot suspend or await");
        }

        boolean nonLexical = lambda.nonLexical() || parent.descendantsNonLexical();
        Env lambdaEnv = new Env(nonLexical ? null : parent, nonLexical, !nonLexical);
        List<Type> arguments = new ArrayList<>(expected);
        if (!zeroArg) {
            Ast.Param param = lambda.parameters().getFirst();
            if (param.mutable() || param.structural()) {
                throw new IllegalArgumentException(
                        operation + " lambda cannot mutate or erase its input capability");
            }
            Type declared = param.type().name().equals("$infer$")
                    ? input : resolveParam(param, generics, self);
            requireAssignable(input, declared, operation + " lambda parameter");
            requireAssignable(declared, input, operation + " lambda parameter");
            arguments.add(declared);
            lambdaEnv.define(param.name(), declared, Ast.BindingKind.VAL);
        }
        defineImplicitArguments(lambdaEnv, arguments);

        Ast.ClassDecl previousClass = currentClassOwner;
        Ast.ClassDecl previousConstructor = currentConstructorOwner;
        Map<Env.Binding, Set<String>> initialized = parent.initializationSnapshot();
        boolean previousMaySuspend = currentMaySuspend;
        if (nonLexical) currentClassOwner = null;
        currentConstructorOwner = null;
        currentMaySuspend = false;
        try {
            Type result = typeOf(lambda.expressionBody(), lambdaEnv, generics, self);
            return new Function(arguments, result);
        } finally {
            currentMaySuspend = previousMaySuspend;
            parent.restoreInitialization(initialized);
            currentClassOwner = previousClass;
            currentConstructorOwner = previousConstructor;
        }
    }

    private Type checkTypedSumCombinator(
            Ast.CallExpr call, Named sum, String operation,
            Env env, Set<String> generics, Type self) {
        final boolean option = sum.name().equals("Option");
        final String kind = option ? "Option" : "Result";
        final Type input = sum.arguments().getFirst();
        final Type error = option ? null : sum.arguments().get(1);
        final boolean noCallback = Set.of("transpose", "flatten", "ok").contains(operation);

        if (option) {
            if (!Set.of("map", "and_then", "or_else", "filter",
                        "ok_or_else", "unwrap_or_else", "ok_or", "transpose", "flatten")
                    .contains(operation)) {
                throw new IllegalArgumentException("unknown Option member '" + operation + "'");
            }
        } else if (!Set.of("map", "map_err", "and_then", "or_else",
                           "unwrap_or_else", "ok", "transpose", "flatten")
                .contains(operation)) {
            throw new IllegalArgumentException("unknown Result member '" + operation + "'");
        }
        if (call.typeArgumentsPresent()) {
            throw new IllegalArgumentException(kind + "." + operation
                    + " does not accept call-site type arguments");
        }
        if (call.arguments().size() != (noCallback ? 0 : 1)
                || (!noCallback && call.arguments().getFirst() instanceof Ast.SpreadExpr)) {
            throw new IllegalArgumentException(kind + "." + operation
                    + " expects " + (noCallback ? "no arguments"
                            : operation.equals("ok_or") ? "one eager error value" : "one callable"));
        }
        if (noCallback) {
            if (operation.equals("ok")) return new Named("Option", List.of(input));
            // An unbound None/Ok/Err constructor cannot become a published
            // nested ADT value type through transpose or flatten. Generic
            // type variables remain admissible; an erased Unknown value slot
            // does not. An Ok(v) literal's still-open error domain stays
            // admissible, as main's pipe suite requires for
            // Some(Ok(42)) |> Option.transpose(); Result.flatten separately
            // requires a concrete, identical E.
            Type nestedValue = input instanceof Named nestedInput
                    && !nestedInput.arguments().isEmpty()
                    ? nestedInput.arguments().getFirst() : input;
            if (containsUnknown(nestedValue)) {
                throw new IllegalArgumentException(kind + "." + operation
                        + " requires fully resolved nested ADT type arguments");
            }
            if (option) {
                if (operation.equals("flatten")) {
                    if (input instanceof Named inner && inner.name().equals("Option")
                            && inner.arguments().size() == 1) return input;
                    throw new IllegalArgumentException(
                            "Option.flatten requires Option<Option<T>>");
                }
                if (input instanceof Named inner && inner.name().equals("Result")
                        && inner.arguments().size() == 2) {
                    return new Named("Result", List.of(
                            new Named("Option", List.of(inner.arguments().getFirst())),
                            inner.arguments().get(1)));
                }
                throw new IllegalArgumentException(
                        "Option.transpose requires Option<Result<T,E>>");
            }
            if (operation.equals("transpose")) {
                if (input instanceof Named inner && inner.name().equals("Option")
                        && inner.arguments().size() == 1) {
                    return new Named("Option", List.of(new Named("Result",
                            List.of(inner.arguments().getFirst(), error))));
                }
                throw new IllegalArgumentException(
                        "Result.transpose requires Result<Option<T>,E>");
            }
            if (input instanceof Named inner && inner.name().equals("Result")
                    && inner.arguments().size() == 2
                    && inner.arguments().get(1).equals(error)
                    && !containsUnknown(error)) {
                return input;
            }
            throw new IllegalArgumentException(
                    "Result.flatten requires Result<Result<T,E>,E> with identical E");
        }

        if (operation.equals("ok_or")) {
            Type errorValue = typeOf(call.arguments().getFirst(), env, generics, self);
            if (errorValue instanceof StringLiteral) errorValue = Primitive.STRING;
            if (errorValue instanceof dev.oreslang.types.Types.BoolLiteral) errorValue = Primitive.BOOL;
            if (containsUnknown(errorValue)
                    || containsChannelBorrow(errorValue, new LinkedHashSet<>(), Map.of())) {
                throw new IllegalArgumentException("Option.ok_or requires a concrete owned error type");
            }
            return new Named("Result", List.of(input, errorValue));
        }
        final Type callbackInput = !option && (operation.equals("map_err")
                || operation.equals("or_else") || operation.equals("unwrap_or_else"))
                ? error : input;
        final boolean zeroArg = operation.equals("ok_or_else")
                || (option && (operation.equals("or_else")
                        || operation.equals("unwrap_or_else")));
        Ast.Expr callbackExpression = call.arguments().getFirst();
        Type callbackType = callbackExpression instanceof Ast.LambdaExpr lambda
                ? inferSumLambda(lambda, callbackInput, zeroArg, env, generics, self,
                        kind + "." + operation)
                : typeOf(callbackExpression, env, generics, self);
        if (!(callbackType instanceof Function callback)
                || callback.parameters().size() != (zeroArg ? 0 : 1)
                || callback.async()
                || callback.mutableParameters().contains(true)) {
            throw new IllegalArgumentException(kind + "." + operation
                    + " requires a synchronous, non-mutating "
                    + (zeroArg ? "zero-argument" : "one-argument") + " callable");
        }
        if (!zeroArg) {
            requireAssignable(callbackInput, callback.parameters().getFirst(),
                    kind + "." + operation + " callback parameter");
        }
        Type mapped = callback.result();
        // The intrinsic None constructor has Option<Unknown> until it is
        // contextually typed. Option.or_else already fixes T from its
        // receiver, so a direct zero-arg lambda returning literal None can
        // safely mean Option<T>. Do not widen arbitrary Unknown callbacks:
        // a dynamic or user-supplied Option<Unknown> is not this intrinsic.
        if (option && operation.equals("or_else")
                && callbackExpression instanceof Ast.LambdaExpr literalFallback
                && literalFallback.expressionBody() instanceof Ast.NameExpr none
                && none.name().equals("None")
                // A shadowing local named None is a value, not the builtin.
                && env.lookup("None") == null
                && mapped instanceof Named optionNone
                && optionNone.name().equals("Option")
                && optionNone.arguments().size() == 1
                && optionNone.arguments().getFirst() == Unknown.INSTANCE) {
            mapped = sum;
        }
        // String and boolean singleton literals are scalar *values*, not
        // invariant generic parameter identities.
        if (mapped instanceof StringLiteral) mapped = Primitive.STRING;
        if (mapped instanceof dev.oreslang.types.Types.BoolLiteral) mapped = Primitive.BOOL;
        // Unknown may hide inside a nested callback result (for example
        // Option<Unknown>). Do not publish it as an inferred output type.
        // Result.and_then/or_else are the only exceptions: their unchanged
        // error/success slot may be Unknown for Ok/Err constructors, and is
        // rebuilt from the receiver after the invariant check below.
        if (containsUnknown(mapped)
                && (option || (!operation.equals("and_then") && !operation.equals("or_else")))) {
            throw new IllegalArgumentException(kind + "." + operation
                    + " callback result cannot be inferred safely");
        }
        if (containsChannelBorrow(mapped, new LinkedHashSet<>(), Map.of())) {
            throw new IllegalArgumentException(kind + "." + operation
                    + " cannot publish a borrowed callback result, including nested payloads");
        }
        if (option) {
            return switch (operation) {
                case "map" -> new Named("Option", List.of(mapped));
                case "filter" -> {
                    requireAssignable(mapped, Primitive.BOOL, "Option.filter predicate");
                    yield sum;
                }
                case "ok_or_else" -> new Named("Result", List.of(input, mapped));
                case "unwrap_or_else" -> {
                    requireAssignable(mapped, input, "Option.unwrap_or_else fallback");
                    yield input;
                }
                case "or_else" -> {
                    requireAssignable(mapped, sum, "Option.or_else fallback");
                    requireAssignable(sum, mapped, "Option.or_else fallback");
                    yield sum;
                }
                case "and_then" -> {
                    if (!(mapped instanceof Named nested) ||
                            !nested.name().equals("Option") ||
                            nested.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "Option.and_then callback must return Option<U>");
                    }
                    yield mapped;
                }
                default -> throw new IllegalArgumentException("unknown Option member '" + operation + "'");
            };
        }
        return switch (operation) {
            case "unwrap_or_else" -> {
                requireAssignable(mapped, input, "Result.unwrap_or_else fallback");
                yield input;
            }
            case "map" -> new Named("Result", List.of(mapped, error));
            case "map_err" -> new Named("Result", List.of(input, mapped));
            case "and_then", "or_else" -> {
                if (!(mapped instanceof Named nested) ||
                        !nested.name().equals("Result") ||
                        nested.arguments().size() != 2) {
                    throw new IllegalArgumentException(
                            "Result." + operation + " callback must return Result");
                }
                // and_then cannot rewrite E, and or_else cannot rewrite T.
                // Only the preserved invariant branch may remain unknown.
                // The newly-produced success/error branch must be fully
                // inferred, including every nested generic component.
                final Type produced = nested.arguments().get(
                        operation.equals("and_then") ? 0 : 1);
                if (containsUnknown(produced)) {
                    throw new IllegalArgumentException("Result." + operation
                            + " callback result cannot be inferred safely");
                }
                final Type invariant = operation.equals("and_then") ? error : input;
                final Type actual = nested.arguments().get(
                        operation.equals("and_then") ? 1 : 0);
                requireAssignable(actual, invariant, "Result." + operation + " invariant");
                requireAssignable(invariant, actual, "Result." + operation + " invariant");
                // A success-only Ok(...) callback has an unbound error slot;
                // an error-only Err(...) callback has an unbound success slot.
                // The untouched branch still carries the receiver's original
                // type, never the callback constructor's Unknown parameter.
                yield operation.equals("and_then")
                        ? new Named("Result", List.of(nested.arguments().getFirst(), error))
                        : new Named("Result", List.of(input, nested.arguments().get(1)));
            }
            default -> throw new IllegalArgumentException("unknown Result member '" + operation + "'");
        };
    }

    private Type builtinOptionResultMember(Type receiver, String member) {
        if (!(receiver instanceof Named named)) return null;
        if (named.name().equals("Option") && named.arguments().size() == 1) {
            Type element = named.arguments().getFirst();
            return switch (member) {
                case "is_some", "is_none" -> new Function(List.of(), Primitive.BOOL);
                case "unwrap" -> new Function(List.of(), element);
                case "unwrap_all" -> {
                    Type innermost = element;
                    while (innermost instanceof Named inner
                            && inner.name().equals("Option")
                            && inner.arguments().size() == 1) {
                        innermost = inner.arguments().getFirst();
                    }
                    // The runtime currently carries OptionValue tags but not a
                    // reified generic nesting depth. Fail closed rather than
                    // recursively extracting past an erased static boundary.
                    if (innermost == Unknown.INSTANCE
                            || innermost instanceof Generic
                            || innermost instanceof Union
                            || innermost instanceof SelfType
                            || (innermost instanceof Named unresolved
                                    && (unresolved.name().equals("Any")
                                            || unresolved.name().equals("Unknown")))) {
                        throw new IllegalArgumentException(
                                "Option.unwrap_all requires a concrete innermost payload type; "
                                        + "use explicit unwrap() at erased/generic boundaries");
                    }
                    yield new Function(List.of(), innermost);
                }
                case "flatten" -> {
                    if (!(element instanceof Named inner)
                            || !inner.name().equals("Option")
                            || inner.arguments().size() != 1) {
                        throw new IllegalArgumentException(
                                "Option.flatten requires Option<Option<T>>, got " + named);
                    }
                    yield new Function(List.of(), element);
                }
                case "unwrap_safe" -> new Function(
                        List.of(),
                        new Named("Result", List.of(element, new Named("OptionUnwrapError", List.of()))));
                case "expect" -> new Function(List.of(Primitive.STRING), element);
                case "unwrap_or" -> new Function(List.of(element), element);
                case "unwrap_or_else" -> new Function(
                        List.of(new Function(List.of(), element)), element);
                case "or_else" -> new Function(
                        List.of(new Function(List.of(), named)), named);
                case "ok_or" -> new Function(
                        List.of(Unknown.INSTANCE),
                        new Named("Result", List.of(element, Unknown.INSTANCE)));
                case "map" -> new Function(
                        List.of(new Function(List.of(element), Unknown.INSTANCE)),
                        new Named("Option", List.of(Unknown.INSTANCE)));
                case "and_then" -> new Function(
                        List.of(new Function(List.of(element), new Named("Option", List.of(Unknown.INSTANCE)))),
                        new Named("Option", List.of(Unknown.INSTANCE)));
                case "filter" -> new Function(
                        List.of(new Function(List.of(element), Primitive.BOOL)), named);
                case "ok_or_else" -> new Function(
                        List.of(new Function(List.of(), Unknown.INSTANCE)),
                        new Named("Result", List.of(element, Unknown.INSTANCE)));
                case "transpose" -> element instanceof Named inner
                        && inner.name().equals("Result") && inner.arguments().size() == 2
                        ? new Function(List.of(),
                                new Named("Result", List.of(
                                        new Named("Option", List.of(inner.arguments().get(0))),
                                        inner.arguments().get(1)))) : null;
                default -> null;
            };
        }
        if (named.name().equals("Result") && named.arguments().size() == 2) {
            Type ok = named.arguments().get(0);
            return switch (member) {
                case "is_ok", "is_err" -> new Function(List.of(), Primitive.BOOL);
                case "unwrap" -> new Function(List.of(), ok);
                case "unwrap_safe" -> new Function(List.of(), named);
                case "expect" -> new Function(List.of(Primitive.STRING), ok);
                case "unwrap_or" -> new Function(List.of(ok), ok);
                case "unwrap_or_else" -> new Function(
                        List.of(new Function(List.of(named.arguments().get(1)), ok)), ok);
                case "map" -> new Function(
                        List.of(new Function(List.of(ok), Unknown.INSTANCE)),
                        new Named("Result", List.of(Unknown.INSTANCE, named.arguments().get(1))));
                case "map_err" -> new Function(
                        List.of(new Function(List.of(named.arguments().get(1)), Unknown.INSTANCE)),
                        new Named("Result", List.of(ok, Unknown.INSTANCE)));
                case "and_then" -> new Function(
                        List.of(new Function(List.of(ok),
                                new Named("Result", List.of(Unknown.INSTANCE, named.arguments().get(1))))),
                        new Named("Result", List.of(Unknown.INSTANCE, named.arguments().get(1))));
                case "or_else" -> new Function(
                        List.of(new Function(List.of(named.arguments().get(1)),
                                new Named("Result", List.of(ok, Unknown.INSTANCE)))),
                        new Named("Result", List.of(ok, Unknown.INSTANCE)));
                case "ok" -> new Function(List.of(), new Named("Option", List.of(ok)));
                case "transpose" -> ok instanceof Named inner
                        && inner.name().equals("Option") && inner.arguments().size() == 1
                        ? new Function(List.of(), new Named("Option", List.of(
                                new Named("Result", List.of(inner.arguments().getFirst(),
                                        named.arguments().get(1))))))
                        : null;
                case "flatten" -> ok instanceof Named inner
                        && inner.name().equals("Result") && inner.arguments().size() == 2
                        && inner.arguments().get(1).equals(named.arguments().get(1))
                        && !containsUnknown(named.arguments().get(1))
                        ? new Function(List.of(), ok) : null;
                default -> null;
            };
        }
        return null;
    }

    /** Reject concrete invalid case collections before starting selection. */
    private void requireSelectCaseInput(Type raw, boolean allowPlans, String where) {
        Type type = deref(raw);
        if (type == Unknown.INSTANCE) return; // Checked again at runtime.
        if (type instanceof Named named) {
            if (named.name().equals("SelectSet")
                    || (allowPlans && (named.name().equals("SelectPlan")
                            || named.name().equals("DynamicSelectPlan")))) return;
            if (named.name().equals("Map") && named.arguments().size() == 2) {
                requireSelectCaseValue(named.arguments().get(1), where);
                return;
            }
        }
        if (type instanceof ListType list) {
            requireSelectCaseValue(list.element(), where);
            return;
        }
        if (type instanceof Record record) {
            for (Type value : record.members().values())
                requireSelectCaseValue(value, where);
            return;
        }
        throw new IllegalArgumentException(
                where + " requires SelectSet, list/map of SelectCase"
                        + (allowPlans ? ", or a select plan" : "")
                        + "; got " + type);
    }

    private void requireSelectCaseValue(Type raw, String where) {
        Type value = deref(raw);
        if (value == Unknown.INSTANCE) return; // Runtime validates imports.
        if (value instanceof Named named && named.name().equals("SelectCase")
                && named.arguments().isEmpty()) return;
        throw new IllegalArgumentException(
                where + " requires SelectCase values; got " + value);
    }

    /**
     * Closed scalar Map domain shared by indexed reads and method admission.
     * A mere nominal Map<K,V> annotation does not prove a safe guest Map:
     * otherwise unreachable generic parameters could open mutable host paths.
     */
    /** Built-in immutable, move-only Bytes (not a user class named Bytes). */
    private boolean isBuiltinBytes(Type type) {
        return type instanceof Named bytes && bytes.name().equals("Bytes")
                && bytes.arguments().isEmpty() && findClass("Bytes") == null;
    }

    private boolean closedScalarMapDomains(Named mapType) {
        if (!mapType.name().equals("Map") || mapType.arguments().size() != 2
                || findClass("Map") != null) return false;
        Type key = mapType.arguments().get(0);
        Type value = mapType.arguments().get(1);
        boolean keyOk = key == Primitive.STRING
                || key instanceof Named symbol
                        && symbol.name().equals("$builtin$Symbol")
                        && symbol.arguments().isEmpty()
                || isBuiltinBytes(key);
        boolean valueOk = value == Primitive.INT || value == Primitive.BOOL
                || value == Primitive.STRING
                || value instanceof Named symbol
                        && symbol.name().equals("$builtin$Symbol")
                        && symbol.arguments().isEmpty()
                || isBuiltinBytes(value);
        return keyOk && valueOk;
    }

    /**
     * Narrow, fail-closed writable-place admission until an owner-capability
     * backed Map receiver is available. Do not allow a function parameter,
     * const binding, temporary, borrow or arbitrary expression to mutate a
     * map; the callable must be a direct invocation on a writable owner.
     */
    private void requireMapMutablePlace(Ast.Expr target, Env env, String operation) {
        if (target instanceof Ast.NameExpr variable) {
            Env.Binding binding = env.lookup(variable.name());
            if (binding != null && (binding.kind() == Ast.BindingKind.LET
                    || binding.type() instanceof Borrow loan && loan.mutable())) return;
        } else if (target instanceof Ast.MemberExpr field
                && field.receiver() instanceof Ast.NameExpr selfName
                && selfName.name().equals("self")
                && currentClassOwner != null
                && currentClassOwner.actorKind() != Ast.ActorKind.NONE) {
            for (Ast.FieldDecl owned : currentClassOwner.fields()) {
                if (owned.name().equals(field.member())
                        && owned.bindingKind() == Ast.BindingKind.LET) return;
            }
        }
        throw new IllegalArgumentException(
                "Map." + operation + " requires a directly owned writable let binding "
                        + "or a proven exclusive Map loan or writable actor self field; "
                        + "const/readonly owners and captured method values are denied");
    }

    /**
     * Type-check the syntactic sugar for the compiled core/collections.atto
     * functions. A method value is not reifiable: direct calls alone have
     * enough context to infer the mapped element and accumulator types.
     *
     * V1 intentionally rejects non-scalar payloads because the generic core
     * implementation uses get/add and has no proven affine transfer contract.
     */
    private Type checkNativeCollectionCombinator(
            Ast.CallExpr call, ListType source, String operation,
            Env env, Set<String> generics, Type self) {
        if (call.typeArgumentsPresent()) {
            throw new IllegalArgumentException(
                    "collection." + operation + " infers types from the callback; "
                            + "call-site type arguments are not supported");
        }
        int arity = operation.equals("reduce") ? 2 : 1;
        if (call.arguments().size() != arity
                || call.arguments().stream().anyMatch(arg -> arg instanceof Ast.SpreadExpr)) {
            throw new IllegalArgumentException(
                    "collection." + operation + " expects "
                            + (arity == 1 ? "one callback" : "an initial value and callback"));
        }
        Type element = source.element();
        if (!nativeCollectionCopyScalar(element)) {
            throw new IllegalArgumentException(
                    "collection." + operation + " requires a concrete Copy scalar element "
                            + "until native ownership-aware combinators are verified");
        }
        Type accumulator = null;
        if (operation.equals("reduce")) {
            accumulator = widenCollectionElement(
                    deref(typeOf(call.arguments().getFirst(), env, generics, self)));
            if (!nativeCollectionCopyScalar(accumulator)) {
                throw new IllegalArgumentException(
                        "collection.reduce requires a concrete Copy scalar accumulator");
            }
        }
        Ast.Expr callbackSource = call.arguments().get(arity - 1);
        Type callbackType = typeOf(callbackSource, env, generics, self);
        if (!(callbackType instanceof Function callback)
                || callback.async()
                || callback.mutableParameters().contains(true)
                || callback.parameters().size() != arity) {
            throw new IllegalArgumentException(
                    "collection." + operation + " requires a synchronous, non-mutating "
                            + arity + "-parameter callback");
        }
        if (operation.equals("reduce")) {
            requireAssignable(accumulator, callback.parameters().get(0),
                    "collection.reduce accumulator parameter");
            requireAssignable(element, callback.parameters().get(1),
                    "collection.reduce element parameter");
            requireAssignable(callback.result(), accumulator,
                    "collection.reduce callback result");
            return accumulator;
        }
        requireAssignable(element, callback.parameters().getFirst(),
                "collection." + operation + " callback element");
        if (operation.equals("filter")) {
            requireAssignable(callback.result(), Primitive.BOOL,
                    "collection.filter predicate result");
            return source;
        }
        Type result = widenCollectionElement(deref(callback.result()));
        if (!nativeCollectionCopyScalar(result)) {
            throw new IllegalArgumentException(
                    "collection.map requires a concrete Copy scalar result");
        }
        return new ListType(result);
    }

    private static boolean nativeCollectionCopyScalar(Type type) {
        return type == Primitive.INT || type == Primitive.BOOL
                || type == Primitive.STRING || type == Primitive.FLOAT
                || type == Primitive.DECIMAL || type == Primitive.COMPLEX;
    }

    private Type builtinCollectionMember(Type receiver, String member) {
        receiver = deref(receiver);
        if (receiver instanceof Named named && named.name().equals("Map")
                && named.arguments().size() == 2 && findClass("Map") == null) {
            if (!closedScalarMapDomains(named)) {
                throw new IllegalArgumentException(
                        "Map member requires a proven String/Symbol/Bytes key "
                                + "and copyable scalar value domain");
            }
            // Restrict all Map methods to the same closed witness as reads.
            // Runtime revalidates domains, quota and atomic mutation.
            return switch (member) {
                case "size" -> Primitive.INT;
                case "set" -> new Function(
                        List.of(named.arguments().get(0), named.arguments().get(1)),
                        Primitive.VOID);
                case "put" -> new Function(
                        List.of(named.arguments().get(0), named.arguments().get(1)),
                        new Named("Option", List.of(named.arguments().get(1))));
                case "delete" -> new Function(
                        List.of(named.arguments().get(0)), Primitive.BOOL);
                case "get_optional" -> new Function(
                        List.of(named.arguments().get(0)),
                        new Named("Option", List.of(named.arguments().get(1))));
                default -> null;
            };
        }
        if (receiver instanceof ListType list) {
            return switch (member) {
                case "size" -> Primitive.INT;
                case "get" -> new Function(List.of(Primitive.INT), list.element());
                case "get_copy" -> {
                    // Candidate safe-collection-access-v1: only concrete Copy<int>
                    // is admitted until generic Copy and provenance obligations
                    // are implemented. Legacy get(int) remains direct-value.
                    if (!list.element().equals(Primitive.INT)) {
                        throw new IllegalArgumentException(
                                "collection get_copy requires a proven Copy<int> element; "
                                        + "other element types are not admitted yet");
                    }
                    yield new Function(List.of(Primitive.INT),
                            new Named("Option", List.of(Primitive.INT)));
                }
                case "sort", "sort_desc" -> {
                    if (!list.element().equals(Primitive.INT)) {
                        throw new IllegalArgumentException(
                                "bounded sort requires an Array<int> element");
                    }
                    yield new Function(List.of(), Primitive.VOID);
                }
                case "add", "push" -> new Function(List.of(list.element()), Primitive.VOID);
                // Persistent updates return a NEW list and never mutate the receiver. Copying
                // elements must not alias owners, so only scalar Copy elements are admitted.
                case "appended", "prepended", "updated" -> {
                    if (!(list.element() == Primitive.INT || list.element() == Primitive.BOOL
                            || list.element() == Primitive.FLOAT || list.element() == Primitive.STRING)) {
                        throw new IllegalArgumentException("collection " + member
                                + " requires a scalar Copy element (int, bool, float or string)");
                    }
                    yield member.equals("updated")
                            ? new Function(List.of(Primitive.INT, list.element()), new ListType(list.element()))
                            : new Function(List.of(list.element()), new ListType(list.element()));
                }
                case "pop" -> new Function(List.of(),
                        new Named("Option", List.of(list.element())));
                case "reserve" -> new Function(List.of(Primitive.INT), Primitive.VOID);
                case "set" -> new Function(
                        List.of(Primitive.INT, list.element()),
                        Primitive.VOID);
                case "utf8_string" -> {
                    if (list.element() != Primitive.INT) {
                        throw new IllegalArgumentException("utf8_string requires List<int>");
                    }
                    yield new Function(List.of(), Primitive.STRING);
                }
                default -> null;
            };
        }
        if (receiver instanceof Tuple tuple) {
            Type element = indexedElementUnion(tuple.elements());
            return switch (member) {
                case "size" -> Primitive.INT;
                case "get" -> new Function(List.of(Primitive.INT), element);
                default -> null;
            };
        }
        return null;
    }

    private Type builtinIteratorMember(Type receiver, String member) {
        if (!(receiver instanceof Named named) || named.arguments().size() != 1) return null;
        Type element = named.arguments().getFirst();
        return switch (named.name()) {
            case "Iterator" -> switch (member) {
                case "next" -> new Function(List.of(), new Named("IteratorResult", List.of(element)));
                case "close" -> new Function(List.of(), Primitive.VOID);
                default -> null;
            };
            case "AsyncIterator" -> switch (member) {
                case "next" -> new Function(List.of(), new Named("Future", List.of(new Named("IteratorResult", List.of(element)))));
                case "close" -> new Function(List.of(), new Named("Future", List.of(Primitive.VOID)));
                default -> null;
            };
            case "IteratorResult" -> switch (member) {
                case "done" -> Primitive.BOOL;
                case "value" -> new Named("Option", List.of(element));
                default -> null;
            };
            default -> null;
        };
    }

    /**
     * Atomic cells have identity and no validated share/copy transport yet.
     * Reject nested cells too (Option/Result/List/tuple/struct), rather than
     * treating a container as an ownership-laundering escape hatch.
     */
    private static boolean containsUnprovenAtomicCell(Type type, int depth) {
        if (depth > 64) return true; // fail closed on maliciously nested types
        if (type instanceof Borrow borrow)
            return containsUnprovenAtomicCell(borrow.target(), depth + 1);
        if (type instanceof SelfType selfType)
            return containsUnprovenAtomicCell(selfType.bound(), depth + 1);
        if (type instanceof Named named) {
            if (named.name().equals("Atomic")) return true;
            return named.arguments().stream()
                    .anyMatch(t -> containsUnprovenAtomicCell(t, depth + 1));
        }
        if (type instanceof ListType list)
            return containsUnprovenAtomicCell(list.element(), depth + 1);
        if (type instanceof Tuple tuple)
            return tuple.elements().stream().anyMatch(
                    t -> containsUnprovenAtomicCell(t, depth + 1));
        if (type instanceof Record record)
            return record.members().values().stream().anyMatch(
                    t -> containsUnprovenAtomicCell(t, depth + 1));
        if (type instanceof Union union)
            return union.options().stream().anyMatch(
                    t -> containsUnprovenAtomicCell(t, depth + 1));
        return false;
    }

    private Type builtinAtomicMember(Type receiver, String member) {
        if (!(receiver instanceof Named named) || named.arguments().size() != 1) return null;
        // Other widths and composite types fail in resolve(TypeRef), before
        // any backend can emit a non-atomic or widening host operation.
        if (!named.arguments().getFirst().equals(Primitive.INT)) return null;
        if (named.name().equals("AtomicCompareExchange")) {
            return switch (member) {
                case "exchanged" -> Primitive.BOOL;
                case "observed" -> Primitive.INT;
                default -> throw new IllegalArgumentException(
                        "unknown AtomicCompareExchange member '" + member + "'");
            };
        }
        if (!named.name().equals("Atomic")) return null;
        return switch (member) {
            case "load" -> new Function(List.of(), Primitive.INT);
            case "store" -> new Function(List.of(Primitive.INT), Primitive.VOID);
            case "swap", "fetch_add", "fetch_sub", "fetch_and", "fetch_or", "fetch_xor" ->
                    new Function(List.of(Primitive.INT), Primitive.INT);
            case "compare_exchange" -> new Function(
                    List.of(Primitive.INT, Primitive.INT),
                    new Named("AtomicCompareExchange", List.of(Primitive.INT)));
            default -> throw new IllegalArgumentException(
                    "unknown Atomic member '" + member + "'");
        };
    }

    private Type builtinMutexMember(Type receiver, String member) {
        if (!(receiver instanceof Named named) || named.arguments().size() != 1) return null;
        Type element = named.arguments().getFirst();
        if (named.name().equals("Mutex") || named.name().equals("SharedMutex")) {
            if (named.name().equals("SharedMutex")
                    && currentActorKind != Ast.ActorKind.NONE
                    && (member.equals("lock") || member.equals("with_lock"))) {
                throw new IllegalArgumentException(
                        "actor code cannot use blocking SharedMutex." + member
                                + "(); use try_lock() or await lock_async()");
            }
            Type guard = new Named("MutexGuard", List.of(element));
            return switch (member) {
                case "lock" -> new Function(List.of(), guard);
                case "try_lock" -> new Function(List.of(), new Named("Option", List.of(guard)));
                case "lock_async" -> new Function(List.of(), new Named("Future", List.of(guard)));
                case "with_lock" -> new Function(List.of(new Function(List.of(element), Primitive.VOID)), Primitive.VOID);
                case "is_poisoned" -> new Function(List.of(), Primitive.BOOL);
                case "recover" -> named.name().equals("SharedMutex")
                        ? new Function(List.of(new Function(List.of(element), Primitive.VOID)), Primitive.VOID)
                        : null;
                default -> null;
            };
        }
        if (named.name().equals("MutexGuard")) {
            return switch (member) {
                case "release" -> new Function(List.of(), Primitive.VOID);
                case "is_released" -> new Function(List.of(), Primitive.BOOL);
                default -> null;
            };
        }
        return null;
    }

    private Type unwrapMutexGuard(Type type) {
        if (type instanceof Named named && named.name().equals("MutexGuard") && named.arguments().size() == 1) {
            return named.arguments().getFirst();
        }
        return type;
    }

    private Type iterableElementType(Type iterable) {
        iterable = receiverDispatchType(iterable);
        if (iterable instanceof ListType list) return list.element();
        if (iterable instanceof Tuple tuple) {
            Type result = Unknown.INSTANCE;
            for (Type element : tuple.elements()) {
                result = result == Unknown.INSTANCE ? element : collectionElementJoin(result, element);
            }
            return result;
        }
        if (iterable instanceof Named named) {
            if (named.name().equals("Iterator") && named.arguments().size() == 1) {
                return named.arguments().getFirst();
            }
            if (named.name().equals("AsyncIterator")) {
                throw new IllegalArgumentException(
                        "ordinary for-of cannot consume AsyncGenerator<T>; use 'for await ... of ...'");
            }
            Ast.ClassDecl klass = findClass(named.name());
            if (klass != null) {
                ResolvedMethod iteratorTarget =
                        findMethodTarget(klass, named, "Symbol.iterator", 0, new LinkedHashSet<>());
                if (iteratorTarget != null) {
                    Ast.MethodDecl iterator = iteratorTarget.method();
                    requireClassMemberVisible(
                            iterator.visibility(),
                            iteratorTarget.owner(),
                            "method",
                            iterator.name());
                    Set<String> iteratorGenerics = new HashSet<>(iteratorTarget.owner().genericParameters());
                    iteratorGenerics.addAll(iterator.genericParameters());
                    Type result = resolve(iterator.returnType(), iteratorGenerics, iteratorTarget.ownerType());
                    result = substituteGenerics(
                            result,
                            classGenericBindings(iteratorTarget.owner(), iteratorTarget.ownerType()));
                    if (result instanceof ListType list) return list.element();
                    if (result instanceof Tuple tuple) return iterableElementType(tuple);
                    if (result instanceof Named generated
                            && generated.name().equals("Iterator")
                            && generated.arguments().size() == 1) {
                        return generated.arguments().getFirst();
                    }
                    throw new IllegalArgumentException(
                            "[Symbol.iterator]() must return Array<T>, List<T>, a tuple, or Generator<T>");
                }
            }
        }
        throw new IllegalArgumentException(
                "for-of requires an array/list, tuple, Generator<T>, or a class with [Symbol.iterator]()");
    }

    private Type asyncIterableElementType(Type iterable) {
        iterable = receiverDispatchType(iterable);
        if (iterable instanceof Named named) {
            if (named.name().equals("AsyncIterator") && named.arguments().size() == 1) {
                return named.arguments().getFirst();
            }
            if (named.name().equals("ActorOutputStream")
                    && named.arguments().size() == 1) {
                return new Named(
                        "ActorOutput",
                        List.of(named.arguments().getFirst()));
            }
            Ast.ClassDecl klass = findClass(named.name());
            if (klass != null) {
                ResolvedMethod iteratorTarget =
                        findMethodTarget(klass, named, "Symbol.asyncIterator", 0, new LinkedHashSet<>());
                if (iteratorTarget != null) {
                    Ast.MethodDecl iterator = iteratorTarget.method();
                    requireClassMemberVisible(
                            iterator.visibility(),
                            iteratorTarget.owner(),
                            "method",
                            iterator.name());
                    Set<String> iteratorGenerics = new HashSet<>(iteratorTarget.owner().genericParameters());
                    iteratorGenerics.addAll(iterator.genericParameters());
                    Type result = resolve(iterator.returnType(), iteratorGenerics, iteratorTarget.ownerType());
                    result = substituteGenerics(
                            result,
                            classGenericBindings(iteratorTarget.owner(), iteratorTarget.ownerType()));
                    if (result instanceof Named generated
                            && generated.name().equals("AsyncIterator")
                            && generated.arguments().size() == 1) {
                        return generated.arguments().getFirst();
                    }
                    throw new IllegalArgumentException(
                            "[Symbol.asyncIterator]() must return AsyncGenerator<T>");
                }
            }
        }
        // Match the newer iterator prototype: for-await also admits synchronous
        // iterables, but execution still crosses the runtime-owned Future boundary.
        return iterableElementType(iterable);
    }

    private Type indexedElementUnion(java.util.Collection<Type> elements) {
        return elements.stream().map(this::widenCollectionElement)
                .reduce(Types::unionOf).orElse(Unknown.INSTANCE);
    }

    /** Compiler memory-safety budget: avoid exponential scalar-string folding. */
    private static final int MAX_CONST_STRING_CHARS = 1_048_576;

    /** Only closed primitive locals enter the first const parity slice. */
    private boolean isScalarConstLocal(Ast.BindingStmt binding) {
        Ast.TypeRef type = binding.declaredType();
        return type != null && type.arguments().isEmpty() && !type.inferArguments()
                && Set.of("int", "bool", "string", "String").contains(type.name());
    }

    /**
     * Bounded deterministic scalar constant evaluator. A runtime call, read,
     * effect, borrow, actor-state access, or unknown name is NOT a constant.
     * No guest execution or host callback is performed during this check.
     */
    private Object evaluateScalarConstant(Ast.Expr expression, Env env, int depth) {
        if (depth > 64) throw new IllegalArgumentException(
                "E_CONST_EVAL_BUDGET: scalar constant expression exceeds nesting limit");
        if (expression instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof String string
                    && string.length() > MAX_CONST_STRING_CHARS) {
                throw new IllegalArgumentException(
                        "E_CONST_EVAL_BUDGET: compile-time string exceeds size limit");
            }
            return literal.value() instanceof Long || literal.value() instanceof Boolean
                    || literal.value() instanceof String ? literal.value() : null;
        }
        if (expression instanceof Ast.NameExpr name) {
            Object scalar = env.lookupScalarConstant(name.name());
            if (scalar != null) return scalar;
            Long integer = env.lookupConstantInteger(name.name());
            if (integer != null) return integer;
            Boolean bool = env.lookupConstantBoolean(name.name());
            if (bool != null) return bool;
            return env.lookupConstantString(name.name());
        }
        if (expression instanceof Ast.UnaryExpr unary) {
            Object value = evaluateScalarConstant(unary.operand(), env, depth + 1);
            return switch (unary.operator()) {
                case "+" -> value instanceof Long ? value : null;
                case "-" -> value instanceof Long integer ? Math.negateExact(integer) : null;
                case "!" -> value instanceof Boolean bool ? !bool : null;
                default -> null;
            };
        }
        if (expression instanceof Ast.BinaryExpr binary) {
            Object left = evaluateScalarConstant(binary.left(), env, depth + 1);
            Object right = evaluateScalarConstant(binary.right(), env, depth + 1);
            if (left == null || right == null) return null;
            String operator = binary.operator();
            if (left instanceof Long a && right instanceof Long b) {
                return switch (operator) {
                    case "+" -> Math.addExact(a, b);
                    case "-" -> Math.subtractExact(a, b);
                    case "*" -> Math.multiplyExact(a, b);
                    case "^^" -> a ^ b;
                    case "eq", "==" -> a.longValue() == b.longValue();
                    case "neq", "!=" -> a.longValue() != b.longValue();
                    case "<" -> a < b;
                    case "<=" -> a <= b;
                    case ">" -> a > b;
                    case ">=" -> a >= b;
                    default -> null;
                };
            }
            if (left instanceof Boolean a && right instanceof Boolean b) {
                return switch (operator) {
                    case "&&" -> a && b;
                    case "||" -> a || b;
                    case "eq", "==" -> a.equals(b);
                    case "neq", "!=" -> !a.equals(b);
                    default -> null;
                };
            }
            if (left instanceof String a && right instanceof String b) {
                return switch (operator) {
                    case "+" -> {
                        if (a.length() > MAX_CONST_STRING_CHARS - b.length()) {
                            throw new IllegalArgumentException(
                                    "E_CONST_EVAL_BUDGET: compile-time string concatenation exceeds size limit");
                        }
                        yield a + b;
                    }
                    case "eq", "==" -> a.equals(b);
                    case "neq", "!=" -> !a.equals(b);
                    default -> null;
                };
            }
            return null;
        }
        if (expression instanceof Ast.CastExpr cast && cast.mode() == Ast.CastMode.CHECKED
                && cast.targetType() != null && cast.targetType().arguments().isEmpty()) {
            // Only exact scalar identity casts are constant; no conversion.
            Object value = evaluateScalarConstant(cast.value(), env, depth + 1);
            return switch (cast.targetType().name()) {
                case "int" -> value instanceof Long ? value : null;
                case "bool" -> value instanceof Boolean ? value : null;
                case "string", "String" -> value instanceof String ? value : null;
                default -> null;
            };
        }
        if (expression instanceof Ast.TypeTestExpr test && test.binding() == null
                && test.targetType().equals(Ast.TypeRef.simple("int"))) {
            // Only an exact proven int constant can fold this type test.
            Object value = evaluateScalarConstant(test.value(), env, depth + 1);
            return value instanceof Long && "int".equals(strictNumericSource(test.value(), env))
                    ? Boolean.TRUE : null;
        }
        if (expression instanceof Ast.AwaitExpr awaited && !awaited.coreAdapter()
                && "int".equals(strictNumericSource(awaited.expression(), env))) {
            Object value = evaluateScalarConstant(awaited.expression(), env, depth + 1);
            return value instanceof Long ? value : null;
        }
        if (expression instanceof Ast.ConditionalExpr conditional) {
            Object predicate = evaluateScalarConstant(conditional.condition(), env, depth + 1);
            if (!(predicate instanceof Boolean condition)) return null;
            // Check the entire constant expression for unsupported/effectful
            // branches even when a runtime path would be skipped.
            Object yes = evaluateScalarConstant(conditional.whenTrue(), env, depth + 1);
            Object no = evaluateScalarConstant(conditional.whenFalse(), env, depth + 1);
            return yes == null || no == null ? null : condition ? yes : no;
        }
        return null;
    }

    /** Folds trivial signed integer constants without performing guest arithmetic. */
    private Long constantIntegerLiteral(Ast.Expr expression) {
        if (expression instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long index) return index;
        if (expression instanceof Ast.UnaryExpr unary
                && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long index) {
            if (index == Long.MIN_VALUE) return null;
            return -index;
        }
        return null;
    }

    private Long constantTupleIndex(Ast.Expr expression, Env env) {
        Long literal = constantIntegerLiteral(expression);
        if (literal != null) return literal;
        if (expression instanceof Ast.NameExpr name) {
            return env.lookupConstantInteger(name.name());
        }
        return null;
    }

    private String constantStringKey(Ast.Expr expression, Env env) {
        if (expression instanceof Ast.LiteralExpr literal
                && literal.value() instanceof String key) {
            return key;
        }
        if (expression instanceof Ast.NameExpr name) {
            return env.lookupConstantString(name.name());
        }
        return null;
    }

    /** Diamond `new C<>(...)` binds generics to declared value types, not literal singletons. */
    private Type widenLiteralForInference(Type type) {
        if (type instanceof StringLiteral) return Primitive.STRING;
        if (type instanceof Types.BoolLiteral) return Primitive.BOOL;
        return type;
    }

    private Type widenCollectionElement(Type type) {
        return type instanceof StringLiteral ? Primitive.STRING : type;
    }

    private Type capabilitySafeEquivalentJoin(Type a, Type b) {
        if (assignable(b, a) && assignable(a, b)) {
            // Keep the left-hand shape while overlaying any stronger readonly
            // capability carried by the equivalent right-hand value. This is
            // recursive, so List<Record>, Tuple<Record>, Option<Record>, etc.
            // cannot erase nested readonly-record capability during joins.
            return overlayReadonlyCapabilities(b, a);
        }
        return null;
    }

    private Type collectionElementJoin(Type a, Type b) {
        Type safe = capabilitySafeEquivalentJoin(a, b);
        if (safe != null) return safe;
        if (Types.isNumeric(a) && Types.isNumeric(b)) return Types.numericJoin(a, b);
        if (isStringLike(a) && isStringLike(b)) return Primitive.STRING;
        return Types.unionOf(a, b);
    }

    private Type commonType(Type a, Type b) {
        Type safe = capabilitySafeEquivalentJoin(a, b);
        if (safe != null) return safe;
        if (Types.isNumeric(a) && Types.isNumeric(b)) return Types.numericJoin(a, b);
        if (isStringLike(a) && isStringLike(b)) return Primitive.STRING;
        return Unknown.INSTANCE;
    }

    private void requireInteger(Type type, String where) {
        if (type != Primitive.INT) throw new IllegalArgumentException(where + " must be an integer type");
    }

    /**
     * An untyped lambda parameter combined or compared directly with numeric
     * literals of one kind (`n > 0`, `n * 2.5`) takes that scalar type. Mixed or
     * absent evidence infers nothing; the body and call sites are still checked.
     */
    private static Type literalPeerType(Object node, String name) {
        java.util.Set<Type> found = new java.util.HashSet<>();
        collectLiteralPeers(node, name, found);
        return found.size() == 1 ? found.iterator().next() : null;
    }

    private static void collectLiteralPeers(Object node, String name, java.util.Set<Type> found) {
        if (node instanceof Ast.LambdaExpr inner
                && inner.parameters().stream().anyMatch(p -> p.name().equals(name))) return; // shadowed
        if (node instanceof Ast.BinaryExpr binary
                && Set.of("+", "-", "*", "/", "%", "<", "<=", ">", ">=", "==", "!=", "eq", "neq").contains(binary.operator())) {
            Object other = binary.left() instanceof Ast.NameExpr l && l.name().equals(name) ? binary.right()
                    : binary.right() instanceof Ast.NameExpr r && r.name().equals(name) ? binary.left() : null;
            if (other instanceof Ast.LiteralExpr literal) {
                if (literal.value() instanceof Long || literal.value() instanceof Integer) found.add(Primitive.INT);
                else if (literal.value() instanceof Double) found.add(Primitive.FLOAT);
                else found.add(Unknown.INSTANCE);
            }
        }
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) collectLiteralPeers(item, name, found);
        } else if (node instanceof java.lang.Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> kind = component.getType();
                if (kind.isPrimitive() || kind == String.class || kind.isEnum()) continue;
                try {
                    collectLiteralPeers(component.getAccessor().invoke(record), name, found);
                } catch (ReflectiveOperationException ignored) {
                    found.add(Unknown.INSTANCE);
                }
            }
        }
    }

    private Type numericJoin(Type left, Type right, String op) {
        Type result = Types.numericJoin(left, right);
        if (result == Unknown.INSTANCE) throw new IllegalArgumentException(
                "operator '" + op + "' needs identical numeric operand types; "
                + "use an explicit checked conversion");
        return result;
    }

    private boolean isStringLike(Type type) {
        return type == Primitive.STRING || type instanceof StringLiteral;
    }

    /**
     * Source-type provenance for strict AttoLang equality.
     *
     * The legacy type resolver intentionally maps all fixed-width integers to
     * Primitive.INT and all binary floating widths to Primitive.FLOAT. That
     * lossy representation is insufficient evidence for strict equality:
     * i32 eq i64 would otherwise look like INT eq INT.
     *
     * Preserve only proven source-level scalar identities here, never infer a
     * width from the erased Primitive type. Unknown expression forms fail
     * closed. This proof does NOT alter the legacy numerical evaluator.
     */
    private String strictNumericName(Ast.TypeRef ref, Set<String> seen) {
        if (ref == null) return null;
        if (ref.isBorrow()) return strictNumericName(ref.borrowedTarget(), seen);
        String name = ref.name();
        if (Set.of("i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
                "int", "uint", "bigint", "f32", "f64", "float", "decimal",
                "complex64", "complex128", "complex").contains(name)) {
            return ref.arguments().isEmpty() && !ref.inferArguments() ? name : null;
        }
        if (!seen.add(name)) return null;
        Ast.TypeAliasDecl alias = findTypeAlias(name);
        if (alias == null || !alias.genericParameters().isEmpty()) return null;
        return strictNumericName(alias.target(), seen);
    }

    private String strictNumericName(Ast.TypeRef ref) {
        return strictNumericName(ref, new HashSet<>());
    }

    // Keep width proofs separate from the structural row's erased member types.
    // Spread and unknown-producing expressions intentionally fail closed.
    private Map<String, String> strictRecordFieldWidths(Ast.Expr expr, Env env) {
        if (expr instanceof Ast.NameExpr name) {
            Env.Binding binding = env.lookup(name.name());
            return binding == null ? Map.of() : binding.strictRecordWidths;
        }
        if (!(expr instanceof Ast.ObjectExpr object) || !object.structuralRecord()
                || object.fields().stream().anyMatch(Ast.ObjectField::spread)) return Map.of();
        Map<String, String> widths = new HashMap<>();
        for (Ast.ObjectField field : object.fields()) {
            String width = strictNumericSource(field.value(), env);
            if (width != null) widths.put(field.name(), width);
        }
        return widths;
    }

    private Ast.TypeRef strictSourceRef(Ast.Expr expr, Env env) {
        if (expr instanceof Ast.NameExpr name) {
            Ast.TypeRef declared = env.lookupStrictSourceType(name.name());
            if (declared == null && name.name().equals("self")
                    && lexicalClassOrigin != null) {
                return Ast.TypeRef.simple(lexicalClassOrigin.name());
            }
            return declared;
        }
        if (expr instanceof Ast.NewExpr object) return object.type();
        if (expr instanceof Ast.CastExpr cast) return cast.targetType();
        if (expr instanceof Ast.MemberExpr member) {
            String recordWidth = strictRecordFieldWidths(member.receiver(), env).get(member.member());
            if (recordWidth != null) return Ast.TypeRef.simple(recordWidth);
            Ast.TypeRef receiver = strictSourceRef(member.receiver(), env);
            if (receiver == null || receiver.isBorrow()) return null;
            // Exact declared structural fields carry their original source
            // widths. Never reconstruct a width from erased runtime INT.
            if (receiver.isRecordType() && !receiver.inferArguments()) {
                return receiver.aggregateMembers().get(member.member());
            }
            Ast.ClassDecl klass = findClass(receiver.name());
            if (klass == null || !klass.genericParameters().isEmpty()) return null;
            for (Ast.FieldDecl field : klass.fields()) {
                if (field.name().equals(member.member())) return field.type();
            }
            return null;
        }
        if (expr instanceof Ast.IndexExpr index) {
            if (index.receiver() instanceof Ast.NameExpr name
                    && index.index() instanceof Ast.LiteralExpr literal
                    && literal.value() instanceof Long n && n >= 0 && n <= Integer.MAX_VALUE) {
                Env.Binding binding = env.lookup(name.name());
                String width = binding == null ? null : binding.strictTupleWidths.get(n.intValue());
                if (width != null) return Ast.TypeRef.simple(width);
            }
            Ast.TypeRef receiver = strictSourceRef(index.receiver(), env);
            if (receiver == null) return null;
            if (Set.of("Array", "List", "Vector", "Slice", "FixedArray", "FixedList")
                    .contains(receiver.name()) && receiver.arguments().size() == 1) {
                return receiver.arguments().getFirst();
            }
            if ((receiver.isTupleType() || receiver.name().equals("Tuple"))
                    && index.index() instanceof Ast.LiteralExpr literal
                    && literal.value() instanceof Long n
                    && n >= 0 && n < receiver.arguments().size()) {
                return receiver.arguments().get(n.intValue());
            }
        }
        return null;
    }

    // Compose only the previously admitted exact-int leaf witnesses.
    // Neither an erased INT type nor a result annotation establishes width.
    // No outer names, calls, narrowing casts or mixed-width arithmetic are
    // admitted by this closed arm-local proof.
    private boolean exactIntMatchArmValue(Ast.Expr value, Ast.MatchValueArm arm, Env armEnv) {
        if (contextualIntegerLiteral(value) != null) return true;
        if (value instanceof Ast.MatchExpr nested)
            return checkedIntMatchScopes.get(nested) == armEnv;
        if (value instanceof Ast.NameExpr name)
            return armEnv.bindings.containsKey(name.name())
                    && arm.prefixStatements().stream().anyMatch(stmt ->
                        stmt instanceof Ast.BindingStmt local
                        && local.name().equals(name.name())
                        && (local.kind() == Ast.BindingKind.VAL
                            || (local.kind() == Ast.BindingKind.CONST && !local.mutableReferent()))
                        && "int".equals(strictNumericName(local.declaredType())));
        if (value instanceof Ast.BinaryExpr arithmetic
                && Set.of("+", "-", "*").contains(arithmetic.operator()))
            return exactIntMatchArmValue(arithmetic.left(), arm, armEnv)
                    && exactIntMatchArmValue(arithmetic.right(), arm, armEnv);
        return false;
    }

    private String strictNumericSource(Ast.Expr expr, Env env) {
        if (expr instanceof Ast.ClosedRecurExpr) return "int";
        if (expr instanceof Ast.LiteralExpr lit) {
            if (lit.value() instanceof Long) return "int";
            if (lit.value() instanceof Double) return "float";
            return null;
        }
        Ast.TypeRef declared = strictSourceRef(expr, env);
        if (declared != null) return strictNumericName(declared);
        if (expr instanceof Ast.UnaryExpr unary
                && Set.of("+", "-", "~").contains(unary.operator())) {
            return strictNumericSource(unary.operand(), env);
        }
        if (expr instanceof Ast.AwaitExpr awaited && !awaited.coreAdapter()) {
            // Immediate int await is identity, but erased INT alone is not
            // an exact width witness. Do not claim Future or projection width.
            return "int".equals(strictNumericSource(awaited.expression(), env)) ? "int" : null;
        }
        if (expr instanceof Ast.ConditionalExpr ternary) {
            String yes = strictNumericSource(ternary.whenTrue(), env);
            String no = strictNumericSource(ternary.whenFalse(), env);
            return yes != null && yes.equals(no) ? yes : null;
        }
        // Conservative literal and direct tagged-payload match join proof. Do not consult the outer
        // environment for a name declared or shadowed by an arm pattern/prefix.
        // Explicit result annotations alone cannot prove exact numeric width.
        if (expr instanceof Ast.MatchExpr match) {
            if (checkedIntMatchScopes.get(match) == env) return "int";
            String common = null;
            for (Ast.MatchValueArm arm : match.arms()) {
                // Signed literals are parsed as unary expressions. Prove
                // their width using only literal operands, never outer names.
                Ast.Expr value = arm.value();
                while (value instanceof Ast.UnaryExpr unary
                        && Set.of("+", "-").contains(unary.operator())) {
                    value = unary.operand();
                }
                String width;
                if (value instanceof Ast.LiteralExpr literal) {
                    width = literal.value() instanceof Long ? "int"
                            : literal.value() instanceof Double ? "float" : null;
                } else if (arm.prefixStatements().isEmpty()
                        && value instanceof Ast.NameExpr name
                        && arm.pattern() instanceof Ast.ConstructorPattern constructor
                        && constructor.arguments().size() == 1
                        && constructor.arguments().getFirst() instanceof Ast.BindingPattern binding
                        && name.name().equals(binding.name())) {
                    // Only a direct payload binder from an explicitly typed
                    // built-in Option/Result subject proves source width.
                    // No erased primitive, outer name or arm-local shadowing.
                    Ast.TypeRef source = strictSourceRef(match.subject(), env);
                    if (source == null || source.isBorrow() || source.inferArguments()) return null;
                    Ast.TypeRef payload = switch (constructor.constructor()) {
                        case "Some" -> source.name().equals("Option") && source.arguments().size() == 1
                                ? source.arguments().getFirst() : null;
                        case "Ok" -> source.name().equals("Result") && source.arguments().size() == 2
                                ? source.arguments().get(0) : null;
                        case "Err" -> source.name().equals("Result") && source.arguments().size() == 2
                                ? source.arguments().get(1) : null;
                        default -> null;
                    };
                    width = strictNumericName(payload);
                } else return null;
                // Do not manufacture a width witness from an annotation
                // whose checked contextual literal representation differs.
                if (arm.resultType() != null
                        && !java.util.Objects.equals(width, strictNumericName(arm.resultType()))) {
                    return null;
                }
                if (width == null || (common != null && !common.equals(width))) return null;
                common = width;
            }
            if (match.resultType() != null
                    && !java.util.Objects.equals(common, strictNumericName(match.resultType()))) {
                return null;
            }
            return common;
        }
        if (expr instanceof Ast.BinaryExpr arithmetic
                && (Set.of("+", "-", "*").contains(arithmetic.operator())
                    || (checkedI64Arithmetic && arithmetic.operator().equals("/")))) {
            String left = strictNumericSource(arithmetic.left(), env);
            String right = strictNumericSource(arithmetic.right(), env);
            return left != null && left.equals(right) ? left : null;
        }
        if (expr instanceof Ast.CallExpr linked && checkedLinkedIntCallScopes.get(linked) == env)
            return "int";
        if (expr instanceof Ast.CallExpr pipe && checkedTuplePipeIntScopes.get(pipe) == env)
            return "int";
        if (expr instanceof Ast.CallExpr memberCall && checkedFreshMethodWidths.containsKey(memberCall)) {
            return checkedFreshMethodWidths.get(memberCall);
        }
        if (expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.arguments().size() == 2) {
            String intrinsic = integerIntrinsicName(call, env);
            if (("rem".equals(intrinsic) || "mod".equals(intrinsic))
                    && "int".equals(strictNumericSource(call.arguments().get(0), env))
                    && "int".equals(strictNumericSource(call.arguments().get(1), env))) {
                return "int";
            }
        }
        if (expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr) {
            return strictNumericName(strictDirectCallReturnRef(call, env));
        }
        // Unknown / polymorphic / effectful scalar origins cannot prove width
        // merely because the erased type checker currently says INT or FLOAT.
        return null;
    }

    private Ast.TypeRef strictDirectCallReturnRef(Ast.CallExpr call, Env env) {
        // A lexical callable shadows the module function with the same name.
        if (!(call.callee() instanceof Ast.NameExpr fn) || env.lookup(fn.name()) != null
                || lexicalMethodOwnsCallName(call, env, fn.name())) return null;
        Ast.FunctionDecl target = findFunction(fn.name(), call.arguments().size());
        return target == null || !target.genericParameters().isEmpty() ? null : target.returnType();
    }

    // The parser represents a negative literal as unary minus of a positive
    // magnitude, except already-folded minimum-width literals. Contextual
    // specialization applies to this syntax, not arbitrary constant expressions
    // or a typed variable. Never negate Long.MIN_VALUE or fold multiple signs.
    private static Long contextualIntegerLiteral(Ast.Expr value) {
        if (value instanceof Ast.LiteralExpr literal && literal.value() instanceof Long n) {
            return n;
        }
        if (value instanceof Ast.UnaryExpr unary && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr magnitude
                && magnitude.value() instanceof Long n && n >= 0) {
            return -n;
        }
        return null;
    }

    /**
     * Narrow strict-mode scalar flow gate. Literal specialization is checked
     * against the declared width, never treated as a widening conversion of
     * an already typed source value. Legacy numeric assignment is untouched.
     */
    private void requireStrictNumericSourceAssignment(
            Ast.TypeRef expectedType, Ast.Expr value, Env env, String where) {
        if (!strictAttoEquality) return;
        requireKnownChannelAssignmentWidth(expectedType, value, env, where);
        String expected = strictNumericName(expectedType);
        if (expected == null) return;
        Long integerLiteral = contextualIntegerLiteral(value);
        if (integerLiteral != null
                && Set.of("i8", "i16", "i32", "i64", "u8", "u16",
                        "u32", "u64", "int", "uint", "bigint").contains(expected)) {
            long n = integerLiteral;
            boolean inRange = switch (expected) {
                case "i8" -> n >= Byte.MIN_VALUE && n <= Byte.MAX_VALUE;
                case "i16" -> n >= Short.MIN_VALUE && n <= Short.MAX_VALUE;
                case "i32" -> n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE;
                case "u8" -> n >= 0 && n <= 0xffL;
                case "u16" -> n >= 0 && n <= 0xffffL;
                case "u32" -> n >= 0 && n <= 0xffffffffL;
                case "u64", "uint" -> n >= 0;
                default -> true; // i64 / int / bigint, limited to parsed Long literals
            };
            if (inRange) return;
            throw new IllegalArgumentException(
                    "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE: "
                    + n + " does not fit " + expected + " in " + where);
        }
        if (value instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Double number
                && Set.of("f32", "f64", "float").contains(expected)) {
            // Unsuffixed floating literals are contextually rounded by IEEE-754
            // round-to-nearest ties-to-even; ordinary 0.1 -> f32 is valid.
            if (Double.isFinite(number)
                    && (!expected.equals("f32") || Float.isFinite(number.floatValue()))) return;
            throw new IllegalArgumentException(
                    "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE: "
                    + number + " overflows " + expected + " in " + where);
        }
        String actual = strictNumericSource(value, env);
        if (actual == null) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH: " + where
                    + " needs exact " + expected + " source provenance");
        }
        if (!expected.equals(actual)) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES: "
                    + "numeric source " + actual + " cannot flow to " + expected
                    + " in " + where + " without an explicit conversion");
        }
    }

    // Restricted first executable slice: strict source, resolved local root fnc,
    // Copy int/bool finite products, no generic/actor/virtual/async target.
    private Type checkDirectNamedCallV1(Ast.CallExpr call, Env env, Set<String> generics, Type self) {
        if (!strictAttoEquality || currentFunction == null || currentClassOwner != null
                || currentActorKind != Ast.ActorKind.NONE
                || !(call.callee() instanceof Ast.NameExpr name)
                || env.lookup(name.name()) != null || importedFunctions.containsKey(name.name())
                || !Parser.ROOT_MODULE.equals(unqualifiedFunctionOwners.get(name.name()))) {
            throw DirectNamedCallV1.unsupported();
        }
        Ast.FunctionDecl target = findFunction(name.name(), call.arguments().size());
        if (target == null || target != findQualifiedFunction(Parser.ROOT_MODULE + "." + name.name(), call.arguments().size())) {
            throw DirectNamedCallV1.unsupported();
        }
        List<Ast.NamedArgExpr> checkedPuns = new ArrayList<>();
        CheckedCallPlan binding = DirectNamedCallV1.bind(call, target, named -> {
            if (!DirectNamedCallV1.supportsLexicalPunType(strictSourceRef(named.value(), env))) return false;
            checkedPuns.add(named);
            return true;
        });
        List<Ast.Expr> values = DirectNamedCallV1.sourceArguments(call);
        List<Ast.Param> params = DirectNamedCallV1.sourceParameters(target, binding);
        Type result = checkGenericCallable(List.of(), params, target.returnType(), values,
                env, generics, self, null, Map.of(), "function " + name.name());
        for (int i = 0; i < values.size(); i++) {
            requireNamedProductSource(params.get(i).type(), values.get(i), env);
        }
        rejectImplicitClassCallable(name.name());
        recordStaticFunctionCall(target);
        var dispatch = new CheckedDispatchPlansV1.Plan(AotDispatchPlannerV1.CallKind.FREE_FUNCTION,
                AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL, name.name(), target.parameters().size(),
                target, null, null, binding, checkedPuns);
        dispatch.requireCallShape(call);
        var previous = checkedDispatchPlans.putIfAbsent(call, dispatch);
        if (previous != null && !dispatch.sameTargets(previous)) {
            throw new IllegalStateException("inconsistent checked named call");
        }
        return result;
    }

    private void requireNamedProductSource(Ast.TypeRef expected, Ast.Expr value, Env env) {
        if (expected.isTupleType()) {
            if (value instanceof Ast.TupleExpr tuple) {
                if (tuple.elements().size() != expected.arguments().size()) throw DirectNamedCallV1.unsupported();
                for (int i = 0; i < tuple.elements().size(); i++) {
                    requireNamedProductSource(expected.arguments().get(i), tuple.elements().get(i), env);
                }
            } else if (!expected.equals(strictSourceRef(value, env))) {
                throw DirectNamedCallV1.unsupported();
            }
        } else {
            requireStrictNumericSourceAssignment(expected, value, env, "named call argument");
        }
    }

    private void checkStrictNumericCallArguments(
            Ast.FunctionDecl target, List<Ast.Expr> arguments, Env env) {
        if (!strictAttoEquality || !target.genericParameters().isEmpty()
                || target.parameters().size() != arguments.size()) return;
        for (int i = 0; i < arguments.size(); i++) {
            requireStrictNumericSourceAssignment(
                    target.parameters().get(i).type(), arguments.get(i), env,
                    "argument " + (i + 1) + " to " + target.name());
        }
    }

    private void requireStrictNumericEqualitySourceTypes(
            Ast.Expr left, Ast.Expr right, Env env) {
        String leftSource = strictNumericSource(left, env);
        String rightSource = strictNumericSource(right, env);
        if (leftSource == null || rightSource == null) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH: equality requires "
                    + "statically proven exact scalar source types; got "
                    + leftSource + " and " + rightSource);
        }
        if (!leftSource.equals(rightSource)) {
            throw new IllegalArgumentException(
                    "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES: "
                    + leftSource + " and " + rightSource + "; explicit conversion required");
        }
    }

    private void requireEqualityComparable(Type left, Type right) {
        Type a = deref(left);
        Type b = deref(right);
        if (strictAttoEquality
                && (Types.containsUncertainType(a) || Types.containsUncertainType(b))) {
            // Generic/unknown equality is not AOT-safe until all generic
            // instantiations are specialized with a statically proven Eq
            // contract. Do not let permissive legacy overlap hide the gap.
            throw new IllegalArgumentException("ATTO_STRICT_UNRESOLVED_EQUALITY_TYPE: "
                    + a + " and " + b);
        }
        if (Types.isNumeric(a) && Types.isNumeric(b)) {
            if (strictAttoEquality && !a.equals(b)) {
                throw new IllegalArgumentException("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES: "
                        + a + " and " + b + "; explicit conversion required");
            }
            return;
        }
        if (isStringLike(a) && isStringLike(b)) return;
        if (typesMayOverlap(a, b) || assignable(a, b) || assignable(b, a)) return;
        throw new IllegalArgumentException(
                "equality operands have disjoint value domains: " + left + " and " + right);
    }

    private void requireIdentityBearing(Type type, String where) {
        Type value = deref(type);
        if (value instanceof Union union) {
            for (Type option : union.options()) requireIdentityBearing(option, where);
            return;
        }

        boolean valueSemanticAggregate = value instanceof Record
                || value instanceof Tuple
                || value instanceof Function;
        boolean valueSemanticNamed = value instanceof Named named
                && (named.name().equals("Option")
                    || named.name().equals("Result")
                    || named.name().equals("IteratorResult")
                    || (nominalEnums != null
                            && (nominalEnums.enums().containsKey(named.name())
                                    || nominalEnums.caseOrNull(named.name()) != null)));

        if (value instanceof Primitive || value instanceof StringLiteral
                || value instanceof ClassNamespace || value instanceof Generic
                || value == Unknown.INSTANCE
                || valueSemanticAggregate
                || valueSemanticNamed) {
            throw new IllegalArgumentException(
                    where + " must be an identity-bearing reference/handle value, but found " + value);
        }
    }

    private Record classShape(Ast.ClassDecl klass, Set<Ast.ClassDecl> stack) {
        Record cached = classShapeCache.get(klass);
        if (cached != null) return cached;
        if (!stack.add(klass)) throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        Map<String, Type> members = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent != null) {
                Map<String, Type> parentBindings = parentBindings(parentRef, klass, parent);
                for (Map.Entry<String, Type> inherited : classShape(parent, stack).members().entrySet()) {
                    mergeMember(members, inherited.getKey(), substituteGenerics(inherited.getValue(), parentBindings),
                            "multiple inheritance of " + klass.name());
                }
            }
        }
        Set<String> generics = Set.copyOf(klass.genericParameters());
        Type self = new SelfType(nominalClassType(klass));
        for (Ast.FieldDecl field : klass.fields()) mergeMember(members, field.name(), classFieldType(klass, field), "class " + klass.name());
        for (Ast.MethodDecl method : klass.methods()) {
            if (method.isStatic()) continue;
            mergeMember(members,
                    methodContractKey(method.name(), method.arity(), method.genericParameters().size()),
                    callableContractType(method.genericParameters(), method.parameters(), method.returnType(), method.async(), false, generics, self),
                    "class " + klass.name());
        }
        stack.remove(klass);
        Record result = Record.contract(members);
        classShapeCache.put(klass, result);
        return result;
    }

    private Record publicClassShape(Ast.ClassDecl klass, Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        Map<String, Type> members = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent != null) {
                Map<String, Type> parentBindings = parentBindings(parentRef, klass, parent);
                for (Map.Entry<String, Type> inherited : publicClassShape(parent, stack).members().entrySet()) {
                    mergeMember(members, inherited.getKey(), substituteGenerics(inherited.getValue(), parentBindings),
                            "public inheritance of " + klass.name());
                }
            }
        }
        Set<String> generics = Set.copyOf(klass.genericParameters());
        Type self = new SelfType(nominalClassType(klass));
        for (Ast.FieldDecl field : klass.fields()) {
            if (field.visibility() == Ast.Visibility.PUBLIC) mergeMember(members, field.name(), classFieldType(klass, field), "class " + klass.name());
        }
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isStatic() && method.visibility() == Ast.Visibility.PUBLIC) {
                mergeMember(members,
                        methodContractKey(method.name(), method.arity(), method.genericParameters().size()),
                        callableContractType(method.genericParameters(), method.parameters(), method.returnType(), method.async(), false, generics, self),
                        "class " + klass.name());
            }
        }
        stack.remove(klass);
        return Record.contract(members);
    }

    private Record interfaceShape(Ast.InterfaceDecl iface, Set<String> generics, Set<Ast.InterfaceDecl> stack) {
        // Actor-only contracts are never ordinary structural interfaces. Even a
        // future direct caller or inherited shape must not bypass admission.
        if (iface.declarationKind() == Ast.InterfaceKind.ACTOR_CONTRACT) {
            throw new IllegalArgumentException(
                    "ACTOR_CONTRACT_WITNESS_UNSUPPORTED: actor-only contract cannot project a structural shape: "
                            + iface.name());
        }
        if (!stack.add(iface)) throw new IllegalArgumentException("interface inheritance cycle involving '" + iface.name() + "'");
        Map<String, Type> members = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent == null) throw new IllegalArgumentException("unknown parent interface '" + parentRef.name() + "' for " + iface.name());
            if (iface.moduleContract() != parent.moduleContract()) {
                throw new IllegalArgumentException(
                        (iface.moduleContract() ? "module contract '" : "interface '") + iface.name()
                                + "' cannot extend " + (parent.moduleContract() ? "module contract '" : "interface '")
                                + parent.name() + "' across the interface/contract boundary");
            }
            Type resolvedParent = iface.moduleContract() ? resolveModuleContractRef(parentRef, parent, generics) : resolve(parentRef, generics, null);
            if (!(resolvedParent instanceof Named parentType)) {
                throw new IllegalArgumentException("parent interface must resolve to a named type");
            }
            Map<String, Type> parentBindings = genericBindings(parent.genericParameters(), parentType.arguments(),
                    "interface " + parent.name());
            for (Map.Entry<String, Type> inherited : interfaceShape(parent, Set.copyOf(parent.genericParameters()), stack).members().entrySet()) {
                mergeMember(members, inherited.getKey(), substituteGenerics(inherited.getValue(), parentBindings),
                        "interface inheritance of " + iface.name());
            }
        }
        Type interfaceSelf = new SelfType(nominalInterfaceType(iface));
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn) {
                mergeMember(members,
                        methodContractKey(fn.name(), fn.parameters().size(), fn.genericParameters().size()),
                        callableContractType(fn.genericParameters(), fn.parameters(), fn.returnType(), false, false, generics, interfaceSelf),
                        "interface " + iface.name());
            } else if (member instanceof Ast.InterfaceFieldDecl field) {
                mergeMember(members, field.name(), resolve(field.type(), generics, null), "interface " + iface.name());
            }
        }
        stack.remove(iface);
        return Record.contract(members);
    }

    private Named inferConstructedClassType(
            Ast.ClassDecl klass,
            List<Ast.Expr> arguments,
            Env env,
            Set<String> callerGenerics,
            Type callerSelf) {
        if (klass.genericParameters().isEmpty()) {
            throw new IllegalArgumentException("class " + klass.name() + " is not generic; remove <>");
        }

        Named patternType = nominalClassType(klass);
        Map<String, Type> bindings = new HashMap<>();
        Set<String> classGenericNames = Set.copyOf(klass.genericParameters());

        Ast.ConstructorDecl constructor = klass.constructor();
        if (constructor != null) {
            if (arguments.size() != constructor.arity()) {
                throw new IllegalArgumentException(
                        "constructor for " + klass.name() + " expects "
                                + constructor.arity() + " argument(s), got " + arguments.size());
            }
            for (int i = 0; i < arguments.size(); i++) {
                Type parameterPattern = resolveParam(
                        constructor.parameters().get(i),
                        classGenericNames,
                        patternType);
                Type actual = widenLiteralForInference(typeOf(arguments.get(i), env, callerGenerics, callerSelf));
                inferGenericBindings(
                        parameterPattern,
                        actual,
                        bindings,
                        Set.of(),
                        "constructor " + klass.name());
            }
        } else {
            List<ResolvedField> fields =
                    effectiveFieldTargets(klass, patternType, new LinkedHashSet<>());
            if (arguments.size() > fields.size()) {
                throw new IllegalArgumentException(
                        "constructor for " + klass.name() + " received too many positional fields");
            }
            for (int i = 0; i < arguments.size(); i++) {
                ResolvedField resolvedField = fields.get(i);
                Type fieldPattern = resolve(
                        resolvedField.field().type(),
                        Set.copyOf(resolvedField.owner().genericParameters()),
                        resolvedField.ownerType());
                fieldPattern = substituteGenerics(
                        fieldPattern,
                        classGenericBindings(resolvedField.owner(), resolvedField.ownerType()));
                Type actual = typeOf(arguments.get(i), env, callerGenerics, callerSelf);
                inferGenericBindings(
                        fieldPattern,
                        actual,
                        bindings,
                        Set.of(),
                        "constructor " + klass.name());
            }
        }

        List<Type> inferred = new ArrayList<>(klass.genericParameters().size());
        for (String generic : klass.genericParameters()) {
            Type bound = bindings.get(generic);
            if (bound == null || containsGenericNamed(bound, classGenericNames)) {
                throw new IllegalArgumentException(
                        "cannot infer class generic '" + generic + "' for constructor "
                                + klass.name() + "<>; provide explicit type arguments");
            }
            inferred.add(bound);
        }
        return new Named(qualifiedClassName(klass), inferred);
    }

    private Map<String, Type> genericBindings(List<String> names, List<Type> arguments, String owner) {
        if (names.size() != arguments.size()) {
            throw new IllegalArgumentException(owner + " expects " + names.size() + " type argument(s), got " + arguments.size());
        }
        Map<String, Type> result = new HashMap<>();
        for (int i = 0; i < names.size(); i++) result.put(names.get(i), arguments.get(i));
        return result;
    }

    private Map<String, Type> parentBindings(Ast.TypeRef parentRef, Ast.ClassDecl child, Ast.ClassDecl parent) {
        Type resolved = resolve(parentRef, Set.copyOf(child.genericParameters()), nominalClassType(child));
        if (!(resolved instanceof Named named)) throw new IllegalArgumentException("parent class must resolve to a named type");
        return genericBindings(parent.genericParameters(), named.arguments(), "class " + parent.name());
    }

    private Named concreteParentType(Ast.TypeRef parentRef, Ast.ClassDecl child, Named childType) {
        Type parentPattern = resolve(parentRef, Set.copyOf(child.genericParameters()), nominalClassType(child));
        Type concrete = substituteGenerics(parentPattern, classGenericBindings(child, childType));
        if (!(concrete instanceof Named named)) throw new IllegalArgumentException("parent class must resolve to a named type");
        return named;
    }

    private Type classFieldType(Ast.ClassDecl klass, Ast.FieldDecl field) {
        Set<String> generics = Set.copyOf(klass.genericParameters());
        if (field.type() != null) {
            // Resolve a public imported field under its *own* defining module's
            // private type aliases. Never expose those aliases in importer code.
            Map<String, Ast.TypeAliasDecl> previous = resolvingLinkedFieldAliases;
            resolvingLinkedFieldAliases = linkedClassAliases.getOrDefault(klass, Map.of());
            try {
                return resolve(field.type(), generics, null);
            } finally {
                resolvingLinkedFieldAliases = previous;
            }
        }
        if (field.initializer() == null) {
            throw new IllegalArgumentException("inferred field '" + klass.name() + "." + field.name()
                    + "' requires an initializer");
        }
        return typeOf(field.initializer(), new Env(null), generics, null);
    }

    private void validateFieldLayout(Ast.ClassDecl klass) {
        collectFieldLayout(
                klass,
                nominalClassType(klass),
                new LinkedHashMap<>(),
                new LinkedHashSet<>());
    }

    private void collectFieldLayout(
            Ast.ClassDecl klass,
            Named concreteType,
            Map<String, ResolvedField> fields,
            Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) {
            throw new IllegalArgumentException(
                    "inheritance cycle involving class '" + klass.name() + "'");
        }

        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Named parentType = concreteParentType(parentRef, klass, concreteType);
            collectFieldLayout(parent, parentType, fields, stack);
        }

        Set<String> localNames = new LinkedHashSet<>();
        for (Ast.FieldDecl field : klass.fields()) {
            if (!localNames.add(field.name())) {
                throw new IllegalArgumentException(
                        "duplicate field '" + klass.name() + "." + field.name() + "'");
            }

            ResolvedField candidate = new ResolvedField(klass, concreteType, field);
            ResolvedField previous = fields.putIfAbsent(field.name(), candidate);
            if (previous != null
                    && (previous.owner() != candidate.owner()
                            || !previous.ownerType().equals(candidate.ownerType()))) {
                throw new IllegalArgumentException(
                        "field '" + klass.name() + "." + field.name()
                                + "' collides with inherited field slot "
                                + previous.owner().name() + previous.ownerType().arguments()
                                + "; class storage field names must be unique across inheritance "
                                + "and generic diamond paths must use the same concrete instantiation");
            }
        }

        stack.remove(klass);
    }

    private List<ResolvedField> effectiveFieldTargets(Ast.ClassDecl klass, Named concreteType, Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        LinkedHashMap<String, ResolvedField> fields = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Named parentType = concreteParentType(parentRef, klass, concreteType);
            for (ResolvedField field : effectiveFieldTargets(parent, parentType, stack)) fields.putIfAbsent(field.field().name(), field);
        }
        for (Ast.FieldDecl field : klass.fields()) fields.put(field.name(), new ResolvedField(klass, concreteType, field));
        stack.remove(klass);
        return List.copyOf(fields.values());
    }

    private ResolvedField findFieldTarget(Ast.ClassDecl klass, Named concreteType, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.FieldDecl field : klass.fields()) {
            if (field.name().equals(name)) {
                seen.remove(klass);
                return new ResolvedField(klass, concreteType, field);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Named parentType = concreteParentType(parentRef, klass, concreteType);
            ResolvedField result = findFieldTarget(parent, parentType, name, seen);
            if (result != null) {
                seen.remove(klass);
                return result;
            }
        }
        seen.remove(klass);
        return null;
    }

    private ResolvedMethod findMethodTarget(Ast.ClassDecl klass, Named concreteType, String name, int arity, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (CallableSelector.instance(name, arity).matches(method)) {
                seen.remove(klass);
                return new ResolvedMethod(klass, concreteType, method);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Named parentType = concreteParentType(parentRef, klass, concreteType);
            ResolvedMethod result = findMethodTarget(parent, parentType, name, arity, seen);
            if (result != null) {
                seen.remove(klass);
                return result;
            }
        }
        seen.remove(klass);
        return null;
    }

    private List<Ast.MethodDecl> findMethodsByName(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return List.of();
        LinkedHashMap<Integer, Ast.MethodDecl> methods = new LinkedHashMap<>();
        for (Ast.MethodDecl method : klass.methods()) {
            CallableSelector selector = CallableSelector.of(method);
            if (selector.kind() == CallableSelector.Kind.INSTANCE && selector.name().equals(name)) {
                methods.put(selector.arity(), method);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            for (Ast.MethodDecl method : findMethodsByName(parent, name, seen)) methods.putIfAbsent(method.arity(), method);
        }
        seen.remove(klass);
        return List.copyOf(methods.values());
    }

    private Named concreteInterfaceParentType(
            Ast.TypeRef parentRef,
            Ast.InterfaceDecl child,
            Named childType) {
        Type parentPattern = resolve(parentRef, Set.copyOf(child.genericParameters()), null);
        Type concrete = substituteGenerics(
                parentPattern,
                genericBindings(child.genericParameters(), childType.arguments(), "interface " + child.name()));
        if (!(concrete instanceof Named named)) {
            throw new IllegalArgumentException("parent interface must resolve to a named type");
        }
        return named;
    }

    private ResolvedInterfaceFunction findInterfaceFunctionTarget(
            Ast.InterfaceDecl iface,
            Named concreteType,
            String name,
            int arity,
            Set<Ast.InterfaceDecl> seen) {
        if (!seen.add(iface)) return null;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn
                    && fn.name().equals(name)
                    && fn.parameters().size() == arity) {
                seen.remove(iface);
                return new ResolvedInterfaceFunction(iface, concreteType, fn);
            }
        }
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent == null) {
                throw new IllegalArgumentException(
                        "unknown parent interface '" + parentRef.name() + "' for " + iface.name());
            }
            Named parentType = concreteInterfaceParentType(parentRef, iface, concreteType);
            ResolvedInterfaceFunction result = findInterfaceFunctionTarget(
                    parent, parentType, name, arity, seen);
            if (result != null) {
                seen.remove(iface);
                return result;
            }
        }
        seen.remove(iface);
        return null;
    }

    private boolean hasInterfaceFunctionNamed(
            Ast.InterfaceDecl iface,
            String name,
            Set<Ast.InterfaceDecl> seen) {
        if (!seen.add(iface)) return false;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn && fn.name().equals(name)) {
                seen.remove(iface);
                return true;
            }
        }
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent != null && hasInterfaceFunctionNamed(parent, name, seen)) {
                seen.remove(iface);
                return true;
            }
        }
        seen.remove(iface);
        return false;
    }

    private void collectInstanceMethodNames(
            Ast.ClassDecl klass,
            Set<String> names,
            Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return;
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isStatic()) names.add(method.name());
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent != null) collectInstanceMethodNames(parent, names, seen);
        }
        seen.remove(klass);
    }

    /** Collect nominal actor requirements from this contract and its parents. */
    private void collectModuleContractActorNames(
            Ast.InterfaceDecl iface,
            Set<String> names,
            Set<Ast.InterfaceDecl> seen) {
        if (!seen.add(iface)) return;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceActorDecl actor) names.add(actor.name());
        }
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent != null && parent.moduleContract()) {
                collectModuleContractActorNames(parent, names, seen);
            }
        }
        // Keep completed ancestors visited: this traversal accumulates a set of names.
    }

    private void collectInterfaceFieldNames(
            Ast.InterfaceDecl iface,
            Set<String> names,
            Set<Ast.InterfaceDecl> seen) {
        if (!seen.add(iface)) return;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFieldDecl field) names.add(field.name());
        }
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent != null) collectInterfaceFieldNames(parent, names, seen);
        }
        // Keep completed ancestors visited: this traversal accumulates a set of names.
    }

    private void collectInterfaceMethodNames(
            Ast.InterfaceDecl iface,
            Set<String> names,
            Set<Ast.InterfaceDecl> seen) {
        if (!seen.add(iface)) return;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl fn) names.add(fn.name());
        }
        for (Ast.TypeRef parentRef : iface.parents()) {
            Ast.InterfaceDecl parent = findInterface(parentRef.name());
            if (parent != null) collectInterfaceMethodNames(parent, names, seen);
        }
        // Keep completed ancestors visited: this traversal accumulates a set of names.
    }

    private void requireClassMemberVisible(
            Ast.Visibility visibility,
            Ast.ClassDecl owner,
            String kind,
            String name) {
        if (visibility == Ast.Visibility.PRIVATE && currentClassOwner != owner) {
            throw new IllegalArgumentException(
                    (strictAttoEquality ? "E_PRIVATE: " : "")
                            + "private " + kind + " '" + owner.name() + "." + name
                            + "' is accessible only from code declared in class " + owner.name());
        }
    }

    private Ast.ClassDecl findDeclaringClass(
            Ast.ClassDecl klass,
            Ast.MethodDecl target,
            Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (method == target) {
                seen.remove(klass);
                return klass;
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Ast.ClassDecl owner = findDeclaringClass(parent, target, seen);
            if (owner != null) {
                seen.remove(klass);
                return owner;
            }
        }
        seen.remove(klass);
        throw new IllegalStateException(
                "cannot find declaring class for method '" + target.name() + "'");
    }

    private Ast.MethodDecl findStaticFunction(Ast.ClassDecl klass, String name, int arity, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (CallableSelector.staticFunction(name, arity).matches(method)) {
                seen.remove(klass);
                return method;
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Ast.MethodDecl candidate = findStaticFunction(parent, name, arity, seen);
            if (candidate != null) {
                seen.remove(klass);
                return candidate;
            }
        }
        seen.remove(klass);
        return null;
    }

    private List<Ast.MethodDecl> findStaticFunctionsByName(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return List.of();
        LinkedHashMap<Integer, Ast.MethodDecl> functions = new LinkedHashMap<>();
        for (Ast.MethodDecl method : klass.methods()) {
            CallableSelector selector = CallableSelector.of(method);
            if (selector.kind() == CallableSelector.Kind.STATIC && selector.name().equals(name)) {
                functions.put(selector.arity(), method);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            for (Ast.MethodDecl fn : findStaticFunctionsByName(parent, name, seen)) functions.putIfAbsent(fn.arity(), fn);
        }
        seen.remove(klass);
        return List.copyOf(functions.values());
    }

    private Map<CallableSelector, CallableTarget> effectiveCallableTargets(
            Ast.ClassDecl klass,
            Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) {
            throw new IllegalArgumentException("inheritance cycle involving class '" + klass.name() + "'");
        }

        Map<CallableSelector, CallableTarget> local = new LinkedHashMap<>();
        for (Ast.MethodDecl method : klass.methods()) {
            CallableSelector selector = CallableSelector.of(method);
            CallableTarget previous = local.putIfAbsent(selector, new CallableTarget(klass, method));
            if (previous != null) {
                throw new IllegalArgumentException(
                        "duplicate callable slot '" + selector.mangledName() + "' on class '" + klass.name() + "'");
            }
        }

        Map<CallableSelector, CallableTarget> effective = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
            if (parent == null) continue;
            Map<CallableSelector, CallableTarget> parentTargets =
                    effectiveCallableTargets(parent, stack);
            for (Map.Entry<CallableSelector, CallableTarget> entry : parentTargets.entrySet()) {
                CallableSelector selector = entry.getKey();
                if (local.containsKey(selector)) continue;

                CallableTarget previous = effective.putIfAbsent(selector, entry.getValue());
                if (previous != null && previous.method() != entry.getValue().method()) {
                    String label = selector.kind() == CallableSelector.Kind.STATIC
                            ? "static function" : "method";
                    throw new IllegalArgumentException(
                            "ambiguous inherited " + label + " slot '"
                                    + selector.name() + "' with arity " + selector.arity()
                                    + " on class '" + klass.name()
                                    + "'; declare an explicit " + label
                                    + " with that arity on the child");
                }
            }
        }

        effective.putAll(local);
        stack.remove(klass);
        return effective;
    }

    /** Compiler-reserved class markers recorded by the parser as annotations. */
    public static boolean hasClassMarker(Ast.ClassDecl klass, String marker) {
        return klass.annotations().stream().anyMatch(annotation -> annotation.name().equals(marker));
    }

    /**
     * Sealed class hierarchies (ported from oreslang-source.java #1023): a
     * sealed class is closed inside its compilation unit and module, every
     * direct subclass must itself be sealed, non-sealed or final, a final
     * class cannot be extended, and a sealed class needs at least one direct
     * subclass. Imported subclasses can never extend a sealed parent.
     */
    /**
     * throws(...)/raises(...)/panics(...) clauses in this unit must name the
     * built-in Error or a declared Error subclass; an unknown effect type would
     * otherwise be erased unchecked (defer-recover-unwind-v1).
     */
    private void validateDeclaredEffects(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    requireErrorEffects(fn.effects(), "function '" + fn.name() + "'");
                } else if (declaration instanceof Ast.ClassDecl klass) {
                    for (Ast.MethodDecl method : klass.methods()) {
                        requireErrorEffects(method.effects(), "method '" + klass.name() + "." + method.name() + "'");
                    }
                } else if (declaration instanceof Ast.InterfaceDecl iface) {
                    for (Ast.InterfaceMember member : iface.members()) {
                        if (member instanceof Ast.InterfaceFunctionDecl fn) {
                            requireErrorEffects(fn.effects(), "interface method '" + iface.name() + "." + fn.name() + "'");
                        }
                    }
                }
            }
        }
    }

    private void requireErrorEffects(Ast.EffectSpec effects, String owner) {
        if (effects == null || effects.isEmpty()) return;
        List<Ast.TypeRef> declared = new ArrayList<>();
        declared.addAll(effects.throwsTypes());
        declared.addAll(effects.raisesTypes());
        declared.addAll(effects.panicsTypes());
        for (Ast.TypeRef effect : declared) {
            boolean known = effect.arguments().isEmpty() && !effect.inferArguments()
                    && isErrorType(new Named(effect.name(), List.of()));
            if (!known) {
                throw new IllegalArgumentException("checked exceptional effect '" + effect.name()
                        + "' on " + owner + " must name Error or a declared Error subclass");
            }
        }
    }

    /** @Serializable classes may only hold serializable values (checked, not inert). */
    private void validateSerializableClasses() {
        for (Ast.ClassDecl klass : classOwners.keySet()) {
            if (klass.annotations().stream().noneMatch(a -> a.name().equals("Serializable"))) continue;
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException("@Serializable cannot annotate actor '" + klass.name() + "'");
            }
            for (Ast.FieldDecl field : klass.fields()) {
                if (!serializableTypeRef(field.type(), new java.util.HashSet<>())) {
                    throw new IllegalArgumentException("@Serializable class '" + klass.name()
                            + "' field '" + field.name() + "' has a non-serializable type");
                }
            }
        }
    }

    private boolean serializableTypeRef(Ast.TypeRef type, Set<String> visiting) {
        if (type == null || type.isBorrow()) return false;
        String name = type.name();
        if (Set.of("int", "float", "bool", "string", "decimal").contains(name)) return true;
        if (Set.of("Option", "List", "Array").contains(name) && type.arguments().size() == 1) {
            return serializableTypeRef(type.arguments().getFirst(), visiting);
        }
        if (name.equals("Map") && type.arguments().size() == 2) {
            return serializableTypeRef(type.arguments().get(0), visiting)
                    && serializableTypeRef(type.arguments().get(1), visiting);
        }
        Ast.ClassDecl nested = findClass(name);
        return nested != null && type.arguments().isEmpty() && visiting.add(name)
                && nested.annotations().stream().anyMatch(a -> a.name().equals("Serializable"));
    }

    private void validateSealedHierarchies() {
        Map<Ast.ClassDecl, Set<String>> classChildren = new IdentityHashMap<>();
        for (Ast.ClassDecl klass : classOwners.keySet()) {
            boolean sealed = hasClassMarker(klass, "$Sealed");
            boolean isFinal = hasClassMarker(klass, "$Final");
            boolean nonSealed = hasClassMarker(klass, "$NonSealed");
            if ((sealed ? 1 : 0) + (isFinal ? 1 : 0) + (nonSealed ? 1 : 0) > 1) {
                throw new IllegalArgumentException("class '" + klass.name()
                        + "' may be only one of sealed, non-sealed or final");
            }
            if (isFinal && klass.isAbstract()) {
                throw new IllegalArgumentException("class '" + klass.name() + "' cannot be both abstract and final");
            }
            if (klass.actorKind() != Ast.ActorKind.NONE && (sealed || isFinal || nonSealed)) {
                throw new IllegalArgumentException("sealed/final actor class hierarchies are not enabled");
            }
            boolean sealedParent = false;
            for (Ast.TypeRef parentRef : klass.parents()) {
                Ast.ClassDecl parent = resolveClassParent(parentRef, klass);
                if (parent == null) continue; // Object/List builtin marker
                if (hasClassMarker(parent, "$Final")) {
                    throw new IllegalArgumentException("final class '" + parent.name()
                            + "' cannot be extended by '" + klass.name() + "'");
                }
                if (hasClassMarker(parent, "$Sealed")) {
                    sealedParent = true;
                    String parentModule = classOwners.get(parent);
                    String childModule = classOwners.get(klass);
                    if (parentModule == null || childModule == null || !parentModule.equals(childModule)) {
                        throw new IllegalArgumentException("sealed class '" + parent.name()
                                + "' permits only same-module direct subclasses");
                    }
                    if (!sealed && !isFinal && !nonSealed) {
                        throw new IllegalArgumentException("direct subclass '" + klass.name()
                                + "' of sealed class '" + parent.name()
                                + "' must be declared sealed, non-sealed or final");
                    }
                    classChildren.computeIfAbsent(parent, ignored -> new LinkedHashSet<>()).add(klass.name());
                }
            }
            if (nonSealed && !sealedParent) {
                throw new IllegalArgumentException("non-sealed class '" + klass.name()
                        + "' must directly extend a sealed class");
            }
        }
        for (Ast.ClassDecl klass : classOwners.keySet()) {
            if (hasClassMarker(klass, "$Sealed") && classChildren.getOrDefault(klass, Set.of()).isEmpty()) {
                throw new IllegalArgumentException("sealed class '" + klass.name()
                        + "' must have at least one direct subclass in the same module");
            }
        }
    }

    private Ast.ClassDecl resolveClassParent(Ast.TypeRef parentRef, Ast.ClassDecl child) {
        if (parentRef.name().equals("Object") || parentRef.name().equals("List")) return null;
        if (parentRef.name().equals("obj") || parentRef.name().equals("arr")) throw new IllegalArgumentException("inline obj/arr values cannot be subclassed; extend Object or List instead");
        Ast.ClassDecl parent = findClass(parentRef.name());
        if (parent == null) throw new IllegalArgumentException("unknown parent class '" + parentRef.name() + "' for " + child.name());
        if (parent == child) throw new IllegalArgumentException("class '" + child.name() + "' cannot extend itself");
        return parent;
    }

    private void mergeMember(Map<String, Type> members, String name, Type type, String owner) {
        Type existing = members.get(name);
        boolean methodSlot = name.contains("$arity") && existing instanceof Function && type instanceof Function;
        boolean compatible = methodSlot ? existing.equals(type)
                : existing == null || (assignable(existing, type) && assignable(type, existing));
        if (!compatible) {
            throw new IllegalArgumentException("conflicting member '" + name + "' in " + owner + ": " + existing + " vs " + type);
        }
        members.put(name, type);
    }

    /**
     * `trap` yields Result<T, Error>. A value that is already Result<T, E> is
     * not wrapped again: it becomes Result<T, E | Error>, where a caught throw
     * is Err(Error) and the value's own Err(E) passes through unchanged.
     */
    private Type trapResult(boolean trapped, Type result) {
        return trapped ? trapResultType(result) : result;
    }

    private static final Named TRAP_ERROR = new Named("Error", List.of());

    private Type trapResultType(Type inner) {
        if (inner instanceof Named named && named.name().equals("Result")
                && named.arguments().size() == 2) {
            Type error = named.arguments().get(1);
            boolean acceptsError = error == Unknown.INSTANCE
                    || (error instanceof Named e && e.arguments().isEmpty()
                        && Set.of("Error", "Any", "Object").contains(e.name()));
            if (acceptsError) return inner;
            return new Named("Result", List.of(named.arguments().get(0),
                    Types.unionOf(error, TRAP_ERROR)));
        }
        return new Named("Result", List.of(inner, TRAP_ERROR));
    }

    /** Async trap callables settle their Future with the trap result. */
    private Type trappedCallableResult(boolean trapped, boolean async, boolean suspends,
            boolean generator, Type result) {
        if (!trapped || generator) {
            return trapResult(trapped, callableResult(async, suspends, generator, result));
        }
        return callableResult(async, suspends, false, trapResultType(result));
    }

    /** Function and module member signatures have already lifted their return into Future.
     * Keep the Result inside the Future, never Result<Future<T>, Error>.
     */
    private Type trapWrappedCallType(boolean async, Type lifted) {
        if (!async) return trapResultType(lifted);
        if (!(lifted instanceof Named future) || !future.name().equals("Future")
                || future.arguments().size() != 1) {
            throw new IllegalStateException("async trap callable signature requires Future<T>");
        }
        return new Named("Future", List.of(trapResultType(future.arguments().getFirst())));
    }

    private Function trapFunctionType(Ast.FunctionDecl fn, Set<String> generics, Type self) {
        Function raw = functionType(
                fn.parameters(),
                fn.returnType(),
                fn.async(),
                fn.suspends(),
                fn.generator(),
                generics,
                self);
        if (!fn.trapped()) return raw;
        return new Function(
                raw.parameters(),
                raw.mutableParameters(),
                raw.async(),
                trapWrappedCallType(fn.async(), raw.result()),
                raw.effects());
    }

    private Type generatorYieldType(boolean async, Type declared) {
        if (!(declared instanceof Named named) || named.arguments().size() != 1) {
            return declared;
        }

        String name = named.name();
        boolean syncProtocol = name.equals("Iterator") || name.equals("Generator");
        boolean asyncProtocol = name.equals("AsyncIterator") || name.equals("AsyncGenerator");

        if (async && asyncProtocol) return named.arguments().getFirst();
        if (!async && syncProtocol) return named.arguments().getFirst();

        if (syncProtocol || asyncProtocol) {
            throw new IllegalArgumentException(
                    (async ? "async " : "")
                            + "generator return protocol must be "
                            + (async ? "AsyncIterator<T>" : "Iterator<T>")
                            + ", not " + declared);
        }
        return declared;
    }

    private Type callableResult(boolean async, boolean suspends, boolean generator, Type result) {
        if (generator) {
            boolean asyncProtocol = async || suspends;
            Type element = generatorYieldType(asyncProtocol, result);
            return new Named(asyncProtocol ? "AsyncIterator" : "Iterator", List.of(element));
        }
        return async ? new Named("Future", List.of(result)) : result;
    }

    private Type callableResult(boolean async, boolean generator, Type result) {
        return callableResult(async, false, generator, result);
    }

    private Function functionType(
            List<Ast.Param> params,
            Ast.TypeRef returns,
            boolean async,
            boolean suspends,
            boolean generator,
            Set<String> generics,
            Type self) {
        return new Function(
                params.stream().map(p -> resolveParam(p, generics, self)).toList(),
                params.stream().map(Ast.Param::mutable).toList(),
                async,
                callableResult(async, suspends, generator,
                        resolveCallableReturnType(params, null, returns, generics, self)));
    }

    private Function functionType(
            List<Ast.Param> params,
            Ast.TypeRef returns,
            boolean async,
            boolean generator,
            Set<String> generics,
            Type self) {
        return functionType(params, returns, async, false, generator, generics, self);
    }

    private Function callableContractType(
            List<String> callableGenerics,
            List<Ast.Param> params,
            Ast.TypeRef returns,
            boolean async,
            boolean suspends,
            boolean generator,
            Set<String> ownerGenerics,
            Type self) {
        Set<String> all = new HashSet<>(ownerGenerics);
        all.addAll(callableGenerics);
        Function raw = functionType(params, returns, async, suspends, generator, all, self);
        // Contract comparison must preserve the fact that a slot is
        // receiver-polymorphic without baking in the declaring class. Parent,
        // child, and interface declarations of (...): self therefore compare
        // as the same slot shape while concrete (...): Foo remains distinct.
        if (self instanceof SelfType) {
            raw = (Function) bindReceiverSelf(raw, new SelfType(Unknown.INSTANCE));
        }
        if (callableGenerics.isEmpty()) return raw;

        Map<String, Type> canonical = new HashMap<>();
        for (int i = 0; i < callableGenerics.size(); i++) {
            canonical.put(callableGenerics.get(i), new Generic("$callable" + i));
        }
        return (Function) substituteGenerics(raw, canonical);
    }

    private Function callableContractType(
            List<String> callableGenerics,
            List<Ast.Param> params,
            Ast.TypeRef returns,
            boolean async,
            boolean generator,
            Set<String> ownerGenerics,
            Type self) {
        return callableContractType(
                callableGenerics, params, returns, async, false, generator, ownerGenerics, self);
    }

    private Type resolveParam(Ast.Param param, Set<String> generics, Type self) {
        if (param.type().isBorrow() && param.mutable()) {
            throw new IllegalArgumentException(
                    "borrowed parameter '" + param.name() + "' has a fixed binding; "
                            + "'borrow mut T name' grants exclusive mutation, not rebinding");
        }
        if (!param.structural()) return resolve(param.type(), generics, self);
        if (param.mutable()) {
            throw new IllegalArgumentException(
                    "structural parameter '" + param.name()
                            + "' is a read-only borrowed view and cannot be declared mut");
        }

        Type concrete = resolve(param.type(), generics, self);
        if (concrete instanceof Record record) {
            // The explicit structural modifier converts an inline record
            // spelling into a non-storable contract view. Do not leave it as
            // ordinary RECORD data: concrete structs are allowed to satisfy
            // structural contracts without becoming records.
            return new Record(record.members(), true, AggregateKind.CONTRACT);
        }
        Ast.InterfaceDecl iface = findInterface(param.type().name());
        if (iface != null) {
            if (!(concrete instanceof Named named)) {
                throw new IllegalArgumentException("structural interface must resolve to a named type");
            }
            Type shape = interfaceShape(iface, Set.copyOf(iface.genericParameters()), new LinkedHashSet<>());
            Type specialized = substituteGenerics(
                    shape,
                    genericBindings(iface.genericParameters(), named.arguments(), "interface " + iface.name()));
            if (!(specialized instanceof Record record)) {
                throw new IllegalStateException("structural interface shape must be a record");
            }
            return new Record(record.members(), true, AggregateKind.CONTRACT);
        }

        Ast.ClassDecl klass = findClass(param.type().name());
        if (klass != null) {
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException(
                        "structural typing cannot erase actor identity/isolation for '" + klass.name()
                                + "'; actor references remain nominal and mailbox-mediated");
            }
            if (!(concrete instanceof Named named)) {
                throw new IllegalArgumentException("structural class must resolve to a named type");
            }
            Type shape = publicClassShape(klass, new LinkedHashSet<>());
            Type specialized = substituteGenerics(shape, classGenericBindings(klass, named));
            if (!(specialized instanceof Record record)) {
                throw new IllegalStateException("structural class shape must be a record");
            }
            return new Record(record.members(), true, AggregateKind.CONTRACT);
        }

        throw new IllegalArgumentException(
                "structural requires a known local class or interface contract, got '" + param.type().name() + "'");
    }

    private void rejectStaticClassGenericReferences(
            List<Ast.Stmt> statements,
            Set<String> classGenerics,
            Ast.ClassDecl klass,
            Ast.MethodDecl method) {
        for (Ast.Stmt statement : statements) {
            if (statement instanceof Ast.BindingStmt binding) {
                rejectStaticClassGenericReference(binding.declaredType(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(binding.initializer(), classGenerics, klass, method);
            } else if (statement instanceof Ast.DestructureStmt destructure) {
                rejectStaticClassGenericReferences(destructure.initializer(), classGenerics, klass, method);
            } else if (statement instanceof Ast.ReturnStmt returned) {
                rejectStaticClassGenericReferences(returned.value(), classGenerics, klass, method);
            } else if (statement instanceof Ast.YieldStmt yielded) {
                rejectStaticClassGenericReferences(yielded.value(), classGenerics, klass, method);
            } else if (statement instanceof Ast.ExprStmt expression) {
                rejectStaticClassGenericReferences(expression.expression(), classGenerics, klass, method);
            } else if (statement instanceof Ast.DeferStmt defer) {
                rejectStaticClassGenericReferences(defer.expression(), classGenerics, klass, method);
            } else if (statement instanceof Ast.BlockStmt block) {
                rejectStaticClassGenericReferences(block.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.TaskScopeStmt taskScope) {
                rejectStaticClassGenericReferences(taskScope.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.UsingTelemetrySpanStmt scope) {
                rejectStaticClassGenericReferences(scope.name(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(scope.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.LoopStmt loop) {
                rejectStaticClassGenericReferences(loop.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.IfStmt conditional) {
                for (Ast.IfBranch branch : conditional.branches()) {
                    rejectStaticClassGenericReferences(branch.condition(), classGenerics, klass, method);
                    rejectStaticClassGenericReferences(branch.body(), classGenerics, klass, method);
                }
                rejectStaticClassGenericReferences(conditional.elseBody(), classGenerics, klass, method);
            } else if (statement instanceof Ast.MatchStmt matched) {
                rejectStaticClassGenericReferences(matched.subject(), classGenerics, klass, method);
                for (Ast.MatchArm arm : matched.arms()) {
                    rejectStaticClassGenericReferences(arm.pattern(), classGenerics, klass, method);
                    rejectStaticClassGenericReferences(arm.guard(), classGenerics, klass, method);
                    rejectStaticClassGenericReferences(arm.body(), classGenerics, klass, method);
                }
            } else if (statement instanceof Ast.SwitchStmt switched) {
                rejectStaticClassGenericReferences(switched.subject(), classGenerics, klass, method);
                for (Ast.SwitchCase arm : switched.cases()) {
                    for (Ast.Expr constant : arm.constants()) {
                        rejectStaticClassGenericReferences(constant, classGenerics, klass, method);
                    }
                    rejectStaticClassGenericReferences(arm.body(), classGenerics, klass, method);
                }
                rejectStaticClassGenericReferences(switched.defaultBody(), classGenerics, klass, method);
            } else if (statement instanceof Ast.TryStmt attempted) {
                rejectStaticClassGenericReferences(attempted.body(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(attempted.catchBody(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(attempted.finallyBody(), classGenerics, klass, method);
            } else if (statement instanceof Ast.SelectStmt selected) {
                for (Ast.SelectArm arm : selected.arms()) {
                    rejectStaticClassGenericReferences(
                            arm.channel(), classGenerics, klass, method);
                    rejectStaticClassGenericReferences(
                            arm.value(), classGenerics, klass, method);
                    rejectStaticClassGenericReferences(
                            arm.body(), classGenerics, klass, method);
                }
            } else if (statement instanceof Ast.ForOfDestructureStmt loop) {
                rejectStaticClassGenericReferences(loop.iterable(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(loop.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.ForOfStmt loop) {
                rejectStaticClassGenericReferences(loop.iterable(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(loop.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.ForStmt loop) {
                if (loop.initializer() != null) {
                    rejectStaticClassGenericReferences(List.of(loop.initializer()), classGenerics, klass, method);
                }
                rejectStaticClassGenericReferences(loop.condition(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(loop.update(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(loop.body(), classGenerics, klass, method);
            } else if (statement instanceof Ast.DoWhileStmt loop) {
                rejectStaticClassGenericReferences(loop.body(), classGenerics, klass, method);
                rejectStaticClassGenericReferences(loop.condition(), classGenerics, klass, method);
            }
        }
    }

    private void rejectStaticClassGenericReferences(
            Ast.Expr expression,
            Set<String> classGenerics,
            Ast.ClassDecl klass,
            Ast.MethodDecl method) {
        if (expression == null) return;
        if (expression instanceof Ast.AssignExpr assignment) {
            rejectStaticClassGenericReferences(assignment.target(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(assignment.value(), classGenerics, klass, method);
        } else if (expression instanceof Ast.TypeTestExpr test) {
            rejectStaticClassGenericReferences(test.value(), classGenerics, klass, method);
            rejectStaticClassGenericReference(test.targetType(), classGenerics, klass, method);
        } else if (expression instanceof Ast.PatternTestExpr test) {
            rejectStaticClassGenericReferences(test.value(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(test.pattern(), classGenerics, klass, method);
        } else if (expression instanceof Ast.CaptureExpr capture) {
            rejectStaticClassGenericReferences(capture.value(), classGenerics, klass, method);
        } else if (expression instanceof Ast.CastExpr cast) {
            rejectStaticClassGenericReferences(cast.value(), classGenerics, klass, method);
            rejectStaticClassGenericReference(cast.targetType(), classGenerics, klass, method);
        } else if (expression instanceof Ast.BinaryExpr binary) {
            rejectStaticClassGenericReferences(binary.left(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(binary.right(), classGenerics, klass, method);
        } else if (expression instanceof Ast.TrapExpr trapped) {
            rejectStaticClassGenericReferences(trapped.expression(), classGenerics, klass, method);
        } else if (expression instanceof Ast.UnaryExpr unary) {
            rejectStaticClassGenericReferences(unary.operand(), classGenerics, klass, method);
        } else if (expression instanceof Ast.ConditionalExpr conditional) {
            rejectStaticClassGenericReferences(conditional.condition(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(conditional.whenTrue(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(conditional.whenFalse(), classGenerics, klass, method);
        } else if (expression instanceof Ast.SpreadExpr spread) {
            rejectStaticClassGenericReferences(spread.expression(), classGenerics, klass, method);
        } else if (expression instanceof Ast.RuntimeCallExpr runtime) {
            for (Ast.Expr argument : runtime.arguments()) {
                rejectStaticClassGenericReferences(argument, classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.CallExpr call) {
            for (Ast.TypeRef argument : call.typeArguments()) {
                rejectStaticClassGenericReference(argument, classGenerics, klass, method);
            }
            rejectStaticClassGenericReferences(call.callee(), classGenerics, klass, method);
            for (Ast.Expr argument : call.arguments()) {
                rejectStaticClassGenericReferences(argument, classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.MemberExpr member) {
            rejectStaticClassGenericReferences(member.receiver(), classGenerics, klass, method);
        } else if (expression instanceof Ast.IndexExpr indexed) {
            rejectStaticClassGenericReferences(indexed.receiver(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(indexed.index(), classGenerics, klass, method);
        } else if (expression instanceof Ast.NewExpr created) {
            rejectStaticClassGenericReference(created.type(), classGenerics, klass, method);
            for (Ast.Expr argument : created.arguments()) {
                rejectStaticClassGenericReferences(argument, classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.AwaitExpr awaited) {
            rejectStaticClassGenericReferences(awaited.expression(), classGenerics, klass, method);
        } else if (expression instanceof Ast.ChannelOpExpr operation) {
            rejectStaticClassGenericReferences(
                    operation.channel(), classGenerics, klass, method);
            rejectStaticClassGenericReferences(
                    operation.value(), classGenerics, klass, method);
        } else if (expression instanceof Ast.DynamicSelectExpr selected) {
            rejectStaticClassGenericReferences(
                    selected.cases(), classGenerics, klass, method);
        } else if (expression instanceof Ast.ListExpr list) {
            for (Ast.Expr item : list.elements()) {
                rejectStaticClassGenericReferences(item, classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.TupleExpr tuple) {
            for (Ast.Expr item : tuple.elements()) {
                rejectStaticClassGenericReferences(item, classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.ObjectExpr object) {
            for (Ast.StructFieldSpec field : object.declaredFields()) {
                rejectStaticClassGenericReference(field.type(), classGenerics, klass, method);
            }
            for (Ast.ObjectField field : object.fields()) {
                rejectStaticClassGenericReferences(field.value(), classGenerics, klass, method);
            }
        } else if (expression instanceof Ast.LambdaExpr lambda) {
            for (Ast.Param param : lambda.parameters()) {
                rejectStaticClassGenericReference(param.type(), classGenerics, klass, method);
            }
            rejectStaticClassGenericReferences(lambda.expressionBody(), classGenerics, klass, method);
            if (lambda.blockBody() != null) {
                rejectStaticClassGenericReferences(lambda.blockBody(), classGenerics, klass, method);
            }
        }
    }

    private void rejectStaticClassGenericReferences(
            Ast.Pattern pattern,
            Set<String> classGenerics,
            Ast.ClassDecl klass,
            Ast.MethodDecl method) {
        if (pattern instanceof Ast.TypePattern typed) {
            rejectStaticClassGenericReference(typed.type(), classGenerics, klass, method);
        } else if (pattern instanceof Ast.ConstructorPattern constructor) {
            for (Ast.Pattern nested : constructor.arguments()) {
                rejectStaticClassGenericReferences(nested, classGenerics, klass, method);
            }
        }
    }

    private void rejectStaticClassGenericReference(
            Ast.TypeRef ref,
            Set<String> classGenerics,
            Ast.ClassDecl klass,
            Ast.MethodDecl method) {
        if (ref == null || classGenerics.isEmpty()) return;
        if (ref.isBorrow()) {
            rejectStaticClassGenericReference(ref.borrowedTarget(), classGenerics, klass, method);
            return;
        }
        if (classGenerics.contains(ref.name())) {
            throw new IllegalArgumentException(
                    "static function " + klass.name() + "." + method.name()
                            + " cannot reference enclosing class generic '" + ref.name()
                            + "'; declare a static-function generic parameter instead");
        }
        for (Ast.TypeRef argument : ref.arguments()) {
            rejectStaticClassGenericReference(argument, classGenerics, klass, method);
        }
    }

    /**
     * Bind nominal type arguments by declared generic slot, never source order.
     * This shares the checked binder used by function type applications.
     */
    private List<Ast.TypeRef> orderedNominalTypeArguments(
            Ast.TypeRef ref, List<String> parameters, String owner) {
        if (ref.inferArguments()) {
            throw new IllegalArgumentException(owner
                    + " does not permit unresolved <> here; provide explicit type arguments");
        }
        GenericCallArguments.Bound bound =
                GenericCallArguments.bind(parameters, ref.arguments(), owner);
        if (!bound.inferenceHoles().isEmpty()) {
            throw new IllegalArgumentException(owner
                    + " cannot use '_' inference holes in a declared type");
        }
        // Literal metadata (rank=1, text="x", flags=true) is not a
        // generic *type*. The collection metadata namespace deliberately
        // retains those values, but a nominal formal requires a real type.
        for (Ast.TypeRef value : bound.explicitTypes().values()) {
            if (value.isIntLiteral() || value.isBoolLiteral()
                    || value.isStringLiteral()) {
                throw new IllegalArgumentException(owner
                        + " requires a type generic argument, not literal metadata");
            }
        }
        if (bound.explicitTypes().size() != parameters.size()) {
            throw new IllegalArgumentException(owner + " expects " + parameters.size()
                    + " type argument(s), got " + bound.explicitTypes().size());
        }
        return parameters.stream().map(bound.explicitTypes()::get).toList();
    }

    private void validateGenericArity(Ast.TypeRef ref, List<String> parameters, String owner) {
        orderedNominalTypeArguments(ref, parameters, owner);
    }

    private Map<String, Type> classGenericBindings(Ast.ClassDecl klass, Named actual) {
        if (actual.arguments().size() != klass.genericParameters().size()) {
            throw new IllegalArgumentException("class " + klass.name() + " expects " + klass.genericParameters().size()
                    + " type argument(s), got " + actual.arguments().size());
        }
        Map<String, Type> bindings = new HashMap<>();
        for (int i = 0; i < klass.genericParameters().size(); i++) {
            bindings.put(klass.genericParameters().get(i), actual.arguments().get(i));
        }
        return bindings;
    }

    private void validateCallTypeArgumentMarker(Ast.CallExpr call, List<String> genericNames, String label) {
        if (call.typeArgumentsPresent() && genericNames.isEmpty()) {
            throw new IllegalArgumentException(label + " is not generic and cannot be called with <...> or <>");
        }
    }

    private Map<String, Type> explicitGenericBindings(
            List<String> genericNames,
            List<Ast.TypeRef> typeArguments,
            Set<String> callerGenerics,
            Type callerSelf,
            String label) {
        GenericCallArguments.Bound bound =
                GenericCallArguments.bind(genericNames, typeArguments, label);
        Map<String, Type> resolved = new HashMap<>();
        for (Map.Entry<String, Ast.TypeRef> entry : bound.explicitTypes().entrySet()) {
            resolved.put(entry.getKey(), resolve(entry.getValue(), callerGenerics, callerSelf));
        }
        return resolved;
    }

    /** Fail closed on forward references, self references and unsound top defaults. */
    private void validateFunctionGenericDefaults(Ast.FunctionDecl fn) {
        Set<String> declared = Set.copyOf(fn.genericParameters());
        Set<String> previous = new HashSet<>();
        for (Ast.GenericParameter spec : fn.genericSpecs()) {
            if (spec.defaultType() != null) {
                validateGenericDefaultReferences(
                        spec.defaultType(), declared, previous,
                        "function " + fn.name() + " generic '" + spec.name() + "'");
                // Validate declared types even if every call explicitly overrides the default.
                resolve(spec.defaultType(), declared, null);
            }
            previous.add(spec.name());
        }
    }

    private void validateGenericDefaultReferences(
            Ast.TypeRef ref, Set<String> declared, Set<String> previous, String label) {
        if (ref.isNamedParameter() || ref.inferArguments()
                || ref.name().equals("_") || ref.name().equals("$infer$")) {
            throw new IllegalArgumentException(label
                    + " has unsupported named/inferred syntax in its default type");
        }
        if (ref.name().equals("Unknown") || ref.name().equals("Any")) {
            throw new IllegalArgumentException(label
                    + " cannot default to Any/Unknown until safe opaque/dynamic semantics are integrated");
        }
        if (declared.contains(ref.name()) && !previous.contains(ref.name())) {
            throw new IllegalArgumentException(label
                    + " has a forward or self-referential generic default '" + ref.name() + "'");
        }
        // General resolve() deliberately permits open nominal names for other
        // source contexts. Generic defaults are an ABI promise and must not
        // turn a misspelling into an apparently concrete, unsafe specialization.
        // Keep this admission list explicit until the linked type registry
        // exposes a single authoritative "is declared type" predicate.
        boolean compilerShape = ref.isBorrow() || ref.isComplement()
                || ref.isUnion() || ref.isTupleType() || ref.isRecordType()
                || ref.isSequenceShape() || ref.isRepeatExact() || ref.isRepeatMany()
                || ref.isStringLiteral() || ref.isIntLiteral() || ref.isBoolLiteral()
                || (ref.name().startsWith("$field$") && ref.arguments().size() == 1);
        if (ref.name().startsWith("$") && !compilerShape) {
            throw new IllegalArgumentException(label
                    + " contains an invalid synthetic type '" + ref.name() + "'");
        }
        if (!ref.name().startsWith("$")
                && !declared.contains(ref.name())
                && !GENERIC_DEFAULT_BUILTINS.contains(ref.name())
                && findClass(ref.name()) == null
                && findInterface(ref.name()) == null
                && findTypeAlias(ref.name()) == null) {
            throw new IllegalArgumentException(label
                    + " references an unresolved default type '" + ref.name() + "'");
        }
        for (Ast.TypeRef argument : ref.arguments()) {
            validateGenericDefaultReferences(argument, declared, previous, label);
        }
    }

    private record ExpandedCallArgument(Ast.Expr expression, Type staticType) { }

    private List<ExpandedCallArgument> expandFixedCallArguments(
            List<Ast.Expr> arguments,
            Env env,
            Set<String> generics,
            Type self,
            String label) {
        List<ExpandedCallArgument> expanded = new ArrayList<>();
        for (Ast.Expr argument : arguments) {
            if (!(argument instanceof Ast.SpreadExpr spread)) {
                expanded.add(new ExpandedCallArgument(argument, null));
                continue;
            }

            Type spreadType = deref(typeOf(spread.expression(), env, generics, self));
            if (!(spreadType instanceof Tuple tuple) || tuple.kind() != TupleKind.TUPLE) {
                throw new IllegalArgumentException(
                        label + " spread requires a statically known tuple; got " + spreadType
                                + ". Runtime-length spread arguments require a variadic callable.");
            }
            for (Type element : tuple.elements()) {
                expanded.add(new ExpandedCallArgument(null, element));
            }
        }
        return List.copyOf(expanded);
    }

    private int fixedCallArity(
            List<Ast.Expr> arguments,
            Env env,
            Set<String> generics,
            Type self,
            String label) {
        return expandFixedCallArguments(arguments, env, generics, self, label).size();
    }

    private Type expandedCallArgumentType(
            ExpandedCallArgument argument,
            Type expected,
            Env env,
            Set<String> generics,
            Type self) {
        return argument.expression() == null
                ? argument.staticType()
                : typeOfAgainstExpected(argument.expression(), expected, env, generics, self);
    }

    private Type checkGenericCallable(
            List<String> genericNames,
            List<Ast.Param> params,
            Ast.TypeRef returnRef,
            List<Ast.Expr> arguments,
            Env env,
            Set<String> callerGenerics,
            Type callerSelf,
            Type callableSelf,
            Map<String, Type> initialBindings,
            String label) {
        return checkGenericCallable(genericNames, params, returnRef, arguments,
                env, callerGenerics, callerSelf, callableSelf,
                initialBindings, label, List.of(), Set.of());
    }

    private Type checkGenericCallable(
            List<String> genericNames,
            List<Ast.Param> params,
            Ast.TypeRef returnRef,
            List<Ast.Expr> arguments,
            Env env,
            Set<String> callerGenerics,
            Type callerSelf,
            Type callableSelf,
            Map<String, Type> initialBindings,
            String label,
            List<Ast.GenericParameter> genericSpecs,
            Set<String> inferenceHoles) {
        List<ExpandedCallArgument> expanded =
                expandFixedCallArguments(arguments, env, callerGenerics, callerSelf, label);
        if (params.size() != expanded.size()) {
            throw new IllegalArgumentException(
                    label + " arity mismatch: expected " + params.size()
                            + " argument(s), got " + expanded.size());
        }
        Set<String> unique = uniqueGenerics(genericNames, label);
        Map<String, Type> bindings = new HashMap<>(initialBindings);
        Set<String> fixedBindings = new HashSet<>(initialBindings.keySet());
        List<Type> patterns = params.stream().map(p -> resolveParam(p, unique, callableSelf)).toList();

        // Keep the result of the inference pass. Re-checking an unchanged,
        // non-lambda argument below duplicates its entire call subtree.
        // A chain of N nested calls then takes exponential rather than linear
        // typechecking time (the 128-stage value-pipeline boundary exposed it).
        // Preserve a second context-sensitive pass for lambdas and for
        // arguments whose expected type changes after generic inference.
        List<Type> inferredArgumentTypes = new ArrayList<>(expanded.size());
        for (int i = 0; i < expanded.size(); i++) {
            Type actual = expandedCallArgumentType(
                    expanded.get(i), patterns.get(i), env, callerGenerics, callerSelf);
            inferredArgumentTypes.add(actual);
            inferGenericBindings(patterns.get(i), actual, bindings, fixedBindings, label);
        }
        GenericCallArguments.applyDefaults(
                genericNames, genericSpecs, bindings, inferenceHoles,
                ref -> resolve(ref, unique, callableSelf),
                this::substituteGenerics,
                type -> containsGenericNamed(type, unique),
                label);
        GenericCallArguments.requireBound(genericNames, bindings, label);
        Set<String> unbound = new HashSet<>(unique);
        unbound.removeAll(bindings.keySet());


        for (int i = 0; i < expanded.size(); i++) {
            Type expected = substituteGenerics(patterns.get(i), bindings);
            if (containsGenericNamed(expected, unbound)) {
                throw new IllegalArgumentException("cannot infer all generic parameters for " + label + " from argument " + (i + 1));
            }
            ExpandedCallArgument argument = expanded.get(i);
            if (argument.expression() != null) {
                validateLambdaArgument(argument.expression(), expected, env, callerGenerics, callerSelf);
            }
            Type actual = argument.expression() != null
                    && !(argument.expression() instanceof Ast.LambdaExpr)
                    && expected.equals(patterns.get(i))
                    ? inferredArgumentTypes.get(i)
                    : expandedCallArgumentType(
                            argument, expected, env, callerGenerics, callerSelf);
            if (params.get(i).structural()) {
                if (argument.expression() instanceof Ast.RuntimeCallExpr runtime
                        && (runtime.operation().equals("take") || runtime.operation().equals("move"))) {
                    throw new IllegalArgumentException("argument " + (i + 1) + " cannot transfer ownership into a structural view");
                }
                if (actual instanceof Borrow loan) {
                    if (loan.mutable()) throw new IllegalArgumentException("argument " + (i + 1) + " cannot pass a mutable borrow into a structural view");
                    // Only this explicit nonescaping structural parameter
                    // permits inspecting the borrowed target's read-only shape.
                    actual = loan.target();
                }
            } else {
                requireReadonlyCapabilityPreserved(
                        actual,
                        expected,
                        "argument " + (i + 1) + " to " + label);
            }
            requireMutableReferentCompatible(
                    actual, params.get(i).mutable(),
                    "argument " + (i + 1) + " to mutable parameter");
            try {
                requireAssignable(
                        actual,
                        expected,
                        "argument " + (i + 1));
                if (strictAttoEquality && unique.isEmpty() && callerGenerics.isEmpty()
                        && argument.expression() != null) {
                    requireKnownChannelAssignmentWidth(params.get(i).type(),
                            argument.expression(), env, "argument " + (i + 1));
                }
            } catch (IllegalArgumentException mismatch) {
                throw new IllegalArgumentException(mismatch.getMessage() + " in call to " + label, mismatch);
            }
        }

        Type result = substituteGenerics(
                resolveCallableReturnType(params, null, returnRef, unique, callableSelf), bindings);
        if (containsGenericNamed(result, unbound)) {
            throw new IllegalArgumentException("cannot infer generic return type for " + label + "; add an inferable value parameter");
        }
        return result;
    }

    private void inferGenericBindings(Type pattern, Type actual, Map<String, Type> bindings, Set<String> fixedBindings, String label) {
        if (containsUnknown(actual)) return;
        if (pattern instanceof Generic generic) {
            if (fixedBindings.contains(generic.name())) return;
            Type previous = bindings.putIfAbsent(generic.name(), actual);
            if (previous != null) {
                Type joined = commonType(previous, actual);
                if (joined == Unknown.INSTANCE) {
                    throw new IllegalArgumentException("conflicting inference for generic '" + generic.name() + "' in " + label
                            + ": " + previous + " vs " + actual);
                }
                bindings.put(generic.name(), joined);
            }
            return;
        }
        if (pattern instanceof SelfType p && actual instanceof SelfType a) {
            inferGenericBindings(p.bound(), a.bound(), bindings, fixedBindings, label);
            return;
        }
        if (pattern instanceof Borrow p && actual instanceof Borrow a) {
            inferGenericBindings(p.target(), a.target(), bindings, fixedBindings, label);
            return;
        }
        if (pattern instanceof ListType p && actual instanceof ListType a) {
            inferGenericBindings(p.element(), a.element(), bindings, fixedBindings, label);
            return;
        }
        if (pattern instanceof Tuple p && actual instanceof Tuple a
                && p.kind() == a.kind()
                && p.elements().size() == a.elements().size()) {
            for (int i = 0; i < p.elements().size(); i++) inferGenericBindings(p.elements().get(i), a.elements().get(i), bindings, fixedBindings, label);
            return;
        }
        if (pattern instanceof Named p && actual instanceof Named a
                && p.name().equals(a.name()) && p.arguments().size() == a.arguments().size()) {
            for (int i = 0; i < p.arguments().size(); i++) inferGenericBindings(p.arguments().get(i), a.arguments().get(i), bindings, fixedBindings, label);
            return;
        }
        if (pattern instanceof Function p && actual instanceof Function a
                && p.parameters().size() == a.parameters().size()) {
            for (int i = 0; i < p.parameters().size(); i++) inferGenericBindings(p.parameters().get(i), a.parameters().get(i), bindings, fixedBindings, label);
            inferGenericBindings(p.result(), a.result(), bindings, fixedBindings, label);
        }
    }

    private static Types.CheckedEffects mapFunctionEffects(
            Types.CheckedEffects effects,
            java.util.function.Function<Type, Type> mapper) {
        return new Types.CheckedEffects(
                effects.throwsTypes().stream().map(mapper).toList(),
                effects.raisesTypes().stream().map(mapper).toList(),
                effects.panicsTypes().stream().map(mapper).toList());
    }

    private Type substituteGenerics(Type type, Map<String, Type> bindings) {
        if (type instanceof Generic generic) return bindings.getOrDefault(generic.name(), type);
        if (type instanceof SelfType receiverSelf) return new SelfType(substituteGenerics(receiverSelf.bound(), bindings));
        if (type instanceof Borrow borrow) return new Borrow(substituteGenerics(borrow.target(), bindings), borrow.mutable());
        if (type instanceof ListType list) return new ListType(substituteGenerics(list.element(), bindings));
        if (type instanceof Tuple tuple) return new Tuple(tuple.elements().stream().map(t -> substituteGenerics(t, bindings)).toList(), tuple.kind());
        if (type instanceof Union union) return Types.unionOf(union.options().stream().map(t -> substituteGenerics(t, bindings)).toList());
        if (type instanceof Types.Not not) return Types.notOf(substituteGenerics(not.excluded(), bindings));
        if (type instanceof Named named) return new Named(named.name(), named.arguments().stream().map(t -> substituteGenerics(t, bindings)).toList());
        if (type instanceof Function fn) return new Function(
                fn.parameters().stream().map(t -> substituteGenerics(t, bindings)).toList(),
                fn.mutableParameters(),
                fn.async(),
                substituteGenerics(fn.result(), bindings),
                mapFunctionEffects(fn.effects(), t -> substituteGenerics(t, bindings)));
        if (type instanceof Record record) {
            Map<String, Type> members = new LinkedHashMap<>();
            record.members().forEach((name, member) -> members.put(name, substituteGenerics(member, bindings)));
            return new Record(members, record.readOnly(), record.kind());
        }
        return type;
    }

    private boolean containsUnknown(Type type) {
        if (type == Unknown.INSTANCE) return true;
        if (type instanceof SelfType receiverSelf) return containsUnknown(receiverSelf.bound());
        if (type instanceof Borrow borrow) return containsUnknown(borrow.target());
        if (type instanceof ListType list) return containsUnknown(list.element());
        if (type instanceof Tuple tuple) return tuple.elements().stream().anyMatch(this::containsUnknown);
        if (type instanceof Union union) return union.options().stream().anyMatch(this::containsUnknown);
        if (type instanceof Types.Not not) return containsUnknown(not.excluded());
        if (type instanceof Named named) return named.arguments().stream().anyMatch(this::containsUnknown);
        if (type instanceof Function fn) return fn.parameters().stream().anyMatch(this::containsUnknown)
                || containsUnknown(fn.result())
                || fn.effects().throwsTypes().stream().anyMatch(this::containsUnknown)
                || fn.effects().raisesTypes().stream().anyMatch(this::containsUnknown)
                || fn.effects().panicsTypes().stream().anyMatch(this::containsUnknown);
        if (type instanceof Record record) return record.members().values().stream().anyMatch(this::containsUnknown);
        return false;
    }

    private boolean containsGenericNamed(Type type, Set<String> names) {
        if (names.isEmpty()) return false;
        if (type instanceof Generic generic) return names.contains(generic.name());
        if (type instanceof SelfType receiverSelf) return containsGenericNamed(receiverSelf.bound(), names);
        if (type instanceof Borrow borrow) return containsGenericNamed(borrow.target(), names);
        if (type instanceof ListType list) return containsGenericNamed(list.element(), names);
        if (type instanceof Tuple tuple) return tuple.elements().stream().anyMatch(t -> containsGenericNamed(t, names));
        if (type instanceof Union union) return union.options().stream().anyMatch(t -> containsGenericNamed(t, names));
        if (type instanceof Types.Not not) return containsGenericNamed(not.excluded(), names);
        if (type instanceof Named named) return named.arguments().stream().anyMatch(t -> containsGenericNamed(t, names));
        if (type instanceof Function fn) return fn.parameters().stream().anyMatch(t -> containsGenericNamed(t, names))
                || containsGenericNamed(fn.result(), names)
                || fn.effects().throwsTypes().stream().anyMatch(t -> containsGenericNamed(t, names))
                || fn.effects().raisesTypes().stream().anyMatch(t -> containsGenericNamed(t, names))
                || fn.effects().panicsTypes().stream().anyMatch(t -> containsGenericNamed(t, names));
        if (type instanceof Record record) return record.members().values().stream().anyMatch(t -> containsGenericNamed(t, names));
        return false;
    }

    /**
     * Resolve a declaration's return annotation before exporting its ABI.
     * Forward locals are admitted only in the narrow, provably static v1
     * subset: a unique direct val/const with a declared type or literal
     * initializer. No body execution, reflection or guessed unknown type.
     */
    private Type resolveCallableReturnType(
            List<Ast.Param> params,
            List<Ast.Stmt> providedBody,
            Ast.TypeRef returns,
            Set<String> generics,
            Type self) {
        if (returns == null || !returns.isTypeQuery()) {
            return resolve(returns, generics, self);
        }
        if (!resolvingTypeQueries.add(returns)) {
            throw new IllegalArgumentException("E_RETURN_INFER_CYCLE: cyclic typeof query");
        }
        try {
            String binding = returns.queriedBinding();
            List<Ast.Param> foundParams = params.stream()
                    .filter(p -> p.name().equals(binding)).toList();
            if (foundParams.size() == 1) return resolveParam(foundParams.getFirst(), generics, self);
            if (foundParams.size() > 1) {
                throw new IllegalArgumentException("E_TYPE_QUERY_AMBIGUOUS: " + binding);
            }

            List<Ast.Stmt> body = providedBody;
            if (body == null) {
                // The same return-TypeRef AST is retained across call
                // resolution, contract admission and declaration checking.
                for (var family : functions.values()) {
                    for (Ast.FunctionDecl fn : family.values()) {
                        if (fn.returnType() == returns) body = fn.body();
                    }
                }
                if (body == null) {
                    for (Ast.ClassDecl klass : classOwners.keySet()) {
                        for (Ast.MethodDecl method : klass.methods()) {
                            if (method.returnType() == returns) body = method.body();
                        }
                    }
                }
            }
            if (body != null) {
                List<Ast.BindingStmt> locals = body.stream()
                        .filter(stmt -> stmt instanceof Ast.BindingStmt bindingStmt
                                && bindingStmt.name().equals(binding))
                        .map(stmt -> (Ast.BindingStmt) stmt).toList();
                if (locals.size() > 1) {
                    throw new IllegalArgumentException("E_TYPE_QUERY_AMBIGUOUS: " + binding);
                }
                if (locals.size() == 1) {
                    Ast.BindingStmt local = locals.getFirst();
                    if (local.kind() == Ast.BindingKind.LET) {
                        throw new IllegalArgumentException(
                                "E_TYPE_QUERY_SCOPE: mutable forward local " + binding);
                    }
                    // For this first implementation, disallow nested scopes in
                    // forward query bodies; later work must prove shadowing.
                    if (body.stream().anyMatch(stmt -> !(stmt instanceof Ast.BindingStmt)
                            && !(stmt instanceof Ast.ReturnStmt))) {
                        throw new IllegalArgumentException(
                                "E_TYPE_QUERY_SCOPE: forward typeof needs a flat outer body");
                    }
                    if (local.declaredType() != null) {
                        return resolve(local.declaredType(), generics, self);
                    }
                    if (local.initializer() instanceof Ast.LiteralExpr literal) {
                        return typeOf(literal, new Env(null), generics, self);
                    }
                    throw new IllegalArgumentException(
                            "E_TYPE_QUERY_UNSUPPORTED: forward typeof initializer must be a static literal or have an explicit type");
                }
            }
            return resolveTypeQueryValue(binding, generics, self);
        } finally {
            resolvingTypeQueries.remove(returns);
        }
    }

    /** Initial ReturnOf profile: statically checked simple names and direct
     * callable types. No evaluation, overload choice, or cross-module lookup.
     * Generic specialization and qualified operands require later admission. */
    private Type resolveReturnOf(Ast.TypeRef ref, Set<String> generics, Type self) {
        if (ref.inferArguments() || ref.arguments().size() != 1) {
            throw new IllegalArgumentException("E_RETURN_OF_ARITY: ReturnOf requires one operand");
        }
        if (!resolvingTypeQueries.add(ref)) {
            throw new IllegalArgumentException("E_RETURN_INFER_CYCLE: cyclic ReturnOf query");
        }
        try {
            Ast.TypeRef operand = ref.arguments().getFirst();
            Type callable;
            if (operand.name().equals("Fnc") && !operand.arguments().isEmpty()) {
                callable = resolve(operand, generics, self);
            } else {
                if (operand.inferArguments() || !operand.arguments().isEmpty()
                        || !operand.name().matches("[A-Za-z_][A-Za-z_0-9]*")
                        || generics.contains(operand.name())) {
                    throw new IllegalArgumentException("E_RETURN_OF_UNSUPPORTED: expected a resolved callable name or signature");
                }
                String name = operand.name();
                Env.Binding local = currentTypeScope == null ? null : currentTypeScope.lookup(name);
                Type localType = currentTypeScope == null ? null : currentTypeScope.lookupInferredType(name);
                Ast.ModuleDecl module = modules.get(currentLexicalModule);
                List<Ast.Decl> declarations = module == null ? List.of() : module.declarations();
                List<Ast.TypeAliasDecl> aliases = declarations.stream()
                        .filter(d -> d instanceof Ast.TypeAliasDecl alias && alias.name().equals(name))
                        .map(d -> (Ast.TypeAliasDecl) d).toList();
                List<Ast.FieldDecl> fields = declarations.stream()
                        .filter(d -> d instanceof Ast.FieldDecl field && field.name().equals(name))
                        .map(d -> (Ast.FieldDecl) d).toList();
                boolean function = declarations.stream().anyMatch(
                        d -> d instanceof Ast.FunctionDecl fn && fn.name().equals(name));
                if (local != null || localType != null) {
                    if (local != null && localType != null) {
                        throw new IllegalArgumentException("E_RETURN_OF_AMBIGUOUS: " + name);
                    }
                    callable = local != null ? local.type() : localType;
                } else {
                    // This initial profile is deliberately narrower than the
                    // ordinary actor/module import and capability machinery.
                    if (insideActorLexicalBoundary()) {
                        throw new IllegalArgumentException("E_RETURN_OF_UNSUPPORTED: actor external projection requires checked import visibility");
                    }
                    int candidates = aliases.size() + fields.size() + (function ? 1 : 0);
                    if (candidates != 1) {
                        throw new IllegalArgumentException("E_RETURN_OF_UNRESOLVED_OR_AMBIGUOUS: " + name);
                    }
                    if (function) {
                        callable = resolveTypeQueryValue(name, generics, self);
                    } else if (!aliases.isEmpty()) {
                        if (!aliases.getFirst().genericParameters().isEmpty()) {
                            throw new IllegalArgumentException("E_RETURN_OF_UNSUPPORTED: generic alias requires specialization");
                        }
                        callable = resolve(operand, generics, self);
                    } else {
                        Ast.FieldDecl field = fields.getFirst();
                        // Module binding inference is restricted to statically
                        // typed declarations or literal lambda initializers.
                        // Do not read a value or evaluate an initializer.
                        Env previousScope = currentTypeScope;
                        currentTypeScope = null;
                        try {
                            if (field.type() != null) {
                                callable = resolve(field.type(), Set.of(), null);
                            } else if (field.initializer() instanceof Ast.LambdaExpr lambda) {
                                callable = typeOf(lambda, new Env(null), Set.of(), null);
                            } else {
                                throw new IllegalArgumentException("E_RETURN_OF_NONCALLABLE_OR_UNSUPPORTED: " + name);
                            }
                        } finally {
                            currentTypeScope = previousScope;
                        }
                    }
                }
            }
            if (!(callable instanceof Function signature)) {
                throw new IllegalArgumentException("E_RETURN_OF_NONCALLABLE: operand is not a callable");
            }
            if (containsUnknown(signature) || containsGenericNamed(signature, generics)) {
                throw new IllegalArgumentException("E_RETURN_OF_UNRESOLVED: callable signature is not concrete");
            }
            return signature.result();
        } finally {
            resolvingTypeQueries.remove(ref);
        }
    }

    private Type resolveTypeQueryValue(String binding, Set<String> generics, Type self) {
        if (currentTypeScope != null) {
            Env.Binding local = currentTypeScope.lookup(binding);
            if (local != null) return local.type();
        }
        LinkedHashMap<Integer, Ast.FunctionDecl> family = functions.get(binding);
        if (ambiguousFunctions.contains(binding) || family != null && family.size() != 1) {
            throw new IllegalArgumentException("E_TYPE_QUERY_AMBIGUOUS: " + binding);
        }
        if (family != null) {
            // The global declaration index is NOT a visibility capability.
            // Do not leak a private or unimported module callable's signature
            // through a type-only query. Cross-module binding queries require
            // a separately admitted import and ABI contract.
            String declaringModule = unqualifiedFunctionOwners.get(binding);
            if (declaringModule == null || currentLexicalModule == null
                    || !declaringModule.equals(currentLexicalModule)) {
                throw new IllegalArgumentException(
                        "E_TYPE_QUERY_SCOPE: typeof callable is not visible in the current module: " + binding);
            }
            Ast.FunctionDecl fn = family.values().iterator().next();
            if (!fn.genericParameters().isEmpty()) {
                throw new IllegalArgumentException(
                        "E_TYPE_QUERY_UNSUPPORTED: unspecialized generic callable " + binding);
            }
            return trapFunctionType(fn, generics, self);
        }
        throw new IllegalArgumentException("E_TYPE_QUERY_UNBOUND: " + binding);
    }

    /**
     * Generic arity for compiler-owned core names is read from CoreTypeRegistry.
     * This is deliberately limited to explicit ordinary type arguments: array
     * shape dimensions and named collection layout metadata are separate syntax
     * channels and must be validated by their dedicated rules.
     */
    private void validateRegisteredCoreTypeArity(Ast.TypeRef ref, Set<String> generics) {
        CoreTypeRegistry.TypeInfo info = CoreTypeRegistry.lookup(ref.name()).orElse(null);
        if (info == null || info.kind() != CoreTypeRegistry.Kind.TYPE) return;
        // Type variables, primitive scalars (dedicated diagnostics below) and
        // user declarations that shadow a prelude name keep their own rules.
        if (generics.contains(ref.name())
                || info.canonicalIdentity().startsWith("core/primitive/")) return;
        if (!Set.of("Option", "Result").contains(ref.name()) && findClass(ref.name()) != null) return;
        if (info.scope() == CoreTypeRegistry.Scope.ALLOC
                && preludeProfile == AutomaticPrelude.Profile.CORE) {
            throw new IllegalArgumentException("E_ALLOC_PROFILE_REQUIRED: "
                    + info.canonicalIdentity() + " requires an allocator-enabled profile");
        }
        if (ref.inferArguments()) return;
        if (ref.arguments().stream().anyMatch(Ast.TypeRef::isSequenceShape)
                || ref.arguments().stream().anyMatch(Ast.TypeRef::isNamedParameter)) return;
        int arity = ref.arguments().size();
        // Option and Result require exact explicit generic arguments; most
        // existing collection syntax also has contextual inference forms.
        if (arity == 0 && !Set.of("Option", "Result").contains(ref.name())) return;
        if (!info.acceptsArity(arity)) {
            String expected = info.minGenericArity() == info.maxGenericArity()
                    ? Integer.toString(info.minGenericArity())
                    : info.minGenericArity() + ".." + info.maxGenericArity();
            throw new IllegalArgumentException("E_CORE_TYPE_ARITY: " + info.canonicalIdentity()
                    + " requires generic arity " + expected + ", found " + arity);
        }
    }

    private Type resolve(Ast.TypeRef ref, Set<String> generics, Type self) {
        return resolve(ref, generics, self, false);
    }

    private List<Ast.TypeRef> positionalTypeArguments(Ast.TypeRef ref) {
        return ref.arguments().stream()
                .filter(argument -> !argument.isNamedParameter() && !argument.isSequenceShape())
                .toList();
    }

    private List<Ast.TypeRef> sequenceShapeDimensions(Ast.TypeRef ref) {
        return ref.arguments().stream().filter(Ast.TypeRef::isSequenceShape).toList();
    }

    private Map<String, Ast.TypeRef> namedTypeParameters(Ast.TypeRef ref) {
        Map<String, Ast.TypeRef> named = new LinkedHashMap<>();
        for (Ast.TypeRef argument : ref.arguments()) {
            if (!argument.isNamedParameter()) continue;
            String name = argument.namedParameterName();
            if (named.putIfAbsent(name, argument.namedParameterValue()) != null) {
                throw new IllegalArgumentException("duplicate named type parameter '" + name + "'");
            }
        }
        return Map.copyOf(named);
    }

    private Type resolveCollectionType(
            Ast.TypeRef ref,
            Set<String> generics,
            Type self,
            boolean allowNullMarker) {
        List<Ast.TypeRef> positional = positionalTypeArguments(ref);
        List<Ast.TypeRef> dimensions = sequenceShapeDimensions(ref);
        Map<String, Ast.TypeRef> metadata = namedTypeParameters(ref);
        validateCollectionMetadata(ref.name(), metadata);

        boolean fixed = ref.name().equals("Tuple") || ref.name().equals("FixedArray") || ref.name().equals("FixedList");

        // Only reaches here for a *builtin* Tuple, after resolve() has
        // already given a lexically declared class Tuple<T...> priority.
        // Treat the additive Tuple<T1,T2,...> spelling as the existing
        // positional Tuple[T1,T2,...] shape. Do not generalize this rule
        // to Vector<T1,T2> or FixedArray<T,N>, whose shape rules differ.
        if (ref.name().equals("Tuple") && dimensions.isEmpty()
                && !ref.inferArguments() && !positional.isEmpty()) {
            dimensions = List.of(Ast.TypeRef.sequenceShape(positional));
            positional = List.of();
        }

        if (dimensions.isEmpty()) {
            if (fixed) {
                throw new IllegalArgumentException(ref.name()
                        + " requires an explicit finite sequence shape, for example "
                        + (ref.name().equals("Tuple") ? "Tuple[int, string]" : ref.name() + "[4 of int]"));
            }
            if (ref.inferArguments()) return new ListType(Unknown.INSTANCE);
            if (positional.size() != 1) {
                throw new IllegalArgumentException(ref.name()
                        + " requires one element type when using legacy '<T>' syntax; "
                        + "prefer " + ref.name() + "[T]");
            }
            return new ListType(resolve(positional.getFirst(), generics, self, allowNullMarker));
        }

        if (!positional.isEmpty()) {
            throw new IllegalArgumentException(ref.name()
                    + " cannot mix positional '<T>' type arguments with '[...]' sequence shape syntax");
        }

        Integer declaredRank = metadataRank(metadata);
        if (fixed && dimensions.size() != 1) {
            throw new IllegalArgumentException(ref.name()
                    + " is a fixed one-dimensional sequence type; nested fixed layouts must be expressed through nested element types");
        }
        if (fixed && declaredRank != null && declaredRank != 1) {
            throw new IllegalArgumentException(ref.name()
                    + " has fixed arity and currently requires rank=1; use nested Tuple/FixedArray element types for exact multidimensional layout");
        }
        if (declaredRank != null && declaredRank != dimensions.size()) {
            if (dimensions.size() != 1) {
                throw new IllegalArgumentException("rank=" + declaredRank + " disagrees with "
                        + dimensions.size() + " explicit '[...]' dimensions");
            }
        }

        if (dimensions.size() > 1) {
            Ast.TypeRef base = singleHomogeneousDimensionElement(dimensions.getFirst(), ref.name());
            for (int i = 1; i < dimensions.size(); i++) {
                Ast.TypeRef next = singleHomogeneousDimensionElement(dimensions.get(i), ref.name());
                if (!sameTypeRefIgnoringCompilerMetadata(base, next)) {
                    throw new IllegalArgumentException(ref.name()
                            + " multidimensional shorthand currently requires the same homogeneous element type in every dimension");
                }
            }
            Type nested = resolve(base, generics, self, allowNullMarker);
            int rank = declaredRank == null ? dimensions.size() : declaredRank;
            for (int i = 0; i < rank; i++) nested = new ListType(nested);
            return nested;
        }

        Ast.TypeRef shape = dimensions.getFirst();
        if (fixed) {
            List<Ast.TypeRef> exact = expandFiniteSequencePatterns(shape.arguments(), ref.name());
            validateFixedExtentMetadata(ref.name(), metadata, exact.size());
            TupleKind kind = switch (ref.name()) {
                case "FixedArray" -> TupleKind.FIXED_ARRAY;
                case "FixedList" -> TupleKind.FIXED_LIST;
                default -> TupleKind.TUPLE;
            };
            return new Tuple(exact.stream()
                    .map(element -> resolve(element, generics, self, allowNullMarker))
                    .toList(), kind);
        }

        if (shape.arguments().size() != 1) {
            throw new IllegalArgumentException(
                    "finite sequence pattern cannot be used directly with " + ref.name()
                            + "; use " + ref.name() + "[...(T1, T2, ...)] for repeating groups, "
                            + "a union such as " + ref.name() + "[T1 | T2], or FixedArray[T1, T2, ...]");
        }

        Ast.TypeRef pattern = shape.arguments().getFirst();
        Type element;
        if (pattern.isRepeatMany()) {
            List<Ast.TypeRef> unit = expandFiniteSequencePatterns(pattern.arguments(), ref.name());
            element = unionResolved(unit, generics, self, allowNullMarker);
        } else if (pattern.isRepeatExact()) {
            throw new IllegalArgumentException(ref.name() + "[" + pattern.repeatExactCount()
                    + " of T] declares a fixed extent; use FixedArray[" + pattern.repeatExactCount()
                    + " of T] or " + ref.name() + "[T] for runtime extent");
        } else {
            element = resolve(pattern, generics, self, allowNullMarker);
        }

        int rank = declaredRank == null ? 1 : declaredRank;
        Type result = element;
        for (int i = 0; i < rank; i++) result = new ListType(result);
        return result;
    }

    private Ast.TypeRef singleHomogeneousDimensionElement(Ast.TypeRef shape, String collectionName) {
        if (!shape.isSequenceShape() || shape.arguments().size() != 1) {
            throw new IllegalArgumentException(collectionName
                    + " multidimensional shorthand requires one homogeneous type per '[...]' dimension");
        }
        Ast.TypeRef element = shape.arguments().getFirst();
        if (element.isRepeatMany() || element.isRepeatExact()) {
            throw new IllegalArgumentException(collectionName
                    + " multidimensional shorthand does not combine with repeat patterns yet");
        }
        return element;
    }

    private List<Ast.TypeRef> expandFiniteSequencePatterns(List<Ast.TypeRef> patterns, String collectionName) {
        List<Ast.TypeRef> expanded = new ArrayList<>();
        for (Ast.TypeRef pattern : patterns) {
            if (pattern.isRepeatMany()) {
                throw new IllegalArgumentException(collectionName
                        + " finite sequence shape cannot contain unbounded '...' repetition");
            }
            if (pattern.isRepeatExact()) {
                long count = pattern.repeatExactCount();
                if (count > 1_000_000L) {
                    throw new IllegalArgumentException("sequence repeat count is too large: " + count);
                }
                Ast.TypeRef repeated = pattern.arguments().getFirst();
                if (repeated.isRepeatMany() || repeated.isRepeatExact() || repeated.isSequenceShape()) {
                    throw new IllegalArgumentException("nested counted sequence patterns require a grouped finite pattern");
                }
                for (long i = 0; i < count; i++) expanded.add(repeated);
            } else {
                expanded.add(pattern);
            }
        }
        if (expanded.isEmpty()) {
            throw new IllegalArgumentException(collectionName + " sequence shape cannot expand to zero elements");
        }
        return List.copyOf(expanded);
    }

    private Type unionResolved(
            List<Ast.TypeRef> refs,
            Set<String> generics,
            Type self,
            boolean allowNullMarker) {
        List<Type> resolved = refs.stream()
                .map(type -> resolve(type, generics, self, allowNullMarker))
                .map(this::widenCollectionElement)
                .toList();
        return Types.unionOf(resolved);
    }

    private void validateCollectionMetadata(String collectionName, Map<String, Ast.TypeRef> metadata) {
        Set<String> allowed = Set.of(
                "growth_policy", "allocator", "align", "inline_capacity",
                "max_capacity", "storage", "rank");
        for (Map.Entry<String, Ast.TypeRef> entry : metadata.entrySet()) {
            String name = entry.getKey();
            Ast.TypeRef value = entry.getValue();
            if (name.equals("capacity")) {
                throw new IllegalArgumentException("'capacity' is runtime instance state; pass it to the constructor '(...)', not '<...>'");
            }
            boolean fixedExtent = collectionName.equals("Tuple")
                    || collectionName.equals("FixedArray")
                    || collectionName.equals("FixedList");
            if (name.equals("size") && !fixedExtent) {
                throw new IllegalArgumentException("'size' is runtime instance state for resizable collections; "
                        + "pass it to the constructor '(...)', not '<...>'");
            }
            if (!allowed.contains(name) && !name.equals("size")) {
                throw new IllegalArgumentException("unknown named type parameter '" + name
                        + "' for " + collectionName);
            }
            if (Set.of("align", "inline_capacity", "max_capacity", "rank", "size").contains(name)) {
                if (!value.isIntLiteral()) {
                    throw new IllegalArgumentException("'" + name + "' requires an integer compile-time value");
                }
                long number = value.intLiteralValue();
                if (name.equals("align")) {
                    if (number <= 0 || (number & (number - 1)) != 0) {
                        throw new IllegalArgumentException("'align' must be a positive power of two");
                    }
                } else if (name.equals("rank")) {
                    if (number <= 0 || number > 32) {
                        throw new IllegalArgumentException("'rank' must be between 1 and 32");
                    }
                } else if (number < 0) {
                    throw new IllegalArgumentException("'" + name + "' cannot be negative");
                }
            }
        }
        Ast.TypeRef inlineCapacity = metadata.get("inline_capacity");
        Ast.TypeRef maxCapacity = metadata.get("max_capacity");
        if (inlineCapacity != null && maxCapacity != null
                && inlineCapacity.intLiteralValue() > maxCapacity.intLiteralValue()) {
            throw new IllegalArgumentException(collectionName + " inline_capacity="
                    + inlineCapacity.intLiteralValue()
                    + " exceeds max_capacity=" + maxCapacity.intLiteralValue());
        }
    }

    private void validateFixedExtentMetadata(
            String collectionName,
            Map<String, Ast.TypeRef> metadata,
            int exactSize) {
        Integer declaredRank = metadataRank(metadata);
        if (declaredRank != null && declaredRank != 1) {
            throw new IllegalArgumentException(collectionName
                    + " has fixed arity and currently requires rank=1; use nested Tuple/FixedArray element types for exact multidimensional layout");
        }
        Ast.TypeRef size = metadata.get("size");
        if (size != null && size.intLiteralValue() != exactSize) {
            throw new IllegalArgumentException(collectionName + " size=" + size.intLiteralValue()
                    + " disagrees with fixed sequence arity " + exactSize);
        }
        Ast.TypeRef inlineCapacity = metadata.get("inline_capacity");
        if (inlineCapacity != null && inlineCapacity.intLiteralValue() < exactSize) {
            throw new IllegalArgumentException(collectionName + " inline_capacity="
                    + inlineCapacity.intLiteralValue() + " is smaller than fixed sequence arity " + exactSize);
        }
        Ast.TypeRef maxCapacity = metadata.get("max_capacity");
        if (maxCapacity != null && maxCapacity.intLiteralValue() < exactSize) {
            throw new IllegalArgumentException(collectionName + " max_capacity="
                    + maxCapacity.intLiteralValue() + " is smaller than fixed sequence arity " + exactSize);
        }
    }

    private Integer metadataRank(Map<String, Ast.TypeRef> metadata) {
        Ast.TypeRef rank = metadata.get("rank");
        return rank == null ? null : Math.toIntExact(rank.intLiteralValue());
    }

    private boolean sameTypeRefIgnoringCompilerMetadata(Ast.TypeRef left, Ast.TypeRef right) {
        if (!left.name().equals(right.name()) || left.inferArguments() != right.inferArguments()) return false;
        List<Ast.TypeRef> leftArgs = positionalTypeArguments(left);
        List<Ast.TypeRef> rightArgs = positionalTypeArguments(right);
        if (leftArgs.size() != rightArgs.size()) return false;
        for (int i = 0; i < leftArgs.size(); i++) {
            if (!sameTypeRefIgnoringCompilerMetadata(leftArgs.get(i), rightArgs.get(i))) return false;
        }
        return true;
    }

    private void validateSequenceLiteralAgainstDeclared(
            Ast.TypeRef declared,
            Ast.ListExpr literal,
            Env env,
            Set<String> generics,
            Type self) {
        String name = declared.name();
        if (!Set.of("Array", "List", "Vector", "Slice", "FixedArray", "FixedList").contains(name)) return;
        List<Ast.TypeRef> dimensions = sequenceShapeDimensions(declared);
        // The initializer quota applies to both canonical Vector[T] and
        // legacy Vector<T> spelling; neither may bypass max_capacity by
        // changing sequence-shape syntax or dimensionality.
        Map<String, Ast.TypeRef> metadata = namedTypeParameters(declared);
        Ast.TypeRef maxCapacity = metadata.get("max_capacity");
        if (maxCapacity != null && literal.elements().size() > maxCapacity.intLiteralValue()) {
            throw new IllegalArgumentException(name + " literal length "
                    + literal.elements().size() + " exceeds max_capacity="
                    + maxCapacity.intLiteralValue());
        }
        if (dimensions.isEmpty() || dimensions.size() > 1) return;
        Integer declaredRank = metadataRank(metadata);
        if (declaredRank != null && declaredRank > 1) {
            // Nested list literals are checked against the fully resolved rank-N
            // type by the ordinary assignability pass below. Phase-by-phase
            // flat sequence validation only applies to rank-1 collections.
            return;
        }

        Ast.TypeRef shape = dimensions.getFirst();
        if (name.equals("FixedArray") || name.equals("FixedList")) {
            List<Ast.TypeRef> exact = expandFiniteSequencePatterns(shape.arguments(), name);
            if (literal.elements().size() != exact.size()) {
                throw new IllegalArgumentException(name + " literal has " + literal.elements().size()
                        + " element(s), but its fixed sequence shape requires " + exact.size());
            }
            for (int i = 0; i < exact.size(); i++) {
                Type expected = resolve(exact.get(i), generics, self);
                Type actual = typeOf(literal.elements().get(i), env, generics, self);
                requireAssignable(actual, expected, name + " literal element " + i);
            }
            return;
        }

        if (shape.arguments().size() != 1) return;
        Ast.TypeRef pattern = shape.arguments().getFirst();
        if (pattern.isRepeatMany()) {
            List<Ast.TypeRef> unit = expandFiniteSequencePatterns(pattern.arguments(), name);
            if (literal.elements().size() % unit.size() != 0) {
                throw new IllegalArgumentException(name + " literal does not complete repeating sequence group of "
                        + unit.size() + " element(s)");
            }
            for (int i = 0; i < literal.elements().size(); i++) {
                Ast.TypeRef expectedRef = unit.get(i % unit.size());
                Type expected = resolve(expectedRef, generics, self);
                Type actual = typeOf(literal.elements().get(i), env, generics, self);
                requireAssignable(actual, expected, name + " repeating sequence element " + i);
            }
        } else if (!pattern.isRepeatExact()) {
            Type expected = resolve(pattern, generics, self);
            for (int i = 0; i < literal.elements().size(); i++) {
                requireAssignable(typeOf(literal.elements().get(i), env, generics, self),
                        expected, name + " literal element " + i);
            }
        }
    }

    private Type resolve(Ast.TypeRef ref, Set<String> generics, Type self, boolean allowNullMarker) {
        if (ref == null) return Unknown.INSTANCE;
        if (ref.name().equals("ReturnOf")) return resolveReturnOf(ref, generics, self);
        if (ref.name().equals("_")) {
            // '_' has meaning only as an entire generic *call* argument.
            // In ordinary type positions it is neither a type variable nor
            // an open nominal type; accepting it fabricates a concrete name.
            throw new IllegalArgumentException(
                    "bare '_' inference hole is only permitted as a whole generic call type argument");
        }
        if (ref.isNamedParameter()) {
            throw new IllegalArgumentException(
                    "named generic type arguments in type position are not supported yet; "
                            + "use positional type arguments");
        }
        if (ref.isTypeQuery()) {
            if (!resolvingTypeQueries.add(ref)) {
                throw new IllegalArgumentException("E_RETURN_INFER_CYCLE: cyclic typeof query");
            }
            try {
                return resolveTypeQueryValue(ref.queriedBinding(), generics, self);
            } finally {
                resolvingTypeQueries.remove(ref);
            }
        }
        if (ref.isBorrow()) return new Borrow(resolve(ref.borrowedTarget(), generics, self, allowNullMarker), ref.mutableBorrow());
        if (ref.isComplement()) return Types.notOf(resolve(ref.complementedType(), generics, self, allowNullMarker));
        if (ref.isBoolLiteral()) return new Types.BoolLiteral(ref.boolLiteralValue());
        if (ref.isStringLiteral()) return new StringLiteral(ref.stringLiteralValue());
        if (ref.name().equals("$infer$")) return Unknown.INSTANCE;
        if (ref.name().equals("self")) {
            if (self == null) {
                throw new IllegalArgumentException(
                        "'self' type is only available in an instance receiver context");
            }
            return self;
        }
        if (ref.name().equals("null")) {
            if (!allowNullMarker) throw new IllegalArgumentException("null is not a standalone type; it is only legal as Option<null>");
            return Primitive.NULL;
        }
        if (ref.isUnion()) {
            return Types.unionOf(ref.arguments().stream().map(option -> resolve(option, generics, self, allowNullMarker)).toList());
        }
        if (ref.isTupleType()) {
            Map<String, Ast.TypeRef> metadata = namedTypeParameters(ref);
            validateCollectionMetadata("Tuple", metadata);
            List<Ast.TypeRef> elements = positionalTypeArguments(ref);
            validateFixedExtentMetadata("Tuple", metadata, elements.size());
            return new Tuple(elements.stream()
                    .map(element -> resolve(element, generics, self, allowNullMarker))
                    .toList(), TupleKind.TUPLE);
        }
        if (ref.isClosedAggregateType()) {
            Map<String, Type> members = new LinkedHashMap<>();
            for (Map.Entry<String, Ast.TypeRef> member : ref.aggregateMembers().entrySet()) {
                members.put(member.getKey(), resolve(member.getValue(), generics, self, allowNullMarker));
            }
            return ref.isStructType()
                    ? Record.struct(members)
                    : new Record(members, true, AggregateKind.RECORD);
        }
        if (generics.contains(ref.name())) {
            if (!ref.arguments().isEmpty() || ref.inferArguments()) {
                throw new IllegalArgumentException(
                        "generic type variable '" + ref.name() + "' cannot be parameterized");
            }
            return new Generic(ref.name());
        }
        Type scopedType = currentTypeScope == null ? null : currentTypeScope.lookupInferredType(ref.name());
        if (scopedType != null) {
            if (!ref.arguments().isEmpty() || ref.inferArguments()) {
                throw new IllegalArgumentException(
                        "inferred type alias '" + ref.name() + "' does not accept generic arguments");
            }
            return scopedType;
        }
        if (inferredTypeNames.contains(ref.name())) {
            throw new IllegalArgumentException(
                    "inferred type alias '" + ref.name() + "' is out of scope or used before initialization");
        }

        rejectUnimportedTypeDependency(ref.name());

        // A non-public alias used by a linked class's public field is *not*
        // an imported type name in user code. Only the field's defining
        // module may expand it; otherwise a private nominal could escape.
        if (resolvingLinkedFieldAliases.get(ref.name()) == null
                && hiddenLinkedAliasNames.contains(ref.name())
                && !typeAliases.containsKey(ref.name())
                && !classes.containsKey(ref.name())) {
            throw new IllegalArgumentException(
                    "private linked type alias '" + ref.name()
                            + "' is not imported; use the public class field contract");
        }

        // The square-bracket sequence-shape syntax is an intrinsic type,
        // even when a user alias/class has the same simple name. Resolve it
        // before nominal aliases so Tuple[int,string], ~tuple<int,string>,
        // Vector[...(int,string)], etc. cannot be rebound to a user-defined
        // alias with different ownership, shape, or storage semantics.
        // Plain Tuple<T...> (without a shape) still follows the preexisting
        // nominal/generic lookup path and is handled in the collection switch.
        if (Set.of("Array", "List", "Vector", "Slice",
                "Tuple", "FixedArray", "FixedList").contains(ref.name())
                && !sequenceShapeDimensions(ref).isEmpty()) {
            return resolveCollectionType(ref, generics, self, allowNullMarker);
        }

        Ast.TypeAliasDecl alias = resolvingLinkedFieldAliases.get(ref.name());
        if (alias == null) alias = findTypeAlias(ref.name());
        if (alias != null) {
            List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                    ref, alias.genericParameters(), "type alias '" + alias.name() + "'");
            if (!resolvingAliases.add(alias)) throw new IllegalArgumentException("type alias cycle involving '" + alias.name() + "'");
            try {
                Map<String, Ast.TypeRef> substitutions = new HashMap<>();
                for (int i = 0; i < alias.genericParameters().size(); i++) {
                    substitutions.put(alias.genericParameters().get(i), ordered.get(i));
                }
                return resolve(substituteAliasType(alias.target(), substitutions), generics, self, allowNullMarker);
            } finally {
                resolvingAliases.remove(alias);
            }
        }

        validateRegisteredCoreTypeArity(ref, generics);

        // Primitive and scalar built-in types do not accept higher-kinded
        // application. Previously e.g. int<string> silently resolved to int.
        if (Set.of("i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
                "int", "uint", "bigint", "f32", "f64", "float", "decimal",
                "complex64", "complex128", "complex", "string", "String",
                "void").contains(ref.name())
                && (ref.inferArguments() || !ref.arguments().isEmpty())) {
            throw new IllegalArgumentException(
                    "non-generic built-in type '" + ref.name() + "' cannot accept type arguments");
        }

        if (Set.of("BoundedQueue", "QueueTicket", "QueuePush", "QueuePop").contains(ref.name()) && findClass(ref.name()) == null) {
            if (ref.name().equals("QueueTicket")) {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) throw new IllegalArgumentException("QueueTicket requires no type arguments");
                return new Named("QueueTicket", List.of());
            }
            if (ref.inferArguments() || ref.arguments().size() != 1)
                throw new IllegalArgumentException("BOUNDED_QUEUE_SCALAR_TRIAL: one explicit scalar payload required");
            Ast.TypeRef payload = ref.arguments().getFirst();
            Type element = resolve(payload, generics, self);
            requireLocalQueueScalar(payload, element);
            return new Named(ref.name(), List.of(element));
        }

        return switch (ref.name()) {
            case "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "int", "uint", "bigint" -> Primitive.INT;
            case "f32", "f64", "float" -> Primitive.FLOAT;
            case "decimal" -> Primitive.DECIMAL;
            case "complex64", "complex128", "complex" -> Primitive.COMPLEX;
            case "bool", "Bool" -> {
                if (!ref.arguments().isEmpty() || ref.inferArguments()) {
                    throw new IllegalArgumentException("bool/boolean does not accept type arguments or sequence shapes");
                }
                yield Primitive.BOOL;
            }
            case "string", "String" -> Primitive.STRING;
            case "Bytes" -> {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                    throw new IllegalArgumentException("Bytes is a non-generic linear value type");
                }
                yield new Named("Bytes", List.of());
            }
            case "ByteBuffer" -> {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                    throw new IllegalArgumentException("ByteBuffer is a non-generic owned buffer type");
                }
                yield new Named("ByteBuffer", List.of());
            }
            case "Symbol" -> {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                    throw new IllegalArgumentException("Symbol does not accept type arguments");
                }
                yield new Named("$builtin$Symbol", List.of());
            }
            case "void" -> Primitive.VOID;
            case "Array", "List", "Vector", "Slice", "Tuple", "FixedArray", "FixedList" -> {
                Ast.ClassDecl declared = findClass(ref.name());
                boolean hasShape = ref.arguments().stream().anyMatch(Ast.TypeRef::isSequenceShape);
                boolean hasCollectionMetadata = ref.arguments().stream()
                        .filter(Ast.TypeRef::isNamedParameter)
                        .map(Ast.TypeRef::namedParameterName)
                        .anyMatch(name -> !name.equals("T"));
                if (!Set.of("Array", "List").contains(ref.name()) && declared != null
                        && !hasShape && !hasCollectionMetadata) {
                    List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                            ref, declared.genericParameters(), "class " + declared.name());
                    yield new Named(qualifiedClassName(declared),
                            ordered.stream().map(arg -> resolve(arg, generics, self)).toList());
                }
                if (!hasShape && !hasCollectionMetadata
                        && ref.arguments().stream().anyMatch(Ast.TypeRef::isNamedParameter)) {
                    List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                            ref, List.of("T"), "collection " + ref.name());
                    yield resolveCollectionType(
                            new Ast.TypeRef(ref.name(), ordered, false),
                            generics, self, allowNullMarker);
                }
                yield resolveCollectionType(ref, generics, self, allowNullMarker);
            }
            case "DynamicStruct" -> throw new IllegalArgumentException(
                    "DynamicStruct has been removed for AOT-safe static shape semantics; "
                            + "use infer struct{...} or struct{field: Type,...}{...}");
            case "ActorId", "ActorKind" -> {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                    throw new IllegalArgumentException(
                            ref.name() + " does not accept type arguments");
                }
                yield new Named(ref.name(), List.of());
            }
            case "ActorGroup" -> {
                if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                    throw new IllegalArgumentException(
                            "ActorGroup does not accept type arguments");
                }
                yield new Named("ActorGroup", List.of());
            }
            case "Topic", "Subscription" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            ref.name() + "<T> requires exactly one explicit payload type");
                }
                Type payload = resolve(ref.arguments().getFirst(), generics, self);
                if (payload == Primitive.VOID) {
                    throw new IllegalArgumentException(
                            ref.name() + "<void> is invalid");
                }
                validateActorCallableBoundaryType(
                        payload,
                        Ast.ActorKind.SHARED,
                        false,
                        ref.name() + " payload");
                yield new Named(ref.name(), List.of(payload));
            }
            case "ActorStream" -> {
                if (ref.inferArguments() || ref.arguments().size() != 2)
                    throw new IllegalArgumentException(
                            "ActorStream<I,O> requires two explicit endpoint types");
                yield new Named("ActorStream", List.of(
                        resolve(ref.arguments().get(0), generics, self),
                        resolve(ref.arguments().get(1), generics, self)));
            }
            case "StreamOperator" -> throw new IllegalArgumentException(
                    "StreamOperator<I,O> is a reserved actor implements marker, not a runtime value type");
            case "Newable" -> throw new IllegalArgumentException(
                    "Newable[T] is a compiler-owned type-level factory contract; "
                            + "use it only in a class implements clause");
            case "ActorMail", "ActorOutput", "ActorOutputStream" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            ref.name()
                                    + " requires exactly one explicit payload type");
                }
                Type payload = resolve(
                        ref.arguments().getFirst(),
                        generics,
                        self);
                if (payload == Primitive.VOID) {
                    throw new IllegalArgumentException(
                            ref.name() + "<void> is invalid");
                }
                yield new Named(ref.name(), List.of(payload));
            }
            case "Option" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) throw new IllegalArgumentException("Option requires exactly one explicit type argument");
                Type element = resolve(ref.arguments().getFirst(), generics, self, true);
                yield new Named("Option", List.of(element));
            }
            case "TryWriteResult" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException("TryWriteResult<T> requires exactly one element type");
                }
                Type payload = resolve(ref.arguments().getFirst(), generics, self);
                validateChannelPayloadType(payload, "TryWriteResult<T>");
                yield new Named("TryWriteResult", List.of(payload));
            }
            case "Result" -> {
                if (ref.inferArguments() || ref.arguments().size() != 2) {
                    throw new IllegalArgumentException("Result requires exactly two explicit type arguments");
                }
                yield new Named("Result", List.of(
                        resolve(ref.arguments().get(0), generics, self),
                        resolve(ref.arguments().get(1), generics, self)));
            }
            case "Atomic" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1
                        || !ref.arguments().getFirst().name().equals("int")
                        || !ref.arguments().getFirst().arguments().isEmpty()) {
                    throw new IllegalArgumentException(
                            "Atomic<T> currently supports exactly Atomic<int>; other scalar widths are not lowered");
                }
                yield new Named("Atomic", List.of(Primitive.INT));
            }
            case "AtomicCompareExchange" -> throw new IllegalArgumentException(
                    "AtomicCompareExchange is compiler-generated and cannot be constructed directly");
            case "MutexGuard" -> throw new IllegalArgumentException(
                    "MutexGuard<T> is compiler-managed and cannot be named in source declarations; acquire it from lock()/try_lock()/lock_async()");
            case "Mutex" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) throw new IllegalArgumentException("Mutex requires exactly one explicit type argument");
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                if (element == Primitive.VOID) throw new IllegalArgumentException("Mutex<void> is invalid");
                if (element instanceof Borrow) {
                    throw new IllegalArgumentException("Mutex<T> requires an owned value type; borrowed payload types are invalid");
                }
                yield new Named("Mutex", List.of(element));
            }
            case "Box", "Arc", "Weak", "Rc", "RefCell", "RwLock" -> {
                Ast.ClassDecl declared = findClass(ref.name());
                if (declared != null) {
                    List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                            ref, declared.genericParameters(), "class " + declared.name());
                    yield new Named(qualifiedClassName(declared),
                            ordered.stream().map(arg -> resolve(arg, generics, self)).toList());
                }
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException(
                            ref.name() + " requires exactly one explicit type argument");
                }
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                if (element == Primitive.VOID) {
                    throw new IllegalArgumentException(ref.name() + "<void> is invalid");
                }
                if (element instanceof Borrow) {
                    throw new IllegalArgumentException(
                            ref.name() + "<T> requires an owned value type until explicit lifetime parameters are supported");
                }
                yield new Named(ref.name(), List.of(element));
            }
            case "Channel" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException("Channel requires exactly one explicit type argument");
                }
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                validateChannelPayloadType(element, "Channel<T>");
                yield new Named("Channel", List.of(element));
            }
            case "Future" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) throw new IllegalArgumentException("Future requires exactly one explicit type argument");
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                // Future<void> is the canonical completion type for nb writech.
                // OresFuture supports a null terminal payload, so void is valid here.
                yield new Named("Future", List.of(element));
            }
            case "Generator", "AsyncGenerator", "Iterator", "AsyncIterator", "IteratorResult" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) {
                    throw new IllegalArgumentException(ref.name() + " requires exactly one explicit type argument");
                }
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                if (element == Primitive.VOID) {
                    throw new IllegalArgumentException(ref.name() + "<void> is invalid");
                }
                yield new Named(ref.name().equals("Generator") ? "Iterator" : ref.name().equals("AsyncGenerator") ? "AsyncIterator" : ref.name(), List.of(element));
            }
            case "SharedMutex" -> {
                if (ref.inferArguments() || ref.arguments().size() != 1) throw new IllegalArgumentException("SharedMutex requires exactly one explicit type argument");
                Type element = resolve(ref.arguments().getFirst(), generics, self);
                if (element == Primitive.VOID) throw new IllegalArgumentException("SharedMutex<void> is invalid");
                if (!isSharedMutexPayloadSafe(element, new LinkedHashSet<>(), Map.of())) {
                    throw new IllegalArgumentException(
                            "SharedMutex<T> requires a concrete shared-safe type; borrows, Mutex, MutexGuard, Future, closures, and unresolved generic/dynamic values are not shareable");
                }
                yield new Named("SharedMutex", List.of(element));
            }
            case "Fnc", "Function" -> {
                List<Type> args = ref.arguments().stream().map(arg -> resolve(arg, generics, self)).toList();
                if (args.isEmpty()) {
                    throw new IllegalArgumentException(ref.name() + " requires at least a result type");
                }
                yield new Function(args.subList(0, args.size() - 1), args.getLast());
            }
            default -> {
                if (nominalEnums != null && nominalEnums.enums().containsKey(ref.name())) {
                    if (ref.inferArguments() || !ref.arguments().isEmpty()) {
                        throw new IllegalArgumentException(
                                "nominal enum '" + ref.name() + "' does not accept type arguments");
                    }
                    yield new Named(ref.name(), List.of());
                }
                Ast.ClassDecl knownClass = findClass(ref.name());
                if (knownClass != null) {
                    List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                            ref, knownClass.genericParameters(), "class " + knownClass.name());
                    yield new Named(qualifiedClassName(knownClass),
                            ordered.stream().map(arg -> resolve(arg, generics, self)).toList());
                }
                Ast.InterfaceDecl knownInterface = findInterface(ref.name());
                if (knownInterface != null) {
                    if (knownInterface.moduleContract()) throw new IllegalArgumentException("module contract '" + knownInterface.name() + "' is only valid in module 'conforms' clauses");
                    List<Ast.TypeRef> ordered = orderedNominalTypeArguments(
                            ref, knownInterface.genericParameters(), "interface " + knownInterface.name());
                    yield new Named(qualifiedInterfaceName(knownInterface),
                            ordered.stream().map(arg -> resolve(arg, generics, self)).toList());
                }
                if (ref.inferArguments()) {
                    throw new IllegalArgumentException("cannot infer type arguments for unknown type '" + ref.name() + "<>'");
                }
                yield new Named(ref.name(), ref.arguments().stream().map(arg -> resolve(arg, generics, self)).toList());
            }
        };
    }

    private Ast.TypeRef substituteAliasType(Ast.TypeRef ref, Map<String, Ast.TypeRef> substitutions) {
        Ast.TypeRef replacement = substitutions.get(ref.name());
        if (replacement != null && ref.arguments().isEmpty() && !ref.inferArguments()) return replacement;
        return new Ast.TypeRef(
                ref.name(),
                ref.arguments().stream().map(arg -> substituteAliasType(arg, substitutions)).toList(),
                ref.inferArguments());
    }

    private Named nominalClassType(Ast.ClassDecl klass) {
        return new Named(qualifiedClassName(klass), klass.genericParameters().stream().map(Generic::new).map(Type.class::cast).toList());
    }

    private Named nominalInterfaceType(Ast.InterfaceDecl iface) {
        return new Named(qualifiedInterfaceName(iface), iface.genericParameters().stream().map(Generic::new).map(Type.class::cast).toList());
    }

    private String qualifiedClassName(Ast.ClassDecl klass) {
        String linkedName = linkedClassNames.get(klass);
        if (linkedName != null) return linkedName;
        String owner = classOwners.get(klass);
        return owner == null || owner.equals("__root__") ? klass.name() : owner + "." + klass.name();
    }

    private String qualifiedInterfaceName(Ast.InterfaceDecl iface) {
        String owner = interfaceOwners.get(iface);
        return owner == null || owner.equals("__root__") ? iface.name() : owner + "." + iface.name();
    }

    private boolean assignable(Type actual, Type expected) {
        // Any is the open top type for owned values (borrows never widen to Any).
        if (isAnyTop(expected) && !(actual instanceof Borrow)) return true;
        // A negative constraint requires positive evidence that values are disjoint.
        // The generic/Unknown and dynamic compatibility paths below are not evidence.
        if (expected instanceof Types.Not) return Types.isAssignable(actual, expected);
        if (expected instanceof SelfType expectedSelf) {
            if (!(actual instanceof SelfType actualSelf)) return false;
            return assignable(actualSelf.bound(), expectedSelf.bound())
                    && assignable(expectedSelf.bound(), actualSelf.bound());
        }
        if (actual instanceof SelfType actualSelf) {
            return assignable(actualSelf.bound(), expected);
        }
        if (expected instanceof Generic expectedGeneric) {
            return actual instanceof Generic actualGeneric
                    && actualGeneric.name().equals(expectedGeneric.name());
        }
        if (actual instanceof Generic actualGeneric) {
            return expected instanceof Generic expectedGeneric
                    && actualGeneric.name().equals(expectedGeneric.name());
        }
        if (actual instanceof Union source) {
            return source.options().stream().allMatch(option -> assignable(option, expected));
        }
        if (expected instanceof Union target) {
            return target.options().stream().anyMatch(option -> assignable(actual, option));
        }

        // Function compatibility is contravariant in parameters and covariant
        // in results. Leaf comparisons come back through this checker so
        // nominal inheritance/interface relations remain valid inside
        // structural method signatures.
        if (actual instanceof Function source && expected instanceof Function target) {
            if (source.parameters().size() != target.parameters().size()) return false;
            if (source.async() != target.async()) return false;
            if (!source.effects().isSubsetOf(target.effects())) return false;
            if (!source.mutableParameters().equals(target.mutableParameters())) return false;
            for (int i = 0; i < source.parameters().size(); i++) {
                if (!assignable(target.parameters().get(i), source.parameters().get(i))) return false;
            }
            return assignable(source.result(), target.result());
        }

        if (actual instanceof Record sourceShape && expected instanceof Record targetShape) {
            return structuralRecordAssignable(sourceShape, targetShape);
        }

        // Invariant generic arguments that are mutually assignable through
        // nominal enum variants (ported from #1598). Two-way recursion is
        // exponential in nesting depth, so only programs with enums enter it
        // and equal arguments short-circuit.
        if (nominalEnums != null && !nominalEnums.enums().isEmpty()
                && actual instanceof Named actualNamed
                && expected instanceof Named expectedNamed
                && actualNamed.name().equals(expectedNamed.name())
                && actualNamed.arguments().size() == expectedNamed.arguments().size()) {
            boolean invariant = true;
            for (int i = 0; i < actualNamed.arguments().size(); i++) {
                Type a = actualNamed.arguments().get(i);
                Type b = expectedNamed.arguments().get(i);
                if (!a.equals(b) && (!assignable(a, b) || !assignable(b, a))) {
                    invariant = false;
                    break;
                }
            }
            if (invariant) return true;
        }

        if (isNominalEnumVariantAssignable(actual, expected)) return true;

        if (Types.isAssignable(actual, expected)) return true;

        if (actual instanceof Named actualNamed && expected instanceof Record targetShape) {
            Ast.InterfaceDecl actualContract = findInterface(actualNamed.name());
            if (actualContract != null && actualContract.moduleContract()) return false;
            Ast.ClassDecl klass = findClass(actualNamed.name());
            if (klass != null) {
                // Actors are mailbox/capability identities, not ordinary
                // structural objects. Never erase that boundary by shape.
                if (klass.actorKind() != Ast.ActorKind.NONE) return false;
                Type specializedShape = substituteGenerics(
                        publicClassShape(klass, new LinkedHashSet<>()),
                        classGenericBindings(klass, actualNamed));
                return specializedShape instanceof Record record
                        && structuralRecordAssignable(record, targetShape);
            }

            Ast.InterfaceDecl iface = findInterface(actualNamed.name());
            if (iface != null) {
                Type specializedShape = substituteGenerics(
                        interfaceShape(iface, Set.copyOf(iface.genericParameters()), new LinkedHashSet<>()),
                        genericBindings(
                                iface.genericParameters(),
                                actualNamed.arguments(),
                                "interface " + iface.name()));
                return specializedShape instanceof Record record
                        && structuralRecordAssignable(record, targetShape);
            }
            return false;
        }

        if (actual instanceof Named actualNamed && expected instanceof Named expectedNamed) {
            Ast.InterfaceDecl actualInterface = findInterface(actualNamed.name());
            Ast.InterfaceDecl expectedInterface = findInterface(expectedNamed.name());
            if ((actualInterface != null && actualInterface.moduleContract())
                    || (expectedInterface != null && expectedInterface.moduleContract())) {
                return false;
            }
            if (findClass(actualNamed.name()) != null) {
                if (findClass(expectedNamed.name()) != null
                        && classTypeExtends(actualNamed, expectedNamed, new LinkedHashSet<>())) {
                    return true;
                }
                if (findInterface(expectedNamed.name()) != null
                        && classTypeImplements(actualNamed, expectedNamed, new LinkedHashSet<>())) {
                    return true;
                }
            }
            if (findInterface(actualNamed.name()) != null
                    && findInterface(expectedNamed.name()) != null
                    && interfaceTypeExtends(actualNamed, expectedNamed, new LinkedHashSet<>())) {
                return true;
            }
        }
        return false;
    }

    private boolean isNominalEnumVariantAssignable(Type actual, Type expected) {
        if (!(actual instanceof Named variant)
                || !(expected instanceof Named enumeration)
                || !variant.arguments().isEmpty()
                || !enumeration.arguments().isEmpty()
                || nominalEnums == null) {
            return false;
        }
        NominalEnumRegistry.Case enumCase =
                nominalEnums.caseOrNull(variant.name());
        return enumCase != null && enumCase.owner().equals(enumeration.name());
    }

    private static boolean aggregateKindsCompatible(
            AggregateKind left, AggregateKind right) {
        if (left == right) return true;
        // CONTRACT is an explicit structural view, not a stored data kind.
        // Concrete structs may satisfy that view without becoming RECORD data.
        if (left == AggregateKind.STRUCT && right == AggregateKind.CONTRACT) return true;
        if (left == AggregateKind.STRUCT || right == AggregateKind.STRUCT) return false;
        return true;
    }

    private static boolean methodContractMember(String key) {
        return key.startsWith("instance$")
                && key.contains("$arity")
                && key.contains("$generics");
    }

    /** Data members visible through [] on an internal structural contract. */
    private Map<String, Type> indexableRecordMembers(Record record) {
        if (record.kind() != AggregateKind.CONTRACT) return record.members();
        LinkedHashMap<String, Type> fields = new LinkedHashMap<>();
        for (Map.Entry<String, Type> entry : record.members().entrySet()) {
            if (!methodContractMember(entry.getKey())) {
                fields.put(entry.getKey(), entry.getValue());
            }
        }
        return java.util.Collections.unmodifiableMap(fields);
    }

    private boolean structuralRecordAssignable(Record actual, Record expected) {
        if (!aggregateKindsCompatible(actual.kind(), expected.kind())) return false;
        if (expected.kind() == AggregateKind.STRUCT
                && actual.members().size() != expected.members().size()) return false;
        // A read-only structural view can be covariant, but a writable
        // structural alias must be invariant in each exposed member. Do not
        // use bidirectional assignability: Unknown and Generic are permissive.
        if (!expected.readOnly() && actual.readOnly()) return false;
        for (Map.Entry<String, Type> required : expected.members().entrySet()) {
            Type candidate = actual.members().get(required.getKey());
            if (candidate == null) return false;
            if (expected.readOnly()) {
                if (!candidate.equals(required.getValue())
                        && (Types.containsUncertainType(candidate)
                                || !assignable(candidate, required.getValue()))) return false;
            } else if (!candidate.equals(required.getValue())) {
                return false;
            }
        }
        return true;
    }

    private Named concreteClassReference(Ast.TypeRef ref, Ast.ClassDecl owner, Named ownerType) {
        Type pattern = resolve(ref, Set.copyOf(owner.genericParameters()), nominalClassType(owner));
        Type concrete = substituteGenerics(pattern, classGenericBindings(owner, ownerType));
        if (!(concrete instanceof Named named)) {
            throw new IllegalArgumentException("class relationship must resolve to a named type");
        }
        return named;
    }

    private boolean classTypeExtends(Named actualType, Named expectedType, Set<Named> seen) {
        if (Types.isAssignable(actualType, expectedType)) return true;
        if (!seen.add(actualType)) return false;

        Ast.ClassDecl actual = findClass(actualType.name());
        if (actual == null) return false;
        for (Ast.TypeRef parentRef : actual.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, actual);
            if (parent == null) continue;
            Named parentType = concreteClassReference(parentRef, actual, actualType);
            if (Types.isAssignable(parentType, expectedType)
                    || classTypeExtends(parentType, expectedType, seen)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolve the generic result of a nominal HasFuture<T> capability.
     * Follow instantiated class/interface parent edges rather than
     * guessing a result from a method name, and reject ambiguous paths.
     */
    private Type hasFutureResult(Type candidate, Set<Named> seen) {
        if (!(candidate instanceof Named named)) return null;
        // Type arguments can change along a recursive nominal edge:
        // Loop<T> -> Loop<Array<T>> -> Loop<Array<Array<T>>> ...
        // Checking equality of the complete Named<T> is not a cycle guard.
        // Use a path-local nominal identity guard and release it on return,
        // so both sides of a legal diamond still contribute to ambiguity checks.
        for (Named ancestor : seen) {
            if (ancestor.name().equals(named.name())) {
                throw new IllegalArgumentException(
                        "cyclic HasFuture<T> class/trait inheritance involving " + named.name());
            }
        }
        seen.add(named);
        try {
            Ast.InterfaceDecl iface = findInterface(named.name());
            if (iface != null && iface.name().equals("HasFuture")) {
                if (iface.moduleContract() || named.arguments().size() != 1) return null;
                return named.arguments().getFirst();
            }
            Type result = null;
            Ast.ClassDecl klass = findClass(named.name());
            if (klass != null) {
                for (Ast.TypeRef ref : klass.interfaces()) {
                    // Static factory and actor-port witnesses are checked in
                    // their dedicated paths, not runtime instance interfaces.
                    if (ref.name().equals("Newable") || ref.name().equals("StreamOperator")) continue;
                    Type discovered = hasFutureResult(
                            concreteClassReference(ref, klass, named), seen);
                    result = mergeAwaitResult(result, discovered);
                }
                for (Ast.TypeRef ref : klass.parents()) {
                    Ast.ClassDecl parent = resolveClassParent(ref, klass);
                    if (parent == null) continue;
                    Type discovered = hasFutureResult(
                            concreteClassReference(ref, klass, named), seen);
                    result = mergeAwaitResult(result, discovered);
                }
            }
            if (iface != null && !iface.moduleContract()) {
                for (Ast.TypeRef ref : iface.parents()) {
                    Type discovered = hasFutureResult(
                            concreteInterfaceParentType(ref, iface, named), seen);
                    result = mergeAwaitResult(result, discovered);
                }
            }
            return result;
        } finally {
            seen.remove(named);
        }
    }

    private Type mergeAwaitResult(Type prior, Type next) {
        if (next == null) return prior;
        if (prior != null && !prior.equals(next)) {
            throw new IllegalArgumentException(
                    "ambiguous HasFuture<T> result types: " + prior + " and " + next);
        }
        return next;
    }

    private boolean classTypeImplements(Named actualType, Named expectedInterfaceType, Set<Named> seen) {
        if (!seen.add(actualType)) return false;
        Ast.ClassDecl actual = findClass(actualType.name());
        if (actual == null) return false;

        for (Ast.TypeRef ifaceRef : actual.interfaces()) {
            if (ifaceRef.name().equals("Newable") || ifaceRef.name().equals("StreamOperator")) continue;
            Named ifaceType = concreteClassReference(ifaceRef, actual, actualType);
            if (interfaceTypeExtends(ifaceType, expectedInterfaceType, new LinkedHashSet<>())) {
                return true;
            }
        }

        for (Ast.TypeRef parentRef : actual.parents()) {
            Ast.ClassDecl parent = resolveClassParent(parentRef, actual);
            if (parent == null) continue;
            Named parentType = concreteClassReference(parentRef, actual, actualType);
            if (classTypeImplements(parentType, expectedInterfaceType, seen)) return true;
        }
        return false;
    }

    private boolean interfaceTypeExtends(Named actualType, Named expectedType, Set<Named> seen) {
        if (Types.isAssignable(actualType, expectedType)) return true;
        if (!seen.add(actualType)) return false;

        Ast.InterfaceDecl actual = findInterface(actualType.name());
        if (actual == null) return false;
        Map<String, Type> bindings = genericBindings(
                actual.genericParameters(),
                actualType.arguments(),
                "interface " + actual.name());
        Set<String> generics = Set.copyOf(actual.genericParameters());

        for (Ast.TypeRef parentRef : actual.parents()) {
            Type pattern = resolve(parentRef, generics, null);
            Type concrete = substituteGenerics(pattern, bindings);
            if (!(concrete instanceof Named parentType)) {
                throw new IllegalArgumentException("interface relationship must resolve to a named type");
            }
            if (Types.isAssignable(parentType, expectedType)
                    || interfaceTypeExtends(parentType, expectedType, seen)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasFunctionFamily(String name) {
        if (ambiguousFunctions.contains(name)) {
            throw new IllegalArgumentException(
                    "ambiguous function/routine name '" + name + "'; qualify it with its module");
        }
        return functions.containsKey(name);
    }

    private Ast.FunctionDecl findFunction(String name, int arity) {
        if (ambiguousFunctions.contains(name)) {
            throw new IllegalArgumentException(
                    "ambiguous function/routine name '" + name + "'; qualify it with its module");
        }
        LinkedHashMap<Integer, Ast.FunctionDecl> family = functions.get(name);
        return family == null ? null : family.get(arity);
    }

    private Ast.FunctionDecl findSingleFunction(String name) {
        if (ambiguousFunctions.contains(name)) {
            throw new IllegalArgumentException(
                    "ambiguous function/routine name '" + name + "'; qualify it with its module");
        }
        return singleFunction(functions.get(name), name);
    }

    private Ast.FunctionDecl findQualifiedFunction(String qualifiedName, int arity) {
        LinkedHashMap<Integer, Ast.FunctionDecl> family = functions.get(qualifiedName);
        return family == null ? null : family.get(arity);
    }

    private Ast.FunctionDecl findSingleQualifiedFunction(String qualifiedName) {
        return singleFunction(functions.get(qualifiedName), qualifiedName);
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
        if (ambiguousClasses.contains(name)) throw new IllegalArgumentException("ambiguous class name '" + name + "'; qualify it with its module");
        return classes.get(name);
    }

    private Ast.InterfaceDecl findInterface(String name) {
        if (ambiguousInterfaces.contains(name)) throw new IllegalArgumentException("ambiguous interface name '" + name + "'; qualify it with its module");
        return interfaces.get(name);
    }

    private Ast.TypeAliasDecl findTypeAlias(String name) {
        if (ambiguousTypeAliases.contains(name)) throw new IllegalArgumentException("ambiguous type alias '" + name + "'; qualify it with its module");
        return typeAliases.get(name);
    }

    private Set<String> uniqueGenerics(List<String> names, String owner) {
        Set<String> result = new HashSet<>();
        for (String name : names) {
            rejectReservedSymbolTypeName(name, "generic parameter in " + owner);
            if (!result.add(name)) throw new IllegalArgumentException("duplicate generic '" + name + "' in " + owner);
        }
        return result;
    }

    private record SwitchLiteralCaseKey(Class<?> nominalType, Object value) { }

    private boolean constant(Ast.Expr expr) {
        if (expr instanceof Ast.LiteralExpr) return true;
        if (expr instanceof Ast.UnaryExpr unary) return constant(unary.operand());
        if (expr instanceof Ast.BinaryExpr binary) return constant(binary.left()) && constant(binary.right());
        if (expr instanceof Ast.ConditionalExpr conditional) return constant(conditional.condition()) && constant(conditional.whenTrue()) && constant(conditional.whenFalse());
        if (expr instanceof Ast.ListExpr list) return list.elements().stream().allMatch(this::constant);
        if (expr instanceof Ast.TupleExpr tuple) return tuple.elements().stream().allMatch(this::constant);
        if (expr instanceof Ast.ObjectExpr object) return object.fields().stream().allMatch(field -> constant(field.value()));
        return false;
    }

    private static Ast.RuntimeCallExpr boundedCaughtRethrow(Ast.TryStmt attempted) {
        if (attempted.catchBody().size() != 1
                || !(attempted.catchBody().getFirst() instanceof Ast.IfStmt branch)
                || branch.branches().size() != 1 || branch.elseBody().size() != 1)
            return null;
        Ast.IfBranch matched = branch.branches().getFirst();
        if (!(matched.condition() instanceof Ast.TypeTestExpr test)
                || !(test.value() instanceof Ast.NameExpr tested)
                || !tested.name().equals(attempted.errorName())
                || !test.targetType().name().equals("ArithmeticOverflowError")
                || !test.targetType().arguments().isEmpty() || test.binding() != null
                || matched.body().size() != 1
                || !(matched.body().getFirst() instanceof Ast.ReturnStmt)
                || !(branch.elseBody().getFirst() instanceof Ast.ExprStmt other)
                || !(other.expression() instanceof Ast.RuntimeCallExpr runtime)
                || !runtime.operation().equals("$caught_rethrow")
                || runtime.arguments().size() != 1
                || !(runtime.arguments().getFirst() instanceof Ast.NameExpr rethrown)
                || !rethrown.name().equals(attempted.errorName()))
            return null;
        return runtime;
    }

    static boolean isExceptionalEffect(Ast.RuntimeCallExpr runtime) {
        String op = runtime.operation();
        return op.equals("throw") || op.equals("raise") || op.equals("panic") || op.equals("$caught_rethrow");
    }

    /**
     * Exceptional payloads in the local-source compatibility lane must reach
     * the exact compiler-injected Error declaration, not a user class with the
     * same spelling. Ordinary user Error classes remain legal as values.
     * The internal $Prelude marker is compiler-owned in parsed source; this
     * check is not authentication for an arbitrary host-constructed AST.
     * Imported/qualified/generic ancestry requires separate linker evidence.
     */
    private boolean isErrorType(Type type) {
        if (!(type instanceof Named named) || !named.arguments().isEmpty()) return false;
        Ast.ClassDecl root = classes.get("__root__.Error");
        if (root == null || !isPreludeClass(root)
                || !"__root__".equals(classOwners.get(root))) return false;
        try {
            NominalErrorProof.requireNominalError(Ast.TypeRef.simple(named.name()), root, ref -> {
                Ast.ClassDecl resolved = findClass(ref.name());
                // A local-only proof cannot borrow identity from an import or
                // resolve a parent in a different lexical module.
                return resolved != null && "__root__".equals(classOwners.get(resolved))
                        && !linkedClassNames.containsKey(resolved) ? resolved : null;
            });
            return true;
        } catch (IllegalArgumentException invalidOrUnresolved) {
            return false;
        }
    }

    private boolean definitelyReturns(List<Ast.Stmt> body) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.ReturnStmt) return true;
            // throw/raise/panic never complete normally.
            if (stmt instanceof Ast.ExprStmt effect
                    && effect.expression() instanceof Ast.RuntimeCallExpr runtime
                    && isExceptionalEffect(runtime)) return true;
            if (stmt instanceof Ast.BlockStmt block && definitelyReturns(block.body())) return true;
            if (stmt instanceof Ast.TaskScopeStmt scope && definitelyReturns(scope.body())) return true;
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope
                    && definitelyReturns(scope.body())) return true;
            if (stmt instanceof Ast.LoopStmt loop && !containsBreakForCurrentLoop(loop.body())) return true;
            if (stmt instanceof Ast.IfStmt conditional) {
                boolean allBranches = !conditional.branches().isEmpty()
                        && conditional.branches().stream().allMatch(branch -> definitelyReturns(branch.body()))
                        && !conditional.elseBody().isEmpty()
                        && definitelyReturns(conditional.elseBody());
                if (allBranches) return true;
            }
            if (stmt instanceof Ast.MatchStmt matched
                    && !matched.arms().isEmpty()
                    && matched.arms().stream().allMatch(arm -> definitelyReturns(arm.body()))) return true;
            if (stmt instanceof Ast.SwitchStmt switched
                    && !switched.defaultBody().isEmpty()
                    && switched.cases().stream().allMatch(arm -> definitelyReturns(arm.body()))
                    && definitelyReturns(switched.defaultBody())) return true;
            if (stmt instanceof Ast.TryStmt attempted) {
                if (definitelyReturns(attempted.finallyBody())) return true;
                // Without catch, the exceptional path rethrows rather than falling through.
                if (definitelyReturns(attempted.body())
                        && (!attempted.hasCatch() || definitelyReturns(attempted.catchBody()))) return true;
            }
        }
        return false;
    }

    private boolean containsBreakForCurrentLoop(List<Ast.Stmt> body) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.BreakStmt) return true;
            if (stmt instanceof Ast.BlockStmt block && containsBreakForCurrentLoop(block.body())) return true;
            if (stmt instanceof Ast.TaskScopeStmt scope
                    && containsBreakForCurrentLoop(scope.body())) return true;
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope
                    && containsBreakForCurrentLoop(scope.body())) return true;
            if (stmt instanceof Ast.IfStmt conditional) {
                for (Ast.IfBranch branch : conditional.branches()) {
                    if (containsBreakForCurrentLoop(branch.body())) return true;
                }
                if (containsBreakForCurrentLoop(conditional.elseBody())) return true;
            } else if (stmt instanceof Ast.MatchStmt matched) {
                for (Ast.MatchArm arm : matched.arms()) {
                    if (containsBreakForCurrentLoop(arm.body())) return true;
                }
            } else if (stmt instanceof Ast.SwitchStmt switched) {
                for (Ast.SwitchCase arm : switched.cases()) {
                    if (containsBreakForCurrentLoop(arm.body())) return true;
                }
                if (containsBreakForCurrentLoop(switched.defaultBody())) return true;
            } else if (stmt instanceof Ast.TryStmt attempted) {
                if (containsBreakForCurrentLoop(attempted.body())
                        || containsBreakForCurrentLoop(attempted.catchBody())
                        || containsBreakForCurrentLoop(attempted.finallyBody())) return true;
            }
        }
        return false;
    }

    private boolean hasInferredArgs(Ast.TypeRef ref) {
        return ref.inferArguments() || ref.arguments().stream().anyMatch(this::hasInferredArgs);
    }

    private void requireRuntimeValue(Type actual, String where) {
        // Identity-based traversal protects recursive inferred shapes from
        // unbounded validation, without conflating structurally equal types.
        requireRuntimeValue(actual, where, new IdentityHashMap<>());
    }

    private void requireRuntimeValue(
            Type actual, String where, IdentityHashMap<Type, Boolean> visited) {
        if (visited.put(actual, Boolean.TRUE) != null) return;
        if (actual instanceof ClassNamespace namespace) {
            throw new IllegalArgumentException(
                    "E_TYPE_NOT_VALUE: " + where + " cannot use class declaration '"
                            + namespace.className() + "' as a runtime value; "
                            + "construct an instance or access a static member");
        }
        // All compiler type wrappers must be inspected. Unknown and generic
        // value slots do not authorize a namespace to become a runtime object.
        if (actual instanceof Record record) {
            record.members().forEach((name, member) ->
                    requireRuntimeValue(member, where + "." + name, visited));
        } else if (actual instanceof Tuple tuple) {
            for (Type element : tuple.elements()) {
                requireRuntimeValue(element, where + " tuple element", visited);
            }
        } else if (actual instanceof ListType list) {
            requireRuntimeValue(list.element(), where + " list element", visited);
        } else if (actual instanceof Function function) {
            requireRuntimeValue(function.result(), where + " callable result", visited);
            for (Type param : function.parameters()) {
                requireRuntimeValue(param, where + " callable parameter", visited);
            }
        } else if (actual instanceof Named named) {
            for (Type argument : named.arguments()) {
                requireRuntimeValue(argument, where + " generic value type", visited);
            }
        } else if (actual instanceof Union union) {
            for (Type option : union.options()) {
                requireRuntimeValue(option, where + " union alternative", visited);
            }
        } else if (actual instanceof Borrow borrow) {
            requireRuntimeValue(borrow.target(), where + " borrowed value", visited);
        } else if (actual instanceof SelfType receiver) {
            requireRuntimeValue(receiver.bound(), where + " self bound", visited);
        } else if (actual instanceof Types.Not excluded) {
            requireRuntimeValue(excluded.excluded(), where + " exclusion type", visited);
        }
    }

    private void requireAssignable(Type actual, Type expected, String where) {
        // Never allow the compiler-only static-class receiver to satisfy an
        // inferred, generic or Unknown value slot (including return/argument
        // positions). Static member lookup uses ClassNamespace directly and
        // does not go through runtime value assignment.
        requireRuntimeValue(actual, where);
        // Implicit argument borrow!: an owned argument satisfies a borrowed
        // parameter of the same referent type; OwnershipChecker proves the loan.
        if (where.startsWith("argument ") && expected instanceof Borrow borrowed
                && !(actual instanceof Borrow) && assignable(actual, borrowed.target())) return;
        if (!assignable(actual, expected)) throw new IllegalArgumentException(where + " has type " + actual + " but expected " + expected);
    }

    private String methodContractKey(String name, int arity, int genericArity) {
        return CallableSelector.instance(name, arity).contractKey(genericArity);
    }



    private static final class Env {
        private final Env parent;
        private boolean conditionCaptures;
        private final IdentityHashMap<Ast.CaptureExpr, Type> captureTypes = new IdentityHashMap<>();
        private final boolean descendantsNonLexical;
        private final boolean deferredCaptureBoundary;
        private final Map<String, Binding> bindings = new HashMap<>();
        // Strict-only source spellings, kept separate from legacy erasure types.
        private final Map<String, Ast.TypeRef> strictSourceTypes = new HashMap<>();
        private void defineStrictSourceType(String name, Ast.TypeRef source) {
            if (!bindings.containsKey(name)) {
                throw new IllegalStateException("strict type provenance requires a declared binding");
            }
            strictSourceTypes.put(name, source);
        }
        private Ast.TypeRef lookupStrictSourceType(String name) {
            if (bindings.containsKey(name)) return strictSourceTypes.get(name);
            return parent == null ? null : parent.lookupStrictSourceType(name);
        }
        /** Literal integer constants used only for exact fixed-product index selection. */
        private final Map<String, Long> constantIntegers = new HashMap<>();
        /** Literal string constants used only for exact fixed-product field selection. */
        private final Map<String, String> constantStrings = new HashMap<>();
        /** Evaluated bool constants for independent, immutable nested declarations. */
        private final Map<String, Boolean> constantBooleans = new HashMap<>();
        /** Folded scalar const values (typed, or untyped when foldable) for the const evaluator only. */
        private final Map<String, Object> scalarConstants = new HashMap<>();
        private final Map<String, Type> inferredTypes = new HashMap<>();
        private final Set<String> reservedInferredNames = new HashSet<>();
        /**
         * Shared by lexical descendants of one callable/root environment.
         * A short inferred alias may not silently reuse a name whose defining
         * block has ended; a separate callable gets a fresh domain.
         */
        private final Set<String> seenInferredNames;
        private void reserveInferredType(String name) {
            if (hasReservedInferredType(name) || lookupInferredType(name) != null
                    || seenInferredNames.contains(name)
                    || !reservedInferredNames.add(name)) {
                throw new IllegalArgumentException("duplicate or shadowed inferred type '" + name + "'");
            }
            seenInferredNames.add(name);
        }
        private boolean hasSeenInferredType(String name) {
            return seenInferredNames.contains(name);
        }
        private boolean hasReservedInferredType(String name) {
            return reservedInferredNames.contains(name)
                    || parent != null && parent.hasReservedInferredType(name);
        }
        private void defineInferredType(String name, Type type) {
            if (!reservedInferredNames.contains(name)
                    || inferredTypes.putIfAbsent(name, type) != null) {
                throw new IllegalArgumentException("duplicate or shadowed inferred type '" + name + "'");
            }
        }
        private Type lookupInferredType(String name) {
            Type local = inferredTypes.get(name);
            return local != null ? local : parent == null ? null : parent.lookupInferredType(name);
        }
        private Env(Env parent) {
            this(
                    parent,
                    parent != null && parent.descendantsNonLexical,
                    parent != null && parent.deferredCaptureBoundary);
        }
        private Env(Env parent, boolean descendantsNonLexical) {
            this(
                    parent,
                    descendantsNonLexical,
                    parent != null && parent.deferredCaptureBoundary);
        }
        private Env(
                Env parent,
                boolean descendantsNonLexical,
                boolean deferredCaptureBoundary) {
            this.parent = parent;
            this.descendantsNonLexical = descendantsNonLexical;
            this.deferredCaptureBoundary = deferredCaptureBoundary;
            this.seenInferredNames =
                    parent == null ? new HashSet<>() : parent.seenInferredNames;
        }
        private boolean descendantsNonLexical() { return descendantsNonLexical; }
        private void define(String name, Type type, Ast.BindingKind kind) {
            define(name, type, kind, Set.of());
        }
        private void define(
                String name,
                Type type,
                Ast.BindingKind kind,
                Set<String> uninitializedFields) {
            if (bindings.putIfAbsent(name, new Binding(type, kind, uninitializedFields)) != null) {
                throw new IllegalArgumentException("duplicate binding '" + name + "'");
            }
        }
        private void defineConstantInteger(String name, long value) {
            if (!bindings.containsKey(name)) {
                throw new IllegalStateException(
                        "constant integer metadata requires an existing binding '" + name + "'");
            }
            constantIntegers.put(name, value);
        }
        private Long lookupConstantInteger(String name) {
            if (bindings.containsKey(name)) return constantIntegers.get(name);
            return parent == null ? null : parent.lookupConstantInteger(name);
        }
        private void defineConstantString(String name, String value) {
            if (!bindings.containsKey(name)) {
                throw new IllegalStateException(
                        "constant string metadata requires an existing binding '" + name + "'");
            }
            constantStrings.put(name, value);
        }
        private String lookupConstantString(String name) {
            if (bindings.containsKey(name)) return constantStrings.get(name);
            return parent == null ? null : parent.lookupConstantString(name);
        }
        private void defineConstantBoolean(String name, boolean value) {
            if (!bindings.containsKey(name)) {
                throw new IllegalStateException("boolean constant metadata requires existing binding");
            }
            constantBooleans.put(name, value);
        }
        private Boolean lookupConstantBoolean(String name) {
            if (bindings.containsKey(name)) return constantBooleans.get(name);
            return parent == null ? null : parent.lookupConstantBoolean(name);
        }
        private void defineScalarConstant(String name, Object value) {
            if (!bindings.containsKey(name)) {
                throw new IllegalStateException("scalar constant metadata requires existing binding");
            }
            scalarConstants.put(name, value);
        }
        private Object lookupScalarConstant(String name) {
            if (bindings.containsKey(name)) return scalarConstants.get(name);
            return parent == null ? null : parent.lookupScalarConstant(name);
        }
        private Binding lookup(String name) {
            Binding binding = bindings.get(name);
            if (binding != null) return binding;
            if (parent == null) return null;
            Binding inherited = parent.lookup(name);
            if (deferredCaptureBoundary
                    && inherited != null
                    && inherited.hasUninitializedFields()) {
                throw new IllegalArgumentException(
                        "cannot capture partially initialized explicit struct '" + name
                                + "' in deferred code; initialize all declared fields first");
            }
            return inherited;
        }
        private void replace(String name, Type type, Ast.BindingKind kind) {
            if (!bindings.containsKey(name)) throw new IllegalArgumentException("unknown binding '" + name + "'");
            bindings.put(name, new Binding(type, kind, Set.of()));
            constantIntegers.remove(name);
            constantStrings.remove(name);
        }
        private void markInitialized(String name, String field) {
            Binding binding = lookup(name);
            if (binding != null) binding.markInitialized(field);
        }

        private Map<Binding, Set<String>> initializationSnapshot() {
            Map<Binding, Set<String>> snapshot = new IdentityHashMap<>();
            collectInitialization(snapshot);
            return snapshot;
        }

        private void collectInitialization(Map<Binding, Set<String>> snapshot) {
            if (parent != null) parent.collectInitialization(snapshot);
            for (Binding binding : bindings.values()) {
                snapshot.put(binding, new LinkedHashSet<>(binding.uninitializedFields));
            }
        }

        private void restoreInitialization(Map<Binding, Set<String>> snapshot) {
            for (Map.Entry<Binding, Set<String>> entry : snapshot.entrySet()) {
                entry.getKey().setUninitializedFields(entry.getValue());
            }
        }

        private void mergeInitialization(List<Map<Binding, Set<String>>> exits) {
            if (exits.isEmpty()) return;
            for (Binding binding : exits.getFirst().keySet()) {
                LinkedHashSet<String> maybeUninitialized = new LinkedHashSet<>();
                for (Map<Binding, Set<String>> exit : exits) {
                    Set<String> state = exit.get(binding);
                    if (state != null) maybeUninitialized.addAll(state);
                }
                binding.setUninitializedFields(maybeUninitialized);
            }
        }

        private static final class Binding {
            private final Type type;
            private final Ast.BindingKind kind;
            private final Set<String> uninitializedFields;
            private boolean exactAggregate;
            private Ast.TypeRef closedCallableSource;
            private Map<String, String> strictRecordWidths = Map.of();
            private Map<Integer, String> strictTupleWidths = Map.of();

            private Binding(Type type, Ast.BindingKind kind, Set<String> uninitializedFields) {
                this.type = type;
                this.kind = kind;
                this.uninitializedFields = new LinkedHashSet<>(uninitializedFields);
            }
            private Type type() { return type; }
            private Ast.BindingKind kind() { return kind; }
            private boolean exactAggregate() { return exactAggregate; }
            private void setExactAggregate(boolean value) { exactAggregate = value; }
            private boolean hasUninitializedFields() { return !uninitializedFields.isEmpty(); }
            private boolean isUninitialized(String field) { return uninitializedFields.contains(field); }
            private Set<String> uninitializedFields() {
                return java.util.Collections.unmodifiableSet(uninitializedFields);
            }
            private void markInitialized(String field) { uninitializedFields.remove(field); }
            private void setUninitializedFields(Set<String> fields) {
                uninitializedFields.clear();
                uninitializedFields.addAll(fields);
            }
        }
    }
}
