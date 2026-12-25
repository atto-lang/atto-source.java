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
    public static final String PROFILE = "java-straight-line-v1";
    private static final int MAX_INSTRUCTIONS = 4096;
    private static final int MAX_WALK = 100_000;

    /** Result of the check-only production lane. */
    record Checked(List<String> order, String failure, Predicate<Ast.TypeRef> isCopy) { }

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
        Set<String> classes = new HashSet<>();
        for (Ast.ModuleDecl module : typed.program().modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn
                        && functions.putIfAbsent(fn.name(), fn) != null) duplicated.add(fn.name());
                if (declaration instanceof Ast.ClassDecl cls) classes.add(cls.name());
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
                mir = "\"mir\":" + new Lowering(checked.isCopy(), functions, classes,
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

    /** Straight-line lowering of one function to canonical MIR (one block). */
    private static final class Lowering {
        private final Predicate<Ast.TypeRef> isCopy;
        private final Map<String, Ast.FunctionDecl> functions;
        private final Set<String> classes;
        private final Map<Ast.BindingStmt, String> aliases;
        private final Map<String, Integer> owners = new HashMap<>();
        private final Map<Integer, Boolean> copy = new HashMap<>();
        /** Borrow locals: name -> {loan, owner, mutable (0|1)}. */
        private final Map<String, int[]> loans = new LinkedHashMap<>();
        private final Map<String, Integer> lastUse = new HashMap<>();
        private final List<String> ops = new ArrayList<>();
        private int nextOwner = 1;
        private int nextLoan = 1;
        private boolean returnsCopy;

        Lowering(Predicate<Ast.TypeRef> isCopy, Map<String, Ast.FunctionDecl> functions,
                 Set<String> classes, Map<Ast.BindingStmt, String> aliases) {
            this.isCopy = isCopy;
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
            if (body.isEmpty() || !(body.getLast() instanceof Ast.ReturnStmt)) {
                throw new Unsupported("body must end in a single return statement");
            }
            returnsCopy = fn.returnType() != null && !fn.returnType().isBorrow() && isCopy.test(fn.returnType());
            for (Ast.Param p : fn.parameters()) {
                if (p.structural() || p.type() == null) {
                    throw new Unsupported("structural or untyped parameter");
                }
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
            for (int i = 0; i < body.size(); i++) {
                for (String name : referencedNames(body.get(i))) lastUse.put(name, i);
            }
            for (int i = 0; i < body.size(); i++) {
                Ast.Stmt stmt = body.get(i);
                if (stmt instanceof Ast.BindingStmt binding) {
                    binding(binding);
                } else if (stmt instanceof Ast.ReturnStmt ret && i == body.size() - 1) {
                    returned(ret);
                } else if (stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.CallExpr call) {
                    Ast.FunctionDecl callee = call(call);
                    // A discarded owned result is a temporary owner dropped at exit.
                    if (callee.returnType() != null && !callee.returnType().isBorrow()
                            && !isCopy.test(callee.returnType())) define("$discarded" + i, false);
                } else {
                    throw new Unsupported(stmt.getClass().getSimpleName() + " outside " + PROFILE);
                }
                endLoansLastUsedAt(i);
            }
            for (int[] live : loans.values()) emit("{\"op\":\"EndBorrow\",\"loan\":" + live[0] + "}");
            loans.clear();
            emit("{\"op\":\"Return\"}");
            return mir(gitSha, sourceSha, functionId);
        }

        private void binding(Ast.BindingStmt b) {
            if (aliases.containsKey(b) || owners.containsKey(b.name()) || loans.containsKey(b.name())) {
                throw new Unsupported("alias or shadowing binding '" + b.name() + "'");
            }
            Ast.Expr e = b.initializer();
            if (e == null) throw new Unsupported("binding without initializer");
            if (e instanceof Ast.RuntimeCallExpr rt && rt.arguments().size() == 1
                    && rt.arguments().getFirst() instanceof Ast.NameExpr y) {
                if (rt.operation().equals("borrow")) {
                    int owner = owner(y.name());
                    int loan = nextLoan++;
                    emit("{\"op\":\"Borrow\",\"owner\":" + owner + ",\"loan\":" + loan + ",\"kind\":\"Shared\"}");
                    loans.put(b.name(), new int[] {loan, owner, 0});
                    return;
                }
                if (rt.operation().equals("take")) {
                    int from = owner(y.name());
                    if (copy.get(from)) throw new Unsupported("take! of a Copy value");
                    int into = fresh(b.name(), false);
                    emit("{\"op\":\"Move\",\"from\":" + from + ",\"into\":" + into + "}");
                    return;
                }
                throw new Unsupported("runtime operation '" + rt.operation() + "'");
            }
            if (e instanceof Ast.NameExpr y && !loans.containsKey(y.name())) {
                int from = owner(y.name());
                if (copy.get(from)) {
                    read(from);
                    define(b.name(), true);
                } else {
                    // The production checker consumes a move-only name here.
                    int into = fresh(b.name(), false);
                    emit("{\"op\":\"Move\",\"from\":" + from + ",\"into\":" + into + "}");
                }
                return;
            }
            if (e instanceof Ast.NewExpr created) {
                if (created.type() == null || !classes.contains(created.type().name())) {
                    throw new Unsupported("constructor of a non-local class");
                }
                for (Ast.Expr argument : created.arguments()) copyOperands(argument, false);
                define(b.name(), isCopy.test(created.type()));
                return;
            }
            if (e instanceof Ast.CallExpr call) {
                Ast.FunctionDecl callee = call(call);
                define(b.name(), callee.returnType() != null && isCopy.test(callee.returnType()));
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
                    && classes.contains(created.type().name())) {
                for (Ast.Expr argument : created.arguments()) copyOperands(argument, false);
                return;
            }
            copyOperands(e, returnsCopy);
        }

        /** Direct call of a top-level function; returns the callee. */
        private Ast.FunctionDecl call(Ast.CallExpr call) {
            if (!(call.callee() instanceof Ast.NameExpr name) || call.typeArgumentsPresent()) {
                throw new Unsupported("indirect, method or generic call");
            }
            Ast.FunctionDecl callee = functions.get(name.name());
            if (callee == null || callee.parameters().size() != call.arguments().size()) {
                throw new Unsupported("call of an unknown function or arity mismatch");
            }
            List<Integer> temporary = new ArrayList<>();
            for (int i = 0; i < call.arguments().size(); i++) {
                Ast.Param p = callee.parameters().get(i);
                Ast.Expr a = call.arguments().get(i);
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
            for (int loan : temporary) emit("{\"op\":\"EndBorrow\",\"loan\":" + loan + "}");
            return callee;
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

        private void endLoansLastUsedAt(int statement) {
            var it = loans.entrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                if (lastUse.getOrDefault(entry.getKey(), -1) <= statement) {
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
        private void consume(int owner) { emit("{\"op\":\"Drop\",\"owner\":" + owner + "}"); }

        private void emit(String op) {
            if (ops.size() >= MAX_INSTRUCTIONS) throw new Unsupported("instruction budget exceeded");
            ops.add(op);
        }

        private String mir(String gitSha, String sourceSha, long functionId) {
            StringBuilder instructions = new StringBuilder();
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < ops.size(); i++) {
                int id = i + 1;
                String op = ops.get(i);
                String effect = op.equals("{\"op\":\"Return\"}") ? "Control" : "Ownership";
                if (i > 0) {
                    instructions.append(',');
                    ids.append(',');
                }
                // The source node id is the instruction ordinal. It is not an
                // authenticated AST NodeId (the Java AST has no positions here).
                instructions.append("{\"instructionId\":").append(id).append(",\"sourceNodeId\":").append(id)
                        .append(",\"effect\":\"").append(effect).append("\",\"op\":").append(op).append('}');
                ids.append(id);
            }
            return "{\"version\":\"atto-borrow-mir-v1\",\"producer\":{\"compilerGitSha\":" + json(gitSha)
                    + ",\"sourceSha256\":" + json(sourceSha) + ",\"sourceUnitId\":1,\"functionId\":" + functionId
                    + "},\"entry\":0,\"expectedInstructionIds\":[" + ids + "],\"blocks\":[{\"id\":0,\"instructions\":["
                    + instructions + "],\"successors\":[]}]}";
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
