package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.CheckedDispatchPlansV1;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * L3 borrow report ({@code atto-borrow-backend-report-v1}) for the master
 * checker in atto-lang/atto-borrow-checker.rs ({@code atto-borrow-conform
 * cross-check}).
 *
 * <p>One JSON line per checked top-level function or unambiguous method, with two parts:
 * <ul>
 *   <li>{@code local}: the production {@link OwnershipChecker}'s own verdict
 *       and stable {@link OwnershipDiagnosticCode}.</li>
 *   <li>{@code mir}: the function lowered to canonical
 *       {@code atto-borrow-mir-v1}, for a restricted structured control profile.</li>
 * </ul>
 * Anything outside the profile yields {@code mirUnavailable} with a reason,
 * never a partial graph. The lowering is derived from the type-checked AST
 * using the checker's own Copy and effective formal classifiers. The bounded
 * suspension profile also requires exact checked loan expiry and capture-free
 * Task admission identities. It independently lowers the ownership events;
 * a disagreement can be either a checker defect or a lowering defect.
 *
 * <p>This class only observes. Compilation, diagnostics and emitted code are
 * unchanged.
 */
public final class BorrowReportV1 {
    public static final String SCHEMA = "atto-borrow-backend-report-v1";
    public static final String PROFILE = "java-structured-v1";
    private static final int MAX_INSTRUCTIONS = 4096;
    private static final int MAX_WALK = 100_000;
    private static final int MAX_BLOCKS = 1024;

    record CheckedMethod(Ast.ClassDecl owner, Ast.MethodDecl method, boolean mutable) { }
    record ResultLoan(Ast.Expr operand, String owner, Ast.TypeRef type) { }

    /** Result of the check-only production lane. */
    record Checked(List<String> order, String failure, Predicate<Ast.TypeRef> isCopy,
                   UnaryOperator<Ast.Param> effectiveParam,
                   Predicate<Ast.MethodDecl> writesReceiver,
                   BiPredicate<Ast.BindingStmt, Ast.Stmt> provedLoanExpiry,
                   java.util.function.Function<Ast.BindingStmt, ResultLoan> resultLoan,
                   Map<String, CheckedMethod> methods,
                   Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> dispatch,
                   Predicate<Ast.TaskExpr> checkedCaptureFreeTask) { }

    private BorrowReportV1() { }

    /** No L3 local verdict exists until the compiler has linked the imports. */
    static final class UnlinkedSource extends IllegalArgumentException {
        UnlinkedSource() {
            super("standalone borrow reports require an import-free source unit. "
                    + "Use the linked compiler to check applications with imports.");
        }
    }

    /**
     * Reports one standalone source unit.
     * @throws UnlinkedSource if the input needs import metadata
     */
    public static String report(String source, String sourcePath, String compilerGitSha) {
        return report(source, sourcePath, compilerGitSha, false);
    }

