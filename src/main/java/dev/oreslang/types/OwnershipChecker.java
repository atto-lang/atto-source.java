package dev.oreslang.types;

import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.ast.Ast;
import dev.oreslang.ast.CallableSelector;
import dev.oreslang.imports.ImportRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oreslang.types.OwnershipDiagnosticCode.*;

/**
 * Ownership / borrow / closure-capture analysis.
 *
 * This pass is intentionally independent of the interpreter. Borrows erase at
 * runtime; compile-time ownership remains authoritative for every backend.
 *
 * Current model:
 * - primitive immutable values are Copy;
 * - class/list/object/function values are move-only by default;
 * - by-value call/binding/return moves move-only values;
 * - &T permits shared immutable borrows;
 * - &mut T is exclusive and requires a mutable owner;
 * - Bar mut b makes an owned parameter mutable inside the callee;
 * - escaping closures own non-Copy captures and mutable captures;
 * - closures may not capture a borrow (pass it as a lambda parameter instead);
 * - moving an outer value from a repeating loop is rejected conservatively.
 */
public final class OwnershipChecker {
    /**
     * Opt-in same-pass shadow events. This is a partial trace of accepted
     * ownership transitions, never a second checker or a Rust proof receipt.
     * Names are diagnostic labels, not canonical typed owner IDs.
     */
    public record BorrowShadowEventV0(String kind, String binding, int sharedLoans, boolean mutableLoan) { }
    @FunctionalInterface
    public interface BorrowShadowSinkV0 {
        void record(BorrowShadowEventV0 event);
    }
    private static final int MAX_BORROW_SHADOW_EVENTS_V0 = 65_536;
    private List<BorrowShadowEventV0> stagedBorrowShadowEvents;

    private void shadowEvent(String kind, VarState owner) {
        List<BorrowShadowEventV0> events = stagedBorrowShadowEvents;
        if (events == null) return; // normal compiler path has no trace allocation
        if (events.size() >= MAX_BORROW_SHADOW_EVENTS_V0) {
            throw new IllegalStateException("borrow shadow event budget exceeded");
        }
        VarState root = owner == null ? null : ownershipRoot(owner);
        events.add(new BorrowShadowEventV0(kind,
                root == null ? "" : root.debugName,
                root == null ? 0 : root.immutableBorrows,
                root != null && root.mutableBorrowed));
    }

    /**
     * Records accepted operations in the existing compiler pass, but
     * publishes them only after validation of the entire program succeeds.
     * These are partial diagnostic observations, never proof of typed-MIR parity.
     * Sink failures stop before Task capability admissions are published.
     */
    public static Ast.Program checkWithBorrowShadowV0(
            Ast.Program program, BorrowShadowSinkV0 sink) {
        java.util.Objects.requireNonNull(sink, "borrow shadow sink");
        OwnershipChecker checker = new OwnershipChecker(program);
        checker.stagedBorrowShadowEvents = new ArrayList<>();
        checker.validate(program);
        for (BorrowShadowEventV0 event : checker.stagedBorrowShadowEvents) {
            sink.record(event);
        }
        checker.publishTaskAdmissions();
        return program;
    }
    private record ResolvedMethod(Ast.ClassDecl owner, Ast.TypeRef ownerType, Ast.MethodDecl method) { }
    private record ResolvedField(Ast.ClassDecl owner, Ast.TypeRef ownerType, Ast.FieldDecl field) { }
    private record CallSignature(List<Ast.Param> parameters, Ast.TypeRef result) { }

    private record ResolvedInterfaceMethod(
            Ast.InterfaceDecl owner, Ast.TypeRef type, Ast.InterfaceFunctionDecl method) { }
    private final NominalEnumRegistry.Registry nominalEnums;
    /** Whether an enum can be copied, asked once per enum: layers can name each other exponentially often. */
    private final java.util.Map<Ast.TypeRef, Boolean> copyableEnums = new java.util.HashMap<>();
    // Must retain every (module, name, arity) slot. A name-only map loses
    // one overload and can silently skip/misapply its move/borrow effects.
    private final Map<String, Map<Integer, Ast.FunctionDecl>> functions = new HashMap<>();
    private final Map<String, String> unqualifiedFunctionOwners = new HashMap<>();
    private final Map<String, Ast.ClassDecl> classes = new HashMap<>();
    // Ownership must agree with the typed nominal HasFuture<T> projection:
    // awaiting a capability yields T, not the move-only wrapper object.
    private final Map<String, Ast.InterfaceDecl> interfaces = new HashMap<>();
    private final Set<String> ambiguousInterfaces = new HashSet<>();
    /** Imported layouts are type-only metadata; their private fields remain inaccessible. */
    private final Set<Ast.ClassDecl> linkedClassLayouts =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> modules = new HashSet<>();
    private final Set<String> importedFncs = new HashSet<>();
    private final Map<String, Ast.FunctionDecl> linkedImportedFunctions = new HashMap<>();

    /**
     * A call of a function from another file while a loan is live. It is allowed only if
     * that function cannot wait, which its signature does not say. {@code violation} is
     * the error to report when the whole program does not prove it.
     */
    public record ImportedCallUnderLoan(String name, int arity, String violation) { }

    /** What one file leaves open until every file is checked. The caller of this checker must settle it. */
    public static final class CrossFileLoans {
        private final List<ImportedCallUnderLoan> calls = new ArrayList<>();
        private RuntimeParkingLoanGraph parking;

        /** Calls that need a proof that their function cannot wait. */
        public List<ImportedCallUnderLoan> calls() { return List.copyOf(calls); }
        /** The calls that can wait, as far as this file shows; null before it is checked. */
        public RuntimeParkingLoanGraph parking() { return parking; }
    }

    /** Null when the caller cannot settle anything, so each such call is refused here. */
    private CrossFileLoans crossFile;
    private final Set<String> ambiguousFunctions = new HashSet<>();
    private final Set<String> ambiguousClasses = new HashSet<>();
    /** Only bindings admitted as new short aliases by the type checker. */
    private final Map<Ast.BindingStmt, String> validatedShortAliases;
    /** Exact immutable Program identity checked by this ownership pass. */
    private final Ast.Program checkedProgram;
    /** Monotonic epoch published only if this whole ownership pass succeeds. */
    private final long taskCheckEpoch;
    // Only the compiler's actual instance-method frame may bind implicit self.
    private Ast.ClassDecl currentInstanceMethodOwner;
    private final List<String> copyWarnings = new ArrayList<>();
    /** Opt-in in-pass trace; never permits guest code emission. */
    private BorrowMirAuditV1.Collector borrowMirAudit;
    // Opt-in BorrowReportV1 lane: names of functions in checking order (null otherwise).
    private List<String> borrowReportOrder;
    private Map<String, BorrowReportV1.CheckedMethod> borrowReportMethods;
    private IdentityHashMap<Ast.BindingStmt, BorrowReportV1.ResultLoan> borrowReportResultLoans;
    private IdentityHashMap<Ast.BindingStmt, Ast.Stmt> borrowReportLoanExpiries;
    private BorrowMirLoanReplayV3.Collector loanV3;
    private final RuntimeParkingLoanGraph runtimeParking = new RuntimeParkingLoanGraph();
    private Object currentParkingCallable;
    /** Array whose own map/filter/reduce callback is being checked. */
    private VarState callbackReadSource;
    /** Only this exact expression may discard a freshly staged response receipt. */
    private Ast.Expr discardedExpression;
    private int lambdaBodyDepth;
    /** In the body of a suspending lambda or a task: a wait there is not a wait of the callable around it. */
    private boolean waitsElsewhere;
    // Conservative stand-in only for unproved call targets in the staged typed lane.
    private final Object unresolvedParkingTarget = new Object();
    /**
     * Stands for every plain function value of the program: a closure, or a named
     * function used as a value. Its body may wait without saying so in its type,
     * so a call through a {@code Fnc} type may reach any of them.
     */
    private final Object functionValueParkingTarget = new Object();
    /**
     * Stands for every {@code susp} closure. Its type says that a call waits, so
     * only a call of a value of unknown type may reach one unseen.
     */
    private final Object suspendingValueParkingTarget = new Object();
    /** True in the body of a plain lambda, unless a task inside it is being checked. */
    private boolean insideFunctionValue;
    // Check-only provenance from the exact expanded/type-checked AST; null for legacy passes.
    private Set<Ast.CallExpr> typedParkingSites;
    private final Set<Ast.CallExpr> visitedTypedParkingSites = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private int mutexCriticalSectionDepth;
    /** Above zero inside a {@code handle_state} body: its loops keep the turn, so a loan may live across a round. */
    private int stateGuardDepth;
    private int loopDepth;
    private boolean currentAsyncGenerator;
    /** Every active try records outer roots transferred anywhere inside its body. */
    private final List<Map<VarState, Set<String>>> tryMoveObservers = new ArrayList<>();
    private final List<Set<VarState>> tryTaskResultObservers = new ArrayList<>();
    /**
     * Exact Task capture admissions are staged during checking and published
     * only after the complete ownership pass succeeds. This prevents a Task
     * from retaining executable authority when a later statement/declaration
     * makes the enclosing program invalid.
     */
    private final IdentityHashMap<
            Ast.TaskExpr, Map<String, Ast.TaskCaptureTransfer>> pendingTaskCaptures =
            new IdentityHashMap<>();

    private OwnershipChecker(Ast.Program program) {
        this(program, Map.of());
    }

    private OwnershipChecker(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        // Preserve AST declaration identity: equality-based maps can merge
        // separate bindings with identical syntax in different scopes.
        this.checkedProgram =
                java.util.Objects.requireNonNull(program, "ownership program");
        this.taskCheckEpoch = Ast.CheckedTaskCaptures.newCheckEpoch();
        // Rechecking an existing immutable Program immediately invalidates
        // older executable Task proofs. A failed check must fail closed.
        Ast.CheckedTaskCaptures.beginCheck(checkedProgram, taskCheckEpoch);
        this.validatedShortAliases = new IdentityHashMap<>(validatedShortAliases);
        nominalEnums = NominalEnumRegistry.forProgram(program);
        index(program);
    }

    /** Copy-policy warnings are compile-time diagnostics, never runtime effects. */
    public record OwnershipCheckResult(Ast.Program program, List<String> warnings) {
        public OwnershipCheckResult { warnings = List.copyOf(warnings); }
    }

    public static OwnershipCheckResult checkWithDiagnostics(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.validate(program);
        checker.publishTaskAdmissions();
        return new OwnershipCheckResult(program, checker.copyWarnings);
    }

    public static Ast.Program check(Ast.Program program) {
        return check(program, Map.of());
    }

    /** Check-only lane: no Task capability admission is published. */
    static void checkCanonicalStdoutOnly(Ast.Program program, Map<Ast.BindingStmt, String> aliases,
                                        Set<Ast.CallExpr> typedSites) {
        checkCanonicalStdoutOnly(program, aliases, typedSites, false);
    }

    static void checkCanonicalStdoutOnly(Ast.Program program, Map<Ast.BindingStmt, String> aliases,
                                        Set<Ast.CallExpr> typedSites, boolean publishClosedProfile) {
        OwnershipChecker checker = new OwnershipChecker(program, aliases);
        checker.typedParkingSites = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        checker.typedParkingSites.addAll(java.util.Objects.requireNonNull(typedSites));
        checker.validate(program);
        if (checker.visitedTypedParkingSites.size() != checker.typedParkingSites.size()) {
            throw error(E_LOAN_SUSPEND, "unvisited typed stdout runtime-parking site; ownership proof incomplete");
        }
        if (publishClosedProfile) checker.publishTaskAdmissions();
    }

    /**
     * Check-only lane for {@link BorrowReportV1}: runs the unchanged production
     * checks (no Task capability admission is published) and returns the
     * checker's Copy classifier and effective formal classifier, the function
     * checking order and the first ownership error. The report can attribute
     * the verdict and ownership contract to the same callable.
     */
    static BorrowReportV1.Checked checkForBorrowReportV1(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.borrowReportOrder = new ArrayList<>();
        checker.borrowReportMethods = new LinkedHashMap<>();
        checker.borrowReportLoanExpiries = new IdentityHashMap<>();
        checker.borrowReportResultLoans = new IdentityHashMap<>();
        String failure = null;
        try {
            checker.validate(program);
        } catch (IllegalArgumentException e) {
            failure = String.valueOf(e.getMessage());
        }
        return new BorrowReportV1.Checked(
                List.copyOf(checker.borrowReportOrder), failure, checker::isCopyType, checker::effectiveParam,
                checker::writesReceiver,
                (loan, statement) -> checker.borrowReportLoanExpiries.get(loan) == statement,
                checker.borrowReportResultLoans::get, Map.copyOf(checker.borrowReportMethods),
                dev.oreslang.ast.CheckedDispatchPlansV1.forProgram(program),
                task -> checker.pendingTaskCaptures.containsKey(task)
                        && checker.pendingTaskCaptures.get(task).isEmpty());
    }

    /** What the linked compiler checked on this thread. */
    static final class LinkedReport {
        /** The callables of each file in checking order. */
        final Map<Ast.Program, List<String>> order = new IdentityHashMap<>();
        /** Those of the last file. If its check did not finish, the last one owns the error. */
        List<String> last = List.of();
        boolean finished = true;
    }

    /** Set only while {@link BorrowReportV1#reportLinked} runs the linked compiler. */
    static final ThreadLocal<LinkedReport> LINKED_REPORT = new ThreadLocal<>();

    /** Called only after TypeChecker has proved which short forms create aliases. */
    public static Ast.Program check(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.validate(program);
        checker.publishTaskAdmissions();
        return program;
    }

    /**
     * Opt-in, compiler-originated straight-line shadow ownership trace.
     * The ordinary OwnershipChecker still validates the complete program.
     * Unsupported constructs yield NOT_PROVEN; never treat this output
     * as Rust equivalence, compiled AttoLang guest, or emitted-code proof.
     */
    public static BorrowMirAuditV1.Report checkWithBorrowMirAuditV1(Ast.Program program) {
        return checkWithBorrowMirAuditV1(program, Map.of());
    }

    /** Must use TypeChecker-validated short aliases when invoked by OresCompiler. */
    public static BorrowMirAuditV1.Report checkWithBorrowMirAuditV1(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.borrowMirAudit = new BorrowMirAuditV1.Collector();
        checker.validate(program);
        checker.publishTaskAdmissions();
        return checker.borrowMirAudit.finishReport();
    }

    /** Opt-in direct affine parameter return observer; V1 stays Copy-only. */
    public static BorrowMirAuditV1.Report checkWithAffineReturnAuditV2(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.borrowMirAudit = new BorrowMirAuditV1.Collector(true);
        checker.validate(program);
        checker.publishTaskAdmissions();
        return checker.borrowMirAudit.finishReport();
    }

    /** Opt-in lexical parameter-loan observation, never a canonical proof. */
    public static BorrowMirLoanReplayV3.Report checkWithParameterLoanAuditV3(
            Ast.Program program, Map<Ast.BindingStmt, String> validatedShortAliases) {
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.loanV3 = new BorrowMirLoanReplayV3.Collector();
        checker.validate(program);
        checker.publishTaskAdmissions();
        return checker.loanV3.report();
    }

    /** Reuse only public, explicitly linked class layouts for cross-file loans. */
    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses) {
        return checkWithImportedClasses(program, linkedClasses, Map.of());
    }

    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases) {
        return checkWithImportedClasses(program, linkedClasses, validatedShortAliases, Map.of());
    }

    /**
     * As above, plus the qualified signatures of imported modules (keyed by
     * local alias), so a value returned by {@code alias.f()} carries its
     * nominal type into receiver-mutability and move checks. Foreign bodies
     * are never re-checked here.
     */
    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases,
            Map<String, Ast.ModuleDecl> linkedModules) {
        return checkWithImportedClasses(
                program, linkedClasses, validatedShortAliases, linkedModules, Map.of());
    }

    /** As above, plus the declarations behind named {@code import fnc} bindings. */
    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedFunctions) {
        return checkWithImportedClasses(program, linkedClasses, validatedShortAliases, linkedModules,
                linkedFunctions, Map.of(), Set.of(), Set.of(), Set.of(), null);
    }

    /** The importer must use the same readonly slots and writing methods that the defining unit checks. */
    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedFunctions, Map<String, Ast.InterfaceDecl> linkedInterfaces,
            Set<Ast.Param> linkedReads, Set<Ast.MethodDecl> linkedWriters, Set<String> ownWriters,
            List<Boolean> exportedModes) {
        return checkWithImportedClasses(program, linkedClasses, validatedShortAliases, linkedModules,
                linkedFunctions, linkedInterfaces, linkedReads, linkedWriters, ownWriters, exportedModes, null);
    }

    /** As above. The caller must settle what this leaves open in {@code crossFile}, or refuse the program. */
    public static Ast.Program checkWithImportedClasses(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedFunctions, Map<String, Ast.InterfaceDecl> linkedInterfaces,
            Set<Ast.Param> linkedReads, Set<Ast.MethodDecl> linkedWriters, Set<String> ownWriters,
            List<Boolean> exportedModes, CrossFileLoans crossFile) {
        checkLinkedOwnership(program, linkedClasses, validatedShortAliases, linkedModules,
                linkedFunctions, linkedInterfaces,
                linkedReads, linkedWriters, ownWriters, exportedModes, null, crossFile);
        return program;
    }

    public static TypeChecker.BufferedStdioParkingProof checkLinkedBufferedStdio(
            TypeChecker.TypeCheckResult analysis, Map<String, Ast.ClassDecl> linkedClasses,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedFunctions, Map<String, Ast.InterfaceDecl> linkedInterfaces,
            Set<Ast.Param> linkedReads, Set<Ast.MethodDecl> linkedWriters, Set<String> ownWriters,
            List<Boolean> exportedModes) {
        var candidate = java.util.Objects.requireNonNull(analysis.typedStdioSites(), "typed parking sites");
        checkLinkedOwnership(analysis.program(), linkedClasses, analysis.shortInferredAliases(),
                linkedModules, linkedFunctions, linkedInterfaces,
                linkedReads, linkedWriters, ownWriters, exportedModes, candidate, null);
        return candidate.afterLinkedOwnershipCheck(analysis.program());
    }

    private static void checkLinkedOwnership(
            Ast.Program program, Map<String, Ast.ClassDecl> linkedClasses,
            Map<Ast.BindingStmt, String> validatedShortAliases,
            Map<String, Ast.ModuleDecl> linkedModules,
            Map<String, Ast.FunctionDecl> linkedFunctions, Map<String, Ast.InterfaceDecl> linkedInterfaces,
            Set<Ast.Param> linkedReads, Set<Ast.MethodDecl> linkedWriters, Set<String> ownWriters,
            List<Boolean> exportedModes,
            TypeChecker.BufferedStdioParkingProof candidate, CrossFileLoans crossFile) {
        if (linkedModules == null) {
            throw new IllegalArgumentException("linked modules cannot be null");
        }
        if (linkedClasses == null) {
            throw new IllegalArgumentException("linked public classes cannot be null");
        }
        OwnershipChecker checker = new OwnershipChecker(program, validatedShortAliases);
        checker.crossFile = crossFile;
        if (crossFile != null) crossFile.parking = checker.runtimeParking;
        if (candidate != null) {
            checker.typedParkingSites = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            checker.typedParkingSites.addAll(candidate.linkedOwnershipSites(program));
        }
        checker.importedInterfaces.putAll(linkedInterfaces);
        forEachMethod(program, (key, method) -> {
            if (ownWriters.contains(key)) checker.importedWriters.add(method);
        });
        for (Map.Entry<String, Ast.ClassDecl> entry : linkedClasses.entrySet()) {
            String name = entry.getKey();
            Ast.ClassDecl declaration = entry.getValue();
            if (name == null || declaration == null
                    || declaration.visibility() != Ast.Visibility.PUBLIC) {
                throw new IllegalArgumentException("invalid linked ownership class: " + name);
            }
            // A foreign nominal must not masquerade as a compiler-owned core
            // owner/loan identity, even behind a qualified namespace import.
            checker.rejectPreludeForgeNow(name, "linked class binding");
            checker.rejectPreludeForgeNow(declaration.name(), "linked class origin");
            // A checked actor signature is transport/protocol metadata, not
            // a transferable actor instance. Link it through an exact
            // actor selector or explicitly imported public module qualifier;
            // class and wildcard selectors do not confer actor spawn authority.
            Ast.ImportKind expectedKind = declaration.actorKind()
                    == Ast.ActorKind.NONE
                    ? Ast.ImportKind.CLASS
                    : Ast.ImportKind.ACTOR;
            boolean directlyNamed = name.equals(declaration.name());
            boolean imported = directlyNamed && program.imports().stream().anyMatch(use ->
                    (use.kind() == expectedKind || expectedKind.isClass() && use.kind().isClass()) && !use.wildcard()
                            && use.names().contains(name)
                            && (use.namespace() == null
                                    || use.namespace().equals(name)));
            if (!directlyNamed) {
                // An import of module M only authorizes the exact M.Class
                // name exposed by that import, not Class or another module's
                // identically named class. The linker validates source identity.
                imported = program.imports().stream().anyMatch(use ->
                        (use.kind() == Ast.ImportKind.MODULE && !use.wildcard()
                                && use.names().stream().anyMatch(moduleName ->
                                        name.equals(ImportRules.localName(use, moduleName)
                                                + "." + declaration.name())))
                                // import * as ns: file-root classes as ns.Class
                                || (declaration.actorKind() == Ast.ActorKind.NONE
                                        && use.wildcard() && use.namespace() != null
                                        && name.equals(use.namespace() + "." + declaration.name())));
            }
            if (!imported || checker.classes.containsKey(name)
                    || checker.ambiguousClasses.contains(name)) {
                throw new IllegalArgumentException(
                        "linked ownership class was not uniquely imported: " + name);
            }
            // Imported class layouts are ownership-bearing metadata. Reject
            // invalid nested loan slots before exposing the class to analysis.
            checker.rejectBorrowedFields(declaration);
            checker.classes.put(name, declaration);
            checker.linkedClassLayouts.add(declaration);
            for (Ast.MethodDecl method : declaration.methods()) {
                checker.runtimeParking.foreign(method,
                        new RuntimeParkingLoanGraph.Foreign(name, method.name(), method.arity()));
                if (linkedWriters.contains(method)) checker.importedWriters.add(method);
                for (Ast.Param param : method.parameters()) {
                    if (linkedReads.contains(param)) checker.importedReadLoans.add(param);
                }
            }
        }
        linkedFunctions.forEach((local, fn) -> {
            checker.runtimeParking.foreign(fn, new RuntimeParkingLoanGraph.Foreign(
                    dev.oreslang.parser.Parser.IMPORTS_NAMESPACE + "." + local, null, fn.parameters().size()));
            if (checker.hasLinkedOwnershipSignature(fn)) checker.linkedImportedFunctions.put(local, fn);
        });
        checker.linkModules(linkedModules);
        for (Ast.FunctionDecl fn : linkedFunctions(linkedModules, linkedFunctions)) {
            for (Ast.Param param : fn.parameters()) {
                if (linkedReads.contains(param)) {
                    checker.importedReadLoans.add(param);
                    checker.noteImportedCopies(fn, param);
                }
            }
        }
        LinkedReport report = LINKED_REPORT.get();
        if (report != null) {
            report.finished = false;
            checker.borrowReportOrder = new ArrayList<>();
            report.order.put(program, checker.borrowReportOrder);
            report.last = checker.borrowReportOrder;
            checker.borrowReportMethods = new LinkedHashMap<>();
        }
        checker.validate(program);
        if (report != null) report.finished = true;
        if (candidate != null && checker.visitedTypedParkingSites.size() != checker.typedParkingSites.size()) {
            throw error(E_LOAN_SUSPEND, "unvisited typed stdout runtime-parking site; linked ownership proof incomplete");
        }
        if (exportedModes != null && !exportedModes.equals(
                exportedMethodModes(program, checker.exportedMethodReads()))) {
            throw error(E_BORROW, "exported method ownership changed during linking");
        }
        checker.publishTaskAdmissions();
    }

    private static List<Ast.FunctionDecl> linkedFunctions(
            Map<String, Ast.ModuleDecl> modules, Map<String, Ast.FunctionDecl> named) {
        List<Ast.FunctionDecl> found = new ArrayList<>(named.values());
        for (Ast.ModuleDecl module : modules.values()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) found.add(fn);
            }
        }
        return found;
    }

    private static void forEachMethod(
            Ast.Program program, java.util.function.BiConsumer<String, Ast.MethodDecl> action) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.ClassDecl klass)) continue;
                for (Ast.MethodDecl method : klass.methods()) {
                    action.accept(module.name() + "/" + klass.name() + "." + method.name() + "#" + method.arity()
                            + (method.isStatic() ? " static" : ""), method);
                }
            }
        }
    }

    /** Names the methods of {@code program} in {@code writers}: type checking copies the declarations. */
    public static Set<String> writerKeys(Ast.Program program, Set<Ast.MethodDecl> writers) {
        Set<String> keys = new HashSet<>();
        forEachMethod(program, (key, method) -> {
            if (writers.contains(method)) keys.add(key);
        });
        return keys;
    }

    /** Public signatures of imported modules, by local alias. Their bodies are not checked here. */
    private void linkModules(Map<String, Ast.ModuleDecl> linkedModules) {
        for (Map.Entry<String, Ast.ModuleDecl> entry : linkedModules.entrySet()) {
            String alias = entry.getKey();
            if (modules.contains(alias)) continue; // a local module wins
            modules.add(alias);
            for (Ast.Decl declaration : entry.getValue().declarations()) {
                // With explicit type arguments, or if they follow from arguments
                // whose types are known here, the signature is known, so its borrow
                // parameters are honoured. Any other generic call keeps the opaque path.
                if (declaration instanceof Ast.FunctionDecl fn
                        && fn.visibility() == Ast.Visibility.PUBLIC) {
                    runtimeParking.foreign(fn, new RuntimeParkingLoanGraph.Foreign(
                            alias + "." + fn.name(), null, fn.parameters().size()));
                    if (fn.genericParameters().isEmpty()) {
                        putFunctionSlot(alias + "." + fn.name(), fn);
                    } else {
                        linkedGenericFunctions
                                .computeIfAbsent(alias + "." + fn.name(), ignored -> new ArrayList<>())
                                .add(fn);
                    }
                } else if (declaration instanceof Ast.InterfaceDecl iface
                        && iface.visibility() == Ast.Visibility.PUBLIC && !iface.moduleContract()
                        && iface.declarationKind() != Ast.InterfaceKind.ACTOR_CONTRACT) {
                    String qualified = alias + "." + iface.name();
                    interfaces.put(qualified, iface);
                }
            }
        }
    }

    /** Public generic functions of imported modules, keyed by {@code alias.name}. */
    private final Map<String, List<Ast.FunctionDecl>> linkedGenericFunctions = new HashMap<>();

    /**
     * The signature describes how this function uses its arguments, and its
     * result cannot carry a loan back to the caller. Parking is not described.
     */
    private boolean hasLinkedOwnershipSignature(Ast.FunctionDecl fn) {
        return !fn.suspends() && fn.genericParameters().isEmpty() && describesReads(fn);
    }

    /** The same for a function that may wait or be generic: an importer learns which arguments it only reads. */
    private boolean describesReads(Ast.FunctionDecl fn) {
        return fn.kind() == Ast.CallableKind.FNC && fn.actorKind() == Ast.ActorKind.NONE
                && !fn.async() && !fn.generator() && !fn.structural() && !fn.nonLexical()
                && fn.returnType() != null && !fn.returnType().inferArguments()
                && !containsBorrowType(fn.returnType()) && !containsMutexGuardType(fn.returnType())
                && fn.parameters().stream().allMatch(param -> param.type() != null
                        && !param.structural() && !param.type().inferArguments()
                        && !containsMutexGuardType(param.type()));
    }

    /** The imported generic function that a call selects, if all of its type arguments are known, or null. */
    private Ast.FunctionDecl linkedGenericFunction(String name, Ast.CallExpr call, Scope scope) {
        List<Ast.FunctionDecl> candidates = linkedGenericFunctions.get(name);
        boolean infers = !call.typeArgumentsPresent();
        // `f::compose g` is such a call too, and always moves its functions. Nobody can write a take! there.
        if (name.startsWith("$")) return null;
        if (candidates == null || !infers && call.typeArguments().isEmpty()
                || call.typeArguments().stream().anyMatch(ref -> ref.name().equals("$infer$"))) return null;
        int arity = syntacticCallArgumentTypes(call.arguments(), scope).size();
        Ast.FunctionDecl selected = null;
        for (Ast.FunctionDecl fn : candidates) {
            if (fn.parameters().size() != arity
                    || !infers && fn.genericParameters().size() != call.typeArguments().size()) continue;
            if (selected != null) return null; // ambiguous: keep the opaque path
            selected = fn;
        }
        if (selected == null || !infers) return selected;
        try {
            specializeCall(selected.genericParameters(), selected.genericParameters(), selected.parameters(),
                    selected.returnType(), call, scope, Map.of(), selected.genericSpecs());
            return selected;
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    private void publishTaskAdmissions() {
        Ast.CheckedTaskCaptures.publish(
                checkedProgram,
                taskCheckEpoch,
                pendingTaskCaptures);
    }

    private void index(Ast.Program program) {
        for (Ast.ImportDecl imported : program.imports()) {
            if (imported.wildcard()) continue;
            for (String source : imported.names()) {
                String local = dev.oreslang.imports.ImportRules.localName(imported, source);
                boolean moduleBesideScalar = imported.kind() == Ast.ImportKind.MODULE
                        && CoreTypeRegistry.scalarType(local);
                if (AutomaticPrelude.protectedIdentity(local) && !moduleBesideScalar) {
                    deferPreludeSpoof(error(E_PRELUDE_SPOOF, "imported "
                            + imported.kind().name().toLowerCase(java.util.Locale.ROOT)
                            + " cannot replace core identity " + local));
                }
                if (imported.kind() == Ast.ImportKind.FUNCTION) importedFncs.add(local);
            }
        }
        for (Ast.ModuleDecl module : program.modules()) {
            modules.add(module.name());
            for (Ast.Decl decl : module.declarations()) {
                if (decl instanceof Ast.FunctionDecl fn) {
                    rejectPreludeForge(fn.name(), "function");
                    indexFunction(module.name(), fn);
                } else if (decl instanceof Ast.ClassDecl klass) {
                    rejectPreludeForge(klass.name(), "class");
                    index(classes, ambiguousClasses, module.name(), klass.name(), klass);
                } else if (decl instanceof Ast.InterfaceDecl iface) {
                    rejectPreludeForge(iface.name(), "interface");
                    index(interfaces, ambiguousInterfaces, module.name(), iface.name(), iface);
                } else if (decl instanceof Ast.TypeAliasDecl alias) {
                    rejectPreludeForge(alias.name(), "type alias");
                }
            }
        }
    }

    private void rejectPreludeForge(String name, String declarationKind) {
        if (AutomaticPrelude.protectedIdentity(name)) {
            deferPreludeSpoof(error(E_PRELUDE_SPOOF, "cannot forge compiler-owned core identity "
                    + name + " with " + declarationKind));
        }
    }

    private void rejectPreludeForgeNow(String name, String declarationKind) {
        if (AutomaticPrelude.protectedIdentity(name)) {
            throw error(E_PRELUDE_SPOOF, "cannot forge compiler-owned core identity "
                    + name + " with " + declarationKind);
        }
    }

    // Indexing never throws so metadata probes can inspect forged programs;
    // every analysis entry point reports the first spoof before validating.
    private IllegalArgumentException preludeSpoof;

    private void deferPreludeSpoof(IllegalArgumentException spoof) {
        if (preludeSpoof == null) preludeSpoof = spoof;
    }

    private void indexFunction(String module, Ast.FunctionDecl fn) {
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
        Ast.FunctionDecl previous = functions
                .computeIfAbsent(key, ignored -> new HashMap<>())
                .putIfAbsent(fn.parameters().size(), fn);
        if (previous != null && previous != fn) {
            throw error(E_DUPLICATE, "duplicate function/routine overload " + key
                    + " with arity " + fn.parameters().size());
        }
    }

    private static <T> void index(Map<String,T> map, Set<String> ambiguous, String module, String name, T value) {
        map.put(module + "." + name, value);
        T previous = map.putIfAbsent(name, value);
        if (previous != null && previous != value) {
            map.remove(name);
            ambiguous.add(name);
        }
    }

    private void validate(Ast.Program program) {
        NamedLifetimeSelectorProfile.check(program);
        if (preludeSpoof != null) throw preludeSpoof;
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl decl : module.declarations()) {
                if (decl instanceof Ast.SingletonDecl) {
                    throw error(E_UNSUPPORTED, "ORES-SINGLETON-UNSUPPORTED: singleton check-only AST "
                            + "cannot acquire ownership or executable Task admission");
                }
                if (decl instanceof Ast.FunctionDecl fn) checkFunction(fn);
                else if (decl instanceof Ast.ClassDecl klass) {
                    checkedClass = klass;
                    try { checkClass(klass); } finally { checkedClass = null; }
                }
            }
        }
        requireCopiedArguments();
        String violation = runtimeParking.firstViolation();
        if (violation != null) throw error(E_LOAN_SUSPEND, violation);
    }

    private static Ast.NameExpr directLoanOperandV3(Ast.BindingStmt binding) {
        Ast.Expr operand = null;
        if (binding.initializer() instanceof Ast.RuntimeCallExpr rt
                && rt.operation().equals("borrow") && rt.arguments().size() == 1) {
            operand = rt.arguments().getFirst();
        } else if (binding.initializer() instanceof Ast.UnaryExpr unary
                && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
            operand = unary.operand();
        }
        return operand instanceof Ast.NameExpr name ? name : null;
    }

    private static boolean parameterLoanShapeV3(Ast.FunctionDecl fn) {
        if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                || fn.nonLexical() || fn.trapped() || !fn.effects().isEmpty()
                || fn.body().size() < 2 || fn.body().size() > 480) return false;
        boolean writing = false;
        for (int i = 0; i < fn.body().size() - 1; i++) {
            Ast.Stmt stmt = fn.body().get(i);
            if (stmt instanceof Ast.BindingStmt binding && directLoanOperandV3(binding) != null && !writing) continue;
            if (stmt instanceof Ast.ExprStmt expression && expression.expression() instanceof Ast.AssignExpr assignment
                    && assignment.target() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr
                    && assignment.value() instanceof Ast.LiteralExpr) {
                writing = true;
                continue;
            }
            return false;
        }
        if (!(fn.body().getFirst() instanceof Ast.BindingStmt)) return false;
        return fn.body().getLast() instanceof Ast.ReturnStmt ret
                && (ret.value() instanceof Ast.NameExpr
                    || ret.value() instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr);
    }

    private void checkFunction(Ast.FunctionDecl fn) {
        Scope scope = new Scope(null, fn.nonLexical());
        if (borrowReportOrder != null) borrowReportOrder.add(fn.name());
        if (loanV3 != null) loanV3.begin(fn.name(), parameterLoanShapeV3(fn));
        if (borrowMirAudit != null) {
            borrowMirAudit.beginFunction(fn.name(),
                    fn.kind() == Ast.CallableKind.FNC
                    && fn.actorKind() == Ast.ActorKind.NONE
                    && !fn.async() && !fn.suspends() && !fn.generator()
                    && !fn.structural() && !fn.nonLexical()
                    && !fn.trapped() && fn.effects().isEmpty());
        }
        for (Ast.Param param : fn.parameters()) {
            VarState value = stateForParam(effectiveParam(param));
            scope.define(param.name(), value);
            if (loanV3 != null && loanV3.active()) {
                if (value.type.isBorrow() || value.kind != ValueKind.COPY && value.kind != ValueKind.MOVE_ONLY
                        || value.aliasSource != null || !value.aggregateSources.isEmpty()) loanV3.unsupported();
                else loanV3.parameter(value, value.kind == ValueKind.COPY);
            }
            if (borrowMirAudit != null) {
                borrowMirAudit.parameter(value, value.kind == ValueKind.COPY);
                if (borrowMirAudit.affineReturns()
                        && (value.kind != ValueKind.COPY && value.kind != ValueKind.MOVE_ONLY
                            || value.type.isBorrow())) {
                    borrowMirAudit.unsupported("borrowed or unsupported parameter kind");
                }
            }
        }
        defineImplicitArguments(scope, fn.parameters());
        boolean previousAsyncGenerator = currentAsyncGenerator;
        currentAsyncGenerator = fn.generator() && (fn.async() || fn.suspends());
        Object previousParkingCallable = currentParkingCallable;
        currentParkingCallable = fn;
        sendableGenerics = Ast.GenericParameter.sendableNames(fn.genericSpecs());
        try {
            checkBlock(fn.body(), scope, fn.returnType());
        } finally {
            sendableGenerics = Set.of();
            currentAsyncGenerator = previousAsyncGenerator;
            currentParkingCallable = previousParkingCallable;
            scope.close();
            if (loanV3 != null) loanV3.finish();
            if (borrowMirAudit != null) {
                borrowMirAudit.finishFunction();
            }
        }
    }

    private Ast.ClassDecl initializingClass;
    // Possible writes to initially absent fixed slots. Mutually exclusive if
    // arms join by union; all other flow remains conservative.
    private Set<String> constructorFixedFieldWrites;
    private int repeatedConstructorExpressionDepth;

    private boolean sqliteConnection(Ast.TypeRef type) {
        if (type == null || type.isBorrow() || type.inferArguments() || !type.arguments().isEmpty()) return false;
        Ast.ClassDecl declaration = findClass(type.name());
        if (declaration == null || !linkedClassLayouts.contains(declaration)
                || !declaration.name().equals("Connection") || declaration.fields().size() != 1
                || !declaration.fields().getFirst().type().name().equals("SqliteNativeHandle")) return false;
        return checkedProgram.imports().stream().anyMatch(use -> use.kind() == Ast.ImportKind.MODULE
                && "atto.std/db/sqlite".equals(use.path()) && use.names().equals(List.of("sqlite"))
                && type.name().equals(ImportRules.localName(use, "sqlite") + ".Connection"));
    }

    private boolean sqliteSlot(Ast.ProtectedStateField field) {
        var type = field.type();
        return type.name().equals("Option") && type.arguments().size() == 1
                && !hasLocalTypeAliasNamed("Option") && findClass("Option") == null
                && dev.oreslang.runtime.SealedOwnedState.noneInitializer(type, field.initializer())
                && sqliteConnection(type.arguments().getFirst());
    }

    private boolean safeSealedOwner(Ast.TypeRef type, Set<String> visiting) {
        if (type == null || type.isBorrow() || type.inferArguments() || containsBorrowType(type)
                || containsMutexGuardType(type)) return false;
        if (dev.oreslang.runtime.SealedOwnedState.scalar(type)) return isCopyType(type);
        if (isVerifiedActorReference(type)) return true;
        if (hasLocalTypeAliasNamed(type.name())) return false;
        Ast.ClassDecl klass = findClass(type.name());
        if (klass == null && type.arguments().size() == 1 && List.of("Option", "Array").contains(type.name()))
            return safeSealedOwner(type.arguments().getFirst(), visiting);
        if (klass == null && type.name().equals("Result") && type.arguments().size() == 2)
            return type.arguments().stream().allMatch(part -> safeSealedOwner(part, visiting));
        if (klass == null || !type.arguments().isEmpty() || klass.actorKind() != Ast.ActorKind.NONE
                || !klass.parents().isEmpty() || !klass.genericParameters().isEmpty()
                || !visiting.add(type.name())) return false;
        try {
            return klass.fields().stream().allMatch(field -> safeSealedOwner(field.type(), visiting));
        } finally {
            visiting.remove(type.name());
        }
    }

    private void checkClass(Ast.ClassDecl klass) {
        for (Ast.TypeRef contract : klass.interfaces()) requireLoansKept(klass, contract, new HashSet<>());
        validateCopyPolicyAnnotations(klass.annotations(), "class " + klass.name());
        if (hasCopyPolicy(klass.annotations(), "Copyable")) {
            throw error(E_COPY_UNPROVEN, "@" + "Copyable on class '" + klass.name()
                    + "' requires compiler-verified duplication lowering; no class copy contract is enabled");
        }
        for (Ast.FieldDecl field : klass.fields()) {
            validateCopyPolicyAnnotations(field.annotations(), "field " + klass.name() + "." + field.name());
        }
        rejectBorrowedFields(klass);
        var init = dev.oreslang.runtime.ActorStartupProfile.init(klass, this::isCopyEnum);
        if (init != null) {
            for (var parameter : init.parameters()) {
                if (!isCopyType(parameter.type()))
                    throw error(E_UNSUPPORTED, "actor init parameter lacks verified Copy authority: " + parameter.name());
            }
        }
        if (dev.oreslang.runtime.SealedOwnedState.selected(klass)) {
            for (var field : klass.sealedStateFields()) {
                if (!sqliteSlot(field) && !safeSealedOwner(field.type(), new HashSet<>()))
                    throw error(E_UNSUPPORTED, "owned sealed state requires a verified plain owned graph or ActorRef: " + field.name());
            }
        }

        // An initializer is executable code, not merely a type expression.
        // Historically the checker visited constructors/methods but skipped
        // class field initializer expressions entirely. Check each initializer
        // before constructor execution so rt take, borrow and storage transfer
        // rules cannot be bypassed by moving an operation into a field.
        //
        // Actor state uses a distinct initialization/capability protocol and
        // is not included in this ordinary-class migration.
        if (klass.actorKind() == Ast.ActorKind.NONE) {
            Scope initializerScope = new Scope(null);
            Ast.ConstructorDecl declaringConstructor = klass.constructor();
            if (declaringConstructor != null) {
                for (Ast.Param param : declaringConstructor.parameters()) {
                    Ast.TypeRef type = param.type();
                    String name = type.name();
                    if (!type.isBorrow() && type.arguments().isEmpty()
                            && !param.structural()
                            && (name.equals("int") || name.equals("bool")
                                    || name.equals("float") || name.equals("string"))) {
                        initializerScope.define(param.name(), stateForParam(param));
                    }
                }
            }
            try {
                for (Ast.FieldDecl field : klass.fields()) {
                    if (field.initializer() == null) continue;
                    ValueInfo value = checkExpr(field.initializer(), initializerScope, true);
                    if (isBorrowValue(value) || containsBorrowType(value.type)) {
                        throw error(E_LIFETIME, "class field '" + klass.name() + "." + field.name()
                                + "' cannot store a borrowed initializer result (including nested borrows)");
                    }
                    if (containsMutexGuardType(value.type)) {
                        throw error(E_LIFETIME, "class field '" + klass.name() + "." + field.name()
                                + "' cannot store a MutexGuard");
                    }
                }
            } finally {
                initializerScope.close();
            }
        }

        checkInterfaceReceivers(klass);

        if (klass.constructor() != null) {
            Ast.ConstructorDecl constructor = klass.constructor();
            Scope scope = new Scope(null);
            scope.define("self", new VarState(
                    Ast.TypeRef.borrowed(Ast.TypeRef.simple(klass.name()), true),
                    false,
                    ValueKind.MUT_BORROW,
                    Origin.PARAM));
            for (Ast.Param param : constructor.parameters()) {
                scope.define(param.name(), stateForParam(param.receives() == null ? param : effectiveParam(param)));
            }
            defineImplicitArguments(scope, constructor.parameters());
            Ast.ClassDecl previousInitializingClass = initializingClass;
            Set<String> previousFixedWrites = constructorFixedFieldWrites;
            initializingClass = klass;
            constructorFixedFieldWrites = new HashSet<>();
            try {
                checkBlock(constructor.body(), scope, Ast.TypeRef.simple("void"));
                ConstructorValInitialization.check(klass);
            } finally {
                initializingClass = previousInitializingClass;
                constructorFixedFieldWrites = previousFixedWrites;
            }
            scope.close();
        }

        for (Ast.MethodDecl method : klass.methods()) {
            if (declaresWritableReceiver(method) || writesReceiver(method)) {
                Ast.ClassDecl base = readonlySlotOwner(klass, method);
                if (base != null) {
                    throw error(E_MUTABILITY, "method '" + klass.name() + "." + method.name()
                            + "' writes its object, but it overrides '" + base.name() + "." + method.name()
                            + "', which is declared read-only with (self)");
                }
            }
            Scope scope = new Scope(null);
            if (!method.isStatic()) {
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    scope.define("self", new VarState(
                            Ast.TypeRef.borrowed(Ast.TypeRef.simple(klass.name()), true),
                            false,
                            ValueKind.MUT_BORROW,
                            Origin.PARAM));
                } else {
                    Ast.TypeRef explicitReceiver = method.explicitReceiverType();
                    if (explicitReceiver != null && explicitReceiver.isBorrow()) {
                        Ast.TypeRef target = explicitReceiver.borrowedTarget();
                        if (target.name().equals("self")) {
                            target = Ast.TypeRef.simple(klass.name());
                        }
                        ValueKind receiverKind = explicitReceiver.mutableBorrow()
                                ? ValueKind.MUT_BORROW
                                : ValueKind.IMM_BORROW;
                        scope.define(
                                "self",
                                new VarState(
                                        Ast.TypeRef.borrowed(
                                                target,
                                                explicitReceiver.mutableBorrow()),
                                        false,
                                        receiverKind,
                                        Origin.PARAM));
                    } else {
                        // The receiver's mutability is inferred from the method
                        // body (implicit-argument-borrow-v1): a method that
                        // writes its object holds an exclusive self loan.
                        ValueKind receiverKind = AnnotationExpander.isGeneratedFromJsonSetter(method)
                                        || (explicitReceiver == null
                                                && writesReceiver(method))
                                ? ValueKind.MUT_BORROW
                                : ValueKind.IMM_BORROW;
                        scope.define(
                                "self",
                                new VarState(
                                        Ast.TypeRef.simple(klass.name()),
                                        false,
                                        receiverKind,
                                        Origin.PARAM));
                    }
                }
            }
            if (borrowReportOrder != null && !TypeChecker.isPreludeClass(klass)) {
                String key = klass.name() + "." + method.name();
                borrowReportOrder.add(key);
                VarState receiver = scope.lookup("self");
                borrowReportMethods.put(key, new BorrowReportV1.CheckedMethod(
                        klass, method, receiver != null && receiver.kind == ValueKind.MUT_BORROW));
            }
            for (Ast.Param param : method.parameters()) scope.define(param.name(), stateForParam(effectiveParam(param)));
            defineImplicitArguments(scope, method.parameters());
            Ast.ClassDecl previousInstanceOwner = currentInstanceMethodOwner;
            currentInstanceMethodOwner = method.isStatic() ? null : klass;
            Object previousParkingCallable = currentParkingCallable;
            currentParkingCallable = method;
            Ast.ClassDecl previousInitializingClass = initializingClass;
            Set<String> previousFixedWrites = constructorFixedFieldWrites;
            try {
                boolean actorInit = ConstructorValInitialization.checksActorInit(klass, method);
                if (actorInit) {
                    initializingClass = klass;
                    constructorFixedFieldWrites = new HashSet<>();
                }
                List<Ast.Stmt> body = receivedObject(klass, method, scope);
                checkBlock(body, scope, method.returnType());
                if (actorInit) ConstructorValInitialization.checkActorInit(klass, body);
            } finally {
                initializingClass = previousInitializingClass;
                constructorFixedFieldWrites = previousFixedWrites;
                currentInstanceMethodOwner = previousInstanceOwner;
                currentParkingCallable = previousParkingCallable;
                scope.close();
            }
        }
    }

    /**
     * The body of {@code method}. If it is a receive whose message holds an object, or
     * that takes its message, then the message is a local of its own in it.
     */
    private List<Ast.Stmt> receivedObject(Ast.ClassDecl klass, Ast.MethodDecl method, Scope scope) {
        if (klass.actorKind() == Ast.ActorKind.NONE || method.isStatic() || !method.name().equals("receive")
                || method.parameters().size() != 1 || klass.actorMessageContract().emits() != null) return method.body();
        String mail = method.parameters().getFirst().name();
        VarState envelope = scope.lookup(mail);
        if (!isBuiltinActorEnvelopeValue(envelope) || !envelope.type.name().equals("ActorMail")) return method.body();
        Ast.TypeRef payload = envelope.type.arguments().getFirst();
        if (kindOfType(payload) != ValueKind.MOVE_ONLY || isRequestPayload(payload)
                || !holdsClass(payload, 0) && !ReceivedMail.takes(method.body(), mail)) return method.body();
        VarState owned = new VarState(payload, false, ValueKind.MOVE_ONLY, Origin.PARAM);
        owned.readOnlyParameter = true;
        scope.define(ReceivedMail.payloadOf(mail), owned);
        return ReceivedMail.asLocal(method.body(), mail, (before, after) -> {
            if (before instanceof Ast.CallExpr call && typedParkingSites != null && typedParkingSites.remove(call))
                typedParkingSites.add((Ast.CallExpr) after);
        });
    }

    private boolean holdsClass(Ast.TypeRef type, int depth) {
        if (type == null || depth > 64) return false;
        Ast.ClassDecl klass = findClass(type.name());
        if (klass != null) return klass.actorKind() == Ast.ActorKind.NONE;
        if (type.isClosedAggregateType())
            return type.aggregateMembers().values().stream().anyMatch(member -> holdsClass(member, depth + 1));
        return type.arguments().stream().anyMatch(argument -> holdsClass(argument, depth + 1));
    }

    static IllegalArgumentException unsupportedMailUse(String message) { return error(E_UNSUPPORTED, message); }

    /** No implicit lifetime parameters exist for class or actor storage. */
    private void rejectBorrowedFields(Ast.ClassDecl klass) {
        for (Ast.FieldDecl field : klass.fields()) {
            if (containsBorrowType(ownershipFieldType(field))) {
                throw error(E_LIFETIME, "field '" + klass.name() + "." + field.name()
                        + "' cannot store a borrowed reference (including a nested borrow); "
                        + "class/actor fields must own, copy, share, or proxy their state");
            }
        }
    }

    private void defineImplicitArguments(Scope scope, List<Ast.Param> parameters) {
        List<Ast.TypeRef> elementTypes = parameters.stream().map(Ast.Param::type).toList();
        Ast.TypeRef tupleType = Ast.TypeRef.tupleType(elementTypes);
        VarState arguments = new VarState(
                tupleType,
                false,
                false,
                kindOfType(tupleType),
                Origin.PARAM);

        ArrayList<VarState> sources = new ArrayList<>(parameters.size());
        for (Ast.Param parameter : parameters) {
            VarState source = scope.lookup(parameter.name());
            if (source == null) {
                throw new IllegalStateException(
                        "parameter '" + parameter.name() + "' is missing before arguments tuple binding");
            }
            sources.add(source);
        }
        arguments.aggregateSources = List.copyOf(sources);
        scope.define("arguments", arguments);
    }

    /**
     * A dispatcher may use a checked inferred read-only self or explicit read-only self.
     * Looking for direct writes is enough: computeReceiverWriters gives a dispatcher no
     * writable self, so its own check rejects the indirect ones.
     */
    static boolean readonlyDispatcherReceiver(Ast.MethodDecl method) {
        return !AnnotationExpander.isGeneratedFromJsonSetter(method)
                && !assignsSelfField(method.body());
    }

    /** True when any statement/expression in {@code node} assigns `self.<field>`. */
    public static boolean assignsSelfField(Object node) {
        if (node instanceof Ast.AssignExpr assign
                && assign.target() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr receiver
                && receiver.name().equals("self")) {
            return true;
        }
        if (node instanceof Ast.LambdaExpr) return false; // closures are checked on their own
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (assignsSelfField(item)) return true;
            return false;
        }
        if (node instanceof Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (assignsSelfField(component.getAccessor().invoke(record))) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true; // unknown shape: fail closed toward the stricter exclusive loan
                }
            }
        }
        return false;
    }

    private final Set<Ast.Param> importedReadLoans =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * What one unit's methods do with their object and arguments, for its importers.
     * Provisional: check the defining unit against it before publishing a build.
     */
    public static final class MethodExports {
        private final OwnershipChecker checker;
        /** Of this unit and of the classes it imports. */
        private final List<Ast.MethodDecl> methods = new ArrayList<>();
        private final List<Ast.Param> linkedParams = new ArrayList<>();
        private boolean readsKnown;

        public MethodExports(Ast.Program source, Map<String, Ast.ClassDecl> linkedClasses,
                             Map<String, Ast.ModuleDecl> linkedModules,
                             Map<String, Ast.InterfaceDecl> linkedInterfaces) {
            // Analysis must not invalidate checked Task admissions on a cached program.
            checker = new OwnershipChecker(new Ast.Program(
                    source.namespace(), source.imports(), source.modules(), source.exports()));
            checker.importedInterfaces.putAll(linkedInterfaces);
            linkedClasses.forEach(checker.classes::putIfAbsent);
            linkedClasses.values().forEach(klass -> methods.addAll(klass.methods()));
            // A method that forwards an array to an imported read-only formal reads it too.
            checker.linkModules(linkedModules);
            methods.forEach(method -> linkedParams.addAll(method.parameters()));
            forEachMethod(checker.checkedProgram, (key, method) -> methods.add(method));
            linkedFunctions(linkedModules, Map.of()).forEach(fn -> linkedParams.addAll(fn.parameters()));
        }

        /**
         * Adds to {@code writers} each method that this unit shows to write its object, given
         * those already there. An override here also makes its imported base method a writer,
         * so answers travel both ways along an import. Returns whether it added any. Repeat
         * over all units until none does.
         */
        public boolean addWriters(Set<Ast.MethodDecl> writers) {
            boolean news = checker.receiverWriters == null;
            for (Ast.MethodDecl method : methods) {
                if (writers.contains(method) && (checker.receiverWriters == null
                        || !checker.receiverWriters.contains(method))) news |= checker.importedWriters.add(method);
            }
            if (!news) return false;
            checker.computeReceiverWriters();
            boolean added = false;
            for (Ast.MethodDecl method : methods) {
                if (checker.receiverWriters.contains(method)) added |= writers.add(method);
            }
            return added;
        }

        /**
         * Adds to {@code reads} each public parameter of this unit that is only read, given
         * the imported ones already there. Returns whether it added any; repeat as for
         * addWriters. Call after that has settled: an argument that is written is not a read.
         */
        public boolean addReads(Set<Ast.Param> reads) {
            boolean news = !readsKnown;
            for (Ast.Param param : linkedParams) {
                if (reads.contains(param)) news |= checker.importedReadLoans.add(param);
            }
            if (!news) return false;
            readsKnown = true;
            checker.implicitBorrowParams = null;
            return reads.addAll(checker.exportedMethodReads());
        }
    }

    private Set<Ast.Param> exportedMethodReads() {
        Set<Ast.Param> reads = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (var module : checkedProgram.modules()) {
            for (var decl : module.declarations()) {
                if (decl instanceof Ast.FunctionDecl fn && fn.visibility() == Ast.Visibility.PUBLIC
                        && describesReads(fn)) {
                    if (implicitBorrowParams == null) computeImplicitBorrowParams();
                    for (var param : fn.parameters()) {
                        Ast.Param loan = implicitBorrowParams.get(param);
                        if (loan != null && !loan.type().mutableBorrow()) reads.add(param);
                    }
                }
                if (!(decl instanceof Ast.ClassDecl klass) || klass.visibility() != Ast.Visibility.PUBLIC
                        || klass.actorKind() != Ast.ActorKind.NONE) continue;
                for (var method : klass.methods()) {
                    if (method.visibility() != Ast.Visibility.PUBLIC || method.isAbstract()
                            || method.async() || !method.genericParameters().isEmpty()) continue;
                    for (var param : method.parameters()) {
                        if (implicitBorrowParams == null) computeImplicitBorrowParams();
                        Ast.Param loan = implicitBorrowParams.get(param);
                        if (loan != null && !loan.type().mutableBorrow()
                                && !implicitBorrowOwnedByOverride.contains(loan)) reads.add(param);
                    }
                }
            }
        }
        return java.util.Collections.unmodifiableSet(reads);
    }

    public static List<Boolean> exportedMethodModes(Ast.Program program, Set<Ast.Param> reads) {
        List<Boolean> modes = new ArrayList<>();
        for (var module : program.modules()) {
            for (var decl : module.declarations()) {
                if (decl instanceof Ast.FunctionDecl fn && fn.visibility() == Ast.Visibility.PUBLIC) {
                    for (var param : fn.parameters()) modes.add(reads.contains(param));
                }
                if (!(decl instanceof Ast.ClassDecl klass) || klass.visibility() != Ast.Visibility.PUBLIC) continue;
                for (var method : klass.methods()) {
                    if (method.visibility() == Ast.Visibility.PUBLIC) {
                        for (var param : method.parameters()) modes.add(reads.contains(param));
                    }
                }
            }
        }
        return List.copyOf(modes);
    }

    /** Declared parameter (by identity) to its effective implicit-borrow parameter. */
    private Map<Ast.Param, Ast.Param> implicitBorrowParams;
    private Set<Ast.Param> implicitBorrowEffective;
    /** Effective loans of methods that some subclass overrides with an owned formal. */
    private Set<Ast.Param> implicitBorrowOwnedByOverride;

    /**
     * What a call does with the parameter: its loan, or the parameter itself. Only the
     * declaration counts. Another function may have a parameter that looks the same and
     * borrows, while this one keeps its argument.
     */
    private Ast.Param effectiveParam(Ast.Param param) {
        if (implicitBorrowParams == null) computeImplicitBorrowParams();
        return implicitBorrowParams.getOrDefault(param, param);
    }

    private boolean isImplicitBorrowParam(Ast.Param effective) {
        if (implicitBorrowParams == null) computeImplicitBorrowParams();
        return implicitBorrowEffective.contains(effective);
    }

    private void computeImplicitBorrowParams() {
        implicitBorrowParams = new IdentityHashMap<>();
        readForwards.clear();
        waitingFormals.clear();
        Map<Ast.Param, Ast.ClassDecl> waitingClasses = new IdentityHashMap<>();
        Map<Ast.Param, Ast.ClassDecl> plainClasses = new IdentityHashMap<>();
        Set<String> extended = new HashSet<>();
        for (Ast.ModuleDecl module : checkedProgram.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.ClassDecl derived)) continue;
                for (Ast.TypeRef parent : derived.parents()) extended.add(parent.name());
            }
        }
        List<Map.Entry<Ast.Param, List<Ast.Stmt>>> candidates = new ArrayList<>();
        Map<Ast.Param, Set<String>> functionFormals = new IdentityHashMap<>();
        Map<Ast.Param, List<String>> functionGenerics = new IdentityHashMap<>();
        for (Ast.ModuleDecl module : checkedProgram.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    if (fn.async() || fn.generator()) continue;
                    if (fn.suspends()) waitingFormals.addAll(fn.parameters());
                    Set<String> functionNames = functionFormals(fn.parameters());
                    for (Ast.Param param : fn.parameters()) {
                        candidates.add(Map.entry(param, fn.body()));
                        functionFormals.put(param, functionNames);
                        functionGenerics.put(param, fn.genericParameters());
                    }
                } else if (declaration instanceof Ast.ClassDecl klass
                        && klass.actorKind() == Ast.ActorKind.NONE) {
                    if (klass.constructor() != null) {
                        for (Ast.Param param : klass.constructor().parameters()) {
                            if (param.receives() != null) candidates.add(Map.entry(param, klass.constructor().body()));
                        }
                    }
                    for (Ast.MethodDecl method : klass.methods()) {
                        if (method.async()) continue;
                        if (method.suspends()) waitingFormals.addAll(method.parameters());
                        for (Ast.Param param : method.parameters()) {
                            if (method.suspends()) {
                                waitingClasses.put(param, klass);
                                functionFormals.put(param, functionFormals(method.parameters()));
                            } else if (!extended.contains(klass.name())) {
                                plainClasses.put(param, klass);
                            }
                            candidates.add(Map.entry(param, method.body()));
                        }
                    }
                }
            }
        }
        for (Map.Entry<Ast.Param, List<Ast.Stmt>> candidate : candidates) {
            lendingFunctions = functionFormals.getOrDefault(candidate.getKey(), Set.of());
            lendingGenerics = functionGenerics.getOrDefault(candidate.getKey(), List.of());
            waitingClass = waitingClasses.get(candidate.getKey());
            plainClass = plainClasses.get(candidate.getKey());
            implicitBorrow(candidate.getKey(), candidate.getValue());
        }
        waitingClass = null;
        plainClass = null;
        lendingFunctions = Set.of();
        lendingGenerics = List.of();
        // Install only exact formal identities mapped by the linker. Do not
        // let unrelated equal-looking local signatures opt into this proof.
        for (Ast.Param param : importedReadLoans) {
            implicitBorrowParams.put(param, readLoan(param));
        }
        // An Array or interface formal passed on to one that keeps its
        // argument is kept too. Demotion is monotone, so this ends.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<Ast.Param, List<Ast.Stmt>> candidate : candidates) {
                Ast.Param param = candidate.getKey();
                if (!implicitBorrowParams.containsKey(param)) continue;
                Set<Ast.Param> forwards = readForwards.getOrDefault(param, Set.of());
                boolean kept = !implicitBorrowParams.keySet().containsAll(forwards)
                        || !isCopyType(elementOf(param.type())) && forwards.stream().anyMatch(copyingFormals::contains)
                        || (findClass(param.type().name()) == null && findInterface(param.type().name()) != null
                                || !param.type().arguments().isEmpty())
                        && passesToOwnedFormal(candidate.getValue(), param.name());
                if (kept) {
                    implicitBorrowParams.remove(param);
                    changed = true;
                }
            }
        }
        restrictOverriddenBorrows();
        implicitBorrowEffective = new HashSet<>(implicitBorrowParams.values());
        copyingLoans.clear();
        implicitBorrowParams.forEach((declared, loan) -> { if (copyingFormals.contains(declared)) copyingLoans.add(loan); });
        lentAcrossWaits.clear();
        implicitBorrowParams.forEach((declared, loan) -> { if (waitingFormals.contains(declared)) lentAcrossWaits.add(loan); });
    }

    /**
     * A call through a base class may run an override that keeps its argument.
     * Such a method does not lend Array arguments or field paths.
     */
    private void restrictOverriddenBorrows() {
        implicitBorrowOwnedByOverride = new HashSet<>();
        List<Ast.Param> ownedArrays = new ArrayList<>();
        for (Ast.ModuleDecl module : checkedProgram.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.ClassDecl derived)) continue;
                for (Ast.ClassDecl base : ancestorsOf(derived)) {
                    for (Ast.MethodDecl overridden : base.methods()) {
                        for (Ast.MethodDecl override : derived.methods()) {
                            if (!override.name().equals(overridden.name())
                                    || override.parameters().size() != overridden.parameters().size()) continue;
                            for (int i = 0; i < override.parameters().size(); i++) {
                                Ast.Param formal = override.parameters().get(i);
                                Ast.Param loan = implicitBorrowParams.get(overridden.parameters().get(i));
                                if (loan == null || implicitBorrowParams.containsKey(formal)
                                        || formal.type() != null && formal.type().isBorrow()) continue;
                                implicitBorrowOwnedByOverride.add(loan);
                                Ast.TypeRef lent = loan.type().borrowedTarget();
                                if (findClass(lent.name()) == null && findInterface(lent.name()) == null
                                        && !isFrozenSharedType(lent) && !isBuiltinBytes(lent)) {
                                    ownedArrays.add(overridden.parameters().get(i));
                                }
                            }
                        }
                    }
                }
            }
        }
        for (Ast.Param param : ownedArrays) implicitBorrowParams.remove(param);
    }

    private Set<Ast.ClassDecl> ancestorsOf(Ast.ClassDecl derived) {
        Set<Ast.ClassDecl> found = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        List<Ast.ClassDecl> pending = new ArrayList<>(List.of(derived));
        while (!pending.isEmpty()) {
            for (Ast.TypeRef parent : pending.removeLast().parents()) {
                Ast.ClassDecl base = findClass(parent.name());
                if (base != null && base != derived && found.add(base)) pending.add(base);
            }
        }
        return found;
    }

    /** True when local {@code name} is passed directly to an owned formal of a known function. */
    private boolean passesToOwnedFormal(Object node, String name) {
        if (node instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr callee) {
            Ast.FunctionDecl fn = findFunction(callee.name(), call.arguments().size());
            if (fn != null) {
                List<Ast.Expr> arguments = DirectNamedCallV1.parameterOrder(fn.parameters(), call.arguments());
                if (arguments == null) return true;
                for (int i = 0; i < arguments.size() && i < fn.parameters().size(); i++) {
                    if (!isName(arguments.get(i), name)) continue;
                    Ast.Param formal = fn.parameters().get(i);
                    if (formal.consuming()) return true;
                    Ast.TypeRef type = formal.type();
                    if (type != null && !type.isBorrow() && !formal.structural()
                            && (findClass(type.name()) != null && !isCopyType(type)
                                    || findInterface(type.name()) != null
                                    || isFrozenSharedType(type))
                            && !implicitBorrowParams.containsKey(formal)) return true;
                }
            }
        }
        if (node instanceof Ast.LambdaExpr) return false;
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (passesToOwnedFormal(item, name)) return true;
            return false;
        }
        if (node instanceof Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (passesToOwnedFormal(component.getAccessor().invoke(record), name)) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean bindsName(Ast.Pattern pattern) {
        if (pattern instanceof Ast.WildcardPattern || pattern instanceof Ast.LiteralPattern) return false;
        if (pattern instanceof Ast.TypePattern typed) return typed.binding() != null;
        if (pattern instanceof Ast.ConstructorPattern constructor) {
            return constructor.arguments().stream().anyMatch(OwnershipChecker::bindsName);
        }
        return true; // binding, structural, tuple, record and sequence patterns bind
    }

    /** True when {@code node} explicitly transfers ownership of local {@code name}. */
    private static boolean consumesName(Object node, String name) {
        if (node instanceof Ast.RuntimeCallExpr runtime
                && (runtime.operation().equals("take") || runtime.operation().equals("share")
                        || runtime.operation().equals("copy"))
                && runtime.arguments().size() == 1 && isName(runtime.arguments().getFirst(), name)) return true;
        if (node instanceof Ast.ReturnStmt returned && isName(returned.value(), name)) return true;
        // Returning a loan of the parameter needs a lifetime proof: keep it owned so
        // the existing "borrow cannot outlive its owner" rule applies.
        if (node instanceof Ast.ReturnStmt returned
                && ((returned.value() instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                        && loan.arguments().size() == 1 && isName(loan.arguments().getFirst(), name))
                    || (returned.value() instanceof Ast.UnaryExpr unary && unary.operator().startsWith("&")
                        && isName(unary.operand(), name)))) return true;
        if (node instanceof Ast.YieldStmt yielded && isName(yielded.value(), name)) return true;
        // A constructor stores its arguments: passing the parameter to `new T(...)` consumes it.
        if (node instanceof Ast.NewExpr created && DirectNamedCallV1.sourceArguments(created.arguments()).stream().anyMatch(a -> isName(a, name))) return true;
        // A checked cast produces an owned value of the target type: keep the parameter owned.
        if (node instanceof Ast.CastExpr cast && isName(cast.value(), name)) return true;
        // Pattern binders over the parameter create aliases whose lifetime cannot be
        // related to an incoming loan yet: keep such parameters owned.
        if (node instanceof Ast.TypeTestExpr test && test.binding() != null && isName(test.value(), name)) return true;
        if (node instanceof Ast.PatternTestExpr test && isName(test.value(), name)) return true;
        if (node instanceof Ast.MatchStmt matched && isName(matched.subject(), name)
                && matched.arms().stream().anyMatch(arm -> bindsName(arm.pattern()))) return true;
        if (node instanceof Ast.MatchExpr matched && isName(matched.subject(), name)
                && matched.arms().stream().anyMatch(arm -> bindsName(arm.pattern()))) return true;
        if (node instanceof Ast.BindingStmt binding && isName(binding.initializer(), name)) return true;
        if (node instanceof Ast.AssignExpr assign && isName(assign.value(), name)) return true;
        if (node instanceof Ast.DestructureStmt) {
            for (java.lang.reflect.RecordComponent component : node.getClass().getRecordComponents()) {
                try {
                    if (isName(component.getAccessor().invoke(node), name)) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true;
                }
            }
        }
        if (node instanceof Ast.TupleExpr tuple && tuple.elements().stream().anyMatch(e -> isName(e, name))) return true;
        if (node instanceof Ast.ListExpr array && array.elements().stream().anyMatch(e -> isName(e, name))) return true;
        if (node instanceof Ast.ObjectExpr object
                && object.fields().stream().anyMatch(f -> isName(f.value(), name))) return true;
        if (node instanceof Ast.LambdaExpr) return false;
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (consumesName(item, name)) return true;
            return false;
        }
        if (node instanceof Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (consumesName(component.getAccessor().invoke(record), name)) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true; // unknown shape: keep the declared (owned) formal
                }
            }
        }
        return false;
    }

    /** Whether a lambda in the body uses {@code name}. */
    private static boolean keptByLambda(Object node, String name) {
        return keptByLambda(node, name, false);
    }

    private static boolean keptByLambda(Object node, String name, boolean inLambda) {
        if (node instanceof Ast.NameExpr used) return inLambda && used.name().equals(name);
        boolean inside = inLambda || node instanceof Ast.LambdaExpr;
        if (node instanceof java.util.Collection<?> items) {
            return items.stream().anyMatch(item -> keptByLambda(item, name, inside));
        }
        if (!(node instanceof Record record)) return false;
        for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
            Class<?> type = component.getType();
            if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
            try {
                if (keptByLambda(component.getAccessor().invoke(record), name, inside)) return true;
            } catch (ReflectiveOperationException unknownShape) {
                return true;
            }
        }
        return false;
    }

    /**
     * Ordinary synchronous class formals are read loans. A transfer or
     * write in the body must be checked against that declared authority.
     * Only explicit consuming formals grant ownership to the callee.
     */
    private void implicitBorrow(Ast.Param param, List<Ast.Stmt> body) {
        Ast.TypeRef type = param.type();
        if (param.consuming() || type == null || type.isBorrow() || param.structural()
                || param.mutable()) return;
        if (waitingFormals.contains(param)) {
            if (lendsAcrossWaits(param, body)) implicitBorrowParams.put(param, readLoan(param));
            return;
        }
        // A plain function parameter is lent, like an object
        // (atto-spec decisions/2027-01-01-stored-function-values.md).
        if (param.receives() == null && isFunctionValueType(type)) {
            implicitBorrowParams.put(param, readLoan(param));
            return;
        }
        // A plain formal lends an enum that owns its fields, and a match on it only reads.
        if (isEnum(type) && !isCopyType(type)) {
            if (param.receives() == null) implicitBorrowParams.put(param, readLoan(param));
            return;
        }
        // Moving a field out needs the whole value, and throwing an Error gives it away.
        if (param.receives() != null && (takesPartOf(body, param.name()) || takesMatchedPartOf(body, param.name())
                || throwsName(body, param.name()))) return;
        // An Array formal whose body only reads Copy elements is a shared loan.
        // Every other Array formal keeps its declared ownership.
        if (isReadOnlyArrayFormal(param, body) || isLentInvertedFormal(param, body)) {
            implicitBorrowParams.put(param, readLoan(param));
            return;
        }
        if (!containsSuspension(body) && onlyReadsValue(param, body)) {
            implicitBorrowParams.put(param, readLoan(param));
            return;
        }
        // Shared<T> is one owner of a frozen value. Reading it, or Bytes, needs no new owner.
        boolean shared = isFrozenSharedType(type) || isBuiltinBytes(type);
        if (!shared && (type.isRecordType() || type.isUnion()
                || type.isTupleType() || type.inferArguments())) return;
        Ast.ClassDecl klass = shared ? null : findClass(type.name());
        Ast.InterfaceDecl iface = shared || klass != null ? null : findInterface(type.name());
        if (!shared && (iface != null ? iface.moduleContract()
                : klass == null || klass.actorKind() != Ast.ActorKind.NONE || isCopyType(type))) return;
        // An interface, Shared or generic value that is matched, cast, kept or held
        // across a suspension has no loan proof yet, so that formal stays owned.
        boolean generic = !type.arguments().isEmpty();
        if ((klass == null || generic || param.receives() != null)
                && (containsSuspension(body) || consumesName(body, param.name()))) return;
        // `rebind` receives the object, and a lambda that uses it takes it over.
        if (param.receives() != null && param.receives().rebinds() && keptByLambda(body, param.name())) return;
        if (generic) {
            // Writing through a plain generic formal is refused later (E_MUTABILITY):
            // the spec wants it marked mut.
            if (!shared && mutatesThrough(body, param.name(), klass, new HashSet<>())) return;
            // It is a loan only when every use is a known read. Anything else,
            // such as a capture, keeps the owned formal.
            Ast.ClassDecl viewed = shared ? findClass(type.arguments().getFirst().name()) : klass;
            Set<Ast.Param> forwards = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            if (!onlyReads(body, param.name(), (member, called) -> called || isCopyField(viewed, member),
                    false, forwards)) return;
            if (!forwards.isEmpty()) readForwards.put(param, forwards);
        }
        // Keyed by declaration identity; see effectiveParam for re-created Params.
        implicitBorrowParams.put(param, readLoan(param));
    }

    /** The parameters of suspending functions and methods, by identity. */
    private final Set<Ast.Param> waitingFormals = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** The argument lists, by identity, of calls that are awaited where they are made. Only these lend across a wait. */
    private final Set<List<Ast.Expr>> awaitedArguments = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private void noteAwaitedCall(Ast.AwaitExpr awaited) {
        if (awaited.expression() instanceof Ast.CallExpr call) awaitedArguments.add(call.arguments());
    }

    /** The class of the suspending method being looked at, or null. */
    private Ast.ClassDecl waitingClass;
    /** The class of the other method being looked at, or null. No class extends it, so its calls of self reach its own methods. */
    private Ast.ClassDecl plainClass;
    /** The read loans that such a callable holds while it waits. */
    private final Set<Ast.Param> lentAcrossWaits = new HashSet<>();

    /**
     * Whether a suspending callable borrows this object. Its caller waits in the same
     * task and keeps the object, and a loan that only reads may cross a wait
     * (atto-spec decisions/2026-12-22-suspension.md). The body may only read it. With
     * any other use the parameter keeps the object, as before.
     */
    private boolean lendsAcrossWaits(Ast.Param param, List<Ast.Stmt> body) {
        Ast.TypeRef type = param.type();
        // A plain function parameter is lent, like in a function that does not wait
        // (atto-spec decisions/2027-01-01-stored-function-values.md).
        if (param.receives() == null && isFunctionValueType(type)) return true;
        if (isReadOnlyArrayFormal(param, body)) return true;
        if (onlyReadsValue(param, body)) return true;
        if (param.receives() != null || type.isRecordType() || type.isUnion() || type.isTupleType()
                || type.inferArguments() || isCopyType(type)) return false;
        Ast.ClassDecl klass = findClass(type.name());
        Ast.InterfaceDecl iface = klass == null ? findInterface(type.name()) : null;
        if (klass == null ? iface == null || iface.moduleContract() : klass.actorKind() != Ast.ActorKind.NONE) return false;
        if (mutatesThrough(body, param.name(), klass, new HashSet<>())) return false;
        Set<Ast.Param> forwards = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        if (!onlyReads(body, param.name(), (member, called) -> called || isCopyField(klass, member),
                false, forwards)) return false;
        if (!forwards.isEmpty()) readForwards.put(param, forwards);
        return true;
    }

    /** The parameters, by name, of the callable being looked at that hold functions. */
    private Set<String> lendingFunctions = Set.of();

    /** The type parameters of the function being looked at. */
    private List<String> lendingGenerics = List.of();
    /**
     * Arrays of a type parameter {@code T} whose function takes an element out with
     * {@code get}. That copies the element, so such an array is lent only where T is a
     * Copy type. A call with another T gives the array away.
     */
    private final Set<Ast.Param> copyingFormals = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** The same parameters in their lent form. */
    private final Set<Ast.Param> copyingLoans = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private Ast.TypeRef elementOf(Ast.TypeRef type) {
        return isBuiltin(type, "Array") ? type.arguments().getFirst() : null;
    }

    private boolean isGenericElement(Ast.TypeRef type) {
        return type != null && type.arguments().isEmpty() && !type.isBorrow() && lendingGenerics.contains(type.name());
    }

    private static boolean isElementRead(Object node, String name) {
        return node instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && member.member().equals("get") && isName(member.receiver(), name);
    }

    /** Whether {@code body} uses an element {@code name.get(i)} other than lending it to a function parameter. */
    private boolean getsElement(Object body, String name) {
        if (isElementRead(body, name)) return true;
        boolean[] found = {false};
        if (body instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr callee
                && lendingFunctions.contains(callee.name())) {
            for (Ast.Expr argument : call.arguments()) {
                Object inner = isElementRead(argument, name) ? ((Ast.CallExpr) argument).arguments() : argument;
                found[0] |= getsElement(inner, name);
            }
            return found[0];
        }
        eachChild(body, child -> found[0] = found[0] || getsElement(child, name));
        return found[0];
    }

    /** An importer sees the body of a generic function too, and decides the same way. */
    private void noteImportedCopies(Ast.FunctionDecl fn, Ast.Param param) {
        lendingFunctions = functionFormals(fn.parameters());
        lendingGenerics = fn.genericParameters();
        if (isGenericElement(elementOf(param.type())) && getsElement(fn.body(), param.name())) copyingFormals.add(param);
        lendingFunctions = Set.of();
        lendingGenerics = List.of();
    }

    private Set<String> functionFormals(List<Ast.Param> parameters) {
        return parameters.stream().filter(param -> param.receives() == null && param.type() != null
                && isFunctionValueType(param.type())).map(Ast.Param::name)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Whether the call runs a function that a parameter holds. Such a call borrows its arguments. */
    private boolean callsFunctionFormal(Ast.CallExpr call) {
        return call.callee() instanceof Ast.NameExpr callee && lendingFunctions.contains(callee.name());
    }

    /** A function held by a parameter borrows its arguments, so it may see a part of a lent value. */
    private boolean lendsToFunctionFormal(Ast.CallExpr call, Ast.Expr argument, Map<String, Ast.TypeRef> lent,
            Set<Ast.Param> forwards) {
        return callsFunctionFormal(call)
                && !lent.containsKey(((Ast.NameExpr) call.callee()).name()) && readPathType(argument, lent, forwards) != null;
    }

    /** Whether {@code body} moves a field of {@code name} with {@code take!}. */
    private static boolean takesPartOf(Object body, String name) {
        if (body instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("take")
                && runtime.arguments().size() == 1 && runtime.arguments().getFirst() instanceof Ast.MemberExpr field
                && rootedAt(field, name)) return true;
        if (body instanceof java.util.Collection<?> items) {
            return items.stream().anyMatch(item -> takesPartOf(item, name));
        }
        if (!(body instanceof Record)) return false;
        for (java.lang.reflect.RecordComponent component : body.getClass().getRecordComponents()) {
            Class<?> type = component.getType();
            if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
            try {
                if (takesPartOf(component.getAccessor().invoke(body), name)) return true;
            } catch (ReflectiveOperationException ignored) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code body} gives away a name that a pattern reads out of a field of {@code name}. */
    private static boolean takesMatchedPartOf(List<Ast.Stmt> body, String name) {
        Set<String> parts = new HashSet<>();
        namesReadOutOf(body, name, parts);
        return parts.stream().anyMatch(part -> consumesName(body, part) || throwsName(body, part));
    }

    private static void namesReadOutOf(Object node, String name, Set<String> parts) {
        if (node instanceof Ast.MatchStmt matched && matched.subject() instanceof Ast.MemberExpr field && rootedAt(field, name)) {
            matched.arms().forEach(arm -> boundNames(arm.pattern(), parts));
        } else if (node instanceof Ast.MatchExpr matched && matched.subject() instanceof Ast.MemberExpr field && rootedAt(field, name)) {
            matched.arms().forEach(arm -> boundNames(arm.pattern(), parts));
        } else if (node instanceof Ast.PatternTestExpr test && test.value() instanceof Ast.MemberExpr field && rootedAt(field, name)) {
            boundNames(test.pattern(), parts);
        }
        eachChild(node, child -> namesReadOutOf(child, name, parts));
    }

    private static void boundNames(Ast.Pattern pattern, Set<String> names) {
        if (pattern instanceof Ast.BindingPattern binding) names.add(binding.name());
        else if (pattern instanceof Ast.TypePattern typed && typed.binding() != null) names.add(typed.binding());
        else if (pattern instanceof Ast.StructuralPattern shape && shape.binding() != null) names.add(shape.binding());
        else if (pattern instanceof Ast.ConstructorPattern constructor) constructor.arguments().forEach(each -> boundNames(each, names));
        else if (pattern instanceof Ast.TuplePattern tuple) tuple.elements().forEach(each -> boundNames(each, names));
        else if (pattern instanceof Ast.RecordPattern record) record.fields().forEach(each -> boundNames(each.value(), names));
    }

    private static boolean throwsName(Object node, String name) {
        if (node instanceof Ast.RuntimeCallExpr runtime && Set.of("throw", "raise", "panic").contains(runtime.operation())
                && runtime.arguments().stream().anyMatch(argument -> isName(argument, name))) return true;
        boolean[] found = {false};
        eachChild(node, child -> found[0] = found[0] || throwsName(child, name));
        return found[0];
    }

    private static void eachChild(Object node, java.util.function.Consumer<Object> visit) {
        if (node instanceof java.util.Collection<?> items) {
            items.forEach(visit);
        } else if (node instanceof Record) {
            for (java.lang.reflect.RecordComponent component : node.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    visit.accept(component.getAccessor().invoke(node));
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            }
        }
    }

    /** The same parameter as a read-only loan. It keeps its mark, so a call may still write `take!`. */
    private static Ast.Param readLoan(Ast.Param param) {
        return new Ast.Param(Ast.TypeRef.borrowed(param.type(), false), param.name(), false, false)
                .withReceives(param.receives());
    }

    /**
     * An InvertedArray formal is lent like an object formal, unless the body gives
     * the array away. A write through it is refused later (E_MUTABILITY): the
     * formal must be marked mut.
     */
    private boolean isLentInvertedFormal(Ast.Param param, List<Ast.Stmt> body) {
        return param.receives() == null && invertedElement(param.type()) != null && !containsSuspension(body)
                && !consumesName(body, param.name()) && !keptByLambda(body, param.name());
    }

    /** A builtin container, a closed product, or a generic class. Other types have their own rules. */
    private boolean isLendableValue(Ast.TypeRef type) {
        // A value that already holds a loan or a lock guard cannot be lent on.
        if (type.inferArguments() || type.isUnion() || isCopyType(type)
                || containsBorrowType(type) || containsMutexGuardType(type)) return false;
        if (type.isRecordType() || type.isTupleType()) return true;
        if (type.arguments().isEmpty()) return false;
        Ast.ClassDecl klass = findClass(type.name());
        if (klass != null) return klass.actorKind() == Ast.ActorKind.NONE;
        return Set.of("Array", "Option", "Result").contains(type.name()) && !hasLocalTypeAliasNamed(type.name());
    }

    /** Whether {@code body} only reads the record, tuple, Array, Option or Result in {@code param}. */
    private boolean onlyReadsValue(Ast.Param param, List<Ast.Stmt> body) {
        Ast.TypeRef type = param.type();
        Set<Ast.Param> forwards = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        if (!isLendableValue(type) || !readsOnly(body, Map.of(param.name(), type), false, forwards)) return false;
        if (!forwards.isEmpty()) readForwards.put(param, forwards);
        if (isGenericElement(elementOf(type)) && getsElement(body, param.name())) copyingFormals.add(param);
        return true;
    }

    /** The type at the end of a field, index or Array.get path that starts at a lent name, or null. */
    private Ast.TypeRef readPathType(Object path, Map<String, Ast.TypeRef> lent, Set<Ast.Param> forwards) {
        if (path instanceof Ast.NameExpr name) return lent.get(name.name());
        if (path instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr get
                && Set.of("get", "get_copy").contains(get.member()) && call.arguments().size() == 1) {
            Ast.TypeRef base = readPathType(get.receiver(), lent, forwards);
            return isBuiltin(base, "Array") && readsOnly(call.arguments(), lent, false, forwards)
                    ? base.arguments().getFirst() : null;
        }
        if (path instanceof Ast.IndexExpr index) {
            Ast.TypeRef base = readPathType(index.receiver(), lent, forwards);
            if (base == null || !readsOnly(index.index(), lent, false, forwards)) return null;
            if (isBuiltin(base, "Array")) return base.arguments().getFirst();
            return base.isTupleType() && index.index() instanceof Ast.LiteralExpr at
                    && at.value() instanceof Number slot && slot.longValue() >= 0
                    && slot.longValue() < base.arguments().size()
                    ? base.arguments().get(slot.intValue()) : null;
        }
        if (!(path instanceof Ast.MemberExpr member)) return null;
        Ast.TypeRef base = readPathType(member.receiver(), lent, forwards);
        if (base == null || base.isUnion()) return null;
        if (isBuiltin(base, "Array")) return member.member().equals("size") ? Ast.TypeRef.simple("int") : null;
        if (base.isRecordType()) return base.recordMembers().get(member.member());
        Ast.ClassDecl klass = findClass(base.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE) return null;
        ResolvedField field = findFieldTarget(klass, base, member.member(), new LinkedHashSet<>());
        return field == null ? null : substituteType(ownershipFieldType(field.field()),
                genericBindings(field.owner().genericParameters(), field.ownerType().arguments()));
    }

    private boolean isBuiltin(Ast.TypeRef type, String name) {
        return type != null && type.name().equals(name) && !type.arguments().isEmpty()
                && findClass(name) == null && !hasLocalTypeAliasNamed(name);
    }

    /**
     * True when every mention of a lent name reads a Copy value, asks a question, or lends
     * again. Like {@link #onlyReads} this is an allow-list: any other use answers false and the
     * parameter stays owned. The body checker then checks the whole body against the loan.
     */
    private boolean readsOnly(Object node, Map<String, Ast.TypeRef> lent, boolean inLambda, Set<Ast.Param> forwards) {
        if (node == null || node instanceof Number || node instanceof Boolean
                || node instanceof Character || node instanceof Enum<?>) return true;
        if (node instanceof String text) return !lent.containsKey(text) && !text.equals("arguments");
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (!readsOnly(item, lent, inLambda, forwards)) return false;
            return true;
        }
        if (node instanceof Ast.LiteralExpr) return true;
        if (!inLambda && node instanceof Ast.Expr path) {
            Ast.TypeRef read = readPathType(path, lent, forwards);
            if (isCopyType(read) || isGenericElement(read)
                    && lent.keySet().stream().anyMatch(name -> isElementRead(path, name))) return true;
        }
        if (!inLambda && node instanceof Ast.CallExpr call) {
            if (call.callee() instanceof Ast.MemberExpr member) {
                Ast.TypeRef base = readPathType(member.receiver(), lent, forwards);
                if (base != null) {
                    if (Set.of("is_some", "is_none").contains(member.member()) && isBuiltin(base, "Option")
                            || Set.of("is_ok", "is_err").contains(member.member()) && isBuiltin(base, "Result")) {
                        return call.arguments().isEmpty();
                    }
                    Ast.ClassDecl klass = findClass(base.name());
                    // Only a method called on the lent name itself has a known receiver mode.
                    if (!(member.receiver() instanceof Ast.NameExpr root) || klass == null
                            || klass.actorKind() != Ast.ActorKind.NONE
                            || findInstanceMethod(klass, member.member(), call.arguments().size(),
                                    new LinkedHashSet<>()) == null
                            || callMutates(call, root.name(), klass, new HashSet<>())) return false;
                } else if (!readsOnly(member, lent, false, forwards)) return false;
            } else if (!readsOnly(call.callee(), lent, false, forwards)) return false;
            Ast.FunctionDecl callee = directCallee(call);
            for (int i = 0; i < call.arguments().size(); i++) {
                Ast.Expr argument = call.arguments().get(i);
                if (argument instanceof Ast.NameExpr name && lent.containsKey(name.name())
                        && lendsTo(callee, i, forwards)) continue;
                if (argument instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                        && loan.arguments().size() == 1 && loan.arguments().getFirst() instanceof Ast.NameExpr name
                        && lent.containsKey(name.name()) && lendsTo(callee, i, forwards)) continue;
                if (lendsToFunctionFormal(call, argument, lent, forwards)) continue;
                if (!readsOnly(argument, lent, false, forwards)) return false;
            }
            return true;
        }
        if (!inLambda && node instanceof Ast.ForOfStmt loop && !loop.asyncIteration()) {
            Ast.TypeRef source = readPathType(loop.iterable(), lent, forwards);
            if (source != null) {
                if (!isBuiltin(source, "Array") || lent.containsKey(loop.bindingName())) return false;
                Ast.TypeRef element = source.arguments().getFirst();
                if (isCopyType(element)) return readsOnly(loop.body(), lent, false, forwards);
                // The loop lends each element, which needs a const binding.
                if (loop.bindingKind() != Ast.BindingKind.CONST || loop.mutableReferent()) return false;
                Map<String, Ast.TypeRef> inner = new HashMap<>(lent);
                inner.put(loop.bindingName(), element);
                return readsOnly(loop.body(), inner, false, forwards);
            }
        }
        if (!inLambda && node instanceof Ast.MatchStmt matched && isLentSum(matched.subject(), lent)) {
            for (Ast.MatchArm arm : matched.arms()) {
                Map<String, Ast.TypeRef> inner = lentByPattern(arm.pattern(), matched.subject(), lent);
                if (inner == null || !readsOnly(arm.guard(), inner, false, forwards)
                        || !readsOnly(arm.body(), inner, false, forwards)) return false;
            }
            return true;
        }
        if (!inLambda && node instanceof Ast.MatchExpr matched && isLentSum(matched.subject(), lent)) {
            for (Ast.MatchValueArm arm : matched.arms()) {
                Map<String, Ast.TypeRef> inner = lentByPattern(arm.pattern(), matched.subject(), lent);
                if (inner == null || !readsOnly(arm.guard(), inner, false, forwards)
                        || !readsOnly(arm.prefixStatements(), inner, false, forwards)
                        || !readsOnly(arm.value(), inner, false, forwards)) return false;
            }
            return true;
        }
        // A field may share the formal's name (self.items inside a constructor).
        if (node instanceof Ast.MemberExpr member) return readsOnly(member.receiver(), lent, inLambda, forwards);
        if (!(node instanceof Record record)) return false;
        boolean nested = inLambda || node instanceof Ast.LambdaExpr;
        for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
            try {
                if (!readsOnly(component.getAccessor().invoke(record), lent, nested, forwards)) return false;
            } catch (ReflectiveOperationException ignored) {
                return false;
            }
        }
        return true;
    }

    private boolean isSum(Ast.TypeRef type) {
        return isBuiltin(type, "Option") || isBuiltin(type, "Result");
    }

    /**
     * An Option or Result whose value a plain {@code match} only reads. One that holds
     * something that has to be awaited, joined or closed is still taken by its name.
     */
    private boolean lendsToArms(Ast.TypeRef type) {
        return isSum(type) && !hasToEnd(type);
    }

    private static boolean hasToEnd(Ast.TypeRef type) {
        return HAS_TO_END.contains(type.name()) || type.arguments().stream().anyMatch(OwnershipChecker::hasToEnd);
    }

    private static final Set<String> HAS_TO_END = Set.of("Future", "TaskFuture", "Generator", "Iterator",
            "AsyncIterator", "MutexGuard", "$Thread", "$ThreadHandle");

    private boolean isLentSum(Ast.Expr subject, Map<String, Ast.TypeRef> lent) {
        return subject instanceof Ast.NameExpr name && isSum(lent.get(name.name()));
    }

    /** What an arm of a match on a lent Option or Result may read: {@code lent} and what the pattern binds. */
    private Map<String, Ast.TypeRef> lentByPattern(Ast.Pattern pattern, Ast.Expr subject, Map<String, Ast.TypeRef> lent) {
        Map<String, Ast.TypeRef> inner = new HashMap<>(lent);
        return bindLent(pattern, lent.get(((Ast.NameExpr) subject).name()), inner) ? inner : null;
    }

    private boolean bindLent(Ast.Pattern pattern, Ast.TypeRef type, Map<String, Ast.TypeRef> lent) {
        if (pattern instanceof Ast.BindingPattern binding) {
            if (isCopyType(type)) lent.remove(binding.name());
            else lent.put(binding.name(), type);
            return true;
        }
        if (pattern instanceof Ast.ConstructorPattern constructor && constructor.arguments().size() == 1 && isSum(type)) {
            int part = constructor.constructor().equals("Err") ? 1 : 0;
            return part < type.arguments().size()
                    && bindLent(constructor.arguments().getFirst(), type.arguments().get(part), lent);
        }
        Set<String> names = new HashSet<>();
        boundNames(pattern, names);
        return names.isEmpty();
    }

    private boolean isReadOnlyArrayFormal(Ast.Param param, List<Ast.Stmt> body) {
        Ast.TypeRef type = param.type();
        Set<Ast.Param> forwards = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        boolean reads = type.name().equals("Array") && type.arguments().size() == 1
                && findClass("Array") == null
                && isCopyType(type.arguments().getFirst())
                && (waitingFormals.contains(param) || !containsSuspension(body))
                && onlyReads(body, param.name(), ARRAY_READS, false, forwards);
        if (reads && !forwards.isEmpty()) readForwards.put(param, forwards);
        return reads;
    }

    /**
     * Unmarked formals that receive a read-only Array or generic formal by name. The
     * loan holds only while each of them is a loan too, so the fixed point in
     * computeImplicitBorrowParams withdraws it when one turns out to be owned.
     */
    private final Map<Ast.Param, Set<Ast.Param>> readForwards = new IdentityHashMap<>();

    /** The function that a call by name reaches, when its arguments match its formals one to one; else null. */
    private Ast.FunctionDecl directCallee(Ast.CallExpr call) {
        for (Ast.Expr argument : call.arguments()) {
            if (argument instanceof Ast.SpreadExpr) return null;
        }
        int arity = call.arguments().size();
        if (call.callee() instanceof Ast.NameExpr name) return findFunction(name.name(), arity);
        return call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr module && modules.contains(module.name())
                ? findFunction(module.name() + "." + member.member(), arity) : null;
    }

    /**
     * A bare name passed to a read-only formal is the same loan as
     * {@code borrow! name} (implicit-argument-borrow-v1, forwarding).
     */
    private static boolean lendsTo(Ast.FunctionDecl fn, int index, Set<Ast.Param> forwards) {
        return fn != null && lendsTo(fn.parameters().get(index), forwards);
    }

    private static boolean lendsTo(Ast.Param formal, Set<Ast.Param> forwards) {
        if (formal.consuming() || formal.mutable() || formal.structural() || formal.type() == null) return false;
        if (formal.type().isBorrow()) return !formal.type().mutableBorrow();
        forwards.add(formal); // withdrawn by the fixed point unless this is a loan too
        return true;
    }

    /** One instance, so that onlyReads can tell an Array formal from a generic class. */
    private static final java.util.function.BiPredicate<Ast.MemberExpr, Boolean> ARRAY_READS =
            OwnershipChecker::isArrayRead;

    private static boolean isArrayRead(Ast.MemberExpr member, boolean called) {
        return called ? member.member().equals("get") || member.member().equals("get_copy")
                : member.member().equals("size");
    }

    /** True for a field whose declared type is Copy. A field of type T is not known to be. */
    private boolean isCopyField(Ast.ClassDecl klass, Ast.MemberExpr member) {
        return klass != null && klass.fields().stream()
                .anyMatch(field -> field.name().equals(member.member()) && isCopyType(field.type()));
    }

    /**
     * True when every mention of {@code name} is a member that {@code reads}
     * accepts (its flag says whether the member is called) or a direct loan at a
     * call outside a lambda, written out or by bare name (see lendsTo). The body
     * checker still validates the destination. This is an allow-list: a move, write, capture, alias or unrecognised node shape answers false.
     */
    private boolean onlyReads(Object node, String name,
            java.util.function.BiPredicate<Ast.MemberExpr, Boolean> reads,
            boolean inLambda, Set<Ast.Param> forwards) {
        if (node == null || node instanceof Number || node instanceof Boolean
                || node instanceof Character || node instanceof Enum<?>) return true;
        // The implicit `arguments` tuple is another path to every formal.
        if (node instanceof String text) return !text.equals(name) && !text.equals("arguments");
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (!onlyReads(item, name, reads, inLambda, forwards)) return false;
            return true;
        }
        if (!inLambda && node instanceof Ast.MemberExpr member
                && isName(member.receiver(), name) && reads.test(member, false)) return true;
        if (!inLambda && node instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member
                && isName(member.receiver(), name)
                && reads.test(member, true)) {
            return onlyReads(call.arguments(), name, reads, false, forwards);
        }
        if (!inLambda && node instanceof Ast.CallExpr call) {
            if (!onlyReads(call.callee(), name, reads, false, forwards)) return false;
            Ast.FunctionDecl callee = directCallee(call);
            boolean awaited = awaitedArguments.contains(call.arguments());
            if (callee != null && callee.suspends() && !awaited) callee = null;
            List<Ast.Expr> arguments = callee == null ? null
                    : DirectNamedCallV1.parameterOrder(callee.parameters(), call.arguments());
            if (arguments == null) {
                callee = null;
                arguments = DirectNamedCallV1.sourceArguments(call);
            }
            // self.method(name) in a method whose class is known.
            Ast.ClassDecl owner = awaited ? waitingClass : plainClass;
            Ast.MethodDecl own = callee == null && owner != null && !DirectNamedCallV1.hasNamed(call.arguments())
                    && call.callee() instanceof Ast.MemberExpr method && isName(method.receiver(), "self")
                    ? findInstanceMethod(owner, method.member(), arguments.size(), new LinkedHashSet<>()) : null;
            if (own != null && !awaited && (own.suspends() || own.async())) own = null;
            for (int i = 0; i < arguments.size(); i++) {
                Ast.Expr argument = arguments.get(i);
                if (isName(argument, name) && (lendsTo(callee, i, forwards) || callsFunctionFormal(call)
                        || own != null && own.parameters().get(i).receives() == null && lendsTo(own.parameters().get(i), forwards))) continue;
                if (argument instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                        && loan.arguments().size() == 1 && isName(loan.arguments().getFirst(), name)) continue;
                if (!onlyReads(argument, name, reads, false, forwards)) return false;
            }
            return true;
        }
        if (node instanceof Ast.AwaitExpr awaited) noteAwaitedCall(awaited);
        // for (x of values) copies each element out of an Array of Copy elements.
        if (!inLambda && reads == ARRAY_READS && node instanceof Ast.ForOfStmt loop
                && !loop.asyncIteration() && isName(loop.iterable(), name)
                && !loop.bindingName().equals(name)) {
            return onlyReads(loop.body(), name, reads, false, forwards);
        }
        // Comparing owners reads them.
        if (!inLambda && node instanceof Ast.BinaryExpr compared
                && Set.of("is", "==", "!=", "eq", "neq").contains(compared.operator())) {
            return (isName(compared.left(), name) || onlyReads(compared.left(), name, reads, false, forwards))
                    && (isName(compared.right(), name) || onlyReads(compared.right(), name, reads, false, forwards));
        }
        if (node instanceof Ast.AssignExpr assign && assign.target() instanceof Ast.MemberExpr target
                && isName(target.receiver(), name)) return false;
        // A field may share the formal's name (self.items inside a constructor).
        if (node instanceof Ast.MemberExpr member) return onlyReads(member.receiver(), name, reads, inLambda, forwards);
        if (!(node instanceof Record record)) return false;
        boolean nested = inLambda || node instanceof Ast.LambdaExpr;
        for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
            try {
                if (!onlyReads(component.getAccessor().invoke(record), name, reads, nested, forwards)) return false;
            } catch (ReflectiveOperationException ignored) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsSuspension(Object node) {
        if (node instanceof Ast.AwaitExpr || node instanceof Ast.ChannelOpExpr
                || node instanceof Ast.SelectStmt || node instanceof Ast.DynamicSelectExpr) return true;
        if (node instanceof Ast.LambdaExpr) return false; // a lambda body suspends separately
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (containsSuspension(item)) return true;
            return false;
        }
        if (node instanceof java.lang.Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (containsSuspension(component.getAccessor().invoke(record))) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final Set<String> HTTP_RESPONSES = Set.of("respond", "respond_bytes", "respond_response");
    private static final Set<String> SOCKETS = Set.of("NioConnection", "NioReader", "NioWriter");
    private static final Set<String> FILE_WRITES = Set.of("append_async", "truncate_async");

    /**
     * Whether {@code body} returns {@code param} or moves it with {@code take!}. An HTTP
     * response holds its exchange until it is sent, so using its Future counts too.
     * A socket or file can only move, so a {@code mut} parameter holding one always owns it.
     */
    public static boolean givesAway(Object body, Ast.Param param) {
        if (param.receives() != null && param.receives().rebinds() && keptByLambda(body, param.name())) return true;
        Ast.TypeRef type = param.type().isBorrow() ? param.type().borrowedTarget() : param.type();
        if (type.arguments().isEmpty()
                && (SOCKETS.contains(type.name()) || type.name().equals("BinaryFile"))) return true;
        return givesAway(body, param.name(), type.equals(Ast.TypeRef.simple("HttpExchange")));
    }

    private static boolean givesAway(Object body, String name, boolean exchange) {
        if (exchange) {
            // As its own statement, the call stages the response and drops the Future.
            if (body instanceof Ast.ExprStmt statement && respondsOn(statement.expression(), name)) {
                return givesAway(((Ast.CallExpr) statement.expression()).arguments(), name, true);
            }
            if (respondsOn(body, name)) return true;
        }
        if (body instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("take")
                && runtime.arguments().size() == 1 && isName(runtime.arguments().getFirst(), name)) return true;
        if (body instanceof Ast.ReturnStmt returned && isName(returned.value(), name)) return true;
        if (body instanceof Ast.LambdaExpr) return false;
        if (body instanceof java.util.Collection<?> items) {
            return items.stream().anyMatch(item -> givesAway(item, name, exchange));
        }
        if (!(body instanceof Record)) return false;
        for (java.lang.reflect.RecordComponent component : body.getClass().getRecordComponents()) {
            Class<?> type = component.getType();
            if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
            try {
                if (givesAway(component.getAccessor().invoke(body), name, exchange)) return true;
            } catch (ReflectiveOperationException ignored) {
                return true;
            }
        }
        return false;
    }

    private static boolean respondsOn(Object expression, String name) {
        return expression instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && HTTP_RESPONSES.contains(member.member()) && isName(member.receiver(), name);
    }

    private static boolean isName(Object expression, String name) {
        return expression instanceof Ast.NameExpr reference && reference.name().equals(name);
    }

    /**
     * Methods whose receiver has no written mode and whose body writes the object:
     * directly, through an object it holds, or by calling a method that does.
     * The body check then runs with a writable self, so a write missed here is
     * rejected there and never accepted as a read.
     */
    private Set<Ast.MethodDecl> receiverWriters;

    /** The defining unit's answer for methods of imported classes. */
    private final Set<Ast.MethodDecl> importedWriters =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private boolean writesReceiver(Ast.MethodDecl method) {
        if (receiverWriters == null) computeReceiverWriters();
        return receiverWriters.contains(method);
    }

    /** Whether a call of {@code method} can write its object, also through an override that this file declares. */
    private boolean mayWriteReceiver(Ast.ClassDecl owner, Ast.MethodDecl method) {
        if (declaresWritableReceiver(method) || writesReceiver(method)) return true;
        return checkedProgram.modules().stream().flatMap(module -> module.declarations().stream())
                .anyMatch(declaration -> declaration instanceof Ast.ClassDecl derived && derived != owner
                        && ancestorsOf(derived).contains(owner)
                        && derived.methods().stream().anyMatch(override -> overrides(override, method)
                                && (declaresWritableReceiver(override) || writesReceiver(override))));
    }

    public static boolean declaresWritableReceiver(Ast.MethodDecl method) {
        return AnnotationExpander.isGeneratedFromJsonSetter(method) || method.explicitReceiverType() != null
                && method.explicitReceiverType().isBorrow() && method.explicitReceiverType().mutableBorrow();
    }

    private static boolean overrides(Ast.MethodDecl method, Ast.MethodDecl base) {
        return !method.isStatic() && !base.isStatic() && method.name().equals(base.name())
                && method.parameters().size() == base.parameters().size();
    }

    /**
     * Several HTTP dispatches share one object, and an inherited `(self)` promises
     * callers not to write. Neither gains a writable self from an indirect write.
     */
    private boolean staysReadonly(Ast.ClassDecl klass, Ast.MethodDecl method) {
        return TypeChecker.isHttpDispatchMethod(method) || readonlySlotOwner(klass, method) != null;
    }

    /** The base class that declares the slot of {@code method} read-only, or null (atto-spec chapter 27). */
    private Ast.ClassDecl readonlySlotOwner(Ast.ClassDecl klass, Ast.MethodDecl method) {
        for (Ast.ClassDecl base : ancestorsOf(klass)) {
            for (Ast.MethodDecl inherited : base.methods()) {
                if (overrides(method, inherited) && inherited.visibility() != Ast.Visibility.PRIVATE
                        && declaresReadonlyReceiver(inherited)) return base;
            }
        }
        return null;
    }

    /** Interfaces imported by name. Only their receiver modes are used here. */
    private final Map<String, Ast.InterfaceDecl> importedInterfaces = new HashMap<>();

    private Ast.InterfaceDecl receiverInterface(String name) {
        Ast.InterfaceDecl local = findInterface(name);
        return local != null ? local : importedInterfaces.get(name);
    }

    /** An implementation must agree with its interface on whether the method writes (atto-spec chapter 27). */
    private void checkInterfaceReceivers(Ast.ClassDecl klass) {
        if (klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract()) return;
        List<Ast.TypeRef> pending = new ArrayList<>(klass.interfaces());
        for (Ast.ClassDecl base : ancestorsOf(klass)) pending.addAll(base.interfaces());
        Set<Ast.InterfaceDecl> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        while (!pending.isEmpty()) {
            Ast.InterfaceDecl iface = receiverInterface(pending.removeLast().name());
            if (iface == null || iface.moduleContract() || !seen.add(iface)) continue;
            pending.addAll(iface.parents());
            for (Ast.InterfaceMember member : iface.members()) {
                if (!(member instanceof Ast.InterfaceFunctionDecl slot)) continue;
                Ast.MethodDecl method = findInstanceMethod(
                        klass, slot.name(), slot.parameters().size(), new LinkedHashSet<>());
                if (method == null || method.isAbstract()) continue; // TypeChecker reports a missing one
                boolean writes = declaresWritableReceiver(method) || writesReceiver(method);
                if (writes == slot.mutableReceiver()) continue;
                String name = "method '" + klass.name() + "." + method.name() + "'";
                String required = "interface method '" + iface.name() + "." + slot.name() + "'";
                throw error(E_MUTABILITY, writes
                        ? name + " writes its object, but " + required + " is read-only; declare that with (mut self)"
                        : name + " only reads its object, but " + required
                                + " is declared with (mut self); declare the method with (mut self) too");
            }
        }
    }

    /** The interface method that a call through {@code type} selects, or null. */
    private Ast.InterfaceFunctionDecl interfaceMethod(
            Ast.TypeRef type, String name, int arity, Set<Ast.InterfaceDecl> seen) {
        Ast.InterfaceDecl iface = type == null ? null : receiverInterface(type.name());
        if (iface == null || iface.moduleContract() || !seen.add(iface)) return null;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl slot && slot.name().equals(name)
                    && slot.parameters().size() == arity) return slot;
        }
        for (Ast.TypeRef parent : iface.parents()) {
            Ast.InterfaceFunctionDecl slot = interfaceMethod(parent, name, arity, seen);
            if (slot != null) return slot;
        }
        return null;
    }

    private static boolean declaresReadonlyReceiver(Ast.MethodDecl method) {
        Ast.TypeRef receiver = method.explicitReceiverType();
        return receiver != null ? !receiver.isBorrow() || !receiver.mutableBorrow()
                : method.annotations().stream().anyMatch(a -> a.name().equals("$ReadonlySelf"));
    }

    public static boolean infersReceiver(Ast.MethodDecl method) {
        return !method.isStatic() && !method.isAbstract() && method.explicitReceiverType() == null
                && method.annotations().stream().noneMatch(a -> a.name().equals("$ReadonlySelf"));
    }

    private void computeReceiverWriters() {
        receiverWriters = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        receiverWriters.addAll(importedWriters);
        Set<Ast.ClassDecl> known = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        known.addAll(classes.values());
        known.removeIf(klass -> klass.actorKind() != Ast.ActorKind.NONE);
        for (Ast.ClassDecl klass : known) {
            for (Ast.MethodDecl method : klass.methods()) {
                if (infersReceiver(method) && assignsSelfField(method.body())) receiverWriters.add(method);
            }
        }
        // Each body is read once; the answer then spreads to the callers.
        Map<Ast.MethodDecl, List<Ast.MethodDecl>> callers = new IdentityHashMap<>();
        java.util.ArrayDeque<Ast.MethodDecl> found = new java.util.ArrayDeque<>(receiverWriters);
        for (Ast.ClassDecl klass : known) {
            for (Ast.MethodDecl method : klass.methods()) {
                if (!infersReceiver(method) || receiverWriters.contains(method)
                        || staysReadonly(klass, method)) continue;
                Set<Ast.MethodDecl> called = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                if (mutatesThrough(method.body(), "self", klass, called)) {
                    receiverWriters.add(method);
                    found.add(method);
                } else {
                    for (Ast.MethodDecl target : called) {
                        callers.computeIfAbsent(target, ignored -> new ArrayList<>()).add(method);
                    }
                }
            }
        }
        // A call through a base class may run an override that writes the object.
        for (Ast.ClassDecl derived : known) {
            for (Ast.ClassDecl base : ancestorsOf(derived)) {
                for (Ast.MethodDecl inherited : base.methods()) {
                    if (inherited.isStatic() || inherited.explicitReceiverType() != null
                            || inherited.annotations().stream().anyMatch(a -> a.name().equals("$ReadonlySelf"))
                            || staysReadonly(base, inherited)) continue;
                    for (Ast.MethodDecl method : derived.methods()) {
                        if (!overrides(method, inherited)) continue;
                        if (!declaresWritableReceiver(method)) {
                            callers.computeIfAbsent(method, ignored -> new ArrayList<>()).add(inherited);
                        } else if (receiverWriters.add(inherited)) {
                            found.add(inherited);
                        }
                    }
                }
            }
        }
        while (!found.isEmpty()) {
            for (Ast.MethodDecl caller : callers.getOrDefault(found.remove(), List.of())) {
                if (receiverWriters.add(caller)) found.add(caller);
            }
        }
    }

    /** The static type of {@code name}, {@code name.f}, {@code name.f[i]}...; null when it is not known. */
    private Ast.TypeRef heldType(Ast.Expr place, String name, Ast.ClassDecl klass) {
        if (place instanceof Ast.IndexExpr index) {
            Ast.TypeRef list = heldType(index.receiver(), name, klass);
            return list != null && list.arguments().size() == 1 ? list.arguments().getFirst() : null;
        }
        if (!(place instanceof Ast.MemberExpr member)) return null;
        Ast.ClassDecl owner = heldClass(member.receiver(), name, klass);
        Ast.FieldDecl field = owner == null ? null : findField(owner, member.member(), new LinkedHashSet<>());
        if (field == null) return null;
        Ast.TypeRef type = field.type();
        if ((type == null || type.inferArguments() || type.name().equals("$infer$"))
                && field.initializer() instanceof Ast.NewExpr created) type = created.type();
        return type != null && type.isBorrow() ? type.borrowedTarget() : type;
    }

    private Ast.ClassDecl heldClass(Ast.Expr place, String name, Ast.ClassDecl klass) {
        if (isName(place, name)) return klass;
        Ast.TypeRef type = heldType(place, name, klass);
        return type == null ? null : findClass(type.name());
    }

    private Ast.MethodDecl findInstanceMethod(
            Ast.ClassDecl klass, String name, int arity, Set<Ast.ClassDecl> seen) {
        if (klass == null || !seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isStatic() && method.name().equals(name)
                    && method.parameters().size() == arity) return method;
        }
        for (Ast.TypeRef parent : klass.parents()) {
            Ast.MethodDecl found = findInstanceMethod(findClass(parent.name()), name, arity, seen);
            if (found != null) return found;
        }
        return null;
    }

    private static final Set<String> COLLECTION_WRITES =
            Set.of("add", "set", "push", "pop", "reserve", "sort", "sort_desc", "erase_swap", "insert", "remove_at", "$sort_rows");

    /** True when {@code call} writes what {@code name} holds; otherwise adds the method it calls on it. */
    private boolean callMutates(
            Ast.CallExpr call, String name, Ast.ClassDecl klass, Set<Ast.MethodDecl> called) {
        int arity = call.arguments().size();
        Ast.MethodDecl target = null;
        if (call.callee() instanceof Ast.MemberExpr member && rootedAt(member.receiver(), name)) {
            Ast.ClassDecl owner = heldClass(member.receiver(), name, klass);
            if (owner == null) {
                Ast.TypeRef type = heldType(member.receiver(), name, klass);
                Ast.InterfaceFunctionDecl slot =
                        interfaceMethod(type, member.member(), arity, new LinkedHashSet<>());
                if (slot != null) return slot.mutableReceiver();
                return type != null && COLLECTION_WRITES.contains(member.member())
                        && Set.of("Array", "List", "Vector").contains(type.name());
            }
            target = findInstanceMethod(owner, member.member(), arity, new LinkedHashSet<>());
        } else if (name.equals("self") && call.callee() instanceof Ast.NameExpr implicit) {
            target = findInstanceMethod(klass, implicit.name(), arity, new LinkedHashSet<>());
        }
        if (target != null) {
            if (declaresWritableReceiver(target) || writesReceiver(target)) return true;
            called.add(target);
        }
        if (!name.equals("self")) return false;
        // `f(borrow! self.x)` is an exclusive loan when f declares a `mut` formal.
        Ast.FunctionDecl fn = directCallee(call);
        List<Ast.Param> formals = fn != null ? fn.parameters() : target != null ? target.parameters() : null;
        List<Ast.Expr> arguments = formals == null ? DirectNamedCallV1.sourceArguments(call)
                : DirectNamedCallV1.parameterOrder(formals, call.arguments());
        if (arguments == null) return true;
        for (int i = 0; i < arity; i++) {
            if (!(arguments.get(i) instanceof Ast.RuntimeCallExpr loan) || !loan.operation().equals("borrow")
                    || loan.arguments().size() != 1 || !rootedAt(loan.arguments().getFirst(), name)) continue;
            Ast.Param formal = formals == null ? null : formals.get(i);
            if (formal != null && formal.type() != null && formal.type().isBorrow()
                    && formal.type().mutableBorrow()) return true;
        }
        return false;
    }

    /**
     * True when {@code node} writes through local {@code name} of class {@code klass}.
     * {@code called} receives the methods called on it that are not known to write.
     */
    private boolean mutatesThrough(
            Object node, String name, Ast.ClassDecl klass, Set<Ast.MethodDecl> called) {
        if (node instanceof Ast.AssignExpr assign && rootedAt(assign.target(), name)
                && !(assign.target() instanceof Ast.NameExpr)) return true;
        if (node instanceof Ast.UnaryExpr unary && unary.operator().equals("&mut")
                && rootedAt(unary.operand(), name)) return true;
        // A stored row is lent out of its array, so a writing loop needs the array for writing.
        if (node instanceof Ast.ForOfStmt loop && loop.mutableReferent() && rootedAt(loop.iterable(), name)) {
            Ast.TypeRef rows = heldType(loop.iterable(), name, klass);
            if (rows != null && invertedElement(rows) != null) return true;
        }
        if (node instanceof Ast.CallExpr call && callMutates(call, name, klass, called)) return true;
        // Closures over self are checked on their own (see assignsSelfField).
        if (node instanceof Ast.LambdaExpr && name.equals("self")) return false;
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) if (mutatesThrough(item, name, klass, called)) return true;
            return false;
        }
        if (node instanceof Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    if (mutatesThrough(component.getAccessor().invoke(record), name, klass, called)) return true;
                } catch (ReflectiveOperationException ignored) {
                    return true; // unknown shape: fail closed toward the exclusive loan
                }
            }
        }
        return false;
    }

    private static boolean rootedAt(Ast.Expr place, String name) {
        Ast.Expr current = place;
        while (true) {
            if (current instanceof Ast.NameExpr root) return root.name().equals(name);
            if (current instanceof Ast.MemberExpr member) current = member.receiver();
            else if (current instanceof Ast.IndexExpr index) current = index.receiver();
            else return false;
        }
    }
    private VarState stateForParam(Ast.Param param) {
        if (param.type().isBorrow() && param.mutable()) {
            throw error(E_MUTABILITY, "borrowed parameter '" + param.name()
                    + "' cannot rebind its loan; use 'borrow mut T name' for exclusive referent mutation");
        }
        if (param.structural() && param.mutable()) {
            throw error(E_MUTABILITY, "structural parameter '" + param.name()
                    + "' is a read-only borrowed view and cannot be declared mut");
        }
        ValueKind kind = param.structural() && !param.type().isBorrow()
                ? ValueKind.IMM_BORROW
                : kindOfType(param.type());
        boolean mutableOwner = param.structural() ? false : param.mutable();
        if (param.type().isBorrow() && param.type().mutableBorrow()) mutableOwner = false;
        if (param.receives() != null && !param.type().isBorrow()) {
            VarState received = new VarState(param.type(), param.receives().writes(), param.receives().rebinds(), kind, Origin.PARAM);
            received.readOnlyParameter = !param.receives().writes();
            return received;
        }
        VarState state = new VarState(param.type(), mutableOwner, kind, Origin.PARAM);
        state.readOnlyParameter = !mutableOwner && !(param.type().isBorrow() && param.type().mutableBorrow());
        state.lentFunction = param.type().isBorrow() && isImplicitBorrowParam(param)
                && isFunctionValueType(param.type().borrowedTarget());
        state.lentAcrossWaits = param.type().isBorrow() && lentAcrossWaits.contains(param);
        return state;
    }

    /** Each {@code take!} of a field that the next statement fills again, before anything can look at it. */
    private final Set<Ast.Expr> refilledFields = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private void noteRefilledField(Ast.Stmt taking, Ast.Stmt next) {
        if (taking instanceof Ast.BindingStmt binding
                && binding.initializer() instanceof Ast.RuntimeCallExpr take && take.operation().equals("take")
                && take.arguments().size() == 1 && take.arguments().getFirst() instanceof Ast.MemberExpr field
                && field.receiver() instanceof Ast.NameExpr owner && !owner.name().equals(binding.name())
                && next instanceof Ast.ExprStmt statement && statement.expression() instanceof Ast.AssignExpr refill
                && refill.target().equals(field) && cannotFail(refill.value())) {
            refilledFields.add(take);
        }
    }

    /**
     * A literal, None, a new empty array, a local that is given away, or a variant built from
     * these: making it runs no code that could stop or look.
     */
    private boolean cannotFail(Ast.Expr written) {
        Ast.Expr source = arrowOperand(written);
        Ast.Expr value = source == null ? written : source;
        return value instanceof Ast.LiteralExpr
                || value instanceof Ast.NameExpr none && none.name().equals("None")
                || value instanceof Ast.MemberExpr && nominalEnums.caseOrNull(value) != null
                || value instanceof Ast.CallExpr call && nominalEnums.caseOrNull(call.callee()) != null
                        && call.arguments().stream().allMatch(this::cannotFail)
                || value instanceof Ast.CallExpr sum && sum.callee() instanceof Ast.NameExpr variant
                        && Set.of("Some", "Ok", "Err").contains(variant.name()) && sum.arguments().size() == 1
                        && cannotFail(sum.arguments().getFirst())
                || value instanceof Ast.RuntimeCallExpr given && given.operation().equals("take")
                        && given.arguments().size() == 1 && given.arguments().getFirst() instanceof Ast.NameExpr
                || value instanceof Ast.NewExpr made && made.type().name().equals("Array")
                        && made.arguments().isEmpty() && classes.get("Array") == null
                || value instanceof Ast.ObjectExpr fields && fields.fields().stream()
                        .allMatch(field -> !field.spread() && cannotFail(field.value()));
    }

    /** What a {@code defer} of an open block uses. It runs when the block ends, so it must still be there. */
    private record DeferredUse(VarState owner, Set<String> fields) { }
    private final List<DeferredUse> deferredUses = new ArrayList<>();
    /** The local that {@code return} gives to the caller right now. */
    private VarState returnedOwner;

    private void keepForDefer(Ast.Expr deferred, Scope scope) {
        CaptureSet used = new CaptureSet();
        scanExpr(deferred, new HashSet<>(), scope, null, used, false);
        for (Capture capture : used.values.values()) {
            VarState owner = ownershipRoot(capture.source());
            if (owner.kind != ValueKind.MOVE_ONLY) continue;
            Set<String> fields = new HashSet<>();
            addUsedFields(deferred, capture.name(), owner == capture.source() ? classOfReceiver(
                    new Ast.NameExpr(capture.name()), scope) : null, fields);
            deferredUses.add(new DeferredUse(owner, fields.contains("*") || fields.isEmpty() ? ALL : Set.copyOf(fields)));
        }
    }

    /** The fields of the local {@code name} that {@code node} uses, or {@code *} if it may use all of it. */
    private void addUsedFields(Object node, String name, Ast.ClassDecl klass, Set<String> found) {
        switch (node) {
            case null -> { }
            case List<?> parts -> parts.forEach(part -> addUsedFields(part, name, klass, found));
            case Ast.MemberExpr field when field.receiver() instanceof Ast.NameExpr base && base.name().equals(name) ->
                    found.add(klass != null && findField(klass, field.member(), new LinkedHashSet<>()) != null
                            ? field.member() : "*");
            case Ast.MemberExpr other -> addUsedFields(other.receiver(), name, klass, found);
            case Record record -> {
                for (var component : record.getClass().getRecordComponents()) {
                    try {
                        addUsedFields(component.getAccessor().invoke(record), name, klass, found);
                    } catch (ReflectiveOperationException unreadable) {
                        found.add("*");
                    }
                }
            }
            // Some nodes hold the name of a local as text.
            case String text -> { if (text.equals(name)) found.add("*"); }
            case Map<?, ?> ignored -> found.add("*");
            default -> { }
        }
    }

    private void checkBlock(List<Ast.Stmt> body, Scope parent, Ast.TypeRef returnType) {
        int outerDefers = deferredUses.size();
        try {
            checkOpenBlock(body, parent, returnType);
        } finally {
            deferredUses.subList(outerDefers, deferredUses.size()).clear();
        }
    }

    private void checkOpenBlock(List<Ast.Stmt> body, Scope parent, Ast.TypeRef returnType) {
        Scope scope = new Scope(parent);
        int[] livenessFuel = {32_768};
        Ast.BindingStmt loanCandidate = null;
        VarState candidateState = null;
        scope.body = body;
        Ast.ExprStmt outerStatement = arrowStatement;
        endUnusedArrowLoans(scope, body);
        for (int i = 0; i < body.size(); i++) {
            Ast.Stmt stmt = body.get(i);
            // Only a statement of its own runs exactly once, in order.
            if (i + 1 < body.size()) noteRefilledField(stmt, body.get(i + 1));
            arrowStatement = stmt instanceof Ast.ExprStmt only
                    && only.expression() instanceof Ast.AssignExpr ? only : null;
            checkStatement(stmt, scope, returnType);
            endUnusedArrowLoans(scope, stmt);
            if (stmt instanceof Ast.BindingStmt binding) {
                releaseUnusedDirectLoan(binding, body, i + 1, scope, livenessFuel);
                // A contiguous sequence of checked, detached primitive reads
                // cannot retain a loan. Keep the exact binder identity across
                // the sequence; any unknown statement or binding ends it.
                if (loanCandidate != null && candidateState != null
                        && scope.locals.get(loanCandidate.name()) == candidateState
                        && isNonescapingScalarRead(binding, loanCandidate, scope)) {
                    releaseUnusedDirectLoan(loanCandidate, body, i + 1, scope, livenessFuel);
                    if (!candidateState.borrowLease || candidateState.moved) {
                        loanCandidate = null;
                        candidateState = null;
                    }
                } else {
                    loanCandidate = binding;
                    candidateState = scope.locals.get(binding.name());
                }
            } else {
                loanCandidate = null;
                candidateState = null;
            }
        }
        arrowStatement = outerStatement;
        scope.close(loanV3 != null && loanV3.active() ? loanV3 : null);
        if (!arrowBorrowers.isEmpty()) arrowBorrowers.removeAll(scope.locals.values());
    }

    /**
     * Bounded initial NLL slice: a newly created direct whole-owner loan or
     * shared scalar-field loan with no possible subsequent use cannot have escaped or been
     * transferred by its binder. This is not general last-use inference.
     * Unknown syntax, calls, control flow, closures and cleanup retain the
     * lexical lease. Never release a loan inherited from an outer scope.
     */
    private void releaseUnusedDirectLoan(Ast.BindingStmt binding, List<Ast.Stmt> body,
                                         int next, Scope scope, int[] fuel) {
        Ast.Expr operand;
        VarState bound = scope.locals.get(binding.name());
        boolean fieldView = bound != null && bound.inferredFieldView;
        if (fieldView && binding.initializer() instanceof Ast.CallExpr call) {
            if (call.callee() instanceof Ast.MemberExpr method && call.arguments().isEmpty()) {
                operand = method.receiver();
            } else if (call.callee() instanceof Ast.NameExpr name) {
                Ast.FunctionDecl fn = findFunction(name.name(), call.arguments().size());
                if (fn != null && fn.namedLifetimes() != null) {
                    // A retained origin need not be the first parameter.
                    operand = null;
                    for (Ast.Expr actual : DirectNamedCallV1.sourceArguments(call)) {
                        if (actual instanceof Ast.NameExpr local && scope.lookup(local.name()) == bound.borrowSource) {
                            operand = actual;
                            break;
                        }
                    }
                    if (operand == null) return;
                } else {
                    if (call.arguments().size() != 1) return;
                    operand = DirectNamedCallV1.sourceArguments(call).getFirst();
                    if (operand instanceof Ast.RuntimeCallExpr explicit) operand = explicit.arguments().getFirst();
                }
            } else return;
        } else if (binding.initializer() instanceof Ast.RuntimeCallExpr rt
                && rt.operation().equals("borrow") && rt.arguments().size() == 1) {
            operand = rt.arguments().getFirst();
        } else if (binding.initializer() instanceof Ast.UnaryExpr unary
                && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
            operand = unary.operand();
        } else return;
        // Only a single stable field on a named local owner is eligible.
        // No indexes, chains, computed receivers, or mutable field loans.
        boolean projected = operand instanceof Ast.MemberExpr;
        Ast.Expr base = projected ? ((Ast.MemberExpr) operand).receiver() : operand;
        if (!(base instanceof Ast.NameExpr name)) return;
        VarState loan = scope.locals.get(binding.name());
        VarState owner = scope.lookup(name.name());
        if (loan == null || owner == null || loan == owner
                || loan.origin != Origin.LOCAL || owner.origin != Origin.LOCAL
                || owner.kind != ValueKind.MOVE_ONLY || owner.aliasSource != null
                || loan.aliasSource != null || loan.borrowSource != owner || !loan.borrowLease
                || loan.moved || loan.rebindable
                || (loan.kind != ValueKind.IMM_BORROW && loan.kind != ValueKind.MUT_BORROW)) return;
        if (projected) {
            if (loan.kind != ValueKind.IMM_BORROW || !loan.type.isBorrow()) return;
            Ast.TypeRef target = loan.type.borrowedTarget();
            if (!target.arguments().isEmpty()
                    || !(target.name().equals("int") || target.name().equals("bool"))
                    || hasLocalTypeAliasNamed(target.name())
                    || findClass(target.name()) != null) return;
        }
        for (int i = next; i < body.size(); i++) {
            if (fieldView && fuel[0] > 0 && independentFieldViewCall(body.get(i), binding.name(), scope)) {
                --fuel[0];
                continue;
            }
            if (!loanAbsentFromStatement(body.get(i), binding.name(), fuel, 0)) return;
        }
        // The same lease is released exactly once: scope.close observes
        // borrowLease=false. Keep the binder's borrow provenance, and mark it
        // unusable, never convert it into an owner.
        if (loan.kind == ValueKind.MUT_BORROW) {
            if (!owner.mutableBorrowed) throw new IllegalStateException("missing exclusive loan");
            owner.mutableBorrowed = false;
        } else {
            if (owner.immutableBorrows <= 0) throw new IllegalStateException("missing shared loan");
            --owner.immutableBorrows;
        }
        loan.borrowLease = false;
        loan.setMoved(true);
        if (borrowReportLoanExpiries != null) {
            borrowReportLoanExpiries.put(binding, body.get(next - 1));
        }
        shadowEvent("END_BORROW", owner);
        if (loanV3 != null && loanV3.active()) loanV3.unsupported();
        if (borrowMirAudit != null) borrowMirAudit.unsupported("inferred loan expiry");
    }

    // The admitted read has already been checked by checkBinding. Require
    // an inferred, non-rebindable primitive value (no annotated owner,
    // alias, lease, callable or aggregate). The receiver must be exactly the
    // contiguous direct loan's binder. The original release helper checks
    // provenance and the entire remaining suffix before releasing.
    // An unshadowed, lexical module function cannot capture the caller's
    // local view. Its one explicit argument must be another named place.
    // Normal argument loan checking still runs when checking this statement.
    private boolean independentFieldViewCall(Ast.Stmt statement, String view, Scope scope) {
        if (!(statement instanceof Ast.ExprStmt stmt) || !(stmt.expression() instanceof Ast.CallExpr call)
                || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()
                || !(call.callee() instanceof Ast.NameExpr callee) || scope.lookup(callee.name()) != null
                || call.arguments().size() != 1
                || !(call.arguments().getFirst() instanceof Ast.RuntimeCallExpr loan)
                || !loan.operation().equals("borrow") || loan.arguments().size() != 1
                || !(loan.arguments().getFirst() instanceof Ast.NameExpr actual)
                || actual.name().equals(view) || scope.lookup(actual.name()) == null) return false;
        Ast.FunctionDecl fn = findFunction(callee.name(), 1);
        return fn != null && !fn.nonLexical() && !fn.async() && !fn.suspends() && !fn.generator()
                && fn.kind() == Ast.CallableKind.FNC && fn.actorKind() == Ast.ActorKind.NONE
                && fn.parameters().size() == 1 && fn.parameters().getFirst().type().isBorrow();
    }

    private boolean isNonescapingScalarRead(Ast.BindingStmt read,
                                            Ast.BindingStmt prior, Scope scope) {
        // Java val is const mut. A proven primitive COPY result has no
        // referent to alias, so its syntactic referent flag is irrelevant.
        // Keep the fixed-slot, provenance and primitive checks below.
        if (read.declaredType() != null || read.inferredTypeName() != null) return false;
        Ast.Expr receiver;
        boolean snapshot = false;
        if (read.initializer() instanceof Ast.MemberExpr field) {
            receiver = field.receiver();
        } else if (read.initializer() instanceof Ast.RuntimeCallExpr rt
                && rt.operation().equals("copy") && rt.arguments().size() == 1) {
            // A checked copy of a primitive loan produces detached data.
            // Do not infer through arbitrary calls or class copies.
            receiver = rt.arguments().getFirst();
            snapshot = true;
        } else return false;
        if (!(receiver instanceof Ast.NameExpr name) || !name.name().equals(prior.name())) return false;
        VarState result = scope.locals.get(read.name());
        VarState loan = scope.locals.get(prior.name());
        if (result == null || loan == null || result == loan
                || result.origin != Origin.LOCAL || result.moved || result.rebindable
                || result.kind != ValueKind.COPY || result.borrowSource != null
                || result.borrowLease || result.aliasSource != null
                || loan.moved || !loan.borrowLease
                || !isPrimitiveCopyType(result.type)) return false;
        if (snapshot && (!loan.type.isBorrow()
                || !result.type.equals(loan.type.borrowedTarget()))) return false;
        // Narrow to built-in integer and bool value reads; other primitive
        // or nominal kinds may require a distinct representation proof.
        return (result.type.name().equals("int") || result.type.name().equals("bool"))
                && !hasLocalTypeAliasNamed(result.type.name())
                && findClass(result.type.name()) == null;
    }

    private boolean loanAbsentFromStatement(Ast.Stmt stmt, String name,
                                                    int[] fuel, int depth) {
        if (depth > 64 || fuel[0] <= 0) return false;
        --fuel[0];
        if (stmt instanceof Ast.ReturnStmt ret)
            return loanAbsentFromExpression(ret.value(), name, fuel, depth + 1);
        if (stmt instanceof Ast.ExprStmt expr)
            return loanAbsentFromExpression(expr.expression(), name, fuel, depth + 1);
        if (stmt instanceof Ast.BindingStmt binding)
            return !binding.name().equals(name)
                    && loanAbsentFromExpression(binding.initializer(), name, fuel, depth + 1);
        // Deliberately do not infer through nested or unfamiliar statement
        // forms. In particular do not skip branch, loop or defer uses.
        return false;
    }

    private boolean loanAbsentFromExpression(Ast.Expr expr, String name,
                                                     int[] fuel, int depth) {
        if (depth > 64 || fuel[0] <= 0) return false;
        --fuel[0];
        if (expr == null || expr instanceof Ast.LiteralExpr) return true;
        if (expr instanceof Ast.NameExpr n) return !n.name().equals(name);
        // A plain await of an existing named capability introduces no lexical
        // reference to any other local. The direct-loan proof above already
        // excludes escape through the loan's creation and admitted scalar
        // reads. Check the capability name and keep scanning the full suffix;
        // the ordinary suspension checker still validates all live loans and
        // the awaited operand. Do not admit computed operands or adapters.
        if (expr instanceof Ast.AwaitExpr awaited && !awaited.coreAdapter()
                && awaited.expression() instanceof Ast.NameExpr) {
            return loanAbsentFromExpression(awaited.expression(), name, fuel, depth + 1);
        }
        // A compiler-resolved output site cannot access other lexical locals.
        // Its single owned String operand must itself pass the existing
        // bounded no-escape scan. Unknown or nested arbitrary calls still
        // keep the loan live.
        if (expr instanceof Ast.CallExpr call && typedParkingSites != null
                && typedParkingSites.contains(call) && call.arguments().size() == 1)
            return loanAbsentFromExpression(call.arguments().getFirst(), name, fuel, depth + 1);
        if (expr instanceof Ast.MemberExpr member)
            return loanAbsentFromExpression(member.receiver(), name, fuel, depth + 1);
        if (expr instanceof Ast.UnaryExpr unary)
            return loanAbsentFromExpression(unary.operand(), name, fuel, depth + 1);
        if (expr instanceof Ast.BinaryExpr binary)
            return loanAbsentFromExpression(binary.left(), name, fuel, depth + 1)
                    && loanAbsentFromExpression(binary.right(), name, fuel, depth + 1);
        if (expr instanceof Ast.AssignExpr assign)
            return loanAbsentFromExpression(assign.target(), name, fuel, depth + 1)
                    && loanAbsentFromExpression(assign.value(), name, fuel, depth + 1);
        if (expr instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("take")
                && runtime.arguments().size() == 1)
            return loanAbsentFromExpression(runtime.arguments().getFirst(), name, fuel, depth + 1);
        return false;
    }

    /** Trusted source-task backedges can hand off even without explicit await.
     * The runtime defers that handoff while a MutexGuard is live; untrusted
     * actors charge fuel without implicit carrier migration. What a for loop
     * lends to its body may stay lent: the loop holds the array in this task's
     * own frame, which no other task can reach. Named borrows may not.
     */
    private void checkLoopBlock(List<Ast.Stmt> body, Scope parent, Ast.TypeRef returnType) {
        boolean sourceTask = currentParkingCallable instanceof Ast.FunctionDecl fn
                && !fn.generator() && (fn.async() || fn.suspends());
        if (currentParkingCallable instanceof Ast.MethodDecl method
                && currentInstanceMethodOwner != null
                && currentInstanceMethodOwner.actorKind() != Ast.ActorKind.NONE
                && currentInstanceMethodOwner.actorKind() != Ast.ActorKind.UNTRUSTED
                && method.name().equals("receive")) {
            sourceTask = true;
        }
        if (sourceTask && stateGuardDepth == 0 && mutexCriticalSectionDepth == 0 && !parent.hasLiveMutexGuard()) {
            String violation = suspensionLoanViolation(parent, "implicitly cooperate at a loop backedge", true);
            if (violation != null) throw error(E_LOAN_SUSPEND, violation);
            shadowEvent("SUSPEND_SAFE", null);
        }
        loopDepth++;
        try {
            checkBlock(body, parent, returnType);
        } finally {
            loopDepth--;
        }
    }

    /** A body that always leaves does not come round again, so what it moved is settled at its jumps. */
    private void checkLoopBody(List<Ast.Stmt> body, Scope parent, Ast.TypeRef returnType) {
        Map<VarState, Set<String>> start = movedSnapshot(parent);
        checkLoopBlock(body, parent, returnType);
        if (!leaves(body)) return;
        for (Map.Entry<VarState, Set<String>> entry : start.entrySet()) {
            VarState owner = entry.getKey();
            if (!covers(entry.getValue(), owner.gone()) && !owner.taskResultTaken) owner.setGone(entry.getValue());
        }
    }

    private boolean discardingSelectReturn;

    private void checkStatement(Ast.Stmt stmt, Scope scope, Ast.TypeRef returnType) {
        checkStatement(stmt, scope, returnType, null);
    }

    /** How the last statement of each body of a try value is used, and what it gave. */
    private static final class TryValue {
        private final boolean consuming;
        private ValueInfo result;
        private TryValue(boolean consuming) { this.consuming = consuming; }
    }
    private final IdentityHashMap<Ast.ExprStmt, TryValue> tryValues = new IdentityHashMap<>();

    /** The same moves and loans as the statement; its last statements hand their values over. */
    private ValueInfo checkTryValue(Ast.TryExpr tried, Scope scope, boolean consuming) {
        TryValue value = new TryValue(consuming);
        List<Ast.ExprStmt> results = tried.results();
        results.forEach(result -> tryValues.put(result, value));
        int previousLoopDepth = loopDepth;
        loopDepth = 0;
        try {
            checkStatement(tried.attempt(), scope, Ast.TypeRef.simple("void"));
        } finally {
            loopDepth = previousLoopDepth;
            results.forEach(tryValues::remove);
        }
        return value.result;
    }

    // A static value select reuses statement registration, capture and branch
    // checks. Its arm values additionally publish an owned result.
    private void checkStatement(Ast.Stmt stmt, Scope scope, Ast.TypeRef returnType,
                                Ast.SelectExpr valueSelect) {
        if (borrowMirAudit != null
                && !(stmt instanceof Ast.ReturnStmt ret && ret.value() instanceof Ast.NameExpr)) {
            borrowMirAudit.unsupported("statement outside the linear parameter-return profile");
        }
        if (stmt != loopInRound && (stmt instanceof Ast.LoopStmt || stmt instanceof Ast.ForStmt
                || stmt instanceof Ast.DoWhileStmt || stmt instanceof Ast.ForOfStmt
                || stmt instanceof Ast.ForOfDestructureStmt)) {
            checkLoopRounds(stmt, scope, returnType);
            return;
        }
        loopInRound = null;
        if (stmt instanceof Ast.ExprStmt last && tryValues.get(last) instanceof TryValue into) {
            ValueInfo value = checkExpr(last.expression(), scope, into.consuming);
            requireOwnedDispatchResult(value, "try value");
            into.result = into.result == null ? value : joinOwnedDispatchResults(into.result, value);
            return;
        }
        if (stmt instanceof Ast.BindingStmt binding) {
            checkBinding(binding, scope);
            return;
        }
        if (stmt instanceof Ast.ExprStmt statement && statement.expression() instanceof Ast.AwaitExpr awaited
                && awaited.expression() instanceof Ast.CallExpr flowCall
                && flowCall.callee() instanceof Ast.MemberExpr member && member.member().equals("close")
                && member.receiver() instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            if (state != null && state.type.name().equals("$FlowSubscription")) {
                if (scope.locals.get(name.name()) != state || !flowCall.arguments().isEmpty())
                    throw error(E_LIFETIME, "Flow: close in the subscription binding scope");
                requireUsable(state, name.name(), false);
                move(state, name.name());
                return;
            }
        }
        if (stmt instanceof Ast.ExprStmt statement && statement.expression() instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr method && method.member().equals("close")
                && method.receiver() instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            if (state != null && state.linePlan) {
                if (scope.locals.get(name.name()) != state || !call.arguments().isEmpty()
                        || call.typeArgumentsPresent())
                    throw error(E_LIFETIME, "line selection plan: close in the plan's binding scope");
                requireUsable(state, name.name(), false);
                move(state, name.name());
                return;
            }
        }
        if (stmt instanceof Ast.DestructureStmt destructure) {
            // Immediate tuple unpacking does not store references in an owned
            // container. Give each resulting binding its own scoped borrow lease.
            if (destructure.kind() == Ast.DestructureKind.SEQUENCE
                    && destructure.initializer() instanceof Ast.TupleExpr tuple
                    && destructure.bindings().size() == tuple.elements().size()
                    && destructure.bindings().stream().noneMatch(Ast.DestructureBinding::rest)) {
                Map<String, VarState> unpacked = new LinkedHashMap<>();
                for (int i = 0; i < destructure.bindings().size(); i++) {
                    Ast.DestructureBinding binding = destructure.bindings().get(i);
                    if (binding.isDiscard()) {
                        checkExpr(tuple.elements().get(i), scope, true);
                    } else {
                        // Every initializer sees the original scope, including
                        // when an unpacked binding shadows an outer owner.
                        Scope elementScope = new Scope(scope);
                        checkBinding(new Ast.BindingStmt(binding.kind(), null, binding.name(),
                                tuple.elements().get(i), binding.mutableReferent()), elementScope);
                        if (unpacked.putIfAbsent(binding.name(), elementScope.lookup(binding.name())) != null) {
                            throw error(E_DUPLICATE, "duplicate tuple binding '" + binding.name() + "'");
                        }
                    }
                }
                unpacked.forEach(scope::define);
                return;
            }
            boolean scalarSnapshot = scalarArraySnapshotDestructure(destructure, scope);
            boolean copyOnlyRead = copyOnlyClassDestructure(destructure, scope);
            ValueInfo source = checkExpr(destructure.initializer(), scope, !scalarSnapshot && !copyOnlyRead);
            if (dev.oreslang.parser.Parser.isTuplePipePatternRoot(destructure.initializer())) {
                List<Ast.TypeRef> slots = staticPipelineTupleSlots(source.type);
                if (slots == null || slots.size() != destructure.bindings().size()
                        || slots.stream().anyMatch(t -> !t.equals(Ast.TypeRef.simple("int")) || !isPrimitiveCopyType(t))
                        || destructure.kind() != Ast.DestructureKind.SEQUENCE
                        || destructure.bindings().stream().anyMatch(b -> b.rest() || b.mutableReferent()
                                || (!b.isDiscard() && b.kind() != Ast.BindingKind.VAL)))
                    throw error(E_TUPLE_PATTERN, "exact flat int Copy tuple required");
            }
            if (scalarSnapshot && (source.type == null || source.type.isBorrow()
                    || !source.type.name().equals("Array") || source.type.arguments().size() != 1
                    || !isPrimitiveCopyType(source.type.arguments().getFirst())
                    || !isCopyType(source.type.arguments().getFirst()))) {
                throw error(E_BORROW, "scalar array destructure requires a proven Copy element type");
            }
            // Generic destructuring creates independent bindings without a
            // provenance-carrying scoped loan. The immediate tuple fast path
            // above individually checks lexical borrow bindings, but a
            // borrowed aggregate/loan-bearing wrapper cannot be unpacked
            // through this generic path until container lifetimes are modeled.
            if (isBorrowValue(source) || containsBorrowType(source.type)) {
                throw error(E_LIFETIME, "cannot destructure a borrowed aggregate without explicit lifetime provenance");
            }
            for (int i = 0; i < destructure.bindings().size(); i++) {
                Ast.DestructureBinding binding = destructure.bindings().get(i);
                if (binding.isDiscard()) continue;
                Ast.TypeRef bindingType = destructureBindingType(destructure, source.type, i, binding.name());
                ValueKind bindingKind = bindingType.name().equals("$infer$")
                        ? (source.kind == ValueKind.COPY ? ValueKind.COPY : ValueKind.MOVE_ONLY)
                        : kindOfType(bindingType);
                scope.define(binding.name(), new VarState(
                        bindingType,
                        binding.mutableReferent(),
                        binding.kind() == Ast.BindingKind.LET,
                        bindingKind,
                        Origin.LOCAL));
            }
            return;
        }
        if (stmt instanceof Ast.BlockStmt block) {
            if (block.localStreamTerminal()) checkExplicitSuspension(scope, "stream terminal");
            if (block.stateGuard()) stateGuardDepth++;
            try {
                checkBlock(block.body(), scope, returnType);
            } finally {
                if (block.stateGuard()) stateGuardDepth--;
            }
            return;
        }
        if (stmt instanceof Ast.UsingTelemetrySpanStmt span) {
            checkExpr(span.name(), scope, false);
            Scope local = new Scope(scope);
            local.define(span.binding(), new VarState(
                    Ast.TypeRef.simple("$TelemetrySpan"), false, false,
                    ValueKind.MOVE_ONLY, Origin.LOCAL));
            try {
                checkBlock(span.body(), local, returnType);
            } finally {
                local.close();
            }
            // Unlike a transport borrow, immutable trace identity is safe
            // across suspension. Other live loans still obey their own rules.
            return;
        }
        if (stmt instanceof Ast.TaskScopeStmt taskScope) {
            checkBlock(taskScope.body(), scope, returnType);
            // Structured scope exit is an implicit asynchronous wait for
            // physical child quiescence. Until exact scoped READ proof is
            // attached to a capture, every ordinary borrow/guard must end
            // before this hidden suspension boundary.
            checkExplicitSuspension(scope, "task scope exit");
            return;
        }
        if (stmt instanceof Ast.BreakStmt) {
            requireLinePlanExitSafe(scope, false);
            if (loopDepth == 0) throw error(E_SYNTAX, "'break' may only appear inside loop or for");
            endUnusedArrowLoans(scope, stmt);
            recordLoopJump(true);
            if (!arrowLoops.isEmpty()) arrowLoops.peek().jump(stateSnapshot(scope), true);
            return;
        }
        if (stmt instanceof Ast.ContinueStmt) {
            requireLinePlanExitSafe(scope, false);
            if (loopDepth == 0) throw error(E_SYNTAX, "'continue' may only appear inside loop or for");
            endUnusedArrowLoans(scope, stmt);
            recordLoopJump(false);
            if (!arrowLoops.isEmpty()) arrowLoops.peek().jump(stateSnapshot(scope), false);
            return;
        }
        if (stmt instanceof Ast.ReturnStmt ret) {
            requireLinePlanExitSafe(scope, true);
            if (discardingSelectReturn) {
                // The returned expression is evaluated as a side effect only.
                // It never escapes the selected arm or its actor's heap.
                if (ret.value() != null) checkExpr(ret.value(), scope, false);
                return;
            }
            if (ret.value() != null) {
                if (mutexCriticalSectionDepth > 0) {
                    throw error(E_GUARD, "with_lock/recover critical-section callbacks cannot return a value");
                }
                if (ret.value() instanceof Ast.UnaryExpr unary && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
                    VarState owner = borrowOwner(unary.operand(), scope);
                    if (owner.origin == Origin.LOCAL) {
                        throw error(E_LIFETIME, "cannot return a borrow of local value '" + owner.debugName + "'; borrowed value would outlive its owner");
                    }
                    if (isActorConfinedBorrow(owner)) {
                        throw error(E_ACTOR_LOAN_ESCAPE, "actor self cannot escape its mailbox turn as a returned borrow");
                    }
                }
                if (borrowMirAudit != null && ret.value() instanceof Ast.NameExpr named
                        && scope.lookup(named.name()) == null) {
                    borrowMirAudit.unsupported("return refers to an untracked global or module");
                }
                if (returnType != null && returnType.name().equals("Map")
                        && returnType.arguments().size() == 2
                        && ret.value() instanceof Ast.NameExpr) {
                    throw error(E_MOVE_UNPROVEN, "returning a named affine Map<K,V> requires explicit rt take");
                }
                if (!nominalEnums.enums().isEmpty()) markReturned(ret.value());
                // The caller gets the object only after the defers ran, so they may still use it.
                Ast.Expr given = isTake(ret.value()) ? ((Ast.RuntimeCallExpr) ret.value()).arguments().getFirst() : ret.value();
                VarState result = given instanceof Ast.NameExpr named ? scope.lookup(named.name()) : null;
                returnedOwner = result == null ? null : ownershipRoot(result);
                ValueInfo returned;
                try {
                    returned = checkExpr(ret.value(), scope, true);
                } finally {
                    returnedOwner = null;
                }
                if (containsMutexGuardType(returned.type)) {
                    throw error(E_LIFETIME, "MutexGuard values are lexical and cannot be returned from a function/routine");
                }
                // A direct return of an incoming loan has a separately checked
                // provenance rule. An owned wrapper containing a loan does not.
                if (returned.type != null && !returned.type.isBorrow()
                        && containsBorrowType(returned.type)) {
                    throw error(E_LIFETIME, "cannot return a nested borrowed reference without an explicit container lifetime");
                }
                // A receiver-polymorphic self result has been checked for
                // exact identity. It never creates an owned nominal value.
                if (isBorrowValue(returned) && returnType != null && !returnType.isBorrow()
                        && returned.borrowSource != null && isIncomingBorrow(ownershipRoot(returned.borrowSource))
                        && !(givesBackReceiver(returnType)
                            && ownershipRoot(returned.borrowSource) == scope.lookup("self"))) {
                    throw error(E_BORROW, "cannot return an incoming loan as an owned result");
                }
                validateReturnedBorrow(ret.value(), returned);
                if (loanV3 != null && loanV3.active()) {
                    if (ret.value() instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr named) {
                        VarState receiver = scope.lookup(named.name());
                        VarState root = receiver == null ? null : receiver.borrowSource == null ? receiver : receiver.borrowSource;
                        Ast.ClassDecl klass = root == null || root.type == null ? null : findClass(root.type.name());
                        // Admit only a direct, resolved nominal int/bool field returning detached Copy data.
                        if (root == null || root.origin != Origin.PARAM || root.kind != ValueKind.MOVE_ONLY
                                || root.aliasSource != null || receiver.aliasSource != null || root.moved || receiver.moved
                                || klass == null || root.type.isBorrow() || !root.type.arguments().isEmpty()
                                || findFieldTarget(klass, root.type, member.member(), new LinkedHashSet<>()) == null
                                || returned.kind != ValueKind.COPY || returned.borrowSource != null
                                || returned.type == null || returned.type.isBorrow()
                                || !returned.type.arguments().isEmpty()
                                || !(returned.type.name().equals("int") || returned.type.name().equals("bool"))
                                || hasLocalTypeAliasNamed(returned.type.name()) || findClass(returned.type.name()) != null) {
                            loanV3.unsupported();
                        } else if (receiver == root) {
                            if (root.mutableBorrowed) loanV3.unsupported();
                            else loanV3.selectedField(root, null);
                        } else if (!receiver.borrowLease
                                || receiver.kind != ValueKind.IMM_BORROW && receiver.kind != ValueKind.MUT_BORROW
                                || (receiver.kind == ValueKind.MUT_BORROW ? !root.mutableBorrowed : root.immutableBorrows <= 0 || root.mutableBorrowed)) {
                            loanV3.unsupported();
                        } else loanV3.selectedField(root, receiver);
                    } else {
                        VarState root = ret.value() instanceof Ast.NameExpr named ? scope.lookup(named.name()) : null;
                        if (root == null || root.origin != Origin.PARAM || root.kind != ValueKind.COPY
                                || root.aliasSource != null || returned.kind != ValueKind.COPY) loanV3.unsupported();
                        else loanV3.selected(root);
                    }
                }
            }
            if (borrowMirAudit != null) {
                borrowMirAudit.returned();
            }
            return;
        }
        if (stmt instanceof Ast.YieldStmt yielded) {
            if (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard()) {
                throw error(E_LOAN_SUSPEND, "cannot yield while holding a MutexGuard; release the guard before suspension");
            }
            if (scope.hasLiveBorrow() || scope.visibleStates().stream().anyMatch(
                    state -> !state.moved && containsBorrowType(state.type))) {
                throw error(E_LOAN_SUSPEND, yielded.delegated()
                        ? "cannot yield while a borrow is live; borrowed iterables or borrowed yield* elements cannot cross a generator suspension boundary"
                        : "cannot yield while a borrow is live; suspended generator frames currently require owned locals");
            }
            ValueInfo value = checkExpr(yielded.value(), scope, true);
            Ast.TypeRef exposed = yielded.delegated()
                    ? iterableElementType(value.type, currentAsyncGenerator)
                    : value.type;
            // The pre-yield scope check above only sees borrows that already
            // existed before evaluating the yield expression. The expression
            // itself can create a fresh borrow (for example, yield &local) or
            // delegate an Iterator<&T>. Neither may escape into the suspended
            // activation/consumer boundary without explicit lifetime support;
            // nested borrows inside owned containers are rejected the same way.
            if (isBorrowValue(value) || (exposed != null && exposed.isBorrow())
                    || containsBorrowType(value.type)
                    || (exposed != null && containsBorrowType(exposed))) {
                throw error(E_LOAN_SUSPEND, yielded.delegated()
                        ? "borrowed iterables or borrowed yield* elements cannot cross a generator suspension boundary"
                        : "borrowed references cannot be yielded from a generator; yield owned/shared data instead");
            }
            if (containsMutexGuardType(exposed)) {
                throw error(E_LOAN_SUSPEND, yielded.delegated()
                        ? "MutexGuard values cannot cross a yield* delegation boundary"
                        : "MutexGuard values cannot be yielded from a generator");
            }
            return;
        }
        if (stmt instanceof Ast.ExprStmt expression) {
            Ast.Expr previousDiscard = discardedExpression;
            discardedExpression = expression.expression();
            ValueInfo value;
            try {
                value = checkExpr(expression.expression(), scope, false);
            } finally {
                discardedExpression = previousDiscard;
            }
            if (containsMutexGuardType(value.type)) {
                throw error(E_GUARD, "guard-bearing values cannot be discarded; bind the result with val and release/await it");
            }
            if (isTryWriteResult(value.type)) {
                throw error(E_UNSUPPORTED, "try writech result cannot be discarded: Full/Closed must preserve the rejected owned payload; bind and match the result");
            }
            return;
        }
        if (stmt instanceof Ast.DeferStmt defer) {
            Ast.CallExpr factory = defer.boundFactory();
            if (factory != null) {
                Ast.LambdaExpr outer = (Ast.LambdaExpr) factory.callee();
                if (!collectCaptures(outer, scope, null).values.isEmpty()) {
                    throw error(E_LIFETIME,
                            "defer factory may capture only its explicit scalar parameters");
                }
                // Do not reinterpret a factory as a deferred borrow. Its
                // arguments are evaluated once using the normal call rules.
                ValueInfo produced = checkExpr(factory, scope, false);
                if (isBorrowValue(produced) || containsMutexGuardType(produced.type)) {
                    throw error(E_LIFETIME, "defer factory cannot retain a borrow or guard");
                }
                return;
            }
            // A deferred lambda is executed synchronously at this lexical
            // scope's exit. Its captures must remain owned by the caller
            // until cleanup, rather than being moved into an escaping closure.
            ValueInfo value = defer.expression() instanceof Ast.LambdaExpr lambda
                    ? checkLambda(lambda, scope, null, false, true)
                    : checkExpr(defer.expression(), scope, false);
            if (containsMutexGuardType(value.type)) {
                throw error(E_GUARD, "defer cannot produce a guard-bearing value");
            }
            keepForDefer(defer.expression(), scope);
            return;
        }
        if (stmt instanceof Ast.IfStmt conditional) {
            boolean trackFixed = initializingClass != null && constructorFixedFieldWrites != null;
            Set<String> entryFixed = trackFixed ? new HashSet<>(constructorFixedFieldWrites) : null;
            Set<String> joinedFixed = trackFixed ? new HashSet<>(entryFixed) : null;
            Map<VarState, StateSnapshot> base = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            Map<VarState, StateSnapshot> falsePath = base;

            for (Ast.IfBranch branch : conditional.branches()) {
                restoreState(falsePath);
                if (trackFixed) constructorFixedFieldWrites = new HashSet<>(entryFixed);
                Scope conditionScope = new Scope(scope);
                checkExpr(branch.condition(), conditionScope, false);
                Map<VarState, StateSnapshot> afterCondition = stateSnapshot(scope);
                Map<VarState, StateSnapshot> nextFalsePath = new IdentityHashMap<>();
                // The condition ran on both paths; local loans expire on the false
                // edge, but moves persist into the following elif/else.
                for (VarState state : falsePath.keySet()) {
                    StateSnapshot previous = falsePath.get(state);
                    nextFalsePath.put(state, new StateSnapshot(afterCondition.get(state).gone(),
                            previous.immutableBorrows(), previous.mutableBorrowed(), afterCondition.get(state).taskResultTaken(),
                            previous.arrow()));
                }
                Scope branchScope = new Scope(conditionScope);
                defineConditionAliases(branch.condition(), branchScope, conditionScope);
                if (trackFixed && !constructorFixedFieldWrites.equals(entryFixed)) {
                    throw error(E_MUTABILITY, "fixed constructor field initialization in an if condition is not supported");
                }
                checkBlock(branch.body(), branchScope, returnType);
                if (trackFixed) joinedFixed.addAll(constructorFixedFieldWrites);
                branchScope.close();
                conditionScope.close();
                // An arm that leaves does not reach the code after the if. A
                // break or continue has recorded its own state for the loop.
                if (!leaves(branch.body())) exits.add(stateSnapshot(scope));
                falsePath = nextFalsePath;
            }

            restoreState(falsePath);
            if (trackFixed) constructorFixedFieldWrites = new HashSet<>(entryFixed);
            if (!conditional.elseBody().isEmpty()) {
                checkBlock(conditional.elseBody(), scope, returnType);
                if (!leaves(conditional.elseBody())) exits.add(stateSnapshot(scope));
            } else {
                exits.add(falsePath); // condition may be false with no else
            }

            if (trackFixed) {
                joinedFixed.addAll(constructorFixedFieldWrites);
                constructorFixedFieldWrites = joinedFixed;
            }
            mergeBranchState(base, exits);
            return;
        }
        if (stmt instanceof Ast.MatchStmt matched) {
            // Recoverable immediate write results are affine. Destructuring
            // consumes the result once; each selected arm independently owns
            // its extracted payload. It must never retain an alias to the
            // consumed wrapper or allow a second match/use of that wrapper.
            Ast.TypeRef scrutineeType = syntacticType(matched.subject(), scope);
            boolean recoverableWrite = isTryWriteResult(scrutineeType);
            if (recoverableWrite && matched.arms().stream().anyMatch(a -> a.guard() != null)) {
                throw error(E_UNSUPPORTED, "TryWriteResult match guards are not supported until guarded ownership rollback is proven");
            }
            if (isTake(matched.subject())) takenSubjects.add(matched.subject());
            ValueInfo subject = checkExpr(matched.subject(), scope, recoverableWrite);
            VarState source = recoverableWrite ? null
                    : matchedOwner(matched.subject(), subject.type, scope);
            VarState requestMail = directRequestMail(matched.subject(), scope);
            Map<VarState, StateSnapshot> base = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            Map<VarState, StateSnapshot> nextArm = base;
            for (Ast.MatchArm arm : matched.arms()) {
                // A failed pattern skips the guard, but a matching pattern
                // with a false guard has still evaluated every guard effect.
                // Later arms must conservatively inherit either false path.
                restoreState(nextArm);
                Scope armScope = new Scope(scope);
                boolean lends = false;
                if (requestMail != null) {
                    if (!(arm.pattern() instanceof Ast.TypePattern typed) || typed.type().isComplement()
                            || typed.binding() == null || arm.guard() != null)
                        throw error(E_BORROW, "typed request: use unguarded nominal readonly request arms");
                    beginPersistentBorrow(requestMail, false);
                    // The receive keeps its mail for as long as it runs, so it may wait in the arm.
                    ownershipRoot(requestMail).waitingBorrows++;
                    VarState view = new VarState(loanType(typed.type(), false), false, ValueKind.IMM_BORROW, Origin.LOCAL);
                    view.borrowSource = ownershipRoot(requestMail);
                    view.borrowLease = true;
                    view.waitsInLambda = lambdaBodyDepth;
                    armScope.define(typed.binding(), view);
                } else lends = openArm(arm.pattern(), matched.subject(), subject.type, source, armScope);
                Map<VarState, StateSnapshot> afterGuard = nextArm;
                try {
                    if (arm.guard() != null) {
                        checkGuard(arm.guard(), armScope);
                        afterGuard = stateSnapshot(scope);
                    }
                    checkBlock(arm.body(), armScope, returnType);
                } finally {
                    if (lends) lentPlaces.removeLast();
                }
                armScope.close();
                if (requestMail != null) ownershipRoot(requestMail).waitingBorrows--;
                if (!leaves(arm.body())) exits.add(stateSnapshot(scope));
                if (arm.guard() != null) {
                    nextArm = joinGuardFalsePathMoves(nextArm, afterGuard);
                }
            }
            if (!alwaysMatches(matched.arms().stream().filter(arm -> arm.guard() == null).map(Ast.MatchArm::pattern).toList()))
                exits.add(nextArm); // no arm may match
            mergeBranchState(base, exits);
            return;
        }
        if (stmt instanceof Ast.SwitchStmt switched) {
            checkExpr(switched.subject(), scope, false);
            Map<VarState, StateSnapshot> entry = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            for (Ast.SwitchCase arm : switched.cases()) {
                restoreState(entry);
                for (Ast.Expr constant : arm.constants()) checkExpr(constant, scope, false);
                checkBlock(arm.body(), scope, returnType);
                if (!definitelyReturns(arm.body())) exits.add(stateSnapshot(scope));
            }
            restoreState(entry);
            checkBlock(switched.defaultBody(), scope, returnType);
            if (switched.defaultBody().isEmpty() || !definitelyReturns(switched.defaultBody())) {
                exits.add(stateSnapshot(scope));
            }
            // Missing/default-empty cases retain the original owner state.
            // Moving in any case poisons post-switch use, but not other cases.
            mergeBranchState(entry, exits);
            return;
        }
        if (stmt instanceof Ast.TryStmt attempted) {
            Map<VarState, StateSnapshot> entry = stateSnapshot(scope);
            // Catch can run after any throwing operation, including one after
            // a move in a nested branch or in an expression. Tracking moves
            // directly is safer than looking only at the try's final state.
            Map<VarState, Set<String>> movedDuringTry = new IdentityHashMap<>();
            tryMoveObservers.add(movedDuringTry);
            // A jump out of a try with a finally leaves only after that finally.
            ArrowLoop loop = attempted.finallyBody().isEmpty() ? null : arrowLoops.peek();
            List<Map<VarState, StateSnapshot>> outerBreaks = loop == null ? null : loop.breaks;
            List<Map<VarState, StateSnapshot>> outerContinues = loop == null ? null : loop.continues;
            if (loop != null) {
                loop.breaks = new ArrayList<>();
                loop.continues = new ArrayList<>();
            }
            Map<VarState, Set<VarState>> lentDuringTry = new IdentityHashMap<>();
            tryArrowObservers.add(lentDuringTry);
            Set<VarState> taskResultsDuringTry = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            tryTaskResultObservers.add(taskResultsDuringTry);
            try {
                checkBlock(attempted.body(), scope, returnType);
            } finally {
                tryMoveObservers.removeLast();
                tryTaskResultObservers.removeLast();
            }
            Map<VarState, StateSnapshot> normal = stateSnapshot(scope);
            restoreState(entry);
            movedDuringTry.forEach((owner, gone) -> {
                if (entry.containsKey(owner)) owner.setGone(union(owner.gone(), gone));
            });
            for (VarState result : taskResultsDuringTry) {
                if (entry.containsKey(result)) result.taskResultTaken = true;
            }
            addObservedArrows(lentDuringTry, entry, ArrowFlow.THROWN, attempted);
            Scope caught = new Scope(scope);
            if (attempted.hasCatch()) {
                caught.define(attempted.errorName(), new VarState(Ast.TypeRef.inferred(), false, ValueKind.MOVE_ONLY, Origin.LOCAL));
            }
            // Moves of the catch go to the same set: finally runs after them too.
            tryMoveObservers.add(movedDuringTry);
            try {
                checkBlock(attempted.catchBody(), caught, returnType);
            } finally {
                tryMoveObservers.removeLast();
                tryArrowObservers.removeLast();
            }
            caught.close();
            Map<VarState, StateSnapshot> exceptional = stateSnapshot(scope);
            // Finally sees both the ordinary and exceptional predecessor, also
            // one that leaves. Without finally, a block that always leaves
            // does not reach the code after the try.
            boolean all = !attempted.finallyBody().isEmpty() || !attempted.hasCatch();
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            if (all || !leaves(attempted.body())) exits.add(normal);
            if (all || !leaves(attempted.catchBody())) exits.add(exceptional);
            mergeBranchState(entry, exits);
            if (!attempted.finallyBody().isEmpty()) {
                addObservedArrows(lentDuringTry, entry, ArrowFlow.FINALLY, attempted);
                checkFinally(attempted.finallyBody(), movedDuringTry, entry, scope, returnType);
                if (loop != null) {
                    List<Map<VarState, StateSnapshot>> brokeHere = loop.breaks;
                    List<Map<VarState, StateSnapshot>> continuedHere = loop.continues;
                    loop.breaks = outerBreaks;
                    loop.continues = outerContinues;
                    if (!brokeHere.isEmpty()) loop.jump(afterFinally(brokeHere, scope, attempted), true);
                    if (!continuedHere.isEmpty()) loop.jump(afterFinally(continuedHere, scope, attempted), false);
                }
            }
            return;
        }
        if (stmt instanceof Ast.SelectStmt selected) {
            if (selected.mode() == Ast.WaitMode.BLOCKING
                    && selected.arms().stream().noneMatch(arm ->
                            arm.operation() == Ast.ChannelOperation.DEFAULT)) {
                // Without a default arm, the mailbox lane can yield while
                // waiting for a winner. A default arm makes the selection
                // immediately decidable, so no borrow-suspension ban is needed.
                checkExplicitSuspension(scope, "select");
            } else if (selected.mode() == Ast.WaitMode.NONBLOCKING
                    && (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard())) {
                // An armed callback can re-enter the same actor on a later turn.
                throw error(E_LOAN_SUSPEND, "cannot arm nb select while holding a MutexGuard");
            }

            // Case operands are evaluated once when the selection is armed.
            // Public Channel/SelectSet capabilities are execution-domain local
            // in the current model, so channel references are borrowed for the
            // registration lifetime and cannot cross an actor boundary. This
            // prevents writech from becoming an implicit shared-memory escape
            // hatch while preserving ordinary actor-local channel use.
            List<Ast.TypeRef> elementTypes = new ArrayList<>(selected.arms().size());
            for (Ast.SelectArm arm : selected.arms()) {
                if (arm.operation() == Ast.ChannelOperation.DEFAULT) {
                    elementTypes.add(Ast.TypeRef.inferred());
                    continue;
                }
                ValueInfo source = checkExpr(arm.channel(), scope, false);
                if (selected.mode() != Ast.WaitMode.IMMEDIATE) {
                    rejectRetainedOperandLoan(source, arm.operation() == Ast.ChannelOperation.AWAIT
                            ? "borrowed Future operand" : "borrowed channel operand");
                }
                Ast.TypeRef element;
                if (arm.operation() == Ast.ChannelOperation.AWAIT) {
                    if (!source.type.name().equals("Future")
                            || source.type.arguments().size() != 1) {
                        throw error(E_TYPE, "select await requires Future<T> inside this actor domain");
                    }
                    element = source.type.arguments().getFirst();
                } else {
                    element = arm.operation() == Ast.ChannelOperation.READ
                            ? readElement(arm.channel(), source.type, scope) : channelElementType(source.type);
                }
                // Ownership must follow the actual event's source type, not
                // the user's annotation. TypeChecker validates assignability,
                // but an ownership-only pass must not let a forged/widened
                // bindingType erase borrow, MutexGuard, or move-only semantics.
                // Treat the annotation as a naming/typechecking constraint;
                // never as proof that the source value is copyable.
                elementTypes.add(element);
                if (arm.operation() == Ast.ChannelOperation.WRITE) {
                    // Legacy candidate evaluation is not a selected-only
                    // ownership reservation. Until the runtime supports that
                    // distinction, do not move a live outer owner while arming
                    // a write, even through an explicit take or nested call.
                    ValueInfo payload = checkSelectWriteWithoutOuterMove(
                            arm.value(), scope,
                            selected.mode() == Ast.WaitMode.NONBLOCKING);
                    if (containsMutexGuardType(payload.type)) {
                        throw error(E_ACTOR_LOAN_ESCAPE, "writech cannot transport MutexGuard");
                    }
                    if (isBorrowValue(payload)) {
                        throw error(E_ACTOR_LOAN_ESCAPE, "writech cannot transport a borrowed reference; channel payloads must own/copy/share their data");
                    }
                }
            }

            List<CaptureSet> deferredArmCaptures = List.of();
            if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                deferredArmCaptures =
                        prepareDeferredSelectCaptures(selected, scope);
            }

            Map<VarState, StateSnapshot> base = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            boolean hasDefault = false;

            for (int i = 0; i < selected.arms().size(); i++) {
                Ast.SelectArm arm = selected.arms().get(i);
                restoreState(base);
                Scope armScope = selected.mode() == Ast.WaitMode.NONBLOCKING
                        ? deferredSelectArmScope(deferredArmCaptures.get(i))
                        : new Scope(scope);
                if (arm.operation() == Ast.ChannelOperation.DEFAULT) {
                    hasDefault = true;
                } else if (arm.operation() == Ast.ChannelOperation.WRITE
                        && selected.mode() != Ast.WaitMode.NONBLOCKING) {
                    // A second static check models the winning branch.
                    // Reject legacy implicit ownership transfer until a
                    // selected-only preparation/commit witness is available.
                    ValueInfo outgoing = checkSelectWriteWithoutOuterMove(
                            arm.value(), armScope, true);
                    if (containsMutexGuardType(outgoing.type)) {
                        throw error(E_ACTOR_LOAN_ESCAPE, "writech cannot transport MutexGuard");
                    }
                } else if ((arm.operation() == Ast.ChannelOperation.READ
                        || arm.operation() == Ast.ChannelOperation.AWAIT)
                        && arm.bindingName() != null) {
                    Ast.TypeRef element = elementTypes.get(i);
                    armScope.define(
                            arm.bindingName(),
                            new VarState(
                                    element,
                                    arm.mutableReferent(),
                                    arm.bindingKind() == Ast.BindingKind.LET,
                                    kindOfType(element),
                                    Origin.LOCAL));
                }

                if (valueSelect != null && valueSelect.resultType() != null) {
                    Ast.Expr result = valueSelect.armValues().get(i);
                    // The parser represents an arm block as an immediately invoked
                    // lambda. Its body runs on the winning turn, unlike a returned closure.
                    if (selected.mode() == Ast.WaitMode.NONBLOCKING
                            && (containsSuspension(result)
                                || (result instanceof Ast.CallExpr call
                                    && call.callee() instanceof Ast.LambdaExpr invoked
                                    && (containsSuspension(invoked.blockBody())
                                        || containsSuspension(invoked.expressionBody())))))
                        throw error(E_LOAN_SUSPEND, "a deferred select value arm cannot suspend");
                    ValueInfo value = checkExpr(result, armScope, true);
                    if (isBorrowValue(value) || containsBorrowType(value.type) || containsMutexGuardType(value.type))
                        throw error(E_LIFETIME, "select arm cannot return a borrow or MutexGuard");
                } else if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                    int previousLoopDepth = loopDepth;
                    boolean previousDiscard = discardingSelectReturn;
                    loopDepth = 0;
                    discardingSelectReturn = selected.explicitDo();
                    try {
                        checkBlock(arm.body(), armScope,
                                selected.explicitDo()
                                        ? Ast.TypeRef.inferred()
                                        : Ast.TypeRef.simple("void"));
                    } finally {
                        loopDepth = previousLoopDepth;
                        discardingSelectReturn = previousDiscard;
                    }
                } else {
                    checkBlock(arm.body(), armScope, returnType);
                }
                armScope.close();
                Map<VarState, StateSnapshot> exit = stateSnapshot(scope);

                if (selected.mode() != Ast.WaitMode.NONBLOCKING) {
                    exits.add(exit);
                }
            }

            if (selected.mode() == Ast.WaitMode.NONBLOCKING) {
                // Captures were transferred before base was snapshotted.
                // Arm-local moves happen in detached capture scopes and do not
                // mutate the continuing outer ownership state.
                restoreState(base);
            } else {
                if (selected.mode() == Ast.WaitMode.IMMEDIATE && !hasDefault) {
                    exits.add(base);
                }
                mergeBranchState(base, exits);
            }
            return;
        }
        if (stmt instanceof Ast.ForOfDestructureStmt loop) {
            // Each step waits like an await, under the same rule: an actor keeps
            // its own self across the wait, and no other loan may be live.
            if (loop.asyncIteration()) checkExplicitSuspension(scope, "suspend for async iteration");
            ValueInfo iterable = checkExpr(loop.iterable(), scope, false);
            Ast.TypeRef concreteIterable = iterable.type.isBorrow()
                    ? iterable.type.borrowedTarget() : iterable.type;
            // Synchronous generator pulls may resume a suspended producer.
            // Ordinary array/list iteration is not itself a parking operation.
            if (!loop.asyncIteration()
                    && Set.of("Iterator", "Generator").contains(concreteIterable.name())) {
                checkSuspensionBorrows(scope, "resume synchronous generator iteration");
                rejectRetainedOperandLoan(iterable, "borrowed generator iterable");
            }
            Ast.TypeRef elementType = iterableElementType(iterable.type, loop.asyncIteration());
            Map<VarState, Set<String>> before = movedSnapshot(scope);
            Scope loopScope = new Scope(scope);
            for (int i = 0; i < loop.bindings().size(); i++) {
                Ast.DestructureBinding binding = loop.bindings().get(i);
                if (binding.isDiscard()) continue;
                Ast.TypeRef bindingType = sequenceDestructureBindingType(elementType, i, binding.rest());
                loopScope.define(binding.name(), new VarState(
                        bindingType,
                        binding.mutableReferent(),
                        binding.kind() == Ast.BindingKind.LET,
                        kindOfType(bindingType),
                        Origin.LOCAL));
            }
            LoopMoves moves = new LoopMoves(before);
            openLoops.push(moves);
            try {
                checkLoopBody(loop.body(), loopScope, returnType);
            } finally {
                openLoops.pop();
            }
            loopScope.close();
            rejectLoopMoves(before);
            keepMoved(movedBefore(before));
            keepMoved(moves.usedAtBreak);
            return;
        }
        if (stmt instanceof Ast.ForOfStmt loop) {
            // Each step waits like an await, under the same rule: an actor keeps
            // its own self across the wait, and no other loan may be live.
            if (loop.asyncIteration()) checkExplicitSuspension(scope, "suspend for async iteration");
            ValueInfo iterable = checkExpr(loop.iterable(), scope, false);
            Ast.TypeRef concreteIterable = iterable.type.isBorrow()
                    ? iterable.type.borrowedTarget() : iterable.type;
            // Synchronous generator pulls may resume a suspended producer.
            // Ordinary array/list iteration is not itself a parking operation.
            if (!loop.asyncIteration()
                    && Set.of("Iterator", "Generator").contains(concreteIterable.name())) {
                checkSuspensionBorrows(scope, "resume synchronous generator iteration");
                rejectRetainedOperandLoan(iterable, "borrowed generator iterable");
            }
            Ast.TypeRef elementType = loop.asyncIteration()
                    ? asyncElementType(iterable.type, scope) : iterableElementType(iterable.type, false);
            VarState elementLender = null;
            if (!loop.asyncIteration() && invertedElement(iterable.type) != null) {
                // A stored row has no object of its own: the loop can only lend it.
                BorrowPlace place = loop.mutableReferent()
                        ? mutableBorrowPlace(loop.iterable(), scope) : borrowPlace(loop.iterable(), scope);
                validateBorrow(place.owner(), loop.mutableReferent());
                elementLender = ownershipRoot(place.owner());
                elementType = loanType(elementType, loop.mutableReferent());
            } else if (!loop.asyncIteration() && iterable.type.isBorrow() && !iterable.type.mutableBorrow()
                    && Set.of("Array", "List").contains(concreteIterable.name())
                    && kindOfType(elementType) != ValueKind.COPY) {
                if (loop.mutableReferent() || loop.bindingKind() != Ast.BindingKind.CONST)
                    throw error(E_MUTABILITY, "read-only array iteration requires a const element binding");
                // The loop lends its current element. A loan may be read in
                // this body, but it is neither an owner nor a return origin.
                if (iterable.borrowSource == null)
                    throw error(E_LIFETIME, "borrowed array iteration requires a known owner");
                elementLender = iterable.borrowSource;
                elementType = loanType(elementType, false);
                if (borrowMirAudit != null) borrowMirAudit.unsupported("borrowed collection element projection");
                if (loanV3 != null && loanV3.active()) loanV3.unsupported();
            }
            Map<VarState, Set<String>> before = movedSnapshot(scope);
            Scope loopScope = new Scope(scope);
            VarState item = new VarState(
                    elementType,
                    loop.mutableReferent(),
                    loop.bindingKind() == Ast.BindingKind.LET,
                    kindOfType(elementType),
                    Origin.LOCAL);
            item.borrowSource = elementLender;
            item.lentByLoop = elementLender != null;
            loopScope.define(loop.bindingName(), item);
            LoopMoves moves = new LoopMoves(before);
            openLoops.push(moves);
            LentPlace walked = walkedArray(loop, concreteIterable, elementType, scope);
            if (walked != null) lentPlaces.add(walked);
            try {
                checkLoopBody(loop.body(), loopScope, returnType);
            } finally {
                openLoops.pop();
                if (walked != null) lentPlaces.removeLast();
            }
            loopScope.close();
            rejectLoopMoves(before);
            keepMoved(movedBefore(before));
            keepMoved(moves.usedAtBreak);
            return;
        }
        if (stmt instanceof Ast.ForStmt loop) {
            Scope loopScope = new Scope(scope);
            // An initializer executes once; the predicate and update may
            // execute repeatedly. Snapshot BEFORE the predicate, or a MOVE
            // inside that predicate will be misclassified as pre-loop state
            // and permitted again on the next iteration.
            if (loop.initializer() != null) checkStatement(loop.initializer(), loopScope, returnType);
            Map<VarState, Set<String>> before = movedSnapshot(scope);
            repeatedConstructorExpressionDepth++;
            LoopMoves moves = new LoopMoves(before);
            openLoops.push(moves);
            try {
                if (loop.condition() != null) checkExpr(loop.condition(), loopScope, false);
                checkLoopBody(loop.body(), loopScope, returnType);
                keepMoved(moves.atContinue);
                joinContinuedArrows(scope);
                if (loop.update() != null) checkExpr(loop.update(), loopScope, false);
            } finally {
                openLoops.pop();
                repeatedConstructorExpressionDepth--;
            }
            rejectLoopMoves(before);
            // With a condition the body may never run. Without one, only a
            // break leaves the loop.
            if (loop.condition() != null) keepMoved(movedBefore(before));
            else moves.leaveOnlyAtBreak();
            keepMoved(moves.usedAtBreak);
            loopScope.close();
            return;
        }
        if (stmt instanceof Ast.DoWhileStmt loop) {
            Map<VarState, Set<String>> before = movedSnapshot(scope);
            LoopMoves moves = new LoopMoves(before);
            openLoops.push(moves);
            try {
                checkLoopBody(loop.body(), scope, returnType);
            } finally {
                openLoops.pop();
            }
            keepMoved(moves.atContinue);
            joinContinuedArrows(scope);
            repeatedConstructorExpressionDepth++;
            try {
                checkExpr(loop.condition(), scope, false);
            } finally {
                repeatedConstructorExpressionDepth--;
            }
            rejectLoopMoves(before);
            keepMoved(moves.atBreak);
            keepMoved(moves.usedAtBreak);
            return;
        }
        if (stmt instanceof Ast.LoopStmt loop) {
            Map<VarState, Set<String>> before = movedSnapshot(scope);
            LoopMoves moves = new LoopMoves(before);
            openLoops.push(moves);
            try {
                checkLoopBody(loop.body(), scope, returnType);
            } finally {
                openLoops.pop();
            }
            rejectLoopMoves(before);
            moves.leaveOnlyAtBreak();
            keepMoved(moves.usedAtBreak);
        }
    }

    /**
     * Owners that were moved before a loop. The body may give them a new value,
     * but not on every way out: it may never run, or jump before that point.
     */
    private static final class LoopMoves {
        private final Map<VarState, Set<String>> entry;
        private final Map<VarState, Set<String>> before;
        private boolean breaks;
        private final Map<VarState, Set<String>> atBreak = new IdentityHashMap<>();
        /** Owners from before the loop that were moved right before a break, so at most once. */
        private final Map<VarState, Set<String>> usedAtBreak = new IdentityHashMap<>();
        private final Map<VarState, Set<String>> atContinue = new IdentityHashMap<>();

        LoopMoves(Map<VarState, Set<String>> snapshot) {
            entry = snapshot;
            before = movedBefore(snapshot);
        }

        /** For a loop without a condition. Nothing follows one without a break. */
        void leaveOnlyAtBreak() {
            if (!breaks) return;
            for (VarState owner : before.keySet()) owner.setGone(atBreak.getOrDefault(owner, NOTHING));
        }
    }

    private final java.util.ArrayDeque<LoopMoves> openLoops = new java.util.ArrayDeque<>();

    private static Map<VarState, Set<String>> movedBefore(Map<VarState, Set<String>> snapshot) {
        Map<VarState, Set<String>> moved = new IdentityHashMap<>(snapshot);
        moved.values().removeIf(Set::isEmpty);
        return moved;
    }

    private static void keepMoved(Map<VarState, Set<String>> owners) {
        owners.forEach((owner, gone) -> owner.setGone(union(owner.gone(), gone)));
    }

    private void recordLoopJump(boolean leaves) {
        LoopMoves loop = openLoops.peek();
        if (loop == null) return;
        loop.breaks |= leaves;
        if (leaves) {
            for (Map.Entry<VarState, Set<String>> entry : loop.entry.entrySet()) {
                VarState owner = entry.getKey();
                if (covers(entry.getValue(), ALL) || owner.kind == ValueKind.COPY) continue;
                if (owner.taskResultTaken) rejectLoopMoves(Map.of(owner, NOTHING));
                if (!covers(entry.getValue(), owner.gone())) {
                    loop.usedAtBreak.merge(owner, owner.gone(), OwnershipChecker::union);
                }
            }
        } else {
            rejectLoopMoves(loop.entry);
        }
        for (VarState owner : loop.before.keySet()) {
            if (owner.moved) (leaves ? loop.atBreak : loop.atContinue).merge(owner, owner.gone(), OwnershipChecker::union);
        }
    }

    /**
     * The object of a suspending method that does not write it. The caller waits in
     * the same task and keeps the object, so this read-only loan may cross a wait.
     */
    private boolean isReadOnlySuspendingSelf(VarState state) {
        return lambdaBodyDepth == 0 && state.origin == Origin.PARAM
                && state.kind == ValueKind.IMM_BORROW
                && currentParkingCallable instanceof Ast.MethodDecl method
                && method.suspends() && !declaresWritableReceiver(method) && !writesReceiver(method);
    }

    private boolean isSnapshotDispatcherSelf(VarState state) {
        // Only HttpServer.serve can invoke this suspended method: ordinary
        // suspending class calls retain their existing E_LOAN_SUSPEND fence.
        // The runtime bridge authenticates an immutable, owned configuration
        // snapshot before invoking the method. Other aliases still cannot park.
        return lambdaBodyDepth == 0 && state.origin == Origin.PARAM
                && state.kind == ValueKind.IMM_BORROW
                && currentParkingCallable instanceof Ast.MethodDecl method
                && method.suspends() && TypeChecker.isHttpDispatchMethod(method);
    }

    private String suspensionLoanViolation(Scope scope, String operation) {
        return suspensionLoanViolation(scope, operation, false);
    }

    private String suspensionLoanViolation(Scope scope, String operation, boolean handsOver) {
        if (scope.hasTemporaryReadLoan()) {
            return "cannot " + operation + " while a temporary invocation borrow is live";
        }
        if (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard()) {
            return "cannot " + operation + " while holding a MutexGuard; release the guard before suspension";
        }
        // Actor self is retained by the mailbox continuation under the same
        // execution lease. Ordinary user borrows (including aliases of self)
        // still cannot cross suspension.
        if (scope.visibleStates().stream().anyMatch(state -> !state.allMoved()
                && !(handsOver && state.lentByLoop && !isActorConfinedBorrow(state))
                && !("self".equals(state.debugName) && (isActorConfinedBorrow(state)
                        || isSnapshotDispatcherSelf(state) || isReadOnlySuspendingSelf(state)) && state.immutableBorrows == 0 && !state.mutableBorrowed)
                && !(state.lentFunction && state.immutableBorrows == 0 && !state.mutableBorrowed)
                && !((state.lentAcrossWaits && lambdaBodyDepth == 0 || state.waitsInLambda == lambdaBodyDepth)
                        && !state.mutableBorrowed
                        && state.immutableBorrows == state.waitingBorrows)
                && (state.kind == ValueKind.IMM_BORROW || state.kind == ValueKind.MUT_BORROW
                    || state.immutableBorrows > state.waitingBorrows || state.mutableBorrowed
                    || (!state.captureFreeCallbackSignature && containsBorrowType(state.type))))) {
            return "cannot " + operation + " while an ordinary borrow is live; end the lexical borrow before suspension";
        }
        return null;
    }
    /**
     * Checks an explicit suspension point and records that the enclosing
     * callable suspends. An unannotated fnc that awaits also suspends its
     * callers, so no caller may keep a loan live across that call.
     *
     * A lambda body suspends when the lambda runs, not when it is created, so
     * it does not mark the callable that contains it. It marks the function
     * values instead: an indirect call may run this body. A task body suspends
     * only its own task, never the callable that started it.
     */
    private void checkExplicitSuspension(Scope scope, String operation) {
        runtimeParking.markParking(insideFunctionValue ? functionValueParkingTarget : suspendingBody());
        checkSuspensionBorrows(scope, operation);
    }

    private void checkSuspensionBorrows(Scope scope, String operation) {
        String violation = suspensionLoanViolation(scope, operation);
        if (violation != null) throw error(E_LOAN_SUSPEND, violation);
        shadowEvent("SUSPEND_SAFE", null);
    }

    private void recordRuntimeParkingCall(Object target, Scope scope, String label) {
        runtimeParking.edge(suspendingBody(), target,
                suspensionLoanViolation(scope, "call potentially runtime-parking " + label));
        if (insideFunctionValue) runtimeParking.edge(functionValueParkingTarget, target, null);
    }

    /**
     * The callable that waits here. A task or a suspending lambda waits itself, not
     * the callable around it, and no call can name it, so it is null there.
     */
    private Object suspendingBody() {
        return waitsElsewhere ? null : currentParkingCallable;
    }

    /** A call of a function value, whose body the checker cannot name. */
    private void recordFunctionValueCall(Scope scope, String label) {
        recordRuntimeParkingCall(functionValueParkingTarget, scope, label);
        recordRuntimeParkingCall(suspendingValueParkingTarget, scope, label);
        recordUnresolvedRuntimeParkingCall(scope, label);
    }

    /**
     * True for a method call during which the caller runs no function value: it
     * gets none, and no class keeps one in a field of that name. {@code items.add(x)}
     * is one, {@code items.map(f)} and {@code handler.run()} with a field
     * {@code run} are not.
     */
    private boolean runsNoFunctionValue(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.MemberExpr member)) return false;
        Ast.TypeRef receiver = receiverType(member.receiver(), scope);
        // The callback of a future runs in a task of its own, never in the caller.
        if (receiver != null && receiver.name().equals("Future") && findClass("Future") == null
                && Set.of("map", "compose", "flat_map", "on_success").contains(member.member())) return true;
        // These only store what they get, also a function.
        boolean stores = receiver != null && findClass(receiver.name()) == null
                && (receiver.name().equals("Array") && member.member().equals("add")
                        || receiver.name().equals("List") && member.member().equals("push"));
        for (Ast.Expr argument : stores ? List.<Ast.Expr>of() : call.arguments()) {
            boolean written = argument instanceof Ast.ChannelOpExpr channel
                    && channel.operation() == Ast.ChannelOperation.WRITE;
            if (!written && mayBeFunction(syntacticType(argument, scope))) return false;
        }
        return classes.values().stream().flatMap(type -> type.fields().stream())
                .noneMatch(field -> field.name().equals(member.member()) && mayBeFunction(field.type()));
    }

    private boolean mayBeFunction(Ast.TypeRef type) {
        if (type == null || type.name().equals("$infer$")) return true;
        if (type.isBorrow()) return mayBeFunction(type.arguments().getFirst());
        return type.name().equals("Fnc") || type.name().equals("Function")
                || waitingShape(type) != null || hasLocalTypeAliasNamed(type.name());
    }

    /** The program uses this function as a value, so an indirect call may run it. */
    private void recordFunctionValue(String name) {
        for (Ast.FunctionDecl fn : functions.getOrDefault(name, Map.of()).values()) {
            runtimeParking.edge(functionValueParkingTarget, fn, null);
        }
    }

    private void recordUnresolvedRuntimeParkingCall(Scope scope, String label) {
        // Do not change existing production ownership rules while canonical
        // stdout remains gated. A check-only program with typed parking sites
        // must not infer nonparking through an opaque dispatch/callback.
        if (typedParkingSites == null || typedParkingSites.isEmpty()) return;
        runtimeParking.markParking(unresolvedParkingTarget);
        recordRuntimeParkingCall(unresolvedParkingTarget, scope, label);
    }

    private static Ast.TypeRef lineResultRef() {
        return new Ast.TypeRef("Result", List.of(
                new Ast.TypeRef("Option", List.of(Ast.TypeRef.simple("String")), false),
                Ast.TypeRef.simple("IoError")), false);
    }

    private static Ast.TypeRef lineSelectType(String name) {
        return new Ast.TypeRef(name, List.of(lineResultRef()), false);
    }

    private boolean isLinePlanFactory(Ast.Expr expression, Scope scope) {
        return expression instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr factory
                && factory.name().equals("SelectPlan") && member.member().equals("from_list")
                && scope.lookup("SelectPlan") == null && !modules.contains("SelectPlan")
                && !classes.containsKey("SelectPlan") && !ambiguousClasses.contains("SelectPlan")
                && !functions.containsKey("SelectPlan") && !ambiguousFunctions.contains("SelectPlan")
                && !interfaces.containsKey("SelectPlan") && !ambiguousInterfaces.contains("SelectPlan")
                && !hasLocalTypeAliasNamed("SelectPlan")
                && checkedProgram.imports().stream().noneMatch(i -> i.wildcard()
                    || i.names().stream().anyMatch(n -> ImportRules.localName(i, n).equals("SelectPlan")));
    }

    private void bindLinePlan(Ast.BindingStmt binding, Scope scope) {
        Ast.CallExpr call = (Ast.CallExpr) binding.initializer();
        if (binding.kind() != Ast.BindingKind.VAL || binding.declaredType() != null
                || call.arguments().size() != 1 || !(call.arguments().getFirst() instanceof Ast.ListExpr cases))
            throw error(E_LIFETIME, "line selection plan: requires an inferred fixed val plan");
        List<VarState> sources = new ArrayList<>();
        boolean stdin = false;
        for (Ast.Expr item : cases.elements()) {
            if (!(item instanceof Ast.CallExpr read) || read.arguments().size() != 1)
                throw error(E_UNSUPPORTED, "line selection plan: invalid read descriptor");
            Ast.Expr endpoint = read.arguments().getFirst();
            if (endpoint instanceof Ast.NameExpr name) {
                VarState owner = requireState(scope, name.name());
                requireUsable(owner, name.name(), false);
                if (owner.origin != Origin.LOCAL || owner.kind != ValueKind.MOVE_ONLY
                        || owner.rebindable || owner.borrowSource != null || owner.aliasSource != null
                        || owner.immutableBorrows != 0 || owner.mutableBorrowed || sources.contains(owner))
                    throw error(E_LIFETIME, "line selection plan: descriptor requires a distinct stable unborrowed local owner");
                sources.add(owner);
            } else if (endpoint instanceof Ast.MemberExpr input && input.member().equals("in")
                    && input.receiver() instanceof Ast.NameExpr stdio && stdio.name().equals("stdio") && !stdin) {
                if (scope.visibleStates().stream().anyMatch(plan -> plan.linePlan && plan.lineStdin && !plan.moved))
                    throw error(E_LIFETIME, "line selection plan: stdin retained by another plan");
                stdin = true;
            } else throw error(E_UNSUPPORTED, "line selection plan: invalid line endpoint");
        }
        VarState plan = new VarState(lineSelectType("SelectPlan"), false, false, ValueKind.MOVE_ONLY, Origin.LOCAL);
        plan.linePlan = true;
        plan.lineStdin = stdin;
        plan.linePlanSources = List.copyOf(sources);
        plan.linePlanLoopDepth = loopDepth;
        scope.define(binding.name(), plan);
    }

    private static void requireNoLinePlanAlias(VarState state, Scope scope) {
        if (state.linePlan || scope.visibleStates().stream().anyMatch(plan ->
                plan.linePlan && !plan.moved && (plan.linePlanSources.contains(state)
                        || plan.lineStdin && Set.of("stdio.in", "stdio.stdin").contains(state.type.name()))))
            throw error(E_LIFETIME, "line selection plan: open line plan or retained endpoint cannot escape or be used independently");
    }

    private void requireLinePlanExitSafe(Scope scope, boolean returning) {
        if (scope.visibleStates().stream().anyMatch(plan -> plan.linePlan && !plan.moved
                && (returning || loopDepth <= plan.linePlanLoopDepth)))
            throw error(E_LIFETIME, "line selection plan: close the plan before leaving its scope");
    }

    private Ast.CallExpr admittedRequestCall;

    private boolean directSourceRequest(Ast.Expr value, Scope scope) {
        return dev.oreslang.ast.ActorRequest.is(value) && value instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member && isVerifiedActorReference(syntacticType(member.receiver(), scope));
    }

    // Deliberately restricted effect proof: exactly one direct scalar field
    // assignment and a void return. The full lambda checker has already run.
    // No calls, computed RHS, nested projection, capture, loop, or suspension
    // are admitted by this first local-call slice.
    private boolean directScalarWriteCallback(Ast.LambdaExpr lambda, Ast.TypeRef signature) {
        if (signature.arguments().size() != 2 || lambda.parameters().size() != 1
                || lambda.expressionBody() != null || lambda.blockBody().size() != 2
                || !Ast.TypeRef.simple("void").equals(lambda.declaredReturnType())) return false;
        Ast.TypeRef formal = signature.arguments().getFirst();
        Ast.Param parameter = lambda.parameters().getFirst();
        if (!formal.isBorrow() || !formal.mutableBorrow() || !parameter.type().isBorrow()
                || !parameter.type().mutableBorrow() || parameter.structural() || parameter.mutable()) return false;
        Ast.TypeRef target = formal.borrowedTarget();
        if (target.isBorrow() || !target.arguments().isEmpty() || hasLocalTypeAliasNamed(target.name())) return false;
        Ast.ClassDecl klass = findClass(target.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE || !klass.parents().isEmpty()
                || !klass.genericParameters().isEmpty() || !klass.interfaces().isEmpty()
                || !klass.sealedStateFields().isEmpty() || !klass.annotations().isEmpty()) return false;
        if (!(lambda.blockBody().getFirst() instanceof Ast.ExprStmt statement)
                || !(statement.expression() instanceof Ast.AssignExpr assignment)
                || !(assignment.target() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr receiver)
                || !receiver.name().equals(parameter.name())
                || !(assignment.value() instanceof Ast.LiteralExpr literal)
                || !(lambda.blockBody().getLast() instanceof Ast.ReturnStmt returned)
                || returned.value() != null) return false;
        Ast.FieldDecl field = klass.fields().stream().filter(f -> f.name().equals(member.member())).findFirst().orElse(null);
        return field != null && field.bindingKind() == Ast.BindingKind.LET && field.annotations().isEmpty()
                && !hasLocalTypeAliasNamed(field.type().name()) && findClass(field.type().name()) == null
                && ((field.type().equals(Ast.TypeRef.simple("int"))
                       && (literal.value() instanceof Long || literal.value() instanceof Integer))
                    || (field.type().equals(Ast.TypeRef.simple("bool")) && literal.value() instanceof Boolean));
    }
    /** The set statement being checked, when it stands directly in a block. */
    private Ast.ExprStmt arrowStatement;

    private static Ast.Expr arrowOperand(Ast.Expr value) {
        return value instanceof Ast.RuntimeCallExpr arrow && arrow.operation().equals("$binding_transfer")
                && arrow.arguments().size() == 1 ? arrow.arguments().getFirst() : null;
    }

    /**
     * What a plain place after {@code <-} gives (atto-spec
     * decisions/2026-12-31-arrow-borrows.md): a value is read, an object is
     * lent. Returns null when the place is a value or is not a place.
     */
    private BorrowPlace arrowLoan(Ast.Expr source, Scope scope) {
        if (!(projectionBase(source) instanceof Ast.NameExpr root) || scope.lookup(root.name()) == null
                || Ast.CheckedArrowValue.isValue(source)) {
            return null;
        }
        ValueInfo read = checkExpr(source, scope, false);
        Ast.TypeRef type = read.type != null && read.type.isBorrow() ? read.type.borrowedTarget() : read.type;
        if (read.kind == ValueKind.COPY || isCopyType(type) || isStringName(type)) return null;
        if (primitiveElementRead(source, scope) != null || integerIntrinsicResult(source, scope) != null) return null;
        return borrowPlace(source, scope);
    }

    private static final Set<String> VALUE_OPERATORS = Set.of("+", "-", "*", "/", "%",
            "<", "<=", ">", ">=", "==", "!=", "eq", "neq", "&&", "||", "!", "~");

    /**
     * A result of these operators is a number, bool or string: TypeChecker
     * admits nothing else. This pass does not always know which one.
     */
    private boolean operatorValue(Ast.Expr expr, Scope scope) {
        if (arrowOperand(expr) instanceof Ast.Expr source) expr = source;
        if (expr instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state != null && state.kind == ValueKind.COPY && state.operatorValue;
        }
        // A choice between such results is one too. A name may belong to the branch, which has ended.
        List<Ast.Expr> branches = switch (expr) {
            case Ast.TryExpr tried -> tried.results().stream().map(Ast.ExprStmt::expression).toList();
            case Ast.MatchExpr match -> match.arms().stream().map(Ast.MatchValueArm::value).toList();
            case Ast.ConditionalExpr choice -> List.of(choice.whenTrue(), choice.whenFalse());
            case null, default -> List.of();
        };
        if (!branches.isEmpty())
            return branches.stream().allMatch(branch -> !(branch instanceof Ast.NameExpr) && operatorValue(branch, scope));
        if (expr instanceof Ast.UnaryExpr unary) return VALUE_OPERATORS.contains(unary.operator());
        return expr instanceof Ast.BinaryExpr binary && VALUE_OPERATORS.contains(binary.valueOperator());
    }

    private boolean isStringName(Ast.TypeRef type) {
        return type != null && Set.of("string", "String").contains(type.name())
                && !hasLocalTypeAliasNamed(type.name()) && findClass(type.name()) == null;
    }

    private void lendTo(VarState borrower, BorrowPlace place, Scope scope) {
        VarState lender = ownershipRoot(place.owner());
        beginPersistentBorrow(place.owner(), false);
        borrower.arrowOwnedType = borrower.type;
        borrower.type = loanType(place.type(), false);
        borrower.kind = ValueKind.IMM_BORROW;
        borrower.borrowSource = lender;
        borrower.borrowLease = true;
        borrower.arrowLenders = List.of(lender);
        if (borrower.arrowFlow == null) borrower.arrowFlow = ArrowFlow.of(borrower, scope, arrowNames);
        if (!arrowBorrowers.contains(borrower)) arrowBorrowers.add(borrower);
        for (Map<VarState, Set<VarState>> observer : tryArrowObservers) {
            observer.computeIfAbsent(borrower, key -> identitySet()).add(lender);
        }
        if (loanV3 != null && loanV3.active()) loanV3.unsupported();
        if (borrowMirAudit != null) borrowMirAudit.unsupported("arrow loan");
    }

    private static Set<VarState> identitySet() {
        return java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private void releaseArrowLease(VarState borrower) {
        if (!borrower.borrowLease) return;
        for (VarState lender : borrower.arrowLenders) {
            if (lender.immutableBorrows <= 0) throw new IllegalStateException("missing arrow loan");
            lender.immutableBorrows--;
            shadowEvent("END_BORROW", lender);
        }
        borrower.arrowLenders = List.of();
        borrower.borrowLease = false;
        borrower.borrowSource = null;
    }

    /**
     * Gives a binding one loan from several possible lenders. Code that asks
     * where the loan came from sees a local that nobody declared, so it cannot
     * be returned; a loan taken through the binding counts on that local.
     */
    private void lendFromAny(VarState borrower, ArrowState shape, List<VarState> lenders, VarState source) {
        releaseArrowLease(borrower);
        if (borrower.arrowOwnedType == null) borrower.arrowOwnedType = shape.owned();
        borrower.type = shape.type();
        borrower.kind = ValueKind.IMM_BORROW;
        borrower.arrowEnded = false;
        for (VarState lender : lenders) lender.immutableBorrows++;
        borrower.arrowLenders = List.copyOf(lenders);
        borrower.borrowLease = true;
        if (source == null) {
            source = new VarState(borrower.arrowOwnedType, false, ValueKind.MOVE_ONLY, Origin.LOCAL);
            source.debugName = lenders.getFirst().debugName;
        }
        borrower.borrowSource = source;
    }

    /** A loan was taken through this binding while it had several possible lenders. */
    private static boolean jointLoanInUse(VarState borrower) {
        return borrower.arrowLenders.size() > 1 && borrower.borrowSource.immutableBorrows > 0;
    }

    /** Every string in a statement of a block, collected once for all bindings of the block. */
    private final IdentityHashMap<Ast.Stmt, Set<String>> arrowNames = new IdentityHashMap<>();
    /** The local bindings that hold, or held, a {@code <-} loan. */
    private final List<VarState> arrowBorrowers = new ArrayList<>();
    /** For each open try: what was lent in it, because an error can leave it after any step. */
    private final List<Map<VarState, Set<VarState>>> tryArrowObservers = new ArrayList<>();
    private final java.util.ArrayDeque<ArrowLoop> arrowLoops = new java.util.ArrayDeque<>();
    /** The loop statement that {@link #checkLoopRounds} is about to check. */
    private Ast.Stmt loopInRound;

    /** The states in which one round of a loop jumps out of it or to its next round. */
    private static final class ArrowLoop {
        private final Set<VarState> outside;
        private List<Map<VarState, StateSnapshot>> breaks = new ArrayList<>();
        private List<Map<VarState, StateSnapshot>> continues = new ArrayList<>();

        private ArrowLoop(Set<VarState> outside) { this.outside = outside; }

        private void jump(Map<VarState, StateSnapshot> state, boolean leaves) {
            requireLendersIn(outside, state);
            (leaves ? breaks : continues).add(state);
        }
    }

    private static void requireLendersIn(Set<VarState> visible, Map<VarState, StateSnapshot> state) {
        for (Map.Entry<VarState, StateSnapshot> entry : state.entrySet()) {
            ArrowState arrow = entry.getValue().arrow();
            if (arrow == null || !visible.contains(entry.getKey())) continue;
            for (VarState lender : arrow.lenders()) requireLender(entry.getKey(), lender, visible);
        }
    }

    private static void requireLender(VarState borrower, VarState lender, Set<VarState> visible) {
        if (!visible.contains(lender)) {
            throw error(E_LIFETIME, "'" + borrower.debugName + "' borrows '" + lender.debugName
                    + "', which ends before '" + borrower.debugName + "' is read again;"
                    + " move the value with take! or copy it with copy!");
        }
    }

    /**
     * Checks a loop until its loans are stable. A loan made in one round is
     * still there in the next, so the body is checked again with the lenders
     * that reach its start, until no new one appears. Each round adds a lender,
     * and a loop without {@code <-} loans is checked once.
     */
    private void checkLoopRounds(Ast.Stmt stmt, Scope scope, Ast.TypeRef returnType) {
        Map<VarState, StateSnapshot> entry = stateSnapshot(scope);
        while (true) {
            ArrowLoop round = new ArrowLoop(entry.keySet());
            arrowLoops.push(round);
            loopInRound = stmt;
            try {
                checkStatement(stmt, scope, returnType);
            } finally {
                arrowLoops.pop();
                loopInRound = null;
            }
            if (arrowBorrowers.isEmpty()) return;
            Map<VarState, StateSnapshot> end = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> starts = new ArrayList<>();
            starts.add(entry);
            starts.add(end);
            starts.addAll(round.continues);
            boolean stable = true;
            for (Map<VarState, StateSnapshot> start : starts) stable &= addsNoLender(entry, start);
            if (!stable) {
                restoreState(entry);
                joinArrows(entry, starts);
                entry = stateSnapshot(scope);
                continue;
            }
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>(round.breaks);
            boolean endless = stmt instanceof Ast.LoopStmt || stmt instanceof Ast.ForStmt loop && loop.condition() == null;
            if (stmt instanceof Ast.DoWhileStmt) exits.add(end);
            else if (!endless) exits.addAll(List.of(entry, end));
            // Nothing runs after a loop that never ends; keep the state before it.
            joinArrows(end, exits.isEmpty() ? List.of(entry) : exits);
            return;
        }
    }

    private static boolean addsNoLender(Map<VarState, StateSnapshot> entry, Map<VarState, StateSnapshot> start) {
        for (Map.Entry<VarState, StateSnapshot> known : entry.entrySet()) {
            StateSnapshot now = start.get(known.getKey());
            if (now == null || now.arrow() == null || now.arrow().lenders().isEmpty()) continue;
            ArrowState before = known.getValue().arrow();
            if (before == null || !before.lenders().containsAll(now.arrow().lenders())) return false;
        }
        return true;
    }

    /** The condition or update of a loop also runs after every {@code continue}. */
    private void joinContinuedArrows(Scope scope) {
        ArrowLoop loop = arrowLoops.peek();
        if (loop == null || loop.continues.isEmpty() || arrowBorrowers.isEmpty()) return;
        Map<VarState, StateSnapshot> end = stateSnapshot(scope);
        List<Map<VarState, StateSnapshot>> paths = new ArrayList<>(loop.continues);
        paths.add(end);
        joinArrows(end, paths);
    }

    /**
     * Joins the loans of several paths. {@code current} is the state that the
     * bindings are in now. A binding that is lent on one path and owns on
     * another is only lent, and every possible lender stays locked.
     */
    private void joinArrows(Map<VarState, StateSnapshot> current, List<Map<VarState, StateSnapshot>> paths) {
        if (arrowBorrowers.isEmpty()) return;
        for (VarState borrower : List.copyOf(arrowBorrowers)) {
            StateSnapshot now = current.get(borrower);
            if (now == null) continue;
            ArrowState shape = null;
            ArrowState ended = null;
            Set<VarState> lenders = new java.util.LinkedHashSet<>();
            Set<VarState> sources = identitySet();
            Set<String> gone = NOTHING;
            boolean trulyMoved = false;
            boolean oneType = true;
            for (Map<VarState, StateSnapshot> path : paths) {
                StateSnapshot saved = path.getOrDefault(borrower, now);
                ArrowState arrow = saved.arrow();
                gone = union(gone, saved.gone());
                trulyMoved |= saved.moved() && (arrow == null || !arrow.ended());
                if (arrow == null) continue;
                if (arrow.ended()) ended = arrow;
                if (arrow.lenders().isEmpty()) continue;
                oneType &= shape == null || shape.type().equals(arrow.type());
                shape = arrow;
                lenders.addAll(arrow.lenders());
                sources.add(arrow.source());
            }
            if (shape != null) {
                boolean same = sources.size() == 1 && lenders.size() == shape.lenders().size();
                lendFromAny(borrower, shape, List.copyOf(lenders), same ? shape.source() : null);
                if (!oneType) borrower.type = loanType(borrower.arrowOwnedType, false);
            } else {
                releaseArrowLease(borrower);
                if (ended != null) {
                    ArrowState.restore(borrower, ended);
                } else if (borrower.arrowOwnedType != null) {
                    borrower.ownAgain();
                }
            }
            // A binding that is lent on another path has no fields of its own to use here.
            borrower.setGone(shape == null || gone.isEmpty() ? gone : ALL);
            borrower.arrowEnded = borrower.moved && !trulyMoved;
        }
    }

    /**
     * The state of a jump after the finally that it ran. The finally was checked
     * with every loan of the try; only moves before the jump are still missing.
     */
    private Map<VarState, StateSnapshot> afterFinally(List<Map<VarState, StateSnapshot>> jumps, Scope scope,
                                                      Ast.TryStmt attempted) {
        Map<VarState, StateSnapshot> left = stateSnapshot(scope);
        left.keySet().removeIf(state -> state.arrowFlow != null
                && !state.arrowFlow.mayRead(ArrowFlow.LEFT, attempted));
        for (VarState state : arrowBorrowers) {
            StateSnapshot now = left.get(state);
            if (now == null || jumps.stream().map(jump -> jump.get(state)).noneMatch(before -> before != null
                    && before.moved() && (before.arrow() == null || !before.arrow().ended()))) continue;
            left.put(state, new StateSnapshot(ALL, now.immutableBorrows(), now.mutableBorrowed(),
                    now.taskResultTaken(), now.arrow()));
        }
        return left;
    }

    /** Adds what a try, and for finally also its catch, lent on the way to {@code where}. */
    private void addObservedArrows(Map<VarState, Set<VarState>> observed, Map<VarState, StateSnapshot> entry,
                                   String where, Ast.TryStmt attempted) {
        for (Map.Entry<VarState, Set<VarState>> lent : observed.entrySet()) {
            VarState borrower = lent.getKey();
            if (!entry.containsKey(borrower) || !borrower.arrowFlow.mayRead(where, attempted)) continue;
            Set<VarState> lenders = new java.util.LinkedHashSet<>(borrower.arrowLenders);
            for (VarState lender : lent.getValue()) {
                requireLender(borrower, lender, entry.keySet());
                lenders.add(lender);
            }
            if (lenders.size() == borrower.arrowLenders.size()) continue;
            Ast.TypeRef owned = borrower.arrowOwnedType == null ? borrower.type : borrower.arrowOwnedType;
            ArrowState shape = new ArrowState(loanType(owned, false), ValueKind.IMM_BORROW, owned,
                    null, true, List.of(), false);
            lendFromAny(borrower, shape, List.copyOf(lenders), lenders.size() == 1 ? lenders.iterator().next() : null);
        }
    }

    /**
     * Where the value of one binding may still be read, for the block that
     * declares it. It follows branches, loops, jumps and errors. Statements
     * that it does not look into are not recorded, and there a loan of the
     * binding can neither start nor end.
     */
    private static final class ArrowFlow {
        private static final String THROWN = "thrown";
        private static final String FINALLY = "finally";
        private static final String LEFT = "left";

        /** Whether the binding may be read after each way out of a statement. */
        private record Exits(boolean atBreak, boolean atContinue, boolean atReturn, boolean atError) { }

        private final String name;
        private final List<Ast.Stmt> block;
        /** By statement: read after it. By block: read from its start. */
        private final IdentityHashMap<Object, Boolean> read = new IdentityHashMap<>();
        /** The same for a try: when an error leaves it, when its finally starts, when a jump left through finally. */
        private final Map<String, IdentityHashMap<Ast.TryStmt, Boolean>> aroundTry = Map.of(
                THROWN, new IdentityHashMap<>(), FINALLY, new IdentityHashMap<>(), LEFT, new IdentityHashMap<>());
        /** For each statement of the block: a closure, defer or task in it names the binding. */
        private final List<Boolean> deferred = new ArrayList<>();
        private final boolean readLater;
        private boolean setsReplace = true;

        private ArrowFlow(String name, List<Ast.Stmt> block, IdentityHashMap<Ast.Stmt, Set<String>> index) {
            this.name = name;
            this.block = block;
            if (block == null) {
                readLater = false;
                return;
            }
            for (Ast.Stmt stmt : block) {
                if (!index.computeIfAbsent(stmt, ArrowFlow::strings).contains(name)) {
                    deferred.add(false);
                    continue;
                }
                boolean declares = stmt instanceof Ast.BindingStmt declared && declared.name().equals(name);
                deferred.add(names(stmt, true, false));
                // Another binding of this name: a set may mean that one.
                if (!declares && bindsName(stmt)) setsReplace = false;
            }
            readLater = deferred.contains(true);
            // The binding ends with its block, so a jump or error out of it reads nothing.
            Exits gone = new Exits(false, false, false, false);
            boolean live = false;
            for (int i = block.size() - 1; i >= 0; i--) {
                Ast.Stmt stmt = block.get(i);
                if (index.get(stmt).contains(name)) live = before(List.of(stmt), live, gone);
                else read.merge(stmt, live, Boolean::logicalOr);
            }
        }

        private static Set<String> strings(Object node) {
            Set<String> found = new HashSet<>();
            collect(node, found);
            return found;
        }

        private static void collect(Object node, Set<String> found) {
            if (node instanceof String text) found.add(text);
            else if (node instanceof java.util.Collection<?> items) items.forEach(item -> collect(item, found));
            else if (node instanceof Map<?, ?> entries) {
                collect(entries.keySet(), found);
                collect(entries.values(), found);
            } else if (node instanceof java.util.Optional<?> option) option.ifPresent(value -> collect(value, found));
            else if (node instanceof Record record) parts(record).forEach(part -> collect(part, found));
        }

        private static ArrowFlow of(VarState binding, Scope scope, IdentityHashMap<Ast.Stmt, Set<String>> index) {
            for (Scope at = scope; at != null; at = at.parent) {
                for (Map.Entry<String, VarState> local : at.locals.entrySet()) {
                    if (local.getValue() == binding) return new ArrowFlow(local.getKey(), at.body, index);
                }
            }
            return new ArrowFlow(binding.debugName, null, index);
        }

        private boolean known(Object place) { return read.containsKey(place); }

        private boolean unread(Object place) {
            return !readLater && Boolean.FALSE.equals(read.get(place));
        }

        private boolean mayRead(String where, Ast.TryStmt attempted) {
            return !Boolean.FALSE.equals(aroundTry.get(where).get(attempted)) || readLater;
        }

        private boolean before(List<Ast.Stmt> body, boolean after, Exits exits) {
            boolean live = after;
            for (int i = body.size() - 1; i >= 0; i--) {
                Ast.Stmt stmt = body.get(i);
                if (stmt instanceof Ast.BreakStmt) live = exits.atBreak;
                else if (stmt instanceof Ast.ContinueStmt) live = exits.atContinue;
                else if (stmt instanceof Ast.ReturnStmt) live = exits.atReturn;
                else if (throwsAway(stmt)) live = exits.atError;
                read.merge(stmt, live, Boolean::logicalOr);
                live = before(stmt, live, exits) || exits.atError;
            }
            // Empty lists are one shared object.
            if (!body.isEmpty()) read.merge(body, live, Boolean::logicalOr);
            return live;
        }

        private static boolean throwsAway(Ast.Stmt stmt) {
            return stmt instanceof Ast.ExprStmt only && only.expression() instanceof Ast.RuntimeCallExpr call
                    && Set.of("throw", "$caught_rethrow").contains(call.operation());
        }

        /**
         * A loop over the value, or a pattern that names a part of it, uses the
         * value as long as its body runs. A loan must not change in there.
         */
        private boolean usedWhileRunning(Ast.Stmt stmt) {
            return switch (stmt) {
                case Ast.ForOfStmt loop -> names(loop.iterable());
                case Ast.ForOfDestructureStmt loop -> names(loop.iterable());
                case Ast.MatchStmt matched -> names(matched.subject()) && matched.arms().stream().anyMatch(arm ->
                        !(arm.pattern() instanceof Ast.WildcardPattern || arm.pattern() instanceof Ast.LiteralPattern));
                case Ast.IfStmt conditional -> conditional.branches().stream().anyMatch(branch -> namesPart(branch.condition()));
                case Ast.ForStmt loop -> namesPart(loop.condition());
                case Ast.DoWhileStmt loop -> namesPart(loop.condition());
                default -> false;
            };
        }

        private boolean namesPart(Object node) {
            if (node instanceof Ast.TypeTestExpr test && test.binding() != null || node instanceof Ast.PatternTestExpr) {
                return names(node);
            }
            if (node instanceof java.util.Collection<?> items) return items.stream().anyMatch(this::namesPart);
            return node instanceof Record record && parts(record).stream().anyMatch(this::namesPart);
        }

        /** The value of a statement with a try value in it that always runs, or null. */
        private static Ast.Expr valueWithTry(Ast.Stmt stmt) {
            Ast.Expr value = switch (stmt) {
                case Ast.BindingStmt bound -> bound.initializer();
                case Ast.ReturnStmt returned -> returned.value();
                case Ast.ExprStmt only when only.expression() instanceof Ast.AssignExpr assignment -> assignment.value();
                case Ast.ExprStmt only -> only.expression();
                default -> null;
            };
            if (arrowOperand(value) instanceof Ast.Expr source) value = source;
            return runsTry(value) ? value : null;
        }

        private static boolean runsTry(Ast.Expr value) {
            return value instanceof Ast.TryExpr || evaluated(value).stream().anyMatch(ArrowFlow::runsTry);
        }

        /** The operands that are always evaluated, in order, or none if this is not known. */
        private static List<Ast.Expr> evaluated(Ast.Expr value) {
            return switch (value) {
                case Ast.BinaryExpr binary when !Set.of("&&", "||", "??").contains(binary.operator()) ->
                        List.of(binary.left(), binary.right());
                case Ast.UnaryExpr unary -> List.of(unary.operand());
                case Ast.CastExpr cast -> List.of(cast.value());
                case Ast.NamedArgExpr argument -> List.of(argument.value());
                case Ast.MemberExpr member -> List.of(member.receiver());
                case Ast.IndexExpr index -> List.of(index.receiver(), index.index());
                case Ast.NewExpr made -> made.arguments();
                case Ast.ListExpr list -> list.elements();
                case Ast.TupleExpr tuple -> tuple.elements();
                case Ast.CallExpr call -> {
                    List<Ast.Expr> operands = new ArrayList<>(List.of(call.callee()));
                    operands.addAll(call.arguments());
                    yield operands;
                }
                case null, default -> List.of();
            };
        }

        /**
         * The same as {@code before}, for an expression. If an operand before a
         * try names the binding, the expression may still hold its value, so the
         * value counts as used in all of the try.
         */
        private boolean beforeValue(Ast.Expr value, boolean after, Exits exits, boolean held) {
            if (value instanceof Ast.TryExpr tried) {
                boolean replace = setsReplace;
                setsReplace = replace && !held;
                boolean live = before(tried.attempt(), after || held, exits);
                setsReplace = replace;
                return live;
            }
            if (!runsTry(value)) return after || names(value);
            List<Ast.Expr> operands = evaluated(value);
            boolean live = after;
            for (int i = operands.size() - 1; i >= 0; i--) {
                live = beforeValue(operands.get(i), live, exits, held || names(operands.subList(0, i)));
            }
            return live;
        }

        private boolean before(Ast.Stmt stmt, boolean after, Exits exits) {
            if (usedWhileRunning(stmt)) return true;
            if (valueWithTry(stmt) instanceof Ast.Expr value) {
                boolean next = after;
                if (stmt instanceof Ast.ExprStmt only && only.expression() instanceof Ast.AssignExpr assignment) {
                    boolean replaced = setsReplace && assignment.target() instanceof Ast.NameExpr target
                            && target.name().equals(name);
                    next = !replaced && (after || names(assignment.target()));
                }
                return beforeValue(value, next, exits, false);
            }
            return switch (stmt) {
                case Ast.BreakStmt ignored -> after;
                case Ast.ContinueStmt ignored -> after;
                case Ast.ReturnStmt returned -> after || names(returned);
                case Ast.ExprStmt only when setsReplace && only.expression() instanceof Ast.AssignExpr assignment
                        && assignment.target() instanceof Ast.NameExpr target && target.name().equals(name) ->
                        names(assignment.value());
                case Ast.BlockStmt block -> before(block.body(), after, exits);
                case Ast.IfStmt conditional -> {
                    boolean live = conditional.elseBody().isEmpty() ? after
                            : before(conditional.elseBody(), after, exits);
                    for (Ast.IfBranch branch : conditional.branches()) {
                        live |= before(branch.body(), after, exits);
                        live |= names(branch.condition());
                    }
                    yield live;
                }
                case Ast.MatchStmt matched -> {
                    boolean live = after || names(matched.subject());
                    for (Ast.MatchArm arm : matched.arms()) {
                        live |= before(arm.body(), after, exits);
                        live |= names(arm.pattern()) || names(arm.guard());
                    }
                    yield live;
                }
                case Ast.SwitchStmt switched -> {
                    boolean live = before(switched.defaultBody(), after, exits) || names(switched.subject());
                    for (Ast.SwitchCase arm : switched.cases()) {
                        live |= before(arm.body(), after, exits);
                        live |= names(arm.constants());
                    }
                    yield live;
                }
                case Ast.LoopStmt loop -> round(loop.body(), false, false, false, after, exits);
                case Ast.ForStmt loop -> round(loop.body(), names(loop.update()), names(loop.condition()),
                        loop.condition() != null, after, exits) || names(loop.initializer());
                case Ast.ForOfStmt loop -> round(loop.body(), false, false, true, after, exits)
                        || names(loop.iterable());
                case Ast.ForOfDestructureStmt loop -> round(loop.body(), false, false, true, after, exits)
                        || names(loop.iterable());
                case Ast.DoWhileStmt loop -> {
                    boolean condition = names(loop.condition());
                    boolean live = before(loop.body(), condition || after, new Exits(after, condition || after,
                            exits.atReturn, exits.atError));
                    if (live && !(condition || after)) {
                        live = before(loop.body(), true, new Exits(after, true, exits.atReturn, exits.atError));
                    }
                    yield live;
                }
                case Ast.TryStmt attempted -> {
                    Exits out = exits;
                    boolean next = after;
                    boolean thrown = exits.atError;
                    if (!attempted.finallyBody().isEmpty()) {
                        boolean left = after || exits.atBreak || exits.atContinue || exits.atReturn || exits.atError;
                        boolean cleanup = before(attempted.finallyBody(), left, exits);
                        aroundTry.get(FINALLY).merge(attempted, cleanup, Boolean::logicalOr);
                        aroundTry.get(LEFT).merge(attempted, exits.atBreak || exits.atContinue, Boolean::logicalOr);
                        out = new Exits(cleanup, cleanup, cleanup, cleanup);
                        next = cleanup;
                        thrown = cleanup;
                    }
                    if (attempted.hasCatch()) thrown |= before(attempted.catchBody(), next, out);
                    aroundTry.get(THROWN).merge(attempted, thrown, Boolean::logicalOr);
                    yield before(attempted.body(), next,
                            new Exits(out.atBreak, out.atContinue, out.atReturn, thrown)) || thrown;
                }
                case Ast.ExprStmt simple -> after || names(simple);
                case Ast.BindingStmt simple -> after || names(simple);
                case Ast.DestructureStmt simple -> after || names(simple);
                case Ast.DeferStmt simple -> after || names(simple);
                case Ast.YieldStmt simple -> after || names(simple);
                case Ast.LocalTypeDeclStmt simple -> after || names(simple);
                default -> after || names(stmt)
                        || exits.atBreak || exits.atContinue || exits.atReturn;
            };
        }

        /** A loop that tests before each round, or never; {@code tests} tells whether it can end by itself. */
        private boolean round(List<Ast.Stmt> body, boolean update, boolean condition, boolean tests,
                              boolean after, Exits exits) {
            boolean start = condition || tests && after;
            boolean live = before(body, update || start, new Exits(after, update || start,
                    exits.atReturn, exits.atError));
            if (live && !(update || start)) {
                before(body, true, new Exits(after, true, exits.atReturn, exits.atError));
            }
            return live || start;
        }

        private boolean names(Object node) { return names(node, false, false); }

        /**
         * Whether a tree mentions the name, or with {@code onlyLater} mentions
         * it in code that runs later. Every string in the tree counts, so a
         * new kind of node can only keep a loan for longer.
         */
        private boolean names(Object node, boolean onlyLater, boolean later) {
            if (node instanceof String text) return text.equals(name) && (!onlyLater || later);
            if (node instanceof java.util.Collection<?> items) {
                for (Object item : items) if (names(item, onlyLater, later)) return true;
                return false;
            }
            if (node instanceof Map<?, ?> entries) {
                return names(entries.keySet(), onlyLater, later) || names(entries.values(), onlyLater, later);
            }
            if (node instanceof java.util.Optional<?> option) {
                return option.isPresent() && names(option.get(), onlyLater, later);
            }
            if (!(node instanceof Record record)) return false;
            later |= record instanceof Ast.LambdaExpr || record instanceof Ast.DeferStmt
                    || record instanceof Ast.TaskExpr || record instanceof Ast.TaskScopeStmt;
            for (Object part : parts(record)) if (names(part, onlyLater, later)) return true;
            return false;
        }

        /** Whether anything in a statement other than a read or a field may be a binding of the name. */
        private boolean bindsName(Object node) {
            if (node instanceof String text) return text.equals(name);
            if (node instanceof Ast.NameExpr) return false;
            if (node instanceof Ast.MemberExpr member) return bindsName(member.receiver());
            if (node instanceof java.util.Collection<?> items) return items.stream().anyMatch(this::bindsName);
            if (node instanceof Map<?, ?> entries) return bindsName(entries.keySet()) || bindsName(entries.values());
            if (node instanceof java.util.Optional<?> option) return option.isPresent() && bindsName(option.get());
            return node instanceof Record record && parts(record).stream().anyMatch(this::bindsName);
        }

        private static final ClassValue<java.lang.reflect.Method[]> PARTS = new ClassValue<>() {
            @Override protected java.lang.reflect.Method[] computeValue(Class<?> type) {
                return java.util.Arrays.stream(type.getRecordComponents())
                        .filter(part -> !part.getType().isPrimitive() && !part.getType().isEnum())
                        .map(java.lang.reflect.RecordComponent::getAccessor)
                        .toArray(java.lang.reflect.Method[]::new);
            }
        };

        private static List<Object> parts(Record record) {
            List<Object> parts = new ArrayList<>();
            for (java.lang.reflect.Method part : PARTS.get(record.getClass())) {
                try {
                    Object value = part.invoke(record);
                    if (value != null) parts.add(value);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException("cannot read " + record.getClass(), failure);
                }
            }
            return parts;
        }
    }

    /**
     * Ends the {@code <-} loans whose binding is not read any more from
     * {@code place}: after a statement, or from the start of a block. A binding
     * that something else was borrowed or matched from stays lent.
     */
    private void endUnusedArrowLoans(Scope scope, Object place) {
        if (arrowBorrowers.isEmpty()) return;
        List<VarState> visible = null;
        boolean again = true;
        while (again) {
            again = false;
            for (VarState state : arrowBorrowers) {
                if (!state.borrowLease || state.immutableBorrows > 0 || state.mutableBorrowed
                        || jointLoanInUse(state) || !state.arrowFlow.unread(place)) continue;
                if (visible == null) visible = scope.visibleStates();
                if (visible.stream().anyMatch(other -> other != state
                        && (other.borrowSource == state || other.aliasSource == state
                            || other.aggregateSources.contains(state)))) continue;
                releaseArrowLease(state);
                state.setMoved(true);
                state.arrowEnded = true;
                again = true;
            }
        }
    }

    /** A later {@code set} ends the loan: the binding can own a value again. */
    private void endArrowLoan(VarState borrower) {
        releaseArrowLease(borrower);
        borrower.ownAgain();
    }

    /**
     * A loan may start or end only where {@link ArrowFlow} follows the paths:
     * not in a closure, a task, a select arm or a scope of its own.
     */
    private void requireKnownLoanChange(Ast.AssignExpr assignment, String name, VarState state, Scope scope) {
        ArrowFlow flow = state.arrowFlow;
        if (flow == null) flow = state.arrowFlow = ArrowFlow.of(state, scope, arrowNames);
        if (arrowStatement == null || assignment != arrowStatement.expression() || !flow.known(arrowStatement)) {
            throw error(E_LIFETIME, "'" + name + "' can start or end a loan only in the block that declares it"
                    + " and in the branches and loops of that block; use take! or copy! here");
        }
        // The checks of a closure or defer did not know this loan.
        int at = 0;
        while (at < flow.block.size() && flow.block.get(at) != arrowStatement) at++;
        boolean direct = at < flow.block.size();
        if (direct ? flow.deferred.subList(0, at).contains(true) : flow.readLater) {
            throw error(E_LIFETIME, "'" + name + "' cannot start a loan: "
                    + (direct ? "an earlier" : "a") + " closure or defer in this block"
                    + (direct ? " still" : "") + " uses it");
        }
        for (VarState other : scope.visibleStates()) {
            if (other != state && ownershipRoot(other) == state) {
                throw error(E_BORROW, "cannot assign '" + name + "' while a pattern or condition names its value");
            }
        }
    }

    private void checkBinding(Ast.BindingStmt binding, Scope scope) {
        if (arrowOperand(binding.initializer()) instanceof Ast.Expr source) {
            BorrowPlace place = arrowLoan(source, scope);
            if (place != null) {
                Ast.TypeRef owned = place.type().isBorrow() ? place.type().borrowedTarget() : place.type();
                if (containsMutexGuardType(owned) || containsBorrowType(owned)) {
                    throw error(E_LIFETIME, "a guard or a value that holds a loan cannot be lent with <-");
                }
                VarState state = new VarState(binding.declaredType() == null ? owned : binding.declaredType(),
                        binding.mutableReferent(), binding.kind() == Ast.BindingKind.LET,
                        ValueKind.MOVE_ONLY, Origin.LOCAL);
                scope.define(binding.name(), state);
                lendTo(state, place, scope);
                return;
            }
        }
        if (binding.initializer() instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("$stdin_flow_subscribe")) {
            if (scope.visibleStates().stream().anyMatch(plan -> plan.linePlan && plan.lineStdin && !plan.moved))
                throw error(E_LIFETIME, "Flow: stdin retained by another subscription or plan");
            for (Ast.Expr argument : runtime.arguments()) checkExpr(argument, scope, false);
            VarState flow = new VarState(Ast.TypeRef.simple("$FlowSubscription"), true, false,
                    ValueKind.MOVE_ONLY, Origin.LOCAL);
            flow.linePlan = true;
            flow.lineStdin = true;
            flow.linePlanLoopDepth = loopDepth;
            scope.define(binding.name(), flow);
            return;
        }
        if (isLinePlanFactory(binding.initializer(), scope)) {
            bindLinePlan(binding, scope);
            return;
        }
        Ast.Expr sourceExpression = binding.initializer();
        if (sourceExpression instanceof Ast.RuntimeCallExpr moved && moved.operation().equals("take")
                && moved.arguments().size() == 1) sourceExpression = moved.arguments().getFirst();
        VarState priorTaskOwner = sourceExpression instanceof Ast.NameExpr source
                ? scope.lookup(source.name()) : null;
        boolean explicitReceipt = sourceExpression instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member && (member.member().equals("get_ready")
                    || member.member().equals("from_task") && member.receiver() instanceof Ast.NameExpr factory
                        && factory.name().equals("Future"));
        boolean recursiveLambda = binding.initializer() instanceof Ast.LambdaExpr;
        VarState placeholder = null;
        if (recursiveLambda) {
            placeholder = new VarState(
                    binding.declaredType() == null ? Ast.TypeRef.inferred() : binding.declaredType(),
                    binding.mutableReferent(),
                    binding.kind() == Ast.BindingKind.LET,
                    ValueKind.MOVE_ONLY,
                    Origin.LOCAL);
            scope.define(binding.name(), placeholder);
        }

        if (binding.initializer() instanceof Ast.NameExpr sourceName) {
            VarState source = scope.lookup(sourceName.name());
            if (source != null && source.type != null
                    && !source.type.isBorrow() && source.type.name().equals("Map")
                    && source.type.arguments().size() == 2) {
                throw error(E_MOVE_UNPROVEN, "affine Map<K,V> aliases require explicit rt take");
            }
        }
        ValueInfo value;
        boolean inferredFieldView = false;
        boolean lentAlias = binding.initializer() instanceof Ast.NameExpr field
                && scope.lookup(field.name()) instanceof VarState lent && lent.lentField;
        boolean requestFuture = directSourceRequest(binding.initializer(), scope);
        if (requestFuture) {
            if (binding.kind() != Ast.BindingKind.VAL || binding.declaredType() != null)
                throw error(E_LIFETIME, "typed request: pending request requires an inferred fixed val");
            Ast.CallExpr previous = admittedRequestCall;
            admittedRequestCall = (Ast.CallExpr) binding.initializer();
            try { value = checkExpr(binding.initializer(), scope, true); }
            finally { admittedRequestCall = previous; }
        } else if (binding.initializer() instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("borrow")) {
            if (runtime.arguments().size() != 1) {
                throw error(E_ARITY, "rt borrow expects exactly one argument");
            }
            BorrowPlace place = borrowPlace(runtime.arguments().getFirst(), scope);
            beginPersistentBorrow(place.owner(), false);
            value = new ValueInfo(
                    loanType(place.type(), false),
                    ValueKind.IMM_BORROW,
                    ownershipRoot(place.owner()),
                    true);
        } else if (binding.initializer() instanceof Ast.UnaryExpr unary && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
            // Legacy compatibility only. Canonical source uses rt borrow.
            boolean mutableBorrow = unary.operator().equals("&mut");
            BorrowPlace place = mutableBorrow
                    ? mutableBorrowPlace(unary.operand(), scope) : borrowPlace(unary.operand(), scope);
            beginPersistentBorrow(place.owner(), mutableBorrow);
            value = new ValueInfo(
                    loanType(place.type(), mutableBorrow),
                    mutableBorrow ? ValueKind.MUT_BORROW : ValueKind.IMM_BORROW,
                    ownershipRoot(place.owner()),
                    true);
        } else if (binding.initializer() instanceof Ast.LambdaExpr lambda) {
            // A typed function binding is a proven contextual lambda signature.
            // Ownership must resolve the same inferred loan as TypeChecker;
            // treating borrow<$infer$> as a real owner would lose field checks.
            value = checkLambda(lambda, scope, binding.name(), binding.declaredType());
        } else {
            localFieldView = binding.initializer();
            // A second name for a field that an arm only reads is a loan too.
            value = checkExpr(binding.initializer(), scope, !lentAlias);
            if (isBorrowValue(value) && binding.initializer() instanceof Ast.CallExpr call) {
                if (value.borrowSource == null) {
                    value = inferredFieldView(call, scope, value);
                    inferredFieldView = value.borrowSource != null;
                } else if (call.callee() instanceof Ast.NameExpr name && scope.lookup(name.name()) == null) {
                    Ast.FunctionDecl target = findFunction(name.name(), call.arguments().size());
                    inferredFieldView = target != null && target.namedLifetimes() != null;
                }
            }
        }

        if (recursiveLambda) {
            placeholder.type = binding.declaredType() == null ? value.type : binding.declaredType();
            placeholder.kind = value.kind;
            placeholder.borrowSource = value.borrowSource;
            // A directly checked, non-rebindable, capture-free callback with an
            // explicit void-returning signature has no acquired loan merely
            // because its FUTURE invocation accepts borrowed parameters.
            // Do not infer this for incoming/captured/rebindable function
            // values, containers, aliases, or nonlexical callback shapes.
            Ast.LambdaExpr lambda = (Ast.LambdaExpr) binding.initializer();
            Ast.TypeRef signature = binding.declaredType();
            placeholder.captureFreeCallbackSignature =
                    !placeholder.rebindable
                    && value.kind == ValueKind.MOVE_ONLY && value.borrowSource == null
                    && signature != null && !signature.isBorrow()
                    && (signature.name().equals("Fnc") || signature.name().equals("Function"))
                    && signature.arguments().size() == lambda.parameters().size() + 1
                    && signature.arguments().getLast().equals(Ast.TypeRef.simple("void"))
                    && !lambda.nonLexical() && !scope.descendantsNonLexical()
                    && collectCaptures(lambda, scope, binding.name()).values.isEmpty();
            placeholder.directScalarWriteCallback = placeholder.captureFreeCallbackSignature
                    && directScalarWriteCallback(lambda, signature);
            return;
        }

        boolean readonlyRecord = value.type.isReadonlyRecordType();
        // Only a fresh record literal (no other alias) may be bound by a
        // writable-referent binding; its readonly type still rejects writes.
        if (readonlyRecord && binding.mutableReferent()
                && !(binding.initializer() instanceof Ast.ObjectExpr)) {
            throw error(E_MUTABILITY, "readonly structural records cannot gain mutable bindings or aliases");
        }

        // A whole move-only owner may transfer from a read-only binding into a
        // new mutable owner. A field/index projection is different: ordinary
        // projection is an aliasing read and does not invalidate the containing
        // owner. Therefore a mutable projected alias needs mutable authority at
        // the projection's receiver/root or it would launder write access
        // through an immutable alias.
        if (binding.mutableReferent() && value.kind != ValueKind.COPY
                && !isPrimitiveCopyType(binding.declaredType())
                && freeVariant(binding.initializer(), scope) == null) {
            if (binding.initializer() instanceof Ast.MemberExpr member) {
                ensureMutableReceiver(member.receiver(), scope, "mutable projected alias");
            } else if (binding.initializer() instanceof Ast.IndexExpr indexed) {
                ensureMutableReceiver(indexed.receiver(), scope, "mutable projected alias");
            }
        }

        value = retainBorrowForBinding(value);
        Ast.TypeRef storedType = binding.declaredType() == null
                || (binding.declaredType().equals(Ast.TypeRef.simple("SelectResult"))
                    && value.type.equals(lineSelectType("SelectResult")))
                ? value.type : binding.declaredType();
        String shortAlias = validatedShortAliases.get(binding);
        String inferredAlias = binding.inferredTypeName() == null
                ? shortAlias : binding.inferredTypeName();
        if (inferredAlias != null) {
            // The typechecker proves that short syntax creates a fresh alias;
            // the ownership checker must not reinterpret opaque nominal names
            // or trust a guess based only on capitalization.
            if (shortAlias != null
                    && (binding.inferredTypeName() != null
                        || binding.kind() != Ast.BindingKind.CONST
                        || binding.mutableReferent()
                        || binding.declaredType() == null
                        || !binding.declaredType().name().equals(shortAlias)
                        || !((binding.initializer() instanceof Ast.ObjectExpr object
                              && object.inferredAggregate())
                             || (binding.initializer() instanceof Ast.TupleExpr tuple
                                 && !tuple.elements().isEmpty())))) {
                throw error(E_UNSUPPORTED, "invalid validated short inferred type alias");
            }
            if (value.type.name().equals("$infer$")
                    || shortAlias != null && !(value.type.isClosedAggregateType()
                            || value.type.isTupleType())) {
                throw error(E_UNSUPPORTED, "cannot bind inferred alias '" + inferredAlias
                        + "' to an unknown or non-aggregate ownership type");
            }
            scope.defineInferredType(inferredAlias, value.type);
            storedType = value.type;
        } else if (binding.declaredType() != null) {
            Ast.TypeRef scoped = scope.lookupInferredType(binding.declaredType().name());
            if (scoped != null) storedType = scoped;
        }
        if (readonlyRecord && storedType.isRecordType() && !storedType.isReadonlyRecordType()) {
            storedType = Ast.TypeRef.readonlyRecordType(storedType.recordMembers());
        }
        // The receiver is a loan whose method-scope type is spelled plainly. An
        // unannotated alias keeps that loan; naming an owned type still fails.
        if (binding.declaredType() == null && inferredAlias == null
                && binding.initializer() instanceof Ast.NameExpr receiver
                && receiver.name().equals("self")
                && isBorrowValue(value) && !storedType.isBorrow()) {
            storedType = loanType(storedType, value.kind == ValueKind.MUT_BORROW);
        }
        if (lentAlias && !storedType.isBorrow()) storedType = loanType(storedType, false);
        if (isBorrowValue(value) && !storedType.isBorrow()) {
            throw error(E_LIFETIME, "borrowed value cannot be bound as an owned type; preserve the borrowed type and lifetime");
        }
        if (binding.kind() == Ast.BindingKind.LET && containsMutexGuardType(storedType)) {
            throw error(E_GUARD, "guard-bearing values are linear and cannot use let; bind them once with val");
        }
        if (!storedType.isBorrow() && containsBorrowType(storedType)) {
            throw error(E_LIFETIME, "owned binding '" + binding.name()
                    + "' cannot retain a nested borrowed reference without explicit container lifetimes");
        }

        ValueKind storedKind = binding.declaredType() == null || lentAlias ? value.kind : kindOfType(storedType);
        VarState state = new VarState(
                storedType,
                binding.mutableReferent(),
                binding.kind() == Ast.BindingKind.LET,
                storedKind,
                Origin.LOCAL);
        state.borrowSource = value.borrowSource;
        state.borrowLease = value.borrowLease;
        state.lentField = lentAlias;
        state.inferredFieldView = inferredFieldView;
        state.operatorValue = storedKind == ValueKind.COPY && operatorValue(binding.initializer(), scope);
        // Only a checked, live lease can survive a call in the report.
        if (borrowReportResultLoans != null && inferredFieldView && state.borrowLease
                && state.kind == ValueKind.IMM_BORROW && !state.rebindable
                && state.borrowSource != null && state.borrowSource.origin == Origin.LOCAL
                && binding.initializer() instanceof Ast.CallExpr call) {
            Ast.Expr source = null;
            if (call.callee() instanceof Ast.MemberExpr member) {
                source = member.receiver();
            } else if (call.callee() instanceof Ast.NameExpr name) {
                Ast.FunctionDecl fn = findFunction(name.name(), call.arguments().size());
                if (fn != null && fn.namedLifetimes() != null
                        && fn.body().size() == 1 && fn.body().getFirst() instanceof Ast.ReturnStmt ret
                        && ret.value() instanceof Ast.NameExpr result) {
                    for (int i = 0; i < fn.parameters().size(); i++) {
                        if (fn.parameters().get(i).name().equals(result.name())) source = DirectNamedCallV1.parameterOrder(fn.parameters(), call.arguments()).get(i);
                    }
                } else if (fn != null && fn.namedLifetimes() == null && call.arguments().size() == 1)
                    source = DirectNamedCallV1.sourceArguments(call).getFirst();
            }
            Ast.Expr place = source;
            if (source instanceof Ast.RuntimeCallExpr op && op.operation().equals("borrow")
                    && op.arguments().size() == 1) place = op.arguments().getFirst();
            if (place instanceof Ast.NameExpr owner && scope.lookup(owner.name()) == state.borrowSource)
                borrowReportResultLoans.put(binding, new BorrowReportV1.ResultLoan(source, owner.name(), storedType));
        }
        state.sourceRequestFuture = requestFuture;
        state.taskResultTaken = priorTaskOwner != null && ownershipRoot(priorTaskOwner).taskResultTaken;
        state.taskResultReceipt = storedType.name().equals("Future") && (explicitReceipt
                || sourceExpression instanceof Ast.TaskExpr task && !task.typedCountedSelectI64()
                        && !task.typedDefaultSelectI64()
                || priorTaskOwner != null && ownershipRoot(priorTaskOwner).taskResultReceipt);
        if (binding.kind() == Ast.BindingKind.CONST && storedType.name().equals("TaskFuture"))
            throw error(E_CONST, "TaskFuture and affine task receipts cannot be const");
        if (binding.kind() == Ast.BindingKind.CONST) {
            Object directSelector = directComputedIndexConstant(binding);
            state.computedIndexConstant = directSelector != null
                    ? directSelector
                    : computedIndexConstant(binding.initializer(), scope);
        }
        scope.define(binding.name(), state);
        if (loanV3 != null && loanV3.active()) {
            Ast.NameExpr operand = directLoanOperandV3(binding);
            VarState root = operand == null ? null : scope.lookup(operand.name());
            if (root == null || root.origin != Origin.PARAM || root.kind != ValueKind.MOVE_ONLY
                    || root.aliasSource != null || state.borrowSource != root || !state.borrowLease
                    || state.rebindable || state.aliasSource != null
                    || state.kind != ValueKind.IMM_BORROW && state.kind != ValueKind.MUT_BORROW
                    || (state.kind == ValueKind.MUT_BORROW ? !root.mutableBorrowed : root.immutableBorrows <= 0)) {
                loanV3.unsupported();
            } else loanV3.borrow(root, state, state.kind == ValueKind.MUT_BORROW);
        }
    }

    /**
     * Conservative migration gate for static select write payloads.
     * The existing move observer sees moves even in branch-local CFG paths
     * whose state is restored during analysis. Do not use the final moved
     * bit alone as evidence that arming a candidate was non-consuming.
     * This does not prove effect purity, dynamic select or runtime settlement.
     */
    private ValueInfo checkSelectWriteWithoutOuterMove(
            Ast.Expr expression, Scope scope, boolean consuming) {
        Map<VarState, StateSnapshot> entry = stateSnapshot(scope);
        Map<VarState, Set<String>> observed = new IdentityHashMap<>();
        tryMoveObservers.add(observed);
        ValueInfo result;
        try {
            result = checkExpr(expression, scope, consuming);
        } finally {
            tryMoveObservers.removeLast();
        }
        if (observed.keySet().stream().anyMatch(entry::containsKey)) {
            throw error(E_MOVE_UNPROVEN,
                    "select write requires a selected-only ownership reservation; "
                            + "outer owner moves are not supported in this profile");
        }
        if (isBorrowValue(result) || containsBorrowType(result.type)) {
            throw error(E_ACTOR_LOAN_ESCAPE, "select write cannot transport a borrowed payload");
        }
        return result;
    }

    // The bounded parser admits only scalar elements and synchronous, pure clauses.
    // Keep each source loan live through every dependent clause. A first-source
    // take precedes the loop snapshot, while a move in a repeated body is illegal.
    private ValueInfo checkListClause(Ast.CompBody body, int index, Scope scope) {
        if (index == body.qualifiers().size()) {
            ValueInfo item = checkExpr(body.projection().value(), scope, true);
            requireOwnedDispatchResult(item, "list projection");
            if (item.kind != ValueKind.COPY || containsMutexGuardType(item.type))
                throw error(E_LIFETIME, "list projection requires an owned scalar");
            return new ValueInfo(new Ast.TypeRef("List", List.of(item.type), false),
                    ValueKind.MOVE_ONLY, null);
        }
        Ast.CompQualifier clause = body.qualifiers().get(index);
        if (clause instanceof Ast.CompWhen guard) {
            checkExpr(guard.predicate(), scope, false);
            return checkListClause(body, index + 1, scope);
        }
        Ast.CompFor generator = (Ast.CompFor) clause;
        ValueInfo iterable = checkExpr(generator.source(), scope, false);
        Ast.TypeRef type = iterable.type.isBorrow() ? iterable.type.borrowedTarget() : iterable.type;
        if (iterable.kind == ValueKind.MUT_BORROW || type.arguments().size() != 1
                || !(type.name().equals("List") || type.name().equals("Array")))
            throw error(E_UNSUPPORTED, "list generator requires a list or shared list loan");
        VarState owner = generator.source() instanceof Ast.NameExpr name
                ? scope.lookup(name.name()) : iterable.borrowSource;
        Scope bodyScope = new Scope(scope);
        Map<VarState, Set<String>> before = movedSnapshot(scope);
        if (owner != null) beginPersistentBorrow(owner, false);
        try {
            Ast.TypeRef element = iterableElementType(type, false);
            bodyScope.define(generator.binder(), new VarState(element, false, false,
                    kindOfType(element), Origin.LOCAL));
            ValueInfo result = checkListClause(body, index + 1, bodyScope);
            rejectLoopMoves(before);
            return result;
        } finally {
            bodyScope.close();
            if (owner != null) ownershipRoot(owner).immutableBorrows--;
        }
    }

    private ValueInfo checkExpr(Ast.Expr expr, Scope scope, boolean consuming) {
        requireNotWalkedForWriting(expr, scope);
        if (expr instanceof Ast.TryExpr tried) return checkTryValue(tried, scope, consuming);
        if (expr instanceof Ast.MatchExpr match) {
            Ast.TypeRef scrutineeType = syntacticType(match.subject(), scope);
            boolean recoverableWrite = isTryWriteResult(scrutineeType);
            if (recoverableWrite && match.arms().stream().anyMatch(a -> a.guard() != null)) {
                throw error(E_UNSUPPORTED, "TryWriteResult match guards are not supported until guarded ownership rollback is proven");
            }
            if (isTake(match.subject())) takenSubjects.add(match.subject());
            ValueInfo subject = checkExpr(match.subject(), scope, recoverableWrite);
            VarState source = recoverableWrite ? null
                    : matchedOwner(match.subject(), subject.type, scope);
            Map<VarState, StateSnapshot> base = stateSnapshot(scope);
            List<Map<VarState, StateSnapshot>> exits = new ArrayList<>();
            Map<VarState, StateSnapshot> nextArm = base;
            ValueInfo result = null;
            for (Ast.MatchValueArm arm : match.arms()) {
                restoreState(nextArm);
                Scope armScope = new Scope(scope);
                Map<VarState, StateSnapshot> afterGuard = nextArm;
                boolean lends = false;
                try {
                    lends = openArm(arm.pattern(), match.subject(), subject.type, source, armScope);
                    if (arm.guard() != null) {
                        checkGuard(arm.guard(), armScope);
                        afterGuard = stateSnapshot(scope);
                    }

                    int previousLoopDepth = loopDepth;
                    loopDepth = 0;
                    try {
                        for (Ast.Stmt statement : arm.prefixStatements()) {
                            checkStatement(
                                    statement,
                                    armScope,
                                    Ast.TypeRef.simple("void"));
                        }
                    } finally {
                        loopDepth = previousLoopDepth;
                    }

                    ValueInfo value = checkExpr(arm.value(), armScope, consuming);
                    // Do not let branch-scoped loans become expression values:
                    // a returned borrow could outlive its pattern bindings.
                    requireOwnedDispatchResult(value, "value match");
                    result = result == null ? value : joinOwnedDispatchResults(result, value);
                } finally {
                    if (lends) lentPlaces.removeLast();
                    armScope.close();
                }
                exits.add(stateSnapshot(scope));
                if (arm.guard() != null) {
                    nextArm = joinGuardFalsePathMoves(nextArm, afterGuard);
                }
            }
            if (!alwaysMatches(match.arms().stream().filter(arm -> arm.guard() == null).map(Ast.MatchValueArm::pattern).toList()))
                exits.add(nextArm); // no arm may match
            mergeBranchState(base, exits);
            return result;
        }
        if (expr instanceof Ast.WithExpr update) {
            // Reprove copyability independently: the ownership checker may
            // be invoked directly without type-checker provenance.
            ValueInfo source = checkExpr(update.source(), scope, false);
            boolean recordCopy = source.type != null
                    && source.type.isReadonlyRecordType()
                    && isCopyType(source.type)
                    && source.kind == ValueKind.COPY
                    && source.borrowSource == null;
            boolean nominalCopy = source.type != null
                    && withCopyEligibleClass(source.type)
                    && source.kind == ValueKind.MOVE_ONLY
                    && source.borrowSource == null
                    && update.source() instanceof Ast.RuntimeCallExpr ownership
                    && (ownership.operation().equals("copy")
                            || ownership.operation().equals("take"));
            if (!recordCopy && !nominalCopy) {
                throw error(E_UNSUPPORTED, "with requires an owned readonly Copy record or "
                        + "explicit rt copy/take of a certified immutable scalar-field class");
            }
            Map<String, Ast.TypeRef> fields = new LinkedHashMap<>();
            if (recordCopy) fields.putAll(source.type.recordMembers());
            else {
                Ast.ClassDecl klass = findClass(source.type.name());
                for (Ast.FieldDecl field : klass.fields()) {
                    fields.put(field.name(), field.type());
                }
            }
            for (Ast.WithField change : update.changes()) {
                Ast.TypeRef slot = fields.get(change.name());
                if (slot == null) {
                    throw error(E_UNKNOWN, "unknown with field '" + change.name() + "'");
                }
                if (!isCopyType(slot) || containsMutexGuardType(slot)) {
                    throw error(E_UNSUPPORTED, "with field '" + change.name()
                            + "' is not a verified Copy field");
                }
                ValueInfo replacement = checkExpr(change.value(), scope, true);
                if (replacement.kind != ValueKind.COPY
                        || replacement.borrowSource != null
                        || isBorrowValue(replacement)
                        || containsMutexGuardType(replacement.type)) {
                    throw error(E_BORROW, "with replacement '" + change.name()
                            + "' must be an owned Copy value, never a borrow or guard");
                }
            }
            return new ValueInfo(source.type,
                    recordCopy ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
        }
        if (expr instanceof Ast.ClosedRecurExpr) {
            // Plan construction independently proves closed Copy primitive operands.
            return new ValueInfo(inferLiteralType(0L), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.LiteralExpr literal) {
            return new ValueInfo(inferLiteralType(literal.value()), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            if (state != null) requireNoLinePlanAlias(state, scope);
            if (state == null && name.name().equals("None")) {
                return new ValueInfo(
                        new Ast.TypeRef("Option", List.of(Ast.TypeRef.inferred()), false),
                        ValueKind.MOVE_ONLY,
                        null);
            }
            if (state == null) {
                recordFunctionValue(name.name());
                return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.COPY, null); // function/module/global
            }
            state.debugName = name.name();
            if (state.sourceRequestFuture) throw error(E_LIFETIME,
                    "typed request: pending reply can only be awaited by its owning source task");
            requireUsable(state, name.name(), false, reachesPart.contains(name));
            if (consuming && state.type.name().equals("$TelemetrySpan")) {
                throw error(E_LIFETIME, "lexical telemetry span handle cannot escape via assignment, return, or ownership transfer");
            }
            if (consuming && state.lentField) {
                Ast.TypeRef field = state.type.borrowedTarget();
                if (!requireCopyableCopies(field)) throw lentField(state, name.name());
                return new ValueInfo(field, ValueKind.MOVE_ONLY, null);
            }
            if (consuming && initializingClass != null && name.name().equals("self")) {
                throw error(E_INIT, "partially initialized constructor self cannot escape");
            }
            if (consuming && isActorConfinedBorrow(state)) {
                throw error(E_ACTOR_LOAN_ESCAPE, "actor self is a non-escapable mailbox capability; access its fields/methods inside the actor turn");
            }
            if (consuming && mutexCriticalSectionDepth > 0 && state.kind == ValueKind.MUT_BORROW) {
                throw error(E_BORROW, "protected with_lock/recover state cannot be moved by value; use it through its &mut critical-section borrow");
            }
            if (consuming && state.kind == ValueKind.MOVE_ONLY) move(state, name.name());
            boolean transferredBorrowLease = false;
            VarState provenance = state.borrowSource;
            if (provenance == null && isIncomingBorrow(state)) provenance = state;
            if (consuming && state.kind == ValueKind.MUT_BORROW) {
                move(state, name.name());
                transferredBorrowLease = state.borrowLease;
                state.borrowLease = false;
            }
            if (borrowMirAudit != null && consuming) {
                if (state.kind == ValueKind.COPY) {
                    borrowMirAudit.readCopyParameter(ownershipRoot(state));
                } else if (borrowMirAudit.affineReturns() && state.kind == ValueKind.MOVE_ONLY
                        && ownershipRoot(state) == state && state.moved
                        && state.aggregateSources.isEmpty() && !state.type.isBorrow()
                        && state.borrowSource == null && !state.borrowLease) {
                    // The ordinary move() above already checked and consumed this exact root.
                    // All non-direct-return statements remain unavailable in this profile.
                    borrowMirAudit.moveReturnedParameter(state);
                } else {
                    borrowMirAudit.unsupported("affine consumption or borrowed return not modeled");
                }
            }
            return new ValueInfo(state.type, state.kind, provenance, transferredBorrowLease);
        }
        if (expr instanceof Ast.TrapExpr trapped) {
            ValueInfo value = checkExpr(trapped.expression(), scope, true);
            if (isBorrowValue(value) || containsBorrowType(value.type) || containsMutexGuardType(value.type))
                throw error(E_LIFETIME, "trap cannot package a borrow or MutexGuard without proven scoped lifetime");
            Ast.TypeRef result = trappedType(trapped, value.type);
            return new ValueInfo(result, kindOfType(result), null);
        }
        if (expr instanceof Ast.UnaryExpr unary) {
            if (unary.operator().equals("&") || unary.operator().equals("&mut")) {
                if (initializingClass != null
                        && unary.operand() instanceof Ast.NameExpr selfName
                        && selfName.name().equals("self")) {
                    throw error(E_INIT, "constructor cannot borrow partially initialized self");
                }
                boolean mutable = unary.operator().equals("&mut");
                BorrowPlace place = mutable
                        ? mutableBorrowPlace(unary.operand(), scope) : borrowPlace(unary.operand(), scope);
                validateBorrow(place.owner(), mutable);
                return new ValueInfo(loanType(place.type(), mutable), mutable ? ValueKind.MUT_BORROW : ValueKind.IMM_BORROW, ownershipRoot(place.owner()));
            }
            return checkExpr(unary.operand(), scope, false);
        }
        if (expr instanceof Ast.RuntimeCallExpr runtime) {
            if (runtime.operation().equals("$sort_keys"))
                return new ValueInfo(Ast.TypeRef.simple("$SortKeys"), ValueKind.COPY, null);
            if (runtime.operation().equals("$sort_key")) {
                for (Ast.Expr operand : runtime.arguments()) checkExpr(operand, scope, false);
                return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
            }
            if (runtime.operation().equals("$source_actor_pipe")) {
                if (currentInstanceMethodOwner != null || lambdaBodyDepth != 0)
                    throw error(E_BORROW, "actor pipeline requires root source callable");
                checkExplicitSuspension(scope, "actor pipe setup");
                for (int i = 0; i < runtime.arguments().size() - 1; i++) {
                    Ast.Expr operand = runtime.arguments().get(i);
                    if (operand instanceof Ast.NameExpr name) {
                        ValueInfo ref = checkExpr(name, scope, false);
                        if (!isVerifiedActorReference(ref.type) || isBorrowValue(ref))
                            throw error(E_BORROW, "actor pipe requires actor reference capability");
                    }
                }
                return new ValueInfo(new Ast.TypeRef("Result", List.of(Ast.TypeRef.simple("PipeHandle"),
                        Ast.TypeRef.simple("PipeSetupError")), false), ValueKind.MOVE_ONLY, null);
            }
            if (dev.oreslang.runtime.SealedScalarState.isGuard(runtime.operation())) {
                if (dev.oreslang.runtime.SealedOwnedState.selected(currentInstanceMethodOwner)) {
                    var projection = dev.oreslang.runtime.SealedOwnedState.projection(currentInstanceMethodOwner, runtime);
                    if (projection != null) {
                        Scope scoped = new Scope(scope);
                        try {
                            for (var entry : projection.slots().entrySet()) {
                                Ast.TypeRef type = entry.getValue().type();
                                if (!isCopyType(type)) throw error(E_COPY_UNPROVEN, "state snapshot requires Copy fields");
                                scoped.define(entry.getKey(), new VarState(type, false, ValueKind.COPY, Origin.PARAM));
                            }
                            ValueInfo result = checkExpr(projection.value(), scoped, false);
                            // Only equality projections reach this arm. Both
                            // operands were checked for live read authority.
                            if (projection.value() instanceof Ast.BinaryExpr && result.kind == ValueKind.COPY)
                                return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
                            if (result.type == null || isBorrowValue(result) || result.borrowSource != null
                                    || !safeSealedOwner(result.type, new HashSet<>()))
                                throw error(E_LIFETIME, "state snapshot requires an independent result");
                            return result;
                        } finally {
                            scoped.close();
                        }
                    }
                    var guarded = dev.oreslang.runtime.GuardedStateCalls.site(currentInstanceMethodOwner, runtime);
                    if (guarded != null) {
                        Scope scoped = new Scope(scope);
                        Ast.TypeRef loan = Ast.TypeRef.borrowed(guarded.field().type(), guarded.write());
                        scoped.define(dev.oreslang.runtime.GuardedStateCalls.LOAN, new VarState(loan, guarded.write(),
                                guarded.write() ? ValueKind.MUT_BORROW : ValueKind.IMM_BORROW, Origin.PARAM));
                        try {
                            ValueInfo result = checkExpr(guarded.call(), scoped, false);
                            if (result.type == null || isBorrowValue(result) || result.borrowSource != null
                                    || containsBorrowType(result.type)
                                    || !result.type.name().equals("void") && !safeSealedOwner(result.type, new HashSet<>()))
                                throw error(E_LIFETIME, "guarded state call result lacks independent owned graph proof");
                            return result;
                        } finally {
                            scoped.close();
                        }
                    }
                    var plan = dev.oreslang.runtime.SealedOwnedState.plan(currentInstanceMethodOwner, runtime);
                    for (var assignment : plan.assignments()) {
                        var capture = assignment.capture();
                        if (capture == null) continue;
                        ValueInfo value = checkExpr(capture.expression(), scope, false);
                        ValueKind expected = capture.moves() ? ValueKind.MOVE_ONLY : ValueKind.COPY;
                        boolean connection = assignment.optionSome() && capture.moves()
                                && sqliteConnection(capture.type()) && capture.type().equals(value.type);
                        if (value.kind != expected || value.type == null || isBorrowValue(value)
                                || containsBorrowType(value.type) || !(connection || safeSealedOwner(value.type, new HashSet<>())))
                            throw error(E_BORROW, "sealed state capture requires a live " + expected + " value");
                    }
                    return new ValueInfo(plan.result(), kindOfType(plan.result()), null);
                }
                String result = dev.oreslang.runtime.SealedScalarState.resultType(currentInstanceMethodOwner, runtime, name -> {
                    String mail = dev.oreslang.runtime.SealedScalarState.mailName(name);
                    ValueInfo value = checkExpr(mail == null ? new Ast.NameExpr(name)
                            : new Ast.MemberExpr(new Ast.NameExpr(mail), "value"), scope, false);
                    if (value.kind != ValueKind.COPY || value.type == null || value.type.isBorrow()) return null;
                    return value.type.name();
                });
                Ast.TypeRef type = Ast.TypeRef.simple(result);
                return new ValueInfo(type, ValueKind.COPY, null);
            }
            if (runtime.operation().equals(Ast.VerifiedI64.CHECK_REFINEMENT)) {
                checkExpr(runtime.arguments().getFirst(), scope, false);
                return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
            }
            if (runtime.operation().equals("spawn")) {
                var selection = dev.oreslang.runtime.ActorStartupProfile.selection(runtime);
                if (selection.workers() && (scope.lookup("workers") != null
                        || currentInstanceMethodOwner != null && currentInstanceMethodOwner.actorKind() != Ast.ActorKind.NONE))
                    throw new IllegalArgumentException("E_SUPERVISOR_SELECTION: shadowed or unauthorized workers supervisor");
                Ast.NewExpr created = selection.target();
                Ast.ClassDecl actor = findClass(created.type().name());
                if (actor == null || actor.actorKind() == Ast.ActorKind.NONE)
                    throw error(E_UNSUPPORTED, "actor spawn target requires a resolved actor declaration");
                var parameters = dev.oreslang.runtime.ActorStartupProfile.requireArity(
                        actor, created.arguments().size(), this::isCopyEnum);
                for (int i = 0; i < parameters.size(); i++) {
                    var argument = created.arguments().get(i);
                    ValueInfo value = checkExpr(argument, scope, false);
                    if (!isCopyType(parameters.get(i).type()) || value.kind != ValueKind.COPY
                            || value.type == null || !isCopyType(value.type) || isBorrowValue(value))
                        throw error(E_BORROW, "actor init argument requires a verified Copy value");
                }
                if (selection.init() != null) {
                    checkSuspensionBorrows(scope, "spawn with init");
                    for (Ast.ObjectField field : selection.init().fields()) {
                        ValueInfo value = checkExpr(field.value(), scope, false);
                        if (isBorrowValue(value) || containsMutexGuardType(value.type))
                            throw error(E_BORROW, "startup data cannot carry a borrow or guard");
                    }
                }
                return new ValueInfo(
                        new Ast.TypeRef(
                                "ActorRef",
                                List.of(created.type()),
                                false),
                        ValueKind.COPY,
                        null);
            }
            if (runtime.operation().equals("workflow_request")) {
                checkExplicitSuspension(scope, "workflow_request");
                if (runtime.arguments().size() != 1) {
                    throw error(E_ARITY, "rt workflow_request requires one scalar payload");
                }
                ValueInfo source = checkExpr(runtime.arguments().getFirst(), scope, false);
                if (isBorrowValue(source) || containsMutexGuardType(source.type)) {
                    throw error(E_BORROW, "rt workflow_request requires an owned scalar list, not borrowed/guarded data");
                }
                return new ValueInfo(
                        new Ast.TypeRef("Future",
                                List.of(new Ast.TypeRef("Array",
                                        List.of(Ast.TypeRef.inferred()), false)),
                                false),
                        ValueKind.MOVE_ONLY, null);
            }
            if (runtime.operation().equals(dev.oreslang.compiler.FileConstants.ENVIRONMENT)) {
                return new ValueInfo(Ast.TypeRef.simple("String"), ValueKind.COPY, null);
            }
            if (runtime.operation().equals("cooperate")) {
                checkExplicitSuspension(scope, "cooperate");
                if (!runtime.arguments().isEmpty()) {
                    throw error(E_ARITY, "rt cooperate takes no arguments");
                }
                return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
            }
            if (runtime.arguments().size() != 1) {
                throw error(E_ARITY, "rt " + runtime.operation() + " expects exactly one argument");
            }
            Ast.Expr argument = runtime.arguments().getFirst();
            if (initializingClass != null
                    && argument instanceof Ast.NameExpr selfName
                    && selfName.name().equals("self")) {
                if (runtime.operation().equals("borrow")) {
                    throw error(E_INIT, "constructor cannot borrow partially initialized self");
                }
                throw error(E_INIT, "constructor cannot apply runtime operation to partially initialized self");
            }
            if (runtime.operation().equals("fail") || runtime.operation().equals("$actor_graceful_stop")) {
                checkExpr(argument, scope, false);
                return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
            }
            return switch (runtime.operation()) {
                case "borrow" -> {
                    BorrowPlace place = borrowPlace(argument, scope);
                    validateBorrow(place.owner(), false);
                    yield new ValueInfo(
                            loanType(place.type(), false),
                            ValueKind.IMM_BORROW,
                            ownershipRoot(place.owner()));
                }
                case "take" -> {
                    if (argument instanceof Ast.MemberExpr member
                            && member.member().equals("value") && member.receiver() instanceof Ast.NameExpr name) {
                        VarState pipeMail = directPipeMail(member, scope);
                        if (pipeMail != null) {
                            Ast.TypeRef payload = pipeMail.type.arguments().getFirst();
                            if (containsBorrowType(payload)) throw error(E_BORROW, "pipe mail contains borrow");
                            move(pipeMail, name.name());
                            yield new ValueInfo(payload, kindOfType(payload), null);
                        }
                        VarState result = scope.lookup(name.name());
                        if (result != null && result.type.equals(lineSelectType("SelectResult"))) {
                            requireUsable(result, name.name(), false);
                            move(result, name.name());
                            yield new ValueInfo(lineResultRef(), ValueKind.MOVE_ONLY, null);
                        }
                    }
                    if (hasUnprovenCollectionRead(argument, scope, 0)) {
                        throw error(E_MOVE_UNPROVEN, "rt take of projected move-only collection data requires invalidation proof");
                    }
                    Ast.Expr transferPlace = unwrappedMoveProjection(argument);
                    if (transferPlace instanceof Ast.BinaryExpr || transferPlace instanceof Ast.UnaryExpr) {
                        throw error(E_TAKE_UNTRACKED_PLACE, "rt take of a computed value requires a tracked owned binding; materialize it first");
                    }
                    if (transferPlace instanceof Ast.IndexExpr) {
                        throw error(E_MOVE_UNPROVEN, "rt take cannot move an indexed projection without an invalidation ledger; move the containing owner");
                    }
                    if (transferPlace instanceof Ast.MemberExpr member) {
                        if (argument == member && (!refilledFields.contains(runtime) || partlyTaken(member, scope) != null)) {
                            ValueInfo part = takeField(member, scope, takenSubjects.contains(runtime));
                            if (part != null) yield part;
                        }
                        Ast.ClassDecl ownerClass = classOfReceiver(member.receiver(), scope);
                        if (ownerClass != null) {
                            Ast.FieldDecl slot = findField(
                                    ownerClass, member.member(), new LinkedHashSet<>());
                            if (argument == member) {
                                ValueInfo payload = takeSolePayload(member, ownerClass, slot, scope);
                                if (payload != null) yield payload;
                            }
                            if (slot != null && slot.bindingKind() == Ast.BindingKind.LET && argument == member
                                    && refilledFields.contains(runtime)) {
                                ensureMutableReceiver(member.receiver(), scope, "field '" + member.member() + "'");
                                requirePlaceNotLent(member, scope, "take");
                                ValueInfo value = checkExpr(member, scope, false);
                                yield new ValueInfo(value.type.isBorrow() ? value.type.borrowedTarget() : value.type,
                                        value.kind == ValueKind.COPY ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
                            }
                            if (slot != null && slot.bindingKind() != Ast.BindingKind.LET) {
                                throw error(E_MUTABILITY, "cannot rt take immutable/final class field '"
                                        + ownerClass.name() + "." + member.member() + "'");
                            }
                        }
                        // A member selection must never be assumed to transfer
                        // ownership: without an invalidation ledger, a second
                        // owner could be fabricated, including through a cast
                        // or imported/unknown receiver.
                        throw error(E_MOVE_UNPROVEN, "rt take of member projection '"
                                + member.member()
                                + "' lacks invalidation proof; move the containing owner instead");
                    }
                    // A field projection is not a new owned value. In particular an
                    // @NoCopy field must not be reclassified as a forbidden COPY
                    // merely because rt take consumes its operand. Unlike a
                    // whole-owner move, partial moves currently have no field
                    // invalidation ledger. Reject until that proof exists.
                    CopyPolicyProjection moveProjection = copyProjectionPolicy(argument, scope);
                    if (moveProjection != null && moveProjection.noCopy()) {
                        throw error(E_MOVE_UNPROVEN, "rt take of @NoCopy field '"
                                + moveProjection.origin()
                                + "' requires projection-level move/invalidation proof; "
                                + "rt take the containing owner instead");
                    }
                    ValueInfo taken = checkExpr(argument, scope, true);
                    if (isBorrowValue(taken) || containsBorrowType(taken.type)) {
                        throw error(E_BORROW, "rt take requires owned data; a borrow cannot regain ownership (including nested borrows)");
                    }
                    // Explicit take is a transfer, including for otherwise
                    // copyable handles such as Channel<T>. Ordinary calls and
                    // channel operations may still copy/borrow that handle.
                    if (argument instanceof Ast.NameExpr name && taken.kind == ValueKind.COPY) {
                        VarState binding = scope.lookup(name.name());
                        if (binding != null) move(binding, name.name());
                    }
                    yield taken;
                }
                case "copy", "copy!!", "$binding_transfer" -> {
                    if (runtime.operation().equals("$binding_transfer")
                            && projectionBase(argument) instanceof Ast.NameExpr root
                            && scope.lookup(root.name()) == null) {
                        // Not a local place: an enum case, a function or a module name.
                        yield checkExpr(argument, scope, consuming);
                    }
                    ValueInfo source = checkExpr(argument, scope, false);
                    // A String value is immutable and owns its text, so another
                    // binding may reuse it. A name that holds a loan is not such
                    // a value: its text can end with the lender.
                    if (runtime.operation().equals("$binding_transfer")
                            && argument instanceof Ast.NameExpr name && source.type != null
                            && Set.of("string", "String").contains(source.type.name())
                            && holdsLoan(source, scope.lookup(name.name()))) {
                        throw error(E_COPY_GRAPH_UNPROVEN,
                                "binding transfer of a named string requires proof of its backing storage");
                    }
                    CopyPolicyProjection projected = copyProjectionPolicy(argument, scope);
                    if (projected != null && projected.noCopy()) {
                        throw error(E_COPY_FORBIDDEN, "rt copy of @NoCopy field '" + projected.origin() + "'");
                    }
                    // A direct, proven primitive snapshot does not duplicate a
                    // capability. Keep the loan itself alive until the separate
                    // last-use proof releases it. Never admit a nominal alias
                    // merely because it has a primitive-looking name.
                    if (runtime.operation().equals("copy")
                            && source.type != null && source.type.isBorrow()
                            && source.borrowSource != null) {
                        Ast.TypeRef target = source.type.borrowedTarget();
                        if (isPrimitiveCopyType(target)
                                && !hasLocalTypeAliasNamed(target.name())
                                && findClass(target.name()) == null
                                && !containsBorrowType(target)) {
                            yield new ValueInfo(target, ValueKind.COPY, null);
                        }
                        // Copying a borrowed array of Copy elements builds a new
                        // owned array and leaves the lender untouched.
                        if (isCopyElementSequence(target)) {
                            yield new ValueInfo(target, ValueKind.MOVE_ONLY, null);
                        }
                    }
                    if (containsBorrowType(source.type)) {
                        throw error(E_LIFETIME, "rt copy cannot duplicate a borrowed capability without explicit lifetime proof");
                    }
                    Ast.ClassDecl sourceClass = source.type == null ? null : findClass(source.type.name());
                    if (sourceClass != null && hasCopyPolicy(sourceClass.annotations(), "NoCopy")) {
                        throw error(E_COPY_FORBIDDEN, "rt copy of @NoCopy class '" + sourceClass.name() + "'");
                    }
                    ValueInfo copied = null;
                    if (runtime.operation().equals("$binding_transfer") && !(argument instanceof Ast.NameExpr)
                            && Ast.CheckedArrowValue.isValue(argument)) {
                        yield new ValueInfo(source.type, ValueKind.COPY, null);
                    }
                    if (source.kind == ValueKind.COPY) {
                        if (isCopyType(source.type)
                                || runtime.operation().equals("$binding_transfer") && operatorValue(argument, scope)) {
                            copied = source;
                        } else {
                            Ast.TypeRef proven = provenComputedCopyType(argument, scope, 0);
                            if (proven == null || !isCopyType(proven)) {
                                throw error(E_COPY_FORBIDDEN, runtime.operation() + " requires a statically resolved Copy type");
                            }
                            copied = new ValueInfo(proven, ValueKind.COPY, null);
                        }
                    } else if (!runtime.operation().equals("copy")) {
                        Ast.TypeRef scalar = primitiveElementRead(argument, scope);
                        if (scalar == null) scalar = integerIntrinsicResult(argument, scope);
                        if (scalar == null) {
                            throw error(E_COPY_GRAPH_UNPROVEN, runtime.operation().equals("$binding_transfer")
                                    ? "binding transfer requires a proven intrinsic Copy value"
                                    : "copy!! requires a proven independent value");
                        }
                        copied = new ValueInfo(scalar, ValueKind.COPY, null);
                    } else if (source.type != null && withCopyEligibleClass(source.type)
                            && source.kind != ValueKind.MUT_BORROW
                            && !scope.hasLiveMutexGuard()) {
                        // An explicit class copy constructs a NEW owned value
                        // from certified immutable fields. The source may be
                        // an implicit immutable self receiver, never an actor
                        // or a mutable/exclusive borrow.
                        copied = new ValueInfo(source.type, ValueKind.MOVE_ONLY, null);
                    } else if (source.kind != ValueKind.MUT_BORROW
                            && !scope.hasLiveMutexGuard()
                            && (isCopyElementSequence(source.type)
                                || isConditionalCopyField(runtime, scope))) {
                        // A new array of Copy elements, or a generic field whose
                        // argument every construction proves Copy.
                        copied = new ValueInfo(source.type, ValueKind.MOVE_ONLY, null);
                    }
                    if (copied == null) {
                        throw error(E_COPY_SHALLOW_ALIAS, "rt copy of move-only values needs a checked copy contract; "
                                + "only immutable scalar-field product classes, arrays of Copy elements "
                                + "and own generic fields are enabled");
                    }
                    if (projected != null && projected.warnOnCopy()) {
                        copyWarnings.add("W_COPY_DISCOURAGED: rt copy of @"
                                + "WarnOnCopy field '" + projected.origin() + "'");
                    }
                    yield copied;
                }
                case "share" -> {
                    ValueInfo source = checkExpr(argument, scope, false);
                    Ast.TypeRef referent = source.type != null && source.type.isBorrow() ? source.type.borrowedTarget() : source.type;
                    CopyPolicyProjection projected = copyProjectionPolicy(argument, scope);
                    if (projected != null && projected.noCopy()) {
                        throw error(E_COPY_FORBIDDEN, "cannot materialize @NoCopy field '"
                                + projected.origin() + "' through share!; use a scoped borrow");
                    }
                    if (isFrozenSharedType(referent)) {
                        // Retaining an existing immutable handle may read a checked field
                        // projection, but it never grants authority to move the field itself.
                        yield new ValueInfo(referent, ValueKind.MOVE_ONLY, null);
                    }
                    if (isBorrowValue(source) || containsBorrowType(source.type)) {
                        throw error(E_LIFETIME, "share! cannot publish a borrowed capability without explicit lifetime proof");
                    }
                    if (source.kind == ValueKind.MOVE_ONLY && withCopyEligibleClass(referent)) {
                        if (scope.hasLiveMutexGuard()) throw error(E_SHARE_ALIAS, "cannot freeze with a live mutex guard");
                        if (!(argument instanceof Ast.NameExpr || argument instanceof Ast.NewExpr)) {
                            throw error(E_SHARE_ALIAS, "share requires a tracked unique owner or fresh allocation");
                        }
                        if (argument instanceof Ast.NameExpr name) {
                            VarState owner = scope.lookup(name.name());
                            if (owner == null || owner.borrowSource != null) {
                                throw error(E_SHARE_ALIAS, "share requires a tracked unique local owner");
                            }
                            move(owner, name.name());
                        }
                        yield new ValueInfo(new Ast.TypeRef("Shared", List.of(referent), false), ValueKind.MOVE_ONLY, null);
                    }
                    if (argument instanceof Ast.NameExpr name && scope.lookup(name.name()) != null
                            && ownershipRoot(scope.lookup(name.name())).taskResultReceipt)
                        throw error(E_TASK_RESULT_CONSUMED, "cannot share a unique task result receipt");
                    if (source.kind == ValueKind.MOVE_ONLY && !scope.hasLiveMutexGuard()
                            && (isFrozenIdentityClass(source.type)
                                || isCopyResultFuture(source.type)
                                || isConditionalCopyField(runtime, scope))) {
                        // Another handle to frozen data or to a completion whose
                        // result is Copy. No writer exists, so the original
                        // handle stays usable.
                        yield new ValueInfo(source.type, ValueKind.MOVE_ONLY, null);
                    }
                    if (source.kind != ValueKind.COPY) {
                        throw error(E_SHARE_ALIAS, "share requires a verified immutable payload and unique owner");
                    }
                    throw error(E_UNSUPPORTED, "share! requires Shared<T>; "
                            + "a shared handle cannot be represented by the original scalar");
                }
                case "throw", "raise", "panic", "$caught_rethrow" -> {
                    // The Error payload moves into the failure; it is not borrowed.
                    ValueInfo thrown = checkExpr(argument, scope, true);
                    if (isBorrowValue(thrown)) {
                        throw error(E_BORROW, "cannot " + runtime.operation().replace("$caught_rethrow", "throw")
                                + " an error that is only lent; its owner still holds it");
                    }
                    yield new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
                case "propagate" -> {
                    // The Result/Option is consumed: its payload moves out, or it is returned.
                    ValueInfo source = checkExpr(argument, scope, true);
                    Ast.TypeRef payload = source.type != null && !source.type.arguments().isEmpty()
                            ? source.type.arguments().getFirst() : Ast.TypeRef.inferred();
                    yield new ValueInfo(payload, isCopyType(payload) ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
                }
                case "detach" -> {
                    // The detached task owns its captures exactly like any task.
                    checkExpr(argument, scope, true);
                    yield new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
                case "typeof" -> {
                    // Observes the operand's runtime type; never consumes it.
                    checkExpr(argument, scope, false);
                    yield new ValueInfo(Ast.TypeRef.simple("TypeInfo"), ValueKind.COPY, null);
                }
                case "recover" -> {
                    // The handler closure's captures are checked like any closure.
                    checkExpr(argument, scope, false);
                    yield new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
                default -> throw error(E_UNKNOWN, "unknown runtime operation 'rt " + runtime.operation() + "'");
            };
        }
        if (expr instanceof Ast.AssignExpr assignment) {
            boolean directRebind = assignment.target() instanceof Ast.NameExpr;
            Ast.Expr arrow = arrowOperand(assignment.value());
            if (directRebind && arrow instanceof Ast.RuntimeCallExpr moved && moved.operation().equals("take")
                    && moved.arguments().size() == 1) arrow = moved.arguments().getFirst();
            if (directRebind && arrow instanceof Ast.NameExpr self
                    && self.name().equals(((Ast.NameExpr) assignment.target()).name())) {
                throw error(E_SELF_MOVE, "'" + self.name() + "' is set from itself");
            }
            arrow = arrowOperand(assignment.value());
            if (directRebind) {
                String name = ((Ast.NameExpr) assignment.target()).name();
                VarState state = scope.lookup(name);
                BorrowPlace place = arrow == null ? null : arrowLoan(arrow, scope);
                boolean lent = state != null && state.arrowOwnedType != null;
                if (place != null || lent) {
                    requireState(scope, name);
                    requireKnownLoanChange(assignment, name, state, scope);
                    if (!lent) checkAssignmentTarget(assignment.target(), scope);
                    else if (state.immutableBorrows > 0 || state.mutableBorrowed || jointLoanInUse(state)) {
                        throw error(E_BORROW, "cannot assign '" + name + "' while it is borrowed");
                    }
                    ValueInfo assigned = null;
                    if (place == null) {
                        assigned = checkExpr(assignment.value(), scope, true);
                        if (isBorrowValue(assigned) || containsBorrowType(assigned.type)
                                || containsMutexGuardType(assigned.type)) {
                            throw error(E_LIFETIME, "borrowed references cannot be assigned into longer-lived storage;"
                                    + " create a fresh lexical borrow binding instead");
                        }
                    } else if (containsMutexGuardType(place.type()) || ownershipRoot(place.owner()) == state) {
                        throw error(E_BORROW, "'" + name + "' cannot borrow from the value that it replaces");
                    }
                    if (lent) endArrowLoan(state);
                    state.setMoved(false);
                    if (place == null) return assigned;
                    lendTo(state, place, scope);
                    return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
            } else if (arrow != null && arrowLoan(arrow, scope) != null) {
                throw error(E_MOVE_UNPROVEN, "storing an object in a field needs 'take!' or 'copy!':"
                        + " a field can outlive the name it was read from");
            }
            // Runtime assignment is RHS-first. A projection target therefore
            // must be validated after the RHS: the RHS may move or borrow the
            // receiver, and a subsequent field/index write must see that state.
            // Direct name rebinding is the exception because replacing a moved
            // owner is legal; validate that target before checking the RHS, then
            // restore usability only after a valid owned replacement exists.
            if (directRebind) {
                checkAssignmentTarget(assignment.target(), scope);
            }
            ValueInfo assigned = checkExpr(assignment.value(), scope, true);
            if (containsMutexGuardType(assigned.type)) {
                throw error(E_GUARD, "guard-bearing values cannot be assigned or overwritten; bind them once with val");
            }
            if (isBorrowValue(assigned) || containsBorrowType(assigned.type)) {
                throw error(E_LIFETIME, "borrowed references cannot be assigned into longer-lived storage; create a fresh lexical borrow binding instead");
            }
            if (!directRebind) {
                checkAssignmentTarget(assignment.target(), scope);
            }
            if (assignment.target() instanceof Ast.NameExpr name) {
                ownershipRoot(requireState(scope, name.name())).setMoved(false);
            } else if (takenPart(assignment.target(), scope) instanceof VarState refilled) {
                Set<String> left = new HashSet<>(refilled.taken);
                left.remove(((Ast.MemberExpr) assignment.target()).member());
                refilled.setGone(Set.copyOf(left));
            }
            if (loanV3 != null && loanV3.active()) {
                // Observe only after the existing RHS and target checks have succeeded.
                // This shadow profile proves authority, not the field value or emitted store.
                if (!(assignment.target() instanceof Ast.MemberExpr member)
                        || !(member.receiver() instanceof Ast.NameExpr named)
                        || !(assignment.value() instanceof Ast.LiteralExpr)) {
                    loanV3.unsupported();
                } else {
                    VarState receiver = scope.lookup(named.name());
                    VarState root = receiver == null ? null : receiver.borrowSource;
                    Ast.ClassDecl klass = root == null || root.type == null ? null : findClass(root.type.name());
                    if (root == null || root.origin != Origin.PARAM || root.kind != ValueKind.MOVE_ONLY
                            || receiver.kind != ValueKind.MUT_BORROW || !receiver.borrowLease
                            || receiver.aliasSource != null || root.aliasSource != null || receiver.moved || root.moved
                            || !root.mutableBorrowed || root.immutableBorrows != 0
                            || klass == null || root.type.isBorrow() || !root.type.arguments().isEmpty()
                            || findFieldTarget(klass, root.type, member.member(), new LinkedHashSet<>()) == null
                            || assigned.kind != ValueKind.COPY || assigned.borrowSource != null || assigned.type == null
                            || assigned.type.isBorrow() || !assigned.type.arguments().isEmpty()
                            || !(assigned.type.name().equals("int") || assigned.type.name().equals("bool"))
                            || hasLocalTypeAliasNamed(assigned.type.name()) || findClass(assigned.type.name()) != null) {
                        loanV3.unsupported();
                    } else loanV3.writeField(root, receiver);
                }
            }
            return assigned;
        }
        if (expr instanceof Ast.TypeTestExpr test) {
            checkExpr(test.value(), scope, false);
            return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.PatternTestExpr test) {
            checkExpr(test.value(), scope, false);
            return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.CaptureExpr capture) {
            if (!scope.captureBindings.containsKey(capture)) {
                checkBinding(new Ast.BindingStmt(Ast.BindingKind.LET, null,
                        capture.name(), capture.value(), false), scope);
                scope.captureBindings.put(capture, Boolean.TRUE);
            }
            return checkExpr(new Ast.NameExpr(capture.name()), scope, consuming);
        }
        if (expr instanceof Ast.CastExpr cast) {
            ValueInfo source = checkExpr(cast.value(), scope, consuming);
            // Forward-port the ownership boundary from #644. Optional
            // wrapping cannot convert a live borrow into an owned payload.
            if (cast.mode() == Ast.CastMode.OPTIONAL && isBorrowValue(source)) {
                throw error(E_LIFETIME, "optional cast of borrowed value cannot acquire ownership or escape its lifetime");
            }
            // A cast is not a move, copy or lifetime conversion. Preserve
            // the non-owning capability rather than manufacturing an owner.
            if (isBorrowValue(source) && !cast.targetType().isBorrow()) {
                throw error(E_LIFETIME, "borrowed value cannot be bound as an owned type or cast into owned data");
            }
            Ast.TypeRef result = cast.mode() == Ast.CastMode.OPTIONAL
                    ? new Ast.TypeRef("Option", List.of(cast.targetType()), false)
                    : cast.targetType();
            return new ValueInfo(result,
                    cast.mode() == Ast.CastMode.OPTIONAL ? kindOfType(result) : source.kind,
                    source.borrowSource);
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            checkExpr(binary.left(), scope, false);
            if (binary.operator().equals("&&")) {
                Scope rightScope = new Scope(scope);
                defineConditionAliases(binary.left(), rightScope, scope);
                checkExpr(binary.right(), rightScope, false);
                rightScope.close();
            } else {
                checkExpr(binary.right(), scope, false);
            }
            return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.ConditionalExpr conditional) {
            checkExpr(conditional.condition(), scope, false);
            Map<VarState, StateSnapshot> base = stateSnapshot(scope);

            ValueInfo left = checkExpr(conditional.whenTrue(), scope, consuming);
            requireOwnedDispatchResult(left, "conditional");
            Map<VarState, StateSnapshot> leftExit = stateSnapshot(scope);

            restoreState(base);
            ValueInfo right = checkExpr(conditional.whenFalse(), scope, consuming);
            requireOwnedDispatchResult(right, "conditional");
            Map<VarState, StateSnapshot> rightExit = stateSnapshot(scope);

            mergeBranchState(base, List.of(leftExit, rightExit));
            return joinOwnedDispatchResults(left, right);
        }
        if (expr instanceof Ast.SpreadExpr spread) {
            return checkExpr(spread.expression(), scope, consuming);
        }
        if (expr instanceof Ast.NamedArgExpr) {
            throw error(E_UNSUPPORTED, "named arguments are only valid as checked call-plan inputs");
        }
        if (expr instanceof Ast.CallExpr call) {
            ValueInfo result = checkCall(call, scope);
            // The result of a ': this' call is its receiver, so using it up uses up
            // the receiver; a second owner of one object would otherwise appear.
            Ast.Expr place = consuming ? receiverPlace(call, scope) : call;
            return place == call || place instanceof Ast.NewExpr ? result : checkExpr(place, scope, true);
        }
        if (expr instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr ambient
                && ambient.name().equals("stdio")
                && scope.lookup("stdio") == null
                && java.util.Set.of("in", "out", "err", "stdin", "stdout", "stderr").contains(member.member())) {
            if (Set.of("in", "stdin").contains(member.member())
                    && scope.visibleStates().stream().anyMatch(plan -> plan.linePlan && !plan.moved && plan.lineStdin))
                throw error(E_LIFETIME, "line selection plan: stdin retained by open plan");
            // Ambient stdio streams are runtime capability handles, not owned
            // guest data: binding one copies the handle (authority is checked at use).
            return new ValueInfo(Ast.TypeRef.simple("stdio." + member.member()), ValueKind.COPY, null);
        }
        if (expr instanceof Ast.MemberExpr member) {
            if (member.receiver() instanceof Ast.NameExpr name) {
                VarState state = scope.lookup(name.name());
                if (state != null && state.type.equals(lineSelectType("SelectResult"))) {
                    requireUsable(state, name.name(), false);
                    if (member.member().equals("index"))
                        return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
                    if (member.member().equals("operation"))
                        return new ValueInfo(Ast.TypeRef.simple("String"), ValueKind.COPY, null);
                    throw error(E_MOVE_UNPROVEN, "line selection plan: extract selected line with take! result.value");
                }
            }
            if (member.receiver() instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr named
                    && scope.lookup(named.name()) == null) {
                Ast.FunctionDecl selector = findFunction(named.name(), call.arguments().size());
                if (selector != null && selector.namedLifetimes() != null) {
                    return checkNamedLifetimeProjection(member, call, selector, scope);
                }
            }
            if (Set.of("sort", "sort_desc").contains(member.member())) {
                Ast.TypeRef type = receiverType(member.receiver(), scope);
                if (type != null) {
                    Ast.TypeRef target = type.isBorrow() ? type.borrowedTarget() : type;
                    if (Set.of("Array", "List", "Vector").contains(target.name())
                            && findClass(target.name()) == null && !hasLocalTypeAliasNamed(target.name())) {
                        throw error(E_UNSUPPORTED, "bounded collection sort is direct-call-only");
                    }
                }
            }
            if (member.receiver() instanceof Ast.NameExpr qualifier
                    && (qualifier.name().equals(dev.oreslang.parser.Parser.IMPORTS_NAMESPACE)
                            || qualifier.name().equals(dev.oreslang.parser.Parser.PKG_ROOT_NAMESPACE))) {
                throw error(E_UNSUPPORTED, (qualifier.name().equals(dev.oreslang.parser.Parser.IMPORTS_NAMESPACE)
                        ? "imports::" : "pkg::")
                        + member.member() + " is direct-call-only without a checked callable value ABI");
            }
            // Immutable enum symbols have no actor-owned receiver or loan.
            // A local binding with the same spelling must still be checked as
            // ordinary member access, not promoted to enum namespace authority.
            NominalEnumRegistry.Case constant = freeVariant(member, scope);
            if (constant != null) {
                if (constant.payload() != null) {
                    throw error(E_ARITY, "enum case " + constant.qualifiedName()
                            + " requires a payload argument");
                }
                return variantValue(constant, List.of(), null);
            }
            if (member.receiver() instanceof Ast.NameExpr receiverName) {
                VarState receiverState = scope.lookup(receiverName.name());
                if (receiverState != null && isScopedMutexReceiver(receiverState)) {
                    requireUsable(receiverState, receiverName.name(), false);
                    Ast.TypeRef concreteReceiver = receiverType(member.receiver(), scope);
                    Ast.ClassDecl klass = concreteReceiver == null ? null : findClass(concreteReceiver.name());
                    if (klass != null) {
                        ResolvedField target = findFieldTarget(klass, concreteReceiver, member.member(), new LinkedHashSet<>());
                        if (target != null) {
                            if (consuming) rejectConsumingCopyProjection(expr, scope);
                            Ast.TypeRef fieldType = substituteType(
                                    ownershipFieldType(target.field()),
                                    genericBindings(target.owner().genericParameters(), target.ownerType().arguments()));
                            if (!isCopyType(fieldType)) {
                                throw error(E_BORROW, "cannot extract move-only field '" + target.owner().name() + "." + member.member()
                                        + "' from protected mutex state; operate on it inside with_lock or replace the field as a whole");
                            }
                            return new ValueInfo(fieldType, ValueKind.COPY, null);
                        }
                        if (hasMethodNamed(klass, member.member(), new LinkedHashSet<>())) {
                            throw error(E_UNSUPPORTED, "instance methods are direct-call-only and cannot be extracted from protected mutex state; invoke the method directly while the guard is live or use an explicit lambda where capture is legal");
                        }
                    }
                    if (isMutexGuardType(receiverState.type)) {
                        throw error(E_UNKNOWN, "unknown or non-extractable MutexGuard member '" + member.member() + "'");
                    }
                }
            }
            // Class.fnc without a call is a function value, like a bare fnc
            // name: it has no receiver object, so nothing is borrowed or moved.
            Ast.ClassDecl staticOwner = classNamespaceOf(member.receiver(), scope);
            if (staticOwner != null && hasStaticMethodNamed(
                    staticOwner, member.member(), new LinkedHashSet<>())) {
                return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.COPY, null);
            }
            ValueInfo receiverValue = throughPart(member, scope, false, () -> checkExpr(member.receiver(), scope, false));
            requireKnownReceiverBorrow(receiverValue);
            if (receiverValue.type.name().equals("$TelemetrySpan")) {
                throw error(E_UNSUPPORTED, "lexical telemetry span methods are direct-call-only; do not extract a callable");
            }
            Ast.TypeRef concreteReceiver = receiverType(member.receiver(), scope);
            if (concreteReceiver == null) concreteReceiver = receiverValue.type;
            if (concreteReceiver != null && concreteReceiver.isBorrow()) {
                concreteReceiver = concreteReceiver.borrowedTarget();
            }
            if (borrowedHttpResponseReceiver(member, receiverValue, concreteReceiver, scope)) {
                throw error(E_BORROW, "HTTP response on a borrowed exchange requires a direct discarded call");
            }
            if (concreteReceiver != null
                    && (concreteReceiver.name().equals("QueuePush")
                            || concreteReceiver.name().equals("QueuePop"))
                    && findClass(concreteReceiver.name()) == null && !hasLocalTypeAliasNamed(concreteReceiver.name())
                    && concreteReceiver.arguments().size() == 1
                    && member.member().equals("status")) {
                return new ValueInfo(
                        Ast.TypeRef.simple("Symbol"),
                        ValueKind.COPY,
                        null);
            }
            if (concreteReceiver != null && concreteReceiver.name().equals("HttpServer")
                    && findClass("HttpServer") == null && !hasLocalTypeAliasNamed("HttpServer")
                    && Set.of("port", "active", "peak_active", "accepted", "rejected", "completed", "pooled_created", "pooled_reused").contains(member.member())) {
                return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
            }
            if (isFrozenSharedType(concreteReceiver)) {
                Ast.ClassDecl payload = findClass(concreteReceiver.arguments().getFirst().name());
                Ast.FieldDecl field = findField(payload, member.member(), new LinkedHashSet<>());
                if (field == null || field.visibility() != Ast.Visibility.PUBLIC || !isCopyType(field.type())) {
                    throw error(E_UNSUPPORTED, "shared payload supports public immutable field reads only");
                }
                return new ValueInfo(field.type(), ValueKind.COPY, null);
            }
            // Built-in ActorMail<T>/ActorOutput<T> fields are VM-owned immutable
            // projections, not arbitrary mutable guest-class fields. The type
            // checker already recognizes their exact nominal protocol shapes.
            // Mirror that recognition here so Copy scalar payloads and fixed
            // metadata are not misclassified as unknown move-only aliases.
            // Never extend this path to a user class/type alias that shadows
            // the runtime envelope, or to a non-Copy payload projection.
            if (member.receiver() instanceof Ast.NameExpr envelopeName
                    && isBuiltinActorEnvelopeValue(scope.lookup(envelopeName.name()))) {
                if (concreteReceiver == null || concreteReceiver.arguments().size() != 1) {
                    throw error(E_UNSUPPORTED, "invalid built-in actor envelope ownership type");
                }
                Ast.TypeRef actorId = Ast.TypeRef.simple("ActorId");
                Ast.TypeRef fieldType = switch (member.member()) {
                    case "value" -> concreteReceiver.arguments().getFirst();
                    case "sequence" -> Ast.TypeRef.simple("int");
                    case "recipient", "actor_id" -> actorId;
                    case "sender" -> new Ast.TypeRef("Option", List.of(actorId), false);
                    default -> null;
                };
                boolean valid = concreteReceiver.name().equals("ActorMail")
                        ? Set.of("value", "sequence", "recipient", "sender")
                                .contains(member.member())
                        : Set.of("value", "sequence", "actor_id")
                                .contains(member.member());
                if (!valid || fieldType == null) {
                    throw error(E_UNKNOWN, "unknown built-in actor envelope field '" + member.member() + "'");
                }
                if (member.member().equals("value") && concreteReceiver.name().equals("ActorMail")
                        && directPipeMail(member, scope) != null && kindOfType(fieldType) != ValueKind.COPY) {
                    if (consuming) throw error(E_MOVE_UNPROVEN, "pipe mail requires explicit take! of its owned payload");
                    return new ValueInfo(loanType(fieldType, false), ValueKind.IMM_BORROW,
                            ownershipRoot(scope.lookup(envelopeName.name())));
                }
                if (member.member().equals("value") && concreteReceiver.name().equals("ActorMail")
                        && isRequestPayload(fieldType)) {
                    if (consuming) throw error(E_BORROW, "typed request: mailbox request value is a readonly loan");
                    return new ValueInfo(loanType(fieldType, false), ValueKind.IMM_BORROW,
                            ownershipRoot(scope.lookup(envelopeName.name())));
                }
                return new ValueInfo(
                        fieldType,
                        member.member().equals("value")
                                ? kindOfType(fieldType) : ValueKind.COPY,
                        null);
            }
            // A collection's element count is a copyable scalar read, never a
            // projection into the collection: `val int n = list.size` must
            // not be treated as a mutable alias of `list`.
            if (concreteReceiver != null
                    && member.member().equals("size")
                    && findClass(concreteReceiver.name()) == null
                    && java.util.Set.of("List", "Array", "Vector", "Map")
                            .contains(concreteReceiver.name())) {
                return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
            }
            Ast.TypeRef struct = declaredStruct(concreteReceiver);
            if (struct != null) {
                Ast.TypeRef valueType = struct.aggregateMembers().get(member.member());
                if (valueType == null) {
                    throw error(E_UNKNOWN, "unknown record field '" + member.member() + "'");
                }
                ValueKind valueKind = kindOfType(valueType);
                rejectBorrowedProjectionConsumption(member.receiver(), receiverValue, valueKind, consuming, scope);
                // A move-only field that leaves this function (an argument, a
                // result, a message) uses up the whole value, as destructuring
                // it does. Otherwise the field could leave twice, for example
                // to two actors. `val x = outer.inner` stays a local view.
                if (consuming && valueKind == ValueKind.MOVE_ONLY && member != localFieldView
                        && projectionBase(member.receiver()) instanceof Ast.NameExpr base) {
                    VarState owner = scope.lookup(base.name());
                    if (owner != null) move(owner, base.name());
                }
                return new ValueInfo(valueType, valueKind, null);
            }
            // Built-in Array/List.size is a computed Copy scalar, not
            // a borrowable or movable class field. Preserve that distinction
            // in the ownership checker as well as the type checker, so
            // formatting borrowedCollection.size cannot invent a projected
            // field loan for a non-existent slot.
            if (concreteReceiver != null
                    && member.member().equals("size")
                    && Set.of("Array", "List").contains(concreteReceiver.name())
                    && concreteReceiver.arguments().size() == 1
                    && findClass(concreteReceiver.name()) == null) {
                return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
            }
            // An actor ref exposes a VM-owned output stream, not a field on
            // the actor's sealed state. Retain its nominal protocol type so
            // an async for-of binding has a verifiable origin.
            if (concreteReceiver != null && isVerifiedActorReference(concreteReceiver)
                    && member.member().equals("outputs")
                    && findClass("ActorOutputStream") == null
                    && !hasLocalTypeAliasNamed("ActorOutputStream")) {
                Ast.TypeRef outputStream = new Ast.TypeRef(
                        "ActorOutputStream", List.of(Ast.TypeRef.inferred()), false);
                return new ValueInfo(outputStream, ValueKind.MOVE_ONLY, null);
            }
            Ast.ClassDecl klass = concreteReceiver == null ? null : findClass(concreteReceiver.name());
            if (klass != null) {
                ResolvedField target = findFieldTarget(klass, concreteReceiver, member.member(), new LinkedHashSet<>());
                if (target != null) {
                    if (consuming) rejectConsumingCopyProjection(expr, scope);
                    Ast.TypeRef fieldType = substituteType(
                            ownershipFieldType(target.field()),
                            genericBindings(target.owner().genericParameters(), target.ownerType().arguments()));
                    ValueKind fieldKind = kindOfType(fieldType);
                    if (consuming && isRootedAtActorSelf(member.receiver(), scope) && fieldKind != ValueKind.COPY) {
                        throw error(E_ACTOR_LOAN_ESCAPE, "cannot move actor-owned field '" + member.member()
                                + "' out of its mailbox turn; return a copy/immutable value or explicit shared snapshot");
                    }
                    rejectBorrowedProjectionConsumption(member.receiver(), receiverValue, fieldKind, consuming, scope);
                    // A nominal field read does not invalidate its slot. Until
                    // partial moves are proven, do not manufacture a second
                    // owner from a consuming read of a move-only field.
                    if (consuming && fieldKind == ValueKind.MOVE_ONLY) {
                        throw error(E_MOVE_UNPROVEN, "cannot consume move-only class field '"
                                + member.member() + "' without path-aware partial-move tracking; borrow or replace it");
                    }
                    return new ValueInfo(fieldType, fieldKind, null);
                }
                if (hasMethodNamed(klass, member.member(), new LinkedHashSet<>())
                        && isRootedAtActorSelf(member.receiver(), scope)) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "actor self method '" + klass.name() + "." + member.member()
                            + "' cannot escape its mailbox turn as a bound method; invoke it directly inside the turn");
                }
            }
            return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
        }
        if (expr instanceof Ast.IndexExpr indexed) {
            if (consuming) rejectConsumingCopyProjection(indexed, scope);
            ValueInfo receiver = checkExpr(indexed.receiver(), scope, false);
            requireKnownReceiverBorrow(receiver);
            checkExpr(indexed.index(), scope, false);
            Ast.TypeRef elementType = indexedElementType(indexed, receiver.type, scope);
            ValueKind elementKind = elementType.name().equals("$infer$") ? ValueKind.MOVE_ONLY : kindOfType(elementType);
            if (consuming && elementKind != ValueKind.COPY
                    && isRootedAtActorSelf(indexed.receiver(), scope)) {
                throw error(E_ACTOR_LOAN_ESCAPE, "cannot move actor-owned indexed state out of its mailbox turn");
            }
            rejectBorrowedProjectionConsumption(indexed.receiver(), receiver, elementKind, consuming, scope);
            // Known Array/List/tuple/record elements and nominal fields remain in their
            // source slots after an indexed read. Do not treat that read as
            // a transfer of a move-only element. Unknown aggregate shapes
            // retain their existing separately checked admission policy.
            Ast.TypeRef container = receiver.type.isBorrow()
                    ? receiver.type.borrowedTarget() : receiver.type;
            boolean knownIndexedOwner = ((container.name().equals("Array")
                    || container.name().equals("List")) && container.arguments().size() == 1)
                    // arguments[i] stands for the formal itself, which has its own move rule.
                    || (container.isTupleType() || container.isClosedAggregateType())
                            && !(indexed.receiver() instanceof Ast.NameExpr name
                                    && name.name().equals("arguments"))
                    || findClass(container.name()) != null;
            if (consuming && knownIndexedOwner && elementKind == ValueKind.MOVE_ONLY
                    && !elementType.name().equals("$infer$")) {
                throw error(E_MOVE_UNPROVEN, "cannot consume move-only indexed element without path-aware slot invalidation; borrow or replace it");
            }
            return new ValueInfo(elementType, elementKind, null);
        }
        if (expr instanceof Ast.NewExpr created) {
            Ast.ClassDecl layout = findClass(created.type().name());
            if (layout != null && layout.actorKind() == Ast.ActorKind.NONE && layout.constructor() != null
                    && !layout.constructor().parameters().isEmpty()
                    && layout.genericParameters().isEmpty() && created.type().arguments().isEmpty()
                    && layout.constructor().parameters().size() == created.arguments().size()
                    && layout.constructor().parameters().stream().allMatch(p -> !p.consuming()
                        && !p.structural() && p.type().isBorrow() && !p.type().mutableBorrow())
                    && created.arguments().stream().noneMatch(Ast.SpreadExpr.class::isInstance)) {
                // An explicit synchronous read-constructor is checked like a
                // function. Its body may inspect the inputs but cannot retain
                // a loan in self. Synthesized field initializers stay owning.
                checkArguments(created.arguments(), layout.constructor().parameters(), scope,
                        "constructor " + layout.name(), false);
                requireCopyArguments(created.type());
                return new ValueInfo(created.type(), kindOfType(created.type()), null);
            }
            CheckedCallPlan binding = constructorBinding(created);
            List<Ast.Expr> source = DirectNamedCallV1.sourceArguments(created.arguments());
            Ast.TypeRef[] argumentTypes = new Ast.TypeRef[source.size()];
            List<VarState> constructorLoans = new ArrayList<>();
            try {
            for (int at = 0; at < source.size(); at++) {
                Ast.Expr arg = source.get(at);
                int i = binding == null ? at : binding.parameterForSource(at);
                VarState lender = constructorFieldLender(created, arg, i, scope);
                Ast.Param marked = markedConstructorFormal(created, i);
                if (marked != null && lender == null && lendsPlace(arg)) {
                    // The checks of an ordinary call decide whether lending is enough.
                    checkArgument(arg, marked, scope, "constructor " + created.type().name(), i + 1);
                    lender = readonlyInvocationRoot(arg, scope);
                    if (arg instanceof Ast.UnaryExpr loan) arg = loan.operand();
                } else if (arg instanceof Ast.NameExpr name && scope.lookup(name.name()) instanceof VarState loan
                        && (loan.kind == ValueKind.IMM_BORROW || loan.kind == ValueKind.MUT_BORROW)
                        && constructorOnlyReads(created, i)) {
                    ValueInfo lent = checkExpr(arg, scope, false);
                    argumentTypes[i] = lent.type.isBorrow() ? lent.type.borrowedTarget() : lent.type;
                    continue;
                }
                ValueInfo info = checkExpr(arg, scope, lender == null);
                if (lender != null) {
                    beginPersistentBorrow(lender, false);
                    constructorLoans.add(ownershipRoot(lender));
                }
                if (containsMutexGuardType(info.type)) {
                    throw error(E_LIFETIME, "MutexGuard cannot be stored in a constructed object");
                }
                if (isBorrowValue(info) || containsBorrowType(info.type)) {
                    throw error(E_LIFETIME, "constructed objects cannot retain borrowed constructor arguments "
                            + "without an explicit scoped lifetime");
                }
                argumentTypes[i] = info.type;
                if (info.type.name().equals("$infer$") && info.kind == ValueKind.COPY
                        && provenComputedCopyType(arg, scope, 0) instanceof Ast.TypeRef computed) {
                    argumentTypes[i] = computed; // `x := n + 1`
                }
            }
            } finally {
                for (VarState root : constructorLoans) root.immutableBorrows--;
            }
            Ast.TypeRef constructedType = inferConstructedType(created, List.of(argumentTypes));
            if (containsBorrowType(constructedType)) {
                throw error(E_LIFETIME, "constructed object type cannot contain borrowed generic arguments "
                        + "without an explicit scoped lifetime");
            }
            requireCopyArguments(constructedType);
            return new ValueInfo(constructedType,
                    isCopyType(constructedType) ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
        }
        if (expr instanceof Ast.TaskExpr task) {
            if (task.domain() == Ast.ExecutionDomain.GPU) {
                throw error(E_UNSUPPORTED, "gpu task cannot pass ownership lowering without a physical GPU provider");
            }
            CaptureSet captured = new CaptureSet();
            scanStatements(task.body(), Set.of(), scope, null, captured);
            // Deferred select/channel callbacks execute under the owning
            // mailbox continuation and may retain its exact self capability.
            // A new Task is independently scheduled: it must never inherit
            // mailbox self or mutate actor state outside the actor turn.
            for (Capture capture : captured.values.values()) {
                if (isDirectActorSelfCapture(capture)
                        && isActorConfinedBorrow(capture.source)) {
                    throw error(E_TASK_CAPTURE, "independent task cannot capture actor self; send a message or pass owned data instead");
                }
            }
            // Generic deferred callbacks are not a complete Task Send proof:
            // they may run under a mailbox's existing authority. A new Task
            // needs a compiler-derived Send proof from the canonical
            // AutoTraitRules lattice. Task-specific runtime seams are limited
            // to affine Future<T> MOVE and synchronized Channel<T> handles;
            // guards, Rc and foreign/scheduler authority remain non-Send.
            //
            // A single Task is one execution boundary. Share the proof budget
            // across ALL captured types, not one fresh budget per capture:
            // thousands of distinct shallow fields or nested wrappers must
            // not amplify compiler work or mint partially verified captures.
            if (captured.values.size() > TASK_CAPTURE_MAX_NODES) {
                throw error(E_UNSUPPORTED, "independent task capture proof complexity limit exceeded");
            }
            TaskCaptureProofBudget captureBudget = new TaskCaptureProofBudget();
            for (Capture capture : captured.values.values()) {
                if (capture.source.type.isBorrow()) continue;
                if (containsBorrowType(capture.source.type)) {
                    throw error(E_TASK_CAPTURE, "independent task capture '" + capture.name
                            + "' cannot retain nested borrowed references without scoped lifetime proof");
                }
                boolean forbidden = forbiddenTaskCapability(
                        capture.source.type, captureBudget);
                if (captureBudget.exhausted) {
                    throw error(E_UNSUPPORTED, "independent task capture proof complexity limit exceeded"
                            + " at '" + capture.name + "'");
                }
                if (forbidden) {
                    throw error(E_TASK_CAPTURE, "independent task capture '" + capture.name
                            + "' contains a non-Send execution capability; "
                            + "pass owned values or an explicit Channel<T> instead");
                }
            }
            validateDeferredCaptures(captured);
            Scope taskScope = deferredSelectArmScope(captured);
            Ast.TypeRef taskPayload = task.payloadType();
            if (taskPayload == null && task.body().size() == 1
                    && task.body().getFirst() instanceof Ast.ReturnStmt returned && returned.value() != null)
                taskPayload = syntacticType(returned.value(), taskScope);
            if (taskPayload == null) taskPayload = task.body().isEmpty()
                    ? Ast.TypeRef.simple("void") : Ast.TypeRef.inferred();
            int savedLoopDepth = loopDepth;
            boolean savedDiscard = discardingSelectReturn;
            boolean enclosingWait = waitsElsewhere;
            boolean savedInsideFunctionValue = insideFunctionValue;
            loopDepth = 0;
            discardingSelectReturn = false;
            // The task waits, not the callable that starts it.
            waitsElsewhere = true;
            insideFunctionValue = false;
            try {
                checkBlock(task.body(), taskScope, taskPayload);
            } finally {
                waitsElsewhere = enclosingWait;
                insideFunctionValue = savedInsideFunctionValue;
                loopDepth = savedLoopDepth;
                discardingSelectReturn = savedDiscard;
                taskScope.close();
            }
            LinkedHashMap<String, Ast.TaskCaptureTransfer> admitted =
                    new LinkedHashMap<>();
            for (Capture capture : captured.values.values()) {
                // A Copy admission must be backed by the resolved type, not
                // merely by a previous VarState flag. An ambiguous/inferred
                // capture cannot mint a duplicate ownership capability.
                // This is independent of the earlier transitive Send proof.
                if (capture.source.kind == ValueKind.COPY
                        && !isCopyType(capture.source.type)) {
                    throw error(E_TASK_CAPTURE, "independent Task capture '" + capture.name
                            + "' lacks a resolved Copy proof");
                }
                Ast.TaskCaptureTransfer transfer =
                        !capture.write
                                && !capture.consume
                                && capture.source.kind == ValueKind.COPY
                                ? Ast.TaskCaptureTransfer.COPY
                                : Ast.TaskCaptureTransfer.MOVE;
                admitted.put(capture.name, transfer);
            }
            Map<String, Ast.TaskCaptureTransfer> immutableAdmission =
                    java.util.Collections.unmodifiableMap(
                            new LinkedHashMap<>(admitted));
            Map<String, Ast.TaskCaptureTransfer> previousAdmission =
                    pendingTaskCaptures.putIfAbsent(
                            task, immutableAdmission);
            if (previousAdmission != null
                    && !previousAdmission.equals(immutableAdmission)) {
                throw error(E_UNSUPPORTED,
                        "same Task expression produced inconsistent capture admission");
            }
            Ast.TypeRef result = new Ast.TypeRef(
                    task.typedCountedSelectI64() || task.typedDefaultSelectI64() ? "Future" : "TaskFuture",
                    List.of(task.typedCountedSelectI64()
                            ? new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false)
                            : task.typedDefaultSelectI64() ? Ast.TypeRef.simple("int") : taskPayload), false);
            return new ValueInfo(result, kindOfType(result), null);
        }
        if (expr instanceof Ast.AwaitExpr awaited) {
            noteAwaitedCall(awaited);
            if (!awaited.coreAdapter() && awaited.expression() instanceof Ast.CallExpr done
                    && done.callee() instanceof Ast.MemberExpr member && member.member().equals("get_done")
                    && member.receiver() instanceof Ast.NameExpr handle && scope.lookup(handle.name()) != null
                    && scope.lookup(handle.name()).type.name().equals("PipeHandle") && done.arguments().isEmpty()) {
                checkExplicitSuspension(scope, "await pipe completion");
                checkExpr(handle, scope, false);
                Ast.TypeRef result = new Ast.TypeRef("Result", List.of(Ast.TypeRef.simple("PipeStats"),
                        Ast.TypeRef.simple("PipeError")), false);
                return new ValueInfo(result, ValueKind.MOVE_ONLY, null);
            }
            if (!awaited.coreAdapter() && awaited.expression() instanceof Ast.CallExpr emit
                    && emit.callee() instanceof Ast.NameExpr name && name.name().equals("emit")
                    && scope.lookup("emit") == null && currentInstanceMethodOwner != null
                    && currentInstanceMethodOwner.actorMessageContract().emits() != null) {
                if (lambdaBodyDepth != 0 || !(currentParkingCallable instanceof Ast.MethodDecl receive)
                        || !receive.name().equals("receive") || emit.arguments().size() != 1)
                    throw error(E_BORROW, "actor emit requires a direct receive continuation");
                checkExplicitSuspension(scope, "await emit");
                Ast.Expr argument = emit.arguments().getFirst();
                ValueInfo value = checkExpr(argument, scope, true);
                rejectRetainedOperandLoan(value, "emit requires owned data");
                if (containsBorrowType(value.type))
                    throw error(E_BORROW, "emit cannot transfer borrowed data");
                if (value.kind != ValueKind.COPY && (argument instanceof Ast.NameExpr
                        || argument instanceof Ast.MemberExpr || argument instanceof Ast.IndexExpr))
                    throw error(E_MOVE_UNPROVEN, "emit requires explicit take! of named owned data");
                return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
            }
            Ast.TypeRef awaitWitness = syntacticType(awaited.expression(), scope);
            if (awaitWitness != null && awaitWitness.name().equals("Future")
                    && awaitWitness.arguments().size() == 1
                    && containsBorrowType(awaitWitness.arguments().getFirst())) {
                throw error(E_LOAN_SUSPEND, "cannot await Future containing borrowed data");
            }
            checkExplicitSuspension(scope, "await");
            if (directSourceRequest(awaited.expression(), scope)) {
                Ast.CallExpr previous = admittedRequestCall;
                admittedRequestCall = (Ast.CallExpr) awaited.expression();
                try {
                    ValueInfo request = checkExpr(awaited.expression(), scope, true);
                    Ast.TypeRef result = request.type.arguments().getFirst();
                    return new ValueInfo(result, kindOfType(result), null);
                } finally { admittedRequestCall = previous; }
            }
            if (awaited.expression() instanceof Ast.NameExpr name) {
                VarState owner = scope.lookup(name.name());
                if (owner != null && owner.sourceRequestFuture) {
                    move(owner, name.name());
                    Ast.TypeRef result = owner.type.arguments().getFirst();
                    return new ValueInfo(result, kindOfType(result), null);
                }
            }
            // HasFuture.get_future() is a synchronous immutable receiver loan,
            // not an implicit ownership transfer of the capability object.
            // Preserve reusability of named capabilities across two awaits.
            // Unknown expressions keep the existing conservative move rule.
            Ast.TypeRef operandType = syntacticType(awaited.expression(), scope);
            if (awaited.expression() instanceof Ast.NameExpr name) {
                VarState state = scope.lookup(name.name());
                if (state != null && (isTaskFuture(state.type) || ownershipRoot(state).taskResultReceipt)) {
                    ValueInfo checked = checkExpr(awaited.expression(), scope, false);
                    if (isBorrowValue(checked)) throw error(E_BORROW, "cannot await a borrowed task result capability");
                    consumeTaskResult(state);
                    Ast.TypeRef result = state.type.arguments().getFirst();
                    return new ValueInfo(result, kindOfType(result), null);
                }
            }
            boolean borrowCapability = hasFutureResult(
                    operandType, new LinkedHashSet<>()) != null;
            ValueInfo awaitedValue = checkExpr(
                    awaited.expression(), scope, borrowCapability ? false : consuming);
            rejectRetainedOperandLoan(awaitedValue, "cannot await a borrowed operand");
            if ((awaitedValue.type.name().equals("Future") || isTaskFuture(awaitedValue.type))
                    && awaitedValue.type.arguments().size() == 1) {
                Ast.TypeRef result = awaitedValue.type.arguments().getFirst();
                return new ValueInfo(result, kindOfType(result), null);
            }
            Ast.TypeRef projected = hasFutureResult(awaitedValue.type, new LinkedHashSet<>());
            if (projected != null) {
                return new ValueInfo(projected, kindOfType(projected), null);
            }
            return awaitedValue;
        }
        if (expr instanceof Ast.ChannelOpExpr channelOp) {
            if (channelOp.mode() == Ast.WaitMode.BLOCKING) {
                checkExplicitSuspension(scope, "readch/writech");
            } else if (channelOp.mode() == Ast.WaitMode.NONBLOCKING
                    && (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard())) {
                throw error(E_LOAN_SUSPEND, "cannot register a channel waiter while holding a MutexGuard");
            }
            ValueInfo channel = checkExpr(channelOp.channel(), scope, false);
            if (channelOp.mode() != Ast.WaitMode.IMMEDIATE) {
                rejectRetainedOperandLoan(channel, "borrowed channel operand");
            }
            Ast.TypeRef element = channelOp.operation() == Ast.ChannelOperation.READ
                    ? readElement(channelOp.channel(), channel.type, scope)
                    : channelElementType(channel.type);

            if (channelOp.operation() == Ast.ChannelOperation.WRITE) {
                // An immediate write now returns a move-only TryWriteResult<T>
                // which contains the exact rejected owner on Full/Closed.
                // Its payload is evaluated/consumed exactly once as for
                // blocking writes. The caller owns the result and must handle
                // the rejected payload, not recover an invalidated old binding.
                // Blocking/async channel writes transfer the payload to the
                // operation; their completion, failure and cancellation have
                // separate lifecycle contracts.
                // Standalone channel writes are not an implicit take of a
                // named unique owner. Keep the existing explicit ownership
                // expression checker (take/copy/share) and legacy temporary
                // rules; the general checked-send IR and select reservations
                // require a separate integration.
                Ast.Expr payloadPlace = channelOp.value();
                while (payloadPlace instanceof Ast.CastExpr cast) {
                    payloadPlace = cast.value();
                }
                if (payloadPlace instanceof Ast.NameExpr name) {
                    VarState source = scope.lookup(name.name());
                    if (source != null && source.kind == ValueKind.MOVE_ONLY) {
                        requireUsable(source, name.name(), false);
                        throw error(E_MOVE_UNPROVEN,
                                "named move-only channel payload requires an explicit ownership action (take!, copy!, copy!!, or share!)");
                    }
                }
                ValueInfo payload = checkExpr(channelOp.value(), scope, true);
                if (containsMutexGuardType(payload.type)) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "writech cannot transport MutexGuard");
                }
                if (isBorrowValue(payload) || containsBorrowType(payload.type)) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "writech cannot transport a borrowed reference; channel payloads must own/copy/share their data");
                }
                if (channelOp.callback()) {
                    // nb cb writech returns to the enclosing actor turn before
                    // running its callback. Transfer captures now, not when the
                    // asynchronous writer eventually settles.
                    CaptureSet captured = new CaptureSet();
                    scanStatements(channelOp.callbackBody(), Set.of(), scope, null, captured);
                    validateDeferredCaptures(captured);
                    Scope callbackScope = deferredSelectArmScope(captured);
                    int savedLoopDepth = loopDepth;
                    boolean savedDiscard = discardingSelectReturn;
                    loopDepth = 0;
                    discardingSelectReturn = false;
                    try {
                        checkBlock(channelOp.callbackBody(), callbackScope, Ast.TypeRef.simple("void"));
                    } finally {
                        loopDepth = savedLoopDepth;
                        discardingSelectReturn = savedDiscard;
                        callbackScope.close();
                    }
                }
                Ast.TypeRef result = switch (channelOp.mode()) {
                    case BLOCKING -> Ast.TypeRef.simple("void");
                    case NONBLOCKING -> new Ast.TypeRef(
                            "Future", List.of(Ast.TypeRef.simple("void")), false);
                    case IMMEDIATE -> new Ast.TypeRef(
                            "TryWriteResult", List.of(element), false);
                };
                return new ValueInfo(result, kindOfType(result), null);
            }

            Ast.TypeRef result = switch (channelOp.mode()) {
                case BLOCKING -> element;
                case NONBLOCKING -> new Ast.TypeRef("Future", List.of(element), false);
                case IMMEDIATE -> new Ast.TypeRef("Option", List.of(element), false);
            };
            return new ValueInfo(result, kindOfType(result), null);
        }
        if (expr instanceof Ast.SelectExpr valueSelect) {
            // Same registration, borrow-suspension, deferred-capture and
            // per-arm move rules as the procedural select; each arm's value
            // is checked in that arm's binding scope.
            Ast.TypeRef element = valueSelect.resultType() == null
                    ? Ast.TypeRef.inferred() : valueSelect.resultType();
            if (containsBorrowType(element) || containsMutexGuardType(element))
                throw error(E_LIFETIME, "select payload cannot contain a borrow or MutexGuard");
            checkStatement(valueSelect.asStatement(), scope, element, valueSelect);
            Ast.TypeRef result = switch (valueSelect.select().mode()) {
                case BLOCKING -> element;
                case NONBLOCKING -> new Ast.TypeRef("Future", List.of(element), false);
                case IMMEDIATE -> new Ast.TypeRef("Option", List.of(element), false);
            };
            return new ValueInfo(result, kindOfType(result), null);
        }
        if (expr instanceof Ast.DynamicSelectExpr selected) {
            if (selected.cases() instanceof Ast.NameExpr name) {
                VarState state = scope.lookup(name.name());
                if (state != null && state.linePlan) {
                    requireUsable(state, name.name(), false);
                    if (selected.mode() == Ast.WaitMode.BLOCKING && selected.explicitAwait())
                        checkExplicitSuspension(scope, "select from line plan");
                    else if (selected.mode() != Ast.WaitMode.IMMEDIATE)
                        throw error(E_UNSUPPORTED, "line selection plan: use explicit await or try select");
                    Ast.TypeRef result = lineSelectType("SelectResult");
                    return new ValueInfo(selected.mode() == Ast.WaitMode.IMMEDIATE
                            ? new Ast.TypeRef("Option", List.of(result), false) : result,
                            ValueKind.MOVE_ONLY, null);
                }
            }
            if (selected.mode() == Ast.WaitMode.BLOCKING) {
                checkExplicitSuspension(scope, "select from cases");
            } else if (selected.mode() == Ast.WaitMode.NONBLOCKING
                    && (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard())) {
                throw error(E_LOAN_SUSPEND, "cannot register dynamic select while holding a MutexGuard");
            }
            ValueInfo cases = checkExpr(selected.cases(), scope, false);
            if (selected.mode() != Ast.WaitMode.IMMEDIATE) {
                rejectRetainedOperandLoan(cases, "borrowed case-set operand");
            }
            Ast.TypeRef selectedResult = Ast.TypeRef.simple("SelectResult");
            Ast.TypeRef result = switch (selected.mode()) {
                case BLOCKING -> selectedResult;
                case NONBLOCKING -> new Ast.TypeRef("Future", List.of(selectedResult), false);
                case IMMEDIATE -> new Ast.TypeRef("Option", List.of(selectedResult), false);
            };
            return new ValueInfo(result, kindOfType(result), null);
        }
        if (expr instanceof Ast.ComprehensionExpr comprehension)
            return checkListClause(comprehension.body(), 0, scope);
        if (expr instanceof Ast.ListExpr list) {
            Ast.TypeRef elementType = null;
            for (Ast.Expr item : list.elements()) {
                ValueInfo info = checkExpr(item, scope, true);
                if (containsMutexGuardType(info.type)) throw error(E_LIFETIME, "MutexGuard cannot be stored in an array/list");
                if (isBorrowValue(info) || containsBorrowType(info.type)) throw error(E_LIFETIME, "borrowed references cannot be stored in an owned array/list until explicit container lifetimes are supported");
                elementType = elementType == null
                        ? info.type
                        : joinConditionalType(elementType, info.type);
            }
            if (elementType == null) elementType = Ast.TypeRef.inferred();
            return new ValueInfo(
                    new Ast.TypeRef("Array", List.of(elementType), false),
                    ValueKind.MOVE_ONLY,
                    null);
        }
        if (expr instanceof Ast.MapLiteralExpr mapLiteral) {
            Ast.TypeRef witness = mapLiteral.mapType();
            if (witness == null || !witness.name().equals("Map")
                    || witness.inferArguments() || witness.arguments().size() != 2) {
                throw error(E_UNSUPPORTED, "nonempty Map requires a fully declared Map<K,V> witness");
            }
            Ast.TypeRef keyType = witness.arguments().get(0);
            Ast.TypeRef valueType = witness.arguments().get(1);
            if (keyType.inferArguments() || !keyType.arguments().isEmpty()
                    || valueType.inferArguments() || !valueType.arguments().isEmpty()
                    || !java.util.Set.of("string", "String", "Symbol")
                            .contains(keyType.name())
                    || !java.util.Set.of(
                            "int", "bool", "Bool", "string", "String", "Symbol")
                            .contains(valueType.name())) {
                throw error(E_UNSUPPORTED, "nonempty Map key/value domains lack compiler-owned proof");
            }
            // Every nonempty entry is restricted to copyable scalar payloads.
            // No borrowed or mutex-protected value may escape the current
            // lifetime; move-only graph transfers require a later design.
            for (Ast.MapLiteralEntry entry : mapLiteral.entries()) {
                ValueInfo key = checkExpr(entry.key(), scope, true);
                ValueInfo value = checkExpr(entry.value(), scope, true);
                if (isBorrowValue(key) || isBorrowValue(value)
                        || containsMutexGuardType(key.type)
                        || containsMutexGuardType(value.type)
                        || key.kind != ValueKind.COPY
                        || value.kind != ValueKind.COPY) {
                    throw error(E_UNSUPPORTED, "nonempty Map entries require copyable, owned scalar "
                            + "key/value expressions; borrowed or move-only entries "
                            + "need container lifetime and rollback proofs");
                }
            }
            return new ValueInfo(witness, ValueKind.MOVE_ONLY, null);
        }
        if (expr instanceof Ast.ContextualEmptyMapExpr) {
            throw error(E_UNKNOWN, "unresolved Map.of() cannot pass ownership admission");
        }
        if (expr instanceof Ast.TypedEmptyAggregateExpr typed) {
            // Mirror the concrete-only TypeChecker admission. This also
            // prevents callers supplying an unchecked AST from eliding
            // resource ownership or inventing a default aggregate.
            Ast.TypeRef witness = typed.aggregateType();
            if (witness.isReadonlyRecordType() && witness.recordMembers().isEmpty()) {
                return new ValueInfo(Ast.TypeRef.readonlyRecordType(Map.of()), ValueKind.MOVE_ONLY, null);
            }
            if (witness.isTupleType() && witness.arguments().isEmpty()) {
                return new ValueInfo(Ast.TypeRef.tupleType(List.of()), ValueKind.COPY, null);
            }
            if (witness.name().equals("Map") && !witness.inferArguments()
                    && witness.arguments().size() == 2) {
                Ast.TypeRef key = witness.arguments().get(0);
                Ast.TypeRef value = witness.arguments().get(1);
                boolean primitiveKey = !key.inferArguments()
                        && key.arguments().isEmpty()
                        && (key.name().equals("string") || key.name().equals("String")
                                || key.name().equals("Symbol")
                                || key.name().equals("Bytes") && findClass("Bytes") == null);
                boolean primitiveValue = !value.inferArguments()
                        && value.arguments().isEmpty()
                        && (java.util.Set.of(
                                "int", "bool", "Bool", "string", "String", "Symbol")
                                .contains(value.name())
                                || value.name().equals("Bytes") && findClass("Bytes") == null);
                if (!primitiveKey || !primitiveValue) {
                    throw error(E_UNSUPPORTED, "unproved typed empty Map key/value domain " + witness);
                }
                // The Map holds a mutable, identity-bearing storage domain:
                // never treat even an empty instance as a copyable value.
                return new ValueInfo(witness, ValueKind.MOVE_ONLY, null);
            }
            throw error(E_UNSUPPORTED, "unproved typed empty aggregate constructor: " + witness);
        }
        if (expr instanceof Ast.TupleExpr tuple) {
            boolean copy = true;
            List<Ast.TypeRef> slots = new ArrayList<>(tuple.elements().size());
            for (Ast.Expr item : tuple.elements()) {
                ValueInfo info = checkExpr(item, scope, true);
                if (containsMutexGuardType(info.type)) throw error(E_LIFETIME, "MutexGuard cannot be stored in a tuple");
                if (isBorrowValue(info) || containsBorrowType(info.type)) throw error(E_LIFETIME, "borrowed references cannot be stored in an owned tuple until explicit container lifetimes are supported");
                copy &= info.kind == ValueKind.COPY;
                Ast.TypeRef slot = info.type;
                // Preserve only independently provable scalar results (e.g.
                // int + int) so a tuple-producing inline stage can feed the
                // next tuple-destructuring stage. Unresolved call results and
                // dynamic/operator-overloaded values remain $infer$ and fail
                // closed at the next destructuring boundary.
                if (slot != null && slot.name().equals("$infer$")) {
                    Ast.TypeRef inferredSlot = syntacticType(item, scope);
                    if (!inferredSlot.name().equals("$infer$")) slot = inferredSlot;
                }
                slots.add(slot);
            }
            return new ValueInfo(Ast.TypeRef.tupleType(slots), copy ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
        }
        if (expr instanceof Ast.ObjectExpr object) {
            if (object.fields().stream().anyMatch(Ast.ObjectField::spread)) {
                if (object.explicitStruct()) {
                    throw error(E_UNSUPPORTED, "explicit struct spread needs declared-field initialization proof");
                }
                LinkedHashMap<String, Ast.TypeRef> expanded = new LinkedHashMap<>();
                for (Ast.ObjectField field : object.fields()) {
                    if (field.spread()) {
                        // Read the source without consuming it. Only a closed
                        // aggregate with statically proved Copy scalar fields
                        // can be shallow-expanded without shared mutable aliasing.
                        ValueInfo source = checkExpr(field.value(), scope, false);
                        Ast.TypeRef sourceType = source.type.isBorrow()
                                ? source.type.borrowedTarget() : source.type;
                        if (!sourceType.isClosedAggregateType()) {
                            throw error(E_TYPE, "aggregate spread requires a statically known closed record or struct");
                        }
                        for (Map.Entry<String, Ast.TypeRef> member
                                : sourceType.aggregateMembers().entrySet()) {
                            Ast.TypeRef fieldType = member.getValue();
                            if (!isCopyType(fieldType)
                                    || !(Set.of("i8", "i16", "i32", "i64",
                                            "u8", "u16", "u32", "u64", "int", "uint",
                                            "bigint", "f32", "f64", "float",
                                            "bool", "Bool", "string", "String")
                                            .contains(fieldType.name())
                                        && fieldType.arguments().isEmpty())) {
                                throw error(E_COPY_SHALLOW_ALIAS, "aggregate spread field '" + member.getKey()
                                        + "' is not a proven scalar Copy field");
                            }
                            expanded.put(member.getKey(), fieldType);
                        }
                    } else {
                        ValueInfo fieldValue = checkExpr(field.value(), scope, true);
                        if (containsMutexGuardType(fieldValue.type) || isBorrowValue(fieldValue)) {
                            throw error(E_LIFETIME, "aggregate field '" + field.name()
                                    + "' cannot store a guard or escaping borrow");
                        }
                        expanded.put(field.name(), fieldValue.type);
                    }
                }
                return new ValueInfo(object.structuralRecord()
                        ? Ast.TypeRef.readonlyRecordType(expanded)
                        : Ast.TypeRef.structType(expanded), ValueKind.MOVE_ONLY, null);
            }
            LinkedHashMap<String, Ast.TypeRef> members = new LinkedHashMap<>();
            if (object.explicitStruct()) {
                for (Ast.StructFieldSpec field : object.declaredFields()) {
                    if (members.putIfAbsent(field.name(), field.type()) != null) {
                        throw error(E_DUPLICATE, "duplicate explicit struct field '" + field.name() + "'");
                    }
                }
            }
            for (Ast.ObjectField field : object.fields()) {
                ValueInfo info = checkExpr(field.value(), scope, true);
                if (containsMutexGuardType(info.type)) {
                    throw error(E_LIFETIME, "MutexGuard cannot be stored in a struct");
                }
                if (isBorrowValue(info) || containsBorrowType(info.type)) {
                    throw error(E_LIFETIME, "borrowed references cannot be stored in an owned struct until explicit container lifetimes are supported");
                }
                if (!object.explicitStruct()) members.put(field.name(), info.type);
            }
            Ast.TypeRef type;
            if (object.structuralRecord()) type = Ast.TypeRef.readonlyRecordType(members);
            else if (object.inferredStruct() || object.explicitStruct()) type = Ast.TypeRef.structType(members);
            else throw error(E_UNKNOWN, "unknown anonymous aggregate kind " + object.kind());
            return new ValueInfo(type,
                    type.isReadonlyRecordType() && isCopyType(type)
                            ? ValueKind.COPY : ValueKind.MOVE_ONLY,
                    null);
        }
        if (expr instanceof Ast.LambdaExpr lambda) return checkLambda(lambda, scope, null);
        return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
    }

    /**
     * Ownership representation of a concrete tuple. Tuple[T1,...,Tn] uses
     * one finite-sequence-shape argument; tuple literals use $tuple$.
     * Never interpret arrays, fixed arrays/lists, unions or dynamic lists as
     * destructurable tuples merely because they have the right length.
     */
    private static List<Ast.TypeRef> staticPipelineTupleSlots(Ast.TypeRef type) {
        if (type == null || type.inferArguments() || type.isBorrow()) return null;
        if (type.isTupleType()) return type.arguments();
        if (!type.name().equals("Tuple") || type.arguments().size() != 1) return null;
        Ast.TypeRef shape = type.arguments().getFirst();
        if (!shape.isSequenceShape()) return null;
        List<Ast.TypeRef> slots = shape.arguments();
        if (slots.isEmpty() || slots.stream().anyMatch(slot ->
                slot.isSequenceShape() || slot.isRepeatMany() || slot.isRepeatExact()
                        || slot.isNamedParameter() || slot.inferArguments())) return null;
        return slots;
    }

    private boolean isTaskFuture(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && type.name().equals("TaskFuture") && type.arguments().size() == 1;
    }

    private void consumeTaskResult(VarState state) {
        VarState root = ownershipRoot(state);
        if (root.taskResultTaken) throw error(E_TASK_RESULT_CONSUMED, "task result right already transferred or observed");
        if (root.immutableBorrows > 0 || root.mutableBorrowed || state.borrowSource != null)
            throw error(E_BORROW, "task result projection requires the unborrowed owner");
        root.taskResultTaken = true;
        for (Set<VarState> observer : tryTaskResultObservers) observer.add(root);
    }

    /**
     * {@code t.map(f)} and its relatives observe the one result of {@code t},
     * exactly as {@code await t} does. Control of the task stays with {@code t}.
     */
    private void takeTaskResultForCombinator(Ast.MemberExpr member, Scope scope) {
        if (!(member.receiver() instanceof Ast.NameExpr name)
                || !Set.of("map", "compose", "flat_map", "flatten", "on_success").contains(member.member())) return;
        VarState state = scope.lookup(name.name());
        if (state != null && (isTaskFuture(state.type)
                || state.type.name().equals("Future") && ownershipRoot(state).taskResultReceipt))
            consumeTaskResult(state);
    }

    private Ast.TypeRef requestReply(Ast.TypeRef type) {
        if (type == null || type.isBorrow() || type.isUnion() || !type.arguments().isEmpty()) return null;
        Ast.ClassDecl klass = findClass(type.name());
        if (klass == null) return null;
        for (Ast.TypeRef marker : klass.interfaces()) {
            if (marker.name().equals("UnaryRequest") && marker.arguments().size() == 1
                    && !marker.inferArguments() && findClass("UnaryRequest") == null
                    && !hasLocalTypeAliasNamed("UnaryRequest") && !interfaces.containsKey("UnaryRequest"))
                return marker.arguments().getFirst();
        }
        return null;
    }

    private boolean isRequestPayload(Ast.TypeRef type) {
        return type != null && (type.isUnion() ? type.arguments().stream().allMatch(this::isRequestPayload)
                : requestReply(type) != null);
    }

    private VarState directPipeMail(Ast.MemberExpr member, Scope scope) {
        if (!member.member().equals("value") || !(member.receiver() instanceof Ast.NameExpr name)
                || currentInstanceMethodOwner == null || currentInstanceMethodOwner.actorMessageContract().emits() == null)
            return null;
        VarState mail = scope.lookup(name.name());
        if (mail == null || !isBuiltinActorEnvelopeValue(mail) || !mail.type.name().equals("ActorMail")) return null;
        if (lambdaBodyDepth != 0 || mail.origin != Origin.PARAM
                || !(currentParkingCallable instanceof Ast.MethodDecl receive) || !receive.name().equals("receive")
                || receive.parameters().size() != 1 || !receive.parameters().getFirst().name().equals(name.name()))
            throw error(E_BORROW, "pipe payload requires direct current receive parameter");
        return mail;
    }

    private VarState directRequestMail(Ast.Expr subject, Scope scope) {
        if (!(subject instanceof Ast.MemberExpr member) || !member.member().equals("value")
                || !(member.receiver() instanceof Ast.NameExpr name)) return null;
        VarState mail = scope.lookup(name.name());
        if (mail == null || !isBuiltinActorEnvelopeValue(mail) || !mail.type.name().equals("ActorMail")
                || !isRequestPayload(mail.type.arguments().getFirst())) return null;
        if (mail.origin != Origin.PARAM || currentInstanceMethodOwner == null
                || currentInstanceMethodOwner.actorKind() == Ast.ActorKind.NONE
                || !(currentParkingCallable instanceof Ast.MethodDecl receive) || !receive.name().equals("receive")
                || receive.parameters().size() != 1 || !receive.parameters().getFirst().name().equals(name.name()))
            throw error(E_BORROW, "typed request: direct current receive parameter required");
        return mail;
    }

    /** Native threads, atto-spec chapter 30. Null for any other call. */
    private ValueInfo checkThreadCall(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.MemberExpr member)) return null;
        if (ThreadUseChecker.isNamespace(member.receiver()) && scope.lookup("thread") == null
                && !modules.contains("thread") && !importedFncs.contains("thread")
                && (member.member().equals("create") || member.member().equals(ThreadUseChecker.CREATE_WITH))) {
            Ast.Expr argument = call.arguments().get(1);
            ValueInfo part = argument instanceof Ast.MemberExpr || argument instanceof Ast.IndexExpr
                    ? checkExpr(argument, scope, false) : null;
            ValueInfo result = checkCall(
                    new Ast.CallExpr(call.arguments().getFirst(), List.of(argument)), scope);
            // The argument moves into the thread, whatever its parameter would do in a call.
            if (argument instanceof Ast.NameExpr name) {
                VarState owner = scope.lookup(name.name());
                if (owner != null && ownershipRoot(owner).kind != ValueKind.COPY && !ownershipRoot(owner).moved) {
                    if (ownershipRoot(owner).kind != ValueKind.MOVE_ONLY)
                        throw error(E_LIFETIME, "a thread cannot take the borrowed value '" + name.name() + "'");
                    move(owner, name.name());
                }
            } else if (part != null && part.kind != ValueKind.COPY) {
                throw error(E_MOVE_UNPROVEN, "a thread takes its argument; give it an owned value and not a part of one");
            }
            for (int i = 2; i < call.arguments().size(); i++) checkExpr(call.arguments().get(i), scope, false);
            return new ValueInfo(new Ast.TypeRef("$Thread", List.of(result.type), false), ValueKind.MOVE_ONLY, null);
        }
        boolean run = member.member().equals("run");
        if (!run && !member.member().equals("join") || !call.arguments().isEmpty()) return null;
        String wanted = run ? "$Thread" : "$ThreadHandle";
        Ast.TypeRef thread = null;
        if (member.receiver() instanceof Ast.NameExpr name) {
            VarState owner = scope.lookup(name.name());
            if (owner == null || owner.type == null || !owner.type.name().equals(wanted)) return null;
            thread = owner.type;
            move(owner, name.name());
        } else if (member.receiver() instanceof Ast.CallExpr inner) {
            ValueInfo receiver = checkThreadCall(inner, scope);
            if (receiver == null) return null;
            thread = receiver.type;
        }
        if (thread == null || !thread.name().equals(wanted)) return null;
        return new ValueInfo(new Ast.TypeRef(run ? "$ThreadHandle" : "Future", thread.arguments(), false),
                ValueKind.MOVE_ONLY, null);
    }

    /** {@code add(1)} inside a method of the same class is {@code self.add(1)}. */
    private Ast.CallExpr implicitSelfCall(Ast.CallExpr call, Scope scope) {
        // Resolve names in the same order as TypeChecker: a lexical local
        // wins, then the *entire* implicit receiver method family, only then
        // file/import callables. Do not let wrong arity fall through.
        if (currentInstanceMethodOwner != null
                && call.origin() == Ast.CallOrigin.DIRECT
                && call.callee() instanceof Ast.NameExpr implicit
                && !CallableSelector.reservedImplicitReceiverCallName(implicit.name())
                && scope.lookup(implicit.name()) == null
                && scope.lookup("self") != null
                && hasMethodNamed(
                        currentInstanceMethodOwner, implicit.name(),
                        new LinkedHashSet<>())) {
            return call.rewrite(
                    new Ast.MemberExpr(new Ast.NameExpr("self"), implicit.name()),
                    call.typeArguments(), call.typeArgumentsPresent(), call.arguments());
        }
        return call;
    }

    private ValueInfo checkCall(Ast.CallExpr call, Scope scope) {
        ValueInfo threaded = checkThreadCall(call, scope);
        if (threaded != null) return threaded;
        if (isLinePlanFactory(call, scope))
            throw error(E_LIFETIME, "line selection plan: requires a fixed local plan binding");
        if (call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr name) {
            VarState receiver = scope.lookup(name.name());
            if (receiver != null && receiver.type.name().equals("PipeHandle")
                    && member.member().equals("get_done") && call.arguments().isEmpty()) {
                throw error(E_UNSUPPORTED, "direct await of pipe completion required");
            }
            if (receiver != null && receiver.type.name().equals("$FlowSubscription")) {
                requireUsable(receiver, name.name(), false);
                if (member.member().equals("request") && call.arguments().size() == 1) {
                    checkExpr(call.arguments().getFirst(), scope, false);
                    return new ValueInfo(new Ast.TypeRef("Result", List.of(Ast.TypeRef.simple("bool"),
                            Ast.TypeRef.simple("IoError")), false), ValueKind.MOVE_ONLY, null);
                }
                if (member.member().equals("next") && call.arguments().isEmpty()) {
                    Ast.TypeRef result = new Ast.TypeRef("Result", List.of(new Ast.TypeRef("Option",
                            List.of(Ast.TypeRef.simple("String")), false), Ast.TypeRef.simple("IoError")), false);
                    return new ValueInfo(new Ast.TypeRef("Future", List.of(result), false), ValueKind.MOVE_ONLY, null);
                }
                throw error(E_LIFETIME, "Flow: invalid subscription use or non-direct close");
            }
            if (receiver != null) requireNoLinePlanAlias(receiver, scope);
        }
        Ast.Expr timeout = dev.oreslang.ast.ActorRequest.timeout(call);
        if (call.callee() instanceof Ast.MemberExpr member && (call.arguments().size() == 1 || timeout != null)) {
            Ast.TypeRef owner = syntacticType(member.receiver(), scope);
            if (dev.oreslang.ast.ActorRequest.is(call) && isVerifiedActorReference(owner)) {
                if (admittedRequestCall != call || !(member.receiver() instanceof Ast.NameExpr))
                    throw error(E_LIFETIME, "typed request: directly await a request or retain one task-local pending val");
                checkExpr(member.receiver(), scope, false);
                if (call.arguments().getFirst() instanceof Ast.NameExpr)
                    throw error(E_MOVE_UNPROVEN, "typed request: transfer a named request owner with take!");
                ValueInfo message = checkExpr(call.arguments().getFirst(), scope, true);
                if (isBorrowValue(message) || containsBorrowType(message.type))
                    throw error(E_BORROW, "typed request: request requires the owned message");
                if (timeout != null) checkExpr(timeout, scope, false);
                Ast.TypeRef reply = requestReply(message.type);
                if (reply == null) throw error(E_UNSUPPORTED, "typed request: required nominal request marker");
                Ast.TypeRef result = new Ast.TypeRef("Result", List.of(reply, Ast.TypeRef.simple("RequestError")), false);
                return new ValueInfo(new Ast.TypeRef("Future", List.of(result), false), ValueKind.MOVE_ONLY, null);
            }
            if (member.member().equals("respond_with") && owner != null && owner.name().equals("ActorMail")
                    && owner.arguments().size() == 1 && isRequestPayload(owner.arguments().getFirst())) {
                if (!(member.receiver() instanceof Ast.NameExpr name) || directRequestMail(
                        new Ast.MemberExpr(name, "value"), scope) == null)
                    throw error(E_BORROW, "typed request: requires exact current mail parameter");
                ValueInfo response = checkExpr(call.arguments().getFirst(), scope, true);
                if (isBorrowValue(response) || containsBorrowType(response.type))
                    throw error(E_BORROW, "typed request: reply must be owned or Copy");
                return new ValueInfo(new Ast.TypeRef("Result", List.of(Ast.TypeRef.simple("void"),
                        Ast.TypeRef.simple("ReplyError")), false), ValueKind.MOVE_ONLY, null);
            }
        }
        if (call.callee() instanceof Ast.MemberExpr member
                && Set.of("get_ready", "cancel_task").contains(member.member())) {
            Ast.TypeRef receiverType = syntacticType(member.receiver(), scope);
            if (receiverType != null && receiverType.isBorrow() && isTaskFuture(receiverType.borrowedTarget()))
                throw error(E_BORROW, "task control requires owned TaskFuture");
            if (isTaskFuture(receiverType) || receiverType != null && receiverType.name().equals("Future")) {
                if (!isTaskFuture(receiverType)) throw error(E_TASK_CONTROL_TARGET, "task control requires TaskFuture<T>");
                if (!call.arguments().isEmpty() || call.typeArgumentsPresent()) throw error(E_ARITY, "task control takes no arguments");
                if (!(member.receiver() instanceof Ast.NameExpr name))
                    throw error(E_TASK_CONTROL_TARGET, "task control requires an owned named handle");
                VarState state = requireState(scope, name.name());
                ValueInfo checked = checkExpr(member.receiver(), scope, false);
                if (isBorrowValue(checked)) throw error(E_BORROW, "task control requires owned TaskFuture");
                if (member.member().equals("get_ready")) {
                    consumeTaskResult(state);
                    return new ValueInfo(new Ast.TypeRef("Future", receiverType.arguments(), false), ValueKind.MOVE_ONLY, null);
                }
                return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
            }
        }
        if (call.origin() == Ast.CallOrigin.DIRECT
                && currentInstanceMethodOwner != null
                && currentInstanceMethodOwner.actorKind() != Ast.ActorKind.NONE
                && call.callee() instanceof Ast.NameExpr stateCall
                && stateCall.name().equals("handle_state")) {
            throw error(E_UNSUPPORTED, "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: bare handle_state "
                    + "must use a compiler-owned actor-critical loan, never a free/imported fnc");
        }
        if (call.callee() instanceof Ast.MemberExpr qualified
                && qualified.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals(dev.oreslang.parser.Parser.IMPORTS_NAMESPACE)) {
            if (!importedFncs.contains(qualified.member())) {
                throw error(E_UNKNOWN, "imports::" + qualified.member()
                        + " requires an explicitly named import fnc binding");
            }
            if (call.typeArgumentsPresent()) {
                throw error(E_UNSUPPORTED, "imports::" + qualified.member()
                        + " cannot specialize an opaque imported fnc");
            }
            Ast.FunctionDecl linked = linkedImportedFunctions.get(qualified.member());
            if (linked != null && linked.parameters().size() == call.arguments().size()
                    && call.arguments().stream().noneMatch(Ast.SpreadExpr.class::isInstance)) {
                // Its body may still park the caller, which the signature does
                // not say, so a live loan or guard needs a proof from its own file.
                String violation = suspensionLoanViolation(scope, "call imports::" + qualified.member());
                if (violation != null && crossFile == null) throw error(E_LOAN_SUSPEND, violation);
                // This function's own callers wait too when the imported one does.
                runtimeParking.edge(waitsElsewhere ? null : currentParkingCallable, linked, null);
                if (violation != null) crossFile.calls.add(new ImportedCallUnderLoan(
                        qualified.member(), call.arguments().size(), error(E_LOAN_SUSPEND, violation).getMessage()));
                checkArguments(call.arguments(), linked.parameters(), scope,
                        "function imports::" + qualified.member(), false);
                // Nominal names belong to the other unit, so only scalars keep a type.
                return isPrimitiveCopyType(linked.returnType())
                        ? new ValueInfo(linked.returnType(), kindOfType(linked.returnType()), null)
                        : new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
            }
            // The other source unit's effects and parameter lifetimes are not
            // yet linked. An active borrow or MutexGuard cannot escape.
            checkSuspensionBorrows(scope, "call imports::" + qualified.member());
            recordUnresolvedRuntimeParkingCall(scope, "unresolved imported callable " + qualified.member());
            for (Ast.Expr arg : call.arguments()) {
                ValueInfo passed = checkExpr(arg, scope, true);
                if (isBorrowValue(passed) || passed.borrowSource != null
                        || containsMutexGuardType(passed.type)) {
                    throw error(E_LIFETIME, "imports::" + qualified.member()
                            + " cannot transfer a borrow or MutexGuard without a linked lifetime ABI");
                }
            }
            return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
        }
        if (call.callee() instanceof Ast.MemberExpr qualified
                && qualified.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals(dev.oreslang.parser.Parser.PKG_ROOT_NAMESPACE)) {
            if (qualified.member().equals("init")) {
                throw error(E_UNSUPPORTED, "pkg::init is a lifecycle hook and cannot be called");
            }
            Ast.FunctionDecl fn = findFunction(
                    dev.oreslang.parser.Parser.ROOT_MODULE + "." + qualified.member(),
                    syntacticCallArgumentTypes(call.arguments(), scope).size());
            if (fn == null || fn.actorKind() != Ast.ActorKind.NONE) {
                throw error(E_UNKNOWN, "pkg::" + qualified.member()
                        + " has no ordinary file-root callable at this arity");
            }
            CallSignature signature = specializeCall(
                    fn.genericParameters(), fn.genericParameters(),
                    fn.parameters(), fn.returnType(), call, scope, Map.of(), fn.genericSpecs());
            if (!fn.async() && !fn.generator()) recordRuntimeParkingCall(fn, scope, fn.name());
            if (fn.suspends() && !fn.generator()) {
                checkExplicitSuspension(scope, "suspends call pkg::" + qualified.member());
            }
            checkArguments(call.arguments(), signature.parameters(), scope,
                    "function pkg::" + qualified.member(), fn.suspends() && !fn.generator());
            Ast.TypeRef result = callableResultType(
                    signature.result(), fn.async() || (fn.generator() && fn.suspends()), fn.generator());
            return new ValueInfo(result, kindOfType(result), null);
        }
        Ast.CallExpr onSelf = implicitSelfCall(call, scope);
        if (onSelf != call) return checkCall(onSelf, scope);
        if (call.origin() == Ast.CallOrigin.STREAM_FILTER_CALLBACK
                || call.origin() == Ast.CallOrigin.STREAM_COPY_MAP_CALLBACK
                || call.origin() == Ast.CallOrigin.STREAM_MOVE_MAP_CALLBACK) {
            return checkLocalStreamCallback(call, scope);
        }
        if (call.origin() == Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                && call.callee() instanceof Ast.LambdaExpr lambda) {
            int arity = lambda.parameters().size();
            if (call.arguments().size() != 1 || call.typeArgumentsPresent()
                    || arity < 1) {
                throw error(E_ARITY, "inline pipeline lambda requires one upstream argument and at least one parameter");
            }
            // Check/move the entire upstream exactly once. Every destructured
            // field receives its OWN lexical binding; no implicit clone of
            // move-only tuple elements or extra evaluation of the tuple.
            ValueInfo input = checkExpr(call.arguments().getFirst(), scope, true);
            if (isBorrowValue(input) || containsMutexGuardType(input.type)) {
                throw error(E_LIFETIME, "inline pipeline lambda cannot consume a borrow or guard-bearing input "
                        + "without a proven scoped lifetime");
            }
            if (input.type == null || input.type.name().equals("$infer$")) {
                throw error(E_UNSUPPORTED, "inline pipeline lambda requires an ownership-resolved upstream type");
            }
            recordFunctionValueCall(scope, "inline pipeline lambda");
            List<Ast.TypeRef> inputs;
            if (arity == 1) {
                inputs = List.of(input.type);
            } else {
                List<Ast.TypeRef> slots = staticPipelineTupleSlots(input.type);
                if (slots == null) {
                    throw error(E_UNSUPPORTED, "multi-parameter pipeline lambda requires a statically known Tuple input");
                }
                if (slots.size() != arity) {
                    throw error(E_ARITY, "pipeline tuple arity mismatch: expected " + arity
                            + " element(s), got " + slots.size());
                }
                if (slots.stream().anyMatch(slot -> slot == null
                        || slot.isBorrow() || slot.name().equals("$infer$")
                        || containsMutexGuardType(slot))) {
                    throw error(E_LIFETIME, "pipeline tuple destructuring cannot publish borrowed, guarded or unresolved slots");
                }
                inputs = slots;
            }
            // Contextualize the ownership-only lambda view without rewriting
            // the canonical AST or minting executable type/ownership proofs.
            List<Ast.Param> contextualParams = new ArrayList<>(arity);
            for (int i = 0; i < arity; i++) {
                Ast.Param parameter = lambda.parameters().get(i);
                if (parameter.mutable() || parameter.structural()) {
                    throw error(E_UNSUPPORTED, "pipeline lambda parameter " + (i + 1)
                            + " cannot request mutable or structural input");
                }
                contextualParams.add(new Ast.Param(
                        parameter.type().name().equals("$infer$") ? inputs.get(i) : parameter.type(),
                        parameter.name(), false, false));
            }
            Ast.LambdaExpr contextual = new Ast.LambdaExpr(
                    contextualParams, lambda.expressionBody(),
                    lambda.blockBody(), lambda.nonLexical(), lambda.declaredReturnType(), lambda.suspends());
            return checkLambda(contextual, scope, null, false, false, null, true);
        }
        // A constructor owns an unpublished, incompletely initialized object.
        // Calling any instance method on self can transitively read absent
        // fields, publish the receiver or invoke suspension. No transitive
        // constructor-safe method effect summaries exist yet, so fail closed.
        if (initializingClass != null) {
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr name
                    && name.name().equals("self")) {
                throw error(E_INIT, "constructor cannot invoke methods on partially initialized self");
            }
            for (Ast.Expr argument : call.arguments()) {
                // Some intrinsic and first-class callable paths inspect their
                // arguments without consuming them. That is appropriate for
                // fully initialized borrows, but not for the constructor's
                // unpublishable self capability.
                if (argument instanceof Ast.NameExpr name && name.name().equals("self")) {
                    throw error(E_INIT, "constructor cannot pass partially initialized self to a call");
                }
                if (argument instanceof Ast.UnaryExpr unary
                        && (unary.operator().equals("&") || unary.operator().equals("&mut"))
                        && unary.operand() instanceof Ast.NameExpr name
                        && name.name().equals("self")) {
                    throw error(E_INIT, "constructor cannot borrow partially initialized self for a call");
                }
                if (argument instanceof Ast.RuntimeCallExpr runtime
                        && runtime.operation().equals("borrow")
                        && runtime.arguments().size() == 1
                        && runtime.arguments().getFirst() instanceof Ast.NameExpr name
                        && name.name().equals("self")) {
                    throw error(E_INIT, "constructor cannot borrow partially initialized self for a call");
                }
            }
        }

        NominalEnumRegistry.Case variant = freeVariant(call.callee(), scope);
        if (variant != null) return checkVariant(call, variant, scope);

        if (isBooleanIntrinsicCall(call, scope)) {
            for (Ast.Expr argument : call.arguments()) {
                checkExpr(argument, scope, false);
            }
            return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
        }
        // flush_async_logs is a runtime-owned Future<void>, not a generic
        // unknown member result. Preserve its move-only Future type when
        // checking locally held/awaited flush receipts. Shadowed "stdio"
        // values must continue through normal user-defined call analysis.
        if (call.callee() instanceof Ast.MemberExpr flush
                && flush.member().equals("flush_async_logs")
                && flush.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals("stdio")
                && scope.lookup("stdio") == null) {
            if (!call.arguments().isEmpty()) {
                throw error(E_ARITY, "stdio.flush_async_logs requires zero arguments");
            }
            return new ValueInfo(
                    new Ast.TypeRef("Future", List.of(Ast.TypeRef.simple("void")), false),
                    ValueKind.MOVE_ONLY, null);
        }
        // Bytes v1 constructors return a fresh, uniquely owned immutable value.
        if (call.callee() instanceof Ast.MemberExpr bytesCtor
                && bytesCtor.receiver() instanceof Ast.NameExpr bytesName
                && bytesName.name().equals("Bytes")
                && scope.lookup("Bytes") == null
                && findClass("Bytes") == null
                && (bytesCtor.member().equals("empty")
                        || bytesCtor.member().equals("from_list")
                        || bytesCtor.member().equals("from_string")
                        || java.util.Set.of("from_u8", "from_u16_be", "from_i16_be", "from_u32_be",
                                "from_i32_be", "from_i64_be", "from_uvarint", "from_zigzag_varint", "join")
                                .contains(bytesCtor.member()))) {
            // join moves its List<Bytes> in; every other constructor reads scalars.
            boolean consumes = bytesCtor.member().equals("join");
            for (Ast.Expr argument : call.arguments()) checkExpr(argument, scope, consumes);
            return new ValueInfo(Ast.TypeRef.simple("Bytes"), ValueKind.MOVE_ONLY, null);
        }
        // Exact built-in NIO2 provenance, independently rechecked in
        // TypeChecker: a source-owned listener yields an affine connection.
        // This avoids marking a merely inferred or user-defined class Send.
        if (call.callee() instanceof Ast.MemberExpr nioMember
                && nioMember.receiver() instanceof Ast.NameExpr namespace
                && (namespace.name().equals("network") || namespace.name().equals("net"))
                && scope.lookup(namespace.name()) == null
                && nioMember.member().equals("listen_async")
                && call.arguments().size() == 2
                && findClass("NioListener") == null) {
            for (Ast.Expr argument : call.arguments()) {
                checkExpr(argument, scope, false);
            }
            Ast.TypeRef listener = Ast.TypeRef.simple("NioListener");
            Ast.TypeRef future = new Ast.TypeRef("Future", List.of(listener), false);
            return new ValueInfo(future, ValueKind.MOVE_ONLY, null);
        }
        if (call.callee() instanceof Ast.MemberExpr nioMember
                && nioMember.member().equals("accept_async")
                && call.arguments().isEmpty()
                && findClass("NioListener") == null
                && findClass("NioConnection") == null) {
            Ast.TypeRef receiver = receiverType(nioMember.receiver(), scope);
            if (receiver != null && !receiver.isBorrow()
                    && receiver.name().equals("NioListener")
                    && receiver.arguments().isEmpty()) {
                checkExpr(nioMember.receiver(), scope, false);
                Ast.TypeRef connection = Ast.TypeRef.simple("NioConnection");
                Ast.TypeRef future = new Ast.TypeRef(
                        "Future", List.of(connection), false);
                return new ValueInfo(future, ValueKind.MOVE_ONLY, null);
            }
        }
        if (typedParkingSites != null ? typedParkingSites.contains(call) : isCanonicalParkingStdoutCall(call, scope)) {
            if (typedParkingSites != null) visitedTypedParkingSites.add(call);
            if (call.arguments().size() != 1 || call.typeArgumentsPresent()
                    || call.arguments().getFirst() instanceof Ast.SpreadExpr
                    || call.arguments().getFirst() instanceof Ast.NamedArgExpr) {
                throw error(E_ARITY, "canonical stdout.write requires one positional string");
            }
            ValueInfo text = checkExpr(call.arguments().getFirst(), scope, false);
            if (isBorrowValue(text) || containsBorrowType(text.type)) {
                throw error(E_LOAN_SUSPEND, "canonical stdout.write requires owned text");
            }
            checkSuspensionBorrows(scope, "runtime-park for stdout.write");
            runtimeParking.markParking(currentParkingCallable);
            return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
        }
        if (isBuiltinFormattingCall(call, scope)) {
            checkFormattingArguments(call.arguments(), scope);
            boolean async = isBuiltinStdoutCall(call, "log_async", scope)
                    || isBuiltinStdoutCall(call, "log_list_async", scope)
                    || isBuiltinStdoutCall(call, "println_async", scope)
                    || (call.callee() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr namespace
                        && namespace.name().equals("stdio")
                        && member.member().equals("println_async")
                        && scope.lookup("stdio") == null);
            return async
                    ? new ValueInfo(new Ast.TypeRef("Future", List.of(Ast.TypeRef.simple("void")), false),
                                    ValueKind.MOVE_ONLY, null)
                    : new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
        }
        if (call.callee() instanceof Ast.MemberExpr spanCall
                && spanCall.receiver() instanceof Ast.NameExpr spanName) {
            VarState handle = scope.lookup(spanName.name());
            if (handle != null && handle.type.name().equals("$TelemetrySpan")) {
                requireUsable(handle, spanName.name(), false);
                Ast.TypeRef result;
                switch (spanCall.member()) {
                    case "attribute", "set_attribute" -> {
                        if (call.arguments().size() != 2) {
                            throw error(E_ARITY, "telemetry span attribute requires exactly two arguments");
                        }
                        checkExpr(call.arguments().get(0), scope, true);
                        checkExpr(call.arguments().get(1), scope, true);
                        result = Ast.TypeRef.simple("void");
                    }
                    case "add_event" -> {
                        if (call.arguments().size() != 1) {
                            throw error(E_ARITY, "span.add_event requires exactly one string argument");
                        }
                        checkExpr(call.arguments().get(0), scope, true);
                        result = Ast.TypeRef.simple("void");
                    }
                    case "recording" -> {
                        if (!call.arguments().isEmpty()) throw error(E_ARITY, "span.recording takes no arguments");
                        result = Ast.TypeRef.simple("bool");
                    }
                    case "trace_id", "span_id" -> {
                        if (!call.arguments().isEmpty()) throw error(E_UNSUPPORTED, "span IDs take no arguments");
                        result = Ast.TypeRef.simple("String");
                    }
                    default -> throw error(E_UNSUPPORTED, "unsupported telemetry span member: " + spanCall.member());
                }
                // Only a direct call may use the live span; extracting a bound
                // callable could retain the handle after lexical scope exit.
                return new ValueInfo(result, ValueKind.COPY, null);
            }
        }
        if (call.callee() instanceof Ast.MemberExpr factoryCall
                && factoryCall.receiver() instanceof Ast.NameExpr factory
                && (factory.name().equals("Mutex") || factory.name().equals("SharedMutex"))
                && factoryCall.member().equals("new")
                && call.arguments().size() == 1) {
            ValueInfo owned = checkExpr(call.arguments().getFirst(), scope, true);
            if (isBorrowValue(owned) || containsBorrowType(owned.type)) {
                throw error(E_LIFETIME, factory.name()
                        + ".new requires an owned value; borrowed values cannot become mutex state");
            }
            if (containsMutexGuardType(owned.type)) {
                throw error(E_LIFETIME, factory.name() + ".new cannot hide a guard-bearing value");
            }
            Ast.TypeRef mutexType = new Ast.TypeRef(factory.name(), List.of(owned.type), false);
            return new ValueInfo(mutexType, factory.name().equals("SharedMutex") ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
        }

        if (call.callee() instanceof Ast.MemberExpr factoryCall
                && factoryCall.receiver() instanceof Ast.NameExpr factory
                && factory.name().equals("BoundedQueue")
                && scope.lookup("BoundedQueue") == null && findClass("BoundedQueue") == null
                && !hasLocalTypeAliasNamed("BoundedQueue")
                && factoryCall.member().equals("new")
                && call.typeArguments().size() == 1
                && (call.arguments().size() == 1 || call.arguments().size() == 2)) {
            for (Ast.Expr argument : call.arguments()) {
                checkExpr(argument, scope, false);
            }
            Ast.TypeRef queueType = new Ast.TypeRef(
                    "BoundedQueue",
                    List.of(call.typeArguments().getFirst()),
                    false);
            return new ValueInfo(queueType, ValueKind.COPY, null);
        }

        if (call.callee() instanceof Ast.NameExpr name
                && (name.name().equals("Some") || name.name().equals("Ok") || name.name().equals("Err"))) {
            if (call.arguments().size() != 1) {
                return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
            }
            ValueInfo payload = checkExpr(call.arguments().getFirst(), scope, true);
            if (isBorrowValue(payload) || containsBorrowType(payload.type)) {
                throw error(E_LIFETIME, name.name()
                        + " cannot store a borrow in an owned sum value until explicit lifetime parameters are supported");
            }
            if (name.name().equals("Some")) {
                Ast.TypeRef type = new Ast.TypeRef("Option", List.of(payload.type), false);
                return new ValueInfo(type, kindOfType(type), null);
            }
            Ast.TypeRef unknown = Ast.TypeRef.inferred();
            Ast.TypeRef type = name.name().equals("Ok")
                    ? new Ast.TypeRef("Result", List.of(payload.type, unknown), false)
                    : new Ast.TypeRef("Result", List.of(unknown, payload.type), false);
            return new ValueInfo(type, ValueKind.MOVE_ONLY, null);
        }

        if (call.callee() instanceof Ast.NameExpr name
                && scope.lookup(name.name()) == null) {
            Ast.FunctionDecl fn = findFunction(
                    name.name(), syntacticCallArgumentTypes(call.arguments(), scope).size());
            if (fn != null) {
                if (fn.namedLifetimes() != null)
                    return checkNamedLifetimeProjection(null, call, fn, scope);
                CallSignature signature = specializeCall(
                        fn.genericParameters(), fn.genericParameters(),
                        fn.parameters(), fn.returnType(), call, scope, Map.of(), fn.genericSpecs());
                if (!fn.async() && !fn.generator()) recordRuntimeParkingCall(fn, scope, fn.name());
                if (fn.suspends() && !fn.generator()) checkExplicitSuspension(scope, "suspends call " + fn.name());
                if (!checkProductArguments(call, fn, signature, scope))
                    checkArguments(call.arguments(), signature.parameters(), scope, "function " + fn.name(), fn.suspends() && !fn.generator());
                Ast.TypeRef callResult = callableResultType(signature.result(), fn.async() || (fn.generator() && fn.suspends()), fn.generator());
                return new ValueInfo(callResult, kindOfType(callResult), null);
            }
            if (name.name().equals("sleep") && !importedFncs.contains(name.name())
                    && call.arguments().size() == 1 && !call.typeArgumentsPresent()) {
                checkExpr(call.arguments().getFirst(), scope, false);
                return new ValueInfo(new Ast.TypeRef("Future", List.of(Ast.TypeRef.simple("void")), false), ValueKind.MOVE_ONLY, null);
            }
            if (call.origin() == Ast.CallOrigin.DIRECT
                    && importedFncs.contains(name.name())
                    && !functions.containsKey(name.name())
                    && !functions.containsKey(dev.oreslang.parser.Parser.ROOT_MODULE + "." + name.name())) {
                // Apply the same conservative cross-unit lifetime gate as
                // imports::, even when the typechecker knows the signature.
                return checkCall(call.rewrite(
                                new Ast.MemberExpr(new Ast.NameExpr(dev.oreslang.parser.Parser.IMPORTS_NAMESPACE), name.name()),
                                call.typeArguments(), call.typeArgumentsPresent(), call.arguments()),
                        scope);
            }
        }

        if (call.callee() instanceof Ast.MemberExpr qualified
                && qualified.receiver() instanceof Ast.NameExpr namespace) {
            boolean qualifiedPipeline = call.origin() == Ast.CallOrigin.VALUE_PIPE_ARGUMENT;
            if (qualifiedPipeline && scope.lookup(namespace.name()) != null) {
                throw error(E_UNSUPPORTED, "qualified pipeline stage requires an unshadowed module");
            }
            Ast.FunctionDecl fn = findFunction(
                    namespace.name() + "." + qualified.member(),
                    syntacticCallArgumentTypes(call.arguments(), scope).size());
            if (fn == null && scope.lookup(namespace.name()) == null) {
                fn = linkedGenericFunction(namespace.name() + "." + qualified.member(), call, scope);
            }
            if (fn != null) {
                if (fn.namedLifetimes() != null)
                    throw error(E_LIFETIME, "named lifetime selector must be immediately projected to an immutable scalar");
                CallSignature signature = specializeCall(
                        fn.genericParameters(), fn.genericParameters(),
                        fn.parameters(), fn.returnType(), call, scope, Map.of(), fn.genericSpecs());
                if (!fn.async() && !fn.generator()) recordRuntimeParkingCall(fn, scope, fn.name());
                if (fn.suspends() && !fn.generator()) checkExplicitSuspension(scope, "suspends call " + fn.name());
                if (!checkProductArguments(call, fn, signature, scope)) {
                    checkArguments(call.arguments(), signature.parameters(), scope,
                            "function " + namespace.name() + "." + qualified.member(), fn.suspends() && !fn.generator());
                }
                Ast.TypeRef callResult = callableResultType(signature.result(), fn.async() || (fn.generator() && fn.suspends()), fn.generator());
                return new ValueInfo(callResult, kindOfType(callResult), null);
            }
            if (qualifiedPipeline) {
                throw error(E_UNSUPPORTED, "qualified pipeline stage requires a resolved module function");
            }
        }

        // A call result of unknown type has unknown members, and a string has no
        // member that an owner could be read from. Checking that receiver
        // a second time would use whatever its arguments moved twice.
        boolean opaqueCallReceiver = false;
        if (call.callee() instanceof Ast.MemberExpr member) {
            if (member.receiver() instanceof Ast.NameExpr process && process.name().equals("process")
                    && scope.lookup("process") == null && !modules.contains("process")
                    && !importedFncs.contains("process")
                    && !classes.containsKey("process") && !ambiguousClasses.contains("process")
                    && !functions.containsKey("process") && !ambiguousFunctions.contains("process")
                    && !interfaces.containsKey("process") && !ambiguousInterfaces.contains("process")
                    && !hasLocalTypeAliasNamed("process")
                    && checkedProgram.imports().stream().noneMatch(i -> i.wildcard()
                        || i.names().stream().anyMatch(n -> ImportRules.localName(i, n).equals("process")))
                    && Set.of("args_count", "arg").contains(member.member())) {
                boolean count = member.member().equals("args_count");
                if (call.typeArgumentsPresent() || call.arguments().size() != (count ? 0 : 1))
                    throw error(E_ARITY, "process." + member.member() + " argument count");
                if (!count) checkExpr(call.arguments().getFirst(), scope, false);
                return new ValueInfo(Ast.TypeRef.simple(count ? "int" : "String"), ValueKind.COPY, null);
            }
            if (member.receiver() instanceof Ast.NameExpr process && process.name().equals("process")
                    && scope.lookup("process") == null && member.member().equals("unique_id")
                    && call.arguments().isEmpty() && !call.typeArgumentsPresent()) {
                return new ValueInfo(Ast.TypeRef.simple("String"), ValueKind.COPY, null);
            }
            if (member.receiver() instanceof Ast.NameExpr http && http.name().equals("http")
                    && scope.lookup("http") == null && Set.of("listen", "listen_proxy").contains(member.member())
                    && call.arguments().size() == 5 && !call.typeArgumentsPresent()) {
                for (Ast.Expr argument : call.arguments()) checkExpr(argument, scope, false);
                return new ValueInfo(Ast.TypeRef.simple("HttpServer"), ValueKind.MOVE_ONLY, null);
            }
            ValueInfo sumCall = checkBuiltinSumCall(member, call.arguments(), scope);
            if (sumCall != null) return sumCall;
            ValueInfo stringCall = checkBuiltinStringCall(member, call.arguments(), scope);
            if (stringCall != null) return stringCall;
            ValueInfo fromCodepoints = checkStringFromCodepoints(member, call.arguments(), scope);
            if (fromCodepoints != null) return fromCodepoints;
            ValueInfo utf8ListCall = checkBuiltinUtf8ListCall(member, call.arguments(), scope);
            if (utf8ListCall != null) return utf8ListCall;
            // Native collection mutations are effects on the receiver, not
            // harmless reads. TypeChecker validates method availability/arity.
            // A const/let read-only view must not gain mutation through
            // add/set or Vector's push/pop/reserve entry points. Reserve is
            // also a write effect because it can relocate backing storage.
            boolean mutatingCollectionMember = java.util.Set.of(
                    "add", "set", "push", "pop", "reserve", "sort", "sort_desc", "erase_swap", "insert", "remove_at", "$sort_rows")
                    .contains(member.member());
            Ast.TypeRef memberReceiverType = receiverType(member.receiver(), scope);
            requireWritableStream(member, memberReceiverType, scope);
            if (Set.of("sort", "sort_desc").contains(member.member())
                    && memberReceiverType != null) {
                Ast.TypeRef target = memberReceiverType.isBorrow()
                        ? memberReceiverType.borrowedTarget() : memberReceiverType;
                if (Set.of("Array", "List", "Vector").contains(target.name())
                        && findClass(target.name()) == null && !hasLocalTypeAliasNamed(target.name())) {
                    if (!(member.receiver() instanceof Ast.NameExpr name)
                            || memberReceiverType.isBorrow()
                            || !target.name().equals("Array")
                            || target.arguments().size() != 1
                            || !target.arguments().getFirst().name().equals("int")
                            || !target.arguments().getFirst().arguments().isEmpty()
                            || !call.arguments().isEmpty() || call.typeArgumentsPresent()) {
                        throw error(E_UNSUPPORTED, "bounded sort requires a named mutable owned Array<int> receiver and no arguments");
                    }
                    VarState owner = requireState(scope, name.name());
                    if (owner.kind == ValueKind.IMM_BORROW || owner.kind == ValueKind.MUT_BORROW) {
                        throw error(E_BORROW, "bounded sort requires an owned receiver");
                    }
                    requireChangeableReceiver(member.receiver(), scope, "bounded collection sort");
                    return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
            }
            if (member.member().equals(TypeChecker.WITH_CAPACITY)) {
                checkExpr(call.arguments().getFirst(), scope, false);
                return checkExpr(member.receiver(), scope, true);
            }
            if (member.member().equals("snapshot") && call.arguments().size() == 1
                    && invertedElement(memberReceiverType) != null) {
                // Reads one row into an object of its own, so nothing stays borrowed.
                checkExpr(member.receiver(), scope, false);
                checkExpr(call.arguments().getFirst(), scope, false);
                return new ValueInfo(invertedElement(memberReceiverType), ValueKind.MOVE_ONLY, null);
            }
            // Legacy Array/List.get returns the scalar itself. Retain the
            // receiver through index evaluation even when the result is Copy.
            if (member.member().equals("get") && !call.typeArgumentsPresent()
                    && member.receiver() instanceof Ast.NameExpr receiverName
                    && memberReceiverType != null && call.arguments().size() == 1) {
                Ast.TypeRef sequence = memberReceiverType.isBorrow()
                        ? memberReceiverType.borrowedTarget() : memberReceiverType;
                if ((sequence.name().equals("Array") || sequence.name().equals("List"))
                        && sequence.arguments().size() == 1 && !sequence.inferArguments()
                        && findClass(sequence.name()) == null && !hasLocalTypeAliasNamed(sequence.name())) {
                    Ast.TypeRef element = sequence.arguments().getFirst();
                    if (element.isSequenceShape() && element.arguments().size() == 1)
                        element = element.arguments().getFirst();
                    if (isPrimitiveCopyType(element) && isCopyType(element)
                            && findClass(element.name()) == null && !hasLocalTypeAliasNamed(element.name())) {
                        VarState owner = requireState(scope, receiverName.name());
                        requireUsable(owner, receiverName.name(), false);
                        VarState root = ownershipRoot(owner);
                        beginPersistentBorrow(owner, false);
                        try {
                            ValueInfo index = checkExpr(call.arguments().getFirst(), scope, false);
                            if (isBorrowValue(index) || containsMutexGuardType(index.type))
                                throw error(E_BORROW, "get index cannot carry a borrowed capability");
                            return new ValueInfo(element, ValueKind.COPY, null);
                        } finally {
                            root.immutableBorrows--;
                        }
                    }
                }
            }
            // First compiler-owned Copy<int> access path. The value is owned,
            // not a ReadLoan, and the receiver must have a stable named root.
            // Reserve a shared loan across index-argument evaluation so a
            // nested mutation or move cannot sneak between root validation
            // and the eventual checked-copy read.
            if (member.member().equals("get_copy")
                    && memberReceiverType != null
                    && (memberReceiverType.name().equals("Array")
                            || memberReceiverType.name().equals("List"))) {
                if (!(member.receiver() instanceof Ast.NameExpr receiverName)
                        || call.arguments().size() != 1
                        || memberReceiverType.arguments().size() != 1
                        || !memberReceiverType.arguments().getFirst().name().equals("int")
                        || !memberReceiverType.arguments().getFirst().arguments().isEmpty()
                        || findClass(memberReceiverType.name()) != null
                        || hasLocalTypeAliasNamed(memberReceiverType.name())) {
                    throw error(E_UNSUPPORTED, "get_copy requires a named builtin Array<int>/List<int> "
                            + "receiver and one checked index");
                }
                VarState owner = requireState(scope, receiverName.name());
                requireUsable(owner, receiverName.name(), false);
                beginPersistentBorrow(owner, false);
                VarState root = ownershipRoot(owner);
                try {
                    ValueInfo index = checkExpr(call.arguments().getFirst(), scope, false);
                    if (isBorrowValue(index) || containsMutexGuardType(index.type)) {
                        throw error(E_BORROW, "get_copy index cannot smuggle a borrowed capability");
                    }
                } finally {
                    if (root.immutableBorrows <= 0) {
                        throw new IllegalStateException("missing get_copy shared root loan");
                    }
                    root.immutableBorrows--;
                }
                Ast.TypeRef intType = Ast.TypeRef.simple("int");
                Ast.TypeRef result = new Ast.TypeRef("Option", List.of(intType), false);
                return new ValueInfo(result, ValueKind.COPY, null);
            }
            if (memberReceiverType == null
                    && mutatingCollectionMember
                    && (member.receiver() instanceof Ast.MemberExpr
                        || member.receiver() instanceof Ast.IndexExpr)) {
                // Nested collection receivers are mutable *places*, not opaque
                // host callables. Resolve the owning root so a live projected
                // loan cannot be bypassed by holder.items.add(...) or set(...).
                memberReceiverType = borrowPlace(member.receiver(), scope).type();
            }
            if (memberReceiverType != null) {
                Ast.TypeRef concreteCollection = memberReceiverType.isBorrow()
                        ? memberReceiverType.borrowedTarget() : memberReceiverType;
                if ((concreteCollection.name().equals("Array")
                        || concreteCollection.name().equals("List")
                        || concreteCollection.name().equals("Vector"))
                        && mutatingCollectionMember) {
                    requireChangeableReceiver(
                            member.receiver(),
                            scope,
                            "collection method '" + (member.member().equals("$sort_rows") ? "sort_by_key" : member.member()) + "'");
                }
            }

            if (member.receiver() instanceof Ast.NameExpr receiverName
                    && receiverName.name().equals("self")
                    && member.member().equals("end_with_cleanup")) {
                VarState actorSelf = scope.lookup("self");
                if (actorSelf != null) {
                    actorSelf.debugName = "self";
                }
                if (actorSelf != null && isActorConfinedBorrow(actorSelf)) {
                    if (call.arguments().size() == 1
                            && call.arguments().getFirst() instanceof Ast.LambdaExpr cleanup) {
                        checkLambda(cleanup, scope, null, true);
                    } else {
                        for (Ast.Expr argument : call.arguments()) {
                            checkExpr(argument, scope, false);
                        }
                    }
                    return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                }
            }

            Ast.ClassDecl staticClass = classNamespaceOf(member.receiver(), scope);
            if (staticClass != null) {
                Ast.MethodDecl staticFunction = findStaticMethod(
                        staticClass, member.member(), call.arguments().size(), new LinkedHashSet<>());
                if (staticFunction != null) {
                    CallSignature signature = specializeCall(
                            staticFunction.genericParameters(),
                            staticFunction.genericParameters(),
                            staticFunction.parameters(),
                            staticFunction.returnType(),
                            call,
                            scope,
                            Map.of());
                    if (!staticFunction.async()) recordRuntimeParkingCall(staticFunction, scope, staticFunction.name());
                    if (staticFunction.suspends()) checkExplicitSuspension(scope, "suspends call " + staticFunction.name());
                    checkArguments(
                            call.arguments(),
                            signature.parameters(),
                            scope,
                            "static function " + staticClass.name() + "." + staticFunction.name(), staticFunction.suspends());
                    Ast.TypeRef callResult = callableResultType(signature.result(), staticFunction.async(), false);
                    return new ValueInfo(callResult, kindOfType(callResult), null);
                }
            }

            if (member.receiver() instanceof Ast.NameExpr receiverName) {
                VarState receiverState = scope.lookup(receiverName.name());
                if (receiverState != null) {
                    requireUsable(receiverState, receiverName.name(), false);
                    Ast.TypeRef receiverType = receiverState.type;

                    if (receiverType.name().equals("BoundedQueue")
                            && findClass("BoundedQueue") == null && !hasLocalTypeAliasNamed("BoundedQueue")
                            && receiverType.arguments().size() == 1) {
                        Ast.TypeRef element = receiverType.arguments().getFirst();
                        Ast.TypeRef push =
                                new Ast.TypeRef("QueuePush", List.of(element), false);
                        Ast.TypeRef pop =
                                new Ast.TypeRef("QueuePop", List.of(element), false);
                        switch (member.member()) {
                            case "new_ticket" -> {
                                if (call.arguments().isEmpty()) {
                                    return new ValueInfo(
                                            Ast.TypeRef.simple("QueueTicket"),
                                            ValueKind.COPY,
                                            null);
                                }
                            }
                            case "try_push" -> {
                                if (call.arguments().size() == 2) {
                                    ValueInfo payload =
                                            checkExpr(call.arguments().get(0), scope, true);
                                    if (payload.type != null && payload.type.isBorrow()) {
                                        throw error(E_UNSUPPORTED, "BoundedQueue push requires an owned payload");
                                    }
                                    if (containsMutexGuardType(payload.type)) {
                                        throw error(E_GUARD, "BoundedQueue cannot transport MutexGuard");
                                    }
                                    checkExpr(call.arguments().get(1), scope, false);
                                    Ast.TypeRef result = member.member().equals("push_async")
                                            ? new Ast.TypeRef("Future", List.of(push), false)
                                            : push;
                                    return new ValueInfo(
                                            result, kindOfType(result), null);
                                }
                            }
                            case "try_pop" -> {
                                if (call.arguments().isEmpty()) {
                                    return new ValueInfo(pop, kindOfType(pop), null);
                                }
                            }
                            case "close", "is_closed" -> {
                                if (call.arguments().isEmpty()) {
                                    return new ValueInfo(
                                            Ast.TypeRef.simple("bool"),
                                            ValueKind.COPY,
                                            null);
                                }
                            }
                            case "capacity", "generation", "pending_registrations" -> {
                                if (call.arguments().isEmpty()) {
                                    return new ValueInfo(
                                            Ast.TypeRef.simple("int"),
                                            ValueKind.COPY,
                                            null);
                                }
                            }
                            default -> {
                                // TypeChecker owns unknown-member diagnostics.
                            }
                        }
                    }

                    if (receiverType.name().equals("QueueTicket")
                            && findClass("QueueTicket") == null && !hasLocalTypeAliasNamed("QueueTicket")
                            && receiverType.arguments().isEmpty()) {
                        if (call.arguments().isEmpty()) {
                            return switch (member.member()) {
                                case "cancel", "is_cancelled", "is_settled" ->
                                        new ValueInfo(
                                                Ast.TypeRef.simple("bool"),
                                                ValueKind.COPY,
                                                null);
                                case "generation", "id" ->
                                        new ValueInfo(
                                                Ast.TypeRef.simple("int"),
                                                ValueKind.COPY,
                                                null);
                                default -> new ValueInfo(
                                        Ast.TypeRef.inferred(),
                                        ValueKind.MOVE_ONLY,
                                        null);
                            };
                        }
                    }

                    if ((receiverType.name().equals("QueuePush")
                                    || receiverType.name().equals("QueuePop"))
                            && findClass(receiverType.name()) == null && !hasLocalTypeAliasNamed(receiverType.name())
                            && receiverType.arguments().size() == 1
                            && member.member().equals("take_value")
                            && call.arguments().isEmpty()) {
                        Ast.TypeRef element = receiverType.arguments().getFirst();
                        if (!isCopyType(element)) {
                            move(receiverState, receiverName.name());
                        }
                        Ast.TypeRef result =
                                new Ast.TypeRef("Option", List.of(element), false);
                        return new ValueInfo(result, kindOfType(result), null);
                    }

                    if ((receiverType.name().equals("Mutex") || receiverType.name().equals("SharedMutex"))
                            && receiverType.arguments().size() == 1) {
                        // Invariant-level mutual exclusion is only safe to compose when
                        // nested acquisitions have a statically proven order. Until
                        // ordered multi-lock capabilities are implemented, reject
                        // re-acquisition (including try/async forms) while a guard
                        // or an inline protected-state callback is still active.
                        // A second handle may alias the first mutex, so merely
                        // comparing receiver names would be unsound.
                        boolean acquiringMutex = switch (member.member()) {
                            case "lock", "try_lock", "lock_async", "with_lock", "recover" -> true;
                            default -> false;
                        };
                        if (acquiringMutex && (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard())) {
                            throw error(E_GUARD, "nested mutex acquisition requires a proven lock order; "
                                    + "release the current MutexGuard before acquiring another mutex");
                        }
                        Ast.TypeRef element = receiverType.arguments().getFirst();
                        if (member.member().equals("lock") && call.arguments().isEmpty()) {
                            return new ValueInfo(new Ast.TypeRef("MutexGuard", List.of(element), false), ValueKind.MOVE_ONLY, null);
                        }
                        if (member.member().equals("try_lock") && call.arguments().isEmpty()) {
                            Ast.TypeRef guard = new Ast.TypeRef("MutexGuard", List.of(element), false);
                            return new ValueInfo(new Ast.TypeRef("Option", List.of(guard), false), ValueKind.MOVE_ONLY, null);
                        }
                        if (member.member().equals("lock_async") && call.arguments().isEmpty()) {
                            Ast.TypeRef guard = new Ast.TypeRef("MutexGuard", List.of(element), false);
                            return new ValueInfo(new Ast.TypeRef("Future", List.of(guard), false), ValueKind.MOVE_ONLY, null);
                        }
                        if ((member.member().equals("with_lock") || member.member().equals("recover"))
                                && call.arguments().size() == 1) {
                            if (!(call.arguments().getFirst() instanceof Ast.LambdaExpr lambda)) {
                                throw error(E_UNSUPPORTED, member.member()
                                        + " requires an inline lambda so protected mutex state remains lexical");
                            }
                            if (member.member().equals("recover") && !receiverType.name().equals("SharedMutex")) {
                                throw error(E_TYPE, "recover is only available on SharedMutex<T>");
                            }
                            if (lambda.parameters().size() != 1) {
                                throw error(E_UNSUPPORTED, member.member() + " callback must accept exactly one protected-value parameter");
                            }
                            Ast.Param original = lambda.parameters().getFirst();
                            Ast.Param protectedParam = new Ast.Param(
                                    Ast.TypeRef.borrowed(element, true),
                                    original.name(),
                                    original.structural(),
                                    false);
                            Ast.LambdaExpr protectedLambda = new Ast.LambdaExpr(
                                    List.of(protectedParam), lambda.expressionBody(), lambda.blockBody(),
                                    lambda.nonLexical(), lambda.declaredReturnType(), lambda.suspends());
                            mutexCriticalSectionDepth++;
                            try {
                                checkLambda(protectedLambda, scope, null);
                            } finally {
                                mutexCriticalSectionDepth--;
                            }
                            return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
                        }
                    }
                    if (isMutexGuardType(receiverType) && member.member().equals("release") && call.arguments().isEmpty()) {
                        move(receiverState, receiverName.name());
                        return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                    }
                    if (isMutexGuardType(receiverType) && member.member().equals("is_released") && call.arguments().isEmpty()) {
                        return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
                    }
                    if (isMutexGuardType(receiverType)) {
                        Ast.TypeRef protectedType = receiverType.arguments().getFirst();
                        if ((protectedType.name().equals("List")
                                || protectedType.name().equals("Array")
                                || protectedType.name().equals("Vector"))
                                && protectedType.arguments().size() == 1) {
                            Ast.TypeRef element = protectedType.arguments().getFirst();
                            switch (member.member()) {
                                case "size" -> {
                                    if (call.arguments().isEmpty()) {
                                        return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
                                    }
                                }
                                case "get" -> {
                                    if (call.arguments().size() == 1) {
                                        checkExpr(call.arguments().getFirst(), scope, false);
                                        if (!isCopyType(element)) {
                                            throw error(E_BORROW, "cannot extract move-only List element through a MutexGuard; "
                                                    + "mutate it under the guard or replace it as a whole");
                                        }
                                        return new ValueInfo(element, ValueKind.COPY, null);
                                    }
                                }
                                case "add", "push" -> {
                                    if (call.arguments().size() == 1) {
                                        ValueInfo value = checkExpr(call.arguments().getFirst(), scope, true);
                                        if (containsMutexGuardType(value.type)) {
                                            throw error(E_LIFETIME, "MutexGuard cannot be stored inside protected List state");
                                        }
                                        return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                                    }
                                }
                                case "pop" -> {
                                    // Moving the last element out of a guarded
                                    // collection needs an explicit owned-result
                                    // proof. Do not fabricate raw Option arity
                                    // or treat a live MutexGuard as a move token.
                                    throw error(E_UNSUPPORTED, "cannot pop from protected Vector through MutexGuard without an owned-result transfer proof");
                                }
                                case "reserve" -> {
                                    if (call.arguments().size() == 1) {
                                        checkExpr(call.arguments().getFirst(), scope, false);
                                        return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                                    }
                                }
                                case "set" -> {
                                    if (call.arguments().size() == 2) {
                                        checkExpr(call.arguments().get(0), scope, false);
                                        ValueInfo value = checkExpr(call.arguments().get(1), scope, true);
                                        if (containsMutexGuardType(value.type)) {
                                            throw error(E_LIFETIME, "MutexGuard cannot be stored inside protected List state");
                                        }
                                        return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                                    }
                                }
                                default -> {
                                    // Fall through to class/unknown guarded-member handling.
                                }
                            }
                        }
                    }
                }
            }
            ValueInfo receiverValue = checkExpr(member.receiver(), scope, false);
            requireKnownReceiverBorrow(receiverValue);
            Ast.TypeRef concreteReceiver = receiverType(member.receiver(), scope);
            if (concreteReceiver == null) {
                concreteReceiver = receiverValue.type.isBorrow()
                        ? receiverValue.type.borrowedTarget() : receiverValue.type;
            }
            // Checking the callee again would evaluate a call receiver twice, so
            // `t.get_ready().map(f)` would take the one result of `t` two times.
            opaqueCallReceiver = member.receiver() instanceof Ast.CallExpr
                    && (concreteReceiver.name().equals(Ast.TypeRef.inferred().name())
                            || isTextType(concreteReceiver)
                            || concreteReceiver.name().equals("Future") || isTaskFuture(concreteReceiver));
            if (borrowedHttpResponseReceiver(member, receiverValue, concreteReceiver, scope)) {
                // Staging the response is synchronous. Its affine receipt can
                // be retired by discarding this direct middleware operation,
                // but cannot escape the receiver's call-scoped loan.
                if (discardedExpression != call) {
                    throw error(E_BORROW, "HTTP response Future from a borrowed exchange cannot escape the call-scoped loan");
                }
                ensureMutableReceiver(member.receiver(), scope, "HTTP response");
                recordUnresolvedRuntimeParkingCall(scope, "HTTP response");
                for (Ast.Expr argument : call.arguments()) {
                    ValueInfo checked = checkExpr(argument, scope, true);
                    if (containsMutexGuardType(checked.type)) {
                        throw error(E_GUARD, "guard-bearing values cannot cross an HTTP response boundary");
                    }
                }
                return new ValueInfo(new Ast.TypeRef("Future",
                        List.of(Ast.TypeRef.simple("void")), false), ValueKind.MOVE_ONLY, null);
            }
            // Do not let a chained factory call or a projected mutex receiver
            // evade the nested-lock gate above, which handles named locals.
            // TypeChecker already recognizes these builtin receiver types.
            boolean acquiringMutex = switch (member.member()) {
                case "lock", "try_lock", "lock_async", "with_lock", "recover" -> true;
                default -> false;
            };
            if (acquiringMutex && concreteReceiver != null
                    && (concreteReceiver.name().equals("Mutex")
                            || concreteReceiver.name().equals("SharedMutex"))
                    && concreteReceiver.arguments().size() == 1
                    && (mutexCriticalSectionDepth > 0 || scope.hasLiveMutexGuard())) {
                throw error(E_GUARD, "nested mutex acquisition requires a proven lock order; "
                        + "release the current MutexGuard before acquiring another mutex");
            }
            // Non-name receivers (e.g. Mutex.new(3).with_lock(...)) must
            // receive the same lexical protected-state treatment as named
            // mutex locals. Otherwise their callbacks run through the
            // generic call fallback without a critical-section admission fence.
            if (concreteReceiver != null
                    && (concreteReceiver.name().equals("Mutex")
                            || concreteReceiver.name().equals("SharedMutex"))
                    && concreteReceiver.arguments().size() == 1
                    && (member.member().equals("with_lock")
                            || member.member().equals("recover"))
                    && call.arguments().size() == 1) {
                if (member.member().equals("recover")
                        && !concreteReceiver.name().equals("SharedMutex")) {
                    throw error(E_TYPE, "recover is only available on SharedMutex<T>");
                }
                if (!(call.arguments().getFirst() instanceof Ast.LambdaExpr lambda)) {
                    throw error(E_LIFETIME, member.member()
                            + " requires an inline lambda so protected mutex state remains lexical");
                }
                if (lambda.parameters().size() != 1) {
                    throw error(E_ARITY, member.member()
                            + " callback must accept exactly one protected-value parameter");
                }
                Ast.Param original = lambda.parameters().getFirst();
                Ast.Param protectedParam = new Ast.Param(
                        Ast.TypeRef.borrowed(concreteReceiver.arguments().getFirst(), true),
                        original.name(),
                        original.structural(),
                        false);
                Ast.LambdaExpr protectedLambda = new Ast.LambdaExpr(
                        List.of(protectedParam), lambda.expressionBody(), lambda.blockBody(),
                        lambda.nonLexical(), lambda.declaredReturnType(), lambda.suspends());
                mutexCriticalSectionDepth++;
                try {
                    checkLambda(protectedLambda, scope, null);
                } finally {
                    mutexCriticalSectionDepth--;
                }
                return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
            }
            // Bytes v1 (spec chapter 26): read-only members never consume the
            // receiver; equals/concat only read their argument. Results are
            // fresh owned values (move-only Bytes/List) or copyable scalars.
            if (findClass("Bytes") == null && isBytesReceiver(member.receiver(), concreteReceiver, scope)) {
                ValueInfo bytesResult = switch (member.member()) {
                    case "size", "byte_at", "index_of",
                            "read_u16_be", "read_i16_be", "read_u32_be", "read_i32_be", "read_i64_be",
                            "crc32c", "crc32" ->
                            new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
                    case "equals" ->
                            new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
                    case "read_uvarint", "read_zigzag_varint" -> new ValueInfo(
                            Ast.TypeRef.tupleType(List.of(
                                    Ast.TypeRef.simple("int"), Ast.TypeRef.simple("int"))),
                            ValueKind.COPY, null);
                    case "slice", "concat", "copy" ->
                            new ValueInfo(Ast.TypeRef.simple("Bytes"), ValueKind.MOVE_ONLY, null);
                    case "to_list" -> new ValueInfo(
                            new Ast.TypeRef("List", List.of(Ast.TypeRef.simple("int")), false),
                            ValueKind.MOVE_ONLY, null);
                    case "to_utf8" -> new ValueInfo(
                            new Ast.TypeRef("Option", List.of(Ast.TypeRef.simple("string")), false),
                            ValueKind.COPY, null);
                    default -> null;
                };
                if (bytesResult != null) {
                    for (Ast.Expr argument : call.arguments()) checkExpr(argument, scope, false);
                    return bytesResult;
                }
            }
            // Async TCP v1.1: split() CONSUMES the connection and yields two
            // independently owned, affine halves.
            if (concreteReceiver != null
                    && concreteReceiver.name().equals("NioConnection")
                    && concreteReceiver.arguments().isEmpty()
                    && findClass("NioConnection") == null
                    && member.member().equals("split")
                    && call.arguments().isEmpty()) {
                if (member.receiver() instanceof Ast.NameExpr socketName) {
                    VarState socketState = scope.lookup(socketName.name());
                    if (socketState != null) move(socketState, socketName.name());
                }
                return new ValueInfo(
                        Ast.TypeRef.tupleType(List.of(
                                Ast.TypeRef.simple("NioReader"), Ast.TypeRef.simple("NioWriter"))),
                        ValueKind.MOVE_ONLY, null);
            }
            // Direct guest Map methods share indexed-assignment's exclusive
            // receiver proof. Never fall through to an unchecked Java method.
            if (concreteReceiver != null
                    && concreteReceiver.name().equals("Map")
                    && concreteReceiver.arguments().size() == 2
                    && findClass("Map") == null
                    && Set.of("get_optional", "delete", "put", "set").contains(member.member())) {
                Ast.TypeRef mapValue = concreteReceiver.arguments().get(1);
                boolean mutating = !member.member().equals("get_optional");
                int expected = member.member().equals("put") || member.member().equals("set") ? 2 : 1;
                if (call.arguments().size() != expected) {
                    throw error(E_ARITY, "Map." + member.member() + " requires " + expected + " argument(s)");
                }
                if (mutating) {
                    ensureMapMutationReceiver(member.receiver(), scope);
                }
                for (Ast.Expr argument : call.arguments()) {
                    // Lookup/delete borrow a key; put/set transfer the new
                    // scalar key/value. Do not consume a Bytes key on lookup.
                    ValueInfo checked = checkExpr(argument, scope,
                            member.member().equals("put") || member.member().equals("set"));
                    if (isBorrowValue(checked) || containsBorrowType(checked.type)) {
                        throw error(E_LIFETIME, "Map keys and values must be owned; borrowed payloads cannot escape");
                    }
                }
                return switch (member.member()) {
                    case "set" -> new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                    case "delete" -> new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
                    default -> new ValueInfo(
                            new Ast.TypeRef("Option", List.of(mapValue), false),
                            isCopyType(mapValue) ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
                };
            }
            // Array map/filter/reduce call their inline callback before they
            // return, so the callback may read the same Array through a loan.
            if (concreteReceiver != null
                    && concreteReceiver.name().equals("Array")
                    && findClass("Array") == null
                    && Set.of("map", "filter", "reduce").contains(member.member())
                    && member.receiver() instanceof Ast.NameExpr source
                    && scope.lookup(source.name()) != null
                    && !call.arguments().isEmpty()
                    && call.arguments().getLast() instanceof Ast.LambdaExpr callback) {
                VarState root = scope.lookup(source.name());
                requireUsable(root, source.name(), false);
                recordFunctionValueCall(scope, "collection callback");
                for (Ast.Expr argument : call.arguments().subList(0, call.arguments().size() - 1)) {
                    if (containsMutexGuardType(checkExpr(argument, scope, true).type)) {
                        throw error(E_GUARD, "guard-bearing values cannot cross an arbitrary call boundary");
                    }
                }
                callbackReadSource = root;
                try {
                    checkLambda(callback, scope, null);
                } finally {
                    callbackReadSource = null;
                }
                return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
            }
            Ast.ClassDecl klass = concreteReceiver == null ? null : findClass(concreteReceiver.name());
            ResolvedMethod target = klass == null ? null
                    : findMethodTarget(klass, concreteReceiver, member.member(), call.arguments().size(), new LinkedHashSet<>());
            Ast.InterfaceFunctionDecl slot = klass != null ? null
                    : interfaceMethod(concreteReceiver, member.member(), call.arguments().size(), new LinkedHashSet<>());
            if (slot != null && slot.mutableReceiver()) {
                requireChangeableReceiver(member.receiver(), scope, "mutable interface receiver '" + slot.name() + "'");
            }
            if (target != null) {
                Ast.MethodDecl method = target.method();
                if (AnnotationExpander.isGeneratedFromJsonSetter(method)) {
                    requireChangeableReceiver(
                            member.receiver(),
                            scope,
                            "generated JSON setter '" + method.name() + "'");
                }
                if (method.explicitReceiverType() != null
                        && method.explicitReceiverType().isBorrow()
                        && method.explicitReceiverType().mutableBorrow()) {
                    requireChangeableReceiver(
                            member.receiver(),
                            scope,
                            "mutable method receiver '" + method.name() + "'");
                }
                if (method.explicitReceiverType() == null
                        && target.owner().actorKind() == Ast.ActorKind.NONE
                        && writesReceiver(method)) {
                    // A method that writes its object holds an inferred exclusive
                    // self loan, so its receiver must be writable at the call site.
                    requireChangeableReceiver(
                            member.receiver(),
                            scope,
                            "field-mutating method receiver '" + method.name() + "'");
                }
                if (!lentPlaces.isEmpty() && target.owner().actorKind() == Ast.ActorKind.NONE
                        && mayWriteReceiver(target.owner(), method)) {
                    // An override of a reading method may still write.
                    requirePlaceNotLent(receiverPlace(member.receiver(), scope), scope, "change");
                }
                boolean protectedReceiver = false;
                if (member.receiver() instanceof Ast.NameExpr receiverName) {
                    VarState receiverState = scope.lookup(receiverName.name());
                    protectedReceiver = receiverState != null && isScopedMutexReceiver(receiverState);
                }
                Map<String, Ast.TypeRef> ownerBindings = genericBindings(
                        target.owner().genericParameters(), target.ownerType().arguments());
                List<String> allGenerics = new ArrayList<>(target.owner().genericParameters());
                allGenerics.addAll(method.genericParameters());
                CallSignature signature = specializeCall(
                        allGenerics, method.genericParameters(),
                        method.parameters(), method.returnType(), call, scope, ownerBindings);
                // The declared method alone cannot prove the runtime override
                // nonparking. Keep its exact edge and conservatively include
                // an opaque target until the dispatch-family proof is wired.
                if (!method.async()) {
                    recordRuntimeParkingCall(method, scope, method.name());
                    recordUnresolvedRuntimeParkingCall(scope, "unresolved instance dispatch " + method.name());
                }
                if (method.suspends()) {
                    checkExplicitSuspension(scope, "suspends call " + method.name());
                    // An instance call lends its object until the call ends. That loan may
                    // cross a wait only when it is proven read-only and its target stays
                    // valid (atto-spec decisions/2026-12-22-suspension.md, rule 2). The caller
                    // waits in the same task and still owns the object, so it stays valid.
                    // Actor-self continuation ownership is a different domain.
                    if (target.owner().actorKind() == Ast.ActorKind.NONE && !method.isStatic()
                            && mayWriteReceiver(target.owner(), method)) {
                        throw error(E_LOAN_SUSPEND, "method " + method.name()
                                + " cannot suspend while an ordinary receiver borrow is live: it changes its object");
                    }
                }
                // In b.add(1).add(2) the second call lends b as well.
                Ast.Expr lent = receiverPlace(member.receiver(), scope);
                // The loan of the object starts before the arguments, and lasts until the
                // call ends (atto-spec language/implicit-argument-borrow-v1.md). So no
                // argument may read an object that the method writes.
                boolean exclusive = declaresWritableReceiver(method)
                        || target.owner().actorKind() == Ast.ActorKind.NONE && writesReceiver(method);
                if (lent instanceof Ast.NameExpr receiverName
                        && scope.lookup(receiverName.name()) != null) {
                    VarState receiver = requireState(scope, receiverName.name());
                    requireWhole(ownershipRoot(receiver), receiverName.name());
                    beginPersistentBorrow(receiver, exclusive);
                    VarState root = ownershipRoot(receiver);
                    try {
                        checkArguments(call.arguments(), signature.parameters(), scope, "method " + method.name(), method.suspends());
                    } finally {
                        if (exclusive ? !root.mutableBorrowed : root.immutableBorrows <= 0)
                            throw new IllegalStateException("missing method receiver loan");
                        if (exclusive) root.mutableBorrowed = false;
                        else root.immutableBorrows--;
                    }
                } else if (exclusive && firstField(lent) != null
                        && usesOnlyOtherFields(call.arguments(), firstField(lent), scope)) {
                    // a.d.put(a.n) lends a.d, and no argument can reach that field.
                    validateBorrow(borrowPlace(lent, scope).owner(), true);
                    checkArguments(call.arguments(), signature.parameters(), scope, "method " + method.name(), method.suspends());
                } else if (lent instanceof Ast.MemberExpr
                        || lent instanceof Ast.IndexExpr) {
                    // The implicit receiver is a live loan even when its place
                    // is projected. Reserve the containing owner for the whole
                    // argument evaluation, also when an argument uses the owner
                    // in a way that does not name one of its other fields.
                    BorrowPlace place = borrowPlace(lent, scope);
                    beginPersistentBorrow(place.owner(), exclusive);
                    VarState root = ownershipRoot(place.owner());
                    try {
                        checkArguments(call.arguments(), signature.parameters(), scope, "method " + method.name(), method.suspends());
                    } finally {
                        if (exclusive) root.mutableBorrowed = false;
                        else root.immutableBorrows--;
                    }
                } else {
                    checkArguments(call.arguments(), signature.parameters(), scope, "method " + method.name(), method.suspends());
                }
                if (protectedReceiver && !isCopyType(signature.result())
                        && !signature.result().name().equals("void")) {
                    throw error(E_LIFETIME, "method '" + target.owner().name() + "." + method.name()
                            + "' cannot return move-only state through a mutex guard/critical-section borrow");
                }
                Ast.TypeRef result = givesBackReceiver(signature.result())
                        ? concreteReceiver : signature.result();
                Ast.TypeRef callResult = callableResultType(result, method.async(), false);
                return new ValueInfo(callResult, kindOfType(callResult), null);
            }
            if (klass == null && concreteReceiver != null) {
                ResolvedInterfaceMethod resolved = findInterfaceMethod(
                        concreteReceiver, member.member(), call.arguments().size(), new HashSet<>());
                if (resolved != null) return checkInterfaceCall(call, member, resolved, scope);
            }
        }

        ValueInfo callee = opaqueCallReceiver
                ? new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null)
                : checkExpr(call.callee(), scope, false);
        if (call.callee() instanceof Ast.MemberExpr combinator) takeTaskResultForCombinator(combinator, scope);
        // A call only needs a loan of the function.
        Ast.TypeRef calleeType = callee.type != null && callee.type.isBorrow()
                && isFunctionValueType(callee.type.borrowedTarget()) ? callee.type.borrowedTarget() : callee.type;
        Ast.TypeRef callableType = waitingShape(calleeType) != null ? waitingShape(calleeType) : calleeType;
        if (calleeType != null && calleeType.suspendingShape() != null) {
            checkExplicitSuspension(scope, "call of a suspending function value");
        }
        if (callableType != null
                && !callableType.isBorrow()
                && (callableType.name().equals("Fnc") || callableType.name().equals("Function"))
                && !callableType.arguments().isEmpty()) {
            int parameterCount = callableType.arguments().size() - 1;
            if (parameterCount == call.arguments().size()) {
                // Only the original checked local binding is trusted. Aliases,
                // stored callbacks, recursive/dynamic dispatch and other body
                // shapes continue down the ordinary readonly Fnc boundary.
                if (parameterCount == 1 && call.callee() instanceof Ast.NameExpr callbackName) {
                    VarState callback = scope.lookup(callbackName.name());
                    if (callback != null && callback.directScalarWriteCallback && !callback.moved
                            && callback.origin == Origin.LOCAL && callback.aliasSource == null
                            && callback.borrowSource == null && !callback.rebindable) {
                        Ast.TypeRef formal = callableType.arguments().getFirst();
                        Ast.Expr expression = call.arguments().getFirst();
                        if (!(expression instanceof Ast.UnaryExpr unary) || !unary.operator().equals("&mut")
                                || !(unary.operand() instanceof Ast.NameExpr named)) {
                            throw error(E_BORROW, "direct scalar callback requires explicit exclusive owner loan");
                        }
                        VarState owner = requireState(scope, named.name());
                        if (owner.kind != ValueKind.MOVE_ONLY || owner.aliasSource != null
                                || owner.borrowSource != null || owner.origin != Origin.LOCAL
                                || !owner.type.equals(formal.borrowedTarget())) {
                            throw error(E_BORROW, "direct scalar callback requires an exact local owned argument");
                        }
                        checkArgument(expression, new Ast.Param(formal, named.name(), false, false),
                                scope, "direct scalar callback", 1);
                        beginPersistentBorrow(owner, true);
                        try {
                            // No runtime parking edge: the authenticated body
                            // consists only of a checked primitive field store
                            // and void return. This is not a general Fnc effect.
                            return new ValueInfo(Ast.TypeRef.simple("void"), ValueKind.COPY, null);
                        } finally {
                            VarState root = ownershipRoot(owner);
                            if (!root.mutableBorrowed) throw new IllegalStateException("missing direct callback loan");
                            root.mutableBorrowed = false;
                        }
                    }
                }
                List<VarState> callLoans = new ArrayList<>();
                try {
                    for (int i = 0; i < call.arguments().size(); i++) {
                        Ast.Expr expression = call.arguments().get(i);
                        boolean byReadLoan = !isCopyType(callableType.arguments().get(i));
                        if (byReadLoan) rejectReadonlyInvocationTransfer(expression, "first-class Fnc");
                        ValueInfo argument = checkExpr(expression, scope, false);
                        if (containsMutexGuardType(argument.type)) {
                            throw error(E_GUARD, "guard-bearing values cannot cross a first-class Fnc call boundary");
                        }
                        if (argument.kind == ValueKind.MUT_BORROW) {
                            throw error(E_MUTABILITY, "ordinary Fnc<T,...> parameters are read-only call borrows; use an explicit mutable callable contract when that surface lands");
                        }
                        if (byReadLoan) {
                            VarState root = readonlyInvocationRoot(expression, scope);
                            if (root != null) {
                                beginPersistentBorrow(root, false);
                                callLoans.add(root);
                            } else if (isBorrowValue(argument)) {
                                throw error(E_BORROW, "first-class Fnc argument borrow requires known root provenance");
                            }
                        }
                    }
                    // Check while invocation-created read loans are still live;
                    // checking only before argument evaluation misses them.
                    recordUnresolvedRuntimeParkingCall(scope, "unresolved first-class Fnc");
                } finally {
                    for (int i = callLoans.size() - 1; i >= 0; i--) {
                        VarState root = callLoans.get(i);
                        if (root.immutableBorrows <= 0) throw new IllegalStateException("missing Fnc argument loan");
                        root.immutableBorrows--;
                    }
                }
                // The read loans of the arguments live exactly as long as this
                // call, and the caller cannot run during it. Only older loans
                // can be broken by a suspension of the callee.
                if (sendableShape(callee.type) != null) {
                    // A worker may suspend: the call awaits a task that it returns.
                    checkExplicitSuspension(scope, "call a Sendable function, which may suspend,");
                } else {
                    recordRuntimeParkingCall(functionValueParkingTarget, scope, "unresolved first-class Fnc");
                }
                Ast.TypeRef result = callableType.arguments().getLast();
                return new ValueInfo(result, kindOfType(result), null);
            }
        }

        // Unknown host/dynamic callables remain conservative and consuming.
        if (runsNoFunctionValue(call, scope)) recordUnresolvedRuntimeParkingCall(scope, "unresolved dynamic callable");
        else recordFunctionValueCall(scope, "unresolved dynamic callable");
        for (Ast.Expr arg : call.arguments()) {
            // The type checker admits it here only as a value, such as an element of
            // Array<susp fnc(int) => int>; it is not a task of its own.
            if (arg instanceof Ast.LambdaExpr lambda) arg = lambda.suspendingAsWritten();
            ValueInfo argument = checkExpr(arg, scope, true);
            if (containsMutexGuardType(argument.type)) {
                throw error(E_GUARD, "guard-bearing values cannot cross an arbitrary call boundary");
            }
        }
        return new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
    }

    private boolean isBooleanIntrinsicCall(Ast.CallExpr call, Scope scope) {
        if (call.callee() instanceof Ast.NameExpr name) {
            return isBooleanIntrinsicName(name.name())
                    && scope.lookup(name.name()) == null
                    && !functions.containsKey(name.name())
                    && !ambiguousFunctions.contains(name.name());
        }
        return call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals("BooleanOps")
                && isBooleanIntrinsicName(member.member())
                && scope.lookup("BooleanOps") == null
                && !modules.contains("BooleanOps");
    }

    private static boolean isBooleanIntrinsicName(String name) {
        return name.equals("And") || name.equals("Or") || name.equals("Xor");
    }

    // Staged ownership check for the two new canonical paths only.
    // Existing stdio.stdout compatibility calls are not activated here.
    private boolean isCanonicalParkingStdoutCall(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.MemberExpr write) || !write.member().equals("write")
                || !(write.receiver() instanceof Ast.MemberExpr endpoint)
                || !(endpoint.receiver() instanceof Ast.NameExpr root)
                || scope.lookup(root.name()) != null
                || modules.contains(root.name()) || importedFncs.contains(root.name())
                || classes.containsKey(root.name()) || ambiguousClasses.contains(root.name())
                || functions.containsKey(root.name()) || ambiguousFunctions.contains(root.name())
                || interfaces.containsKey(root.name()) || ambiguousInterfaces.contains(root.name())) return false;
        if (checkedProgram.imports().stream().anyMatch(i -> i.wildcard()
                || i.names().stream().anyMatch(n -> ImportRules.localName(i, n).equals(root.name()))))
            return false;
        return root.name().equals("stdio") && endpoint.member().equals("out")
                || root.name().equals("process") && endpoint.member().equals("stdout");
    }

    private static boolean isBuiltinFormattingCall(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.MemberExpr member)) return false;
        if (member.receiver() instanceof Ast.NameExpr namespace
                && namespace.name().equals("stdio") && scope.lookup("stdio") == null) {
            return member.member().equals("print") || member.member().equals("print_blocking")
                    || member.member().equals("println") || member.member().equals("println_blocking")
                    || member.member().equals("println_async") || member.member().equals("log");
        }
        return isBuiltinStdoutCall(call, "write", scope)
                || isBuiltinStdoutCall(call, "write_blocking", scope)
                || isBuiltinStdoutCall(call, "println", scope)
                || isBuiltinStdoutCall(call, "println_blocking", scope)
                || isBuiltinStdoutCall(call, "println_async", scope)
                || isBuiltinStdoutCall(call, "log", scope)
                || isBuiltinStdoutCall(call, "log_blocking", scope)
                || isBuiltinStdoutCall(call, "log_async", scope)
                || isBuiltinStdoutCall(call, "log_list", scope)
                || isBuiltinStdoutCall(call, "log_list_async", scope);
    }

    private void checkFormattingArguments(List<Ast.Expr> arguments, Scope scope) {
        List<VarState> loans = new ArrayList<>();
        try {
            for (Ast.Expr argument : arguments) {
                Ast.Expr value = argument instanceof Ast.SpreadExpr spread ? spread.expression() : argument;
                int prefixLoans = loans.size();
                Ast.TypeRef element = formattingCollectionElement(value, scope);
                if (element != null && value instanceof Ast.CallExpr call
                        && call.callee() instanceof Ast.MemberExpr member) {
                    Set<VarState> receivers = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                    collectFormattingRoots(member.receiver(), scope, receivers);
                    for (VarState receiver : receivers) {
                        beginPersistentBorrow(receiver, false);
                        loans.add(receiver);
                    }
                }
                ValueInfo info = checkExpr(value, scope, false);
                // The generic host-call fallback cannot distinguish Copy
                // collection elements from views. Use the checked element type
                // for formatting without changing collection transfer rules.
                if (element != null) info = new ValueInfo(element, kindOfType(element), null);
                if (containsMutexGuardType(info.type))
                    throw error(E_GUARD, "MutexGuard cannot be formatted or logged");
                if (info.kind == ValueKind.COPY && info.borrowSource == null) {
                    releaseFormattingLoans(loans, prefixLoans);
                    continue;
                }
                Set<VarState> roots = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                collectFormattingRoots(value, scope, roots);
                if (roots.isEmpty() && info.borrowSource != null)
                    roots.add(ownershipRoot(info.borrowSource));
                if (roots.isEmpty() && isBorrowValue(info))
                    throw error(E_LIFETIME, "formatting a borrowed result requires proven lifetime provenance");
                for (VarState root : roots) {
                    beginPersistentBorrow(root, false);
                    loans.add(root);
                }
            }
        } finally {
            // The evaluator retains all argument values before formatting.
            // Keep earlier values frozen across later argument effects, and
            // release temporary loans on both success and validation failure.
            releaseFormattingLoans(loans, 0);
        }
    }

    private static void releaseFormattingLoans(List<VarState> loans, int prefix) {
        while (loans.size() > prefix) {
            VarState root = loans.removeLast();
            if (root.immutableBorrows <= 0)
                throw new IllegalStateException("missing formatting argument loan");
            --root.immutableBorrows;
        }
    }

    private Ast.TypeRef formattingCollectionElement(Ast.Expr value, Scope scope) {
        if (!(value instanceof Ast.CallExpr call)
                || !(call.callee() instanceof Ast.MemberExpr member)
                || !member.member().equals("get") || call.arguments().size() != 1) return null;
        Ast.TypeRef receiver = receiverType(member.receiver(), scope);
        if (receiver == null && (member.receiver() instanceof Ast.MemberExpr
                || member.receiver() instanceof Ast.IndexExpr)) {
            receiver = borrowPlace(member.receiver(), scope).type();
            if (receiver.isBorrow()) receiver = receiver.borrowedTarget();
        }
        if (receiver == null || receiver.arguments().size() != 1
                || !(receiver.name().equals("Array") || receiver.name().equals("List"))) return null;
        return receiver.arguments().getFirst();
    }

    private void collectFormattingRoots(Ast.Expr value, Scope scope, Set<VarState> roots) {
        if (value instanceof Ast.ConditionalExpr conditional) {
            collectFormattingRoots(conditional.whenTrue(), scope, roots);
            collectFormattingRoots(conditional.whenFalse(), scope, roots);
        } else if (value instanceof Ast.TryExpr) {
            throw error(E_UNSUPPORTED, "a try value is not yet admitted directly as a formatting argument; bind it first");
        } else if (value instanceof Ast.MatchExpr match) {
            if (!isCopyType(syntacticType(match.subject(), scope)))
                collectFormattingRoots(match.subject(), scope, roots);
            for (Ast.MatchValueArm arm : match.arms()) {
                if (!arm.prefixStatements().isEmpty()) {
                    throw error(E_UNSUPPORTED,
                            "value match block arms are not yet admitted directly as formatting arguments; "
                                    + "bind the owned match result first");
                }
                collectFormattingRoots(arm.value(), scope, roots);
            }
        } else if (value instanceof Ast.AssignExpr assignment) {
            // Assignment evaluates to the newly installed value, which can
            // alias its target while later format arguments are evaluated.
            collectFormattingRoots(assignment.target(), scope, roots);
        } else if (value instanceof Ast.CastExpr cast) {
            collectFormattingRoots(cast.value(), scope, roots);
        } else if (value instanceof Ast.CallExpr call) {
            if (call.callee() instanceof Ast.MemberExpr member) {
                Set<VarState> receivers = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                collectFormattingRoots(member.receiver(), scope, receivers);
                Ast.TypeRef receiver = receiverType(member.receiver(), scope);
                for (VarState root : receivers) {
                    // Owned sum/Future extraction can consume the carrier;
                    // its returned value no longer borrows that dead slot.
                    if (root.allMoved() && receiver != null
                            && Set.of("Option", "Result", "Future").contains(receiver.name())) continue;
                    roots.add(root);
                }
            } else {
                collectFormattingRoots(call.callee(), scope, roots);
            }
            for (Ast.Expr argument : call.arguments()) {
                if (argument instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("borrow")
                        || argument instanceof Ast.UnaryExpr unary
                            && (unary.operator().equals("&") || unary.operator().equals("&mut"))
                        || syntacticType(argument, scope).isBorrow()) {
                    collectFormattingRoots(argument, scope, roots);
                }
            }
        } else if (value instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            if (state != null) roots.add(ownershipRoot(state));
        } else if (value instanceof Ast.MemberExpr member
                && member.member().equals("value")
                && member.receiver() instanceof Ast.NameExpr rootName
                && isBuiltinActorEnvelopeValue(scope.lookup(rootName.name()))) {
            // Built-in actor mail/output envelopes keep their payload alive
            // throughout the synchronous formatting call. An unknown payload
            // type is safe to *view* while the enclosing envelope is loaned,
            // but it is NOT a proof for rt borrow, moving or storing the field.
            VarState root = requireState(scope, rootName.name());
            requireUsable(root, rootName.name(), false);
            roots.add(ownershipRoot(root));
        } else if (value instanceof Ast.MemberExpr || value instanceof Ast.IndexExpr) {
            Ast.Expr base = projectionBase(value);
            if (isBuiltinProcessNamespace(base, scope)) {
                // The runtime owns `process`, so there is no guest owner to pin. A local
                // named process is still in scope and takes the checked branch below.
            } else if (base instanceof Ast.NameExpr) {
                // Only a stable, checked projection may borrow an existing owner.
                roots.add(ownershipRoot(borrowPlace(value, scope, true).owner()));
            } else {
                // A projection of a temporary pins exactly what the temporary
                // itself would pin when formatted; no named owner exists.
                collectFormattingRoots(base, scope, roots);
            }
        } else {
            VarState root = invocationLoanRoot(value, scope);
            if (root != null) roots.add(root);
        }
    }

    private boolean isBuiltinActorEnvelopeValue(VarState receiver) {
        if (receiver == null || receiver.type == null) return false;
        Ast.TypeRef type = receiver.type.isBorrow()
                ? receiver.type.borrowedTarget() : receiver.type;
        return (type.name().equals("ActorOutput") || type.name().equals("ActorMail"))
                && type.arguments().size() == 1
                // A user-defined nominal class or alias must never inherit
                // privilege merely by spelling a VM protocol type's name.
                && findClass(type.name()) == null
                && !hasLocalTypeAliasNamed(type.name());
    }

    private static boolean isBuiltinProcessNamespace(Ast.Expr base, Scope scope) {
        return base instanceof Ast.NameExpr name
                && name.name().equals("process")
                && scope.lookup("process") == null;
    }

    private static boolean isBuiltinStdoutCall(Ast.CallExpr call, String memberName, Scope scope) {
        if (!(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals(memberName)) return false;
        if (!(member.receiver() instanceof Ast.MemberExpr stdout) || !stdout.member().equals("stdout")) return false;
        return stdout.receiver() instanceof Ast.NameExpr stdio
                && stdio.name().equals("stdio")
                && scope.lookup("stdio") == null;
    }

    /**
     * Ownership-side mirror of TypeChecker's built-in String signatures.
     *
     * Keep this deliberately narrow: it exists so copy-safe results such as
     * split_literal(...): List<String> retain their element ownership type.
     * Unknown/dynamic member calls remain conservative and move-only.
     */
    private ValueInfo checkBuiltinStringCall(
            Ast.MemberExpr member,
            List<Ast.Expr> arguments,
            Scope scope) {
        // A chain of the builtin literal replacement operation preserves
        // String. Only inspect syntax here. checkExpr below performs the
        // actual evaluation-order and argument ownership checks once.
        Ast.Expr base = member.receiver();
        while (base instanceof Ast.CallExpr call && call.arguments().size() == 2
                && call.callee() instanceof Ast.MemberExpr link && link.member().equals("replace_literal")) {
            base = link.receiver();
        }
        Ast.TypeRef receiver = base instanceof Ast.LiteralExpr literal && literal.value() instanceof String
                ? Ast.TypeRef.simple("String") : receiverType(base, scope);
        if (receiver == null || findClass(receiver.name()) != null || hasLocalTypeAliasNamed(receiver.name())
                || !(receiver.name().equals("string") || receiver.name().equals("String"))) {
            return null;
        }

        int arity;
        Ast.TypeRef result;
        switch (member.member()) {
            case "replace_literal" -> {
                arity = 2;
                result = Ast.TypeRef.simple("String");
            }
            case "split_literal" -> {
                arity = 1;
                result = new Ast.TypeRef(
                        "List", List.of(Ast.TypeRef.simple("String")), false);
            }
            case "codepoints" -> {
                arity = 0;
                result = new Ast.TypeRef(
                        "Array", List.of(Ast.TypeRef.simple("int")), false);
            }
            case "utf8_bytes" -> {
                arity = 0;
                result = new Ast.TypeRef(
                        "List", List.of(Ast.TypeRef.simple("int")), false);
            }
            case "trim" -> {
                arity = 0;
                result = Ast.TypeRef.simple("String");
            }
            case "is_identifier", "is_route_segment" -> {
                arity = 0;
                result = Ast.TypeRef.simple("bool");
            }
            case "starts_with", "ends_with", "contains_literal" -> {
                arity = 1;
                result = Ast.TypeRef.simple("bool");
            }
            default -> {
                return null;
            }
        }
        if (arguments.size() != arity) {
            throw error(E_ARITY, "built-in String." + member.member()
                    + " expects " + arity + " argument(s), got " + arguments.size());
        }

        checkExpr(member.receiver(), scope, false);
        for (Ast.Expr argument : arguments) {
            checkExpr(argument, scope, false);
        }
        return new ValueInfo(result, kindOfType(result), null);
    }

    /** The sealed {@code String.from_codepoints(borrow! points)} only reads its argument. */
    private ValueInfo checkStringFromCodepoints(
            Ast.MemberExpr member, List<Ast.Expr> arguments, Scope scope) {
        if (!member.member().equals("from_codepoints") || arguments.size() != 1
                || !(member.receiver() instanceof Ast.NameExpr owner) || !owner.name().equals("String")
                || scope.lookup("String") != null || modules.contains("String")
                || importedFncs.contains("String") || findClass("String") != null) return null;
        if (arguments.getFirst() instanceof Ast.RuntimeCallExpr transfer
                && (transfer.operation().equals("take") || transfer.operation().equals("move"))) {
            throw error(E_BORROW, "String.from_codepoints only reads its argument; pass it with borrow!");
        }
        checkExpr(arguments.getFirst(), scope, false);
        Ast.TypeRef result = new Ast.TypeRef("Result",
                List.of(Ast.TypeRef.simple("String"), Ast.TypeRef.simple("Error")), false);
        return new ValueInfo(result, kindOfType(result), null);
    }

    private ValueInfo checkBuiltinUtf8ListCall(
            Ast.MemberExpr member, List<Ast.Expr> arguments, Scope scope) {
        if (!member.member().equals("utf8_string")) return null;
        Ast.TypeRef receiver = receiverType(member.receiver(), scope);
        if (receiver == null) return null;
        Ast.TypeRef concrete = receiver.isBorrow() ? receiver.borrowedTarget() : receiver;
        if (!concrete.name().equals("List") || concrete.arguments().size() != 1
                || !concrete.arguments().getFirst().name().equals("int")) return null;
        if (!arguments.isEmpty()) {
            throw error(E_ARITY, "built-in List<int>.utf8_string expects 0 argument(s)");
        }
        checkExpr(member.receiver(), scope, false);
        Ast.TypeRef result = Ast.TypeRef.simple("String");
        return new ValueInfo(result, kindOfType(result), null);
    }

    private static final Set<String> HANDING_SUM_METHODS =
            Set.of("map", "map_err", "and_then", "filter", "ok_or_else");

    /** Whether the receiver is an Option or a Result, with an owner in it, that has a name or a place. */
    private boolean handsOverOwnedSum(Ast.MemberExpr member, Scope scope) {
        if (!(member.receiver() instanceof Ast.NameExpr || member.receiver() instanceof Ast.MemberExpr
                || member.receiver() instanceof Ast.IndexExpr)) return false;
        Ast.TypeRef type = receiverType(member.receiver(), scope);
        if (type == null) return false;
        Ast.TypeRef sum = type.isBorrow() ? type.borrowedTarget() : type;
        return CoreTypeRegistry.coreSumCarrier(sum.name(), sum.arguments().size()) && !isCopyType(sum);
    }

    /** Whether this is the Option or Result that such a method gave back, as in {@code held.map(f)}. */
    private boolean sumOfHandedOwner(Ast.Expr receiver, Scope scope) {
        return receiver instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && (HANDING_SUM_METHODS.contains(member.member())
                        || Set.of("or_else", "ok_or", "flatten", "transpose").contains(member.member()))
                && (handsOverOwnedSum(member, scope) || sumOfHandedOwner(member.receiver(), scope));
    }

    private ValueInfo checkBuiltinSumCall(Ast.MemberExpr member, List<Ast.Expr> arguments, Scope scope) {
        boolean query = member.member().equals("is_some") || member.member().equals("is_none")
                || member.member().equals("is_ok") || member.member().equals("is_err");
        boolean extracting = member.member().equals("unwrap") || member.member().equals("unwrap_safe")
                || member.member().equals("unwrap_all") || member.member().equals("flatten")
                || member.member().equals("expect") || member.member().equals("unwrap_or")
                || member.member().equals("unwrap_or_else")
                || member.member().equals("or_else") || member.member().equals("ok_or")
                || member.member().equals("transpose");
        // These hand what the sum holds to a function, so they use up the sum like unwrap does.
        boolean handing = HANDING_SUM_METHODS.contains(member.member());
        if (!query && !extracting && !handing) return null;
        if (sumOfHandedOwner(member.receiver(), scope)) {
            // The type of this receiver is not known here. Check it now and only now: the ordinary
            // path would check it again, and use up the owner at its root twice.
            checkExpr(member.receiver(), scope, false);
            for (Ast.Expr argument : arguments) checkExpr(argument, scope, true);
            return query ? new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null)
                    : new ValueInfo(Ast.TypeRef.inferred(), ValueKind.MOVE_ONLY, null);
        }
        if (handing && !handsOverOwnedSum(member, scope)) return null;
        if ((member.member().equals("transpose") || member.member().equals("flatten"))
                && !arguments.isEmpty()) {
            throw error(E_ARITY, member.member() + " requires zero arguments");
        }
        // A nested call has no reliably resolved result type in this checker
        // until TypeChecker supplies its typed IR. Do not inspect it here and
        // then again in generic method dispatch: that double-checks affine
        // lambda captures, and can manufacture spurious use-after-move errors.
        // TypeChecker still verifies the exact flatten receiver/result type.
        if (member.member().equals("flatten")
                && member.receiver() instanceof Ast.CallExpr) {
            return null;
        }
        // New nested-only names must not cause a non-Option member receiver
        // to be ownership-checked twice on the ordinary method-call path.
        if (member.member().equals("flatten") || member.member().equals("unwrap_all")
                || member.member().equals("transpose")) {
            Ast.TypeRef hint = receiverType(member.receiver(), scope);
            if (hint != null
                    && !(hint.name().equals("Option") && hint.arguments().size() == 1)
                    && !(member.member().equals("flatten")
                            && hint.name().equals("Future")
                            && hint.arguments().size() == 1)
                    && !(hint.name().equals("Result")
                            && hint.arguments().size() == 2
                            && !member.member().equals("unwrap_all"))) {
                return null;
            }
        }

        ValueInfo receiver = checkExpr(member.receiver(), scope, false);
        Ast.TypeRef receiverType = receiver.type;
        // Dereferencing an Option/Result borrow must never transfer its affine
        // payload. The type checker resolves member return types after deref,
        // so the ownership checker must enforce this independently; otherwise
        // (&Option<Box>).unwrap() could duplicate the borrowed Box owner.
        // Read-only queries and extraction from a wholly copyable sum remain
        // valid, since neither transfers any owned state.
        if (receiverType != null && receiverType.isBorrow()) {
            Ast.TypeRef target = receiverType.borrowedTarget();
            if (member.member().equals("flatten")
                    && target.name().equals("Future")
                    && target.arguments().size() == 1) {
                throw error(E_BORROW, "Future.flatten cannot consume a borrowed Future");
            }
            // Imported or implicitly visible core ADT names are the SAME
            // compiler-owned owner/loan identity; never bypass this gate.
            boolean borrowedSum = CoreTypeRegistry.coreSumCarrier(
                    target.name(), target.arguments().size());
            if (borrowedSum && (extracting || handing) && !isCopyType(target)) {
                throw error(E_BORROW, member.member()
                        + " cannot consume an affine Option/Result through a borrow");
            }
            return null;
        }
        // Analyze each receiver exactly once. Previously a Future returned
        // from a call was checked here and again on the ordinary call path,
        // potentially consuming affine captures twice during compilation.
        if (member.member().equals("flatten") && receiverType != null) {
            Ast.TypeRef concrete = receiverType.isBorrow()
                    ? receiverType.borrowedTarget() : receiverType;
            if (concrete.name().equals("Future") && concrete.arguments().size() == 1) {
                if (receiverType.isBorrow()) {
                    throw error(E_BORROW, "Future.flatten cannot consume a borrowed Future");
                }
                Ast.TypeRef inner = concrete.arguments().getFirst();
                if (!inner.name().equals("Future") || inner.arguments().size() != 1) {
                    throw error(E_TYPE, "Future.flatten requires Future<Future<T>>");
                }
                if (!arguments.isEmpty()) {
                    throw error(E_ARITY, "Future.flatten expects no arguments");
                }
                if (member.receiver() instanceof Ast.NameExpr name) {
                    VarState owner = scope.lookup(name.name());
                    if (owner != null && owner.kind == ValueKind.MOVE_ONLY) {
                        move(owner, name.name());
                    }
                } else if (receiver.kind == ValueKind.MOVE_ONLY
                        && (member.receiver() instanceof Ast.MemberExpr
                            || member.receiver() instanceof Ast.IndexExpr)) {
                    throw error(E_UNSUPPORTED, "Future.flatten cannot consume an owned Future projection; "
                            + "move the Future into a named local first");
                }
                return new ValueInfo(inner, kindOfType(inner), null);
            }
        }
        if (receiverType == null || receiverType.isBorrow()) return null;
        boolean option = receiverType.name().equals("Option") && receiverType.arguments().size() == 1;
        boolean result = receiverType.name().equals("Result") && receiverType.arguments().size() == 2;
        if (!option && !result) return null;

        if (query) {
            for (Ast.Expr argument : arguments) checkExpr(argument, scope, true);
            return new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null);
        }

        // An affine sum payload cannot be taken from a projected field/index
        // until projection-level move tracking is available. A read-only check
        // of holder.option would otherwise allow repeated extraction.
        // Copyable Option/Result projections remain safe to observe/extract.
        if (receiver.kind == ValueKind.MOVE_ONLY
                && (member.receiver() instanceof Ast.MemberExpr
                    || member.receiver() instanceof Ast.IndexExpr)) {
            throw error(E_UNSUPPORTED, member.member()
                    + " cannot consume an affine Option/Result projection; "
                    + "move the owned value into a named local first");
        }

        if (member.receiver() instanceof Ast.NameExpr receiverName) {
            VarState state = scope.lookup(receiverName.name());
            if (state != null && state.kind == ValueKind.MOVE_ONLY) move(state, receiverName.name());
        }

        if (handing) {
            for (Ast.Expr argument : arguments) checkExpr(argument, scope, true);
            Ast.TypeRef produced = member.member().equals("filter") ? receiverType : Ast.TypeRef.inferred();
            return new ValueInfo(produced, ValueKind.MOVE_ONLY, null);
        }

        Ast.TypeRef okType = option ? receiverType.arguments().getFirst() : receiverType.arguments().get(0);
        // The first ergonomic API slice deliberately admits only Copy values.
        // Affine payloads and error values require branch-sensitive closure
        // ownership/drop proofs before lazy callbacks may carry them.
        // Result.or_else predates Option.or_else and is an affine-consuming
        // Result combinator, not a Copy-only Option fallback. In particular
        // Result<Box,E>.or_else must not be silently rejected or checked twice.
        boolean newCopyOnlyFallback = member.member().equals("unwrap_or_else")
                || member.member().equals("ok_or")
                || (option && member.member().equals("or_else"));
        if (newCopyOnlyFallback && (!isCopyType(okType)
                || (result && !isCopyType(receiverType.arguments().get(1))))) {
            throw error(E_UNSUPPORTED, member.member()
                    + " requires Copy Option/Result payloads until affine fallback ownership is proven");
        }
        if (okType.isBorrow()) {
            throw error(E_LIFETIME, member.member()
                    + " cannot extract a borrow from an owned Option/Result until explicit lifetime parameters are supported");
        }

        if (member.member().equals("unwrap_all")) {
            // Every nested Option is consumed by extraction; do not return an
            // intermediate wrapper or permit a borrowed leaf to escape.
            while (okType.name().equals("Option") && okType.arguments().size() == 1) {
                okType = okType.arguments().getFirst();
            }
            if (okType.isBorrow()) {
                throw error(E_LIFETIME, "unwrap_all cannot extract a borrow from an owned nested Option");
            }
        }

        if (member.member().equals("flatten")) {
            if (option && (!okType.name().equals("Option") || okType.arguments().size() != 1)) {
                throw error(E_TYPE, "Option.flatten requires Option<Option<T>>");
            }
            if (result && (!okType.name().equals("Result")
                    || okType.arguments().size() != 2
                    || !okType.arguments().get(1).equals(receiverType.arguments().get(1)))) {
                throw error(E_TYPE, "Result.flatten requires Result<Result<T,E>,E> with identical E");
            }
        }
        if (member.member().equals("transpose")) {
            if (option) {
                if (!okType.name().equals("Result") || okType.arguments().size() != 2) {
                    throw error(E_TYPE, "Option.transpose requires Option<Result<T,E>>");
                }
                Ast.TypeRef output = new Ast.TypeRef("Result",
                        List.of(new Ast.TypeRef("Option",
                                List.of(okType.arguments().getFirst()), false),
                                okType.arguments().get(1)), false);
                return new ValueInfo(output, kindOfType(output), null);
            }
            if (!okType.name().equals("Option") || okType.arguments().size() != 1) {
                throw error(E_TYPE, "Result.transpose requires Result<Option<T>,E>");
            }
            Ast.TypeRef inner = new Ast.TypeRef("Result",
                    List.of(okType.arguments().getFirst(), receiverType.arguments().get(1)), false);
            Ast.TypeRef output = new Ast.TypeRef("Option", List.of(inner), false);
            return new ValueInfo(output, kindOfType(output), null);
        }

        if (member.member().equals("unwrap_or") && containsMutexGuardType(okType)) {
            throw error(E_GUARD, "unwrap_or cannot eagerly discard a MutexGuard fallback; use explicit branching so every guard is released");
        }
        Ast.TypeRef okOrErrorType = null;
        for (Ast.Expr argument : arguments) {
            ValueInfo arg = checkExpr(argument, scope, true);
            if (containsMutexGuardType(arg.type) && !member.member().equals("unwrap_or")) {
                throw error(E_GUARD, member.member() + " argument cannot contain MutexGuard");
            }
            if (member.member().equals("ok_or")) {
                if (arg.type == null || arg.type.isBorrow() || !isCopyType(arg.type)) {
                    throw error(E_UNSUPPORTED, "Option.ok_or eager error must be a concrete owned Copy value");
                }
                okOrErrorType = arg.type;
            }
        }
        if (member.member().equals("ok_or")) {
            if (!option || okOrErrorType == null) {
                throw error(E_ARITY, "Option.ok_or requires one eager error value");
            }
            Ast.TypeRef resultType = new Ast.TypeRef(
                    "Result", List.of(okType, okOrErrorType), false);
            return new ValueInfo(resultType, kindOfType(resultType), null);
        }
        if (member.member().equals("or_else")) {
            // Both Option.or_else and Result.or_else keep the sum carrier.
            // Never return null after checking/consuming the receiver: the
            // ordinary member-call path would evaluate and consume it again.
            return new ValueInfo(receiverType, kindOfType(receiverType), null);
        }

        if (member.member().equals("unwrap_safe")) {
            if (option) {
                Ast.TypeRef safe = new Ast.TypeRef(
                        "Result",
                        List.of(okType, Ast.TypeRef.simple("OptionUnwrapError")),
                        false);
                return new ValueInfo(safe, kindOfType(safe), null);
            }
            return new ValueInfo(receiverType, kindOfType(receiverType), null);
        }
        return new ValueInfo(okType, kindOfType(okType), null);
    }

    /** Roots whose mutable method receiver is reserved until argument evaluation ends. */

    // A borrow argument becomes live as soon as its expression is evaluated
    // and remains live until the complete invocation has been validated.
    // Argument-root comparison alone does not protect f(&mut q, q.method()).
    private record CallArgumentLoan(VarState root, boolean mutable, boolean crossesWait) { }

    /**
     * Destructure one fixed product as the entire argument list of an
     * ordinary synchronous call. Disjoint slots are checked as independent
     * places. The caller relinquishes the whole record before invocation,
     * even on a throwing edge. No partially initialized value can survive.
     */
    private boolean checkProductArguments(Ast.CallExpr call, Ast.FunctionDecl fn,
                                           CallSignature signature, Scope scope) {
        List<Ast.Expr> args = call.arguments();
        List<Ast.Param> params = signature.parameters();
        if (call.origin() != Ast.CallOrigin.DIRECT || args.size() < 2 || args.size() != params.size()
                || fn.async() || fn.suspends() || fn.generator() || fn.actorKind() != Ast.ActorKind.NONE
                || !fn.genericParameters().isEmpty() || fn.namedLifetimes() != null
                || containsBorrowType(signature.result()) || containsMutexGuardType(signature.result())) return false;
        String ownerName = null;
        boolean moves = false;
        var slots = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.size(); i++) {
            Ast.Expr operand = args.get(i);
            String operation = "borrow";
            if (operand instanceof Ast.RuntimeCallExpr op && op.arguments().size() == 1) {
                operation = op.operation();
                operand = op.arguments().getFirst();
            }
            if (!(operand instanceof Ast.MemberExpr field)
                    || !(field.receiver() instanceof Ast.NameExpr root)
                    || ownerName != null && !ownerName.equals(root.name())
                    || slots.putIfAbsent(field.member(), operation) != null) return false;
            ownerName = root.name();
            var param = effectiveParam(params.get(i));
            if (param.structural()) return false;
            // A call may give a `rebind` parameter its argument, also when the body only reads it.
            if (operation.equals("take") && (param.receives() != null
                    || param.consuming() && !param.type().isBorrow())) moves = true;
            else if (!operation.equals("borrow") || !param.type().isBorrow()
                    || param.type().mutableBorrow()) return false;
        }
        if (!moves) return false;
        VarState owner = requireState(scope, ownerName);
        if (owner.origin != Origin.LOCAL && owner.origin != Origin.PARAM
                // A `rebind` parameter may be assigned again after this call moves it.
                || owner.rebindable && owner.origin != Origin.PARAM
                || owner.kind != ValueKind.MOVE_ONLY || owner.type.isBorrow()
                || owner.borrowSource != null || owner.aliasSource != null || !owner.aggregateSources.isEmpty()
                || !owner.type.arguments().isEmpty() || hasLocalTypeAliasNamed(owner.type.name())) return false;
        Ast.ClassDecl layout = findClass(owner.type.name());
        if (layout == null || layout.actorKind() != Ast.ActorKind.NONE || layout.isAbstract()
                || layout.constructor() != null || !layout.methods().isEmpty() || !layout.parents().isEmpty()
                || !layout.interfaces().isEmpty() || !layout.genericParameters().isEmpty() || !layout.annotations().isEmpty()
                || !layout.sealedStateFields().isEmpty() || layout.fields().size() != slots.size()) return false;
        Scope invocation = new Scope(scope);
        try {
            for (var field : layout.fields()) {
                if (!slots.containsKey(field.name()) || field.bindingKind() != Ast.BindingKind.VAL
                        || !field.annotations().isEmpty() || field.initializer() != null
                        || !safeSealedOwner(field.type(), new HashSet<>())) return false;
                invocation.define("$owned_field$" + field.name(),
                        new VarState(field.type(), false, kindOfType(field.type()), Origin.LOCAL));
            }
            var actuals = new ArrayList<Ast.Expr>();
            slots.forEach((name, op) -> actuals.add(new Ast.RuntimeCallExpr(op,
                    List.of(new Ast.NameExpr("$owned_field$" + name)))));
            move(owner, ownerName);
            checkArguments(actuals, params, invocation, "function " + fn.name(), false);
            return true;
        } finally {
            invocation.close();
        }
    }

    private void checkArguments(List<Ast.Expr> arguments, List<Ast.Param> params, Scope scope, String callable, boolean suspends) {
        boolean awaited = awaitedArguments.contains(arguments);
        if (DirectNamedCallV1.hasNamed(arguments)) {
            // Values are moved and lent in the order they are written, each under its own parameter.
            params = DirectNamedCallV1.sourceParameters(params,
                    DirectNamedCallV1.accepted(DirectNamedCallV1.names(params), arguments));
            arguments = DirectNamedCallV1.sourceArguments(arguments);
        }
        int parameterIndex = 0;
        Map<VarState, Boolean> invocationLoans = new IdentityHashMap<>();
        List<CallArgumentLoan> activeLoans = new ArrayList<>();
        int temporaryReadLoans = 0;
        boolean onlyWaitingLoans = true;
        try {
            for (int written = 0; written < arguments.size(); written++) {
                Ast.Expr source = arguments.get(written);
                Ast.Expr argument = receiverPlace(source, scope);
                if (argument instanceof Ast.NewExpr) argument = source;
                // f(c.same()) lends c, which the ': this' call gives back.
                if (argument != source) checkExpr(source, scope, false);
                if (argument instanceof Ast.SpreadExpr spread) {
                    Ast.TypeRef spreadType = syntacticType(spread.expression(), scope);
                    if (spreadType.isBorrow()) spreadType = spreadType.borrowedTarget();
                    List<Ast.TypeRef> spreadSlots = staticSpreadSlots(spreadType);
                    if (spreadSlots == null) {
                        throw error(E_UNSUPPORTED, callable
                                + " spread requires a statically known tuple or fixed array; runtime-length collections "
                                + "need an explicitly variadic callable");
                    }

                    int width = spreadSlots.size();
                    if (parameterIndex + width > params.size()) return; // TypeChecker reports arity.
                    for (int i = 0; i < width; i++) {
                        Ast.Param target = params.get(parameterIndex + i);
                        if (target.structural() || target.type().isBorrow()) {
                            throw error(E_UNSUPPORTED, callable + " argument " + (parameterIndex + i + 1)
                                    + " cannot currently receive tuple spread into a structural/borrowed parameter; "
                                    + "pass that argument explicitly");
                        }
                    }

                    ValueInfo aggregate = checkExpr(spread.expression(), scope, true);
                    // Fixed-tuple spread expands by-value slots. A borrowed
                    // element cannot bypass ordinary argument ownership
                    // simply by arriving inside the implicit arguments tuple.
                    if (isBorrowValue(aggregate) || containsBorrowType(aggregate.type)) {
                        throw error(E_LIFETIME, callable + " spread cannot consume a borrowed tuple; "
                                + "forward borrowed parameters explicitly with a lifetime proof");
                    }
                    if (containsMutexGuardType(aggregate.type)) {
                        throw error(E_GUARD, callable + " spread cannot consume a guard-bearing tuple");
                    }
                    parameterIndex += width;
                    continue;
                }

                if (parameterIndex >= params.size()) return; // TypeChecker reports arity.
                Ast.Param param = effectiveParam(params.get(parameterIndex));
                if (suspends && !awaited && isImplicitBorrowParam(param)) {
                    // The call may run later, and keeps its arguments until then.
                    param = param.withType(param.type().borrowedTarget());
                }
                boolean structuralRead = param.structural() && !param.type().isBorrow();
                VarState loanOwner = structuralRead ? readonlyInvocationRoot(argument, scope)
                        : isImplicitProjectedLoan(argument, param, scope)
                                ? readonlyInvocationRoot(argument, scope)
                        : param.type().isBorrow() ? invocationLoanRoot(argument, scope) : null;
                boolean mutable = param.type().isBorrow() && param.type().mutableBorrow();
                if (loanOwner != null) {
                    Boolean previous = invocationLoans.get(loanOwner);
                    if (previous != null && (previous || mutable)) {
                        throw error(E_BORROW, callable + " has overlapping mutable borrow arguments at position "
                                + (parameterIndex + 1));
                    }
                }
                checkArgument(argument, param, scope, callable, parameterIndex + 1);
                if (mutable && !suspends && loanOwner != null
                        && firstField(borrowOperand(argument)) instanceof Ast.MemberExpr lentField
                        && usesOnlyOtherFields(arguments.subList(written + 1, arguments.size()), lentField, scope)) {
                    // f(borrow! a.d, a.n) lends a.d, and no later argument can reach that field.
                    loanOwner = null;
                }
                // Of a suspending callable, only the loans of lendsAcrossWaits are implicit.
                boolean crossesWait = suspends && !mutable && isImplicitBorrowParam(param);
                if (!crossesWait) onlyWaitingLoans &= !param.type().isBorrow() && !param.structural();
                if (!crossesWait && loanOwner == null && isFreshReadTemporary(argument, param)) {
                    // There is no lexical owner to reserve. The temporary
                    // still holds a read-only loan until invocation completes.
                    scope.temporaryReadLoans++;
                    temporaryReadLoans++;
                }
                if (loanOwner != null) {
                    // Borrowed arguments remain live until the call completes,
                    // including forwarded incoming &mut parameters. Their
                    // incoming lifetime is longer than this specific call and
                    // is not itself protection against nested argument reads.
                    // A local retained borrow already owns a lexical lease;
                    // unlike incoming parameters it must not be double-leased.
                    boolean explicit = argument instanceof Ast.UnaryExpr unary
                            && (unary.operator().equals("&") || unary.operator().equals("&mut"));
                    explicit |= argument instanceof Ast.RuntimeCallExpr runtime
                            && runtime.operation().equals("borrow")
                            && runtime.arguments().size() == 1;
                    boolean forwarded = argument instanceof Ast.NameExpr name
                            && isIncomingBorrow(scope.lookup(name.name()));
                    // A plain owner accepted at a borrowed formal must also
                    // reserve its call-scoped loan until later arguments have
                    // been evaluated. A retained lexical loan already owns
                    // that reservation, and must not be leased twice.
                    VarState named = argument instanceof Ast.NameExpr name
                            ? scope.lookup(name.name()) : null;
                    boolean implicitOwner = param.type().isBorrow() && named != null
                            && named.kind != ValueKind.IMM_BORROW
                            && named.kind != ValueKind.MUT_BORROW
                            && named.type != null && !named.type.isBorrow();
                    // A later argument may set a `<-` variable again, which ends its loan.
                    boolean arrow = param.type().isBorrow() && named != null && named.arrowOwnedType != null;
                    boolean projected = isImplicitProjectedLoan(argument, param, scope);
                    if (structuralRead || explicit || forwarded || implicitOwner || arrow || projected) {
                        beginPersistentBorrow(loanOwner, mutable);
                        if (crossesWait) ownershipRoot(loanOwner).waitingBorrows++;
                        activeLoans.add(new CallArgumentLoan(ownershipRoot(loanOwner), mutable, crossesWait));
                    }
                    invocationLoans.put(loanOwner, mutable);
                }
                parameterIndex++;
            }
            // The earlier suspension check precedes argument evaluation.
            // Explicit argument loans must not survive entry into a suspending
            // callable, including local retained and forwarded loans. Leave
            // the separate implicit receiver/actor continuation policy intact.
            if (suspends && !onlyWaitingLoans) {
                throw error(E_LOAN_SUSPEND, callable
                        + " cannot suspend while an invocation argument borrow is live");
            }
        } finally {
            scope.temporaryReadLoans -= temporaryReadLoans;
            // Restore the parent scope on every path: successful call,
            // failed argument and nested validation exception alike.
            for (int i = activeLoans.size() - 1; i >= 0; i--) {
                CallArgumentLoan loan = activeLoans.get(i);
                if (loan.mutable()) {
                    if (!loan.root().mutableBorrowed)
                        throw new IllegalStateException("missing exclusive call argument loan");
                    loan.root().mutableBorrowed = false;
                } else {
                    if (loan.root().immutableBorrows <= 0)
                        throw new IllegalStateException("missing shared call argument loan");
                    loan.root().immutableBorrows--;
                    if (loan.crossesWait()) loan.root().waitingBorrows--;
                }
            }
        }
    }

    /**
     * A path of fields and elements, such as {@code a.b} or {@code rows[i]}, passed
     * to a shared implicitly borrowed formal lends that place, as {@code borrow!}
     * does (implicit-argument-borrow-v1). The loan is held on the path's named
     * root for the whole call. Exclusive formals and mutex-protected roots keep
     * the by-value rules.
     */
    private boolean isImplicitProjectedLoan(Ast.Expr argument, Ast.Param param, Scope scope) {
        if (argument instanceof Ast.IndexExpr && isEnum(param.type()) && isImplicitBorrowParam(param)
                && readonlyInvocationRoot(argument, scope) != null) return true;
        if (!(argument instanceof Ast.MemberExpr || argument instanceof Ast.IndexExpr) || !param.type().isBorrow()
                || param.type().mutableBorrow() || !isImplicitBorrowParam(param)
                || implicitBorrowOwnedByOverride.contains(param)) return false;
        for (Ast.Expr at = argument; !(at instanceof Ast.NameExpr name && !name.name().equals("arguments")); ) {
            if (at instanceof Ast.MemberExpr field) at = field.receiver();
            else if (at instanceof Ast.IndexExpr element) at = element.receiver();
            else return false;
        }
        VarState root = readonlyInvocationRoot(argument, scope);
        return root != null && !isScopedMutexReceiver(root);
    }

    /**
     * The owner whose array field is lent to constructor argument {@code index},
     * or null when that argument keeps the by-value rules. A field path is lent
     * only when the constructor does nothing but read the Copy elements, so the
     * new object cannot retain the caller's array. Named arrays still move.
     */
    /**
     * A borrowed class value may be passed by name to a plain constructor formal
     * when the constructor only reads Copy fields of it: then the new object
     * cannot keep the loan, which ends with the construction.
     */
    private boolean constructorOnlyReads(Ast.NewExpr created, int index) {
        Ast.ClassDecl klass = findClass(created.type().name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE || klass.constructor() == null) return false;
        List<Ast.Param> formals = klass.constructor().parameters();
        if (formals.size() != created.arguments().size()
                || created.arguments().stream().anyMatch(Ast.SpreadExpr.class::isInstance)) return false;
        Ast.Param formal = formals.get(index);
        if (formal.consuming() || formal.mutable() || formal.structural() || formal.type() == null
                || formal.type().isBorrow() || !formal.type().arguments().isEmpty()) return false;
        Ast.ClassDecl viewed = findClass(formal.type().name());
        Set<Ast.Param> forwards = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        return viewed != null && viewed.actorKind() == Ast.ActorKind.NONE
                && onlyReads(klass.constructor().body(), formal.name(),
                        (member, called) -> !called && isCopyField(viewed, member), false, forwards)
                && forwards.isEmpty();
    }

    private VarState constructorFieldLender(Ast.NewExpr created, Ast.Expr argument, int index, Scope scope) {
        if (!(argument instanceof Ast.MemberExpr path)) return null;
        Ast.ClassDecl klass = findClass(created.type().name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE || klass.constructor() == null) return null;
        List<Ast.Param> formals = klass.constructor().parameters();
        if (formals.size() != created.arguments().size()
                || created.arguments().stream().anyMatch(Ast.SpreadExpr.class::isInstance)) return null;
        Ast.Param formal = formals.get(index);
        if (formal.consuming() || formal.mutable() || formal.structural() || formal.type() == null
                || !isReadOnlyArrayFormal(formal, klass.constructor().body())) return null;
        // Constructors are not in the fixed point, so check what they forward to here.
        if (implicitBorrowParams == null) computeImplicitBorrowParams();
        if (!implicitBorrowParams.keySet().containsAll(
                readForwards.getOrDefault(formal, Set.of()))) return null;
        for (Ast.Expr at = path; !(at instanceof Ast.NameExpr); at = ((Ast.MemberExpr) at).receiver()) {
            if (!(at instanceof Ast.MemberExpr)) return null;
        }
        VarState root = readonlyInvocationRoot(path, scope);
        return root == null || isScopedMutexReceiver(root) || isActorConfinedBorrow(root) ? null : root;
    }

    /** The `rebind` parameter that receives constructor argument {@code index}, or null. */
    private Ast.Param markedConstructorFormal(Ast.NewExpr created, int index) {
        Ast.ClassDecl klass = findClass(created.type().name());
        if (klass == null || klass.constructor() == null
                || klass.constructor().parameters().size() != created.arguments().size()) return null;
        Ast.Param formal = klass.constructor().parameters().get(index);
        return formal.receives() == null || formal.type().isBorrow() || kindOfType(formal.type()) == ValueKind.COPY
                ? null : effectiveParam(formal);
    }

    /** Whether an argument names a value that stays with the caller. */
    private static boolean lendsPlace(Ast.Expr arg) {
        return arg instanceof Ast.NameExpr || arg instanceof Ast.MemberExpr || arg instanceof Ast.IndexExpr
                || arg instanceof Ast.UnaryExpr unary && unary.operator().startsWith("&");
    }

    // A structural/first-class read view freezes the named root for the
    // entire invocation, not merely for evaluating one argument expression.
    private VarState readonlyInvocationRoot(Ast.Expr expression, Scope scope) {
        if (expression instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("borrow") && runtime.arguments().size() == 1) {
            expression = runtime.arguments().getFirst();
        } else if (expression instanceof Ast.UnaryExpr unary
                && unary.operator().equals("&")) {
            expression = unary.operand();
        } else if (expression instanceof Ast.CaptureExpr capture) {
            expression = new Ast.NameExpr(capture.name());
        }
        Ast.Expr base = projectionBase(expression);
        if (base instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state == null ? null : ownershipRoot(state);
        }
        return null;
    }

    private void rejectReadonlyInvocationTransfer(Ast.Expr expression, String label) {
        if (expression instanceof Ast.RuntimeCallExpr runtime
                && (runtime.operation().equals("take") || runtime.operation().equals("move"))
                || expression instanceof Ast.UnaryExpr unary && unary.operator().equals("&mut")) {
            throw error(E_BORROW, label + " cannot take ownership or mutably borrow a read-only structural view");
        }
    }

    private VarState invocationLoanRoot(Ast.Expr expression, Scope scope) {
        if (expression instanceof Ast.CaptureExpr capture) {
            checkExpr(capture, scope, false);
            return invocationLoanRoot(new Ast.NameExpr(capture.name()), scope);
        }
        Ast.Expr place = null;
        if (expression instanceof Ast.UnaryExpr unary
                && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
            place = unary.operand();
        } else if (expression instanceof Ast.RuntimeCallExpr runtime
                && runtime.operation().equals("borrow") && runtime.arguments().size() == 1) {
            place = runtime.arguments().getFirst();
        } else if (expression instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state == null ? null : ownershipRoot(state);
        }

        // Resolve a simple syntactic owner without reading it first. A loan
        // from an earlier argument may already prohibit such a read; the
        // invocation alias map must issue the stable duplicate-loan error
        // before ordinary usability checks. checkArgument validates this
        // operand after the overlap test, including its visibility/mutability.
        if (place instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state == null ? null : ownershipRoot(state);
        }
        return place == null ? null : ownershipRoot(borrowPlace(place, scope).owner());
    }

    private static boolean isFreshReadTemporary(Ast.Expr argument, Ast.Param parameter) {
        return parameter.type().isBorrow() && !parameter.type().mutableBorrow()
                && (argument instanceof Ast.CallExpr || argument instanceof Ast.NewExpr);
    }

    /** The function type inside `Sendable<fnc(...) -> R>`, or null. */
    private static Ast.TypeRef sendableShape(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && type.name().equals("Sendable") && type.arguments().size() == 1
                ? type.arguments().getFirst() : null;
    }

    /** The function type inside `Sendable<fnc(...) -> R>` or `susp fnc(...) -> R`, or null. */
    private static Ast.TypeRef waitingShape(Ast.TypeRef type) {
        Ast.TypeRef sendable = sendableShape(type);
        return sendable != null || type == null ? sendable : type.suspendingShape();
    }

    /**
     * Several tasks may call this lambda at once, so it may only hold copies of
     * task-safe values, and it may not write to what it captured (owner decision
     * 2026-12-31: no class objects, even read-only).
     */
    private void requireSendableLambdas(
            Ast.Expr arg, Ast.TypeRef type, Scope scope, String callable, int position) {
        if (arg instanceof Ast.ListExpr steps && Set.of("Array", "List").contains(type.name())
                && type.arguments().size() == 1) {
            for (Ast.Expr step : steps.elements()) {
                requireSendableLambdas(step, type.arguments().getFirst(), scope, callable, position);
            }
            return;
        }
        if (sendableShape(type) == null || !(arg instanceof Ast.LambdaExpr lambda)) return;
        for (Capture capture : collectCaptures(lambda, scope, null).values.values()) {
            String where = callable + " argument " + position + " is shared between tasks, so it cannot ";
            if (capture.write) {
                throw error(E_TASK_CAPTURE, where + "write to '" + capture.name + "'");
            }
            if (capture.source.kind != ValueKind.COPY || !isCopyType(capture.source.type)
                    || forbiddenTaskCapability(capture.source.type, new TaskCaptureProofBudget())) {
                throw error(E_TASK_CAPTURE, where + "capture '" + capture.name
                        + "'; only copyable values such as numbers and strings may be captured. "
                        + "Create it inside the function, or pass a declared function");
            }
        }
    }

    private void checkArgument(
            Ast.Expr arg,
            Ast.Param param,
            Scope scope,
            String callable,
            int position) {
        requireSendableLambdas(arg, param.type(), scope, callable, position);
        // Its body runs in place and keeps what it captured; it is not a task of its own.
        Ast.TypeRef lentOrGiven = param.type().isBorrow() ? param.type().borrowedTarget() : param.type();
        if (lentOrGiven.suspendingShape() != null && arg instanceof Ast.LambdaExpr lambda) {
            arg = lambda.suspendingAsWritten();
        }
        if (!param.type().isBorrow() && param.type().name().equals("Map")
                && param.type().arguments().size() == 2
                && arg instanceof Ast.NameExpr) {
            throw error(E_MOVE_UNPROVEN, callable + " argument " + position
                    + " must explicitly rt take an affine Map<K,V> owner");
        }
        if (param.type().isBorrow() && arg instanceof Ast.LambdaExpr && isImplicitBorrowParam(param)
                && isFunctionValueType(param.type().borrowedTarget())) {
            lentLambda = (Ast.LambdaExpr) arg;
        }
        if (param.type().isBorrow() && arg instanceof Ast.CaptureExpr capture) {
            checkExpr(capture, scope, false);
            arg = new Ast.NameExpr(capture.name());
        }
        if (arg instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("borrow")
                && runtime.arguments().size() == 1) {
            // Reuse the exclusive place and alias checks, including incoming
            // loan provenance. The loan is held until the invocation returns.
            boolean writable = param.type().isBorrow() && param.type().mutableBorrow();
            Ast.Expr lent = runtime.arguments().getFirst();
            arg = new Ast.UnaryExpr(writable ? "&mut" : "&", lent);
            // Lending a copyable value to a plain parameter reads it.
            if (param.receives() == null && !param.consuming() && !param.structural() && isCopyType(param.type())) {
                validateBorrow(borrowPlace(lent, scope).owner(), false);
                arg = lent;
            }
        }
        if (param.structural() && !param.type().isBorrow()) {
            rejectReadonlyInvocationTransfer(arg, callable);
            ValueInfo argument = checkExpr(arg, scope, false);
            if (argument.kind == ValueKind.MUT_BORROW || isBorrowValue(argument) && argument.borrowSource == null) {
                throw error(E_BORROW, callable + " requires a read-only structural view with known provenance");
            }
            if (containsMutexGuardType(argument.type)
                    || (mutexCriticalSectionDepth > 0 && argument.type.isBorrow())) {
                throw error(E_UNSUPPORTED, callable + " argument " + position
                        + " cannot consume protected mutex state through a structural by-value parameter");
            }
            return;
        }
        if (param.type().isBorrow()) {
            boolean mutable = param.type().mutableBorrow();
            if (arg instanceof Ast.UnaryExpr unary && (unary.operator().equals("&") || unary.operator().equals("&mut"))) {
                if (mutable && !unary.operator().equals("&mut")) {
                    throw error(E_BORROW, callable + " argument " + position + " requires rt mut borrow");
                }
                BorrowPlace place = mutable
                        ? mutableBorrowPlace(unary.operand(), scope) : borrowPlace(unary.operand(), scope);
                validateBorrow(place.owner(), mutable);
                if (isActorConfinedBorrow(place.owner())) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "actor self borrow cannot cross an ordinary callable boundary");
                }
                return;
            }
            // The name of a declared function has no owner to lend.
            boolean declared = arg instanceof Ast.NameExpr fn && scope.lookup(fn.name()) == null
                    && isImplicitBorrowParam(param) && isFunctionValueType(param.type().borrowedTarget());
            if (!declared && arg instanceof Ast.NameExpr name) {
                VarState state = requireState(scope, name.name());
                requireUsable(state, name.name(), false);
                if (isActorConfinedBorrow(state)) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "actor self borrow cannot cross an ordinary callable boundary");
                }
                if (state.kind != ValueKind.IMM_BORROW && state.kind != ValueKind.MUT_BORROW
                        && !(state.type != null && state.type.isBorrow())) {
                    // A plain owned argument to a borrowed parameter is an
                    // implicit borrow! (implicit-argument-borrow-v1) with the
                    // same loan proof as the explicit spelling; it is not a move.
                    validateBorrow(state, mutable);
                    // A writable owner alone is not an explicit exclusive-loan
                    // request. Existing loan forwarding is checked below.
                    if (mutable) {
                        throw error(E_BORROW_MUT_REQUIRED, callable + " argument " + position
                                + " requires an explicit mutable borrow (borrow! " + name.name() + ")");
                    }
                    return;
                }
                if (mutable) requireNotLent(ownershipRoot(state), "", "change");
                if (mutable && state.kind != ValueKind.MUT_BORROW) {
                    throw error(E_BORROW, callable + " argument " + position + " requires a mutable borrowed value");
                }
                // The formal is written plain, so nothing at either end says that
                // the call lends for writing.
                if (mutable && isImplicitBorrowParam(param)) {
                    throw error(E_BORROW_MUT_REQUIRED, callable + " argument " + position
                            + " requires an explicit mutable borrow (borrow! " + name.name() + ")");
                }
                if (!mutable && state.kind != ValueKind.IMM_BORROW && state.kind != ValueKind.MUT_BORROW) {
                    throw error(E_BORROW, callable + " argument " + position + " requires borrowed value; pass rt borrow " + name.name());
                }
                return;
            }
            if (isImplicitProjectedLoan(arg, param, scope)) {
                BorrowPlace place = borrowPlace(arg, scope);
                validateBorrow(place.owner(), false);
                if (isActorConfinedBorrow(place.owner())) {
                    throw error(E_ACTOR_LOAN_ESCAPE, "actor self borrow cannot cross an ordinary callable boundary");
                }
                return;
            }
            // An owned fresh call/construction result has no external owner
            // and can be read-borrowed for this invocation, also when the
            // formal's read-only borrow is written explicitly. The common
            // owned-result check below rejects borrowed/guard-bearing returns.
            if (param.receives() == null && !isImplicitBorrowParam(param) && !isFreshReadTemporary(arg, param)
                    && freeVariant(arg, scope) == null) {
                throw error(E_BORROW, callable + " argument " + position + " must be an explicit borrow");
            }
            // An Array loan is inferred from the callee's body, not declared, so a
            // caller may still give the array away: it is dropped after the call. The same
            // holds for a `mut` or `rebind` parameter.
            if (arg instanceof Ast.RuntimeCallExpr action && action.operation().equals("take")
                    && param.receives() == null
                    && !(isImplicitBorrowParam(param) && param.type().borrowedTarget().name().equals("Array"))) {
                throw error(E_BORROW, callable + " argument " + position
                        + " cannot transfer an owner to a read parameter");
            }
            if (arg instanceof Ast.MemberExpr || arg instanceof Ast.IndexExpr) {
                Ast.Expr base = projectionBase(arg);
                if (base instanceof Ast.CallExpr || base instanceof Ast.NewExpr) {
                    throw error(E_BORROW_AMBIGUOUS, callable + " argument " + position
                            + " needs a stable owner for the projected temporary");
                }
            }
        }
        // The name of a declared function is not an owner that the call could give up.
        if (param.receives() != null && !param.type().isBorrow() && kindOfType(param.type()) != ValueKind.COPY
                && lendsPlace(arg) && selectedFunction(arg, scope, true) == null && freeVariant(arg, scope) == null
                && !(arg instanceof Ast.NameExpr none && none.name().equals("None") && scope.lookup("None") == null)) {
            checkExpr(arg, scope, false);
            throw error(E_OWNERSHIP, callable + " argument " + position
                    + " is kept by the callable, so the call must give it up with take!");
        }
        ValueInfo argument = checkExpr(arg, scope, true);
        if (containsMutexGuardType(argument.type)) {
            throw error(E_GUARD, callable + " argument " + position + " cannot consume a guard-bearing value");
        }
        if ((isBorrowValue(argument) && !isImplicitClassReceiver(arg, scope))
                || containsBorrowType(argument.type)) {
            throw error(E_BORROW, callable + " argument " + position
                    + " cannot consume a borrowed value as an owned parameter");
        }
    }

    /**
     * Main's class-method contract: passing the implicit (non-borrow-typed)
     * class receiver explicitly, e.g. self.foo(self, 5) into 'self other', is
     * an ordinary argument (InlineSelfReceiverArityTest). Explicit borrowed
     * receivers and actor self stay rejected.
     */
    private boolean isImplicitClassReceiver(Ast.Expr arg, Scope scope) {
        if (!(arg instanceof Ast.NameExpr name) || !name.name().equals("self")) return false;
        VarState state = scope.lookup("self");
        return state != null
                && state.type != null
                && !state.type.isBorrow()
                && state.kind == ValueKind.IMM_BORROW
                && !isActorConfinedBorrow(state);
    }

    private void checkAssignmentTarget(Ast.Expr target, Scope scope) {
        requirePlaceNotLent(target, scope, "set");
        if (target instanceof Ast.NameExpr name) {
            VarState state = requireState(scope, name.name());
            if (!state.rebindable) throw error(E_MUTABILITY, "cannot reassign fixed binding '" + name.name() + "'; use let or let mut");
            VarState root = ownershipRoot(state);
            if (root.moved) {
                // A moved let/owned-mut binding is temporarily uninitialized;
                // assigning a new owned value is legal, but reading its old
                // value in the RHS is still rejected. Never resurrect a
                // projected/pattern alias or a borrowed capability.
                if (root != state || state.borrowSource != null
                        || state.kind != ValueKind.MOVE_ONLY && state.kind != ValueKind.COPY
                        || state.origin == Origin.CAPTURE) {
                    throw error(E_MOVED, "cannot reinitialize moved alias/borrow '" + name.name() + "'");
                }
            } else {
                requireUsable(state, name.name(), true);
            }
            if (root.immutableBorrows > 0 || root.mutableBorrowed) {
                throw error(E_BORROW, "cannot assign '" + name.name() + "' while it is borrowed");
            }
            return;
        }
        if (target instanceof Ast.MemberExpr member) {
            Ast.ClassDecl klass = classOfReceiver(member.receiver(), scope);
            if (klass != null) {
                Ast.FieldDecl field = findField(klass, member.member(), new LinkedHashSet<>());
                if (field == null) throw error(E_UNKNOWN, "unknown field '" + member.member() + "' on " + klass.name());
                if (field.bindingKind() != Ast.BindingKind.LET) {
                    String sourceField = dev.oreslang.ast.SealedActorState.sourceName(field.name());
                    boolean initializingFixedSlot =
                            field.initializer() == null
                            && klass == initializingClass
                            && (klass.actorKind() == Ast.ActorKind.NONE
                                    || dev.oreslang.ast.SealedActorState.isHidden(field.name()))
                            && member.receiver() instanceof Ast.NameExpr name
                            && name.name().equals("self");
                    if (!initializingFixedSlot) {
                        throw error(E_MUTABILITY, "field '" + klass.name() + "." + sourceField
                                + "' is immutable; declare the field with let to permit mutation");
                    }
                    // The syntactic ledger cannot establish single execution at a backedge.
                    if (loopDepth > 0 || repeatedConstructorExpressionDepth > 0) {
                        throw error(E_MUTABILITY, "field '" + klass.name() + "." + sourceField
                                + "' is immutable; constructor initialization in a loop body requires a single-execution proof");
                    }
                    if (constructorFixedFieldWrites == null
                            || !constructorFixedFieldWrites.add(member.member())) {
                        throw error(E_MUTABILITY, "field '" + klass.name() + "." + sourceField
                                + "' is immutable; constructor must initialize it at most once");
                    }
                }
            }
            ensureMutablePart(member, scope, "field '" + member.member() + "'", true);
            return;
        }
        if (target instanceof Ast.IndexExpr indexed) {
            Ast.TypeRef receiver = receiverType(indexed.receiver(), scope);
            if (receiver != null && receiver.name().equals("Map")
                    && receiver.arguments().size() == 2
                    && findClass("Map") == null) {
                ensureMapMutationReceiver(indexed.receiver(), scope);
            } else {
                ensureMutableReceiver(indexed.receiver(), scope, "indexed value");
            }
            checkExpr(indexed.index(), scope, false);
            return;
        }
        throw error(E_UNSUPPORTED, "unsupported assignment target");
    }

    /** Actor-owned Map fields are mutable within their own mailbox turn,
     * but never become actor-sendable or freely mutable projected aliases.
     * Local owners and scoped exclusive loans use ordinary borrow admission. */
    private void ensureMapMutationReceiver(Ast.Expr receiver, Scope scope) {
        if (receiver instanceof Ast.MemberExpr field
                && field.receiver() instanceof Ast.NameExpr owner
                && owner.name().equals("self")) {
            Ast.ClassDecl klass = classOfReceiver(field.receiver(), scope);
            if (klass != null && klass.actorKind() != Ast.ActorKind.NONE) {
                Ast.FieldDecl target = findField(
                        klass, field.member(), new LinkedHashSet<>());
                if (target == null || target.bindingKind() != Ast.BindingKind.LET) {
                    throw error(E_MUTABILITY, "actor Map field mutation needs an owned writable let field");
                }
                checkExpr(field.receiver(), scope, false);
                return;
            }
        }
        requireChangeableReceiver(receiver, scope, "Map indexed/put mutation");
    }

    /** Socket reads and writes, and file changes, need a {@code mut} parameter (atto-spec chapter 26). */
    private void requireWritableStream(Ast.MemberExpr member, Ast.TypeRef receiverType, Scope scope) {
        if (receiverType == null || !(member.receiver() instanceof Ast.NameExpr name)) return;
        Ast.TypeRef target = receiverType.isBorrow() ? receiverType.borrowedTarget() : receiverType;
        boolean socket = SOCKETS.contains(target.name())
                && (member.member().startsWith("read_") || member.member().startsWith("write_"));
        boolean file = target.name().equals("BinaryFile") && FILE_WRITES.contains(member.member());
        if (!socket && !file || findClass(target.name()) != null) return;
        VarState state = scope.lookup(name.name());
        if (state == null) return;
        if (state.readOnlyParameter || state.kind == ValueKind.IMM_BORROW) {
            throw error(E_MUTABILITY, (socket ? "reading from or writing to the socket '" : "appending to or truncating the file '")
                    + name.name() + "' changes it; declare the parameter `mut`");
        }
    }

    /** The receiver of a call that may change all of it, so no match may be reading its fields. */
    private void requireChangeableReceiver(Ast.Expr receiver, Scope scope, String what) {
        ensureMutableReceiver(receiver, scope, what);
        if (!lentPlaces.isEmpty()) requirePlaceNotLent(receiverPlace(receiver, scope), scope, "change");
    }

    private static boolean givesBackReceiver(Ast.TypeRef result) {
        return result.name().equals("self") || result.isReceiver();
    }

    /**
     * The place a chain of {@code : this} calls works on: {@code b} in
     * {@code b.add(1).add(2)}. Each such call gives back that very object, so the
     * next one needs, and lends, the same place.
     */
    private Ast.Expr receiverPlace(Ast.Expr receiver, Scope scope) {
        if (!(receiver instanceof Ast.CallExpr written)) return receiver;
        Ast.CallExpr call = implicitSelfCall(written, scope);
        if (!(call.callee() instanceof Ast.MemberExpr member)) return receiver;
        Ast.Expr place = receiverPlace(member.receiver(), scope);
        Ast.TypeRef type = place instanceof Ast.CallExpr ? null : receiverType(place, scope);
        if (type == null && place instanceof Ast.IndexExpr) type = checkExpr(place, scope, false).type;
        if (type != null && type.isBorrow()) type = type.borrowedTarget();
        if (type == null) return receiver;
        int arity = call.arguments().size();
        Ast.ClassDecl klass = findClass(type.name());
        if (klass == null) {
            Ast.InterfaceFunctionDecl slot = interfaceMethod(type, member.member(), arity, new LinkedHashSet<>());
            return slot != null && slot.returnType().isReceiver() ? place : receiver;
        }
        ResolvedMethod target = findMethodTarget(klass, type, member.member(), arity, new LinkedHashSet<>());
        return target != null && !target.method().isStatic() && target.method().returnType().isReceiver()
                ? place : receiver;
    }

    private void ensureMutablePart(Ast.MemberExpr field, Scope scope, String what, boolean refill) {
        throughPart(field, scope, refill, () -> {
            ensureMutableReceiver(field.receiver(), scope, what);
            return null;
        });
    }

    private void ensureMutableReceiver(Ast.Expr receiver, Scope scope, String what) {
        if (receiver instanceof Ast.NameExpr name) {
            VarState state = requireState(scope, name.name());
            requireUsable(state, name.name(), true, reachesPart.contains(name));
            Ast.TypeRef target = state.type.isBorrow() ? state.type.borrowedTarget() : state.type;
            if (isFrozenSharedType(target)) {
                throw error(E_SHARED_MUTATION, "cannot mutate through a frozen shared owner");
            }
            if (state.type.isReadonlyRecordType()) {
                throw error(E_MUTABILITY, "cannot mutate readonly structural record '" + name.name() + "'");
            }
            if (isMutexGuardType(state.type)) return;
            boolean mutableBorrow = state.kind == ValueKind.MUT_BORROW || (state.type.isBorrow() && state.type.mutableBorrow());
            if (state.kind == ValueKind.IMM_BORROW || (state.type.isBorrow() && !state.type.mutableBorrow())) {
                throw error(E_MUTABILITY, "cannot mutate " + what + " through immutable borrow '" + name.name() + "'");
            }
            if (!state.mutable && !mutableBorrow) {
                throw error(E_MUTABILITY, "cannot mutate " + what + " through read-only binding '" + name.name() + "'; use val, const mut, or let mut with valid ownership");
            }
            if (state.kind != ValueKind.MUT_BORROW && (state.immutableBorrows > 0 || state.mutableBorrowed)) {
                throw error(E_BORROW, "cannot mutate '" + name.name() + "' while borrowed");
            }
            return;
        }
        if (receiver instanceof Ast.UnaryExpr unary && unary.operator().equals("&mut")) {
            VarState owner = borrowOwner(unary.operand(), scope);
            validateBorrow(owner, true);
            return;
        }
        if (receiver instanceof Ast.MemberExpr member) {
            // Do not silently regain mutation rights through a read-only intermediate field.
            Ast.ClassDecl klass = classOfReceiver(member.receiver(), scope);
            if (klass != null) {
                Ast.FieldDecl field = findField(klass, member.member(), new LinkedHashSet<>());
                if (field != null && !field.mutableReferent()) {
                    throw error(E_MUTABILITY, "cannot mutate through read-only field '"
                            + (dev.oreslang.ast.SealedActorState.isHidden(member.member())
                                    ? dev.oreslang.ast.SealedActorState.sourceName(member.member()) : member.member()) + "'");
                }
            }
            ensureMutablePart(member, scope, what, false);
            return;
        }
        if (receiver instanceof Ast.IndexExpr indexed) {
            ensureMutableReceiver(indexed.receiver(), scope, what);
            checkExpr(indexed.index(), scope, false);
            return;
        }
        Ast.Expr original = receiverPlace(receiver, scope);
        if (original != receiver) {
            ensureMutableReceiver(original, scope, what);
            return;
        }
        throw error(E_MUTABILITY, "mutation target must be rooted in a mutable local/parameter or exclusive borrow ("
                + what + " on " + receiver.getClass().getSimpleName() + ")");
    }

    /**
     * Resolve an immutable projection to its named storage owner and precise type.
     * The owner (not a synthetic projected alias) holds the borrow lease, so
     * moving/mutating the containing value is forbidden until the lease ends.
     *
     * Only stable field/index places are admitted: no temporary owners, method
     * invocations, side-effecting indexes, or unresolved/dynamic field types.
     * Mutable projections additionally check every receiver path for write
     * authority; the whole named owner is reserved (including sibling
     * fields/elements) until the exclusive lease ends.
     */
    private record BorrowPlace(VarState owner, Ast.TypeRef type) { }

    private static Ast.TypeRef loanType(Ast.TypeRef source, boolean mutable) {
        // A reborrow refers to the same storage, not to a borrow wrapper.
        // validateBorrow enforces privileges and provenance stays on its root.
        return Ast.TypeRef.borrowed(source.isBorrow() ? source.borrowedTarget() : source, mutable);
    }


    private BorrowPlace borrowPlace(Ast.Expr operand, Scope scope) {
        return borrowPlace(operand, scope, false);
    }

    private static Ast.Expr projectionBase(Ast.Expr operand) {
        Ast.Expr base = operand;
        while (true) {
            if (base instanceof Ast.MemberExpr member) base = member.receiver();
            else if (base instanceof Ast.IndexExpr indexed) base = indexed.receiver();
            else return base;
        }
    }

    /**
     * {@code wholeOwnerForUnlinked} admits projections through class layouts
     * this checker was not given (classes reached through a module import),
     * whose field types are unknown here even though TypeChecker proved them.
     * The returned place still leases the same named root owner; only its
     * projected type is unknown. Class/actor fields never hold borrows (see
     * the field-storage check), so freezing the whole root owner is at least
     * as strict as a precise projected loan. Linked layouts keep every rule.
     */
    private BorrowPlace borrowPlace(Ast.Expr operand, Scope scope, boolean wholeOwnerForUnlinked) {
        return borrowPlace(operand, scope, wholeOwnerForUnlinked, false);
    }

    /** What `borrow! place` lends; any other argument is its own place. */
    private static Ast.Expr borrowOperand(Ast.Expr argument) {
        if (argument instanceof Ast.UnaryExpr unary) return unary.operand();
        return argument instanceof Ast.RuntimeCallExpr runtime && runtime.operation().equals("borrow")
                && runtime.arguments().size() == 1 ? runtime.arguments().getFirst() : argument;
    }

    /** The {@code local.field} that {@code place} is or is inside of, or null. */
    private static Ast.MemberExpr firstField(Ast.Expr place) {
        Ast.Expr part = place;
        while (true) {
            Ast.Expr receiver = part instanceof Ast.MemberExpr member ? member.receiver()
                    : part instanceof Ast.IndexExpr indexed ? indexed.receiver() : null;
            if (receiver == null) return null;
            if (receiver instanceof Ast.NameExpr) return part instanceof Ast.MemberExpr field ? field : null;
            part = receiver;
        }
    }

    /**
     * Whether {@code node} uses the local of {@code lent} only through its other
     * fields, which do not overlap with the lent one (atto-spec
     * language/field-sensitive-borrow-effects-v1.md, rule 1). A call of its
     * method, a lambda and every use that is not understood count as a use of all of it.
     */
    private boolean usesOnlyOtherFields(Object node, Ast.MemberExpr lent, Scope scope) {
        String owner = ((Ast.NameExpr) lent.receiver()).name();
        switch (node) {
            case null -> { return true; }
            case List<?> parts -> { return parts.stream().allMatch(part -> usesOnlyOtherFields(part, lent, scope)); }
            case Ast.NameExpr name -> { return !name.name().equals(owner); }
            case Ast.LambdaExpr ignored -> { return false; }
            case Ast.CallExpr call when implicitSelfCall(call, scope) != call -> {
                return !owner.equals("self") && usesOnlyOtherFields(call.arguments(), lent, scope);
            }
            case Ast.CallExpr call when call.callee() instanceof Ast.MemberExpr method
                    && method.receiver() instanceof Ast.NameExpr -> {
                return usesOnlyOtherFields(method.receiver(), lent, scope)
                        && usesOnlyOtherFields(call.arguments(), lent, scope);
            }
            case Ast.MemberExpr field when field.receiver() instanceof Ast.NameExpr name && name.name().equals(owner) -> {
                return !field.member().equals(lent.member());
            }
            case Record record -> {
                for (var component : record.getClass().getRecordComponents()) {
                    try {
                        if (!usesOnlyOtherFields(component.getAccessor().invoke(record), lent, scope)) return false;
                    } catch (ReflectiveOperationException unreadable) {
                        return false;
                    }
                }
                return true;
            }
            // Some nodes hold the name of a local as text.
            case String text -> { return !text.equals(owner); }
            case Map<?, ?> ignored -> { return false; }
            default -> { return true; }
        }
    }

    private BorrowPlace mutableBorrowPlace(Ast.Expr operand, Scope scope) {
        requirePlaceNotLent(operand, scope, "change");
        BorrowPlace place = borrowPlace(operand, scope, false, true);
        Ast.TypeRef type = place.type().isBorrow() ? place.type().borrowedTarget() : place.type();
        requireMutableProjectionStorage(type);
        return place;
    }

    private void requireMutableProjectionStorage(Ast.TypeRef type) {
        if (isFrozenSharedType(type)) {
            throw error(E_SHARED_MUTATION, "cannot make a mutable loan of a frozen shared owner");
        }
        if (type.isReadonlyRecordType()) {
            throw error(E_MUTABILITY, "cannot make a mutable loan of readonly structural storage");
        }
    }

    private BorrowPlace borrowPlace(Ast.Expr operand, Scope scope, boolean wholeOwnerForUnlinked,
                                    boolean mutablePath) {
        if (operand instanceof Ast.CaptureExpr capture) {
            checkExpr(capture, scope, false);
            return borrowPlace(new Ast.NameExpr(capture.name()), scope, wholeOwnerForUnlinked, mutablePath);
        }
        if (operand instanceof Ast.NameExpr name) {
            VarState owner = borrowOwner(operand, scope);
            return new BorrowPlace(owner, owner.type);
        }
        if (operand instanceof Ast.MemberExpr member) {
            BorrowPlace receiver = throughPart(member, scope, false,
                    () -> borrowPlace(member.receiver(), scope, wholeOwnerForUnlinked, mutablePath));
            Ast.TypeRef type = receiver.type();
            if (type.isBorrow()) type = type.borrowedTarget();
            if (mutablePath) requireMutableProjectionStorage(type);
            Ast.TypeRef fieldType = null;
            if (type.isClosedAggregateType()) {
                fieldType = type.aggregateMembers().get(member.member());
            } else if (wholeOwnerForUnlinked && findClass(type.name()) == null) {
                return new BorrowPlace(receiver.owner(), Ast.TypeRef.inferred());
            } else {
                Ast.ClassDecl klass = findClass(type.name());
                if (klass != null) {
                    ResolvedField target = findFieldTarget(
                            klass, type, member.member(), new LinkedHashSet<>());
                    if (target != null) {
                        if (linkedClassLayouts.contains(klass)
                                && target.field().visibility() != Ast.Visibility.PUBLIC) {
                            throw error(E_UNSUPPORTED, "cannot project private imported class field '"
                                    + member.member() + "'");
                        }
                        if (mutablePath && !target.field().mutableReferent()) {
                            throw error(E_MUTABILITY, "cannot mutably borrow through read-only field '"
                                    + member.member() + "'");
                        }
                        fieldType = substituteType(ownershipFieldType(target.field()),
                                genericBindings(target.owner().genericParameters(),
                                        target.ownerType().arguments()));
                    }
                } else if (!mutablePath && type.name().equals("IteratorResult")
                        && type.arguments().size() == 1
                        && !hasLocalTypeAliasNamed("IteratorResult")) {
                    // IteratorResult<T> is a sealed runtime-owned protocol
                    // record, not a user ClassDecl. Match TypeChecker's
                    // exact public fields while preserving the owning root
                    // for formatting/borrowing and never allowing a dynamic
                    // or borrowed element to bypass ownership checks.
                    Ast.TypeRef element = type.arguments().getFirst();
                    if (member.member().equals("done")) {
                        fieldType = Ast.TypeRef.simple("bool");
                    } else if (member.member().equals("value")
                            && !element.name().equals("$infer$")
                            && !element.isBorrow()) {
                        fieldType = new Ast.TypeRef("Option", List.of(element), false);
                    }
                }
            }
            if (fieldType == null || fieldType.name().equals("$infer$") || fieldType.isBorrow()) {
                throw error(E_UNSUPPORTED, "projected borrow requires a known owned field type for '"
                        + member.member() + "'");
            }
            return new BorrowPlace(receiver.owner(), fieldType);
        }
        if (operand instanceof Ast.IndexExpr indexed) {
            BorrowPlace receiver = borrowPlace(indexed.receiver(), scope, wholeOwnerForUnlinked, mutablePath);
            // A computed index may call a mutation/side-effect before a loan is
            // issued. Only lexical integer bindings/literals are admissible.
            if (!(indexed.index() instanceof Ast.NameExpr)
                    && !(indexed.index() instanceof Ast.LiteralExpr)) {
                throw error(E_UNSUPPORTED, "projected borrow index must be a stable name or literal");
            }
            checkExpr(indexed.index(), scope, false);
            Ast.TypeRef type = receiver.type();
            if (type.isBorrow()) type = type.borrowedTarget();
            if (mutablePath) requireMutableProjectionStorage(type);
            if (wholeOwnerForUnlinked && type.name().equals("$infer$")) {
                return new BorrowPlace(receiver.owner(), Ast.TypeRef.inferred());
            }
            // Canonical Tuple[T1, ..., Tn]: a literal index selects one statically typed
            // position. A name index into a heterogeneous tuple has no static type.
            if (type.name().equals("Tuple")
                    && indexed.index() instanceof Ast.LiteralExpr literal
                    && literal.value() instanceof Number position) {
                // Tuple[T1, ..., Tn] is stored as Tuple<$shape$<T1, ..., Tn>>.
                List<Ast.TypeRef> slots = type.arguments().size() == 1
                        && type.arguments().getFirst().isSequenceShape()
                        ? type.arguments().getFirst().arguments()
                        : type.arguments();
                long at = position.longValue();
                if (at < 0 || at >= slots.size())
                    throw error(E_UNSUPPORTED, "projected borrow tuple index is out of range");
                Ast.TypeRef element = slots.get((int) at);
                if (element.name().startsWith("$repeat"))
                    throw error(E_UNSUPPORTED, "projected borrow index requires a fixed tuple position");
                if (element.name().equals("$infer$") || element.isBorrow())
                    throw error(E_UNSUPPORTED, "projected borrow index requires a known owned element type");
                return new BorrowPlace(receiver.owner(), element);
            }
            // Formatting may conservatively lease the entire known owner of
            // a finite homogeneous scalar collection. This does not admit
            // explicit projected borrows, repeated shapes or heterogeneous
            // dynamic projections, and never relaxes the whole-owner loan.
            if (wholeOwnerForUnlinked
                    && (type.name().equals("FixedArray") || type.name().equals("FixedList"))
                    && findClass(type.name()) == null && !hasLocalTypeAliasNamed(type.name())
                    && !type.inferArguments() && type.arguments().size() == 1
                    && type.arguments().getFirst().isSequenceShape()) {
                List<Ast.TypeRef> slots = type.arguments().getFirst().arguments();
                if (!slots.isEmpty()) {
                    Ast.TypeRef element = slots.getFirst();
                    if (isPrimitiveCopyType(element) && isCopyType(element)
                            && !element.inferArguments()
                            && slots.stream().allMatch(element::equals)) {
                        return new BorrowPlace(receiver.owner(), element);
                    }
                }
            }
            if (!((type.name().equals("Array") || type.name().equals("List"))
                    && type.arguments().size() == 1)) {
                throw error(E_UNSUPPORTED, "projected borrow index requires a statically typed Array/List");
            }
            if (mutablePath && (findClass(type.name()) != null || hasLocalTypeAliasNamed(type.name()))) {
                throw error(E_UNSUPPORTED, "mutable projected borrow index requires a verified builtin Array/List");
            }
            Ast.TypeRef element = type.arguments().getFirst();
            if (element.name().equals("$infer$") || element.isBorrow()) {
                throw error(E_UNSUPPORTED, "projected borrow index requires a known owned element type");
            }
            return new BorrowPlace(receiver.owner(), element);
        }
        // `items.get(i)` reads the same element as `items[i]`.
        if (!mutablePath && operand instanceof Ast.CallExpr call && call.arguments().size() == 1
                && call.callee() instanceof Ast.MemberExpr element && element.member().equals("get")) {
            Ast.TypeRef base = receiverType(element.receiver(), scope);
            if (base != null && java.util.Set.of("Array", "List").contains(base.name())
                    && findClass(base.name()) == null && !hasLocalTypeAliasNamed(base.name())) {
                return borrowPlace(new Ast.IndexExpr(element.receiver(), call.arguments().getFirst()),
                        scope, wholeOwnerForUnlinked, false);
            }
        }
        throw error(E_UNSUPPORTED, "borrow requires a named owner or stable field/index projection of one");
    }

    private VarState borrowOwner(Ast.Expr operand, Scope scope) {
        if (!(operand instanceof Ast.NameExpr name)) {
            throw error(E_UNSUPPORTED, "borrows currently require a named owner; borrow the binding before projecting fields/indexes");
        }
        VarState owner = requireState(scope, name.name());
        owner.debugName = name.name();
        requireUsable(owner, name.name(), false, reachesPart.contains(name));
        return owner;
    }

    private void validateBorrow(VarState owner, boolean mutable) {
        VarState root = ownershipRoot(owner);
        if (root.allMoved()) throw error(E_MOVED, "cannot borrow moved value '" + owner.debugName + "'");
        if (mutable) {
            Ast.TypeRef target = owner.type.isBorrow() ? owner.type.borrowedTarget() : owner.type;
            if (isFrozenSharedType(target)) {
                throw error(E_SHARED_MUTATION, "cannot make a mutable loan of a frozen shared owner");
            }
            if (owner.type.isReadonlyRecordType()) {
                throw error(E_MUTABILITY, "cannot mutably borrow readonly structural record '" + owner.debugName + "'");
            }
            if (owner.kind == ValueKind.IMM_BORROW)
                throw error(E_BORROW, "cannot mutably reborrow a shared borrow '" + owner.debugName + "'");
            // An incoming exclusive loan may be reborrowed for a call, even
            // though its parameter binding itself cannot be reassigned.
            // This does not grant mutability to an owned immutable binding
            // or to any shared loan, and all live-loan conflict checks below
            // still apply.
            if (!owner.mutable && !(owner.origin == Origin.PARAM
                    && owner.kind == ValueKind.MUT_BORROW))
                throw error(E_MUTABILITY, "cannot mutably borrow immutable owner '" + owner.debugName + "'");
            if (root.mutableBorrowed || root.immutableBorrows > 0) throw error(E_BORROW, "cannot mutably borrow '" + owner.debugName + "' while another borrow is active");
        } else if (root.mutableBorrowed) {
            throw error(E_BORROW, "cannot immutably borrow '" + owner.debugName + "' while a mutable borrow is active");
        }
    }

    private void beginPersistentBorrow(VarState owner, boolean mutable) {
        validateBorrow(owner, mutable);
        VarState root = ownershipRoot(owner);
        if (mutable) root.mutableBorrowed = true;
        else root.immutableBorrows++;
        shadowEvent(mutable ? "BORROW_MUT" : "BORROW_SHARED", root);
    }

    // A non-Copy projection of a loan is not a new owned value. Check the
    // lexical root as well as the immediate receiver: an intermediate field
    // read may already have erased its ValueInfo borrow provenance.
    private void rejectBorrowedProjectionConsumption(
            Ast.Expr receiver, ValueInfo value, ValueKind projectedKind,
            boolean consuming, Scope scope) {
        if (!consuming || projectedKind == ValueKind.COPY) return;
        Ast.Expr base = projectionBase(receiver);
        VarState root = base instanceof Ast.NameExpr name ? scope.lookup(name.name()) : null;
        if (isBorrowValue(value) || (root != null
                && (root.kind == ValueKind.IMM_BORROW || root.kind == ValueKind.MUT_BORROW
                    || root.type.isBorrow()))) {
            throw error(E_BORROW, "cannot consume a non-Copy projection of a borrowed value as owned data");
        }
        // The implicit `arguments` tuple is owned, but its slots alias the
        // parameters. Reading a slot must not turn a loan into an owned value.
        if (root != null && root.aggregateSources.stream().anyMatch(source ->
                source.kind == ValueKind.IMM_BORROW || source.kind == ValueKind.MUT_BORROW)) {
            throw error(E_BORROW, "cannot consume a slot of '" + ((Ast.NameExpr) base).name()
                    + "' as owned data while it contains a borrowed parameter");
        }
    }

    private ValueInfo checkNamedLifetimeProjection(Ast.MemberExpr projection, Ast.CallExpr call,
                                                   Ast.FunctionDecl selector, Scope scope) {
        if (!(currentParkingCallable instanceof Ast.FunctionDecl caller) || caller.suspends() || caller.async()
                || caller.generator() || caller.kind() != Ast.CallableKind.FNC
                || caller.actorKind() != Ast.ActorKind.NONE || lambdaBodyDepth != 0
                || call.typeArgumentsPresent() || call.origin() != Ast.CallOrigin.DIRECT
                || call.arguments().size() != selector.parameters().size()) {
            throw error(E_LIFETIME, "named lifetime selector projection requires an ordinary synchronous fnc");
        }
        Ast.TypeRef target = selector.genericParameters().isEmpty() ? selector.returnType().borrowedTarget() : null;
        String returnedName = null;
        VarState returnedOwner = null;
        if (projection == null) {
            if (selector.body().size() != 1 || !(selector.body().getFirst() instanceof Ast.ReturnStmt returned)
                    || !(returned.value() instanceof Ast.NameExpr name))
                throw error(E_LIFETIME, "a retained selector result requires one proven origin");
            returnedName = name.name();
        }
        List<VarState> held = new ArrayList<>();
        try {
            for (int i = 0; i < selector.parameters().size(); i++) {
                Ast.Param formal = selector.parameters().get(i);
                Ast.Expr actual = DirectNamedCallV1.parameterOrder(selector.parameters(), call.arguments()).get(i);
                if (NamedLifetimeSelectorProfile.scalar(formal.type(), "bool")) {
                    if (!(actual instanceof Ast.NameExpr || actual instanceof Ast.LiteralExpr)
                            || !NamedLifetimeSelectorProfile.scalar(checkExpr(actual, scope, false).type, "bool")) {
                        throw error(E_LIFETIME, "selector condition must be a bare boolean value");
                    }
                    continue;
                }
                if (!(actual instanceof Ast.NameExpr name))
                    throw error(E_LIFETIME, "named lifetime loan requires a stable named local owner");
                VarState state = scope.lookup(name.name());
                if (state == null || state.origin != Origin.LOCAL || state.kind != ValueKind.MOVE_ONLY
                        || state.aliasSource != null || state.borrowSource != null || state.rebindable
                        || !state.aggregateSources.isEmpty() || state.type == null
                        || !state.type.arguments().isEmpty()
                        || !NamedLifetimeSelectorProfile.plainClass(findClass(state.type.name()))
                        || (target != null && !target.equals(state.type))) {
                    throw error(E_LIFETIME, "named lifetime loan requires a stable owned local of the declared class");
                }
                target = state.type;
                if (formal.name().equals(returnedName)) returnedOwner = state;
                requireUsable(state, name.name(), false);
                beginPersistentBorrow(state, false);
                held.add(ownershipRoot(state));
            }
            if (target == null) throw error(E_LIFETIME, "unbound lifetime selector type");
            if (projection != null && !NamedLifetimeSelectorProfile.readonlyIntField(findClass(target.name()), projection.member()))
                throw error(E_LIFETIME, "expected a readonly scalar projection");
            // The binding acquires any surviving direct loan after call cleanup.
            if (borrowMirAudit != null) borrowMirAudit.unsupported("named lifetime result origin set");
            if (loanV3 != null && loanV3.active()) loanV3.unsupported();
            if (projection == null) {
                if (returnedOwner == null) throw error(E_LIFETIME, "selector result has no owned input");
                return new ValueInfo(Ast.TypeRef.borrowed(target, false), ValueKind.IMM_BORROW, returnedOwner);
            }
            return new ValueInfo(Ast.TypeRef.simple("int"), ValueKind.COPY, null);
        } finally {
            for (int i = held.size() - 1; i >= 0; i--) {
                VarState root = held.get(i);
                if (root.immutableBorrows <= 0) throw new IllegalStateException("missing named lifetime loan");
                root.immutableBorrows--;
                shadowEvent("END_BORROW", root);
            }
        }
    }

    private void requireKnownReceiverBorrow(ValueInfo receiver) {
        // Returned loans currently have no call-site lifetime summary. A
        // method/field/index receiver must not hide its owner from later
        // arguments or recover ownership of a non-Copy field through a loan.
        if (isBorrowValue(receiver) && receiver.borrowSource == null) {
            throw error(E_LIFETIME, "receiver borrow has unknown lifetime provenance; "
                    + "use a named owner/borrow until return-lifetime summaries are supported");
        }
    }

    // Evaluate the operand once, then prove it contains no retained lexical
    // loan. A pre-expression scope check alone misses temporary rt borrow
    // operands. Immediate probes do not use this registration fence.
    private void rejectRetainedOperandLoan(ValueInfo value, String operation) {
        if (isBorrowValue(value) || containsBorrowType(value.type)) {
            throw error(E_LOAN_SUSPEND, operation + "; retained suspension operand requires owned authority");
        }
    }

    private boolean holdsLoan(ValueInfo value, VarState binding) {
        return isBorrowValue(value) || value.borrowSource != null || containsBorrowType(value.type)
                || binding == null || binding.borrowLease || binding.borrowSource != null
                || binding.kind == ValueKind.IMM_BORROW || binding.kind == ValueKind.MUT_BORROW;
    }

    private boolean borrowedHttpResponseReceiver(Ast.MemberExpr member, ValueInfo receiver,
                                                 Ast.TypeRef concrete, Scope scope) {
        if (concrete == null || !concrete.equals(Ast.TypeRef.simple("HttpExchange"))
                || findClass("HttpExchange") != null || hasLocalTypeAliasNamed("HttpExchange")
                || !HTTP_RESPONSES.contains(member.member())) {
            return false;
        }
        if (isBorrowValue(receiver)) return true;
        // A projection must not erase the loan of its containing owner.
        Ast.Expr base = projectionBase(member.receiver());
        if (!(base instanceof Ast.NameExpr name)) return false;
        VarState state = scope.lookup(name.name());
        if (state == null) return false;
        return state.kind == ValueKind.IMM_BORROW || state.kind == ValueKind.MUT_BORROW
                || state.type.isBorrow() || state.aggregateSources.stream().anyMatch(source ->
                        source.kind == ValueKind.IMM_BORROW || source.kind == ValueKind.MUT_BORROW
                                || source.type.isBorrow());
    }
    private boolean isBorrowValue(ValueInfo value) {
        return value != null
                && (value.kind == ValueKind.IMM_BORROW
                    || value.kind == ValueKind.MUT_BORROW
                    || (value.type != null && value.type.isBorrow()));
    }

    private boolean isIncomingBorrow(VarState state) {
        return state != null
                && state.origin == Origin.PARAM
                && (state.kind == ValueKind.IMM_BORROW
                    || state.kind == ValueKind.MUT_BORROW
                    || (state.type != null && state.type.isBorrow()));
    }

    /** Use a checked single-origin field projection only for a direct,
     * local call. Retain the whole owner through the view's last use.
     * Unknown provenance still fails in retainBorrowForBinding. */
    private ValueInfo inferredFieldView(Ast.CallExpr call, Scope scope, ValueInfo result) {
        if (result.type == null || !result.type.isBorrow() || result.type.mutableBorrow()
                || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()) return result;
        if (call.callee() instanceof Ast.MemberExpr member && call.arguments().isEmpty()
                && member.receiver() instanceof Ast.NameExpr receiver) {
            VarState source = scope.lookup(receiver.name());
            if (source == null || source.type == null || source.origin != Origin.LOCAL
                    || source.kind != ValueKind.MOVE_ONLY || source.aliasSource != null
                    || source.borrowSource != null || !source.type.arguments().isEmpty()) return result;
            Ast.ClassDecl cls = findClass(source.type.name());
            if (cls == null || cls.actorKind() != Ast.ActorKind.NONE || !cls.parents().isEmpty()
                    || !cls.interfaces().isEmpty() || !cls.genericParameters().isEmpty()) return result;
            ResolvedMethod binding = findMethodTarget(cls, source.type, member.member(), 0, new LinkedHashSet<>());
            if (binding == null || binding.owner() != cls) return result;
            Ast.MethodDecl method = binding.method();
            if (method.isStatic() || method.async() || method.suspends() || method.critical()
                    || method.structural() || !method.genericParameters().isEmpty()
                    || !method.parameters().isEmpty() || !method.effects().isEmpty()
                    || !result.type.equals(method.returnType()) || method.body().size() != 1
                    || !(method.body().getFirst() instanceof Ast.ReturnStmt returned)
                    || !(returned.value() instanceof Ast.RuntimeCallExpr loan) || !loan.operation().equals("borrow")
                    || loan.arguments().size() != 1 || !(loan.arguments().getFirst() instanceof Ast.MemberExpr field)
                    || !isName(field.receiver(), "self")) return result;
            requireUsable(source, receiver.name(), false);
            validateBorrow(source, false);
            if (borrowMirAudit != null) borrowMirAudit.unsupported("method receiver field result origin");
            return new ValueInfo(result.type, ValueKind.IMM_BORROW, source);
        }
        if (!(call.callee() instanceof Ast.NameExpr name) || scope.lookup(name.name()) != null
                || call.arguments().size() != 1) return result;
        Ast.FunctionDecl fn = findFunction(name.name(), 1);
        if (fn == null || fn.kind() != Ast.CallableKind.FNC || fn.namedLifetimes() != null
                || fn.async() || fn.suspends() || fn.generator() || fn.trapped()
                || fn.actorKind() != Ast.ActorKind.NONE || !fn.genericParameters().isEmpty()
                || fn.parameters().size() != 1 || !result.type.equals(fn.returnType())
                || fn.body().size() != 1 || !(fn.body().getFirst() instanceof Ast.ReturnStmt ret)
                || !(ret.value() instanceof Ast.RuntimeCallExpr loan) || !loan.operation().equals("borrow")
                || loan.arguments().size() != 1 || !(loan.arguments().getFirst() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr root)) return result;
        Ast.Param input = fn.parameters().getFirst();
        if (!input.name().equals(root.name()) || input.type() == null || !input.type().isBorrow()
                || input.type().mutableBorrow() || input.consuming() || input.structural()) return result;
        Ast.Expr actual = call.arguments().getFirst();
        if (actual instanceof Ast.RuntimeCallExpr explicit && explicit.operation().equals("borrow")
                && explicit.arguments().size() == 1) actual = explicit.arguments().getFirst();
        if (!(actual instanceof Ast.NameExpr owner)) return result;
        VarState source = requireState(scope, owner.name());
        if (source.kind != ValueKind.MOVE_ONLY || source.aliasSource != null
                || !source.type.equals(input.type().borrowedTarget()) || findClass(source.type.name()) == null
                || isActorConfinedBorrow(source)) return result;
        requireUsable(source, owner.name(), false);
        validateBorrow(source, false);
        if (borrowMirAudit != null) borrowMirAudit.unsupported("borrowed field result origin");
        return new ValueInfo(result.type, ValueKind.IMM_BORROW, source);
    }

    private ValueInfo retainBorrowForBinding(ValueInfo value) {
        if (!isBorrowValue(value)) return value;
        if (value.borrowSource == null) {
            throw error(E_LIFETIME, "cannot store a borrow whose lifetime provenance is unknown; "
                    + "return explicit owned data or pass the borrow directly until explicit lifetime parameters are supported");
        }
        VarState source = ownershipRoot(value.borrowSource);
        if (value.borrowLease || isIncomingBorrow(source)) return value;

        if (value.kind == ValueKind.MUT_BORROW) {
            throw error(E_BORROW, "cannot alias a mutable borrow; transfer the existing &mut binding instead");
        }
        if (source.mutableBorrowed) {
            throw error(E_BORROW, "cannot retain immutable borrow while a mutable borrow is active");
        }
        source.immutableBorrows++;
        return new ValueInfo(value.type, value.kind, source, true);
    }

    private void validateReturnedBorrow(Ast.Expr expression, ValueInfo returned) {
        if (currentParkingCallable instanceof Ast.FunctionDecl fn && fn.namedLifetimes() != null) {
            VarState root = returned.borrowSource == null ? null : ownershipRoot(returned.borrowSource);
            Ast.NamedLifetimeContract contract = fn.namedLifetimes();
            if (!isBorrowValue(returned) || root == null || !isIncomingBorrow(root)
                    || root.kind != ValueKind.IMM_BORROW || !(expression instanceof Ast.NameExpr named)
                    || !named.name().equals(root.debugName)
                    || !contract.resultLifetime().equals(contract.parameterLifetimes().get(root.debugName))) {
                throw error(E_LIFETIME, "returned loan has no incoming origin with the declared result lifetime");
            }
        }
        if (!isBorrowValue(returned)) return;

        VarState source = returned.borrowSource == null
                ? null
                : ownershipRoot(returned.borrowSource);
        if (source != null && isActorConfinedBorrow(source)) {
            throw error(E_ACTOR_LOAN_ESCAPE, "actor self cannot escape its mailbox turn as a returned borrow");
        }
        if (source != null && isIncomingBorrow(source)) return;

        String name = source == null ? "<unknown>" : source.debugName;
        throw error(E_LIFETIME, "cannot return borrow rooted in '" + name
                + "'; returned borrows must originate from an incoming borrowed parameter/receiver so it cannot outlive its owner");
    }

    private ValueInfo checkLocalStreamCallback(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.LambdaExpr lambda) || lambda.parameters().size() != 1
                || call.arguments().size() != 1 || call.typeArgumentsPresent()
                || !(call.arguments().getFirst() instanceof Ast.NameExpr named)) {
            throw error(E_UNSUPPORTED, "invalid fused stream callback");
        }
        boolean consumes = call.origin() == Ast.CallOrigin.STREAM_MOVE_MAP_CALLBACK;
        ValueInfo input = checkExpr(named, scope, consumes);
        if (input.type == null || input.type.name().equals("$infer$") || isBorrowValue(input)
                || containsBorrowType(input.type) || containsMutexGuardType(input.type)) {
            throw error(E_LIFETIME, "stream callback requires a concrete owned input without live loans");
        }
        boolean filter = call.origin() == Ast.CallOrigin.STREAM_FILTER_CALLBACK;
        if (!filter && !consumes && !isCopyType(input.type)) {
            throw error(E_UNSUPPORTED, "stream.map of an affine input requires a consuming callback");
        }
        Ast.TypeRef formal = filter && !isCopyType(input.type)
                ? Ast.TypeRef.borrowed(input.type, false) : input.type;
        Ast.Param param = new Ast.Param(formal, lambda.parameters().getFirst().name(), false, false);
        Ast.LambdaExpr contextual = new Ast.LambdaExpr(List.of(param), lambda.expressionBody(),
                lambda.blockBody(), lambda.nonLexical(), lambda.declaredReturnType());
        ValueInfo result = checkLambda(contextual, scope, null, false, false, null, true);
        return filter ? new ValueInfo(Ast.TypeRef.simple("bool"), ValueKind.COPY, null) : result;
    }

    private ValueInfo checkLambda(Ast.LambdaExpr lambda, Scope outer, String recursiveBinding) {
        return checkLambda(lambda, outer, recursiveBinding, false);
    }

    private ValueInfo checkLambda(
            Ast.LambdaExpr lambda, Scope outer, String recursiveBinding, Ast.TypeRef expectedCallback) {
        return checkLambda(lambda, outer, recursiveBinding, false, false, expectedCallback, false);
    }

    private ValueInfo checkLambda(
            Ast.LambdaExpr lambda,
            Scope outer,
            String recursiveBinding,
            boolean allowActorSelfCapture) {
        return checkLambda(lambda, outer, recursiveBinding, allowActorSelfCapture, false);
    }

    private ValueInfo checkLambda(
            Ast.LambdaExpr lambda,
            Scope outer,
            String recursiveBinding,
            boolean allowActorSelfCapture,
            boolean deferredCleanup) {
        return checkLambda(lambda, outer, recursiveBinding,
                allowActorSelfCapture, deferredCleanup, null, false);
    }

    private ValueInfo checkLambda(
            Ast.LambdaExpr lambda,
            Scope outer,
            String recursiveBinding,
            boolean allowActorSelfCapture,
            boolean deferredCleanup,
            Ast.TypeRef expectedCallback,
            boolean immediatePipelineStage) {
        if (lambda.suspends()) runtimeParking.markParking(suspendingValueParkingTarget);
        boolean savedInsideFunctionValue = insideFunctionValue;
        lambdaBodyDepth++;
        insideFunctionValue = !lambda.suspends();
        boolean enclosing = waitsElsewhere;
        waitsElsewhere |= lambda.suspends() && !(lambda.expressionBody() instanceof Ast.TaskExpr);
        try {
            return checkLambdaBody(lambda, outer, recursiveBinding, allowActorSelfCapture,
                    deferredCleanup, expectedCallback, immediatePipelineStage);
        } finally {
            waitsElsewhere = enclosing;
            lambdaBodyDepth--;
            insideFunctionValue = savedInsideFunctionValue;
        }
    }

    private static final String KEPT_BY_LAMBDA =
            "the function that keeps it can be called again; give it a copy, or share the object with Shared<T>";

    /** The lambda that the argument being checked lends to a plain function parameter. */
    private Ast.LambdaExpr lentLambda;

    private ValueInfo checkLambdaBody(
            Ast.LambdaExpr lambda,
            Scope outer,
            String recursiveBinding,
            boolean allowActorSelfCapture,
            boolean deferredCleanup,
            Ast.TypeRef expectedCallback,
            boolean immediatePipelineStage) {
        boolean nonLexical = lambda.nonLexical() || outer.descendantsNonLexical();
        CaptureSet captures = nonLexical ? new CaptureSet() : collectCaptures(lambda, outer, recursiveBinding);
        Scope closure = new Scope(null, nonLexical);
        VarState readSource = callbackReadSource;
        callbackReadSource = null; // never extends to a closure nested in the callback
        boolean onlyLent = lambda == lentLambda && !lambda.suspends();
        lentLambda = null; // the same

        // A lambda can be called again, so its body may not give away what it keeps
        // (atto-spec decisions/2027-01-01-objects-in-lambdas.md, rule 3).
        boolean runsOnce = deferredCleanup || immediatePipelineStage || allowActorSelfCapture;
        for (Capture capture : captures.values.values()) {
            VarState source = capture.source;
            source.debugName = capture.name;
            requireUsable(source, capture.name, capture.write);
            if (source == readSource && !capture.write && source.kind == ValueKind.MOVE_ONLY) {
                VarState loan = new VarState(source.type, false, ValueKind.IMM_BORROW, Origin.CAPTURE);
                loan.debugName = capture.name;
                loan.borrowSource = source;
                closure.define(capture.name, loan);
                continue;
            }

            // What this function keeps, or reads in place, cannot move into a lambda
            // inside. One that is only lent for a call can read it there.
            if (onlyLent && !capture.write && ownershipRoot(source).keptBy != null
                    && source.kind == ValueKind.MOVE_ONLY && !containsBorrowType(source.type)) {
                VarState loan = new VarState(loanType(source.type, false), false, ValueKind.IMM_BORROW, Origin.CAPTURE);
                loan.debugName = capture.name;
                loan.borrowSource = source;
                closure.define(capture.name, loan);
                continue;
            }

            // A lambda that is lent for one call may read what this function was
            // lent: that loan outlives the call, and nothing can move its owner.
            if (onlyLent && !capture.write && source.kind == ValueKind.IMM_BORROW
                    && source.type != null && source.type.isBorrow()
                    && !containsBorrowType(source.type.borrowedTarget())
                    && !isActorConfinedBorrow(source) && !containsMutexGuardType(source.type)) {
                VarState loan = new VarState(source.type, false, ValueKind.IMM_BORROW, Origin.CAPTURE);
                loan.debugName = capture.name;
                loan.borrowSource = source;
                closure.define(capture.name, loan);
                continue;
            }

            // An owned-looking wrapper can still hold a lexical loan.
            // Capturing it in a closure would extend that loan beyond its
            // source scope without any representable container lifetime.
            if (source.kind == ValueKind.IMM_BORROW || source.kind == ValueKind.MUT_BORROW
                    || containsBorrowType(source.type)) {
                if (allowActorSelfCapture
                        && capture.name.equals("self")
                        && isActorConfinedBorrow(source)) {
                    // self.end_with_cleanup is an actor-owned final continuation:
                    // the mailbox is already sealed, the actor stays alive until
                    // cleanup finishes, and no later receive turn can overlap it.
                    // Preserve self as a non-escapable borrow inside this one closure.
                    VarState capturedSelf = new VarState(source.type, false, source.kind, Origin.CAPTURE);
                    capturedSelf.debugName = capture.name;
                    // Preserve the actual actor parameter as the loan root.
                    // Dropping it loses both receiver provenance and the
                    // prohibition on moving self out of the final turn.
                    capturedSelf.borrowSource = source;
                    closure.define(capture.name, capturedSelf);
                    continue;
                }
                throw error(E_BORROW, "closure cannot capture borrowed value '" + capture.name + "'; capture its owner by value or pass the borrow as a lambda parameter");
            }
            if (containsMutexGuardType(source.type)) {
                throw error(E_GUARD, "closure cannot capture guard-bearing value '" + capture.name + "'; MutexGuard values are lexical");
            }
            if (source.type.name().equals("$TelemetrySpan") && !deferredCleanup) {
                throw error(E_LIFETIME, "lexical telemetry span handle cannot escape into a closure");
            }

            if (capture.write) {
                if (!source.mutable && !source.rebindable) throw error(E_MUTABILITY, "closure cannot write read-only capture '" + capture.name + "'");
                if (source.immutableBorrows > 0 || source.mutableBorrowed) throw error(E_BORROW, "closure cannot capture '" + capture.name + "' mutably while borrowed");
                if (!deferredCleanup && ownershipRoot(source).keptBy != null) {
                    throw error(E_BORROW, "a lambda inside cannot set '" + capture.name + "': " + ownershipRoot(source).keptBy);
                }
                if (!deferredCleanup) {
                    move(source, capture.name);
                    ownershipRoot(source).setByLambda = true;
                }
                VarState kept = capturedState(source, source.mutable, source.rebindable, source.kind);
                if (!runsOnce) kept.keptBy = KEPT_BY_LAMBDA;
                closure.define(capture.name, kept);
            } else if (source.kind == ValueKind.MOVE_ONLY) {
                if (!deferredCleanup) move(source, capture.name);
                // The lambda owns the object now, and may change it if the old owner could.
                VarState kept = capturedState(source, source.mutable && !deferredCleanup, false, ValueKind.MOVE_ONLY);
                if (!runsOnce) kept.keptBy = KEPT_BY_LAMBDA;
                closure.define(capture.name, kept);
            } else {
                closure.define(
                        capture.name,
                        capturedState(source, false, false, ValueKind.COPY));
            }
        }

        List<Ast.Param> checkedParams = new ArrayList<>(lambda.parameters().size());
        for (int i = 0; i < lambda.parameters().size(); i++) {
            Ast.Param param = lambda.parameters().get(i);
            if (param.type().isBorrow()
                    && param.type().borrowedTarget().name().equals("$infer$")) {
                // Inferred loans are never accepted from an untyped closure,
                // unknown call, or speculative receiver. The declared
                // signature must explicitly attest the exclusive loan type.
                if (expectedCallback == null
                        || !(expectedCallback.name().equals("Fnc")
                            || expectedCallback.name().equals("Function"))
                        || expectedCallback.arguments().size() != lambda.parameters().size() + 1) {
                    throw error(E_UNSUPPORTED, "inferred mutable borrow parameter '" + param.name()
                            + "' needs an explicit, typed Fnc callback contract");
                }
                Ast.TypeRef proven = expectedCallback.arguments().get(i);
                if (!proven.isBorrow()
                        || proven.mutableBorrow() != param.type().mutableBorrow()
                        || proven.borrowedTarget().name().equals("$infer$")) {
                    throw error(E_BORROW, "inferred mutable borrow parameter '" + param.name()
                            + "' cannot upgrade shared or unknown callback loans");
                }
                param = param.withType(proven);
            }
            checkedParams.add(param);
            closure.define(param.name(), stateForParam(param));
        }
        defineImplicitArguments(closure, checkedParams);
        int previousLoopDepth = loopDepth;
        boolean previousDiscard = discardingSelectReturn;
        Ast.ClassDecl previousInitializingClass = initializingClass;
        loopDepth = 0;
        discardingSelectReturn = false;
        // Closures may execute after the class constructor returns; their
        // bodies cannot write fixed slots through the ctor-only exception.
        initializingClass = null;
        ValueInfo immediateResult = null;
        try {
            if (lambda.expressionBody() != null) {
                // An expression body has return-value ownership semantics even
                // though it has no explicit return statement in source.
                ValueInfo returned = checkExpr(lambda.expressionBody(), closure, true);
                if (containsMutexGuardType(returned.type)) {
                    throw error(E_LIFETIME, "MutexGuard values are lexical and cannot be returned from a lambda");
                }
                // Expression-bodied lambdas have the same lexical escape
                // boundary as an explicit return statement in a block lambda.
                if (returned.type != null && !returned.type.isBorrow()
                        && containsBorrowType(returned.type)) {
                    throw error(E_LIFETIME, "lambda cannot return a nested borrowed reference without an explicit container lifetime");
                }
                if (onlyLent && isBorrowValue(returned) && returned.borrowSource != null
                        && isIncomingBorrow(ownershipRoot(returned.borrowSource))) {
                    throw error(E_BORROW, "cannot return an incoming loan as an owned result");
                }
                validateReturnedBorrow(lambda.expressionBody(), returned);
                if (immediatePipelineStage && isBorrowValue(returned)) {
                    throw error(E_LIFETIME, "inline pipeline lambda cannot return a borrow without a proven loan lifetime");
                }
                immediateResult = returned;
                // The ownership pass does not run the full type inferencer.
                // Retain a narrowly provable scalar result for the next
                // inline stage rather than incorrectly rejecting a legal
                // |n| -> n + 1 |> |m| -> m * 2 chain. Never infer a
                // borrow, mutable alias, or unknown callable result here.
                if (immediatePipelineStage && returned.type != null
                        && returned.type.name().equals("$infer$")) {
                    Ast.TypeRef scalar = syntacticType(lambda.expressionBody(), closure);
                    if (!scalar.name().equals("$infer$") && !scalar.isBorrow()) {
                        immediateResult = new ValueInfo(scalar, kindOfType(scalar), null);
                    }
                }
            } else {
                for (Ast.Stmt stmt : lambda.blockBody()) {
                    checkStatement(stmt, closure, Ast.TypeRef.inferred());
                }
                if (immediatePipelineStage) {
                    Ast.TypeRef resultType = lambda.declaredReturnType();
                    if (resultType == null && dev.oreslang.parser.Parser.hasTuplePipePatternReturn(lambda.blockBody())) {
                        Ast.ReturnStmt returned = (Ast.ReturnStmt) lambda.blockBody().getLast();
                        resultType = syntacticType(returned.value(), closure);
                    } else if (resultType == null && lambda.blockBody().size() == 1
                            && lambda.blockBody().getFirst() instanceof Ast.ReturnStmt returned
                            && returned.value() != null) {
                        resultType = syntacticType(returned.value(), closure);
                    }
                    if (resultType == null || resultType.isBorrow()) {
                        throw error(E_UNSUPPORTED, "inline pipeline block requires an owned, statically resolved result");
                    }
                    immediateResult = new ValueInfo(resultType, kindOfType(resultType), null);
                }
            }
        } finally {
            loopDepth = previousLoopDepth;
            discardingSelectReturn = previousDiscard;
            initializingClass = previousInitializingClass;
            closure.close();
        }
        // An immediately invoked stage transfers the result, not a closure.
        // Ordinary lexical lambdas preserve their existing Fnc value shape.
        return immediatePipelineStage ? immediateResult
                : new ValueInfo(Ast.TypeRef.simple("Fnc"), ValueKind.MOVE_ONLY, null);
    }

    private CaptureSet collectCaptures(Ast.LambdaExpr lambda, Scope outer, String recursiveBinding) {
        CaptureSet captures = new CaptureSet();
        Set<String> locals = new HashSet<>();
        for (Ast.Param param : lambda.parameters()) locals.add(param.name());
        locals.add("arguments");
        if (lambda.expressionBody() != null) {
            scanExpr(lambda.expressionBody(), locals, outer, recursiveBinding, captures, false);
        } else {
            scanStatements(lambda.blockBody(), locals, outer, recursiveBinding, captures);
        }
        return captures;
    }

    private void scanStatements(
            List<Ast.Stmt> statements,
            Set<String> locals,
            Scope outer,
            String recursiveBinding,
            CaptureSet captures) {
        Set<String> blockLocals = new HashSet<>(locals);
        scanStatementsInScope(
                statements, blockLocals, outer, recursiveBinding, captures);
    }

    private void scanStatementsInScope(
            List<Ast.Stmt> statements,
            Set<String> blockLocals,
            Scope outer,
            String recursiveBinding,
            CaptureSet captures) {
        for (Ast.Stmt stmt : statements) {
            if (stmt instanceof Ast.BindingStmt binding) {
                // A lambda binding is recursive: its own name is local inside
                // the lambda initializer. Without this shadowing rule, a Task
                // can falsely capture/move an unrelated outer value with the
                // same name.
                if (binding.initializer() instanceof Ast.LambdaExpr) {
                    Set<String> initializerLocals = new HashSet<>(blockLocals);
                    initializerLocals.add(binding.name());
                    scanExpr(
                            binding.initializer(),
                            initializerLocals,
                            outer,
                            recursiveBinding,
                            captures,
                            false);
                } else {
                    scanExpr(
                            binding.initializer(),
                            blockLocals,
                            outer,
                            recursiveBinding,
                            captures,
                            false);
                }
                blockLocals.add(binding.name());
            } else if (stmt instanceof Ast.DestructureStmt destructure) {
                scanExpr(destructure.initializer(), blockLocals, outer, recursiveBinding, captures, false);
                for (Ast.DestructureBinding binding : destructure.bindings()) {
                    if (!binding.isDiscard()) blockLocals.add(binding.name());
                }
            } else if (stmt instanceof Ast.ReturnStmt ret) {
                if (ret.value() != null) {
                    scanExpr(
                            ret.value(),
                            blockLocals,
                            outer,
                            recursiveBinding,
                            captures,
                            false);
                }
            } else if (stmt instanceof Ast.YieldStmt yielded) {
                scanExpr(yielded.value(), blockLocals, outer, recursiveBinding, captures, false);
            } else if (stmt instanceof Ast.ExprStmt e) scanExpr(e.expression(), blockLocals, outer, recursiveBinding, captures, false);
            else if (stmt instanceof Ast.DeferStmt e) scanExpr(e.expression(), blockLocals, outer, recursiveBinding, captures, false);
            else if (stmt instanceof Ast.BlockStmt s) {
                scanStatements(s.body(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.TaskScopeStmt s) {
                scanStatements(s.body(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.UsingTelemetrySpanStmt s) {
                scanExpr(s.name(), blockLocals, outer, recursiveBinding, captures, false);
                Set<String> scoped = new HashSet<>(blockLocals);
                scoped.add(s.binding());
                scanStatements(s.body(), scoped, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.LoopStmt s) {
                scanStatements(s.body(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.IfStmt s) {
                for (Ast.IfBranch b : s.branches()) {
                    Set<String> branchLocals = new HashSet<>(blockLocals);
                    scanConditionExpr(
                            b.condition(),
                            branchLocals,
                            outer,
                            recursiveBinding,
                            captures);
                    collectConditionBindingNames(b.condition(), branchLocals);
                    scanStatements(b.body(), branchLocals, outer, recursiveBinding, captures);
                }
                scanStatements(s.elseBody(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.MatchStmt s) {
                scanExpr(s.subject(), blockLocals, outer, recursiveBinding, captures, false);
                for (Ast.MatchArm arm : s.arms()) {
                    Set<String> armLocals = new HashSet<>(blockLocals);
                    collectPatternBindingNames(arm.pattern(), armLocals);
                    if (arm.guard() != null) {
                        scanConditionExpr(
                                arm.guard(),
                                armLocals,
                                outer,
                                recursiveBinding,
                                captures);
                    }
                    scanStatements(arm.body(), armLocals, outer, recursiveBinding, captures);
                }
            } else if (stmt instanceof Ast.SwitchStmt s) {
                scanExpr(s.subject(), blockLocals, outer, recursiveBinding, captures, false);
                for (Ast.SwitchCase arm : s.cases()) {
                    for (Ast.Expr constant : arm.constants()) scanExpr(constant, blockLocals, outer, recursiveBinding, captures, false);
                    scanStatements(arm.body(), blockLocals, outer, recursiveBinding, captures);
                }
                scanStatements(s.defaultBody(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.TryStmt s) {
                scanStatements(s.body(), blockLocals, outer, recursiveBinding, captures);
                Set<String> caught = new HashSet<>(blockLocals);
                if (s.hasCatch()) caught.add(s.errorName());
                scanStatements(s.catchBody(), caught, outer, recursiveBinding, captures);
                scanStatements(s.finallyBody(), blockLocals, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.SelectStmt s) {
                for (Ast.SelectArm arm : s.arms()) {
                    Set<String> armLocals = new HashSet<>(blockLocals);
                    if (arm.operation() != Ast.ChannelOperation.DEFAULT) {
                        scanExpr(
                                arm.channel(),
                                blockLocals,
                                outer,
                                recursiveBinding,
                                captures,
                                false);
                    }
                    if (arm.operation() == Ast.ChannelOperation.WRITE) {
                        scanExpr(
                                arm.value(),
                                blockLocals,
                                outer,
                                recursiveBinding,
                                captures,
                                false);
                    }
                    if (arm.bindingName() != null) {
                        armLocals.add(arm.bindingName());
                    }
                    scanStatements(
                            arm.body(),
                            armLocals,
                            outer,
                            recursiveBinding,
                            captures);
                }
            } else if (stmt instanceof Ast.ForOfDestructureStmt s) {
                scanExpr(s.iterable(), blockLocals, outer, recursiveBinding, captures, false);
                Set<String> loop = new HashSet<>(blockLocals);
                for (Ast.DestructureBinding binding : s.bindings()) {
                    if (!binding.isDiscard()) loop.add(binding.name());
                }
                scanStatements(s.body(), loop, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.ForOfStmt s) {
                scanExpr(s.iterable(), blockLocals, outer, recursiveBinding, captures, false);
                Set<String> loop = new HashSet<>(blockLocals);
                loop.add(s.bindingName());
                scanStatements(s.body(), loop, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.ForStmt s) {
                // A classic for-loop initializer may declare a loop-local
                // binding. Its initializer executes in the enclosing scope and
                // can therefore capture/move an outer Task value, while the
                // declared name itself shadows any outer binding for the
                // condition, update and body.
                Set<String> loop = new HashSet<>(blockLocals);
                if (s.initializer() instanceof Ast.BindingStmt binding) {
                    Set<String> initializerLocals = blockLocals;
                    if (binding.initializer() instanceof Ast.LambdaExpr) {
                        initializerLocals = new HashSet<>(blockLocals);
                        initializerLocals.add(binding.name());
                    }
                    scanExpr(
                            binding.initializer(),
                            initializerLocals,
                            outer,
                            recursiveBinding,
                            captures,
                            false);
                    loop.add(binding.name());
                } else if (s.initializer() instanceof Ast.ExprStmt e) {
                    scanExpr(
                            e.expression(),
                            blockLocals,
                            outer,
                            recursiveBinding,
                            captures,
                            false);
                }
                if (s.condition() != null) {
                    scanExpr(s.condition(), loop, outer, recursiveBinding, captures, false);
                }
                if (s.update() != null) {
                    scanExpr(s.update(), loop, outer, recursiveBinding, captures, false);
                }
                scanStatements(s.body(), loop, outer, recursiveBinding, captures);
            } else if (stmt instanceof Ast.DoWhileStmt s) {
                scanStatements(s.body(), blockLocals, outer, recursiveBinding, captures);
                scanExpr(s.condition(), blockLocals, outer, recursiveBinding, captures, false);
            } else if (stmt instanceof Ast.BreakStmt
                    || stmt instanceof Ast.ContinueStmt) {
                // No values referenced by loop-control statements.
            } else {
                throw error(E_UNSUPPORTED,
                        "unsupported Task capture statement '"
                                + stmt.getClass().getName()
                                + "'; capture analysis must fail closed");
            }
        }
    }

    private void scanExpr(Ast.Expr expr, Set<String> locals, Scope outer, String recursiveBinding, CaptureSet captures, boolean write) {
        if (expr == null || expr instanceof Ast.LiteralExpr) return;
        if (expr instanceof Ast.NameExpr name) {
            if (name.name().equals(recursiveBinding)) return;
            if (!locals.contains(name.name())) {
                VarState state = outer.lookup(name.name());
                if (state != null) {
                    requireNoLinePlanAlias(state, outer);
                    if (state.sourceRequestFuture) throw error(E_LIFETIME, "typed request: pending reply cannot escape its task");
                    captures.add(name.name(), state, write);
                }
            }
            return;
        }
        if (expr instanceof Ast.AssignExpr assignment) {
            scanExpr(assignment.target(), locals, outer, recursiveBinding, captures, true);
            scanExpr(assignment.value(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.TryExpr tried) {
            scanStatements(List.of(tried.attempt()), locals, outer, recursiveBinding, captures);
        } else if (expr instanceof Ast.MatchExpr match) {
            scanExpr(
                    match.subject(),
                    locals,
                    outer,
                    recursiveBinding,
                    captures,
                    false);
            for (Ast.MatchValueArm arm : match.arms()) {
                Set<String> armLocals = new HashSet<>(locals);
                collectPatternBindingNames(arm.pattern(), armLocals);
                if (arm.guard() != null) {
                    scanConditionExpr(
                            arm.guard(),
                            armLocals,
                            outer,
                            recursiveBinding,
                            captures);
                }
                scanStatementsInScope(
                        arm.prefixStatements(),
                        armLocals,
                        outer,
                        recursiveBinding,
                        captures);
                scanExpr(
                        arm.value(),
                        armLocals,
                        outer,
                        recursiveBinding,
                        captures,
                        false);
            }
        } else if (expr instanceof Ast.TypeTestExpr e) {
            scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.PatternTestExpr e) {
            scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.CaptureExpr e) {
            scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
            locals.add(e.name());
        } else if (expr instanceof Ast.CastExpr e) {
            scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.BinaryExpr e) {
            scanExpr(e.left(), locals, outer, recursiveBinding, captures, false);
            scanExpr(e.right(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.TrapExpr e) scanExpr(e.expression(), locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.UnaryExpr e) scanExpr(e.operand(), locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.ConditionalExpr e) {
            scanExpr(e.condition(), locals, outer, recursiveBinding, captures, false);
            scanExpr(e.whenTrue(), locals, outer, recursiveBinding, captures, false);
            scanExpr(e.whenFalse(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.RuntimeCallExpr e) {
            for (Ast.Expr arg : e.arguments()) {
                scanExpr(arg, locals, outer, recursiveBinding, captures, false);
                // rt take is ownership consumption, not mutation. A direct
                // free-name take must therefore force MOVE admission even for
                // otherwise-Copy values, without requiring a mutable binding.
                if (e.operation().equals("take")
                        && arg instanceof Ast.NameExpr name
                        && !name.name().equals(recursiveBinding)
                        && !locals.contains(name.name())) {
                    VarState state = outer.lookup(name.name());
                    if (state != null) {
                        captures.add(name.name(), state, false, true);
                    }
                }
            }
        } else if (expr instanceof Ast.CallExpr e) {
            // Original AST still has a bare name. A closure that invokes it
            // captures the same borrowed self as an explicit self.method().
            if (currentInstanceMethodOwner != null
                    && e.origin() == Ast.CallOrigin.DIRECT
                    && e.callee() instanceof Ast.NameExpr implicit
                    && !CallableSelector.reservedImplicitReceiverCallName(implicit.name())
                    && !locals.contains(implicit.name())
                    && outer.lookup(implicit.name()) == null
                    && hasMethodNamed(
                            currentInstanceMethodOwner, implicit.name(),
                            new LinkedHashSet<>())) {
                scanExpr(new Ast.NameExpr("self"),
                        locals, outer, recursiveBinding, captures, false);
            }
            scanExpr(e.callee(), locals, outer, recursiveBinding, captures, false);
            for (Ast.Expr arg : e.arguments()) scanExpr(arg, locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.SpreadExpr e) {
            scanExpr(e.expression(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.NamedArgExpr e) {
            scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.MemberExpr e) scanExpr(e.receiver(), locals, outer, recursiveBinding, captures, write);
        else if (expr instanceof Ast.IndexExpr e) {
            scanExpr(e.receiver(), locals, outer, recursiveBinding, captures, write);
            scanExpr(e.index(), locals, outer, recursiveBinding, captures, false);
        } else if (expr instanceof Ast.NewExpr e) for (Ast.Expr arg : e.arguments()) scanExpr(arg, locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.AwaitExpr e) scanExpr(e.expression(), locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.TaskExpr e) {
            scanStatements(e.body(), locals, outer, recursiveBinding, captures);
        }
        else if (expr instanceof Ast.ChannelOpExpr e) {
            scanExpr(e.channel(), locals, outer, recursiveBinding, captures, false);
            if (e.value() != null) {
                scanExpr(e.value(), locals, outer, recursiveBinding, captures, false);
            }
            // Callback-bearing writes keep their own future activation alive.
            // Nested deferred callbacks therefore contribute transitive captures.
            if (e.callback()) {
                scanStatements(e.callbackBody(), locals, outer, recursiveBinding, captures);
            }
        }
        else if (expr instanceof Ast.DynamicSelectExpr e) {
            scanExpr(e.cases(), locals, outer, recursiveBinding, captures, false);
        }
        else if (expr instanceof Ast.SelectExpr e) {
            scanStatements(List.of(e.asStatement()), locals, outer, recursiveBinding, captures);
        }
        else if (expr instanceof Ast.ComprehensionExpr comprehension) {
            Set<String> inner = new HashSet<>(locals);
            for (Ast.CompQualifier clause : comprehension.body().qualifiers()) {
                if (clause instanceof Ast.CompFor generator) {
                    scanExpr(generator.source(), inner, outer, recursiveBinding, captures, false);
                    inner.add(generator.binder());
                } else if (clause instanceof Ast.CompWhen guard) {
                    scanExpr(guard.predicate(), inner, outer, recursiveBinding, captures, false);
                }
            }
            scanExpr(comprehension.body().projection().value(), inner, outer, recursiveBinding, captures, false);
        }
        else if (expr instanceof Ast.ListExpr e) for (Ast.Expr item : e.elements()) scanExpr(item, locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.TupleExpr e) for (Ast.Expr item : e.elements()) scanExpr(item, locals, outer, recursiveBinding, captures, false);
        else if (expr instanceof Ast.ObjectExpr e) {
            for (Ast.ObjectField field : e.fields()) {
                scanExpr(field.value(), locals, outer, recursiveBinding, captures, false);
            }
        }
        else if (expr instanceof Ast.LambdaExpr lambda) {
            // A lexical nested closure can reference values that belong to an
            // activation outside the current lambda. Those are transitive
            // captures of the current closure: it must keep/move them alive so
            // the nested closure can subsequently capture them from its parent.
            //
            // Parameters and locals of the current lambda are deliberately kept
            // in nestedLocals so references such as |x| -> |y| -> x + y do not
            // become captures of the outer activation. An explicit nlex nested
            // lambda is a capture barrier and therefore contributes nothing.
            if (lambda.nonLexical()) return;
            Set<String> nestedLocals = new HashSet<>(locals);
            for (Ast.Param parameter : lambda.parameters()) {
                nestedLocals.add(parameter.name());
            }
            nestedLocals.add("arguments");
            if (lambda.expressionBody() != null) {
                scanExpr(
                        lambda.expressionBody(),
                        nestedLocals,
                        outer,
                        recursiveBinding,
                        captures,
                        false);
            } else {
                scanStatements(
                        lambda.blockBody(),
                        nestedLocals,
                        outer,
                        recursiveBinding,
                        captures);
            }
        } else {
            throw error(E_UNSUPPORTED,
                    "unsupported Task capture expression '"
                            + expr.getClass().getName()
                            + "'; capture analysis must fail closed");
        }
    }

    private void defineConditionAliases(Ast.Expr condition, Scope destination, Scope source) {
        if (condition instanceof Ast.TypeTestExpr test && test.binding() != null) {
            VarState original = test.value() instanceof Ast.NameExpr name ? source.lookup(name.name())
                    : test.value() instanceof Ast.CaptureExpr capture ? source.lookup(capture.name()) : null;
            defineRefinementAlias(test.binding(), test.targetType(), original, destination);
            return;
        }
        if (condition instanceof Ast.PatternTestExpr test) {
            VarState original = test.value() instanceof Ast.NameExpr name ? source.lookup(name.name())
                    : test.value() instanceof Ast.CaptureExpr capture ? source.lookup(capture.name()) : null;
            Ast.TypeRef type = original == null ? Ast.TypeRef.inferred() : original.type;
            definePatternAliases(test.pattern(), type, original, destination);
            keepInPlace(test.value(), source, destination);
            return;
        }
        if (condition instanceof Ast.BinaryExpr binary && binary.operator().equals("&&")) {
            defineConditionAliases(binary.left(), destination, source);
            defineConditionAliases(binary.right(), destination, source);
        }
    }

    /**
     * Names that a pattern reads out of a field or an element. The value stays
     * there, so the body may not give it away. If this function owns everything
     * around the field it may, and then the whole owner is used up.
     */
    private void keepInPlace(Ast.Expr subject, Scope scope, Scope names) {
        if (!(subject instanceof Ast.MemberExpr) && !(subject instanceof Ast.IndexExpr)) return;
        List<VarState> parts = new ArrayList<>();
        for (VarState name : names.locals.values()) {
            if (name.aliasSource == null && name.kind == ValueKind.MOVE_ONLY && name.keptBy == null && name.partOf == null) {
                parts.add(name);
            }
        }
        if (parts.isEmpty()) return;
        Ast.Expr place = subject;
        boolean owned = true;
        while (owned && place instanceof Ast.MemberExpr member) {
            place = member.receiver();
            Ast.TypeRef holder = syntacticType(place, scope);
            // Shared<T> and other handles are copies: someone else can reach the value as well.
            owned = holder != null && !holder.inferArguments() && !holder.isBorrow() && kindOfType(holder) == ValueKind.MOVE_ONLY
                    && !holder.name().equals("Shared");
        }
        VarState owner = owned && place instanceof Ast.NameExpr named ? scope.lookup(named.name()) : null;
        if (owner != null) owner = ownershipRoot(owner);
        // A new object that no name holds has no other owner.
        boolean fresh = owned && (place instanceof Ast.CallExpr || place instanceof Ast.AwaitExpr);
        if (fresh) return;
        boolean usable = owner != null && owner.kind == ValueKind.MOVE_ONLY && owner.keptBy == null && !owner.type.isBorrow();
        for (VarState part : parts) {
            if (usable) {
                part.partOf = owner;
                part.siblings = parts;
            } else {
                part.keptBy = "the field or element that it was read from still holds it";
            }
        }
    }

    /** The variant that an expression names, unless a local binding has the first name of it. */
    private NominalEnumRegistry.Case freeVariant(Ast.Expr expression, Scope scope) {
        NominalEnumRegistry.Case variant = nominalEnums.enums().isEmpty() ? null : nominalEnums.caseOrNull(expression);
        return variant != null && scope.lookup(NominalEnumRegistry.rootName(expression)) == null ? variant : null;
    }

    /** The type of a new variant: the written type arguments, or what the fields say about them. */
    private ValueInfo variantValue(NominalEnumRegistry.Case variant, List<Ast.TypeRef> written, Ast.TypeRef payload) {
        NominalEnumRegistry.EnumType enumeration = nominalEnums.requireEnum(variant.owner());
        List<String> parameters = enumeration.parameterNames();
        List<Ast.TypeRef> ordered = enumeration.ordered(written);
        Map<String, Ast.TypeRef> bound = new HashMap<>();
        for (int i = 0; i < parameters.size(); i++) {
            if (!ordered.get(i).name().equals("$infer$")) bound.put(parameters.get(i), ordered.get(i));
        }
        if (variant.payload() != null && payload != null) {
            inferVariantArguments(variant.payload(), payload, Set.copyOf(parameters), bound, Set.copyOf(bound.keySet()));
        }
        Ast.TypeRef type = new Ast.TypeRef(variant.owner(), parameters.stream()
                .map(name -> bound.getOrDefault(name, Ast.TypeRef.inferred())).toList(), false);
        return new ValueInfo(type, kindOfType(type), null);
    }

    private Ast.TypeRef fieldTypes(Ast.ObjectExpr object, Scope scope) {
        LinkedHashMap<String, Ast.TypeRef> members = new LinkedHashMap<>();
        for (Ast.ObjectField field : object.fields()) members.put(field.name(), syntacticType(field.value(), scope));
        return Ast.TypeRef.readonlyRecordType(members);
    }

    private void inferVariantArguments(Ast.TypeRef pattern, Ast.TypeRef actual, Set<String> names,
                                       Map<String, Ast.TypeRef> bound, Set<String> fixed) {
        if (pattern.isClosedAggregateType() && actual.isClosedAggregateType()) {
            Map<String, Ast.TypeRef> given = actual.aggregateMembers();
            pattern.aggregateMembers().forEach((name, type) ->
                    inferGenericBindings(type, given.get(name), names, bound, fixed));
        } else {
            inferGenericBindings(pattern, actual, names, bound, fixed);
        }
    }

    /**
     * A variant owns its fields (atto-spec, enums own their fields), so an owner
     * that stays with the caller has to be given up in writing. In a returned
     * expression the frame ends, and a plain name already means that.
     */
    private ValueInfo checkVariant(Ast.CallExpr call, NominalEnumRegistry.Case variant, Scope scope) {
        int expected = variant.payload() == null ? 0 : 1;
        if (call.arguments().size() != expected
                || call.arguments().stream().anyMatch(argument -> argument instanceof Ast.SpreadExpr)) {
            throw error(E_TYPE, "invalid nominal enum constructor " + variant.qualifiedName());
        }
        if (expected == 0) return variantValue(variant, call.typeArguments(), null);
        Ast.Expr argument = call.arguments().getFirst();
        if (argument instanceof Ast.ObjectExpr fields) {
            for (Ast.ObjectField field : fields.fields()) {
                requireGivenUp(field.value(), variant.qualifiedName() + " keeps '" + field.name() + "'", scope);
            }
        } else {
            requireGivenUp(argument, variant.qualifiedName() + " keeps its value", scope);
        }
        ValueInfo payload = checkExpr(argument, scope, true);
        if (isBorrowValue(payload) || containsBorrowType(payload.type) || containsMutexGuardType(payload.type)) {
            throw error(E_LIFETIME, variant.qualifiedName() + " owns its fields and cannot store a borrow or a guard");
        }
        return variantValue(variant, call.typeArguments(), payload.type);
    }

    private IllegalArgumentException lentField(VarState field, String name) {
        return error(E_BORROW, "cannot take '" + name + "' from a match that only reads '"
                + field.borrowSource.debugName + "'; write `match take!`");
    }

    /** The type parameters that one generic callable copies a value of, and the calls that fill them. */
    private final Map<List<Ast.Param>, Set<String>> copiedParameters = new IdentityHashMap<>();
    private final List<GenericCall> genericCalls = new ArrayList<>();
    private record GenericCall(List<Ast.Param> caller, List<String> callerGenerics, List<Ast.Param> callee,
                               Map<String, Ast.TypeRef> bindings) { }

    private List<String> currentGenerics() {
        return currentParkingCallable instanceof Ast.FunctionDecl fn ? fn.genericParameters()
                : currentParkingCallable instanceof Ast.MethodDecl method ? method.genericParameters() : List.of();
    }

    private List<Ast.Param> currentParameters() {
        return currentParkingCallable instanceof Ast.FunctionDecl fn ? fn.parameters()
                : currentParkingCallable instanceof Ast.MethodDecl method ? method.parameters() : null;
    }

    /**
     * A lent {@code T} may leave a match when T is a Copy type. That is known
     * only where the callable is used, so every call is checked at the end.
     */
    private boolean requireCopyableCopies(Ast.TypeRef type) {
        Set<String> named = new HashSet<>();
        if (!copyWith(type, currentGenerics(), named) || named.isEmpty()) return false;
        copiedParameters.computeIfAbsent(currentParameters(), each -> new LinkedHashSet<>()).addAll(named);
        return true;
    }

    /** Whether {@code type} is Copy once each of {@code generics} is, and which of them it names. */
    private boolean copyWith(Ast.TypeRef type, List<String> generics, Set<String> named) {
        Map<String, Ast.TypeRef> copies = new HashMap<>();
        for (String name : generics) {
            copies.put(name, Ast.TypeRef.simple("int"));
            if (GenericCallArguments.containsUnresolvedAstGeneric(type, Set.of(name))) named.add(name);
        }
        return isCopyType(substituteType(type, copies));
    }

    private void requireCopiedArguments() {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (GenericCall call : genericCalls) {
                for (String parameter : Set.copyOf(copiedParameters.getOrDefault(call.callee, Set.of()))) {
                    Ast.TypeRef argument = call.bindings.get(parameter);
                    if (argument == null || argument.name().equals("$infer$") || isCopyType(argument)) continue;
                    Set<String> named = new HashSet<>();
                    if (!copyWith(argument, call.callerGenerics, named) || named.isEmpty()) {
                        throw error(E_COPY_FORBIDDEN, "this call needs a Copy type for '" + parameter
                                + "', because the callee copies a field out of an enum that it only reads; "
                                + argument + " is an owner");
                    }
                    changed |= copiedParameters.computeIfAbsent(call.caller, each -> new LinkedHashSet<>()).addAll(named);
                }
            }
        }
    }

    private void requireGivenUp(Ast.Expr value, String why, Scope scope) {
        if (!lendsPlace(value) || freeVariant(value, scope) != null
                || selectedFunction(value, scope, true) != null
                || value instanceof Ast.NameExpr none && none.name().equals("None") && scope.lookup("None") == null) return;
        if (value instanceof Ast.NameExpr && returnedValues.containsKey(value)) return;
        ValueInfo lent = checkExpr(value, scope, false);
        if (lent.kind == ValueKind.COPY || isCopyType(lent.type)) return;
        throw error(E_OWNERSHIP, why + ", so the value must be given up with take! or copied with copy!");
    }

    /** The names that a return gives up: they stand where the returned value is built. */
    private final Map<Ast.Expr, Boolean> returnedValues = new IdentityHashMap<>();

    private void markReturned(Ast.Expr value) {
        switch (value) {
            case Ast.NameExpr name -> returnedValues.put(name, true);
            case Ast.ConditionalExpr choice -> {
                markReturned(choice.whenTrue());
                markReturned(choice.whenFalse());
            }
            case Ast.MatchExpr match -> match.arms().forEach(arm -> markReturned(arm.value()));
            case Ast.TryExpr tried -> tried.results().forEach(result -> markReturned(result.expression()));
            case Ast.CallExpr call when nominalEnums.caseOrNull(call.callee()) != null ->
                    call.arguments().forEach(this::markReturned);
            case Ast.ObjectExpr fields -> fields.fields().forEach(field -> markReturned(field.value()));
            case null, default -> { }
        }
    }

    private boolean isEnum(Ast.TypeRef type) {
        Ast.TypeRef target = type == null ? null : type.isBorrow() ? type.borrowedTarget() : type;
        return target != null && nominalEnums.enums().containsKey(target.name());
    }

    /** The owner that a match on a name or a field reads from, or null if the match owns its subject. */
    private VarState matchedOwner(Ast.Expr subject, Ast.TypeRef type, Scope scope) {
        if (subject instanceof Ast.NameExpr name) return scope.lookup(name.name());
        return (isEnum(type) || lendsToArms(type)) && (subject instanceof Ast.MemberExpr || subject instanceof Ast.IndexExpr)
                && freeVariant(subject, scope) == null
                && projectionBase(subject) instanceof Ast.NameExpr base ? scope.lookup(base.name()) : null;
    }

    /**
     * The place that an arm reads from, which nothing may replace or move until
     * the arm ends, or the array that a loop runs over ({@code walked} names its owner). {@code writing} is that
     * owner if the loop lends each element for writing.
     */
    private record LentPlace(VarState root, String path, String walked, VarState writing) { }
    private final List<LentPlace> lentPlaces = new ArrayList<>();
    /** The fields that the guard of a taking match reads. A later arm may still need them. */
    private Set<VarState> guardedFields = Set.of();

    private static String placePath(Ast.Expr place) {
        return place instanceof Ast.MemberExpr member ? placePath(member.receiver()) + "." + member.member()
                : place instanceof Ast.IndexExpr indexed ? placePath(indexed.receiver()) : "";
    }

    private void requireNotLent(VarState root, String path, String action) {
        for (LentPlace lent : lentPlaces) {
            if (lent.root == root && ((lent.path + ".").startsWith(path + ".") || (path + ".").startsWith(lent.path + "."))) {
                if (lent.walked != null) throw error(E_BORROW, "cannot " + action + " '" + lent.walked + path
                        + "' while a loop runs over '" + lent.walked + lent.path + "'");
                throw error(E_BORROW, "cannot " + action + " '" + root.debugName + path
                        + "' while a match reads its fields; use `match take!` to take them");
            }
        }
    }

    /** The receivers of places, which are read as a part of the whole place. */
    private final Set<Ast.Expr> placeParts = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    /** In a loop that lends each element for writing, the array is read only through the element. */
    private void requireNotWalkedForWriting(Ast.Expr place, Scope scope) {
        if (lentPlaces.isEmpty()) return;
        if (place instanceof Ast.MemberExpr member) placeParts.add(member.receiver());
        if (place instanceof Ast.IndexExpr indexed) placeParts.add(indexed.receiver());
        if (placeParts.contains(place) || !(projectionBase(place) instanceof Ast.NameExpr base)) return;
        VarState state = scope.lookup(base.name());
        String path = placePath(place);
        for (LentPlace lent : lentPlaces) {
            if (state != null && lent.writing == state
                    && ((lent.path + ".").startsWith(path + ".") || (path + ".").startsWith(lent.path + "."))) {
                throw error(E_BORROW, "cannot read '" + base.name()
                        + (path.length() > lent.path.length() ? lent.path : path) + "' while a loop lends the elements of '"
                        + lent.walked + lent.path + "' for writing");
            }
        }
    }

    private void requirePlaceNotLent(Ast.Expr place, Scope scope, String action) {
        if (lentPlaces.isEmpty() || !(projectionBase(place) instanceof Ast.NameExpr base)) return;
        VarState state = scope.lookup(base.name());
        if (state != null) requireNotLent(ownershipRoot(state), placePath(place), action);
    }

    /** The `take!` of every `match take! place`. */
    private final Set<Ast.Expr> takenSubjects = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    private static boolean isTake(Ast.Expr subject) {
        return subject instanceof Ast.RuntimeCallExpr taken && taken.operation().equals("take");
    }

    /**
     * {@code take! a.b.c}: the value leaves the object that holds it. Nothing in
     * {@code a.b} can be used after that, until {@code a.b} gets a new value; the other
     * fields of {@code a} can. Null if {@code a} is not a local object that this function
     * owns, or if the field is not known to hold an owned value.
     */
    private ValueInfo takeField(Ast.MemberExpr field, Scope scope, boolean matched) {
        if (!(projectionBase(field) instanceof Ast.NameExpr base) || base.name().equals("self")) return null;
        VarState owner = scope.lookup(base.name());
        if (owner == null || owner.kind != ValueKind.MOVE_ONLY || owner.lentField
                || ownershipRoot(owner) != owner) return null;
        Ast.MemberExpr first = field;
        for (Ast.Expr place = field; place instanceof Ast.MemberExpr part; place = part.receiver()) {
            Ast.ClassDecl holder = classOfReceiver(part.receiver(), scope);
            Ast.TypeRef type = holder == null ? null : syntacticType(part.receiver(), scope);
            if (holder == null || holder.actorKind() != Ast.ActorKind.NONE || TypeChecker.isPreludeClass(holder)
                    || type == null || type.isBorrow() || kindOfType(type) != ValueKind.MOVE_ONLY) return null;
            first = part;
        }
        ValueInfo value = checkExpr(field, scope, false);
        if (value.type == null || value.type.isBorrow() || isCopyType(value.type)) return null;
        boolean variant = matched && (isEnum(value.type) || isSum(value.type));
        if (!variant && (value.kind != ValueKind.MOVE_ONLY || value.type.name().equals("$infer$") || isBorrowValue(value)
                || containsBorrowType(value.type) || containsMutexGuardType(value.type))) return null;
        boolean separate = (owner.origin == Origin.LOCAL || owner.origin == Origin.PARAM) && owner.aggregateSources.isEmpty();
        if (!separate && !variant) return null;
        move(owner, base.name(), separate ? Set.of(first.member()) : ALL);
        return new ValueInfo(value.type, ValueKind.MOVE_ONLY, null);
    }

    /** Opens an arm. True if it reads fields out of a value that stays with its owner. */
    private boolean openArm(Ast.Pattern pattern, Ast.Expr subject, Ast.TypeRef type, VarState source, Scope arm) {
        Ast.TypeRef matched = type != null && type.isBorrow() ? type.borrowedTarget() : type;
        boolean lends = source != null && !isCopyType(matched) && (isEnum(type) || source.lentField
                || isSum(matched) && ownershipRoot(source).kind == ValueKind.IMM_BORROW || lendsToArms(matched));
        definePatternAliases(pattern, lends ? matched : type, source, arm);
        if (!lends) {
            keepInPlace(subject, arm.parent, arm);
            return false;
        }
        VarState owner = source.lentField ? source.borrowSource : ownershipRoot(source);
        // The function can wait in an arm that reads its own local: the local waits with it,
        // and nothing can change or take it before the arm ends.
        boolean ownLocal = !source.lentField && owner.kind == ValueKind.MOVE_ONLY
                && owner.keptBy == null && owner.origin != Origin.CAPTURE;
        boolean reads = false;
        for (VarState field : arm.locals.values()) {
            if (field.aliasSource == null) continue;
            // This checker does not know every type, and a value of an unknown type may be
            // a copy, such as the text that a host function returns. So it can be taken.
            if (!isEnum(type) && (field.type == null || field.type.name().equals("$infer$")) && owner.kind != ValueKind.IMM_BORROW) continue;
            reads = true;
            field.lentField = true;
            field.aliasSource = null;
            field.borrowSource = owner;
            field.type = loanType(field.type, false);
            field.kind = ValueKind.IMM_BORROW;
            // It is a part of what the caller lent until this call ends.
            field.lentAcrossWaits = owner.lentAcrossWaits;
            field.waitsInLambda = ownLocal ? lambdaBodyDepth : source.waitsInLambda;
        }
        // A scalar or an ActorRef was copied out, so the arm no longer needs the value.
        if (reads) lentPlaces.add(new LentPlace(ownershipRoot(source), placePath(subject), null, null));
        return reads;
    }

    private void checkGuard(Ast.Expr guard, Scope arm) {
        Set<VarState> previous = guardedFields;
        guardedFields = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        guardedFields.addAll(previous);
        for (VarState field : arm.locals.values()) if (field.aliasSource == null) guardedFields.add(field);
        try {
            checkExpr(guard, arm, false);
        } finally {
            guardedFields = previous;
        }
    }

    private void definePatternAliases(Ast.Pattern pattern, Ast.TypeRef subjectType, VarState source, Scope destination) {
        if (pattern instanceof Ast.SequencePattern sequence) {
            if (subjectType == null || !subjectType.name().equals("Bytes")
                    || !subjectType.arguments().isEmpty() || subjectType.inferArguments()) {
                throw error(E_UNSUPPORTED, "byte/bit match patterns require checked Bytes ownership");
            }
            for (Ast.SequenceElement element : sequence.elements()) {
                if (element.binding() != null && !element.binding().equals("_")) {
                    defineRefinementAlias(element.binding(),
                            Ast.TypeRef.simple(sequence.unit() == Ast.SequenceUnit.BYTE ? "int" : "bool"),
                            null, destination);
                }
            }
            if (sequence.tail() != null && !sequence.tail().equals("_")) {
                throw error(E_UNSUPPORTED, "named byte/bit tail requires checked loan and guard-failure cleanup");
            }
            return;
        }
        if (pattern instanceof Ast.BindingPattern binding) {
            defineRefinementAlias(binding.name(), subjectType, source, destination);
            return;
        }
        if (pattern instanceof Ast.TypePattern typed && typed.binding() != null && !typed.type().isComplement()
                && isEnum(subjectType)) {
            // `on One as r` names a variant, and r is its fields.
            NominalEnumRegistry.Case variant = nominalEnums.patternCase(typed.type().name(),
                    subjectType.isBorrow() ? subjectType.borrowedTarget().name() : subjectType.name());
            if (variant != null && variant.payload() != null) {
                definePatternAliases(new Ast.ConstructorPattern(variant.qualifiedName(),
                        List.of(new Ast.BindingPattern(typed.binding()))), subjectType, source, destination);
                return;
            }
        }
        if (pattern instanceof Ast.TypePattern typed) {
            if (typed.binding() != null) {
                // A negative predicate rules out a type but must never grant
                // the capabilities of the excluded positive type.
                Ast.TypeRef bindingType = typed.type().isComplement()
                        ? subjectType : typed.type();
                defineRefinementAlias(typed.binding(), bindingType, source, destination);
            }
            return;
        }
        if (pattern instanceof Ast.StructuralPattern structural) {
            if (structural.binding() != null) {
                defineRefinementAlias(structural.binding(), structural.target(), source, destination);
            }
            return;
        }
        if (pattern instanceof Ast.RecordPattern fields) {
            defineFieldAliases(fields, subjectType, source, destination, false);
            return;
        }
        if (pattern instanceof Ast.TuplePattern tuple) {
            List<Ast.TypeRef> elementTypes =
                    subjectType != null && subjectType.isTupleType()
                            ? subjectType.arguments()
                            : List.of();
            for (int i = 0; i < tuple.elements().size(); i++) {
                Ast.TypeRef elementType =
                        i < elementTypes.size()
                                ? elementTypes.get(i)
                                : Ast.TypeRef.inferred();
                definePatternAliases(
                        tuple.elements().get(i),
                        elementType,
                        source,
                        destination);
            }
            return;
        }
        if (pattern instanceof Ast.ConstructorPattern constructor) {
            List<Ast.TypeRef> argTypes = constructorPatternTypes(constructor.constructor(), subjectType);
            if (isEnum(subjectType) && constructor.arguments().size() == 1 && argTypes.size() == 1
                    && argTypes.getFirst().isClosedAggregateType()) {
                Ast.Pattern inner = constructor.arguments().getFirst();
                if (inner instanceof Ast.RecordPattern fields) {
                    defineFieldAliases(fields, argTypes.getFirst(), source, destination, true);
                    return;
                }
                if (inner instanceof Ast.BindingPattern whole && source == null && !isCopyType(argTypes.getFirst())) {
                    throw error(E_BORROW, "`as " + whole.name()
                            + "` reads a value that is lent, and this match takes it; name the fields instead");
                }
            }
            for (int i = 0; i < constructor.arguments().size(); i++) {
                Ast.TypeRef argType = i < argTypes.size() ? argTypes.get(i) : Ast.TypeRef.inferred();
                definePatternAliases(
                        constructor.arguments().get(i),
                        argType,
                        isCopyType(argType) ? null : source,
                        destination);
            }
        }
    }

    /** @param ofVariant the fields belong to a variant, which owns them, so any type can be read or taken */
    private void defineFieldAliases(Ast.RecordPattern fields, Ast.TypeRef subjectType, VarState source,
                                    Scope destination, boolean ofVariant) {
        if (subjectType == null || !subjectType.isClosedAggregateType()) {
            throw error(E_UNSUPPORTED, "record field pattern requires a closed checked value");
        }
        java.util.Map<String, Ast.TypeRef> members = subjectType.aggregateMembers();
        for (Ast.RecordFieldPattern field : fields.fields()) {
            Ast.TypeRef type = members.get(field.name());
            if (ofVariant && type != null) {
                definePatternAliases(field.value(), type, isCopyType(type) ? null : source, destination);
                continue;
            }
            // An ActorRef is a handle: a copy of it does not own the actor either.
            if (type == null || type.inferArguments()
                    || !isVerifiedActorReference(type) && !nominalEnums.enums().containsKey(type.name())
                            && (!type.arguments().isEmpty()
                            || !java.util.Set.of("int", "bool", "Bool", "string", "String", "Symbol", "float")
                                    .contains(type.name()))
                    || kindOfType(type) != ValueKind.COPY) {
                throw error(E_BORROW, "record field pattern cannot capture a borrowed, "
                        + "hidden or move-only value: " + field.name());
            }
            // A copied scalar has independent ownership, not a loan to the
            // matched struct or to any actor memory slice.
            definePatternAliases(field.value(), type, null, destination);
        }
    }

    private List<Ast.TypeRef> constructorPatternTypes(String constructor, Ast.TypeRef subjectType) {
        if (subjectType == null) return List.of();
        NominalEnumRegistry.Case enumCase = nominalEnums.patternCase(constructor,
                subjectType.isBorrow() ? subjectType.borrowedTarget().name() : subjectType.name());
        if (enumCase != null) {
            Ast.TypeRef domain =
                    subjectType.isBorrow()
                            ? subjectType.borrowedTarget()
                            : subjectType;
            if (!isOfEnum(domain, enumCase.owner())) {
                throw error(E_ARITY, 
                        "enum case " + enumCase.qualifiedName()
                                + " does not belong to match subject "
                                + domain.name());
            }
            return enumCase.payload() == null
                    ? List.of()
                    : List.of(nominalEnums.requireEnum(enumCase.owner()).payload(enumCase, domain.arguments()));
        }
        if (constructor.equals("Some") && subjectType.name().equals("Option") && subjectType.arguments().size() == 1) {
            return List.of(subjectType.arguments().getFirst());
        }
        if (constructor.equals("Ok") && subjectType.name().equals("Result") && subjectType.arguments().size() == 2) {
            return List.of(subjectType.arguments().get(0));
        }
        if (constructor.equals("Err") && subjectType.name().equals("Result") && subjectType.arguments().size() == 2) {
            return List.of(subjectType.arguments().get(1));
        }
        if ((constructor.equals("Full") || constructor.equals("Closed"))
                && isTryWriteResult(subjectType)) {
            return List.of(subjectType.arguments().getFirst());
        }
        return List.of();
    }

    /** The inferred type of a local may also be one case of the enum, or a union of its cases. */
    private boolean isOfEnum(Ast.TypeRef type, String enumName) {
        if (type.isUnion()) {
            return !type.arguments().isEmpty()
                    && type.arguments().stream().allMatch(each -> isOfEnum(each, enumName));
        }
        NominalEnumRegistry.Case made = nominalEnums.caseOrNull(type.name());
        return !type.isBorrow()
                && (made == null ? type.name() : made.owner()).equals(enumName);
    }

    /** `trap!` gives a Result. One layer of Option goes away if the type checker said so. */
    private static Ast.TypeRef trappedType(Ast.TrapExpr trapped, Ast.TypeRef inner) {
        Ast.TypeRef value = inner, error = Ast.TypeRef.simple("Error");
        if (inner.name().equals("Result") && inner.arguments().size() == 2) {
            value = inner.arguments().get(0);
            // Any other error type is joined with Error, and this checker needs no name for that.
            error = Set.of("Error", "Any", "Object").contains(inner.arguments().get(1).name())
                    ? inner.arguments().get(1) : Ast.TypeRef.inferred();
        }
        if (trapped.option() == Ast.TrapOption.REMOVE && value.name().equals("Option") && value.arguments().size() == 1)
            value = value.arguments().getFirst();
        return new Ast.TypeRef("Result", List.of(value, error), false);
    }

    private static boolean isTryWriteResult(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && type.name().equals("TryWriteResult")
                && type.arguments().size() == 1;
    }

    private void defineRefinementAlias(String name, Ast.TypeRef narrowedType, VarState source, Scope destination) {
        Ast.TypeRef capabilitySafeType = source == null
                ? narrowedType
                : overlayReadonlyCapabilities(source.type, narrowedType);
        ValueKind kind = source == null ? kindOfType(capabilitySafeType) : source.kind;
        VarState alias = new VarState(capabilitySafeType, false, kind, Origin.LOCAL);
        alias.aliasSource = source == null ? null : ownershipRoot(source);
        destination.define(name, alias);
    }

    /**
     * Preserve value capabilities while narrowing a refinement alias.
     *
     * <p>Type tests and typed match patterns may narrow structural shape, but
     * they must never upgrade a readonly struct-infer value (including nested
     * record members) into a mutable record shape. This mirrors the TypeChecker
     * overlay so standalone ownership analysis fails closed as well.
     */
    private Ast.TypeRef overlayReadonlyCapabilities(Ast.TypeRef source, Ast.TypeRef target) {
        if (source == null || target == null) return target;

        if (target.isBorrow()) {
            Ast.TypeRef sourceTarget = source.isBorrow() ? source.borrowedTarget() : source;
            return Ast.TypeRef.borrowed(
                    overlayReadonlyCapabilities(sourceTarget, target.borrowedTarget()),
                    target.mutableBorrow());
        }
        if (source.isBorrow()) {
            return overlayReadonlyCapabilities(source.borrowedTarget(), target);
        }

        if (source.isClosedAggregateType() && target.isClosedAggregateType()) {
            if (source.isStructType() != target.isStructType()) return target;
            Map<String, Ast.TypeRef> sourceMembers = source.aggregateMembers();
            Map<String, Ast.TypeRef> members = new LinkedHashMap<>();
            for (Map.Entry<String, Ast.TypeRef> entry : target.aggregateMembers().entrySet()) {
                Ast.TypeRef sourceMember = sourceMembers.get(entry.getKey());
                members.put(
                        entry.getKey(),
                        sourceMember == null
                                ? entry.getValue()
                                : overlayReadonlyCapabilities(sourceMember, entry.getValue()));
            }
            if (target.isStructType()) return Ast.TypeRef.structType(members);
            return source.isReadonlyRecordType() || target.isReadonlyRecordType()
                    ? Ast.TypeRef.readonlyRecordType(members)
                    : Ast.TypeRef.recordType(members);
        }

        if (source.isTupleType()
                && target.isTupleType()
                && source.arguments().size() == target.arguments().size()) {
            List<Ast.TypeRef> elements = new ArrayList<>(target.arguments().size());
            for (int i = 0; i < target.arguments().size(); i++) {
                elements.add(overlayReadonlyCapabilities(
                        source.arguments().get(i), target.arguments().get(i)));
            }
            return Ast.TypeRef.tupleType(elements);
        }

        if (source.name().equals(target.name())
                && source.arguments().size() == target.arguments().size()
                && !target.arguments().isEmpty()) {
            List<Ast.TypeRef> arguments = new ArrayList<>(target.arguments().size());
            for (int i = 0; i < target.arguments().size(); i++) {
                arguments.add(overlayReadonlyCapabilities(
                        source.arguments().get(i), target.arguments().get(i)));
            }
            return new Ast.TypeRef(target.name(), arguments, target.inferArguments());
        }

        return target;
    }

    /**
     * Mirror TypeChecker.typeOfCondition lexical refinement flow: bindings
     * introduced by the left operand of && are visible while scanning the
     * right operand. Without this, a same-named parent binding can be falsely
     * classified as a Task capture and moved at submission.
     */
    private void scanConditionExpr(
            Ast.Expr condition,
            Set<String> locals,
            Scope outer,
            String recursiveBinding,
            CaptureSet captures) {
        if (condition instanceof Ast.BinaryExpr binary
                && binary.operator().equals("&&")) {
            scanConditionExpr(
                    binary.left(),
                    locals,
                    outer,
                    recursiveBinding,
                    captures);
            Set<String> rightLocals = new HashSet<>(locals);
            collectConditionBindingNames(binary.left(), rightLocals);
            scanConditionExpr(
                    binary.right(),
                    rightLocals,
                    outer,
                    recursiveBinding,
                    captures);
            return;
        }
        scanExpr(
                condition,
                locals,
                outer,
                recursiveBinding,
                captures,
                false);
    }

    private void collectConditionBindingNames(Ast.Expr condition, Set<String> names) {
        if (condition instanceof Ast.TypeTestExpr test && test.binding() != null) names.add(test.binding());
        else if (condition instanceof Ast.PatternTestExpr test) collectPatternBindingNames(test.pattern(), names);
        else if (condition instanceof Ast.BinaryExpr binary && binary.operator().equals("&&")) {
            collectConditionBindingNames(binary.left(), names);
            collectConditionBindingNames(binary.right(), names);
        }
    }

    private void collectPatternBindingNames(Ast.Pattern pattern, Set<String> names) {
        if (pattern instanceof Ast.BindingPattern binding) names.add(binding.name());
        else if (pattern instanceof Ast.SequencePattern sequence) {
            for (Ast.SequenceElement element : sequence.elements()) {
                if (element.binding() != null && !element.binding().equals("_"))
                    names.add(element.binding());
            }
            if (sequence.tail() != null && !sequence.tail().equals("_"))
                names.add(sequence.tail());
        }
        else if (pattern instanceof Ast.TypePattern typed && typed.binding() != null) names.add(typed.binding());
        else if (pattern instanceof Ast.StructuralPattern structural && structural.binding() != null) {
            names.add(structural.binding());
        } else if (pattern instanceof Ast.RecordPattern fields) {
            for (Ast.RecordFieldPattern field : fields.fields()) collectPatternBindingNames(field.value(), names);
        } else if (pattern instanceof Ast.TuplePattern tuple) {
            for (Ast.Pattern nested : tuple.elements()) collectPatternBindingNames(nested, names);
        } else if (pattern instanceof Ast.ConstructorPattern constructor) {
            for (Ast.Pattern nested : constructor.arguments()) collectPatternBindingNames(nested, names);
        }
    }

    private Ast.ClassDecl classNamespaceOf(Ast.Expr expr, Scope scope) {
        if (expr instanceof Ast.NameExpr name) {
            if (scope.lookup(name.name()) != null) return null;
            return findClass(name.name());
        }
        if (expr instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr namespace
                && scope.lookup(namespace.name()) == null) {
            return findClass(namespace.name() + "." + member.member());
        }
        return null;
    }

    /** Byte strings also come from an element read or from another byte method. */
    private boolean isBytesReceiver(Ast.Expr receiver, Ast.TypeRef known, Scope scope) {
        if (known != null && !known.name().equals("$infer$")) {
            return !known.isBorrow() && known.name().equals("Bytes") && known.arguments().isEmpty();
        }
        if (!(receiver instanceof Ast.CallExpr call) || !(call.callee() instanceof Ast.MemberExpr source)) return false;
        if (source.receiver() instanceof Ast.NameExpr name && name.name().equals("Bytes")
                && scope.lookup("Bytes") == null) {
            return java.util.Set.of("from_string", "from_list", "empty").contains(source.member());
        }
        Ast.TypeRef base = receiverType(source.receiver(), scope);
        if (base != null && source.member().equals("get") && base.arguments().size() == 1
                && java.util.Set.of("Array", "List").contains(base.name()) && findClass(base.name()) == null) {
            return base.arguments().getFirst().equals(Ast.TypeRef.simple("Bytes"));
        }
        return java.util.Set.of("slice", "concat", "copy").contains(source.member())
                && isBytesReceiver(source.receiver(), base, scope);
    }

    private Ast.TypeRef receiverType(Ast.Expr receiver, Scope scope) {
        Ast.TypeRef type = null;
        if (receiver instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            if (state != null) type = state.type;
        } else if (receiver instanceof Ast.CaptureExpr capture) {
            VarState state = scope.lookup(capture.name());
            type = state == null ? syntacticType(capture.value(), scope) : state.type;
        } else if (receiver instanceof Ast.NewExpr created) {
            type = created.type();
        } else if (receiver instanceof Ast.MemberExpr member) {
            Ast.TypeRef base = receiverType(member.receiver(), scope);
            if (base != null) {
                Ast.ClassDecl klass = findClass(base.name());
                if (klass != null) {
                    ResolvedField field = findFieldTarget(
                            klass, base, member.member(), new LinkedHashSet<>());
                    if (field != null) {
                        type = substituteType(ownershipFieldType(field.field()),
                                genericBindings(field.owner().genericParameters(),
                                        field.ownerType().arguments()));
                    }
                }
            }
        } else if (receiver instanceof Ast.IndexExpr indexed) {
            Ast.TypeRef base = receiverType(indexed.receiver(), scope);
            Object key = computedIndexConstant(indexed.index(), scope);
            if (base != null && key instanceof String fieldName) {
                Ast.ClassDecl klass = findClass(base.name());
                if (klass != null) {
                    ResolvedField field = findFieldTarget(
                            klass, base, fieldName, new LinkedHashSet<>());
                    if (field != null) {
                        type = substituteType(ownershipFieldType(field.field()),
                                genericBindings(field.owner().genericParameters(),
                                        field.ownerType().arguments()));
                    }
                }
            }
        }
        if (type == null) return null;
        if (type.isBorrow()) type = type.borrowedTarget();
        if (isMutexGuardType(type)) type = type.arguments().getFirst();
        return type;
    }

    /**
     * A direct take of the sole affine payload of a plain fixed record can
     * consume the entire local. No other slot needs a destructor or retains
     * independent ownership. The normal move ledger handles aliases, loan
     * conflicts, joins, loop edges and exceptional exits.
     */
    private ValueInfo takeSolePayload(Ast.MemberExpr member, Ast.ClassDecl owner,
                                      Ast.FieldDecl slot, Scope scope) {
        if (!(member.receiver() instanceof Ast.NameExpr name) || slot == null
                || slot.bindingKind() != Ast.BindingKind.VAL) return null;
        if (TypeChecker.isPreludeClass(owner)) return takePairValue(member, name, owner, slot, scope);
        if (owner.isAbstract()
                || owner.actorKind() != Ast.ActorKind.NONE || owner.constructor() != null
                || !owner.parents().isEmpty() || !owner.interfaces().isEmpty()
                || !owner.genericParameters().isEmpty() || !owner.methods().isEmpty()
                || !owner.annotations().isEmpty() || !owner.sealedStateFields().isEmpty()) return null;
        VarState binding = scope.lookup(name.name());
        if (binding == null || binding.origin != Origin.LOCAL || binding.kind != ValueKind.MOVE_ONLY
                || binding.rebindable || binding.borrowSource != null || binding.aliasSource != null
                || !binding.aggregateSources.isEmpty() || binding.type.isBorrow()
                || !binding.type.arguments().isEmpty() || hasLocalTypeAliasNamed(binding.type.name())) return null;
        for (var field : owner.fields()) {
            if (!field.annotations().isEmpty() || field.initializer() != null
                    || field.bindingKind() != Ast.BindingKind.VAL
                    || field.type() == null || containsBorrowType(field.type())
                    || containsMutexGuardType(field.type())
                    || field != slot && !isCopyType(field.type())) return null;
        }
        if (kindOfType(slot.type()) != ValueKind.MOVE_ONLY) return null;
        requireNoLinePlanAlias(binding, scope);
        ValueInfo payload = checkExpr(member, scope, false);
        if (payload.kind != ValueKind.MOVE_ONLY || isBorrowValue(payload)
                || !slot.type().equals(payload.type)) return null;
        move(binding, name.name());
        return new ValueInfo(payload.type, ValueKind.MOVE_ONLY, null);
    }

    /** `take! p.value` uses up an owned pair: its key is text, so the value is all that it owns. */
    private ValueInfo takePairValue(Ast.MemberExpr member, Ast.NameExpr name, Ast.ClassDecl owner,
                                    Ast.FieldDecl slot, Scope scope) {
        VarState binding = scope.lookup(name.name());
        if (owner.fields().size() != 2 || slot != owner.fields().getLast()
                || binding == null || binding.kind != ValueKind.MOVE_ONLY || binding.origin == Origin.CAPTURE
                || binding.borrowSource != null || binding.aliasSource != null
                || !binding.aggregateSources.isEmpty() || binding.type.isBorrow()) return null;
        if (binding.origin == Origin.PARAM && !binding.rebindable) {
            throw error(E_BORROW, "pair '" + name.name() + "' is lent to this function; declare it 'rebind' to take its value");
        }
        requireNoLinePlanAlias(binding, scope);
        ValueInfo payload = checkExpr(member, scope, false);
        if (isBorrowValue(payload) || containsBorrowType(payload.type)
                || containsMutexGuardType(payload.type)) return null;
        move(binding, name.name());
        return payload;
    }

    private Ast.ClassDecl classOfReceiver(Ast.Expr receiver, Scope scope) {
        Ast.TypeRef type = receiverType(receiver, scope);
        return type == null ? null : findClass(type.name());
    }

    private Map<String, Ast.TypeRef> genericBindings(List<String> names, List<Ast.TypeRef> arguments) {
        if (names.size() != arguments.size()) return Map.of();
        if (arguments.stream().noneMatch(Ast.TypeRef::isNamedParameter)) {
            // Preserve the ownership representation for ordinary positional types.
            Map<String, Ast.TypeRef> positional = new HashMap<>();
            for (int i = 0; i < names.size(); i++)
                positional.put(names.get(i), arguments.get(i));
            return positional;
        }
        // Do not let raw named wrappers silently bind to the wrong inherited
        // field/owner in a different source order from the type checker.
        GenericCallArguments.Bound bound =
                GenericCallArguments.bind(names, arguments, "owned nominal type");
        if (!bound.inferenceHoles().isEmpty()
                || bound.explicitTypes().size() != names.size()) {
            throw new IllegalArgumentException(
                    "owned nominal type requires concrete generic arguments");
        }
        return bound.explicitTypes();
    }

    private Ast.TypeRef substituteType(Ast.TypeRef type, Map<String, Ast.TypeRef> bindings) {
        if (type == null) return null;
        if (type.isBorrow()) {
            return Ast.TypeRef.borrowed(substituteType(type.borrowedTarget(), bindings), type.mutableBorrow());
        }
        Ast.TypeRef replacement = bindings.get(type.name());
        if (replacement != null && type.arguments().isEmpty() && !type.inferArguments()) return replacement;
        return new Ast.TypeRef(
                type.name(),
                type.arguments().stream().map(arg -> substituteType(arg, bindings)).toList(),
                type.inferArguments());
    }

    private Ast.TypeRef concreteParentType(Ast.TypeRef parentRef, Ast.ClassDecl child, Ast.TypeRef childType) {
        return substituteType(parentRef, genericBindings(child.genericParameters(), childType.arguments()));
    }

    /** How the labels of a construction match its constructor, or its fields without one; null without labels. */
    private CheckedCallPlan constructorBinding(Ast.NewExpr created) {
        if (!DirectNamedCallV1.hasNamed(created.arguments())) return null;
        Ast.ClassDecl klass = findClass(created.type().name());
        if (klass == null) throw DirectNamedCallV1.unsupported();
        return DirectNamedCallV1.accepted(klass.constructor() != null
                ? DirectNamedCallV1.names(klass.constructor().parameters())
                : effectiveFieldTargets(klass, created.type(), new LinkedHashSet<>()).stream()
                        .limit(created.arguments().size()).map(field -> field.field().name()).toList(),
                created.arguments());
    }

    private Ast.TypeRef inferConstructedType(Ast.NewExpr created, List<Ast.TypeRef> argumentTypes) {
        if (!created.type().inferArguments()) return created.type();
        Ast.ClassDecl klass = findClass(created.type().name());
        if (klass == null || klass.genericParameters().isEmpty()) return created.type();

        Ast.TypeRef patternType = new Ast.TypeRef(
                created.type().name(),
                klass.genericParameters().stream().map(Ast.TypeRef::simple).toList(),
                false);
        List<ResolvedField> fields = effectiveFieldTargets(klass, patternType, new LinkedHashSet<>());
        Map<String, Ast.TypeRef> bindings = new HashMap<>();
        Set<String> genericNames = Set.copyOf(klass.genericParameters());

        for (int i = 0; i < Math.min(argumentTypes.size(), fields.size()); i++) {
            ResolvedField target = fields.get(i);
            Ast.TypeRef fieldPattern = substituteType(
                    ownershipFieldType(target.field()),
                    genericBindings(target.owner().genericParameters(), target.ownerType().arguments()));
            inferGenericBindings(fieldPattern, argumentTypes.get(i), genericNames, bindings, Set.of());
        }

        List<Ast.TypeRef> inferred = new ArrayList<>(klass.genericParameters().size());
        for (String generic : klass.genericParameters()) {
            Ast.TypeRef bound = bindings.get(generic);
            if (bound == null || bound.name().equals("$infer$")) return created.type();
            inferred.add(bound);
        }
        return new Ast.TypeRef(created.type().name(), inferred, false);
    }

    private List<ResolvedField> effectiveFieldTargets(
            Ast.ClassDecl klass, Ast.TypeRef concreteType, Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) return List.of();
        LinkedHashMap<String, ResolvedField> fields = new LinkedHashMap<>();
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent == null) continue;
            Ast.TypeRef parentType = concreteParentType(parentRef, klass, concreteType);
            for (ResolvedField field : effectiveFieldTargets(parent, parentType, stack)) {
                fields.putIfAbsent(field.field().name(), field);
            }
        }
        for (Ast.FieldDecl field : klass.fields()) {
            fields.put(field.name(), new ResolvedField(klass, concreteType, field));
        }
        stack.remove(klass);
        return List.copyOf(fields.values());
    }

    private ResolvedField findFieldTarget(
            Ast.ClassDecl klass, Ast.TypeRef concreteType, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.FieldDecl field : klass.fields()) {
            if (field.name().equals(name)) {
                seen.remove(klass);
                return new ResolvedField(klass, concreteType, field);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent == null) continue;
            Ast.TypeRef parentType = concreteParentType(parentRef, klass, concreteType);
            ResolvedField found = findFieldTarget(parent, parentType, name, seen);
            if (found != null) {
                seen.remove(klass);
                return found;
            }
        }
        seen.remove(klass);
        return null;
    }

    private boolean hasStaticMethodNamed(
            Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return false;
        for (Ast.MethodDecl method : klass.methods()) {
            if (method.isStatic() && method.name().equals(name)) return true;
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent != null && hasStaticMethodNamed(parent, name, seen)) return true;
        }
        return false;
    }

    private Ast.MethodDecl findStaticMethod(
            Ast.ClassDecl klass, String name, int arity, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (method.isStatic() && method.name().equals(name) && method.parameters().size() == arity) {
                seen.remove(klass);
                return method;
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent == null) continue;
            Ast.MethodDecl found = findStaticMethod(parent, name, arity, seen);
            if (found != null) {
                seen.remove(klass);
                return found;
            }
        }
        seen.remove(klass);
        return null;
    }

    private ResolvedMethod findMethodTarget(
            Ast.ClassDecl klass, Ast.TypeRef concreteType, String name, int arity, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isStatic() && method.name().equals(name) && method.parameters().size() == arity) {
                seen.remove(klass);
                return new ResolvedMethod(klass, concreteType, method);
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent == null) continue;
            Ast.TypeRef parentType = concreteParentType(parentRef, klass, concreteType);
            ResolvedMethod found = findMethodTarget(parent, parentType, name, arity, seen);
            if (found != null) {
                seen.remove(klass);
                return found;
            }
        }
        seen.remove(klass);
        return null;
    }

    /**
     * Array.get preserves ownership of a non-Copy element. Its immediate
     * scalar field read can participate in an independent arithmetic Copy
     * result without reclassifying the element or its owning projections.
     */
    private Ast.TypeRef provenCollectionScalarProjection(Ast.MemberExpr member, Scope scope, int depth) {
        if (!(member.receiver() instanceof Ast.CallExpr call)
                || !(call.callee() instanceof Ast.MemberExpr getter) || !getter.member().equals("get")
                || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()
                || call.arguments().size() != 1) return null;
        // A stable collection place and scalar index were checked by
        // checkExpr; an arbitrary callable cannot mint this Copy witness.
        Ast.Expr collection = getter.receiver();
        if (!(collection instanceof Ast.NameExpr || collection instanceof Ast.MemberExpr)) return null;
        Ast.Expr index = call.arguments().getFirst();
        if (!(index instanceof Ast.LiteralExpr || index instanceof Ast.NameExpr || index instanceof Ast.MemberExpr)
                || !Ast.TypeRef.simple("int").equals(provenComputedCopyType(index, scope, depth + 1))) return null;
        Ast.TypeRef sequence = receiverType(collection, scope);
        if (sequence == null || !Set.of("Array", "List").contains(sequence.name())
                || sequence.arguments().size() != 1 || sequence.inferArguments()
                || findClass(sequence.name()) != null || hasLocalTypeAliasNamed(sequence.name())) return null;
        Ast.TypeRef element = sequence.arguments().getFirst();
        if (element.isBorrow() || element.inferArguments() || hasLocalTypeAliasNamed(element.name())) return null;
        Ast.ClassDecl klass = findClass(element.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE
                || hasCopyPolicy(klass.annotations(), "NoCopy")) return null;
        ResolvedField field = findFieldTarget(klass, element, member.member(), new LinkedHashSet<>());
        if (field == null || linkedClassLayouts.contains(klass) && field.field().visibility() != Ast.Visibility.PUBLIC
                || hasCopyPolicy(field.field().annotations(), "NoCopy")) return null;
        Ast.TypeRef type = substituteType(ownershipFieldType(field.field()),
                genericBindings(field.owner().genericParameters(), field.ownerType().arguments()));
        return isPrimitiveCopyType(type) && isCopyType(type) ? type : null;
    }

    // This deliberately small proof cannot turn an inferred placeholder or
    // an alias into a Copy witness. checkExpr already checks all live reads.
    private Ast.TypeRef provenComputedCopyType(Ast.Expr expr, Scope scope, int depth) {
        if (depth > 64) return null;
        if (expr instanceof Ast.LiteralExpr || expr instanceof Ast.NameExpr) {
            Ast.TypeRef type = syntacticType(expr, scope);
            return isPrimitiveCopyType(type) && isCopyType(type) ? type : null;
        }
        if (expr instanceof Ast.MemberExpr member) {
            Ast.TypeRef scalarProjection = provenCollectionScalarProjection(member, scope, depth);
            if (scalarProjection != null) return scalarProjection;
            Ast.TypeRef receiver = receiverType(member.receiver(), scope);
            if (receiver != null && member.member().equals("size")
                    && Set.of("Array", "List", "Vector", "Map").contains(receiver.name())
                    && findClass(receiver.name()) == null && !hasLocalTypeAliasNamed(receiver.name())) {
                return Ast.TypeRef.simple("int");
            }
            if (receiver == null && member.receiver() instanceof Ast.CallExpr call
                    && call.callee() instanceof Ast.MemberExpr get && get.member().equals("get")
                    && !call.typeArgumentsPresent() && call.arguments().size() == 1) {
                Ast.TypeRef collection = receiverType(get.receiver(), scope);
                if (collection != null && Set.of("Array", "List").contains(collection.name())
                        && findClass(collection.name()) == null && !hasLocalTypeAliasNamed(collection.name())
                        && collection.arguments().size() == 1) {
                    Ast.TypeRef item = collection.arguments().getFirst();
                    Ast.ClassDecl klass = findClass(item.name());
                    if (klass == null || item.isBorrow()) return null;
                    ResolvedField field = findFieldTarget(klass, item, member.member(), new LinkedHashSet<>());
                    if (field == null) return null;
                    Ast.TypeRef scalar = substituteType(ownershipFieldType(field.field()),
                            genericBindings(field.owner().genericParameters(), field.ownerType().arguments()));
                    return isPrimitiveCopyType(scalar) && isCopyType(scalar)
                            && findClass(scalar.name()) == null && !hasLocalTypeAliasNamed(scalar.name()) ? scalar : null;
                }
            }
            Ast.TypeRef type = receiverType(member, scope);
            return isPrimitiveCopyType(type) && isCopyType(type) ? type : null;
        }
        if (expr instanceof Ast.CallExpr call && call.arguments().size() == 1
                && call.callee() instanceof Ast.MemberExpr member && member.member().equals("get")
                && member.receiver() instanceof Ast.NameExpr) {
            Ast.TypeRef receiver = receiverType(member.receiver(), scope);
            if (receiver == null || !Set.of("Array", "List").contains(receiver.name())
                    || findClass(receiver.name()) != null || hasLocalTypeAliasNamed(receiver.name())
                    || receiver.arguments().size() != 1) return null;
            Ast.TypeRef element = receiver.arguments().getFirst();
            return isPrimitiveCopyType(element) && isCopyType(element)
                    && findClass(element.name()) == null && !hasLocalTypeAliasNamed(element.name()) ? element : null;
        }
        if (expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr namespace
                && scope.lookup(namespace.name()) == null && modules.contains(namespace.name())
                && !call.typeArgumentsPresent()) {
            // A linked scalar declaration is a Copy witness only after the
            // ordinary call checker has verified every argument and effect.
            Ast.FunctionDecl fn = findFunction(namespace.name() + "." + member.member(), call.arguments().size());
            if (fn == null || fn.async() || fn.generator() || fn.trapped()
                    || fn.actorKind() != Ast.ActorKind.NONE || !fn.genericParameters().isEmpty()) return null;
            Ast.TypeRef result = fn.returnType();
            return isPrimitiveCopyType(result) && isCopyType(result)
                    && findClass(result.name()) == null && !hasLocalTypeAliasNamed(result.name()) ? result : null;
        }
        if (!(expr instanceof Ast.BinaryExpr binary)) return null;
        Ast.TypeRef left = provenComputedCopyType(binary.left(), scope, depth + 1);
        Ast.TypeRef right = provenComputedCopyType(binary.right(), scope, depth + 1);
        if (left == null || right == null) return null;
        if (Set.of("string", "String").contains(left.name())
                && Set.of("string", "String").contains(right.name())
                && binary.operator().equals("+")) {
            return Ast.TypeRef.simple("String");
        }
        if (!left.equals(right)) return null;
        boolean numeric = Set.of("int", "uint", "i8", "i16", "i32", "i64",
                "u8", "u16", "u32", "u64", "float", "f32", "f64").contains(left.name());
        if (binary.operator().equals("/") && left.name().equals("int")) return Ast.TypeRef.simple("float");
        if (numeric && Set.of("+", "-", "*", "/").contains(binary.operator())) return left;
        if (numeric && Set.of("<", "<=", ">", ">=").contains(binary.operator())) {
            return Ast.TypeRef.simple("bool");
        }
        // Equality of authenticated intrinsic scalars also yields an
        // independent bool. The type checker still validates the operation.
        if (Set.of("int", "bool").contains(left.name())
                && Set.of("eq", "neq").contains(binary.valueOperator())) {
            return Ast.TypeRef.simple("bool");
        }
        return null;
    }

    private boolean isTextType(Ast.TypeRef type) {
        return Set.of("string", "String").contains(type.name()) && type.arguments().isEmpty()
                && !type.isBorrow() && findClass(type.name()) == null && !hasLocalTypeAliasNamed(type.name());
    }

    private Ast.TypeRef syntacticType(Ast.Expr expr, Scope scope) {
        if (expr instanceof Ast.ClosedRecurExpr) return inferLiteralType(0L);
        if (expr instanceof Ast.CaptureExpr capture) return syntacticType(capture.value(), scope);
        if (expr instanceof Ast.LiteralExpr literal) return inferLiteralType(literal.value());
        if (expr instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state == null ? Ast.TypeRef.inferred() : state.type;
        }
        if (expr instanceof Ast.NewExpr created) return created.type();
        if (!nominalEnums.enums().isEmpty()) {
            NominalEnumRegistry.Case variant = freeVariant(expr instanceof Ast.CallExpr call ? call.callee() : expr, scope);
            if (variant != null) {
                Ast.CallExpr call = expr instanceof Ast.CallExpr written ? written : null;
                Ast.TypeRef payload = call == null || call.arguments().size() != 1 ? null
                        : call.arguments().getFirst() instanceof Ast.ObjectExpr fields
                                && fields.fields().stream().noneMatch(Ast.ObjectField::spread)
                                ? fieldTypes(fields, scope) : syntacticType(call.arguments().getFirst(), scope);
                return variantValue(variant, call == null ? List.of() : call.typeArguments(), payload).type;
            }
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            Ast.TypeRef left = syntacticType(binary.left(), scope);
            Ast.TypeRef right = syntacticType(binary.right(), scope);
            if (left.name().equals(right.name())
                    && left.arguments().isEmpty() && right.arguments().isEmpty()
                    && Set.of("int", "uint", "i8", "i16", "i32", "i64",
                            "u8", "u16", "u32", "u64", "float",
                            "f32", "f64").contains(left.name())
                    && Set.of("+", "-", "*", "/").contains(binary.operator())) {
                if (binary.operator().equals("/") && left.name().equals("int")) return Ast.TypeRef.simple("float");
                return left;
            }
            if (binary.operator().equals("+") && isTextType(left) && isTextType(right)) return left;
            // Other binary operators and mixed types have no ownership-only
            // scalar type proof; the independent type checker remains
            // authoritative and this pass fails closed when necessary.
            return Ast.TypeRef.inferred();
        }
        if (expr instanceof Ast.ChannelOpExpr channel
                && channel.operation() == Ast.ChannelOperation.WRITE
                && channel.mode() == Ast.WaitMode.IMMEDIATE) {
            return new Ast.TypeRef("TryWriteResult",
                    List.of(syntacticType(channel.value(), scope)), false);
        }
        if (expr instanceof Ast.RuntimeCallExpr intrinsic
                && intrinsic.operation().equals("take") && intrinsic.arguments().size() == 1) {
            return syntacticType(intrinsic.arguments().getFirst(), scope);
        }
        if (expr instanceof Ast.TrapExpr trapped) {
            return trappedType(trapped, syntacticType(trapped.expression(), scope));
        }
        if (expr instanceof Ast.UnaryExpr unary) {
            Ast.TypeRef operand = syntacticType(unary.operand(), scope);
            if (unary.operator().equals("&") || unary.operator().equals("&mut")) {
                return Ast.TypeRef.borrowed(operand, unary.operator().equals("&mut"));
            }
            return operand;
        }
        if (expr instanceof Ast.TupleExpr tuple) {
            return Ast.TypeRef.tupleType(tuple.elements().stream().map(item -> syntacticType(item, scope)).toList());
        }
        if (expr instanceof Ast.ListExpr list && !list.elements().isEmpty()) {
            return new Ast.TypeRef("Array", List.of(syntacticType(list.elements().getFirst(), scope)), false);
        }
        return Ast.TypeRef.inferred();
    }

    private void inferGenericBindings(
            Ast.TypeRef pattern,
            Ast.TypeRef actual,
            Set<String> genericNames,
            Map<String, Ast.TypeRef> bindings,
            Set<String> fixed) {
        if (pattern == null || actual == null || actual.name().equals("$infer$")) return;
        if (actual.isBorrow() && !pattern.isBorrow() && isEnum(actual)) actual = actual.borrowedTarget();
        if (actual.arguments().stream().anyMatch(Ast.TypeRef::isNamedParameter) && isEnum(actual)) {
            actual = new Ast.TypeRef(actual.name(),
                    nominalEnums.requireEnum(actual.name()).ordered(actual.arguments()), false);
        }
        if (genericNames.contains(pattern.name()) && pattern.arguments().isEmpty() && !pattern.inferArguments()) {
            if (!fixed.contains(pattern.name())) bindings.putIfAbsent(pattern.name(), actual);
            return;
        }
        if (pattern.isBorrow() && actual.isBorrow()) {
            inferGenericBindings(pattern.borrowedTarget(), actual.borrowedTarget(), genericNames, bindings, fixed);
            return;
        }
        // Each file has its own name for a module, so `m.Part` here can be `Part` or `n.Part` there.
        // The type checker has already proven that the argument fits.
        if (plainName(pattern).equals(plainName(actual)) && pattern.arguments().size() == actual.arguments().size()) {
            for (int i = 0; i < pattern.arguments().size(); i++) {
                inferGenericBindings(pattern.arguments().get(i), actual.arguments().get(i), genericNames, bindings, fixed);
            }
        }
    }

    private static String plainName(Ast.TypeRef type) { return type.name().substring(type.name().lastIndexOf('.') + 1); }

    /**
     * One type per parameter slot filled by {@code f(...value)}, or null when
     * the length is not static. A FixedArray has a static extent, so
     * {@code FixedArray[3 of int]} fills three slots just as a tuple does.
     */
    private List<Ast.TypeRef> staticSpreadSlots(Ast.TypeRef type) {
        List<Ast.TypeRef> tuple = staticPipelineTupleSlots(type);
        if (tuple != null) return tuple;
        if (type == null || type.inferArguments() || type.isBorrow()
                || !(type.name().equals("FixedArray") || type.name().equals("Tuple"))
                || findClass(type.name()) != null || hasLocalTypeAliasNamed(type.name())
                || type.arguments().size() != 1
                || !type.arguments().getFirst().isSequenceShape()) return null;
        List<Ast.TypeRef> slots = new ArrayList<>();
        for (Ast.TypeRef slot : type.arguments().getFirst().arguments()) {
            if (!slot.isRepeatExact()) {
                if (slot.isRepeatMany() || slot.isSequenceShape()) return null;
                slots.add(slot);
                continue;
            }
            // Longer than any parameter list: leave it to the arity check.
            long repeat = slot.repeatExactCount();
            if (repeat < 0 || repeat * slot.arguments().size() > 4096 - slots.size()) return null;
            for (long i = 0; i < repeat; i++) slots.addAll(slot.arguments());
        }
        return List.copyOf(slots);
    }

    private List<Ast.TypeRef> syntacticCallArgumentTypes(
            List<Ast.Expr> arguments,
            Scope scope) {
        ArrayList<Ast.TypeRef> result = new ArrayList<>();
        for (Ast.Expr argument : arguments) {
            if (argument instanceof Ast.SpreadExpr spread) {
                Ast.TypeRef spreadType = syntacticType(spread.expression(), scope);
                if (spreadType.isBorrow()) spreadType = spreadType.borrowedTarget();
                List<Ast.TypeRef> spreadSlots = staticSpreadSlots(spreadType);
                if (spreadSlots != null) {
                    result.addAll(spreadSlots);
                } else {
                    result.add(Ast.TypeRef.inferred());
                }
            } else {
                result.add(syntacticType(argument, scope));
            }
        }
        return List.copyOf(result);
    }

    /** The one ordinary function a name or `module.name` selects, or null. */
    private Ast.FunctionDecl selectedPlainFunction(Ast.Expr expression, Scope scope) {
        return selectedFunction(expression, scope, false);
    }

    private Ast.FunctionDecl selectedFunction(Ast.Expr expression, Scope scope, boolean maySuspend) {
        String key;
        if (expression instanceof Ast.NameExpr name && scope.lookup(name.name()) == null
                && !ambiguousFunctions.contains(name.name())) {
            key = name.name();
        } else if (expression instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr module
                && scope.lookup(module.name()) == null && modules.contains(module.name())) {
            key = module.name() + "." + member.member();
        } else {
            return null;
        }
        Map<Integer, Ast.FunctionDecl> slots = functions.get(key);
        if (slots == null || slots.size() != 1) return null;
        Ast.FunctionDecl fn = slots.values().iterator().next();
        boolean plain = fn.kind() == Ast.CallableKind.FNC && fn.actorKind() == Ast.ActorKind.NONE
                && fn.genericParameters().isEmpty()
                && (maySuspend || !fn.async() && !fn.suspends()) && !fn.generator() && !fn.trapped();
        return plain ? fn : null;
    }

    /** The declared result of calling one ordinary function, or the inference marker. */
    private Ast.TypeRef plainCallResult(Ast.CallExpr call, Scope scope) {
        Ast.FunctionDecl callee = selectedPlainFunction(call.callee(), scope);
        if (callee == null && call.callee() instanceof Ast.MemberExpr member) return plainMethodResult(call, member, scope);
        return callee == null || callee.returnType() == null ? Ast.TypeRef.inferred() : callee.returnType();
    }

    /** The same for {@code value.method(...)} and {@code Class.method(...)}, if the class itself has one such method. */
    private Ast.TypeRef plainMethodResult(Ast.CallExpr call, Ast.MemberExpr member, Scope scope) {
        boolean onClass = member.receiver() instanceof Ast.NameExpr name && scope.lookup(name.name()) == null;
        Ast.TypeRef receiver = onClass ? Ast.TypeRef.simple(((Ast.NameExpr) member.receiver()).name())
                : member.receiver() instanceof Ast.CallExpr inner ? plainCallResult(inner, scope)
                : receiverType(member.receiver(), scope);
        Ast.ClassDecl klass = receiver == null ? null : findClass(receiver.name());
        if (klass == null) return Ast.TypeRef.inferred();
        List<Ast.MethodDecl> named = klass.methods().stream().filter(method -> method.name().equals(member.member())).toList();
        if (named.size() != 1) return Ast.TypeRef.inferred();
        Ast.MethodDecl method = named.getFirst();
        if (method.isStatic() != onClass || method.async() || method.suspends() || method.returnType() == null
                || !method.genericParameters().isEmpty() || method.parameters().size() != call.arguments().size()
                || receiver.arguments().size() != klass.genericParameters().size()) return Ast.TypeRef.inferred();
        return substituteType(method.returnType(), genericBindings(klass.genericParameters(), receiver.arguments()));
    }

    private Ast.TypeRef namedCallableType(Ast.Expr expression, Scope scope) {
        Ast.FunctionDecl fn = selectedPlainFunction(expression, scope);
        if (fn == null || fn.returnType() == null) return Ast.TypeRef.inferred();
        return Ast.TypeRef.functionType(
                fn.parameters().stream().map(Ast.Param::type).toList(), fn.returnType());
    }

    /**
     * Mirrors the type checker's lambda step with the types this pass can see.
     * Anything it cannot read stays unbound, and the call is then refused with
     * a request for explicit type arguments.
     */
    private void inferLambdaBindings(
            Ast.TypeRef pattern, Ast.LambdaExpr lambda, Set<String> genericNames,
            Map<String, Ast.TypeRef> bindings, Set<String> fixed, Scope scope) {
        boolean worker = waitingShape(pattern) != null;
        boolean inPlace = worker && pattern.suspendingShape() != null;
        if (worker) pattern = waitingShape(pattern);
        if (inPlace) lambda = lambda.suspendingAsWritten();
        if (pattern == null || !(pattern.name().equals("Fnc") || pattern.name().equals("Function"))
                || pattern.arguments().size() != lambda.parameters().size() + 1) return;
        Scope body = new Scope(lambda.nonLexical() ? null : scope, lambda.nonLexical());
        for (int i = 0; i < lambda.parameters().size(); i++) {
            Ast.Param parameter = lambda.parameters().get(i);
            Ast.TypeRef type = parameter.type();
            if (type.name().equals("$infer$")) {
                type = substituteType(pattern.arguments().get(i), bindings);
            } else {
                inferGenericBindings(pattern.arguments().get(i), type, genericNames, bindings, fixed);
            }
            body.define(parameter.name(), new VarState(type, false, kindOfType(type), Origin.PARAM));
        }
        Ast.TypeRef result = lambda.declaredReturnType();
        Ast.Expr returned = lambda.expressionBody();
        if (worker && result == null && returned instanceof Ast.TaskExpr task) {
            // The parser lowered `susp |x| -> body` to `|x| -> task { return body; }`.
            result = task.payloadType();
            returned = task.body().size() == 1 && task.body().getFirst() instanceof Ast.ReturnStmt only
                    ? only.value() : null;
        }
        if (result == null && returned != null) {
            result = syntacticType(returned, body);
            if (result.name().equals("$infer$") && returned instanceof Ast.CallExpr inner) {
                Ast.FunctionDecl callee = worker ? selectedFunction(inner.callee(), body, true) : null;
                result = callee != null && callee.returnType() != null
                        ? callee.returnType() : plainCallResult(inner, body);
            }
        }
        if (result != null) {
            if (worker && !inPlace) result = awaitedResult(result, pattern.arguments().getLast());
            inferGenericBindings(pattern.arguments().getLast(), result, genericNames, bindings, fixed);
        }
    }

    /** What a declared function contributes to a `Sendable<...>` parameter, or to a list of them; else null. */
    private Ast.TypeRef sendableFunctionType(Ast.Expr argument, Ast.TypeRef formal, Scope scope) {
        if (argument instanceof Ast.ListExpr list && !list.elements().isEmpty()
                && Set.of("Array", "List").contains(formal.name()) && formal.arguments().size() == 1) {
            Ast.TypeRef first = sendableFunctionType(
                    list.elements().getFirst(), formal.arguments().getFirst(), scope);
            return first == null ? null : new Ast.TypeRef(formal.name(), List.of(first), false);
        }
        Ast.TypeRef shape = waitingShape(formal);
        Ast.FunctionDecl fn = shape == null ? null : selectedFunction(argument, scope, true);
        if (fn == null || fn.returnType() == null || shape.arguments().isEmpty()) return null;
        if (formal.suspendingShape() != null) {
            return Ast.TypeRef.suspending(Ast.TypeRef.functionType(
                    fn.parameters().stream().map(Ast.Param::type).toList(), fn.returnType()));
        }
        return new Ast.TypeRef("Sendable", List.of(Ast.TypeRef.functionType(
                fn.parameters().stream().map(Ast.Param::type).toList(),
                awaitedResult(fn.returnType(), shape.arguments().getLast()))), false);
    }

    /** As in the type checker: the caller waits for one returned Future unless the slot asks for it. */
    private static Ast.TypeRef awaitedResult(Ast.TypeRef result, Ast.TypeRef wanted) {
        return Set.of("Future", "TaskFuture").contains(result.name()) && result.arguments().size() == 1
                && !Set.of("Future", "TaskFuture").contains(wanted.name())
                ? result.arguments().getFirst() : result;
    }

    /** What a generic call gives to the generic call around it, such as `ready(4)` in `or_else(ready(4), 0)`. */
    private Ast.TypeRef genericCallResult(Ast.CallExpr call, Scope scope) {
        if (!(call.callee() instanceof Ast.NameExpr name) || scope.lookup(name.name()) != null) {
            return Ast.TypeRef.inferred();
        }
        Ast.FunctionDecl fn = findFunction(name.name(), call.arguments().size());
        if (fn == null || fn.genericParameters().isEmpty() || fn.returnType() == null || fn.async() || fn.suspends()
                || fn.generator() || fn.trapped() || fn.kind() != Ast.CallableKind.FNC) return Ast.TypeRef.inferred();
        return specializeCall(fn.genericParameters(), fn.genericParameters(), fn.parameters(), fn.returnType(),
                call, scope, Map.of(), fn.genericSpecs()).result();
    }

    /** The parameter with its type arguments filled in. One that only reads its argument still borrows it. */
    private Ast.Param specializedLoan(Ast.Param param, Map<String, Ast.TypeRef> bindings, Ast.TypeRef type) {
        Ast.Param declared = effectiveParam(param);
        if (declared == param || !isImplicitBorrowParam(declared) || isCopyType(type)) return param.withType(type);
        if (copyingLoans.contains(declared) && !isCopyType(elementOf(type))) return param.withType(type);
        Ast.Param loan = declared.withType(substituteType(declared.type(), bindings));
        implicitBorrowEffective.add(loan);
        if (lentAcrossWaits.contains(declared)) lentAcrossWaits.add(loan);
        if (implicitBorrowOwnedByOverride.contains(declared)) implicitBorrowOwnedByOverride.add(loan);
        return loan;
    }

    private CallSignature specializeCall(
            List<String> allGenericNames,
            List<String> explicitGenericNames,
            List<Ast.Param> parameters,
            Ast.TypeRef result,
            Ast.CallExpr call,
            Scope scope,
            Map<String, Ast.TypeRef> initialBindings) {
        return specializeCall(allGenericNames, explicitGenericNames, parameters, result,
                call, scope, initialBindings, List.of());
    }

    private CallSignature specializeCall(
            List<String> allGenericNames,
            List<String> explicitGenericNames,
            List<Ast.Param> parameters,
            Ast.TypeRef result,
            Ast.CallExpr call,
            Scope scope,
            Map<String, Ast.TypeRef> initialBindings,
            List<Ast.GenericParameter> genericSpecs) {
        Map<String, Ast.TypeRef> bindings = new HashMap<>(initialBindings);
        Set<String> fixed = new HashSet<>(initialBindings.keySet());
        GenericCallArguments.Bound bound =
                GenericCallArguments.bind(explicitGenericNames, call.typeArguments(), "generic call");
        bindings.putAll(bound.explicitTypes());
        fixed.addAll(bound.explicitTypes().keySet());
        List<Ast.Expr> arguments = DirectNamedCallV1.parameterOrder(parameters, call.arguments());
        if (arguments == null) throw DirectNamedCallV1.unsupported();
        List<Ast.TypeRef> actualTypes = syntacticCallArgumentTypes(arguments, scope);
        Set<String> genericNames = Set.copyOf(allGenericNames);
        // Without a spread, argument i is parameter i, so a callable argument
        // can contribute its own signature. Lambdas are read last, as in the
        // type checker, because their parameters may come from other arguments.
        boolean positional = !genericNames.isEmpty()
                && call.arguments().stream().noneMatch(Ast.SpreadExpr.class::isInstance);
        for (int i = 0; i < Math.min(parameters.size(), actualTypes.size()); i++) {
            Ast.TypeRef actual = actualTypes.get(i);
            if (positional) {
                Ast.Expr argument = arguments.get(i);
                Ast.TypeRef formal = parameters.get(i).type();
                // Name a refused capture before asking for type arguments.
                requireSendableLambdas(argument, formal, scope, "call", i + 1);
                if (sendableFunctionType(argument, formal, scope) instanceof Ast.TypeRef function) {
                    actual = function;
                } else if (argument instanceof Ast.ListExpr list && !list.elements().isEmpty()
                        && Set.of("Array", "List").contains(formal.name())) {
                    // A literal is whichever list type its parameter names.
                    Ast.Expr first = list.elements().getFirst();
                    actual = new Ast.TypeRef(formal.name(), List.of(first instanceof Ast.CallExpr inner
                            ? plainCallResult(inner, scope) : syntacticType(first, scope)), false);
                } else if (actual.name().equals("$infer$")) {
                    actual = argument instanceof Ast.CallExpr inner
                            ? plainCallResult(inner, scope) : namedCallableType(argument, scope);
                    if (actual.name().equals("$infer$") && argument instanceof Ast.CallExpr inner) {
                        actual = genericCallResult(inner, scope);
                    }
                }
            }
            inferGenericBindings(parameters.get(i).type(), actual, genericNames, bindings, fixed);
        }
        for (int i = 0; positional && i < Math.min(parameters.size(), actualTypes.size()); i++) {
            if (arguments.get(i) instanceof Ast.LambdaExpr lambda) {
                inferLambdaBindings(parameters.get(i).type(), lambda, genericNames, bindings, fixed, scope);
            } else if (arguments.get(i) instanceof Ast.ListExpr steps
                    && parameters.get(i).type().arguments().size() == 1
                    && sendableShape(parameters.get(i).type().arguments().getFirst()) != null) {
                for (Ast.Expr step : steps.elements()) {
                    if (step instanceof Ast.LambdaExpr lambda) {
                        inferLambdaBindings(parameters.get(i).type().arguments().getFirst(), lambda,
                                genericNames, bindings, fixed, scope);
                    }
                }
            }
        }
        GenericCallArguments.applyDefaults(
                explicitGenericNames, genericSpecs, bindings, bound.inferenceHoles(),
                ref -> ref,
                this::substituteType,
                ref -> GenericCallArguments.containsUnresolvedAstGeneric(
                        ref, Set.copyOf(allGenericNames)),
                "generic call");
        GenericCallArguments.requireBound(explicitGenericNames, bindings, "generic call");
        if (!nominalEnums.enums().isEmpty() && !allGenericNames.isEmpty()) {
            genericCalls.add(new GenericCall(currentParameters(), currentGenerics(), parameters, Map.copyOf(bindings)));
        }
        List<Ast.Param> specialized = parameters.stream()
                .map(param -> {
                    // Preserve declaration identity when specialization changes no type.
                    // Equal-looking formals in separate functions may have different
                    // inferred ownership decisions; value fallback cannot distinguish them.
                    Ast.TypeRef type = substituteType(param.type(), bindings);
                    if (type.equals(param.type()) && !copyingLoans.contains(effectiveParam(param))) return param;
                    return specializedLoan(param, bindings, type);
                })
                .toList();
        return new CallSignature(specialized, substituteType(result, bindings));
    }

    private Ast.FieldDecl findField(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return null;
        for (Ast.FieldDecl field : klass.fields()) {
            if (field.name().equals(name)) {
                seen.remove(klass);
                return field;
            }
        }
        for (Ast.TypeRef parent : klass.parents()) {
            Ast.ClassDecl p = findClass(parent.name());
            if (p == null) continue;
            Ast.FieldDecl found = findField(p, name, seen);
            if (found != null) {
                seen.remove(klass);
                return found;
            }
        }
        seen.remove(klass);
        return null;
    }

    private boolean hasMethodNamed(Ast.ClassDecl klass, String name, Set<Ast.ClassDecl> seen) {
        if (!seen.add(klass)) return false;
        for (Ast.MethodDecl method : klass.methods()) {
            if (!method.isStatic() && method.name().equals(name)) {
                seen.remove(klass);
                return true;
            }
        }
        for (Ast.TypeRef parent : klass.parents()) {
            Ast.ClassDecl p = findClass(parent.name());
            if (p == null) continue;
            if (hasMethodNamed(p, name, seen)) {
                seen.remove(klass);
                return true;
            }
        }
        seen.remove(klass);
        return false;
    }

    private Ast.FunctionDecl findFunction(String name, int arity) {
        if (ambiguousFunctions.contains(name)) return null;
        Map<Integer, Ast.FunctionDecl> slots = functions.get(name);
        return slots == null ? null : slots.get(arity);
    }

    private Ast.ClassDecl findClass(String name) {
        if (ambiguousClasses.contains(name)) return null;
        return classes.get(name);
    }

    private ResolvedInterfaceMethod findInterfaceMethod(
            Ast.TypeRef type, String name, int arity, Set<Ast.InterfaceDecl> seen) {
        Ast.InterfaceDecl iface = findInterface(type.name());
        if (iface == null || iface.moduleContract() || !seen.add(iface)
                || type.arguments().size() != iface.genericParameters().size()) return null;
        for (Ast.InterfaceMember member : iface.members()) {
            if (member instanceof Ast.InterfaceFunctionDecl method
                    && method.name().equals(name) && method.parameters().size() == arity) {
                return new ResolvedInterfaceMethod(iface, type, method);
            }
        }
        Map<String, Ast.TypeRef> bindings = genericBindings(iface.genericParameters(), type.arguments());
        for (Ast.TypeRef parent : iface.parents()) {
            ResolvedInterfaceMethod found =
                    findInterfaceMethod(substituteType(parent, bindings), name, arity, seen);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * A call through an interface follows the interface's signature, because
     * the implementation is not known here. See requireLoansKept.
     */
    private ValueInfo checkInterfaceCall(
            Ast.CallExpr call, Ast.MemberExpr member, ResolvedInterfaceMethod slot, Scope scope) {
        Ast.InterfaceFunctionDecl method = slot.method();
        String label = "interface method " + method.name();
        boolean exclusive = method.mutableReceiver();
        List<String> generics = new ArrayList<>(slot.owner().genericParameters());
        generics.addAll(method.genericParameters());
        CallSignature signature = specializeCall(
                generics, method.genericParameters(), method.parameters(), method.returnType(), call, scope,
                genericBindings(slot.owner().genericParameters(), slot.type().arguments()));
        // A `self` formal is an object of the interface type, so it is lent too.
        // requireLoansKept does not cover it: an implementation may return it.
        List<Ast.Param> parameters = signature.parameters().stream()
                .map(param -> param.type() != null && param.type().name().equals("self") && !param.consuming()
                        && !param.mutable() && !param.type().isBorrow()
                        ? new Ast.Param(Ast.TypeRef.borrowed(slot.type(), false), param.name(), false, false)
                        : lentByInterface(param))
                .toList();
        recordUnresolvedRuntimeParkingCall(scope, "unresolved interface dispatch " + method.name());
        if (method.suspends()) {
            checkExplicitSuspension(scope, "suspends call " + method.name());
            // The same rule as for a method of a class: a loan that changes the object cannot cross a wait.
            if (exclusive) {
                throw error(E_LOAN_SUSPEND, "interface method " + method.name()
                        + " cannot suspend while an ordinary receiver borrow is live: it changes its object");
            }
        }

        VarState receiver = null;
        if (member.receiver() instanceof Ast.NameExpr name) receiver = scope.lookup(name.name());
        else if (member.receiver() instanceof Ast.MemberExpr || member.receiver() instanceof Ast.IndexExpr) {
            receiver = borrowPlace(member.receiver(), scope).owner();
        }
        VarState root = receiver == null ? null : ownershipRoot(receiver);
        if (root != null && member.receiver() instanceof Ast.NameExpr name) requireWhole(root, name.name());
        if (root == null) {
            checkArguments(call.arguments(), parameters, scope, label, method.suspends());
        } else {
            beginPersistentBorrow(receiver, exclusive);
            try {
                checkArguments(call.arguments(), parameters, scope, label, method.suspends());
            } finally {
                if (exclusive) root.mutableBorrowed = false;
                else root.immutableBorrows--;
            }
        }
        Ast.TypeRef result = callableResultType(givesBackReceiver(signature.result())
                ? slot.type() : signature.result(), false, false);
        return new ValueInfo(result, kindOfType(result), null);
    }

    /** An ordinary object argument is lent; `take!` hands it over. */
    private Ast.Param lentByInterface(Ast.Param param) {
        Ast.TypeRef type = param.type();
        // Nothing here shows whether an implementation keeps a `rebind` value, so a call
        // must always give it up. `mut` stays a loan that no implementation may keep.
        if (param.receives() != null) {
            return type == null || type.isBorrow() ? param
                    : new Ast.Param(type, param.name(), false, param.mutable(), true, param.receives());
        }
        if (param.consuming() || param.structural() || param.mutable() || type == null || type.isBorrow()
                || findClass(type.name()) == null && findInterface(type.name()) == null
                || isCopyType(type)) return param;
        return new Ast.Param(Ast.TypeRef.borrowed(type, false), param.name(), false, false);
    }

    /** Callers lend what an interface borrows, so no implementation may keep it. */
    private void requireLoansKept(Ast.ClassDecl klass, Ast.TypeRef contract, Set<Ast.InterfaceDecl> seen) {
        Ast.InterfaceDecl iface = findInterface(contract.name());
        if (iface == null || iface.moduleContract() || !seen.add(iface)) return;
        for (Ast.InterfaceMember member : iface.members()) {
            if (!(member instanceof Ast.InterfaceFunctionDecl slot)) continue;
            ResolvedMethod found = findMethodTarget(klass, Ast.TypeRef.simple(klass.name()),
                    slot.name(), slot.parameters().size(), new LinkedHashSet<>());
            if (found == null) continue;
            for (int i = 0; i < slot.parameters().size(); i++) {
                Ast.Param formal = found.method().parameters().get(i);
                if (lentByInterface(slot.parameters().get(i)).type().isBorrow()
                        && !effectiveParam(formal).type().isBorrow()) {
                    throw error(E_BORROW, klass.name() + "." + slot.name() + " keeps '" + formal.name()
                            + "', but interface " + iface.name() + " only borrows it; declare it `rebind` in both");
                }
            }
        }
        for (Ast.TypeRef parent : iface.parents()) requireLoansKept(klass, parent, seen);
    }

    private Ast.InterfaceDecl findInterface(String name) {
        if (ambiguousInterfaces.contains(name)) return null;
        return interfaces.get(name);
    }

    /**
     * Ownership-side mirror of the semantic HasFuture<T> result.
     * Do not treat a merely named get_future method as a capability.
     * Preserve nominal specialization along inherited class/trait edges.
     */
    private Ast.TypeRef hasFutureResult(Ast.TypeRef type, Set<String> seen) {
        if (type == null || type.isBorrow() || type.inferArguments()) return null;
        // Path-local nominal identities, not instantiated TypeRef.toString().
        // Otherwise A<T> -> A<Array<T>> evades the recursion guard forever.
        // Removing names on exit keeps separate diamond edges observable.
        if (!seen.add(type.name())) {
            throw error(E_TYPE, "cyclic HasFuture<T> ownership inheritance involving " + type.name());
        }
        try {
            Ast.InterfaceDecl iface = findInterface(type.name());
            if (iface != null && iface.name().equals("HasFuture")
                    && !iface.moduleContract() && type.arguments().size() == 1) {
                return type.arguments().getFirst();
            }
            Ast.TypeRef result = null;
            if (iface != null && !iface.moduleContract()) {
                Map<String, Ast.TypeRef> bindings =
                        genericBindings(iface.genericParameters(), type.arguments());
                for (Ast.TypeRef parent : iface.parents()) {
                    result = mergeHasFutureOwnershipResult(result,
                            hasFutureResult(substituteType(parent, bindings), seen));
                }
            }
            Ast.ClassDecl klass = findClass(type.name());
            if (klass != null) {
                Map<String, Ast.TypeRef> bindings =
                        genericBindings(klass.genericParameters(), type.arguments());
                for (Ast.TypeRef contract : klass.interfaces()) {
                    result = mergeHasFutureOwnershipResult(result,
                            hasFutureResult(substituteType(contract, bindings), seen));
                }
                for (Ast.TypeRef parent : klass.parents()) {
                    if (findClass(parent.name()) == null) continue;
                    result = mergeHasFutureOwnershipResult(result,
                            hasFutureResult(substituteType(parent, bindings), seen));
                }
            }
            return result;
        } finally {
            seen.remove(type.name());
        }
    }

    private Ast.TypeRef mergeHasFutureOwnershipResult(Ast.TypeRef previous, Ast.TypeRef next) {
        if (next == null) return previous;
        if (previous != null && !previous.equals(next)) {
            throw error(E_TYPE, "ambiguous HasFuture<T> ownership projection: "
                    + previous + " and " + next);
        }
        return next;
    }

    private VarState ownershipRoot(VarState state) {
        VarState current = state;
        Set<VarState> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        while (current.aliasSource != null && seen.add(current)) current = current.aliasSource;
        return current;
    }

    /**
     * The array that {@code loop} lends to its body, or null. Elements that are
     * plain data are copied out, so a loop over them lends nothing.
     */
    private LentPlace walkedArray(Ast.ForOfStmt loop, Ast.TypeRef source, Ast.TypeRef element, Scope scope) {
        if (loop.asyncIteration() || !Set.of("Array", "List").contains(source.name())
                || kindOfType(element) == ValueKind.COPY
                || !(projectionBase(loop.iterable()) instanceof Ast.NameExpr base)) return null;
        VarState state = scope.lookup(base.name());
        return state == null ? null : new LentPlace(ownershipRoot(state), placePath(loop.iterable()), base.name(),
                loop.mutableReferent() ? state : null);
    }

    private void requireUsable(VarState state, String name, boolean write) {
        requireUsable(state, name, write, false);
    }

    /** {@code presentPart}: only a field is used, and {@link #throughPart} checked which. */
    private void requireUsable(VarState state, String name, boolean write, boolean presentPart) {
        VarState root = ownershipRoot(state);
        if (root.allMoved()) throw error(E_MOVED, "use of moved value '" + name + "'");
        if (!presentPart) requireWhole(root, name);
        if (root.partOf != null && ownershipRoot(root.partOf).moved && root.siblings.stream().noneMatch(part -> part.moved)) {
            throw error(E_MOVED, "use of moved value '" + name + "', which was part of '" + root.partOf.debugName + "'");
        }
        // A live &mut view can access the object through that view, not
        // through its original owner. An incoming &mut parameter *is* its own
        // root, and forwarding it into another call must freeze that root.
        boolean throughExclusiveView = state.kind == ValueKind.MUT_BORROW && state != root;
        if (write) {
            if (root.mutableBorrowed && !throughExclusiveView)
                throw error(E_BORROW, "cannot mutate '" + name + "' while mutably borrowed");
            if (root.immutableBorrows > 0)
                throw error(E_BORROW, "cannot mutate '" + name + "' while immutably borrowed");
        } else if (root.mutableBorrowed && !throughExclusiveView) {
            throw error(E_BORROW, "cannot read '" + name + "' while it is mutably borrowed");
        }
    }

    private void requireWhole(VarState root, String name) {
        if (root.taken.isEmpty()) return;
        throw error(E_MOVED, "use of moved value '" + name + "': '" + name + "."
                + new java.util.TreeSet<>(root.taken).first() + "' was taken out of it");
    }

    /** The local object that {@code place} is a field of, if some of its fields were taken. */
    private VarState partlyTaken(Ast.Expr place, Scope scope) {
        if (!(place instanceof Ast.MemberExpr field) || !(field.receiver() instanceof Ast.NameExpr base)) return null;
        VarState owner = scope.lookup(base.name());
        if (owner == null || owner.taken.isEmpty() || ownershipRoot(owner) != owner) return null;
        Ast.ClassDecl klass = classOfReceiver(base, scope);
        return klass == null || findField(klass, field.member(), new LinkedHashSet<>()) == null ? null : owner;
    }

    private VarState takenPart(Ast.Expr place, Scope scope) {
        VarState owner = partlyTaken(place, scope);
        return owner != null && owner.taken.contains(((Ast.MemberExpr) place).member()) ? owner : null;
    }

    /** The names that are only read to reach a field that their object still has, or that is written now. */
    private final Set<Ast.Expr> reachesPart = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    /** Checks {@code field}'s receiver. If other fields of it were taken, this one can still be used. */
    private <T> T throughPart(Ast.MemberExpr field, Scope scope, boolean refill, java.util.function.Supplier<T> check) {
        VarState owner = partlyTaken(field, scope);
        if (owner == null) return check.get();
        if (!refill && owner.taken.contains(field.member())) {
            throw error(E_MOVED, "use of moved value '" + ((Ast.NameExpr) field.receiver()).name() + "." + field.member() + "'");
        }
        boolean added = reachesPart.add(field.receiver());
        try {
            return check.get();
        } finally {
            if (added) reachesPart.remove(field.receiver());
        }
    }

    private void move(VarState state, String name) {
        move(state, name, ALL);
    }

    /** {@code fields} are what is taken, or {@link #ALL}. What was taken before stays taken. */
    private void move(VarState state, String name, Set<String> fields) {
        VarState root = ownershipRoot(state);
        boolean again = !covers(fields, ALL) && !root.taken.isEmpty();
        requireUsable(root, name, false, again);
        if (root.keptBy != null && root.kind == ValueKind.MOVE_ONLY) {
            throw error(E_BORROW, "cannot give away '" + name + "': " + root.keptBy);
        }
        // Taking one part uses up its owner; the other parts of the same pattern can still be taken.
        if (root.partOf != null && root.siblings.stream().noneMatch(part -> part.moved)) {
            move(root.partOf, root.partOf.debugName);
        }
        if (root.immutableBorrows > 0 || root.mutableBorrowed) {
            throw error(E_BORROW, "cannot move '" + name + "' while it is borrowed");
        }
        if (state.lentField) throw lentField(state, name);
        if (guardedFields.contains(root)) {
            throw error(E_BORROW, "a guard cannot take '" + name + "', because a later arm may need it");
        }
        requireNotLent(root, "", "take");
        for (DeferredUse deferred : deferredUses) {
            if (deferred.owner() == root && root != returnedOwner && (covers(fields, ALL) || covers(deferred.fields(), ALL)
                    || deferred.fields().stream().anyMatch(fields::contains))) {
                throw error(E_MOVED, "cannot give away '" + name + "': a defer uses it when this block ends");
            }
        }

        if (!root.aggregateSources.isEmpty()) {
            for (VarState source : root.aggregateSources) {
                VarState sourceRoot = ownershipRoot(source);
                if (sourceRoot.kind == ValueKind.IMM_BORROW
                        || sourceRoot.kind == ValueKind.MUT_BORROW
                        || sourceRoot.type.isBorrow()) {
                    throw error(E_BORROW, "cannot consume '" + name
                            + "' as an aggregate while it contains borrowed parameter '"
                            + source.debugName + "'; pass borrowed arguments explicitly");
                }
                if (sourceRoot.kind == ValueKind.MOVE_ONLY) {
                    requireUsable(sourceRoot, source.debugName, false);
                    if (sourceRoot.immutableBorrows > 0 || sourceRoot.mutableBorrowed) {
                        throw error(E_BORROW, "cannot move parameter '" + source.debugName
                                + "' through '" + name + "' while it is borrowed");
                    }
                }
            }
            for (VarState source : root.aggregateSources) {
                VarState sourceRoot = ownershipRoot(source);
                if (sourceRoot.kind == ValueKind.MOVE_ONLY) {
                    move(sourceRoot, source.debugName);
                }
            }
        }

        for (Map<VarState, Set<String>> observer : tryMoveObservers) observer.merge(root, fields, OwnershipChecker::union);
        root.setGone(union(root.gone(), fields));
        shadowEvent("MOVE", root);
    }

    private VarState requireState(Scope scope, String name) {
        VarState state = scope.lookup(name);
        if (state == null) throw error(E_UNKNOWN, "unknown owned binding '" + name + "'");
        state.debugName = name;
        requireNoLinePlanAlias(state, scope);
        if (state.sourceRequestFuture) throw error(E_LIFETIME, "typed request: pending reply cannot be borrowed or transferred");
        return state;
    }

    private Map<VarState, StateSnapshot> stateSnapshot(Scope scope) {
        Map<VarState, StateSnapshot> result = new IdentityHashMap<>();
        for (VarState state : scope.visibleStates()) {
            VarState root = ownershipRoot(state);
            result.putIfAbsent(root, new StateSnapshot(root.gone(), root.immutableBorrows, root.mutableBorrowed, root.taskResultTaken,
                    ArrowState.of(root)));
        }
        return result;
    }

    private void restoreState(Map<VarState, StateSnapshot> snapshot) {
        for (Map.Entry<VarState, StateSnapshot> entry : snapshot.entrySet()) {
            VarState state = entry.getKey();
            StateSnapshot saved = entry.getValue();
            state.setGone(saved.gone());
            state.immutableBorrows = saved.immutableBorrows();
            state.mutableBorrowed = saved.mutableBorrowed();
            state.taskResultTaken = saved.taskResultTaken();
            ArrowState.restore(state, saved.arrow());
        }
    }

    /**
     * True when every path through {@code body} ends in {@code return}, so
     * control cannot fall through to the statement after it. Mirrors
     * TypeChecker#definitelyReturns. Break/continue do not count: they still
     * reach code after the enclosing loop.
     */
    private static boolean definitelyReturns(List<Ast.Stmt> body) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.ReturnStmt) return true;
            if (stmt instanceof Ast.BlockStmt block && definitelyReturns(block.body())) return true;
            if (stmt instanceof Ast.TaskScopeStmt scope && definitelyReturns(scope.body())) return true;
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope
                    && definitelyReturns(scope.body())) return true;
            if (stmt instanceof Ast.IfStmt conditional
                    && !conditional.branches().isEmpty()
                    && conditional.branches().stream().allMatch(branch -> definitelyReturns(branch.body()))
                    && !conditional.elseBody().isEmpty()
                    && definitelyReturns(conditional.elseBody())) return true;
            if (stmt instanceof Ast.MatchStmt matched
                    && !matched.arms().isEmpty()
                    && matched.arms().stream().allMatch(arm -> definitelyReturns(arm.body()))) return true;
            if (stmt instanceof Ast.SwitchStmt switched
                    && !switched.defaultBody().isEmpty()
                    && switched.cases().stream().allMatch(arm -> definitelyReturns(arm.body()))
                    && definitelyReturns(switched.defaultBody())) return true;
        }
        return false;
    }

    /** Does every path through the body return, throw, or jump with break or continue? */
    private static boolean leaves(List<Ast.Stmt> body) {
        if (definitelyReturns(body)) return true;
        if (body.isEmpty()) return false;
        Ast.Stmt last = body.get(body.size() - 1);
        if (last instanceof Ast.BreakStmt || last instanceof Ast.ContinueStmt) return true;
        if (last instanceof Ast.ExprStmt effect && effect.expression() instanceof Ast.RuntimeCallExpr runtime
                && Set.of("throw", "$caught_rethrow").contains(runtime.operation())) return true;
        if (last instanceof Ast.TryStmt attempted)
            return attempted.hasCatch() && leaves(attempted.body()) && leaves(attempted.catchBody());
        return last instanceof Ast.IfStmt conditional
                && conditional.branches().stream().allMatch(branch -> leaves(branch.body()))
                && leaves(conditional.elseBody());
    }

    /**
     * Checks a finally block. It also runs when the try or the catch leaves with
     * return, break, continue or an error, so an owner moved anywhere in them may
     * be gone here. The code after the try runs only on the paths that got there,
     * so for it those owners are live again, unless finally itself moved them.
     */
    private void checkFinally(List<Ast.Stmt> body, Map<VarState, Set<String>> movedBefore,
                              Map<VarState, StateSnapshot> entry, Scope scope, Ast.TypeRef returnType) {
        Map<VarState, Set<String>> otherwise = new IdentityHashMap<>();
        movedBefore.forEach((state, gone) -> {
            if (!entry.containsKey(state) || covers(state.gone(), gone)) return;
            otherwise.put(state, state.gone());
            state.setGone(union(state.gone(), gone));
        });
        Map<VarState, Set<String>> movedHere = new IdentityHashMap<>();
        tryMoveObservers.add(movedHere);
        try {
            checkBlock(body, scope, returnType);
        } finally {
            tryMoveObservers.removeLast();
        }
        otherwise.forEach((state, gone) -> {
            if (!movedHere.containsKey(state)) state.setGone(gone);
        });
    }

    /** Whether one of these patterns accepts every value. This check also runs without the type checker, so it reads only the patterns. */
    private static boolean alwaysMatches(List<Ast.Pattern> patterns) {
        Set<Object> accepted = new HashSet<>();
        for (Ast.Pattern pattern : patterns) {
            if (pattern instanceof Ast.WildcardPattern || pattern instanceof Ast.BindingPattern) return true;
            if (pattern instanceof Ast.LiteralPattern literal) accepted.add(literal.value());
            else if (pattern instanceof Ast.ConstructorPattern sum && (sum.arguments().isEmpty() || alwaysMatches(sum.arguments())))
                accepted.add(sum.constructor());
        }
        return accepted.containsAll(Set.of(true, false)) || accepted.containsAll(Set.of("Some", "None"))
                || accepted.containsAll(Set.of("Ok", "Err"));
    }

    /**
     * Joins the paths that reach the code after a branch. `exits` must hold all
     * of them, also the one on which no arm ran: an owner that was moved before
     * the branch is live again if every path gave it a new value. Without exits
     * the code after the branch cannot run, and the state before it is kept.
     */
    private void mergeBranchState(Map<VarState, StateSnapshot> base, List<Map<VarState, StateSnapshot>> exits) {
        restoreState(base);
        if (exits.isEmpty()) return;
        for (VarState state : base.keySet()) {
            Set<String> goneOnAnyPath = NOTHING;
            boolean resultTaken = false;
            for (Map<VarState, StateSnapshot> exit : exits) {
                StateSnapshot saved = exit.getOrDefault(state, base.get(state));
                goneOnAnyPath = union(goneOnAnyPath, saved.gone());
                resultTaken |= saved.taskResultTaken();
            }
            state.setGone(goneOnAnyPath);
            state.taskResultTaken = resultTaken;
        }
        joinArrows(base, exits);
    }

    /**
     * Pattern matching can skip a guard entirely, or execute that guard and
     * proceed when it is false. In the latter case a by-value call or rt take
     * has already consumed an owner. Join the possible MOVE effects, but do
     * not extend pattern-local temporary borrow leases to later arms.
     *
     * This is a conservative ownership join, not a full path-sensitive CFG
     * fixed-point/region proof.
     */
    private Map<VarState, StateSnapshot> joinGuardFalsePathMoves(
            Map<VarState, StateSnapshot> skipped,
            Map<VarState, StateSnapshot> executed) {
        Map<VarState, StateSnapshot> merged = new IdentityHashMap<>(skipped);
        for (Map.Entry<VarState, StateSnapshot> entry : skipped.entrySet()) {
            StateSnapshot original = entry.getValue();
            StateSnapshot evaluated = executed.get(entry.getKey());
            if (evaluated != null && (evaluated.moved() || evaluated.taskResultTaken())) {
                merged.put(entry.getKey(), new StateSnapshot(
                        union(original.gone(), evaluated.gone()), original.immutableBorrows(), original.mutableBorrowed(),
                        original.taskResultTaken() || evaluated.taskResultTaken(), original.arrow()));
            }
        }
        return merged;
    }

    private Map<VarState, Set<String>> movedSnapshot(Scope scope) {
        Map<VarState, Set<String>> result = new IdentityHashMap<>();
        for (VarState state : scope.visibleStates()) {
            VarState root = ownershipRoot(state);
            result.putIfAbsent(root, usedUp(root));
        }
        return result;
    }

    private static Set<String> usedUp(VarState owner) {
        return owner.taskResultTaken ? ALL : owner.arrowEnded ? NOTHING : owner.gone();
    }

    private void rejectLoopMoves(Map<VarState, Set<String>> before) {
        for (Map.Entry<VarState, Set<String>> entry : before.entrySet()) {
            // A copyable variable moves too, but only into a lambda that sets it.
            if (!covers(entry.getValue(), usedUp(entry.getKey()))
                    && (entry.getKey().kind != ValueKind.COPY || entry.getKey().setByLambda)) {
                throw error(E_MOVED, "cannot move outer value '" + entry.getKey().debugName + "' from a repeating loop; borrow it or move it before entering the loop");
            }
        }
    }

    private boolean isRootedAtActorSelf(Ast.Expr expr, Scope scope) {
        Ast.Expr current = expr;
        while (true) {
            if (current instanceof Ast.MemberExpr member) current = member.receiver();
            else if (current instanceof Ast.IndexExpr indexed) current = indexed.receiver();
            else break;
        }
        if (!(current instanceof Ast.NameExpr name)) return false;
        VarState root = scope.lookup(name.name());
        return root != null && isActorConfinedBorrow(root);
    }

    private boolean isActorConfinedBorrow(VarState state) {
        VarState current = state;
        Set<VarState> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        while (current != null && seen.add(current)) {
            if ("self".equals(current.debugName)
                    && current.kind == ValueKind.MUT_BORROW
                    && current.origin == Origin.PARAM) {
                Ast.TypeRef type = current.type.isBorrow() ? current.type.borrowedTarget() : current.type;
                Ast.ClassDecl klass = findClass(type.name());
                return klass != null && klass.actorKind() != Ast.ActorKind.NONE;
            }
            current = current.aliasSource != null ? current.aliasSource : current.borrowSource;
        }
        return false;
    }

    private Ast.TypeRef readElement(Ast.Expr operand, Ast.TypeRef type, Scope scope) {
        if ((type != null && type.name().equals("fs.TextTail"))
                || operand instanceof Ast.MemberExpr endpoint && endpoint.receiver() instanceof Ast.NameExpr root
                && root.name().equals("stdio") && scope.lookup("stdio") == null
                && (endpoint.member().equals("in") || endpoint.member().equals("stdin"))) {
            return new Ast.TypeRef("Result", List.of(
                    new Ast.TypeRef("Option", List.of(Ast.TypeRef.simple("String")), false),
                    Ast.TypeRef.simple("IoError")), false);
        }
        return channelElementType(type);
    }

    private Ast.TypeRef channelElementType(Ast.TypeRef type) {
        if (type == null) return Ast.TypeRef.inferred();
        Ast.TypeRef concrete = type.isBorrow() ? type.borrowedTarget() : type;
        if (concrete.name().equals("Channel") && concrete.arguments().size() == 1) {
            return concrete.arguments().getFirst();
        }
        return Ast.TypeRef.inferred();
    }

    private List<CaptureSet> prepareDeferredSelectCaptures(
            Ast.SelectStmt selected,
            Scope outer) {
        ArrayList<CaptureSet> perArm =
                new ArrayList<>(selected.arms().size());
        CaptureSet union = new CaptureSet();

        for (Ast.SelectArm arm : selected.arms()) {
            CaptureSet captures = new CaptureSet();
            Set<String> locals = new HashSet<>();
            if (arm.bindingName() != null) locals.add(arm.bindingName());
            scanStatements(arm.body(), locals, outer, null, captures);
            perArm.add(captures);

            for (Capture capture : captures.values.values()) {
                union.add(capture.name, capture.source, capture.write);
            }
        }

        validateDeferredCaptures(union);
        return List.copyOf(perArm);
    }

    private static boolean isDirectActorSelfCapture(Capture capture) {
        // Caller additionally validates actor confinement. A user-created
        // alias rooted at self is still an ordinary borrowed local and must
        // never acquire mailbox self's extended lifetime.
        return capture.name.equals("self")
                && capture.source.origin == Origin.PARAM
                && capture.source.kind == ValueKind.MUT_BORROW;
    }

    /**
     * Minimal explicit forbidden-capability backstop for independently
     * scheduled Tasks. This is NOT a full nominal Send derivation. Future<T>
     * is intentionally not on this list: OresFuture is runtime-thread-safe,
     * cross-scheduler await is supported, and Future is affine so Task capture
     * transfers it with MOVE rather than copying cancellation/consumer authority.
     */
    /**
     * Conservative compiler-derived Send backstop for independently scheduled
     * Tasks. Owned data may move only when every statically visible component
     * is safe to transfer. Unknown/inferred values and first-class closures
     * remain fail-closed until they carry explicit Send provenance.
     *
     * <p>Future<T> is intentionally allowed: OresFuture is runtime-thread-safe,
     * the await graph is VM-wide, and Future is affine so Task capture uses
     * MOVE rather than duplicating cancellation/consumer authority.
     */
    /** Generic parameters of the function being checked that are bounded by Sendable. */
    private Set<String> sendableGenerics = Set.of();

    private boolean forbiddenTaskCapability(Ast.TypeRef type) {
        // TraceContext is safe to inherit; the mutable lexical span HANDLE is
        // not a Send capability even when its underlying IDs are immutable.
        if (type != null && type.name().equals("$TelemetrySpan")) return true;
        return forbiddenTaskCapability(type, new TaskCaptureProofBudget());
    }

    private boolean forbiddenTaskCapability(
            Ast.TypeRef type, TaskCaptureProofBudget budget) {
        return !taskCaptureCapabilities(
                type,
                java.util.Collections.newSetFromMap(
                        new IdentityHashMap<>()),
                budget, 0).send();
    }

    /**
     * Task-specific adapter over the language's canonical Send/Sync/Share
     * lattice. This keeps ownership capture admission aligned with
     * AutoTraitRules without weakening the stricter generic async-callable
     * boundary policy in TypeChecker.
     *
     * <p>Two runtime-owned handles intentionally differ from the closed
     * TypeAutoTraits table here:
     * <ul>
     *   <li>Future&lt;T&gt; is affine and may MOVE between Tasks when T is
     *       itself task-Send (Future&lt;void&gt; carries no payload).</li>
     *   <li>Channel&lt;T&gt; is an explicitly synchronized Copy handle and may
     *       cross Tasks when T is task-Send.</li>
     * </ul>
     * Unknown nominal/generic provenance fails closed.
     */
    // TypeRef shape checking precedes AutoTraitRules inference. Give this
    // upstream traversal its own *shared* budget so nested Option/Result,
    // tuples and nominal fields cannot exhaust the compiler stack or reset
    // limits for each child before reaching the canonical auto-trait lattice.
    private static final int TASK_CAPTURE_MAX_DEPTH = 128;
    private static final int TASK_CAPTURE_MAX_NODES = 4096;

    private static final class TaskCaptureProofBudget {
        private int remaining = TASK_CAPTURE_MAX_NODES;
        private boolean exhausted;
    }

    private AutoTraitRules.Capabilities taskCaptureCapabilities(
            Ast.TypeRef type,
            Set<Ast.ClassDecl> visitingClasses) {
        return taskCaptureCapabilities(
                type, visitingClasses, new TaskCaptureProofBudget(), 0);
    }

    private AutoTraitRules.Capabilities taskCaptureCapabilities(
            Ast.TypeRef type,
            Set<Ast.ClassDecl> visitingClasses,
            TaskCaptureProofBudget budget,
            int depth) {
        AutoTraitRules.Capabilities none =
                new AutoTraitRules.Capabilities(false, false, false);
        if (depth >= TASK_CAPTURE_MAX_DEPTH || budget.remaining-- <= 0) {
            budget.exhausted = true;
            return none;
        }
        AutoTraitRules.Capabilities scalar =
                AutoTraitRules.infer(AutoTraitRules.TypeModel.scalar());

        if (type == null || type.isBorrow() || type.inferArguments()
                || type.name().equals("$infer$")
                || type.isComplement()
                || type.isSequenceShape()
                || type.isRepeatExact()
                || type.isRepeatMany()
                || type.isNamedParameter()) {
            return none;
        }

        if (type.isStringLiteral() || type.isIntLiteral()
                || type.isBoolLiteral()) {
            // Literal metadata is compiler-created and never generic.
            // A fabricated $string$/$int$/$bool$ wrapper containing a
            // non-Send argument must not inherit scalar Send authority.
            return type.arguments().isEmpty() && !type.inferArguments()
                    ? scalar : none;
        }

        if (type.isUnion() || type.isTupleType()) {
            // A compiler-made union always has members. A synthetic,
            // zero-member union must not derive Send by vacuous truth.
            if (type.isUnion() && type.arguments().isEmpty()) return none;
            boolean send = true;
            boolean sync = true;
            boolean share = true;
            for (Ast.TypeRef member : type.arguments()) {
                AutoTraitRules.Capabilities child =
                        taskCaptureCapabilities(member, visitingClasses, budget, depth + 1);
                send &= child.send();
                sync &= child.sync();
                share &= child.share();
            }
            return new AutoTraitRules.Capabilities(send, sync, share);
        }

        if (type.isRecordType()) {
            // A readonly structural RECORD is a view. Field-wise Send only
            // proves its elements are transferable; it does not prove the
            // backing allocation is owned, frozen, or independent of actor
            // state. A proven owned struct can still move below, but records
            // need explicit snapshot/region provenance before Task transfer.
            return none;
        }

        if (type.isClosedAggregateType()) {
            boolean send = true;
            for (Ast.TypeRef member : type.aggregateMembers().values()) {
                AutoTraitRules.Capabilities child =
                        taskCaptureCapabilities(member, visitingClasses, budget, depth + 1);
                send &= child.send();
            }
            // Readonly structural metadata describes a view, not a frozen
            // backing allocation. Keep this independent Task admission gate
            // aligned with TypeAutoTraits and ThreadSafetyTraits.
            return new AutoTraitRules.Capabilities(send, false, false);
        }

        String name = type.name();
        // A `T: Sendable` parameter shadows any class or alias called T. It
        // may move, and nothing more is known about it.
        if (type.arguments().isEmpty() && sendableGenerics.contains(name)) {
            return new AutoTraitRules.Capabilities(true, false, false);
        }
        if (hasLocalTypeAliasNamed(name)) return none;
        Ast.ClassDecl declaredClass = findClass(name);
        if (declaredClass != null && java.util.Set.of(
                "ActorRef", "Future", "Channel", "SharedMutex", "ShardedCounter",
                "Option", "Result", "IteratorResult",
                "Array", "List", "Vector", "Slice",
                "FixedArray", "FixedList",
                "i8", "i16", "i32", "i64",
                "u8", "u16", "u32", "u64",
                "int", "uint", "bigint",
                "f32", "f64", "float", "decimal",
                "complex64", "complex128", "complex",
                "bool", "Bool", "string", "String",
                "Symbol", "$builtin$Symbol",
                "ActorId", "ActorKind",
                "OptionUnwrapError").contains(name)) return none;

        if (switch (name) {
            case "i8", "i16", "i32", "i64",
                    "u8", "u16", "u32", "u64",
                    "int", "uint", "bigint",
                    "f32", "f64", "float", "decimal",
                    "complex64", "complex128", "complex",
                    "bool", "Bool", "string", "String",
                    "Symbol", "$builtin$Symbol",
                    "ActorId", "ActorKind",
                    "OptionUnwrapError" -> true;
            default -> false;
        }) {
            return type.arguments().isEmpty() ? scalar : none;
        }

        if (name.equals("void") || name.equals("null")) {
            return none;
        }

        // ActorRef<T> is an explicit runtime-synchronized mailbox capability.
        // T is routing/protocol metadata, not embedded actor state.
        if (name.equals("ActorRef")) {
            return isVerifiedActorReference(type) ? scalar : none;
        }

        // A completed accept creates a uniquely owned NIO2 connection.
        // Independent tasks may MOVE (never Copy/Share) this exact handle.
        // The per-socket native runtime enforces one pending I/O operation
        // per direction; the caller loses the handle on task capture.
        if (name.equals("NioConnection")) {
            return type.arguments().isEmpty() && findClass("NioConnection") == null
                    ? new AutoTraitRules.Capabilities(true, false, false) : none;
        }
        // A BinaryFile handle is affine like a socket: one owning task.
        if (name.equals("BinaryFile")) {
            return type.arguments().isEmpty() && declaredClass == null
                    ? new AutoTraitRules.Capabilities(true, false, false) : none;
        }
        // Split halves are affine like the connection they came from.
        if (name.equals("NioReader") || name.equals("NioWriter")) {
            return type.arguments().isEmpty() && declaredClass == null
                    ? new AutoTraitRules.Capabilities(true, false, false) : none;
        }

        // Bytes v1 is an immutable, move-only owned byte string.
        if (name.equals("Bytes") && declaredClass == null) {
            return type.arguments().isEmpty() && !type.inferArguments()
                    ? new AutoTraitRules.Capabilities(true, false, false) : none;
        }

        // A typed Map owns its keys and values: moving the map moves them.
        if (name.equals("Map") && declaredClass == null) {
            if (type.arguments().size() != 2) return none;
            boolean send = taskCaptureCapabilities(
                            type.arguments().get(0), visitingClasses).send()
                    && taskCaptureCapabilities(
                            type.arguments().get(1), visitingClasses).send();
            return new AutoTraitRules.Capabilities(send, false, false);
        }

        // Source Tuple[T1, T2, ...] encodes its finite elements in a single
        // $shape$ argument (not generic positional arguments). Send/Sync/Share
        // hold only if every element has them; repetition shapes fail closed.
        // (Recursive tuple Send, as proposed in #2930.)
        if (name.equals("Tuple") && declaredClass == null) {
            if (type.arguments().size() != 1
                    || !type.arguments().getFirst().isSequenceShape()) {
                return none;
            }
            List<Ast.TypeRef> fields = type.arguments().getFirst().arguments();
            if (fields.isEmpty()) return none;
            boolean send = true;
            boolean sync = true;
            boolean share = true;
            for (Ast.TypeRef field : fields) {
                if (field.isRepeatExact() || field.isRepeatMany()) return none;
                AutoTraitRules.Capabilities child =
                        taskCaptureCapabilities(field, visitingClasses);
                send &= child.send();
                sync &= child.sync();
                share &= child.share();
            }
            return new AutoTraitRules.Capabilities(send, sync, share);
        }

        // checkArgument proved that the function holds only copied, task-safe captures.
        if (sendableShape(type) != null) return new AutoTraitRules.Capabilities(true, false, false);

        // Task-owned authority and actor-turn/foreign capabilities do not
        // become Send merely by being wrapped in an owned binding.
        if (switch (name) {
            case "Task", "TaskHandle", "TaskScope",
                    "MutexGuard",
                    "Fnc", "Function", "susp",
                    "ActorMail", "ActorOutput", "ActorOutputStream", "PipeHandle",
                    "TaskFuture", "TcpConnection", "HttpExchange", "HttpServer",
                    "HttpHandler", "HttpRequest", "HttpResponse", "HttpResponseDraft",
                    "SelectCase", "SelectSet", "SelectPlan", "DynamicSelectPlan", "SelectResult",
                    "Iterator", "AsyncIterator" -> true;
            default -> false;
        }) {
            return none;
        }

        if (CoreTypeRegistry.coreSumCarrier(name, type.arguments().size())
                && name.equals("Option")) {
            return taskCaptureCapabilities(
                    type.arguments().getFirst(), visitingClasses, budget, depth + 1);
        }
        if (name.equals("IteratorResult")) {
            return type.arguments().size() == 1
                    ? taskCaptureCapabilities(type.arguments().getFirst(), visitingClasses, budget, depth + 1)
                    : none;
        }
        if (CoreTypeRegistry.coreSumCarrier(name, type.arguments().size())
                && name.equals("Result")) {
            
            AutoTraitRules.Capabilities left =
                    taskCaptureCapabilities(type.arguments().get(0), visitingClasses, budget, depth + 1);
            AutoTraitRules.Capabilities right =
                    taskCaptureCapabilities(type.arguments().get(1), visitingClasses, budget, depth + 1);
            return new AutoTraitRules.Capabilities(
                    left.send() && right.send(),
                    left.sync() && right.sync(),
                    left.share() && right.share());
        }

        if (name.equals("Future")) {
            if (type.arguments().size() != 1) return none;
            Ast.TypeRef payload = type.arguments().getFirst();
            // Only the exact unshadowed void primitive is an empty result.
            // Malformed void<T> or aliased/nominal "void" is not proof of
            // an empty, Send-safe payload.
            boolean emptyPayload = payload.name().equals("void")
                    && payload.arguments().isEmpty()
                    && !payload.inferArguments()
                    && !hasLocalTypeAliasNamed("void")
                    && findClass("void") == null;
            boolean payloadSend = emptyPayload
                    || taskCaptureCapabilities(payload, visitingClasses, budget, depth + 1).send();
            return new AutoTraitRules.Capabilities(
                    payloadSend, false, false);
        }

        if (name.equals("Channel")) {
            if (type.arguments().size() != 1) return none;
            AutoTraitRules.Capabilities payload =
                    taskCaptureCapabilities(type.arguments().getFirst(), visitingClasses, budget, depth + 1);
            return payload.send()
                    ? new AutoTraitRules.Capabilities(true, true, true)
                    : none;
        }

        if (name.equals("SharedMutex")) {
            if (type.arguments().size() != 1) return none;
            AutoTraitRules.Capabilities payload =
                    taskCaptureCapabilities(type.arguments().getFirst(), visitingClasses, budget, depth + 1);
            return payload.send()
                    ? new AutoTraitRules.Capabilities(true, true, true)
                    : none;
        }

        if (name.equals("ShardedCounter")) {
            return isShardedCounterType(type)
                    ? new AutoTraitRules.Capabilities(true, true, false) : none;
        }

        // The builtin Mutex is confined to its creating domain, so a task can never
        // capture it; see TypeAutoTraits. A user class named Mutex is handled below.
        if (name.equals("Mutex") && declaredClass == null) return none;

        // User classes with builtin-looking names follow their declared class
        // layout where TypeChecker permits that shadowing (Box/Arc/etc.).
        AutoTraitRules.Kind wrapperKind = switch (name) {
            case "Box" -> AutoTraitRules.Kind.BOX;
            case "Arc" -> AutoTraitRules.Kind.ARC;
            case "Weak" -> AutoTraitRules.Kind.WEAK;
            case "Rc" -> AutoTraitRules.Kind.RC;
            case "RefCell" -> AutoTraitRules.Kind.REFCELL;
            case "Mutex" -> AutoTraitRules.Kind.MUTEX;
            case "RwLock" -> AutoTraitRules.Kind.RWLOCK;
            default -> null;
        };
        if (wrapperKind != null && declaredClass == null) {
            if (type.arguments().size() != 1) return none;
            AutoTraitRules.Capabilities child =
                    taskCaptureCapabilities(type.arguments().getFirst(), visitingClasses, budget, depth + 1);
            AutoTraitRules.TypeModel childModel =
                    TypeAutoTraits.modelFromCapabilities(child);
            boolean shareableDomain =
                    wrapperKind == AutoTraitRules.Kind.ARC
                            || wrapperKind == AutoTraitRules.Kind.WEAK;
            return AutoTraitRules.infer(
                    AutoTraitRules.TypeModel.wrapped(
                            wrapperKind,
                            childModel,
                            shareableDomain));
        }

        if (switch (name) {
            case "Array", "List", "Vector",
                    "Slice", "FixedArray", "FixedList" -> true;
            default -> false;
        }) {
            if (type.arguments().size() != 1) return none;
            AutoTraitRules.Capabilities element =
                    taskCaptureCapabilities(type.arguments().getFirst(), visitingClasses, budget, depth + 1);
            // Mutable sequence ownership may move when elements are Send, but
            // the sequence itself is not implicitly Sync/Share.
            return new AutoTraitRules.Capabilities(
                    element.send(), false, false);
        }

        Ast.ClassDecl klass = declaredClass;
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE) {
            // Includes unresolved generic parameters (for example T), opaque
            // imported/foreign nominals without linked layout, and actor
            // instances. All require explicit provenance before Task transfer.
            return none;
        }

        if (!visitingClasses.add(klass)) {
            // A nominal cycle is not a Send proof. In particular, a generic
            // recursion can revisit the SAME declaration with DIFFERENT
            // type arguments and hide a nested non-Send capability:
            // Node<T> -> Node<Rc<T>>. Until we have a coinductive proof
            // keyed by fully substituted nominal instantiations, reject.
            // Recursive values may still be represented via checked
            // indirections; never infer safety from class identity alone.
            return none;
        }
        try {
            if (type.arguments().size()
                    != klass.genericParameters().size()) {
                return none;
            }

            for (ResolvedField field : effectiveFieldTargets(
                    klass, type, new LinkedHashSet<>())) {
                Ast.TypeRef fieldType = substituteType(
                        ownershipFieldType(field.field()),
                        genericBindings(
                                field.owner().genericParameters(),
                                field.ownerType().arguments()));
                if (!taskCaptureCapabilities(fieldType, visitingClasses, budget, depth + 1).send()) {
                    return none;
                }
            }
            return new AutoTraitRules.Capabilities(true, false, false);
        } finally {
            visitingClasses.remove(klass);
        }
    }

    private void validateDeferredCaptures(CaptureSet union) {
        for (Capture capture : union.values.values()) {
            VarState source = capture.source;
            source.debugName = capture.name;
            requireUsable(source, capture.name, capture.write);

            // Only the canonical actor self capability can cross actor turns.
            // Borrowed aliases of self follow ordinary lexical lifetime rules.
            if (isDirectActorSelfCapture(capture) && isActorConfinedBorrow(source)) continue;

            if (source.kind == ValueKind.IMM_BORROW
                    || source.kind == ValueKind.MUT_BORROW
                    || containsBorrowType(source.type)) {
                throw error(E_TASK_CAPTURE, "deferred task/continuation cannot capture borrowed value '"
                        + capture.name
                        + "'; capture owned data or actor self instead");
            }
            if (containsMutexGuardType(source.type)) {
                throw error(E_TASK_CAPTURE, "deferred task/continuation cannot capture guard-bearing value '"
                        + capture.name + "'");
            }

            if (capture.write) {
                if (!source.mutable && !source.rebindable) {
                    throw error(E_TASK_CAPTURE, "deferred task/continuation cannot write read-only capture '"
                            + capture.name + "'");
                }
                if (source.immutableBorrows > 0 || source.mutableBorrowed) {
                    throw error(E_TASK_CAPTURE, "deferred task/continuation cannot capture '"
                            + capture.name + "' mutably while borrowed");
                }
                move(source, capture.name);
            } else if (capture.consume || source.kind == ValueKind.MOVE_ONLY) {
                // Registration owns an explicitly consumed value immediately,
                // including Copy values named by rt take. Consumption is not a
                // write, so fixed/const bindings remain valid transfer sources.
                move(source, capture.name);
            }
        }
    }

    private Scope deferredSelectArmScope(CaptureSet captures) {
        Scope continuation = new Scope(null);
        for (Capture capture : captures.values.values()) {
            VarState source = capture.source;

            if (isDirectActorSelfCapture(capture) && isActorConfinedBorrow(source)) {
                VarState self = new VarState(
                        source.type,
                        false,
                        ValueKind.MUT_BORROW,
                        Origin.PARAM);
                continuation.define(capture.name, self);
                continue;
            }

            continuation.define(
                    capture.name,
                    capturedState(
                            source,
                            capture.write && source.mutable,
                            capture.write && source.rebindable,
                            source.kind));
        }
        return continuation;
    }

    /**
     * Captured const selectors keep the same compile-time proof as their lexical
     * source. Only CONST bindings ever carry this metadata, so copying it cannot
     * make a writable/rebindable selector stale.
     */
    private VarState capturedState(
            VarState source,
            boolean mutable,
            boolean rebindable,
            ValueKind kind) {
        VarState captured = new VarState(
                source.type, mutable, rebindable, kind, Origin.CAPTURE);
        captured.computedIndexConstant = source.computedIndexConstant;
        captured.readOnlyParameter = source.readOnlyParameter;
        return captured;
    }

    private Ast.TypeRef indexedElementType(
            Ast.IndexExpr indexed, Ast.TypeRef receiverType, Scope scope) {
        if (receiverType == null) return Ast.TypeRef.inferred();
        Ast.TypeRef concrete = receiverType.isBorrow()
                ? receiverType.borrowedTarget() : receiverType;

        Object constantIndex = computedIndexConstant(indexed.index(), scope);

        // A Map indexed read is a borrowed observation of one scalar value,
        // never an implicit move of its backing storage or another actor's state.
        // TypeChecker proves key compatibility; the ownership checker must
        // independently refuse unproved key/value graphs.
        if (concrete.name().equals("Map") && !concrete.inferArguments()
                && concrete.arguments().size() == 2) {
            Ast.TypeRef key = concrete.arguments().get(0);
            Ast.TypeRef value = concrete.arguments().get(1);
            boolean validKey = !key.inferArguments() && key.arguments().isEmpty()
                    && java.util.Set.of("string", "String", "Symbol", "Bytes").contains(key.name());
            boolean validValue = !value.inferArguments() && value.arguments().isEmpty()
                    && java.util.Set.of("int", "bool", "Bool", "string", "String", "Symbol")
                            .contains(value.name());
            if (!validKey || !validValue || kindOfType(value) != ValueKind.COPY) {
                throw error(E_UNSUPPORTED, "Map indexed read requires proven owned copyable scalar domains");
            }
            return value;
        }

        // A direct structural parameter is an immutable view of its declared
        // interface. Recover only the closed, non-generic scalar field domain;
        // never infer an owned result from an unknown or move-only field.
        if (indexed.receiver() instanceof Ast.NameExpr name) {
            VarState view = scope.lookup(name.name());
            Ast.InterfaceDecl contract = findInterface(concrete.name());
            if (view != null && view.origin == Origin.PARAM
                    && view.kind == ValueKind.IMM_BORROW && !view.type.isBorrow()
                    && view.type.equals(concrete) && contract != null
                    && contract.declarationKind() == Ast.InterfaceKind.INTERFACE
                    && contract.parents().isEmpty() && contract.genericParameters().isEmpty()
                    && concrete.arguments().isEmpty() && !concrete.inferArguments()
                    && findClass(concrete.name()) == null && !hasLocalTypeAliasNamed(concrete.name())) {
                Map<String, Ast.TypeRef> fields = new LinkedHashMap<>();
                for (Ast.InterfaceMember member : contract.members()) {
                    if (!(member instanceof Ast.InterfaceFieldDecl field)) continue;
                    if (fields.putIfAbsent(field.name(), field.type()) != null)
                        return Ast.TypeRef.inferred();
                }
                if (constantIndex instanceof String key) {
                    Ast.TypeRef selected = fields.get(key);
                    return isPrimitiveCopyType(selected) && isCopyType(selected)
                            ? selected : Ast.TypeRef.inferred();
                }
                if (fields.isEmpty() || !fields.values().stream()
                        .allMatch(t -> isPrimitiveCopyType(t) && isCopyType(t)))
                    return Ast.TypeRef.inferred();
                return Ast.TypeRef.union(new ArrayList<>(fields.values()));
            }
        }

        if (concrete.isClosedAggregateType()) {
            Map<String, Ast.TypeRef> members = concrete.aggregateMembers();
            if (constantIndex instanceof String key) {
                return members.getOrDefault(key, Ast.TypeRef.inferred());
            }
            if (members.isEmpty()) return Ast.TypeRef.inferred();
            return Ast.TypeRef.union(new ArrayList<>(members.values()));
        }

        if (concrete.isTupleType()) {
            if (constantIndex instanceof Long raw
                    && raw >= 0 && raw < concrete.arguments().size()) {
                return concrete.arguments().get(raw.intValue());
            }
            if (concrete.arguments().isEmpty()) return Ast.TypeRef.inferred();
            return Ast.TypeRef.union(concrete.arguments());
        }

        if ((concrete.name().equals("Array") || concrete.name().equals("List"))
                && concrete.arguments().size() == 1) {
            Ast.TypeRef element = concrete.arguments().getFirst();
            // Canonical rank-one Array[T]/List[T] uses a sequence-shape
            // wrapper in the AST. Recover only a proven primitive Copy
            // element; the wrapper is not itself the value being indexed.
            // Do not flatten repeated, heterogeneous, named-metadata,
            // multidimensional, shadowed or move-only collection shapes.
            if (element.isSequenceShape() && element.arguments().size() == 1
                    && !concrete.inferArguments()
                    && findClass(concrete.name()) == null
                    && !hasLocalTypeAliasNamed(concrete.name())) {
                Ast.TypeRef scalar = element.arguments().getFirst();
                if (isPrimitiveCopyType(scalar) && isCopyType(scalar)) return scalar;
            }
            return element;
        }

        Ast.ClassDecl klass = findClass(concrete.name());
        if (klass != null) {
            if (constantIndex instanceof String key) {
                ResolvedField target = findFieldTarget(
                        klass, concrete, key, new LinkedHashSet<>());
                if (target == null) return Ast.TypeRef.inferred();
                return substituteType(
                        ownershipFieldType(target.field()),
                        genericBindings(
                                target.owner().genericParameters(),
                                target.ownerType().arguments()));
            }
            List<Ast.TypeRef> fields = new ArrayList<>();
            for (ResolvedField field : effectiveFieldTargets(
                    klass, concrete, new LinkedHashSet<>())) {
                fields.add(substituteType(
                        ownershipFieldType(field.field()),
                        genericBindings(
                                field.owner().genericParameters(),
                                field.ownerType().arguments())));
            }
            return fields.isEmpty() ? Ast.TypeRef.inferred() : Ast.TypeRef.union(fields);
        }

        return collectionElementType(concrete);
    }

    private Ast.TypeRef collectionElementType(Ast.TypeRef type) {
        if (type == null) return Ast.TypeRef.inferred();
        Ast.TypeRef concrete = type.isBorrow() ? type.borrowedTarget() : type;
        if ((concrete.name().equals("Array") || concrete.name().equals("List"))
                && concrete.arguments().size() == 1) {
            return concrete.arguments().getFirst();
        }
        if (concrete.isTupleType() && !concrete.arguments().isEmpty()) {
            Ast.TypeRef first = concrete.arguments().getFirst();
            boolean same = concrete.arguments().stream().allMatch(first::equals);
            return same ? first : Ast.TypeRef.inferred();
        }
        return Ast.TypeRef.inferred();
    }

    private Ast.TypeRef sequenceDestructureBindingType(Ast.TypeRef source, int index, boolean rest) {
        if (source == null) return Ast.TypeRef.inferred();
        Ast.TypeRef concrete = source.isBorrow() ? source.borrowedTarget() : source;

        if (concrete.isUnion()) {
            List<Ast.TypeRef> alternatives = concrete.arguments().stream()
                    .map(option -> sequenceDestructureBindingType(option, index, rest))
                    .toList();
            if (alternatives.stream().anyMatch(type -> type.name().equals("$infer$"))) {
                return Ast.TypeRef.inferred();
            }
            return Ast.TypeRef.union(alternatives);
        }

        Ast.TypeRef iterableShape = sequenceDestructureSourceType(concrete);
        if (!iterableShape.equals(concrete)) {
            return sequenceDestructureBindingType(iterableShape, index, rest);
        }

        // Source spelling Tuple[T0, T1, ...] carries its elements in one
        // $shape$ argument. Bind each element at ITS type, so a scalar element
        // stays Copy even when a sibling element (e.g. Bytes) is move-only.
        if (concrete.name().equals("Tuple") && findClass("Tuple") == null
                && concrete.arguments().size() == 1
                && concrete.arguments().getFirst().isSequenceShape()) {
            List<Ast.TypeRef> fields = concrete.arguments().getFirst().arguments();
            if (fields.stream().anyMatch(field -> field.isRepeatExact() || field.isRepeatMany())) {
                return Ast.TypeRef.inferred();
            }
            return sequenceDestructureBindingType(Ast.TypeRef.tupleType(fields), index, rest);
        }

        if (concrete.isTupleType()) {
            if (rest) {
                if (index > concrete.arguments().size()) return Ast.TypeRef.inferred();
                return Ast.TypeRef.tupleType(concrete.arguments().subList(index, concrete.arguments().size()));
            }
            if (index < concrete.arguments().size()) return concrete.arguments().get(index);
            return Ast.TypeRef.inferred();
        }

        if ((concrete.name().equals("Array") || concrete.name().equals("List"))
                && concrete.arguments().size() == 1) {
            return rest ? concrete : concrete.arguments().getFirst();
        }
        return Ast.TypeRef.inferred();
    }

    private Ast.TypeRef sequenceDestructureSourceType(Ast.TypeRef source) {
        Ast.TypeRef concrete = source.isBorrow() ? source.borrowedTarget() : source;
        Ast.ClassDecl klass = findClass(concrete.name());
        if (klass == null) return concrete;

        ResolvedMethod iterator =
                findMethodTarget(klass, concrete, "Symbol.iterator", 0, new LinkedHashSet<>());
        if (iterator == null) return concrete;

        Ast.TypeRef result = substituteType(
                iterator.method().returnType(),
                genericBindings(iterator.owner().genericParameters(), iterator.ownerType().arguments()));
        if (result == null) return Ast.TypeRef.inferred();
        if (result.isTupleType()) return result;
        if ((result.name().equals("Array") || result.name().equals("List"))
                && result.arguments().size() == 1) {
            return result;
        }
        return Ast.TypeRef.inferred();
    }

    // The synchronous sequence binder copies scalar elements and constructs a
    // fresh ArrayList for the rest. Admit only a direct known builtin Array
    // field of an explicit incoming shared borrow; never reinterpret an
    // arbitrary iterator, owned result, mutable loan or non-Copy element.
    /**
     * `const {id} = holder` copies when every selected class field is Copy:
     * nothing leaves the owner, so the owner stays usable.
     */
    private boolean copyOnlyClassDestructure(Ast.DestructureStmt stmt, Scope scope) {
        if (stmt.kind() != Ast.DestructureKind.OBJECT
                || !(stmt.initializer() instanceof Ast.NameExpr name)) return false;
        VarState root = scope.lookup(name.name());
        if (root == null || root.type == null || root.type.isBorrow()
                || findClass(root.type.name()) == null || hasLocalTypeAliasNamed(root.type.name())) return false;
        for (int i = 0; i < stmt.bindings().size(); i++) {
            Ast.DestructureBinding binding = stmt.bindings().get(i);
            if (binding.rest()) return false;
            if (!binding.isDiscard()
                    && !isPrimitiveCopyType(destructureBindingType(stmt, root.type, i, binding.name()))) return false;
        }
        return true;
    }

    private boolean scalarArraySnapshotDestructure(Ast.DestructureStmt stmt, Scope scope) {
        if (stmt.kind() != Ast.DestructureKind.SEQUENCE
                || !(stmt.initializer() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr name)) return false;
        VarState root = scope.lookup(name.name());
        if (!isIncomingBorrow(root) || !root.type.isBorrow() || root.type.mutableBorrow()
                || isActorConfinedBorrow(root) || isScopedMutexReceiver(root)) return false;
        Ast.TypeRef owner = root.type.borrowedTarget();
        Ast.ClassDecl klass = findClass(owner.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE
                || !klass.genericParameters().isEmpty() || !owner.arguments().isEmpty()
                || hasLocalTypeAliasNamed(owner.name())) return false;
        ResolvedField field = findFieldTarget(klass, owner, member.member(), new LinkedHashSet<>());
        if (field == null || field.owner() != klass
                || field.field().visibility() != Ast.Visibility.PUBLIC) return false;
        Ast.TypeRef array = ownershipFieldType(field.field());
        return !array.isBorrow() && !array.inferArguments()
                && array.name().equals("Array") && array.arguments().size() == 1
                && findClass("Array") == null && !hasLocalTypeAliasNamed("Array")
                && isPrimitiveCopyType(array.arguments().getFirst())
                && isCopyType(array.arguments().getFirst());
    }

    private Ast.TypeRef destructureBindingType(Ast.DestructureStmt destructure, Ast.TypeRef source, int index, String name) {
        if (source == null) return Ast.TypeRef.inferred();
        Ast.DestructureBinding binding = destructure.bindings().get(index);
        if (destructure.kind() == Ast.DestructureKind.SEQUENCE) {
            return sequenceDestructureBindingType(source, index, binding.rest());
        } else {
            Ast.TypeRef concrete = source.isBorrow() ? source.borrowedTarget() : source;

            if (binding.rest()) {
                if (concrete.isUnion()) {
                    List<Ast.TypeRef> alternatives = concrete.arguments().stream()
                            .map(option -> objectRestBindingType(option, destructure.bindings()))
                            .toList();
                    if (alternatives.stream().anyMatch(type -> type.name().equals("$infer$"))) {
                        return Ast.TypeRef.inferred();
                    }
                    return Ast.TypeRef.union(alternatives);
                }
                return objectRestBindingType(concrete, destructure.bindings());
            }

            if (concrete.isUnion()) {
                List<Ast.TypeRef> alternatives = concrete.arguments().stream()
                        .map(option -> objectMemberBindingType(option, name))
                        .toList();
                if (alternatives.stream().anyMatch(type -> type.name().equals("$infer$"))) {
                    return Ast.TypeRef.inferred();
                }
                return Ast.TypeRef.union(alternatives);
            }
            return objectMemberBindingType(concrete, name);
        }
    }

    private Ast.TypeRef objectRestBindingType(Ast.TypeRef source, List<Ast.DestructureBinding> bindings) {
        Ast.TypeRef concrete = source.isBorrow() ? source.borrowedTarget() : source;
        if (!concrete.isClosedAggregateType()) return Ast.TypeRef.inferred();

        Map<String, Ast.TypeRef> remainder = new LinkedHashMap<>(concrete.aggregateMembers());
        for (Ast.DestructureBinding binding : bindings) {
            if (!binding.rest() && !binding.isDiscard()) remainder.remove(binding.name());
        }
        // Removing fields from a concrete struct no longer denotes that exact
        // struct type. The rest projection is therefore a structural record.
        return concrete.isReadonlyRecordType() || concrete.isStructType()
                ? Ast.TypeRef.readonlyRecordType(remainder)
                : Ast.TypeRef.recordType(remainder);
    }

    private Ast.TypeRef objectMemberBindingType(Ast.TypeRef concrete, String name) {
        if (concrete.isBorrow()) concrete = concrete.borrowedTarget();
        if (concrete.isClosedAggregateType()) {
            Ast.TypeRef member = concrete.aggregateMembers().get(name);
            if (member != null) return member;
        }
        Ast.ClassDecl klass = findClass(concrete.name());
        if (klass != null) {
            ResolvedField target = findFieldTarget(klass, concrete, name, new LinkedHashSet<>());
            if (target != null && target.field().visibility() == Ast.Visibility.PUBLIC) {
                return substituteType(
                        ownershipFieldType(target.field()),
                        genericBindings(target.owner().genericParameters(), target.ownerType().arguments()));
            }
        }
        return Ast.TypeRef.inferred();
    }

    private Ast.TypeRef callableResultType(
            Ast.TypeRef result,
            boolean async,
            boolean generator) {
        if (generator) {
            Ast.TypeRef element = generatorYieldType(result, async);
            return new Ast.TypeRef(
                    async ? "AsyncIterator" : "Iterator",
                    List.of(element),
                    false);
        }
        if (async) return new Ast.TypeRef("Future", List.of(result), false);
        return result;
    }

    private Ast.TypeRef generatorYieldType(Ast.TypeRef result, boolean async) {
        if (result != null && result.arguments().size() == 1) {
            boolean syncProtocol =
                    result.name().equals("Iterator") || result.name().equals("Generator");
            boolean asyncProtocol =
                    result.name().equals("AsyncIterator") || result.name().equals("AsyncGenerator");
            if ((async && asyncProtocol) || (!async && syncProtocol)) {
                return result.arguments().getFirst();
            }
        }
        return result;
    }

    /** An object without `[Symbol.asyncIterator]()` is pulled with `next()`, see {@link Ast.ForAwaitPull}. */
    private Ast.TypeRef asyncElementType(Ast.TypeRef source, Scope scope) {
        Ast.TypeRef known = iterableElementType(source, true);
        if (!known.equals(Ast.TypeRef.inferred()) || source == null) return known;
        Ast.ClassDecl klass = findClass((source.isBorrow() ? source.borrowedTarget() : source).name());
        if (klass == null || klass.methods().stream().noneMatch(method ->
                method.name().equals("next") && method.arity() == 0 && method.suspends())) return known;
        Ast.TypeRef step = typeOfPull(Ast.ForAwaitPull.STEP, source, scope);
        Ast.TypeRef item = typeOfPull(Ast.ForAwaitPull.ITEM, step, scope);
        return item != null && item.name().equals("Option") && item.arguments().size() == 1
                ? item.arguments().getFirst() : known;
    }

    private Ast.TypeRef typeOfPull(Ast.Expr pull, Ast.TypeRef of, Scope scope) {
        Scope pulling = new Scope(scope);
        pulling.define(Ast.ForAwaitPull.SOURCE, new VarState(of, false, false, kindOfType(of), Origin.LOCAL));
        return checkExpr(pull, pulling, false).type;
    }

    /** The element type of an array whose objects are stored in columns, or null. */
    private Ast.TypeRef invertedElement(Ast.TypeRef array) {
        if (array != null && array.isBorrow()) array = array.borrowedTarget();
        if (array == null || array.arguments().size() != 1
                || !Set.of("Array", "List", "Vector").contains(array.name())) return null;
        Ast.ClassDecl klass = findClass(array.arguments().getFirst().name());
        return klass != null && TypeChecker.isInverted(klass) ? array.arguments().getFirst() : null;
    }

    private Ast.TypeRef iterableElementType(Ast.TypeRef iterableType, boolean asyncIteration) {
        if (iterableType == null) return Ast.TypeRef.inferred();
        Ast.TypeRef concrete = iterableType.isBorrow() ? iterableType.borrowedTarget() : iterableType;
        if (asyncIteration && (concrete.name().equals("AsyncGenerator") || concrete.name().equals("AsyncIterator"))
                && concrete.arguments().size() == 1) {
            return concrete.arguments().getFirst();
        }
        // VM-native ActorOutputStream<T> yields ActorOutput<T>. The emitted
        // payload may still be dynamically typed: preserving the envelope's
        // nominal origin does not certify a projected payload borrow.
        if (asyncIteration && concrete.name().equals("ActorOutputStream")
                && concrete.arguments().size() == 1
                && findClass("ActorOutputStream") == null
                && !hasLocalTypeAliasNamed("ActorOutputStream")
                && findClass("ActorOutput") == null
                && !hasLocalTypeAliasNamed("ActorOutput")) {
            return new Ast.TypeRef(
                    "ActorOutput", List.of(concrete.arguments().getFirst()), false);
        }
        if ((concrete.name().equals("Array") || concrete.name().equals("List")
                        || concrete.name().equals("Generator") || concrete.name().equals("Iterator"))
                && concrete.arguments().size() == 1) {
            return concrete.arguments().getFirst();
        }
        if (concrete.isTupleType() && !concrete.arguments().isEmpty()) {
            Ast.TypeRef first = concrete.arguments().getFirst();
            return concrete.arguments().stream().allMatch(first::equals)
                    ? first
                    : Ast.TypeRef.inferred();
        }
        Ast.TypeRef sequence = sequenceDestructureSourceType(concrete);
        if (!sequence.equals(concrete)) return iterableElementType(sequence, asyncIteration);
        return Ast.TypeRef.inferred();
    }

    /**
     * A dispatch result has no branch-specific lifetime witness in the
     * current AST evaluator ABI. Never erase a loan at a value join or
     * publish an owned result until the branch-aware loan CFG exists.
     */
    private void requireOwnedDispatchResult(ValueInfo value, String construct) {
        if (isBorrowValue(value) || value.borrowSource != null || containsBorrowType(value.type)) {
            throw error(E_LIFETIME, construct
                    + " cannot return a borrowed branch-local value (including nested borrows)");
        }
    }

    /** Every predecessor contributes to the joined ownership classification. */
    private ValueInfo joinOwnedDispatchResults(ValueInfo left, ValueInfo right) {
        return new ValueInfo(joinConditionalType(left.type, right.type),
                left.kind == ValueKind.COPY && right.kind == ValueKind.COPY
                        ? ValueKind.COPY : ValueKind.MOVE_ONLY, null);
    }

    private Ast.TypeRef joinConditionalType(Ast.TypeRef left, Ast.TypeRef right) {
        if (left == null) return right == null ? Ast.TypeRef.inferred() : right;
        if (right == null) return left;
        if (left.equals(right)) return left;
        if (left.name().equals("$infer$")) return right;
        if (right.name().equals("$infer$")) return left;
        return Ast.TypeRef.union(List.of(left, right));
    }

    private ValueKind kindOfType(Ast.TypeRef type) {
        if (type == null) return ValueKind.MOVE_ONLY;
        if (type.isBorrow()) return type.mutableBorrow() ? ValueKind.MUT_BORROW : ValueKind.IMM_BORROW;
        return isCopyType(type) ? ValueKind.COPY : ValueKind.MOVE_ONLY;
    }

    private boolean isPrimitiveCopyType(Ast.TypeRef type) {
        if (type == null || type.isBorrow() || !type.arguments().isEmpty()) return false;
        return switch (type.name()) {
            case "i8","i16","i32","i64","u8","u16","u32","u64","int","uint","bigint",
                    "f32","f64","float","decimal","complex64","complex128","complex",
                    "bool","Bool","string","String" -> true;
            default -> false;
        };
    }

    /**
     * A mailbox handle's nominal type is Copy/Send only when the target is
     * a linked or locally checked actor declaration, never merely because
     * the identifier is spelled ActorRef. Used identically for the base
     * ownership Copy classifier and the independent Task Send proof.
     */
    /** The initializer of the local binding being checked. A plain field read there is a view, not a move. */
    private Ast.Expr localFieldView;

    /** The fields of an inline struct or record type, or of a {@code define struct} that names one; otherwise null. */
    private Ast.TypeRef declaredStruct(Ast.TypeRef type) {
        Ast.TypeRef current = type;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current.isClosedAggregateType()) return current;
            if (current.isBorrow() || !current.arguments().isEmpty() || findClass(current.name()) != null) return null;
            Ast.TypeRef target = null;
            for (Ast.ModuleDecl module : checkedProgram.modules()) {
                for (Ast.Decl declaration : module.declarations()) {
                    if (!(declaration instanceof Ast.TypeAliasDecl alias) || !alias.name().equals(current.name())) continue;
                    // Two modules may use one name; then this lookup cannot tell which is meant.
                    if (target != null || !alias.genericParameters().isEmpty()) return null;
                    target = alias.target();
                }
            }
            current = target;
        }
        return null;
    }

    /** Whether {@code type} is a function type, also through a {@code susp} marker or an alias. */
    private boolean isFunctionValueType(Ast.TypeRef type) {
        Ast.TypeRef current = type;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current.suspendingShape() != null) return true;
            if (!current.arguments().isEmpty()) {
                return (current.name().equals("Fnc") || current.name().equals("Function"))
                        && findClass(current.name()) == null;
            }
            Ast.TypeRef target = null;
            for (Ast.ModuleDecl module : checkedProgram.modules()) {
                for (Ast.Decl declaration : module.declarations()) {
                    if (!(declaration instanceof Ast.TypeAliasDecl alias) || !alias.name().equals(current.name())) continue;
                    // Two modules may use one name; then this lookup cannot tell which is meant.
                    if (target != null || !alias.genericParameters().isEmpty()) return false;
                    target = alias.target();
                }
            }
            current = target;
        }
        return false;
    }

    private boolean hasLocalTypeAliasNamed(String name) {
        for (Ast.ModuleDecl module : checkedProgram.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.TypeAliasDecl alias
                        && alias.name().equals(name)) return true;
            }
        }
        return false;
    }

    private boolean isVerifiedActorReference(Ast.TypeRef type) {
        if (type == null || type.isBorrow()
                || !type.name().equals("ActorRef")
                || type.inferArguments()
                || type.arguments().size() != 1
                || findClass("ActorRef") != null
                || hasLocalTypeAliasNamed("ActorRef")) {
            return false;
        }
        Ast.TypeRef target = type.arguments().getFirst();
        if (target.isBorrow() || target.inferArguments()
                || !target.arguments().isEmpty()
                || target.isComplement() || target.isUnion()
                || target.isTupleType() || target.isClosedAggregateType()) {
            return false;
        }
        if (hasLocalTypeAliasNamed(target.name())) return false;
        Ast.ClassDecl actorTarget = findClass(target.name());
        return actorTarget != null
                && actorTarget.actorKind() != Ast.ActorKind.NONE;
    }

    // Forward-port the missing collection-read part of #644. A get()
    // does not invalidate its containing slot; wrapping it in a cast or a
    // value-dispatch expression cannot establish unique ownership.
    private boolean hasUnprovenCollectionRead(Ast.Expr expression, Scope scope, int depth) {
        if (depth > 64) return true;
        if (expression instanceof Ast.CastExpr cast)
            return hasUnprovenCollectionRead(cast.value(), scope, depth + 1);
        if (expression instanceof Ast.SpreadExpr spread)
            return hasUnprovenCollectionRead(spread.expression(), scope, depth + 1);
        if (expression instanceof Ast.ConditionalExpr conditional)
            return hasUnprovenCollectionRead(conditional.whenTrue(), scope, depth + 1)
                    || hasUnprovenCollectionRead(conditional.whenFalse(), scope, depth + 1);
        if (expression instanceof Ast.TryExpr tried)
            return tried.results().stream().anyMatch(last -> hasUnprovenCollectionRead(last.expression(), scope, depth + 1));
        if (expression instanceof Ast.MatchExpr match)
            return match.arms().stream().anyMatch(arm -> hasUnprovenCollectionRead(arm.value(), scope, depth + 1));
        Ast.TypeRef element = formattingCollectionElement(expression, scope);
        return element != null && !isCopyType(element);
    }

    private Ast.Expr unwrappedMoveProjection(Ast.Expr expression) {
        if (expression instanceof Ast.CastExpr cast) {
            return unwrappedMoveProjection(cast.value());
        }
        if (expression instanceof Ast.SpreadExpr spread) {
            return unwrappedMoveProjection(spread.expression());
        }
        if (expression instanceof Ast.ConditionalExpr conditional) {
            Ast.Expr trueBranch = unwrappedMoveProjection(conditional.whenTrue());
            if (trueBranch instanceof Ast.MemberExpr || trueBranch instanceof Ast.IndexExpr) {
                return trueBranch;
            }
            return unwrappedMoveProjection(conditional.whenFalse());
        }
        if (expression instanceof Ast.TryExpr tried) {
            for (Ast.ExprStmt last : tried.results()) {
                Ast.Expr branch = unwrappedMoveProjection(last.expression());
                if (branch instanceof Ast.MemberExpr || branch instanceof Ast.IndexExpr) return branch;
            }
        }
        if (expression instanceof Ast.MatchExpr match) {
            for (Ast.MatchValueArm arm : match.arms()) {
                Ast.Expr branch = unwrappedMoveProjection(arm.value());
                if (branch instanceof Ast.MemberExpr || branch instanceof Ast.IndexExpr) {
                    return branch;
                }
            }
        }
        return expression;
    }

    /** A policy on any owning projection prevents laundering via a nested field. */
    private record CopyPolicyProjection(String origin, boolean noCopy, boolean warnOnCopy) { }

    private static boolean hasCopyPolicy(List<Ast.Annotation> annotations, String name) {
        return annotations.stream().anyMatch(annotation -> annotation.name().equals(name));
    }

    private void validateCopyPolicyAnnotations(List<Ast.Annotation> annotations, String owner) {
        Set<String> seen = new HashSet<>();
        for (Ast.Annotation annotation : annotations) {
            String name = annotation.name();
            if (!Set.of("NoCopy", "WarnOnCopy", "Copyable").contains(name)) continue;
            if (!annotation.arguments().isEmpty() || !seen.add(name)) {
                throw error(E_COPY_ANNOTATION, "invalid or duplicate @" + name + " on " + owner);
            }
            if (name.equals("Copyable") && owner.startsWith("field ")) {
                throw error(E_COPY_ANNOTATION, "@Copyable is only valid on a class declaration");
            }
        }
        if (seen.contains("NoCopy") && (seen.contains("Copyable") || seen.contains("WarnOnCopy"))) {
            throw error(E_COPY_ANNOTATION, "conflicting copy policies on " + owner);
        }
    }

    private static CopyPolicyProjection strictestCopyPolicy(
            CopyPolicyProjection first, CopyPolicyProjection second) {
        if (first == null) return second;
        if (second == null) return first;
        if (first.noCopy()) return first;
        if (second.noCopy()) return second;
        return first;
    }

    private CopyPolicyProjection copyProjectionPolicy(Ast.Expr expr, Scope scope) {
        // Branch expressions preserve the strictest policy from any arm;
        // choosing a copyable branch at runtime does not permit copying a
        // protected branch through the same static expression.
        if (expr instanceof Ast.ConditionalExpr conditional) {
            return strictestCopyPolicy(
                    copyProjectionPolicy(conditional.whenTrue(), scope),
                    copyProjectionPolicy(conditional.whenFalse(), scope));
        }
        if (expr instanceof Ast.TryExpr tried) {
            CopyPolicyProjection result = null;
            for (Ast.ExprStmt last : tried.results()) {
                result = strictestCopyPolicy(result, copyProjectionPolicy(last.expression(), scope));
            }
            return result;
        }
        if (expr instanceof Ast.MatchExpr match) {
            CopyPolicyProjection result = null;
            for (Ast.MatchValueArm arm : match.arms()) {
                result = strictestCopyPolicy(result, copyProjectionPolicy(arm.value(), scope));
            }
            return result;
        }
        // Explicit casts and syntax-only spreads cannot wash away the
        // ownership policy attached to a logical source place. A cast which
        // creates a distinct value still needs explicit audited lowering.
        if (expr instanceof Ast.CastExpr cast) {
            return copyProjectionPolicy(cast.value(), scope);
        }
        if (expr instanceof Ast.SpreadExpr spread) {
            return copyProjectionPolicy(spread.expression(), scope);
        }
        if (expr instanceof Ast.UnaryExpr unary
                && !unary.operator().equals("&")
                && !unary.operator().equals("&mut")) {
            return copyProjectionPolicy(unary.operand(), scope);
        }
        Ast.Expr receiver;
        String fieldName;
        if (expr instanceof Ast.MemberExpr member) {
            receiver = member.receiver();
            fieldName = member.member();
        } else if (expr instanceof Ast.IndexExpr indexed) {
            receiver = indexed.receiver();
            Object key = computedIndexConstant(indexed.index(), scope);
            if (!(key instanceof String name)) {
                CopyPolicyProjection parent = copyProjectionPolicy(receiver, scope);
                if (parent != null && parent.noCopy()) return parent;
                Ast.TypeRef receiverClassType = receiverType(receiver, scope);
                if (receiverClassType != null) {
                    if (receiverClassType.isBorrow()) {
                        receiverClassType = receiverClassType.borrowedTarget();
                    }
                    Ast.ClassDecl dynamicClass = findClass(receiverClassType.name());
                    if (dynamicClass != null) {
                        for (ResolvedField field : effectiveFieldTargets(
                                dynamicClass, receiverClassType, new LinkedHashSet<>())) {
                            if (hasCopyPolicy(field.field().annotations(), "NoCopy")) {
                                return new CopyPolicyProjection(
                                        field.owner().name() + ".[dynamic:" + field.field().name() + "]",
                                        true, false);
                            }
                        }
                    }
                }
                return parent;
            }
            fieldName = name;
        } else return null;

        CopyPolicyProjection parent = copyProjectionPolicy(receiver, scope);
        if (parent != null && parent.noCopy()) return parent;
        Ast.TypeRef receiverClassType = receiverType(receiver, scope);
        if (receiverClassType == null) return parent;
        if (receiverClassType.isBorrow()) receiverClassType = receiverClassType.borrowedTarget();
        Ast.ClassDecl klass = findClass(receiverClassType.name());
        if (klass == null) return parent;
        ResolvedField field = findFieldTarget(
                klass, receiverClassType, fieldName, new LinkedHashSet<>());
        if (field == null) return parent;
        boolean forbidden = hasCopyPolicy(field.field().annotations(), "NoCopy");
        boolean warned = hasCopyPolicy(field.field().annotations(), "WarnOnCopy");
        if (!forbidden && !warned) return parent;
        CopyPolicyProjection local = new CopyPolicyProjection(
                field.owner().name() + "." + field.field().name(), forbidden, warned);
        return parent != null && parent.warnOnCopy() && !local.noCopy() ? parent : local;
    }

    private void rejectConsumingCopyProjection(Ast.Expr expr, Scope scope) {
        CopyPolicyProjection policy = copyProjectionPolicy(expr, scope);
        if (policy != null && policy.noCopy()) {
            throw error(E_COPY_FORBIDDEN, "cannot duplicate @NoCopy field '"
                    + policy.origin() + "' by owned projection; use rt borrow");
        }
    }

    private boolean isBuiltinBytes(Ast.TypeRef type) {
        return type != null && Ast.TypeRef.simple("Bytes").equals(type)
                && findClass("Bytes") == null && !hasLocalTypeAliasNamed("Bytes");
    }

    private boolean isFrozenSharedType(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && !type.inferArguments()
                && type.name().equals("Shared") && type.arguments().size() == 1
                && findClass("Shared") == null && !hasLocalTypeAliasNamed("Shared")
                && withCopyEligibleClass(type.arguments().getFirst());
    }

    /** Explicit-only nominal copy contract; classes never become implicit Copy. */
    private boolean withCopyEligibleClass(Ast.TypeRef source) {
        if (source == null || source.isBorrow() || source.inferArguments()
                || source.isClosedAggregateType() || !source.arguments().isEmpty()) return false;
        Ast.ClassDecl klass = findClass(source.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE
                || klass.constructor() != null || klass.isAbstract()
                || !klass.parents().isEmpty()
                || !klass.genericParameters().isEmpty()
                || klass.fields().isEmpty()) return false;
        for (Ast.FieldDecl field : klass.fields()) {
            Ast.TypeRef slot = field.type();
            if (field.bindingKind() == Ast.BindingKind.LET || field.mutableReferent()
                    || slot == null || slot.isBorrow() || slot.inferArguments()
                    || !slot.arguments().isEmpty()
                    || !Set.of("int", "bool", "float", "string", "String").contains(slot.name())
                    || findClass(slot.name()) != null
                    || hasLocalTypeAliasNamed(slot.name())) return false;
        }
        return true;
    }

    /**
     * The element type of `sequence.get(index)` when the sequence is built in
     * and its elements are primitive Copy values; otherwise null. Such a read
     * leaves the sequence untouched and yields an independent value.
     */
    private Ast.TypeRef primitiveElementRead(Ast.Expr expr, Scope scope) {
        if (!(expr instanceof Ast.CallExpr call) || call.arguments().size() != 1
                || call.typeArgumentsPresent()
                || !(call.callee() instanceof Ast.MemberExpr member)
                || !member.member().equals("get")) return null;
        CopyPolicyProjection policy = copyProjectionPolicy(member.receiver(), scope);
        if (policy != null && policy.noCopy()) return null;
        Ast.TypeRef sequence = receiverType(member.receiver(), scope);
        if (sequence != null && sequence.isBorrow()) sequence = sequence.borrowedTarget();
        if (!isBuiltinSequence(sequence)) return null;
        Ast.TypeRef element = sequence.arguments().getFirst();
        return isPrimitiveCopyType(element) && isCopyType(element)
                && !hasLocalTypeAliasNamed(element.name()) ? element : null;
    }

    /**
     * The result type of a sealed `Integer.*` function, such as
     * `Integer.rem(x, 10)`; otherwise null. A local, class, module or import
     * named Integer takes precedence, as it does in the type checker.
     */
    private Ast.TypeRef integerIntrinsicResult(Ast.Expr expr, Scope scope) {
        if (!(expr instanceof Ast.CallExpr call)
                || !(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !owner.name().equals("Integer")
                || scope.lookup("Integer") != null || modules.contains("Integer")
                || importedFncs.contains("Integer") || findClass("Integer") != null) return null;
        return switch (member.member()) {
            case "rem", "mod", "div_trunc", "pow", "bit_xor", "abs", "neg" -> Ast.TypeRef.simple("int");
            case "to_float_exact" -> Ast.TypeRef.simple("float");
            default -> null;
        };
    }

    /** A built-in growable sequence whose elements are all Copy. */
    private boolean isCopyElementSequence(Ast.TypeRef type) {
        return isBuiltinSequence(type) && isCopyType(type.arguments().getFirst());
    }

    private boolean isBuiltinSequence(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && !type.inferArguments()
                && Set.of("Array", "List", "Vector").contains(type.name())
                && type.arguments().size() == 1
                && findClass(type.name()) == null && !hasLocalTypeAliasNamed(type.name());
    }

    private boolean isBuiltinFuture(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && !type.inferArguments()
                && type.name().equals("Future") && type.arguments().size() == 1
                && findClass("Future") == null && !hasLocalTypeAliasNamed("Future");
    }

    /** Every waiter may receive its own copy of the result. */
    private boolean isCopyResultFuture(Ast.TypeRef type) {
        return isBuiltinFuture(type) && isCopyType(type.arguments().getFirst());
    }

    /**
     * A class with no mutable slot, such as an identity token. Unlike copy!,
     * share! keeps the same identity, so a constructor is allowed.
     */
    private boolean isFrozenIdentityClass(Ast.TypeRef type) {
        if (type == null || type.isBorrow() || type.inferArguments()
                || type.isClosedAggregateType() || !type.arguments().isEmpty()) return false;
        Ast.ClassDecl klass = findClass(type.name());
        if (klass == null || klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract()
                || !klass.parents().isEmpty() || !klass.genericParameters().isEmpty()) return false;
        return klass.fields().stream().allMatch(field ->
                field.bindingKind() != Ast.BindingKind.LET && !field.mutableReferent()
                        && field.type() != null && isPrimitiveCopyType(field.type())
                        && isCopyType(field.type()));
    }

    /** Methods of this class are being checked; null outside a class body. */
    private Ast.ClassDecl checkedClass;

    private boolean isConditionalCopyField(Ast.RuntimeCallExpr runtime, Scope scope) {
        VarState self = scope.lookup("self");
        return checkedClass != null && self != null && self.origin == Origin.PARAM
                && conditionalCopyParameter(checkedClass, runtime) != null;
    }

    /**
     * {@code copy! self.field} on T or Array<T>, and {@code share! self.field} on
     * Future<T>, are safe exactly when T is Copy. Returns that T, or null.
     */
    private String conditionalCopyParameter(Ast.ClassDecl klass, Ast.RuntimeCallExpr runtime) {
        if (runtime.arguments().size() != 1
                || !(runtime.arguments().getFirst() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr name) || !name.name().equals("self")) return null;
        Ast.TypeRef slot = klass.fields().stream()
                .filter(field -> field.name().equals(member.member()))
                .map(this::ownershipFieldType).findFirst().orElse(null);
        if (slot == null || slot.isBorrow()) return null;
        boolean copy = runtime.operation().equals("copy");
        Ast.TypeRef element = copy && isBuiltinSequence(slot)
                || runtime.operation().equals("share") && isBuiltinFuture(slot)
                ? slot.arguments().getFirst() : copy ? slot : null;
        return element != null && element.arguments().isEmpty() && !element.isBorrow()
                && klass.genericParameters().contains(element.name()) ? element.name() : null;
    }

    private void collectConditionalCopies(Object node, Ast.ClassDecl klass, Set<String> found) {
        if (node instanceof Ast.RuntimeCallExpr runtime) {
            String parameter = conditionalCopyParameter(klass, runtime);
            if (parameter != null) found.add(parameter);
        }
        if (node instanceof java.util.Collection<?> items) {
            for (Object item : items) collectConditionalCopies(item, klass, found);
        } else if (node instanceof java.util.Map<?, ?> items) {
            for (Object item : items.values()) collectConditionalCopies(item, klass, found);
        } else if (node instanceof java.util.Optional<?> item) {
            item.ifPresent(value -> collectConditionalCopies(value, klass, found));
        } else if (node instanceof Record record) {
            for (java.lang.reflect.RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                try {
                    collectConditionalCopies(component.getAccessor().invoke(record), klass, found);
                } catch (ReflectiveOperationException failure) {
                    // An unread body may hide a copy: require every argument to be Copy.
                    found.addAll(klass.genericParameters());
                }
            }
        }
    }

    private final Map<Ast.ClassDecl, Set<String>> conditionalCopies = new IdentityHashMap<>();

    /** Every object starts at new, so proving the arguments here covers all later reads. */
    private void requireCopyArguments(Ast.TypeRef constructed) {
        Ast.ClassDecl klass = constructed == null ? null : findClass(constructed.name());
        if (klass != null) requireCopyArguments(klass, constructed, constructed, new LinkedHashSet<>());
    }

    private void requireCopyArguments(
            Ast.ClassDecl klass, Ast.TypeRef type, Ast.TypeRef constructed, Set<Ast.ClassDecl> stack) {
        if (!stack.add(klass)) return;
        Set<String> required = conditionalCopies.computeIfAbsent(klass, key -> {
            Set<String> found = new LinkedHashSet<>();
            if (!key.genericParameters().isEmpty()) collectConditionalCopies(key, key, found);
            return found;
        });
        Map<String, Ast.TypeRef> bindings = genericBindings(klass.genericParameters(), type.arguments());
        for (String parameter : required) {
            Ast.TypeRef argument = bindings.get(parameter);
            if (argument == null || !isCopyType(argument)) {
                throw error(E_COPY_FORBIDDEN, "new " + constructed.name() + " needs a Copy type for '"
                        + parameter + "' of " + klass.name() + ", whose methods copy or share a field of that type");
            }
        }
        for (Ast.TypeRef parentRef : klass.parents()) {
            Ast.ClassDecl parent = findClass(parentRef.name());
            if (parent != null) {
                requireCopyArguments(parent, concreteParentType(parentRef, klass, type), constructed, stack);
            }
        }
        stack.remove(klass);
    }

    private boolean isCopyEnum(String name) {
        return nominalEnums.enums().containsKey(name) && isCopyType(Ast.TypeRef.simple(name));
    }

    private boolean isCopyType(Ast.TypeRef type) {
        // Inference markers and compiler-only unverified shapes carry no
        // structural Copy proof. Task Send already rejects them; Copy must
        // not silently certify the same unresolved nominal metadata.
        if (type == null || type.isBorrow() || type.inferArguments()
                || type.isComplement() || type.isSequenceShape()
                || type.isRepeatExact() || type.isRepeatMany()
                || type.isNamedParameter()) return false;
        if (type.isUnion()) return !type.arguments().isEmpty()
                && type.arguments().stream().allMatch(this::isCopyType);
        if (type.isTupleType()) return type.arguments().stream().allMatch(this::isCopyType);
        // A Channel<T> value is a handle to one runtime-synchronized channel
        // (like ActorRef): copying the handle aliases the same channel and
        // never copies or moves buffered payloads.
        if (type.name().equals("Channel") && type.arguments().size() == 1 && !hasLocalTypeAliasNamed("Channel")
                && findClass("Channel") == null) return true;
        NominalEnumRegistry.EnumType enumeration = nominalEnums.enums().get(type.name());
        if (enumeration != null) {
            // An enum that contains itself is a tree of owners, never a plain value.
            if (nominalEnums.recursive().contains(type.name())) return false;
            Boolean known = copyableEnums.get(type);
            if (known == null) {
                known = enumeration.cases().stream().allMatch(variant -> variant.payload() == null
                        || isCopyType(enumeration.payload(variant, type.arguments())));
                copyableEnums.put(type, known);
            }
            return known;
        }
        // Only immutable RECORDs can be copied structurally; a mutable
        // struct remains affine even if every field is a scalar.
        if (type.isRecordType()) return type.isReadonlyRecordType()
                && type.recordMembers().values().stream().allMatch(this::isCopyType);
        if (hasLocalTypeAliasNamed(type.name())) return false;
        // Same spelling is not enough to bestow a runtime wrapper's Copy
        // semantics on a locally declared nominal class.
        // A locally declared class is never certified as a builtin Copy
        // scalar by sharing its name (including ActorId, Symbol and String).
        // Ordinary user classes remain move-only by default.
        if (findClass(type.name()) != null) return false;
        return switch (type.name()) {
            case "i8","i16","i32","i64","u8","u16","u32","u64","int","uint","bigint",
                    "f32","f64","float","decimal","complex64","complex128","complex",
                    "bool","Bool","string","String","void",
                    "SelectCase","SelectSet","OptionUnwrapError"
                    -> type.arguments().isEmpty();
            case "SharedMutex", "Channel", "BoundedQueue", "Sendable" -> type.arguments().size() == 1;
            case "ShardedCounter" -> isShardedCounterType(type);
            case "QueueTicket" -> type.arguments().isEmpty();
            case "QueuePush", "QueuePop" -> type.arguments().size() == 1 && isCopyType(type.arguments().getFirst());
            case "ActorRef" -> isVerifiedActorReference(type);
            case "Option" -> CoreTypeRegistry.coreSumCarrier("Option", type.arguments().size())
                    && isCopyType(type.arguments().getFirst());
            case "Result" -> CoreTypeRegistry.coreSumCarrier("Result", type.arguments().size())
                    && isCopyType(type.arguments().get(0))
                    && isCopyType(type.arguments().get(1));
            default -> false;
        };
    }

    private static boolean isShardedCounterType(Ast.TypeRef type) {
        if (type.inferArguments() || type.arguments().size() != 1) return false;
        Ast.TypeRef element = type.arguments().getFirst();
        return !element.inferArguments() && element.arguments().isEmpty()
                && (element.name().equals("int") || element.name().equals("float"));
    }

    private boolean isScopedMutexReceiver(VarState state) {
        return isMutexGuardType(state.type)
                || (mutexCriticalSectionDepth > 0 && state.type.isBorrow() && state.type.mutableBorrow());
    }

    private static boolean isMutexGuardType(Ast.TypeRef type) {
        return type != null && !type.isBorrow() && type.name().equals("MutexGuard") && type.arguments().size() == 1;
    }

    /**
     * Source-only transitive loan proof. A generic alias does not make its
     * borrowed target owned: substitute and recursively inspect the target.
     * Unresolved alias arity and recursive aliases fail closed.
     */
    private boolean containsBorrowType(Ast.TypeRef type) {
        return containsBorrowType(type, new HashSet<>());
    }

    private boolean containsBorrowType(Ast.TypeRef type, Set<String> visitingAliases) {
        if (type == null) return false;
        if (type.isBorrow()) return true;
        for (Ast.TypeRef child : type.arguments()) {
            if (containsBorrowType(child, visitingAliases)) return true;
        }
        for (Ast.ModuleDecl module : checkedProgram.modules()) {
            for (Ast.Decl decl : module.declarations()) {
                if (!(decl instanceof Ast.TypeAliasDecl alias)
                        || !alias.name().equals(type.name())) continue;
                if (type.inferArguments()
                        || type.arguments().size() != alias.genericParameters().size()) {
                    return true;
                }
                String identity = module.name() + "." + alias.name();
                if (!visitingAliases.add(identity)) return true;
                try {
                    Ast.TypeRef expanded = substituteType(
                            alias.target(),
                            genericBindings(alias.genericParameters(), type.arguments()));
                    if (containsBorrowType(expanded, visitingAliases)) return true;
                } finally {
                    visitingAliases.remove(identity);
                }
            }
        }
        return false;
    }

    private static boolean containsMutexGuardType(Ast.TypeRef type) {
        if (type == null) return false;
        if (type.isBorrow()) return containsMutexGuardType(type.borrowedTarget());
        if (isMutexGuardType(type)) return true;
        for (Ast.TypeRef argument : type.arguments()) {
            if (containsMutexGuardType(argument)) return true;
        }
        return false;
    }

    private static boolean containsAcquiredMutexGuardType(Ast.TypeRef type) {
        if (type == null || type.isBorrow()) return false;
        if (isMutexGuardType(type)) return true;
        if (type.name().equals("Future")) return false;
        for (Ast.TypeRef argument : type.arguments()) {
            if (containsAcquiredMutexGuardType(argument)) return true;
        }
        return false;
    }

    private Ast.TypeRef ownershipFieldType(Ast.FieldDecl field) {
        if (field.type() != null) return field.type();
        if (field.initializer() instanceof Ast.LiteralExpr literal) {
            return inferLiteralType(literal.value());
        }
        return Ast.TypeRef.inferred();
    }

    private Ast.TypeRef inferLiteralType(Object value) {
        if (value instanceof Boolean) return Ast.TypeRef.simple("bool");
        if (value instanceof Long) return Ast.TypeRef.simple("int");
        if (value instanceof Double) return Ast.TypeRef.simple("float");
        if (value instanceof String) return Ast.TypeRef.simple("String");
        if (value instanceof Ast.Imaginary) return Ast.TypeRef.simple("complex");
        return Ast.TypeRef.inferred();
    }

    /**
     * Match TypeChecker's exact computed-index proofs without evaluating guest code.
     * A CONST binding with a direct integer/string literal initializer is a stable
     * selector even when its declared scalar type is wider than that literal.
     */
    private Object directComputedIndexConstant(Ast.BindingStmt binding) {
        Ast.Expr initializer = binding.initializer();
        if (initializer instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof Long value) return value;
            if (literal.value() instanceof String value) return value;
        }
        if (initializer instanceof Ast.UnaryExpr unary
                && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long value
                && value != Long.MIN_VALUE) {
            return -value;
        }
        return null;
    }

    private Object computedIndexConstant(Ast.Expr expression, Scope scope) {
        if (expression instanceof Ast.LiteralExpr literal
                && (literal.value() instanceof String || literal.value() instanceof Long)) {
            return literal.value();
        }
        if (expression instanceof Ast.UnaryExpr unary
                && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long value
                && value != Long.MIN_VALUE) {
            return -value;
        }
        if (expression instanceof Ast.NameExpr name) {
            VarState state = scope.lookup(name.name());
            return state == null ? null : state.computedIndexConstant;
        }
        return null;
    }

    /**
     * Every ownership diagnostic carries a stable code (see {@link OwnershipDiagnosticCode}),
     * so conformance tooling can score it without parsing prose.
     */
    private static IllegalArgumentException error(OwnershipDiagnosticCode code, String message) {
        return new IllegalArgumentException(OwnershipDiagnosticCode.PREFIX + code.name() + ": " + message);
    }

    private enum ValueKind { COPY, MOVE_ONLY, IMM_BORROW, MUT_BORROW }
    private enum Origin { PARAM, LOCAL, CAPTURE }

    private static final class ValueInfo {
        private final Ast.TypeRef type;
        private final ValueKind kind;
        private final VarState borrowSource;
        private final boolean borrowLease;
        private ValueInfo(Ast.TypeRef type, ValueKind kind, VarState borrowSource) {
            this(type, kind, borrowSource, false);
        }
        private ValueInfo(Ast.TypeRef type, ValueKind kind, VarState borrowSource, boolean borrowLease) {
            this.type = type;
            this.kind = kind;
            this.borrowSource = borrowSource;
            this.borrowLease = borrowLease;
        }
    }

    private static final Set<String> NOTHING = Set.of();
    /** Stands for every field. No field can have this name. */
    private static final Set<String> ALL = Set.of("*");

    private static Set<String> union(Set<String> left, Set<String> right) {
        if (covers(left, right)) return left;
        if (covers(right, left)) return right;
        Set<String> both = new HashSet<>(left);
        both.addAll(right);
        return Set.copyOf(both);
    }

    private static boolean covers(Set<String> gone, Set<String> others) {
        return gone.containsAll(ALL) || gone.containsAll(others);
    }

    private static final class VarState {
        private Ast.TypeRef type;
        private final boolean mutable;
        private final boolean rebindable;
        private ValueKind kind;
        private final Origin origin;
        /** Whether this object, or at least one of its fields, was given away. Set it with {@link #setGone}. */
        private boolean moved;
        /** If only these fields of a moved object were taken, their names: the others can still be used. */
        private Set<String> taken = Set.of();
        /** A parameter, or a capture of one, whose signature does not let the body change it. */
        private boolean readOnlyParameter;
        /** Why the body may use this object but not give it away, or null if it may. */
        private String keptBy;
        /** The owned object that a pattern read this name out of, and every name that the pattern read. */
        private VarState partOf;
        private List<VarState> siblings = List.of();
        private boolean taskResultTaken;
        private boolean taskResultReceipt;
        private boolean linePlan, lineStdin;
        private int linePlanLoopDepth;
        private List<VarState> linePlanSources = List.of();
        private boolean sourceRequestFuture;
        private int immutableBorrows;
        private boolean mutableBorrowed;
        private VarState borrowSource;
        private boolean borrowLease;
        /** The type this binding owns again once its {@code <-} loan ends. */
        private Ast.TypeRef arrowOwnedType;
        /** Every owner this {@code <-} loan may come from. Each holds one shared loan while {@code borrowLease}. */
        private List<VarState> arrowLenders = List.of();
        /** The loan ended because nothing reads this binding before it is set again; {@code moved} is set too. */
        private boolean arrowEnded;
        /** A lambda that sets this variable took it. */
        private boolean setByLambda;
        private ArrowFlow arrowFlow;
        /** Holds the result of an operator, so a value even when {@code type} is unknown. */
        private boolean operatorValue;
        private boolean inferredFieldView;
        /** Only set for a checked direct non-rebindable capture-free void callback binding. */
        private boolean captureFreeCallbackSignature;
        private boolean directScalarWriteCallback;
        /** A plain function parameter: the caller waits with this callable and keeps the function. */
        private boolean lentFunction;
        /** A plain parameter of a suspending callable; its loan may cross a wait. */
        private boolean lentAcrossWaits;
        /** An element that a for loop lends to its body. */
        private boolean lentByLoop;
        /** An arm reads it out of a local, and may wait at this lambda depth; -1 if it may not. */
        private int waitsInLambda = -1;
        /** How many of {@code immutableBorrows} are such loans, for calls that are being made. */
        private int waitingBorrows;
        /** Narrowing/pattern alias: ownership operations are forwarded to this root place. */
        private VarState aliasSource;
        /** A field that a match reads out of an enum which keeps it. */
        private boolean lentField;
        /** Synthetic aggregate aliases, currently used by the implicit arguments tuple. */
        private List<VarState> aggregateSources = List.of();
        private String debugName = "<value>";
        /** Literal key/index proven constant by the frontend ownership pass. */
        private Object computedIndexConstant;

        /** The fields that were given away: none, some, or {@link #ALL}. */
        private Set<String> gone() { return !moved ? NOTHING : taken.isEmpty() ? ALL : taken; }

        private void setGone(Set<String> fields) {
            moved = !fields.isEmpty();
            taken = fields.containsAll(ALL) ? NOTHING : fields;
        }

        private void setMoved(boolean all) { setGone(all ? ALL : NOTHING); }

        private boolean allMoved() { return moved && taken.isEmpty(); }

        private void ownAgain() {
            type = arrowOwnedType;
            arrowOwnedType = null;
            arrowLenders = List.of();
            arrowEnded = false;
            kind = ValueKind.MOVE_ONLY;
            borrowSource = null;
            borrowLease = false;
        }

        private VarState(Ast.TypeRef type, boolean mutable, ValueKind kind, Origin origin) {
            this(type, mutable, mutable, kind, origin);
        }
        private VarState(Ast.TypeRef type, boolean mutable, boolean rebindable, ValueKind kind, Origin origin) {
            this.type = type;
            this.mutable = mutable;
            this.rebindable = rebindable;
            this.kind = kind;
            this.origin = origin;
        }
    }

    private static final class Scope {
        private final Scope parent;
        private final boolean descendantsNonLexical;
        private final Map<String,VarState> locals = new LinkedHashMap<>();
        /** The statements of a block; null for a scope of parameters, patterns or loop variables. */
        private List<Ast.Stmt> body;
        private final java.util.IdentityHashMap<Ast.CaptureExpr, Boolean> captureBindings = new java.util.IdentityHashMap<>();
        private final Map<String,Ast.TypeRef> inferredTypes = new LinkedHashMap<>();
        private void defineInferredType(String name, Ast.TypeRef type) {
            if (lookupInferredType(name) != null || inferredTypes.putIfAbsent(name, type) != null) {
                throw error(E_DUPLICATE, "duplicate inferred type '" + name + "'");
            }
        }
        private Ast.TypeRef lookupInferredType(String name) {
            Ast.TypeRef found = inferredTypes.get(name);
            return found != null ? found : parent == null ? null : parent.lookupInferredType(name);
        }
        private boolean closed;
        private int temporaryReadLoans;

        private Scope(Scope parent) { this(parent, parent != null && parent.descendantsNonLexical); }
        private Scope(Scope parent, boolean descendantsNonLexical) {
            this.parent = parent;
            this.descendantsNonLexical = descendantsNonLexical;
        }
        private boolean descendantsNonLexical() { return descendantsNonLexical; }

        private void define(String name, VarState state) {
            if (locals.putIfAbsent(name, state) != null) throw error(E_DUPLICATE, "duplicate binding '" + name + "'");
            if (lookup(ReceivedMail.payloadOf(name)) != null)
                throw error(E_DUPLICATE, "'" + name + "' is the name of the received message; choose another name");
            state.debugName = name;
        }

        private VarState lookup(String name) {
            VarState local = locals.get(name);
            return local != null ? local : parent == null ? null : parent.lookup(name);
        }

        private List<VarState> visibleStates() {
            ArrayList<VarState> result = new ArrayList<>();
            if (parent != null) result.addAll(parent.visibleStates());
            result.addAll(locals.values());
            return result;
        }

        private boolean hasLiveMutexGuard() {
            for (VarState state : visibleStates()) {
                if (!state.moved && containsAcquiredMutexGuardType(state.type)) return true;
            }
            return false;
        }

        private boolean hasTemporaryReadLoan() {
            return temporaryReadLoans > 0 || parent != null && parent.hasTemporaryReadLoan();
        }

        private boolean hasLiveBorrow() {
            if (hasTemporaryReadLoan()) return true;
            for (VarState state : visibleStates()) {
                if (state.allMoved()) continue;
                if (state.kind == ValueKind.IMM_BORROW || state.kind == ValueKind.MUT_BORROW
                        || state.immutableBorrows > 0 || state.mutableBorrowed) {
                    return true;
                }
            }
            return false;
        }

        private void close() { close(null); }

        private void close(BorrowMirLoanReplayV3.Collector observer) {
            if (closed) return;
            closed = true;
            for (VarState state : locals.values()) {
                if (state.linePlan && !state.moved)
                    throw error(E_LIFETIME, "line selection plan: close the plan before leaving its binding scope");
                if (!state.arrowLenders.isEmpty()) {
                    for (VarState lender : state.arrowLenders) lender.immutableBorrows--;
                    state.arrowLenders = List.of();
                    state.borrowLease = false;
                    if (observer != null && observer.active()) observer.unsupported();
                } else if (state.borrowSource != null && state.borrowLease) {
                    VarState root = state.borrowSource;
                    if (state.kind == ValueKind.MUT_BORROW) {
                        boolean wasExclusive = root.mutableBorrowed;
                        root.mutableBorrowed = false;
                        if (observer != null && observer.active()) {
                            if (!wasExclusive || root.immutableBorrows != 0) observer.unsupported();
                            else observer.released(root, state);
                        }
                    } else if (state.kind == ValueKind.IMM_BORROW) {
                        root.immutableBorrows--;
                        if (root.immutableBorrows < 0) {
                            throw new IllegalStateException("Atto ownership invariant violated: negative immutable borrow count");
                        }
                        if (observer != null && observer.active()) {
                            if (root.mutableBorrowed) observer.unsupported();
                            else observer.released(root, state);
                        }
                    } else if (observer != null && observer.active()) observer.unsupported();
                } else if (observer != null && observer.active()) observer.unsupported();
            }
            for (Map.Entry<String,VarState> local : locals.entrySet()) {
                if (parent == null || local.getValue().immutableBorrows <= 0) continue;
                for (VarState borrower : parent.visibleStates()) {
                    if (borrower.arrowLenders.contains(local.getValue())) {
                        throw error(E_LIFETIME, "'" + borrower.debugName + "' borrows '" + local.getKey()
                                + "', which ends here; move the value with take! or copy it with copy!");
                    }
                }
            }
        }
    }

    private record StateSnapshot(Set<String> gone, int immutableBorrows, boolean mutableBorrowed, boolean taskResultTaken,
                                 ArrowState arrow) {
        private boolean moved() { return !gone.isEmpty(); }
    }

    /** What a binding holds because of {@code <-}: null for one that only ever owned. */
    private record ArrowState(Ast.TypeRef type, ValueKind kind, Ast.TypeRef owned, VarState source,
                              boolean lease, List<VarState> lenders, boolean ended) {
        private static ArrowState of(VarState state) {
            return state.arrowOwnedType == null ? null : new ArrowState(state.type, state.kind, state.arrowOwnedType,
                    state.borrowSource, state.borrowLease, state.arrowLenders, state.arrowEnded);
        }

        /** The snapshot restores the counts of the lenders by itself. */
        private static void restore(VarState state, ArrowState saved) {
            if (saved == null) {
                if (state.arrowOwnedType != null) state.ownAgain();
                return;
            }
            state.type = saved.type;
            state.kind = saved.kind;
            state.arrowOwnedType = saved.owned;
            state.borrowSource = saved.source;
            state.borrowLease = saved.lease;
            state.arrowLenders = saved.lenders;
            state.arrowEnded = saved.ended;
        }
    }

    private record Capture(
            String name, VarState source, boolean write, boolean consume) { }

    private static final class CaptureSet {
        private final Map<String,Capture> values = new LinkedHashMap<>();

        private void add(String name, VarState state, boolean write) {
            add(name, state, write, false);
        }

        private void add(
                String name, VarState state, boolean write, boolean consume) {
            Capture existing = values.get(name);
            values.put(
                    name,
                    existing == null
                            ? new Capture(name, state, write, consume)
                            : new Capture(
                                    name,
                                    state,
                                    existing.write() || write,
                                    existing.consume() || consume));
        }
    }
}
