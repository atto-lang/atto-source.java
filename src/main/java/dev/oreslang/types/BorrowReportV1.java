package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * L3 borrow report ({@code atto-borrow-backend-report-v1}) for the master
 * checker in atto-lang/atto-borrow-checker.rs ({@code atto-borrow-conform
 * cross-check}).
 *
 * <p>One JSON line per checked top-level function, with two parts:
 * <ul>
 *   <li>{@code local}: the production {@link OwnershipChecker}'s own verdict
 *       and stable {@link OwnershipDiagnosticCode}.</li>
 *   <li>{@code mir}: the function lowered to canonical
 *       {@code atto-borrow-mir-v1}, for a restricted straight-line profile.</li>
 * </ul>
 * Anything outside the profile yields {@code mirUnavailable} with a reason,
 * never a partial graph. The lowering is derived from the type-checked AST
 * using the checker's own Copy classifier. It is an independent translation,
 * not an event stream from the checker, so a disagreement can be either a
 * checker defect or a lowering defect.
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

    /** Result of the check-only production lane. */
    record Checked(List<String> order, String failure, Predicate<Ast.TypeRef> isCopy,
                   Predicate<Ast.MethodDecl> writesReceiver) { }

    private BorrowReportV1() { }

    /** Report lines for one source file (each line ends in '\n'). */
    public static String report(String source, String sourcePath, String compilerGitSha) {
        String sha = sha256(source);
        Ast.Program program;
        TypeChecker.TypeCheckResult typed;
        try {
            program = Parser.parse(source);
        } catch (RuntimeException e) {
            return moduleReject("E_SYNTAX", e, sourcePath, compilerGitSha);
        }
        try {
            typed = TypeChecker.checkTypesWithDiagnostics(program);
        } catch (RuntimeException e) {
            return moduleReject(codeOf(e.getMessage(), "E_TYPE"), e, sourcePath, compilerGitSha);
        }
        Checked checked = OwnershipChecker.checkForBorrowReportV1(
                typed.program(), typed.shortInferredAliases());

        Map<String, Ast.FunctionDecl> functions = new LinkedHashMap<>();
        Set<String> duplicated = new HashSet<>();
        Map<String, Ast.ClassDecl> classes = new HashMap<>();
        for (Ast.ModuleDecl module : typed.program().modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn
                        && functions.putIfAbsent(fn.name(), fn) != null) duplicated.add(fn.name());
                if (declaration instanceof Ast.ClassDecl cls) classes.put(cls.name(), cls);
            }
        }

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
            if (fn == null || duplicated.contains(name)) {
                // A method, lambda or ambiguous name: outside this profile.
                if (failing) out.append(moduleLine(checked.failure(), sourcePath, compilerGitSha));
                continue;
            }
            if (!failing && emitted.contains(name)) continue;
            emitted.add(name);
            functionId++;
            String local = failing ? localReject(checked.failure()) : "{\"verdict\":\"accept\",\"code\":null}";
            String mir;
            try {
                mir = "\"mir\":" + new Lowering(checked.isCopy(), checked.writesReceiver(), functions, classes,
                        typed.shortInferredAliases()).lower(fn, compilerGitSha, sha, functionId);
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

    private static final class Unsupported extends RuntimeException {
        Unsupported(String reason) { super(reason, null, false, false); }
    }

    /** Structured lowering of one function to canonical MIR. */
    private static final class Lowering {
        private final Predicate<Ast.TypeRef> isCopy;
        private final Predicate<Ast.MethodDecl> writesReceiver;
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

        Lowering(Predicate<Ast.TypeRef> isCopy, Predicate<Ast.MethodDecl> writesReceiver,
                 Map<String, Ast.FunctionDecl> functions, Map<String, Ast.ClassDecl> classes,
                 Map<Ast.BindingStmt, String> aliases) {
            this.isCopy = isCopy;
            this.writesReceiver = writesReceiver;
            this.functions = functions;
            this.classes = classes;
            this.aliases = aliases;
        }

        String lower(Ast.FunctionDecl fn, String gitSha, String sourceSha, long functionId) {
            if (fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE
                    || fn.async() || fn.suspends() || fn.generator() || fn.structural()
                    || fn.nonLexical() || fn.trapped() || !fn.effects().isEmpty()
                    || !fn.genericParameters().isEmpty()) {
                throw new Unsupported("async, actor, generic or effectful callable outside " + PROFILE);
            }
            List<Ast.Stmt> body = fn.body();
            newBlock();
            returnsCopy = fn.returnType() != null && !fn.returnType().isBorrow() && isCopy.test(fn.returnType());
            for (Ast.Param p : fn.parameters()) {
                if (p.structural() || p.type() == null) {
                    throw new Unsupported("structural or untyped parameter");
                }
                types.put(p.name(), p.type().isBorrow()
                        ? (p.type().arguments().size() == 1 ? p.type().arguments().getFirst() : null) : p.type());
                if (p.type().isBorrow()) {
                    borrowedParameter(p.name(), p.type().mutableBorrow());
                    continue;
                }
                boolean c = isCopy.test(p.type());
                if (!c && !p.consuming()) {
                    // A non-take! move-only formal is an implicit shared borrow.
                    borrowedParameter(p.name(), false);
                    continue;
                }
                define(p.name(), c);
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
         * it has returned. {@code ownLoans} are the borrow locals whose scope is
         * this list. A nested ({@code scoped}) list releases its own owners at
         * its end: Drop, or DropIfOwned when consumed on only some paths. Owners
         * of the function body are released by the canonical exit drops instead.
         */
        private boolean lowerList(List<Ast.Stmt> stmts, Set<String> ownLoans, boolean scoped) {
            Map<String, Integer> lastUse = new HashMap<>();
            for (int i = 0; i < stmts.size(); i++) {
                for (String name : referencedNames(stmts.get(i))) lastUse.put(name, i);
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
                if (stmt instanceof Ast.BindingStmt binding) {
                    binding(binding);
                } else if (stmt instanceof Ast.ReturnStmt ret) {
                    if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after return");
                    returned(ret);
                    // Every loan still live on this path ends before the exit.
                    for (int[] live : loans.values()) emit("{\"op\":\"EndBorrow\",\"loan\":" + live[0] + "}");
                    emit("{\"op\":\"Return\"}");
                    return true;
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.CallExpr call) {
                    Ast.TypeRef result = call(call);
                    // A discarded owned result is a temporary owner, dropped at scope end.
                    if (result != null && !result.isBorrow()
                            && !isCopy.test(result)) define("$discarded" + nextOwner, false);
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.AssignExpr assign) {
                    assignment(assign);
                } else if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
                    if (i != stmts.size() - 1) throw new Unsupported("unreachable statements after a jump");
                    jump(stmt instanceof Ast.BreakStmt);
                    return true;
                } else if (stmt instanceof Ast.ForStmt loop) {
                    loop(loop.initializer(), loop.condition(), loop.update(), loop.body());
                } else if (stmt instanceof Ast.LoopStmt loop) {
                    loop(null, null, null, loop.body());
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
                endLoansLastUsedAt(i, lastUse, ownLoans);
            }
            endLoansLastUsedAt(Integer.MAX_VALUE, Map.of(), ownLoans);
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

        /** if / else-if / else as a structured CFG. True when every arm returns. */
        private boolean ifStatement(Ast.IfStmt conditional) {
            int firstArmOwner = nextOwner;
            Map<String, Integer> savedOwners = new HashMap<>(owners);
            Map<String, int[]> savedLoans = new LinkedHashMap<>(loans);
            List<Integer> ends = new ArrayList<>();
            List<Set<Integer>> endMust = new ArrayList<>();
            List<Set<Integer>> endMay = new ArrayList<>();
            List<List<Ast.Stmt>> arms = new ArrayList<>();
            for (Ast.IfBranch branch : conditional.branches()) {
                copyOperands(branch.condition(), true);
                int test = current; // before newBlock(), which moves current
                int thenBlock = newBlock();
                int elseBlock = newBlock();
                successors.get(test).add(thenBlock);
                successors.get(test).add(elseBlock);
                arms.add(branch.body());
                Set<Integer> mustAtTest = new HashSet<>(must);
                Set<Integer> mayAtTest = new HashSet<>(may);
                current = thenBlock;
                if (!lowerList(branch.body(), new HashSet<>(), true)) {
                    ends.add(current);
                    endMust.add(new HashSet<>(must));
                    endMay.add(new HashSet<>(may));
                }
                owners.clear();
                owners.putAll(savedOwners);
                loans.clear();
                loans.putAll(savedLoans);
                must.clear();
                must.addAll(mustAtTest);
                may.clear();
                may.addAll(mayAtTest);
                current = elseBlock;
            }
            if (!lowerList(conditional.elseBody(), new HashSet<>(), true)) {
                ends.add(current);
                endMust.add(new HashSet<>(must));
                endMay.add(new HashSet<>(may));
            }
            owners.clear();
            owners.putAll(savedOwners);
            loans.clear();
            loans.putAll(savedLoans);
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
            boolean exitTest = condition != null
                    && !(condition instanceof Ast.LiteralExpr literal && Boolean.TRUE.equals(literal.value()));
            if (update != null && !(update instanceof Ast.AssignExpr)) {
                throw new Unsupported("non-assignment loop update");
            }
            Map<String, Integer> savedOwners = new HashMap<>(owners);
            Map<String, int[]> savedLoans = new LinkedHashMap<>(loans);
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
            if (!terminated) backs.add(new Jump(current, new HashSet<>(must), new HashSet<>(may)));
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
                for (Ast.Expr argument : created.arguments()) copyOperands(argument, false);
                define(b.name(), isCopy.test(created.type()));
                return;
            }
            if (e instanceof Ast.CallExpr call) {
                Ast.TypeRef result = call(call);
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

        private void returned(Ast.ReturnStmt ret) {
            Ast.Expr e = ret.value();
            if (e == null) return;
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
                return;
            }
            copyOperands(e, returnsCopy);
        }

        /**
         * A direct call of a top-level function, or of a method of a local
         * class on a named receiver. Returns the result type (null: none).
         */
        private Ast.TypeRef call(Ast.CallExpr call) {
            if (call.typeArgumentsPresent()) throw new Unsupported("generic call");
            if (call.callee() instanceof Ast.NameExpr name) {
                Ast.FunctionDecl callee = functions.get(name.name());
                if (callee == null || callee.parameters().size() != call.arguments().size()) {
                    throw new Unsupported("call of an unknown function or arity mismatch");
                }
                List<Integer> temporary = arguments(callee.parameters(), call.arguments());
                for (int loan : temporary) emit("{\"op\":\"EndBorrow\",\"loan\":" + loan + "}");
                return callee.returnType();
            }
            if (call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr receiver) {
                Ast.MethodDecl method = method(receiver.name(), member.member(), call.arguments().size());
                List<Integer> temporary = arguments(method.parameters(), call.arguments());
                // Two-phase receiver borrow: arguments are evaluated first, as in
                // the production checker (receiver reads in arguments are allowed).
                boolean mutating = mutatesReceiver(method);
                if (loans.containsKey(receiver.name())) throughLoan(receiver.name(), mutating);
                else temporary.add(borrow(owner(receiver.name()), mutating));
                for (int loan : temporary) emit("{\"op\":\"EndBorrow\",\"loan\":" + loan + "}");
                return method.returnType();
            }
            throw new Unsupported("indirect call");
        }

        /** Arguments against formals; returns the temporary loans to end after the call. */
        private List<Integer> arguments(List<Ast.Param> formals, List<Ast.Expr> actuals) {
            List<Integer> temporary = new ArrayList<>();
            for (int i = 0; i < actuals.size(); i++) {
                Ast.Param p = formals.get(i);
                Ast.Expr a = actuals.get(i);
                if (p.type() == null || p.structural()) {
                    throw new Unsupported("structural or untyped formal");
                }
                if (p.type().isBorrow()) {
                    // Explicit &C / &mut C formal: a temporary loan for the call,
                    // or a reborrow through an existing borrow local.
                    boolean mutable = p.type().mutableBorrow();
                    Ast.Expr target = a instanceof Ast.RuntimeCallExpr rt && rt.operation().equals("borrow")
                            && rt.arguments().size() == 1 ? rt.arguments().getFirst() : a;
                    if (!(target instanceof Ast.NameExpr y)) throw new Unsupported("borrowed argument is not a name");
                    if (loans.containsKey(y.name())) {
                        throughLoan(y.name(), mutable);
                    } else {
                        temporary.add(borrow(owner(y.name()), mutable));
                    }
                    continue;
                }
                if (a instanceof Ast.NameExpr y && loans.containsKey(y.name())) {
                    // Passing a borrow local on to a borrowing formal is a use of the loan.
                    if (p.consuming() || isCopy.test(p.type())) throw new Unsupported("borrow local consumed");
                    throughLoan(y.name(), false);
                    continue;
                }
                if (a instanceof Ast.RuntimeCallExpr rt && rt.arguments().size() == 1
                        && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                    if (rt.operation().equals("take") && p.consuming()) {
                        consume(owner(y.name()));
                    } else if (rt.operation().equals("borrow") && !p.consuming()) {
                        temporary.add(borrow(owner(y.name())));
                    } else {
                        throw new Unsupported("argument marker does not match its formal");
                    }
                } else if (a instanceof Ast.NameExpr y && !loans.containsKey(y.name())) {
                    int owner = owner(y.name());
                    if (copy.get(owner)) read(owner);
                    else if (p.consuming()) consume(owner);
                    else temporary.add(borrow(owner)); // implicit borrow! of an argument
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
            if (e instanceof Ast.MemberExpr member && scalar
                    && member.receiver() instanceof Ast.NameExpr receiver) {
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
                copyOperands(bin.right(), true);
                return;
            }
            if (e instanceof Ast.UnaryExpr un) {
                copyOperands(un.operand(), true);
                return;
            }
            throw new Unsupported(e.getClass().getSimpleName() + " outside " + PROFILE);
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
            int id = nextOwner++;
            owners.put(name, id);
            copy.put(id, isCopyValue);
            emit("{\"op\":\"Init\",\"owner\":" + id + ",\"copy\":" + isCopyValue + ",\"send\":false}");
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
                    String effect = op.equals("{\"op\":\"Return\"}") ? "Control" : "Ownership";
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
                + PROFILE + "; AST lowering with the checker's Copy classifier (not an independent census)") + "}\n";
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