    /** Select the same strict parser/type profile as standalone Atto compilation. */
    public static String report(String source, String sourcePath, String compilerGitSha, boolean strictStandalone) {
        String sha = sha256(source);
        Ast.Program program;
        TypeChecker.TypeCheckResult typed;
        try {
            program = strictStandalone ? Parser.parseStrictAtto(source) : Parser.parse(source);
        } catch (RuntimeException e) {
            return moduleReject("E_SYNTAX", e, sourcePath, compilerGitSha);
        }
        // Never infer parameter ownership from a call with missing linked metadata.
        // The L3 local verdict must describe a real compiler decision.
        if (!program.imports().isEmpty()) throw new UnlinkedSource();
        try {
            typed = strictStandalone ? TypeChecker.checkTypesWithDiagnostics(program, true)
                    : TypeChecker.checkTypesWithDiagnostics(program);
        } catch (RuntimeException e) {
            return moduleReject(codeOf(e.getMessage(), "E_TYPE"), e, sourcePath, compilerGitSha);
        }
        Checked checked = OwnershipChecker.checkForBorrowReportV1(
                typed.program(), typed.shortInferredAliases());

        Map<String, Ast.FunctionDecl> functions = new LinkedHashMap<>();
        Set<String> duplicated = new HashSet<>();
        Map<String, Ast.ClassDecl> classes = new HashMap<>();
        boolean closedDeclarations = typed.program().imports().isEmpty() && typed.program().modules().size() == 1;
        for (Ast.ModuleDecl module : typed.program().modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn
                        && functions.putIfAbsent(fn.name(), fn) != null) duplicated.add(fn.name());
                if (declaration instanceof Ast.ClassDecl cls) {
                    if (classes.put(cls.name(), cls) != null) closedDeclarations = false;
                    Set<String> seen = new HashSet<>();
                    for (var method : cls.methods()) if (!seen.add(method.name()))
                        duplicated.add(cls.name() + "." + method.name());
                }
                if (!(declaration instanceof Ast.ClassDecl || declaration instanceof Ast.FunctionDecl))
                    closedDeclarations = false;
            }
        }

        if (!duplicated.isEmpty()) closedDeclarations = false;

        // The checker stops at its first error. Functions checked before it
        // were accepted, and the last one checked owns the error. Functions
        // after it were never checked and get no record.
        List<String> order = checked.order();
        int failingIndex = checked.failure() == null ? -1 : order.size() - 1;
        StringBuilder out = new StringBuilder();
        Set<String> emitted = new HashSet<>();
        long functionId = 0;
        for (int i = 0; i < order.size(); i++) {
            String name = order.get(i);
            Ast.FunctionDecl fn = functions.get(name);
            boolean failing = i == failingIndex;
            CheckedMethod method = checked.methods().get(name);
            if ((fn == null) == (method == null) || duplicated.contains(name)) {
                // Missing or ambiguous callable identity.
                if (failing) out.append(moduleLine(checked.failure(), sourcePath, compilerGitSha));
                continue;
            }
            if (!failing && emitted.contains(name)) continue;
            emitted.add(name);
            functionId++;
            String local = failing ? localReject(checked.failure()) : "{\"verdict\":\"accept\",\"code\":null}";
            String mir;
            try {
                Lowering graph = new Lowering(checked, functions, classes, typed.shortInferredAliases(), closedDeclarations);
                mir = "\"mir\":" + (method == null ? graph.lower(fn, compilerGitSha, sha, functionId)
                        : graph.lowerMethod(method, compilerGitSha, sha, functionId));
            } catch (Unsupported u) {
                mir = "\"mirUnavailable\":" + json(u.getMessage());
            }
            out.append(line(name, local, mir, sourcePath, compilerGitSha));
        }
        if (order.isEmpty() && checked.failure() != null) {
            out.append(moduleLine(checked.failure(), sourcePath, compilerGitSha));
        }
        return out.toString();
    }

    /** False for a source that does not parse: the standalone report says why. */
    static boolean hasImports(String source) {
        try {
            return !Parser.parse(source).imports().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Reports a file that imports others. The linked compiler checks all of them;
     * the report has a line for each callable of this file, without a graph.
     */
    static String reportLinked(Path file, String sourcePath, String compilerGitSha) throws IOException {
        var seen = new OwnershipChecker.LinkedReport();
        String unit = LinkedProgramRunner.unitId(file.toAbsolutePath().normalize());
        List<String> order;
        String failure = null;
        OwnershipChecker.LINKED_REPORT.set(seen);
        try {
            order = seen.order.getOrDefault(LinkedProgramRunner.validate(file).units().get(unit).program(), List.of());
        } catch (IllegalArgumentException e) {
            boolean here = e instanceof SourceUnitDiagnosticException located && located.unitId().equals(unit);
            failure = e instanceof SourceUnitDiagnosticException located ? located.detail() : String.valueOf(e.getMessage());
            // An error in an imported file, or outside the ownership check, belongs to no callable of this file.
            if (!here || seen.finished || seen.last.isEmpty()) return moduleLine(failure, sourcePath, compilerGitSha);
            order = seen.last;
        } finally {
            OwnershipChecker.LINKED_REPORT.remove();
        }
        StringBuilder out = new StringBuilder();
        String failing = failure == null ? null : order.getLast();
        for (String name : new java.util.LinkedHashSet<>(order)) {
            out.append(line(name, name.equals(failing) ? localReject(failure) : "{\"verdict\":\"accept\",\"code\":null}",
                    "\"mirUnavailable\":\"a linked program has no graph yet\"", sourcePath, compilerGitSha));
        }
        return out.toString();
    }

    private static final class Unsupported extends RuntimeException {
        Unsupported(String reason) { super(reason, null, false, false); }
    }

    /** Structured lowering of one function to canonical MIR. */
    private static final class Lowering {
        private final Checked checked;
        private final Predicate<Ast.TypeRef> isCopy;
        private final UnaryOperator<Ast.Param> effectiveParam;
        private final Predicate<Ast.MethodDecl> writesReceiver;
        private final BiPredicate<Ast.BindingStmt, Ast.Stmt> provedLoanExpiry;
        private final Predicate<Ast.TaskExpr> checkedCaptureFreeTask;
        private final boolean closedDeclarations;
        private final Map<String, Ast.BindingStmt> loanDeclarations = new HashMap<>();
        private final Set<Integer> taskResults = new HashSet<>();
        private boolean suspensionProfile;
        private final Map<String, Ast.FunctionDecl> functions;
        private final Map<String, Ast.ClassDecl> classes;
        /** Static type of each named local, when known (method receivers). */
        private final Map<String, Ast.TypeRef> types = new HashMap<>();
        private final Map<Ast.BindingStmt, String> aliases;
        private final Map<String, Integer> owners = new HashMap<>();
        private final Map<Integer, Boolean> copy = new HashMap<>();
        /** Borrow locals: name -> {loan, owner, mutable (0|1)}. */
        private final Map<String, int[]> loans = new LinkedHashMap<>();
        private final List<List<String>> blocks = new ArrayList<>();
        private final List<List<Integer>> successors = new ArrayList<>();
        private int current = -1;
        private int instructions;
        /** Owners consumed (moved or dropped) on every / on some path to this point. */
        private final Set<Integer> must = new HashSet<>();
        private final Set<Integer> may = new HashSet<>();
        /** Owners of each open lexical statement list, innermost last. */
        private final List<List<Integer>> scopes = new ArrayList<>();
        /** Enclosing loops, innermost last, for break and continue. */
        private final List<LoopFrame> loops = new ArrayList<>();

        /** A jump to a loop's continue or exit edge, with the consumption state on it. */
        private record Jump(int block, Set<Integer> must, Set<Integer> may) { }

        private static final class LoopFrame {
            final int scopeDepth;
            final Set<String> outerLoans;
            final List<Jump> breaks = new ArrayList<>();
            final List<Jump> continues = new ArrayList<>();
            LoopFrame(int scopeDepth, Set<String> outerLoans) {
                this.scopeDepth = scopeDepth;
                this.outerLoans = outerLoans;
            }
        }
        private int nextOwner = 1;
        private int nextLoan = 1;
        private boolean returnsCopy;
        private Ast.NamedLifetimeContract namedLifetimes;
        private ExitCollector catchExit;
        private int branchDepth;

        private record FlowEnd(int block, Set<Integer> must, Set<Integer> may) { }

        private record ExitCollector(Set<Integer> outerOwners, Set<String> outerLoans, List<FlowEnd> ends) { }

        Lowering(Checked checked, Map<String, Ast.FunctionDecl> functions,
                 Map<String, Ast.ClassDecl> classes, Map<Ast.BindingStmt, String> aliases,
                 boolean closedDeclarations) {
            this.checked = checked;
            this.isCopy = checked.isCopy();
            this.effectiveParam = checked.effectiveParam();
            this.writesReceiver = checked.writesReceiver();
            this.provedLoanExpiry = checked.provedLoanExpiry();
            this.checkedCaptureFreeTask = checked.checkedCaptureFreeTask();
            this.closedDeclarations = closedDeclarations;
            this.functions = functions;
            this.classes = classes;
            this.aliases = aliases;
        }

        String lower(Ast.FunctionDecl fn, String gitSha, String sourceSha, long functionId) {
            if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                    || fn.async() || fn.generator() || fn.structural()
                    || fn.nonLexical() || fn.trapped() || !fn.effects().isEmpty()
                    || !fn.genericParameters().isEmpty() && fn.namedLifetimes() == null) {
                throw new Unsupported("async, actor, generic or effectful callable outside " + PROFILE);
            }
            namedLifetimes = fn.namedLifetimes();
            suspensionProfile = fn.suspends();
            if (suspensionProfile && (!closedDeclarations || !fn.annotations().isEmpty()
                    || !isBuiltinScalar(fn.returnType()))) {
                throw new Unsupported("suspending callable outside closed scalar-result profile");
            }
            newBlock();
            return lowerBody(fn.parameters(), fn.returnType(), fn.body(), gitSha, sourceSha, functionId);
        }

        String lowerMethod(CheckedMethod checked, String gitSha, String sourceSha, long functionId) {
            Ast.MethodDecl method = checked.method();
            Ast.ClassDecl owner = checked.owner();
            if (!closedDeclarations || classes.get(owner.name()) != owner || owner.actorKind() != Ast.ActorKind.NONE
                    || !owner.parents().isEmpty() || !owner.interfaces().isEmpty() || !owner.genericParameters().isEmpty()
                    || method.isAbstract() || method.async() || method.suspends() || method.critical()
                    || method.structural() || !method.genericParameters().isEmpty() || !method.effects().isEmpty())
                throw new Unsupported("method needs additional dispatch or control proof");
            newBlock();
            if (!method.isStatic()) {
                types.put("self", Ast.TypeRef.simple(owner.name()));
                borrowedParameter("self", checked.mutable());
            }
            return lowerBody(method.parameters(), method.returnType(), method.body(), gitSha, sourceSha, functionId);
        }

        private String lowerBody(List<Ast.Param> parameters, Ast.TypeRef result, List<Ast.Stmt> body,
                                 String gitSha, String sourceSha, long functionId) {
            returnsCopy = result != null && !result.isBorrow() && isCopy.test(result);
            for (Ast.Param declared : parameters) {
                Ast.Param p = effectiveParam.apply(declared);
                if (p.structural() || p.type() == null) {
                    throw new Unsupported("structural or untyped parameter");
                }
                types.put(p.name(), p.type().isBorrow()
                        ? (p.type().arguments().size() == 1 ? p.type().arguments().getFirst() : null) : p.type());
                if (p.type().isBorrow()) {
                    if (suspensionProfile)
                        throw new Unsupported("borrowed suspending formal has no checked transfer proof");
                    borrowedParameter(p.name(), p.type().mutableBorrow());
                    continue;
                }
                // Read the same resolved signature as the production pass.
                if (suspensionProfile && !isBuiltinScalar(p.type()) && !plainDataClass(p.type()))
                    throw new Unsupported("unproved data formal in suspension profile");
                define(p.name(), isCopy.test(p.type()), suspensionProfile);
            }
            // Parameters' loans are scoped to the whole body.
            Set<String> parameterLoans = new HashSet<>(loans.keySet());
            if (!lowerList(body, parameterLoans, false)) {
                throw new Unsupported("a path falls off the end without a return");
            }
            return mir(gitSha, sourceSha, functionId);
        }

        /**
         * Lower one lexical statement list. Returns true when every path through
         * it has exited via return, break or exceptional control. {@code ownLoans} are the borrow locals whose scope is
         * this list. A nested ({@code scoped}) list releases its own owners at
         * its end: Drop, or DropIfOwned when consumed on only some paths. Owners
         * of the function body are released by the canonical exit drops instead.
         */
        private boolean lowerList(List<Ast.Stmt> stmts, Set<String> ownLoans, boolean scoped) {
            Map<String, Integer> lastUse = new HashMap<>();
            if (!suspensionProfile) {
                for (int i = 0; i < stmts.size(); i++) {
                    for (String name : referencedNames(stmts.get(i))) lastUse.put(name, i);
                }
            }
            List<Integer> ownOwners = new ArrayList<>();
            scopes.add(ownOwners);
            try {
                return lowerStatements(stmts, ownLoans, scoped, lastUse, ownOwners);
            } finally {
                scopes.removeLast();
            }
        }

        private boolean lowerStatements(List<Ast.Stmt> stmts, Set<String> ownLoans, boolean scoped,
                                        Map<String, Integer> lastUse, List<Integer> ownOwners) {
            for (int i = 0; i < stmts.size(); i++) {
                Ast.Stmt stmt = stmts.get(i);
                Set<String> before = new HashSet<>(loans.keySet());
                int ownersBefore = nextOwner;
                if (suspensionProfile && !(stmt instanceof Ast.BindingStmt || stmt instanceof Ast.ReturnStmt
                        || stmt instanceof Ast.IfStmt && closedRegion()
                        || stmt instanceof Ast.LoopStmt || stmt instanceof Ast.TryStmt
                        || stmt instanceof Ast.BreakStmt
                        || stmt instanceof Ast.ExprStmt expression && expression.expression() instanceof Ast.AwaitExpr)) {
                    throw new Unsupported("unsupported statement in suspension profile");
                }
                if (stmt instanceof Ast.BindingStmt binding) {
                    binding(binding);
                } else if (stmt instanceof Ast.ReturnStmt ret) {
                    if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after return");
                    returned(ret);
                    if (suspensionProfile && !must.containsAll(taskResults))
                        throw new Unsupported("unjoined task requires cleanup and suspension proof");
                    // Every loan still live on this path ends before the exit.
                    for (int[] live : loans.values()) emit("{\"op\":\"EndBorrow\",\"loan\":" + live[0] + "}");
                    emit("{\"op\":\"Return\"}");
                    return true;
                } else if (suspensionProfile && stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.AwaitExpr awaited) {
                    if (!awaited(awaited, false).name().equals("void"))
                        throw new Unsupported("discarded non-void await outside suspension profile");
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.CallExpr call) {
                    Ast.TypeRef result = call(call);
                    // A discarded owned result is a temporary owner, dropped at scope end.
                    if (result != null && !result.isBorrow()
                            && !isCopy.test(result)) define("$discarded" + nextOwner, false);
                } else if (stmt instanceof Ast.ExprStmt expression && expression.expression() instanceof Ast.AssignExpr assignment
                        && assignment.target() instanceof Ast.MemberExpr member && !closedRegion()) {
                    String base = scalarPlace(member, true);
                    copyOperands(assignment.value(), true);
                    if (loans.containsKey(base)) throughLoan(base, true);
                    else emit("{\"op\":\"Write\",\"owner\":" + owner(base) + "}");
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.AssignExpr assign && !closedRegion()) {
                    assignment(assign);
                } else if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
                    if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after a jump");
                    jump(stmt instanceof Ast.BreakStmt);
                    return true;
                } else if (stmt instanceof Ast.ForStmt loop) {
                    loop(loop.initializer(), loop.condition(), loop.update(), loop.body());
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.RuntimeCallExpr runtime
                        && runtime.operation().equals("throw") && catchExit != null) {
                    if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after throw");
                    if (runtime.arguments().size() != 1 || !(runtime.arguments().getFirst() instanceof Ast.NewExpr error)
                            || !Ast.TypeRef.simple("Error").equals(error.type())
                            || classes.get("Error") == null || !TypeChecker.isPreludeClass(classes.get("Error"))
                            || error.arguments().size() != 1
                            || !(error.arguments().getFirst() instanceof Ast.LiteralExpr literal)
                            || !(literal.value() instanceof String))
                        throw new Unsupported("unproved thrown payload");
                    exceptionalEdge(); // Error allocation can fail before transfer
                    int payload = define("$throw:" + nextOwner, false);
                    consume(payload); // transfer to the exceptional continuation
                    recordExit(catchExit);
                    return true;
                } else if (stmt instanceof Ast.LoopStmt loop) {
                    loop(null, null, null, loop.body());
                } else if (stmt instanceof Ast.TryStmt attempt) {
                    if (tryStatement(attempt)) {
                        if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after try");
                        return true;
                    }
                } else if (stmt instanceof Ast.IfStmt conditional) {
                    if (ifStatement(conditional)) {
                        if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after return");
                        return true;
                    }
                } else {
                    throw new Unsupported(stmt.getClass().getSimpleName() + " outside " + PROFILE);
                }
                for (String name : loans.keySet()) if (!before.contains(name)) ownLoans.add(name);
                for (int o = ownersBefore; o < nextOwner; o++) ownOwners.add(o);
                if (!loanDeclarations.isEmpty()) endProvedLoans(stmt);
                if (!suspensionProfile) endLoansLastUsedAt(i, lastUse, ownLoans);
            }
            if (!suspensionProfile) endLoansLastUsedAt(Integer.MAX_VALUE, Map.of(), ownLoans);
            if (scoped) endScope(ownOwners);
            return false;
        }

        /**
         * Release a scope's owners, last defined first: Drop, or DropIfOwned when
         * consumed on only some paths. A Copy local frees nothing, but its scope
         * still ends: a loop body re-introduces it on the next iteration.
         */
        private void endScope(List<Integer> ownOwners) {
            for (int k = ownOwners.size() - 1; k >= 0; k--) {
                int o = ownOwners.get(k);
                if (must.contains(o)) continue;
                emit("{\"op\":\"" + (may.contains(o) ? "DropIfOwned" : "Drop") + "\",\"owner\":" + o + "}");
                must.add(o);
                may.add(o);
            }
        }

        /** Owners defined inside a finished nested construct are out of scope after it. */
        private void outOfScope(int firstOwner) {
            for (int o = firstOwner; o < nextOwner; o++) {
                must.add(o);
                may.add(o);
            }
        }

        /**
         * `break` / `continue`: end the loans and scopes opened inside the loop,
         * innermost first, then record the edge for the loop to wire up.
         */
        private void jump(boolean isBreak) {
            if (loops.isEmpty()) throw new Unsupported((isBreak ? "break" : "continue") + " outside a loop");
            LoopFrame frame = loops.getLast();
            for (Map.Entry<String, int[]> live : new ArrayList<>(loans.entrySet())) {
                if (frame.outerLoans.contains(live.getKey())) continue;
                emit("{\"op\":\"EndBorrow\",\"loan\":" + live.getValue()[0] + "}");
                loans.remove(live.getKey());
            }
            for (int s = scopes.size() - 1; s >= frame.scopeDepth; s--) endScope(scopes.get(s));
            (isBreak ? frame.breaks : frame.continues)
                    .add(new Jump(current, new HashSet<>(must), new HashSet<>(may)));
        }

        /**
         * Statements in a try body, and in a loop that can suspend, need an edge
         * for every operation that can throw. Only the closed allocation, move and
         * scalar forms below have one.
         */
        private boolean closedRegion() {
            return catchExit != null || suspensionProfile && !loops.isEmpty();
        }

        /** if / else-if / else as a structured CFG. True when every arm exits. */
        private boolean ifStatement(Ast.IfStmt conditional) {
            int firstArmOwner = nextOwner;
            Map<String, Integer> savedOwners = new HashMap<>(owners);
            Map<String, int[]> savedLoans = new LinkedHashMap<>(loans);
            List<Integer> ends = new ArrayList<>();
            List<Set<Integer>> endMust = new ArrayList<>();
            List<Set<Integer>> endMay = new ArrayList<>();
            Map<String, Ast.TypeRef> savedTypes = new HashMap<>(types);
            Map<String, Ast.BindingStmt> savedDeclarations = new HashMap<>(loanDeclarations);
            for (Ast.IfBranch branch : conditional.branches()) {
                if (suspensionProfile || catchExit != null) {
                    if (!suspensionScalar(branch.condition()).name().equals("bool"))
                        throw new Unsupported("unproved structured condition");
                } else copyOperands(branch.condition(), true);
                int test = current; // before newBlock(), which moves current
                int thenBlock = newBlock();
                int elseBlock = newBlock();
                successors.get(test).add(thenBlock);
                successors.get(test).add(elseBlock);

                Set<Integer> mustAtTest = new HashSet<>(must);
                Set<Integer> mayAtTest = new HashSet<>(may);
                current = thenBlock;
                branchDepth++;
                boolean terminal = lowerList(branch.body(), new HashSet<>(), true);
                branchDepth--;
                if (!terminal) {
                    ends.add(current);
                    endMust.add(new HashSet<>(must));
                    endMay.add(new HashSet<>(may));
                }
                owners.clear();
                owners.putAll(savedOwners);
                loans.clear();
                loans.putAll(savedLoans);
                types.clear();
                types.putAll(savedTypes);
                loanDeclarations.clear();
                loanDeclarations.putAll(savedDeclarations);
                must.clear();
                must.addAll(mustAtTest);
                may.clear();
                may.addAll(mayAtTest);
                current = elseBlock;
            }
            branchDepth++;
            boolean terminalElse = lowerList(conditional.elseBody(), new HashSet<>(), true);
            branchDepth--;
            if (!terminalElse) {
                ends.add(current);
                endMust.add(new HashSet<>(must));
                endMay.add(new HashSet<>(may));
            }
            owners.clear();
            owners.putAll(savedOwners);
            loans.clear();
            loans.putAll(savedLoans);
            types.clear();
            types.putAll(savedTypes);
            loanDeclarations.clear();
            loanDeclarations.putAll(savedDeclarations);
            if (ends.isEmpty()) return true;
            int join = newBlock();
            must.clear();
            must.addAll(endMust.getFirst());
            may.clear();
            for (int k = 0; k < ends.size(); k++) {
                successors.get(ends.get(k)).add(join);
                must.retainAll(endMust.get(k));
                may.addAll(endMay.get(k));
            }
            outOfScope(firstArmOwner);
            current = join;
            return false;
        }

        private ExitCollector newCollector() {
            return new ExitCollector(Set.copyOf(owners.values()), Set.copyOf(loans.keySet()), new ArrayList<>());
        }

        private FlowEnd flowEnd() {
            return new FlowEnd(current, Set.copyOf(must), Set.copyOf(may));
        }

        private void joinEnds(List<FlowEnd> ends) {
            int join = newBlock();
            must.clear();
            must.addAll(ends.getFirst().must());
            may.clear();
            for (FlowEnd end : ends) {
                successors.get(end.block()).add(join);
                must.retainAll(end.must());
                may.addAll(end.may());
            }
        }

        private void dropRegionLocals(Set<Integer> outerOwners) {
            List<Integer> local = owners.values().stream().distinct().filter(id -> !outerOwners.contains(id))
                    .sorted(java.util.Comparator.reverseOrder()).toList();
            for (int id : local) {
                if (must.contains(id)) continue;
                // Even Copy slot identities in a repeating scope must be retired
                // before reinitialization on the next iteration.
                emit("{\"op\":\"" + (may.contains(id) ? "DropIfOwned" : "Drop") + "\",\"owner\":" + id + "}");
                must.add(id);
                may.add(id);
            }
        }

        private void recordExit(ExitCollector exits) {
            if (!loans.keySet().equals(exits.outerLoans()))
                throw new Unsupported("structured exit with a changed lexical loan set");
            dropRegionLocals(exits.outerOwners());
            exits.ends().add(flowEnd());
        }

        /** `x = expr` on a Copy local: read the operands, then write the owner. */
        private void assignment(Ast.AssignExpr assign) {
            if (!(assign.target() instanceof Ast.NameExpr target) || loans.containsKey(target.name())) {
                throw new Unsupported("assignment to a field, element or borrow local");
            }
            int owner = owner(target.name());
            if (!copy.get(owner)) throw new Unsupported("reassignment of a move-only local");
            copyOperands(assign.value(), true);
            emit("{\"op\":\"Write\",\"owner\":" + owner + "}");
        }

        /**
         * `for (init; cond; update) { body }`, `while cond { body }` (parsed as a
         * ForStmt without init/update) and `loop { body }` as a loop CFG:
         * entry -> head(cond) -> body -> [update ->] head, and head -> exit when
         * there is an exit test. `continue` jumps to the update (or head) and
         * `break` to the exit; a loop without an exit test must break. The
         * initializer must bind a Copy value.
         */
        private void loop(Ast.Stmt initializer, Ast.Expr condition, Ast.Expr update, List<Ast.Stmt> body) {
            // An exceptional edge out of a loop, and a suspension inside a loop that is
            // itself nested, have no proof here.
            if (catchExit != null) throw new Unsupported("loop inside try");
            if (suspensionProfile) requireClosedControl();
            boolean exitTest = condition != null
                    && !(condition instanceof Ast.LiteralExpr literal && Boolean.TRUE.equals(literal.value()));
            if (update != null && !(update instanceof Ast.AssignExpr)) {
                throw new Unsupported("non-assignment loop update");
            }
            Map<String, Integer> savedOwners = new HashMap<>(owners);
            Map<String, int[]> savedLoans = new LinkedHashMap<>(loans);
            Map<String, Ast.TypeRef> savedTypes = new HashMap<>(types);
            Map<String, Ast.BindingStmt> savedDeclarations = new HashMap<>(loanDeclarations);
            if (initializer != null) {
                if (!(initializer instanceof Ast.BindingStmt init)) {
                    throw new Unsupported("non-binding loop initializer");
                }
                int ownersBefore = nextOwner;
                binding(init);
                for (int o = ownersBefore; o < nextOwner; o++) {
                    if (!copy.get(o)) throw new Unsupported("move-only loop variable");
                }
                if (!loans.keySet().equals(savedLoans.keySet())) throw new Unsupported("borrow loop variable");
            }
            int entry = current;
            int head = newBlock();
            successors.get(entry).add(head);
            if (exitTest) copyOperands(condition, true);
            int bodyBlock = newBlock();
            successors.get(head).add(bodyBlock);
            int exit = -1;
            if (exitTest) {
                exit = newBlock();
                successors.get(head).add(exit);
            }
            Set<Integer> mustAtHead = new HashSet<>(must);
            Set<Integer> mayAtHead = new HashSet<>(may);
            int firstBodyOwner = nextOwner;
            current = bodyBlock;
            LoopFrame frame = new LoopFrame(scopes.size(), new HashSet<>(loans.keySet()));
            loops.add(frame);
            boolean terminated;
            try {
                terminated = lowerList(body, new HashSet<>(), true);
            } finally {
                loops.removeLast();
            }
            List<Jump> backs = new ArrayList<>(frame.continues);
            if (!terminated) {
                if (suspensionProfile) emit("{\"op\":\"Suspend\"}"); // implicit cooperative back edge
                backs.add(new Jump(current, new HashSet<>(must), new HashSet<>(may)));
            }
            if (!backs.isEmpty()) {
                // A later iteration may see the body's effects; zero iterations may not.
                Set<Integer> backMust = new HashSet<>(backs.getFirst().must());
                Set<Integer> backMay = new HashSet<>();
                for (Jump j : backs) {
                    backMust.retainAll(j.must());
                    backMay.addAll(j.may());
                }
                if (update != null && backs.size() == 1) {
                    // One way back: the update ends the body block itself.
                    current = backs.getFirst().block();
                    assignment((Ast.AssignExpr) update);
                    successors.get(current).add(head);
                } else {
                    int target = head;
                    if (update != null) {
                        target = newBlock();
                        must.clear();
                        must.addAll(backMust);
                        may.clear();
                        may.addAll(backMay);
                        assignment((Ast.AssignExpr) update);
                        successors.get(current).add(head);
                    }
                    for (Jump j : backs) successors.get(j.block()).add(target);
                }
                mustAtHead.retainAll(backMust);
                mayAtHead.addAll(backMay);
            }
            owners.clear();
            owners.putAll(savedOwners);
            loans.clear();
            loans.putAll(savedLoans);
            types.clear();
            types.putAll(savedTypes);
            loanDeclarations.clear();
            loanDeclarations.putAll(savedDeclarations);
            List<Jump> exits = new ArrayList<>(frame.breaks);
            if (exitTest) exits.addFirst(new Jump(head, mustAtHead, mayAtHead));
            if (exits.isEmpty()) throw new Unsupported("loop without an exit test or break");
            if (exit < 0) exit = newBlock();
            must.clear();
            must.addAll(exits.getFirst().must());
            may.clear();
            for (Jump j : exits) {
                if (j.block() != head) successors.get(j.block()).add(exit);
                must.retainAll(j.must());
                may.addAll(j.may());
            }
            outOfScope(firstBodyOwner);
            current = exit;
        }

        /** Trap an actual exceptional edge at a potentially throwing operation.
         * The normal successor keeps the original local ownership state. */
        private void exceptionalEdge() {
            if (catchExit == null) return;
            FlowEnd normal = flowEnd();
            int source = current;
            int unwind = newBlock();
            successors.get(source).add(unwind);
            recordExit(catchExit);
            int next = newBlock();
            successors.get(source).add(next);
            must.clear();
            must.addAll(normal.must());
            may.clear();
            may.addAll(normal.may());
        }

        private boolean tryStatement(Ast.TryStmt attempt) {
            requireClosedControl();
            if (attempt.errorName() == null || ownsName(attempt.errorName()) || !attempt.finallyBody().isEmpty()
                    || referencedNames(attempt.catchBody()).contains(attempt.errorName()))
                throw new Unsupported("catch payload use or finally outside closed control profile");
            Map<String, Integer> savedOwners = new HashMap<>(owners);
            Map<String, Ast.TypeRef> savedTypes = new HashMap<>(types);
            ExitCollector exceptional = newCollector();
            catchExit = exceptional;
            List<FlowEnd> normal = new ArrayList<>();
            if (!lowerList(attempt.body(), new HashSet<>(), true)) normal.add(flowEnd());
            catchExit = null;
            if (exceptional.ends().isEmpty()) throw new Unsupported("catch has no admitted exceptional edge");
            owners.clear();
            owners.putAll(savedOwners);
            types.clear();
            types.putAll(savedTypes);
            joinEnds(exceptional.ends());
            // The caught exception is owned, but this profile does not permit
            // reading or forwarding it.
            int error = define(attempt.errorName(), false);
            boolean terminal = lowerList(attempt.catchBody(), new HashSet<>(), true);
            if (!terminal) {
                consume(error);
                normal.add(flowEnd());
            }
            owners.clear();
            owners.putAll(savedOwners);
            types.clear();
            types.putAll(savedTypes);
            if (normal.isEmpty()) return true;
            joinEnds(normal);
            return false;
        }

        private void requireClosedControl() {
            if (!closedDeclarations || !loops.isEmpty() || catchExit != null || branchDepth != 0
                    || !taskResults.isEmpty())
                throw new Unsupported("nested or open structured control profile");
        }

        private int newBlock() {
            if (blocks.size() >= MAX_BLOCKS) throw new Unsupported("block budget exceeded");
            blocks.add(new ArrayList<>());
            successors.add(new ArrayList<>());
            current = blocks.size() - 1;
            return current;
        }

        private void binding(Ast.BindingStmt b) {
            if (aliases.containsKey(b) || owners.containsKey(b.name()) || loans.containsKey(b.name())) {
                throw new Unsupported("alias or shadowing binding '" + b.name() + "'");
            }
            Ast.Expr e = b.initializer();
            if (e == null) throw new Unsupported("binding without initializer");
            if (b.declaredType() != null) types.put(b.name(), b.declaredType());
            if (closedRegion()) {
                regionBinding(b);
                return;
            }
            if (suspensionProfile) {
                suspensionBinding(b);
                return;
            }
            if (e instanceof Ast.RuntimeCallExpr rt && rt.arguments().size() == 1
                    && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                if (rt.operation().equals("borrow")) {
                    int owner = owner(y.name());
                    types.putIfAbsent(b.name(), types.get(y.name()));
                    int loan = nextLoan++;
                    emit("{\"op\":\"Borrow\",\"owner\":" + owner + ",\"loan\":" + loan + ",\"kind\":\"Shared\"}");
                    loans.put(b.name(), new int[] {loan, owner, 0});
                    return;
                }
                if (rt.operation().equals("take")) {
                    int from = owner(y.name());
                    types.putIfAbsent(b.name(), types.get(y.name()));
                    if (copy.get(from)) throw new Unsupported("take! of a Copy value");
                    int into = fresh(b.name(), false);
                    emit("{\"op\":\"Move\",\"from\":" + from + ",\"into\":" + into + "}");
                    must.add(from);
                    may.add(from);
                    return;
                }
                throw new Unsupported("runtime operation '" + rt.operation() + "'");
            }
            if (e instanceof Ast.NameExpr y && !loans.containsKey(y.name())) {
                int from = owner(y.name());
                types.putIfAbsent(b.name(), types.get(y.name()));
                if (copy.get(from)) {
                    read(from);
                    define(b.name(), true);
                } else {
                    // The production checker consumes a move-only name here.
                    int into = fresh(b.name(), false);
                    emit("{\"op\":\"Move\",\"from\":" + from + ",\"into\":" + into + "}");
                    must.add(from);
                    may.add(from);
                }
                return;
            }
            if (e instanceof Ast.NewExpr created) {
                if (created.type() == null || !classes.containsKey(created.type().name())) {
                    throw new Unsupported("constructor of a non-local class");
                }
                types.put(b.name(), created.type());
                for (Ast.Expr argument : created.arguments()) {
                    if (argument instanceof Ast.NewExpr nested && plainTemporary(nested.type())
                            && nested.arguments().isEmpty() && classes.get(created.type().name()).constructor() == null) {
                        // A fresh child moves into the aggregate before publication.
                        consume(define("$field:" + nextOwner, false));
                    } else copyOperands(argument, false);
                }
                define(b.name(), isCopy.test(created.type()));
                return;
            }
            if (e instanceof Ast.CallExpr call) {
                ResultLoan proof = checked.resultLoan().apply(b);
                if (proof != null) {
                    retainedResult(b, call, proof);
                    return;
                }
                Ast.TypeRef result = call(call);
                if (result != null && result.isBorrow()) throw new Unsupported("no checked result loan");
                define(b.name(), result != null && isCopy.test(result));
                if (result != null) types.putIfAbsent(b.name(), result);
                return;
            }
            copyOperands(e, b.declaredType() != null && !b.declaredType().isBorrow() && isCopy.test(b.declaredType()));
            if (b.declaredType() != null && !isCopy.test(b.declaredType())) {
                throw new Unsupported("non-Copy declared type for a scalar initializer");
            }
            define(b.name(), true);
        }

        private void retainedResult(Ast.BindingStmt binding, Ast.CallExpr call, ResultLoan proof) {
            if (!closedDeclarations || call.typeArgumentsPresent() || !proof.type().isBorrow()
                    || proof.type().mutableBorrow() || call.origin() != Ast.CallOrigin.DIRECT)
                throw new Unsupported("unverified shared result shape");
            int root = owner(proof.owner());
            int retained;
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() == proof.operand() && call.arguments().isEmpty()) {
                Ast.MethodDecl method = method(proof.owner(), member.member(), 0);
                if (mutatesReceiver(method) || !proof.type().equals(method.returnType()))
                    throw new Unsupported("unverified receiver result");
                retained = borrow(root);
            } else if (call.callee() instanceof Ast.NameExpr name
                    && !ownsName(name.name()) && functions.containsKey(name.name())) {
                Ast.FunctionDecl target = functions.get(name.name());
                if (target.parameters().size() != call.arguments().size() || DirectNamedCallV1.hasNamed(call))
                    throw new Unsupported("unverified result argument");
                CallLoans temporary = arguments(target.parameters(), call.arguments());
                Integer loan = temporary.operands.get(proof.operand());
                if (loan == null || !temporary.loans.remove(loan))
                    throw new Unsupported("missing retained argument");
                retained = loan;
                temporary.finish();
            } else throw new Unsupported("indirect retained result");
            loans.put(binding.name(), new int[] {retained, root, 0});
            loanDeclarations.put(binding.name(), binding);
            types.put(binding.name(), proof.type().borrowedTarget());
        }

        private void regionBinding(Ast.BindingStmt binding) {
            if (binding.kind() == Ast.BindingKind.LET)
                throw new Unsupported("rebindable structured local");
            Ast.Expr expression = binding.initializer();
            if (expression instanceof Ast.NewExpr created && plainDataClass(created.type())) {
                for (Ast.Expr argument : created.arguments()) suspensionScalar(argument);
                exceptionalEdge(); // allocation may fail before ownership starts
                types.put(binding.name(), created.type());
                define(binding.name(), false, suspensionProfile);
                return;
            }
            if (expression instanceof Ast.RuntimeCallExpr transfer && transfer.operation().equals("take")
                    && transfer.arguments().size() == 1 && transfer.arguments().getFirst() instanceof Ast.NameExpr source
                    && !loans.containsKey(source.name()) && plainDataClass(types.get(source.name()))) {
                int from = owner(source.name());
                int into = fresh(binding.name(), false);
                types.put(binding.name(), types.get(source.name()));
                emit("{\"op\":\"Move\",\"from\":" + from + ",\"into\":" + into + "}");
                must.add(from);
                may.add(from);
                return;
            }
            throw new Unsupported("structured local outside closed allocation/move profile");
        }

        private boolean isBuiltinScalar(Ast.TypeRef type) {
            return type != null && !type.isBorrow() && type.arguments().isEmpty()
                    && (type.name().equals("int") || type.name().equals("bool"))
                    && !classes.containsKey(type.name()) && isCopy.test(type);
        }

        /** Closed scalar-only allocation shape, with no user constructor or cleanup hooks. */
        private boolean plainDataClass(Ast.TypeRef type) {
            if (type == null || type.isBorrow() || !type.arguments().isEmpty()) return false;
            Ast.ClassDecl cls = classes.get(type.name());
            return cls != null && cls.actorKind() == Ast.ActorKind.NONE && !cls.isAbstract()
                    && cls.genericParameters().isEmpty() && cls.parents().isEmpty() && cls.interfaces().isEmpty()
                    && cls.annotations().isEmpty() && cls.methods().isEmpty() && cls.constructor() == null
                    && cls.fields().stream().allMatch(field -> isBuiltinScalar(field.type())
                            && field.annotations().isEmpty() && field.initializer() == null);
        }

        private Ast.TypeRef suspensionScalar(Ast.Expr expression) {
            if (expression instanceof Ast.LiteralExpr literal) {
                if (literal.value() instanceof Long) return Ast.TypeRef.simple("int");
                if (literal.value() instanceof Boolean) return Ast.TypeRef.simple("bool");
            }
            if (expression instanceof Ast.NameExpr named) {
                Ast.TypeRef type = types.get(named.name());
                if (isBuiltinScalar(type) && !loans.containsKey(named.name())) {
                    read(owner(named.name()));
                    return type;
                }
            }
            if (expression instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr named
                    && plainDataClass(types.get(named.name()))) {
                Ast.ClassDecl cls = classes.get(types.get(named.name()).name());
                for (Ast.FieldDecl field : cls.fields()) {
                    if (field.name().equals(member.member()) && isBuiltinScalar(field.type())) {
                        if (loans.containsKey(named.name())) throughLoan(named.name(), false);
                        else read(owner(named.name()));
                        return field.type();
                    }
                }
            }
            if (expression instanceof Ast.BinaryExpr binary
                    && Set.of("+", "eq", "neq", "==", "!=", "<", "<=", ">", ">=").contains(binary.operator())) {
                String left = suspensionScalar(binary.left()).name();
                String right = suspensionScalar(binary.right()).name();
                if (left.equals("int") && right.equals("int")) {
                    if (binary.operator().equals("+")) {
                        exceptionalEdge();
                        return Ast.TypeRef.simple("int");
                    }
                    return Ast.TypeRef.simple("bool");
                }
            }
            throw new Unsupported("unproved scalar expression in suspension profile");
        }

        private void suspensionBinding(Ast.BindingStmt binding) {
            if (binding.kind() == Ast.BindingKind.LET || binding.declaredType() != null
                    || binding.inferredTypeName() != null)
                throw new Unsupported("rebindable or annotated suspension local outside profile");
            Ast.Expr expression = binding.initializer();
            String name = binding.name();
            if (expression instanceof Ast.NewExpr created && plainDataClass(created.type())) {
                // The only admitted allocation is a typed plain record of
                // scalar fields. The checker verified its constructor arguments.
                for (Ast.Expr argument : created.arguments()) suspensionScalar(argument);
                types.put(name, created.type());
                define(name, false, true);
                return;
            }
            if (expression instanceof Ast.RuntimeCallExpr rt && rt.operation().equals("borrow")
                    && rt.arguments().size() == 1 && rt.arguments().getFirst() instanceof Ast.NameExpr source
                    && plainDataClass(types.get(source.name())) && !loans.containsKey(source.name())) {
                int origin = owner(source.name());
                int loan = borrow(origin, false);
                types.put(name, types.get(source.name()));
                loans.put(name, new int[] {loan, origin, 0});
                loanDeclarations.put(name, binding);
                return;
            }
            if (expression instanceof Ast.TaskExpr task && checkedCaptureFreeTask.test(task)
                    && task.domain() == Ast.ExecutionDomain.CPU && !task.legacyNb()
                    && !task.typedCountedSelectI64() && !task.typedDefaultSelectI64()
                    && isBuiltinScalar(task.payloadType()) && task.payloadType().name().equals("int")
                    && task.body().size() == 1 && task.body().getFirst() instanceof Ast.ReturnStmt result
                    && result.value() instanceof Ast.LiteralExpr literal && literal.value() instanceof Long) {
                // The checked identity proves an empty capture set. The literal
                // body has no additional ownership/wait effects of its own.
                types.put(name, new Ast.TypeRef("TaskFuture", List.of(task.payloadType()), false));
                taskResults.add(define(name, false));
                return;
            }
            Ast.TypeRef result = expression instanceof Ast.AwaitExpr awaited
                    ? awaited(awaited, true) : suspensionScalar(expression);
            if (!isBuiltinScalar(result)) throw new Unsupported("non-scalar suspension local");
            types.put(name, result);
            define(name, true, true);
        }

        private void endProvedLoans(Ast.Stmt statement) {
            var it = loans.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                Ast.BindingStmt declaration = loanDeclarations.get(entry.getKey());
                if (declaration != null && provedLoanExpiry.test(declaration, statement)) {
                    if (branchDepth != 0 || !loops.isEmpty() || catchExit != null)
                        throw new Unsupported("branch-local expiry needs a control-edge proof");
                    emit("{\"op\":\"EndBorrow\",\"loan\":" + entry.getValue()[0] + "}");
                    it.remove();
                }
            }
        }

        /** Explicit await on an admitted task, a host timer, or a joined owned call. */
        private Ast.TypeRef awaited(Ast.AwaitExpr awaited, boolean valueContext) {
            if (awaited.coreAdapter()) throw new Unsupported("await adapter outside suspension profile");
            Ast.Expr operand = awaited.expression();
            if (operand instanceof Ast.NameExpr named) {
                int task = owner(named.name());
                if (!valueContext || !taskResults.contains(task) || must.contains(task))
                    throw new Unsupported("unproved task result capability");
                emit("{\"op\":\"Suspend\"}");
                consume(task);
                return types.get(named.name()).arguments().getFirst();
            }
            if (!(operand instanceof Ast.CallExpr call) || call.typeArgumentsPresent())
                throw new Unsupported("computed await outside suspension profile");
            Ast.TypeRef result;
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr root && root.name().equals("process")
                    && member.member().equals("sleep_async") && !ownsName("process")
                    && !functions.containsKey("process") && !classes.containsKey("process")
                    && call.arguments().size() == 1) {
                if (valueContext || !suspensionScalar(call.arguments().getFirst()).name().equals("int"))
                    throw new Unsupported("unproved timer wait");
                // The closed typed source has no shadowing declaration/import.
                result = Ast.TypeRef.simple("void");
            } else if (call.callee() instanceof Ast.NameExpr named && valueContext) {
                Ast.FunctionDecl target = functions.get(named.name());
                if (target == null || !target.suspends() || target.async() || target.generator()
                        || target.kind() != Ast.CallableKind.FNC || target.actorKind() != Ast.ActorKind.NONE
                        || target.structural() || target.trapped() || target.nonLexical()
                        || !target.genericParameters().isEmpty() || !target.effects().isEmpty()
                        || !target.annotations().isEmpty() || !isBuiltinScalar(target.returnType())
                        || target.parameters().size() != call.arguments().size()) {
                    throw new Unsupported("unproved joined suspending callable");
                }
                for (int i = 0; i < target.parameters().size(); i++) {
                    Ast.Param formal = effectiveParam.apply(target.parameters().get(i));
                    Ast.Expr actual = call.arguments().get(i);
                    if (!formal.consuming() && formal.receives() == null || !plainDataClass(formal.type()) || formal.structural()
                            || !(actual instanceof Ast.RuntimeCallExpr transfer) || !transfer.operation().equals("take")
                            || transfer.arguments().size() != 1 || !(transfer.arguments().getFirst() instanceof Ast.NameExpr source)
                            || !formal.type().equals(types.get(source.name())) || loans.containsKey(source.name())) {
                        throw new Unsupported("joined suspension needs an explicit proved owned argument");
                    }
                    int origin = owner(source.name());
                    // The closed scalar-field class and successful typed async
                    // boundary prove Send. Transfer occurs before the wait.
                    emit("{\"op\":\"TaskCaptureMove\",\"owner\":" + origin + "}");
                    must.add(origin);
                    may.add(origin);
                }
                result = target.returnType();
            } else throw new Unsupported("unresolved suspension call");
            int receipt = define("$await:" + nextOwner, false);
            emit("{\"op\":\"Suspend\"}");
            consume(receipt);
            exceptionalEdge();
            return result;
        }

        private boolean ownsName(String name) {
            return owners.containsKey(name) || loans.containsKey(name);
        }

        private void returned(Ast.ReturnStmt ret) {
            Ast.Expr e = ret.value();
            if (e == null) return;
            if (suspensionProfile || catchExit != null) {
                suspensionScalar(e);
                return;
            }
            if (e instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                    && loan.arguments().size() == 1 && loan.arguments().getFirst() instanceof Ast.MemberExpr field
                    && field.receiver() instanceof Ast.NameExpr source && loans.containsKey(source.name())
                    && fieldDecl(types.get(source.name()), field.member()) != null) {
                throughLoan(source.name(), false);
                return;
            }
            if (namedLifetimes != null && e instanceof Ast.NameExpr named
                    && loans.containsKey(named.name())
                    && namedLifetimes.resultLifetime().equals(namedLifetimes.parameterLifetimes().get(named.name()))) {
                throughLoan(named.name(), false);
                return;
            }
            if (e instanceof Ast.NameExpr y && !loans.containsKey(y.name())) {
                int owner = owner(y.name());
                if (copy.get(owner)) read(owner);
                else consume(owner); // moved out to the caller
                return;
            }
            if (e instanceof Ast.RuntimeCallExpr rt && rt.operation().equals("take")
                    && rt.arguments().size() == 1 && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                consume(owner(y.name()));
                return;
            }
            if (e instanceof Ast.CallExpr call) {
                call(call);
                return;
            }
            if (e instanceof Ast.NewExpr created && created.type() != null
                    && classes.containsKey(created.type().name())) {
                for (Ast.Expr argument : created.arguments()) copyOperands(argument, false);
                if (plainTemporary(created.type())) {
                    // Moves out of the function use the same Drop convention
                    // as returning a named affine parameter above.
                    consume(define("$return:" + nextOwner, false));
                }
                return;
            }
            copyOperands(e, returnsCopy);
        }

        /**
         * A direct call of a top-level function, or of a method of a local
         * class on a named receiver. Returns the result type (null: none).
         */
        private Ast.TypeRef call(Ast.CallExpr call) {
            if (closedRegion())
                throw new Unsupported("call without structured exceptional-effect proof");
            if (call.typeArgumentsPresent()) throw new Unsupported("generic call");
            if (call.callee() instanceof Ast.NameExpr name) {
                Ast.FunctionDecl callee = functions.get(name.name());
                if (callee == null || callee.namedLifetimes() != null || callee.suspends() || callee.async()
                        || callee.parameters().size() != call.arguments().size()) {
                    throw new Unsupported("call of an unknown function or arity mismatch");
                }
                if (DirectNamedCallV1.hasNamed(call)) {
                    var plan = checked.dispatch().get(call);
                    if (plan == null || plan.function() != callee || plan.argumentBinding() == null)
                        throw new Unsupported("unproved named argument order");
                    arguments(DirectNamedCallV1.sourceParameters(callee, plan.argumentBinding()),
                            DirectNamedCallV1.sourceArguments(call)).finish();
                    return callee.returnType();
                }
                CallLoans temporary = arguments(callee.parameters(), call.arguments());
                temporary.finish();
                return callee.returnType();
            }
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr receiver) {
                Ast.MethodDecl method = method(receiver.name(), member.member(), call.arguments().size());
                // The object is lent before the arguments, as in the production
                // checker (atto-spec language/implicit-argument-borrow-v1.md).
                boolean mutating = mutatesReceiver(method);
                boolean lent = loans.containsKey(receiver.name());
                if (lent && mutating && referencedNames(call.arguments()).contains(receiver.name())) {
                    throw new Unsupported("argument reads the lent object that its method writes");
                }
                int loan = lent ? 0 : borrow(owner(receiver.name()), mutating);
                CallLoans temporary = DirectNamedCallV1.hasNamed(call)
                        ? arguments(DirectNamedCallV1.sourceParameters(method.parameters(), DirectNamedCallV1.accepted(
                                DirectNamedCallV1.names(method.parameters()), call.arguments())),
                                DirectNamedCallV1.sourceArguments(call))
                        : arguments(method.parameters(), call.arguments());
                if (lent) throughLoan(receiver.name(), mutating);
                else temporary.loans.add(loan);
                temporary.finish();
                return method.returnType();
            }
            throw new Unsupported("indirect call");
        }

        /** All invocation loans span evaluation of later arguments. Only
         * synthetic whole temporaries are retired here, in reverse order. */
        private final class CallLoans {
            final List<Integer> loans = new ArrayList<>();
            final List<Integer> fresh = new ArrayList<>();
            final Map<Ast.Expr, Integer> operands = new java.util.IdentityHashMap<>();

            void finish() {
                for (int id : loans) emit("{\"op\":\"EndBorrow\",\"loan\":" + id + "}");
                for (int owner : fresh.reversed()) consume(owner);
            }
        }

        private boolean plainTemporary(Ast.TypeRef type) {
            if (type == null || type.isBorrow() || !type.arguments().isEmpty() || isCopy.test(type)) return false;
            var cls = classes.get(type.name());
            return cls != null && cls.actorKind() == Ast.ActorKind.NONE && !cls.isAbstract()
                    && cls.genericParameters().isEmpty() && cls.parents().isEmpty() && cls.interfaces().isEmpty()
                    && cls.annotations().isEmpty() && cls.methods().isEmpty() && cls.constructor() == null
                    && cls.fields().stream().allMatch(field -> isBuiltinScalar(field.type())
                            && field.annotations().isEmpty() && (field.initializer() == null
                                || field.initializer() instanceof Ast.LiteralExpr));
        }

        private int freshRead(Ast.Expr target, Ast.TypeRef expected) {
            if (!plainTemporary(expected)) throw new Unsupported("unproved temporary layout");
            if (target instanceof Ast.NewExpr created && expected.equals(created.type())) {
                for (Ast.Expr argument : created.arguments()) copyOperands(argument, true);
            } else if (target instanceof Ast.CallExpr invocation
                    && invocation.callee() instanceof Ast.NameExpr name
                    && functions.containsKey(name.name())
                    && functions.get(name.name()).body().size() == 1
                    && functions.get(name.name()).body().getFirst() instanceof Ast.ReturnStmt result
                    && result.value() instanceof Ast.NewExpr created
                    && expected.equals(created.type()) && expected.equals(call(invocation))) {
                // The factory transfer and its caller's new root have separate
                // identities in their respective function graphs.
            } else {
                throw new Unsupported("no direct owned temporary source");
            }
            return define("$temporary:" + nextOwner, false);
        }

        private CallLoans arguments(List<Ast.Param> formals, List<Ast.Expr> actuals) {
            CallLoans temporary = new CallLoans();
            for (int i = 0; i < actuals.size(); i++) {
                Ast.Param p = effectiveParam.apply(formals.get(i));
                Ast.Expr a = actuals.get(i);
                if (p.type() == null || p.structural()) {
                    throw new Unsupported("structural or untyped formal");
                }
                if (p.receives() != null && a instanceof Ast.RuntimeCallExpr rt && rt.operation().equals("take")
                        && rt.arguments().size() == 1 && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                    consume(owner(y.name()));
                    continue;
                }
                if (p.type().isBorrow()) {
                    // Effective loan formal: a temporary loan for the call,
                    // or a reborrow through an existing borrow local.
                    boolean mutable = p.type().mutableBorrow();
                    Ast.Expr target = a instanceof Ast.RuntimeCallExpr rt && rt.operation().equals("borrow")
                            && rt.arguments().size() == 1 ? rt.arguments().getFirst() : a;
                    if (mutable && !(a instanceof Ast.RuntimeCallExpr))
                        throw new Unsupported("writable argument lacks an explicit call loan");
                    if (!mutable && (target instanceof Ast.NewExpr || target instanceof Ast.CallExpr)) {
                        int root = freshRead(target, p.type().borrowedTarget());
                        temporary.fresh.add(root);
                        temporary.loans.add(borrow(root));
                        continue;
                    }
                    if (!(target instanceof Ast.NameExpr y)) throw new Unsupported("borrowed argument has no rooted place");
                    if (loans.containsKey(y.name())) {
                        throughLoan(y.name(), mutable);
                    } else {
                        int id = borrow(owner(y.name()), mutable);
                        temporary.loans.add(id);
                        temporary.operands.put(a, id);
                    }
                    continue;
                }
                if (a instanceof Ast.NameExpr y && loans.containsKey(y.name())) {
                    throw new Unsupported("borrow local consumed by an owned formal");
                }
                if (a instanceof Ast.RuntimeCallExpr rt && rt.arguments().size() == 1
                        && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                    if (rt.operation().equals("take") && !isCopy.test(p.type())) {
                        consume(owner(y.name()));
                    } else {
                        throw new Unsupported("argument marker does not match its formal");
                    }
                } else if (a instanceof Ast.NameExpr y && !loans.containsKey(y.name())) {
                    int owner = owner(y.name());
                    if (copy.get(owner)) read(owner);
                    else consume(owner);
                } else {
                    copyOperands(a, isCopy.test(p.type()));
                }
            }
            return temporary;
        }

        /** The unique method of a local, non-generic, non-actor class without parents. */
        private Ast.MethodDecl method(String receiver, String name, int arity) {
            Ast.TypeRef type = types.get(receiver);
            Ast.ClassDecl cls = type == null ? null : classes.get(type.name());
            if (cls == null || cls.actorKind() != Ast.ActorKind.NONE || !cls.genericParameters().isEmpty()
                    || !cls.parents().isEmpty() || !type.arguments().isEmpty()) {
                throw new Unsupported("method call on a receiver of unknown or non-local class");
            }
            Ast.MethodDecl found = null;
            for (Ast.MethodDecl m : cls.methods()) {
                if (!m.name().equals(name)) continue;
                if (found != null) throw new Unsupported("overloaded method");
                found = m;
            }
            if (found == null || found.parameters().size() != arity || found.isStatic() || found.isAbstract()
                    || found.async() || found.suspends() || found.structural()
                    || !found.genericParameters().isEmpty() || !found.effects().isEmpty()) {
                throw new Unsupported("unsupported method target");
            }
            return found;
        }

        /** The production checker's receiver rule (OwnershipChecker method calls). */
        private boolean mutatesReceiver(Ast.MethodDecl m) {
            if (m.explicitReceiverType() != null) {
                if (!m.explicitReceiverType().isBorrow()) throw new Unsupported("by-value method receiver");
                return m.explicitReceiverType().isBorrow() && m.explicitReceiverType().mutableBorrow();
            }
            return dev.oreslang.ast.AnnotationExpander.isGeneratedFromJsonSetter(m)
                    || writesReceiver.test(m);
        }

        /**
         * Scalar expression: only Copy reads are ownership-relevant. A field
         * read {@code x.f} is admitted only where the value is known to be
         * Copy ({@code scalar}), so it can never be a hidden partial move.
         */
        private void copyOperands(Ast.Expr e, boolean scalar) {
            if (e instanceof Ast.LiteralExpr) return;
            if (e instanceof Ast.NameExpr name) {
                if (loans.containsKey(name.name())) throw new Unsupported("borrow local used as a value");
                int owner = owner(name.name());
                if (!copy.get(owner)) throw new Unsupported("move-only operand in a scalar expression");
                read(owner);
                return;
            }
            if (e instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.CallExpr call
                    && call.callee() instanceof Ast.NameExpr name && functions.containsKey(name.name())
                    && functions.get(name.name()).namedLifetimes() != null) {
                namedProjection(member, call, functions.get(name.name()));
                return;
            }
            if (e instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.MemberExpr) {
                String base = scalarPlace(member, false);
                if (loans.containsKey(base)) throughLoan(base, false);
                else read(owner(base));
                return;
            }
            if (e instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr receiver
                    && (scalar || scalarField(receiver.name(), member.member()))) {
                if (loans.containsKey(receiver.name())) throughLoan(receiver.name(), false);
                else read(owner(receiver.name()));
                return;
            }
            if (e instanceof Ast.CallExpr call) {
                // A nested call: its result is a detached Copy value.
                Ast.TypeRef result = call(call);
                if (result == null || result.isBorrow()
                        || !isCopy.test(result)) {
                    throw new Unsupported("non-Copy call result inside an expression");
                }
                return;
            }
            if (e instanceof Ast.BinaryExpr bin) {
                copyOperands(bin.left(), true);
                if (bin.operator().equals("&&") || bin.operator().equals("||")) {
                    FlowEnd skip = flowEnd();
                    int evaluateRight = newBlock();
                    successors.get(skip.block()).add(evaluateRight);
                    copyOperands(bin.right(), true);
                    joinEnds(List.of(skip, flowEnd()));
                } else copyOperands(bin.right(), true);
                return;
            }
            if (e instanceof Ast.UnaryExpr un) {
                copyOperands(un.operand(), true);
                return;
            }
            throw new Unsupported(e.getClass().getSimpleName() + " outside " + PROFILE);
        }

        private Ast.FieldDecl fieldDecl(Ast.TypeRef type, String fieldName) {
            if (type == null || !type.arguments().isEmpty() || type.inferArguments()) return null;
            Ast.ClassDecl cls = classes.get(type.name());
            if (cls == null || cls.actorKind() != Ast.ActorKind.NONE || !cls.parents().isEmpty()
                    || !cls.interfaces().isEmpty() || !cls.genericParameters().isEmpty()) return null;
            for (var field : cls.fields()) if (field.name().equals(fieldName)) return field;
            return null;
        }

        // The v1 graph tracks the enclosing root. Do not model index
        // evaluation, getters or conversions as field-only operations.
        private String scalarPlace(Ast.MemberExpr leaf, boolean write) {
            List<String> path = new ArrayList<>();
            Ast.Expr root = leaf;
            while (root instanceof Ast.MemberExpr field && path.size() < 32) {
                path.add(field.member());
                root = field.receiver();
            }
            if (!(root instanceof Ast.NameExpr name)) throw new Unsupported("computed projection");
            Ast.TypeRef type = types.get(name.name());
            for (int i = path.size() - 1; i >= 0; i--) {
                Ast.FieldDecl field = fieldDecl(type, path.get(i));
                if (field == null) throw new Unsupported("unknown projected field");
                if (write && (i == 0 ? field.bindingKind() != Ast.BindingKind.LET : !field.mutableReferent()))
                    throw new Unsupported("field permission rejection needs a projected-place graph");
                type = field.type();
            }
            if (!isBuiltinScalar(type)) throw new Unsupported("unknown scalar field");
            return name.name();
        }

        private boolean scalarField(String receiver, String member) {
            Ast.TypeRef type = types.get(receiver);
            return (plainDataClass(type) || plainTemporary(type)) && classes.get(type.name()).fields().stream()
                    .anyMatch(field -> field.name().equals(member) && isBuiltinScalar(field.type()));
        }

        /** A typed selector returns one of its incoming shared loans. Preserve
         * all call loans until projection, and model each possible return origin
         * as a distinct CFG edge before ending the loans at their common join. */
        private void namedProjection(Ast.MemberExpr member, Ast.CallExpr call, Ast.FunctionDecl target) {
            if (!closedDeclarations || ownsName(target.name()) || call.typeArgumentsPresent()
                    || call.origin() != Ast.CallOrigin.DIRECT
                    || call.arguments().size() != target.parameters().size()) {
                throw new Unsupported("unproved named lifetime projection");
            }
            Ast.TypeRef referent = target.genericParameters().isEmpty()
                    ? target.returnType().borrowedTarget() : null;
            Map<String, int[]> incoming = new LinkedHashMap<>();
            for (int i = 0; i < target.parameters().size(); i++) {
                Ast.Param formal = target.parameters().get(i);
                Ast.Expr actual = call.arguments().get(i);
                if (formal.type().isBorrow()) {
                    if (!(actual instanceof Ast.NameExpr named) || loans.containsKey(named.name())
                            || types.get(named.name()) == null || (referent != null && !referent.equals(types.get(named.name()))))
                        throw new Unsupported("named lifetime argument is not a stable owned local");
                    referent = types.get(named.name());
                    int origin = owner(named.name());
                    incoming.put(formal.name(), new int[] {borrow(origin), origin});
                } else {
                    if (!isBuiltinScalar(formal.type())) throw new Unsupported("unproved selector scalar");
                    copyOperands(actual, true);
                }
            }
            if (referent == null || !NamedLifetimeSelectorProfile.readonlyIntField(classes.get(referent.name()), member.member()))
                throw new Unsupported("missing selector field");
            // The production lifetime profile verifies each direct return,
            // and verifies that this call is an immediate immutable projection.
            List<String> origins = new ArrayList<>();
            for (Ast.Stmt stmt : target.body()) {
                if (stmt instanceof Ast.ReturnStmt ret && ret.value() instanceof Ast.NameExpr name)
                    origins.add(name.name());
                else if (stmt instanceof Ast.IfStmt branch
                        && branch.branches().size() == 1 && branch.elseBody().isEmpty()
                        && branch.branches().getFirst().body().size() == 1
                        && branch.branches().getFirst().body().getFirst() instanceof Ast.ReturnStmt ret
                        && ret.value() instanceof Ast.NameExpr named)
                    origins.add(named.name());
                else throw new Unsupported("unproved selector return origin");
            }
            Ast.NamedLifetimeContract contract = target.namedLifetimes();
            if (origins.isEmpty()) throw new Unsupported("missing selector return");
            for (String origin : origins) {
                if (!incoming.containsKey(origin)
                        || !contract.resultLifetime().equals(contract.parameterLifetimes().get(origin)))
                    throw new Unsupported("unproved selector return lifetime");
            }
            if (origins.size() == 1) {
                readProjection(incoming.get(origins.getFirst()));
            } else {
                int dispatch = current;
                List<Integer> paths = new ArrayList<>();
                for (String origin : origins) {
                    int path = newBlock();
                    successors.get(dispatch).add(path);
                    readProjection(incoming.get(origin));
                    paths.add(path);
                }
                int join = newBlock();
                for (int path : paths) successors.get(path).add(join);
            }
            for (int[] loan : incoming.values()) emit("{\"op\":\"EndBorrow\",\"loan\":" + loan[0] + "}");
        }

        private void readProjection(int[] loan) {
            emit("{\"op\":\"ReadThrough\",\"owner\":" + loan[1] + ",\"loan\":" + loan[0] + "}");
        }

        /** A formal received by borrow: a loan on caller-owned storage. */
        private void borrowedParameter(String name, boolean mutable) {
            // The synthetic owner stands for the caller's storage. It is marked
            // Copy so the drop plan never frees it in this function.
            int owner = define("$caller:" + name, true);
            int loan = nextLoan++;
            emit("{\"op\":\"Borrow\",\"owner\":" + owner + ",\"loan\":" + loan + ",\"kind\":\""
                    + (mutable ? "Mutable" : "Shared") + "\"}");
            loans.put(name, new int[] {loan, owner, mutable ? 1 : 0});
        }

        private void throughLoan(String name, boolean write) {
            int[] l = loans.get(name);
            if (write && l[2] == 0) throw new Unsupported("write through a shared borrow local");
            emit("{\"op\":\"" + (write ? "WriteThrough" : "ReadThrough") + "\",\"owner\":" + l[1]
                    + ",\"loan\":" + l[0] + "}");
        }

        /** End this list's own loans whose last use is at or before {@code statement}. */
        private void endLoansLastUsedAt(int statement, Map<String, Integer> lastUse, Set<String> ownLoans) {
            var it = loans.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                if (ownLoans.contains(entry.getKey())
                        && (statement == Integer.MAX_VALUE || !loanDeclarations.containsKey(entry.getKey()))
                        && lastUse.getOrDefault(entry.getKey(), -1) <= statement) {
                    emit("{\"op\":\"EndBorrow\",\"loan\":" + entry.getValue()[0] + "}");
                    it.remove();
                }
            }
        }

        private int borrow(int owner) { return borrow(owner, false); }

        private int borrow(int owner, boolean mutable) {
            int loan = nextLoan++;
            emit("{\"op\":\"Borrow\",\"owner\":" + owner + ",\"loan\":" + loan + ",\"kind\":\""
                    + (mutable ? "Mutable" : "Shared") + "\"}");
            return loan;
        }

        /** A destination owner introduced by Move itself (no Init). */
        private int fresh(String name, boolean isCopyValue) {
            int id = nextOwner++;
            owners.put(name, id);
            copy.put(id, isCopyValue);
            return id;
        }

        private int define(String name, boolean isCopyValue) {
            return define(name, isCopyValue, false);
        }

        private int define(String name, boolean isCopyValue, boolean send) {
            int id = nextOwner++;
            owners.put(name, id);
            copy.put(id, isCopyValue);
            emit("{\"op\":\"Init\",\"owner\":" + id + ",\"copy\":" + isCopyValue + ",\"send\":" + send + "}");
            return id;
        }

        private int owner(String name) {
            Integer id = owners.get(name);
            if (id == null) throw new Unsupported("name '" + name + "' is not a local owner");
            return id;
        }

        private void read(int owner) { emit("{\"op\":\"Read\",\"owner\":" + owner + "}"); }

        /** Consumed by a callee or moved out to the caller (rs convention). */
        private void consume(int owner) {
            emit("{\"op\":\"Drop\",\"owner\":" + owner + "}");
            must.add(owner);
            may.add(owner);
        }

        private void emit(String op) {
            if (++instructions > MAX_INSTRUCTIONS) throw new Unsupported("instruction budget exceeded");
            blocks.get(current).add(op);
        }

        private String mir(String gitSha, String sourceSha, long functionId) {
            StringBuilder out = new StringBuilder();
            StringBuilder ids = new StringBuilder();
            int id = 0;
            for (int b = 0; b < blocks.size(); b++) {
                if (b > 0) out.append(',');
                out.append("{\"id\":").append(b).append(",\"instructions\":[");
                List<String> ops = blocks.get(b);
                for (int i = 0; i < ops.size(); i++) {
                    id++;
                    String op = ops.get(i);
                    String effect = op.equals("{\"op\":\"Return\"}") ? "Control"
                            : op.equals("{\"op\":\"Suspend\"}") ? "Suspension" : "Ownership";
                    if (i > 0) out.append(',');
                    if (id > 1) ids.append(',');
                    // The source node id is the instruction ordinal. It is not an
                    // authenticated AST NodeId (the Java AST has no positions here).
                    out.append("{\"instructionId\":").append(id).append(",\"sourceNodeId\":").append(id)
                            .append(",\"effect\":\"").append(effect).append("\",\"op\":").append(op).append('}');
                    ids.append(id);
                }
                out.append("],\"successors\":[");
                List<Integer> next = successors.get(b);
                for (int k = 0; k < next.size(); k++) {
                    if (k > 0) out.append(',');
                    out.append(next.get(k));
                }
                out.append("]}");
            }
            return "{\"version\":\"atto-borrow-mir-v1\",\"producer\":{\"compilerGitSha\":" + json(gitSha)
                    + ",\"sourceSha256\":" + json(sourceSha) + ",\"sourceUnitId\":1,\"functionId\":" + functionId
                    + "},\"entry\":0,\"expectedInstructionIds\":[" + ids + "],\"blocks\":[" + out + "]}";
        }
    }

    /** Every NameExpr name reachable from an AST node (records only). */
    static Set<String> referencedNames(Object node) {
        Set<String> names = new HashSet<>();
        ArrayList<Object> work = new ArrayList<>();
        work.add(node);
        int fuel = MAX_WALK;
        while (!work.isEmpty()) {
            if (--fuel < 0) throw new Unsupported("AST walk budget exceeded");
            Object current = work.removeLast();
            if (current instanceof Ast.NameExpr name) {
                names.add(name.name());
            } else if (current instanceof List<?> list) {
                work.addAll(list);
            } else if (current instanceof Record record) {
                for (var component : record.getClass().getRecordComponents()) {
                    try {
                        Object value = component.getAccessor().invoke(record);
                        if (value instanceof Record || value instanceof List<?>) work.add(value);
                    } catch (ReflectiveOperationException e) {
                        throw new Unsupported("unreadable AST component");
                    }
                }
            }
        }
        return names;
    }

    private static String codeOf(String message, String fallback) {
        String m = message == null ? "" : message;
        if (m.startsWith(OwnershipDiagnosticCode.PREFIX)) {
            String rest = m.substring(OwnershipDiagnosticCode.PREFIX.length());
            int colon = rest.indexOf(':');
            if (colon > 0) return rest.substring(0, colon);
        }
        // Parser errors also carry semantic lifetime diagnostics. Anchor
        // at the location prefix, never infer a code from quoted user input.
        var diagnostic = java.util.regex.Pattern.compile(
                "^Oreslang parse error at [0-9]+:[0-9]+: (E_LIFETIME|E_CALLSITE_MUT_REQUIRES_BORROW): ").matcher(m);
        if (diagnostic.find()) return diagnostic.group(1);
        return fallback;
    }

    private static String localReject(String message) {
        return "{\"verdict\":\"reject\",\"code\":" + json(codeOf(message, "E_UNKNOWN"))
                + ",\"message\":" + json(message) + "}";
    }

    private static String moduleReject(String code, RuntimeException e, String path, String sha) {
        String local = "{\"verdict\":\"reject\",\"code\":" + json(codeOf(e.getMessage(), code))
                + ",\"message\":" + json(String.valueOf(e.getMessage())) + "}";
        return line("<module>", local, "\"mirUnavailable\":\"rejected before ownership analysis\"", path, sha);
    }

    private static String moduleLine(String failure, String path, String sha) {
        return line("<module>", localReject(failure),
                "\"mirUnavailable\":\"error outside a top-level function\"", path, sha);
    }

    private static String line(String function, String local, String mir, String path, String sha) {
        return "{\"schema\":\"" + SCHEMA + "\",\"backend\":\"java\",\"compilerGitSha\":" + json(sha)
                + ",\"sourcePath\":" + json(path) + ",\"case\":null,\"function\":" + json(function)
                + ",\"local\":" + local + "," + mir + ",\"note\":" + json("atto-source.java BorrowReportV1 "
                + PROFILE + "; AST lowering with checked Copy, effective formals, loan expiry and task facts (not an independent census)") + "}\n";
    }

    static String json(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    private static String sha256(String source) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte d : digest) hex.append(String.format("%02x", d));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
