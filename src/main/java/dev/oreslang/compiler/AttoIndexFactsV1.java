package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * AttoIndex {@code atto-index-facts-v1} producer for the Java compiler.
 *
 * <p>This emits the same wire format and keys as atto-source.rs
 * ({@code attoc --index}, normative in atto-lang/atto-index.rs docs/FACTS_V1.md),
 * so the two compilers' facts can be compared position-free
 * ({@code atto-index parity}). The program must first pass
 * {@link OresCompiler#parseAndTypeCheckStrictAtto}. If it is rejected, only the
 * unit header is emitted, with {@code outcome: rejected}.
 *
 * <p>Scope: top-level {@code fnc} bodies whose parameters are scalar.
 * Statements: bindings, assignment, return, expression statements,
 * if/elif/else, while, for, loop, break and continue. Expressions: names, literals, unary/binary operators, direct
 * calls and {@code stdio.*} builtins. Anything else is NOT guessed. The
 * function is reported {@code coverage: partial} with a gap, and facts
 * inside the unsupported construct are omitted.
 *
 * <p>The Java AST carries no general source positions, so the unit reports
 * {@code precision: none} and every position is 0. Keys are position-free by
 * construction: a binding is {@code name@n} by declaration order, and guards
 * are numbered in check order, matching the rs exporter. Statement site keys
 * use the checked traversal ordinal; they do not imply a physical source span
 * or executable probe. Same-arity overloads are explicitly partial.
 */
public final class AttoIndexFactsV1 {
    private AttoIndexFactsV1() {}

    private static String esc(String s) {
        StringBuilder o = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> o.append("\\\"");
                case '\\' -> o.append("\\\\");
                case '\n' -> o.append("\\n");
                case '\r' -> o.append("\\r");
                case '\t' -> o.append("\\t");
                default -> { if (c < 0x20) o.append(String.format("\\u%04x", (int) c)); else o.append(c); }
            }
        }
        return o.append('"').toString();
    }

    // String.getBytes(UTF_8) silently replaces isolated UTF-16 surrogates.
    // A fact header must never bind a different source's replacement bytes.
    static boolean exactUtf8Text(String text) {
        return text != null && text.codePoints().noneMatch(c -> c >= 0xd800 && c <= 0xdfff);
    }

    // Canonical facts header counts LF-delimited lines, not Java's
    // String.lines() interpretation of a standalone CR.
    static long lfLineCount(String text) {
        if (text.isEmpty()) return 0;
        return text.chars().filter(c -> c == '\n').count() + (text.endsWith("\n") ? 0 : 1);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static String list(Collection<String> xs) {
        StringJoiner j = new StringJoiner(",", "[", "]");
        for (String x : xs) j.add(esc(x));
        return j.toString();
    }

    private static String typeName(Ast.TypeRef t) { return t == null ? "void" : t.name(); }

    private static boolean scalar(Ast.TypeRef t) {
        return t != null && t.arguments().isEmpty() && !t.inferArguments() && Set.of("int", "bool").contains(t.name());
    }

    /** One function's facts (lines in emission order). */
    private static final class Fn {
        final String id;
        final Map<String, Integer> nameCount = new HashMap<>();
        final Deque<Map<String, String>> scopes = new ArrayDeque<>();
        final List<String> bindings = new ArrayList<>(), refs = new ArrayList<>(), calls = new ArrayList<>(),
            flows = new ArrayList<>(), guards = new ArrayList<>(), sites = new ArrayList<>();
        final TreeSet<String> gaps = new TreeSet<>();
        final Map<String, String> types = new HashMap<>();
        final Deque<String> guardStack = new ArrayDeque<>();
        int guardCount = 0;
        Fn(String id) { this.id = id; }

        String guard() { return guardStack.isEmpty() ? "null" : esc(guardStack.peek()); }

        String declare(String name, String type, boolean mutable, String role, Integer paramIndex) {
            int n = nameCount.merge(name, 1, Integer::sum) - 1;
            String key = id + "#" + name + "@" + n;
            scopes.peek().put(name, key);
            types.put(key, type);
            bindings.add("{\"kind\":\"binding\",\"id\":" + esc(key) + ",\"fn\":" + esc(id) + ",\"name\":" + esc(name)
                + ",\"type\":" + esc(type) + ",\"mutable\":" + mutable + ",\"role\":" + esc(role)
                + ",\"param_index\":" + (paramIndex == null ? "null" : paramIndex) + ",\"line\":0,\"col\":0}");
            return key;
        }

        String lookup(String name) {
            for (Map<String, String> s : scopes) { String k = s.get(name); if (k != null) return k; }
            return null;
        }

        void ref(String key, boolean write) {
            refs.add("{\"kind\":\"ref\",\"binding\":" + esc(key) + ",\"fn\":" + esc(id) + ",\"access\":"
                + esc(write ? "write" : "read") + ",\"line\":0,\"col\":0,\"guard\":" + guard() + "}");
        }

        void flow(String dst, String src, String rel) {
            flows.add("{\"kind\":\"flow\",\"fn\":" + esc(id) + ",\"dst\":" + esc(dst) + ",\"src\":" + esc(src)
                + ",\"rel\":" + esc(rel) + ",\"line\":0,\"col\":0,\"guard\":" + guard() + "}");
        }
    }

    private AttoIndexDependencyEvidenceV1 dependencyEvidence;
    /** Non-null only while planning coverage probes from this same walk. */
    private AttoCoverageV1 coverage;
    private final Map<String, String> functionKeys = new HashMap<>();   // name -> qname/arity (no overloads)
    private final Map<String, List<Ast.Param>> functionParams = new HashMap<>();
    private final Map<String, String> functionReturns = new HashMap<>();

    /** Canonical, portable logical unit ID, not a filesystem path resolver. */
    public static boolean validUnitPath(String path) {
        if (path == null || path.isEmpty() || path.indexOf(':') >= 0 || path.indexOf('\\') >= 0
                || path.codePoints().anyMatch(c -> Character.isISOControl(c) || (c >= 0xd800 && c <= 0xdfff)))
            return false;
        for (String segment : path.split("/", -1))
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        return true;
    }

    /** Result of the checked producer: status is not inferred by searching JSON text. */
    public record Emission(String facts, boolean accepted) {
        public int exitStatus() { return accepted ? 0 : 1; }
    }

    /** Emit facts JSONL for one source unit. */
    public static String emit(String source, String unit, String compilerVersion) {
        return emitResult(source, unit, compilerVersion).facts();
    }

    public static Emission emitResult(String source, String unit, String compilerVersion) {
        return emitResult(source,unit,compilerVersion,null);
    }

    /** Declared direct-call projection from the checked Java traversal; not completeness. */
    public static String emitDependencyEvidence(String source, String unit, String compilerVersion) {
        var evidence = new AttoIndexDependencyEvidenceV1();
        var emission = emitResult(source,unit,compilerVersion,evidence);
        if (!emission.accepted()) throw new IllegalArgumentException("E_INDEX_DEPENDENCY_EVIDENCE: rejected source");
        return evidence.bundle(unit,source,emission.facts());
    }

    private static Emission emitResult(String source, String unit, String compilerVersion,
                                       AttoIndexDependencyEvidenceV1 evidence) {
        if (!validUnitPath(unit)) throw new IllegalArgumentException("E_INDEX_UNIT_ID: expected canonical workspace-relative unit path");
        if (!exactUtf8Text(source)) throw new IllegalArgumentException("E_INDEX_SOURCE_ID: malformed UTF-16 source");
        if (!exactUtf8Text(compilerVersion) || compilerVersion.isBlank()
                || compilerVersion.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("E_INDEX_PRODUCER_ID: invalid compiler version");
        StringBuilder out = new StringBuilder();
        Ast.Program p;
        String rejected = null;
        try { p = OresCompiler.parseAndTypeCheckStrictAtto(source); }
        catch (RuntimeException e) { p = null; rejected = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); }
        long lines = lfLineCount(source);
        out.append("{\"kind\":\"unit\",\"schema\":\"atto-index-facts-v1\",\"unit\":").append(esc(unit))
            .append(",\"source_sha256\":").append(esc(sha256(source)))
            .append(",\"compiler\":\"atto-source.java\",\"compiler_version\":").append(esc(compilerVersion))
            .append(",\"compiler_git_sha\":null,\"outcome\":").append(esc(rejected == null ? "accepted" : "rejected"))
            .append(",\"diagnostic\":").append(rejected == null ? "null"
                : "{\"code\":\"E_JAVA_CHECK\",\"message\":" + esc(rejected.length() > 300 ? rejected.substring(0, 300) : rejected) + ",\"line\":0,\"col\":0}")
            .append(",\"precision\":\"none\",\"lines\":").append(lines).append("}\n");
        if (p == null) return new Emission(out.toString(), false);
        var producer = new AttoIndexFactsV1();
        producer.dependencyEvidence = evidence;
        producer.program(p, out);
        return new Emission(out.toString(), true);
    }

    /** Visit every site in key order for {@code coverage}, which refuses what this walk does not descend into. */
    static void walk(Ast.Program program, AttoCoverageV1 coverage) {
        if (program.modules().size() != 1 || !program.imports().isEmpty())
            throw AttoCoverageV1.unsupported("more than one module, or imports");
        var producer = new AttoIndexFactsV1();
        producer.coverage = coverage;
        producer.program(program, new StringBuilder());
    }

    /** The walk skips the inside of {@code what}: a gap for the index, a refusal for coverage. */
    private void skipped(Fn fn, String gap) {
        if (coverage != null) throw AttoCoverageV1.unsupported(gap + " in " + fn.id);
        fn.gaps.add(gap);
    }

    private void program(Ast.Program p, StringBuilder out) {
        List<Ast.FunctionDecl> fns = new ArrayList<>();
        if (dependencyEvidence != null && p.modules().size() != 1) dependencyEvidence.unsupported();
        for (Ast.ModuleDecl m : p.modules())
            for (Ast.Decl d : m.declarations()) {
                if (d instanceof Ast.FunctionDecl f && f.kind() == Ast.CallableKind.FNC && f.actorKind() == Ast.ActorKind.NONE) fns.add(f);
                else {
                    if (coverage != null) throw AttoCoverageV1.unsupported("declaration " + d.getClass().getSimpleName());
                    if (dependencyEvidence != null) dependencyEvidence.unsupported();
                }
            }
        Map<String, Integer> seen = new HashMap<>();
        Map<String, Integer> signatureCounts = new HashMap<>();
        for (Ast.FunctionDecl f : fns) {
            seen.merge(f.name(), 1, Integer::sum);
            signatureCounts.merge(f.name() + "/" + f.parameters().size(), 1, Integer::sum);
        }
        for (Ast.FunctionDecl f : fns) {
            if (seen.get(f.name()) == 1) {
                functionKeys.put(f.name(), f.name() + "/" + f.parameters().size());
                functionParams.put(f.name(), f.parameters());
                functionReturns.put(f.name(), typeName(f.returnType()));
            }
        }
        for (int i = 0; i < fns.size(); i++) {
            Ast.FunctionDecl f = fns.get(i);
            String base = f.name() + "/" + f.parameters().size();
            boolean collision = signatureCounts.get(base) > 1;
            // Build-scoped fallback only: declaration order is not a
            // verified cross-backend resolved-call identity.
            function(f, collision ? base + "~" + i : base, collision, out);
        }
    }

    private void function(Ast.FunctionDecl f, String key, boolean collision, StringBuilder out) {
        Fn fn = new Fn(key);
        if (collision) fn.gaps.add("overload identity is build-local; cross-backend resolution is unqualified");
        fn.scopes.push(new HashMap<>());
        if (f.async() || f.suspends() || f.generator() || !f.genericParameters().isEmpty())
            skipped(fn, "async, suspending, generator or generic callable");
        for (int i = 0; i < f.parameters().size(); i++) {
            Ast.Param a = f.parameters().get(i);
            if (!scalar(a.type())) fn.gaps.add("non-scalar parameter");
            fn.declare(a.name(), typeName(a.type()), a.mutable(), "param", i);
        }
        if (f.returnType() != null && !scalar(f.returnType()) && !"void".equals(typeName(f.returnType())))
            fn.gaps.add("non-scalar return type");
        fn.scopes.push(new HashMap<>());
        if (coverage != null) coverage.function(key, f.body());
        stmts(fn, f.body());
        if (dependencyEvidence != null)
            dependencyEvidence.declare(key,fn.gaps.isEmpty() && !f.suspends()
                && Set.of("int","bool","void").contains(typeName(f.returnType())));
        out.append("{\"kind\":\"function\",\"id\":").append(esc(fn.id)).append(",\"qname\":").append(esc(f.name()))
            .append(",\"arity\":").append(f.parameters().size()).append(",\"owner\":\"top\",\"ret\":")
            .append(esc(typeName(f.returnType()))).append(",\"suspends\":").append(f.suspends())
            .append(",\"line\":0,\"col\":0,\"end_line\":0,\"coverage\":").append(esc(fn.gaps.isEmpty() ? "full" : "partial"))
            .append(",\"gaps\":").append(list(fn.gaps)).append(",\"rejected\":null}\n");
        for (List<String> part : List.of(fn.bindings, fn.guards, fn.refs, fn.calls, fn.flows, fn.sites))
            for (String line : part) out.append(line).append('\n');
    }

    private void stmts(Fn fn, List<Ast.Stmt> body) {
        for (Ast.Stmt s : body) stmt(fn, s);
    }

    private void scoped(Fn fn, List<Ast.Stmt> body) {
        fn.scopes.push(new HashMap<>());
        stmts(fn, body);
        fn.scopes.pop();
    }

    private void site(Fn fn, Object node) {
        String key = fn.id + "/site/" + fn.sites.size();
        if (coverage != null) coverage.statement(key, node);
        fn.sites.add("{\"kind\":\"site\",\"id\":" + esc(key) + ",\"fn\":" + esc(fn.id)
            + ",\"line\":0,\"col\":0,\"guard\":" + fn.guard() + "}");
    }

    private void stmt(Fn fn, Ast.Stmt s) {
        if (s instanceof Ast.BlockStmt b) { scoped(fn, b.body()); return; }
        site(fn, s);
        switch (s) {
            case Ast.BindingStmt b -> {
                List<String> reads = reads(fn, b.initializer());
                String callee = expr(fn, b.initializer());
                String type = b.declaredType() != null ? typeName(b.declaredType())
                    : b.inferredTypeName() != null ? b.inferredTypeName() : typeOf(fn, b.initializer());
                if (!Set.of("int", "bool").contains(type) || (b.declaredType() != null && !scalar(b.declaredType())))
                    fn.gaps.add("non-scalar or unknown local type");
                String key = fn.declare(b.name(), type, b.kind() == Ast.BindingKind.LET, "local", null);
                fn.ref(key, true);
                assignFlows(fn, key, b.initializer(), reads, callee);
            }
            case Ast.ReturnStmt r -> {
                if (r.value() != null) {
                    List<String> reads = reads(fn, r.value());
                    String callee = expr(fn, r.value());
                    assignFlows(fn, fn.id + "#return", r.value(), reads, callee);
                }
            }
            case Ast.ExprStmt e -> exprStmt(fn, e.expression());
            case Ast.IfStmt i -> {
                List<String> prior = new ArrayList<>();
                for (int arm = 0; arm < i.branches().size(); arm++) {
                    Ast.IfBranch br = i.branches().get(arm);
                    List<String> condReads = reads(fn, br.condition());
                    expr(fn, br.condition());
                    String g = pushGuard(fn, arm == 0 ? "if" : "elif", arm, condReads, prior);
                    scoped(fn, br.body());
                    if (coverage != null) coverage.arm(g, br.body());
                    fn.guardStack.pop();
                    prior.add(g);
                }
                if (!i.elseBody().isEmpty()) {
                    String g = pushGuard(fn, "else", i.branches().size(), List.of(), prior);
                    scoped(fn, i.elseBody());
                    if (coverage != null) coverage.arm(g, i.elseBody());
                    fn.guardStack.pop();
                } else if (coverage != null) coverage.implicitElse(i);
            }
            case Ast.ForStmt loop -> {
                // `while c` and `for (; c; )` have the same AST.
                boolean conditionOnly = loop.initializer() == null && loop.update() == null;
                if (conditionOnly) fn.gaps.add("while and for (; c; ) are not distinguished");
                fn.scopes.push(new HashMap<>());
                if (loop.initializer() != null) stmt(fn, loop.initializer());
                if (loop.condition() != null) {
                    List<String> condReads = reads(fn, loop.condition());
                    expr(fn, loop.condition());
                    pushGuard(fn, conditionOnly ? "while" : "for", 0, condReads, List.of());
                }
                scoped(fn, loop.body());
                if (loop.condition() != null) fn.guardStack.pop();
                if (loop.update() != null) {
                    site(fn, loop.update());
                    exprStmt(fn, loop.update());
                }
                fn.scopes.pop();
            }
            case Ast.LoopStmt loop -> scoped(fn, loop.body());
            case Ast.BreakStmt ignored -> { }
            case Ast.ContinueStmt ignored -> { }
            default -> skipped(fn, "statement " + s.getClass().getSimpleName() + " is not indexed");
        }
    }

    private void exprStmt(Fn fn, Ast.Expr e) {
        if (!(e instanceof Ast.AssignExpr a && a.target() instanceof Ast.NameExpr n)) { expr(fn, e); return; }
        String key = fn.lookup(n.name());
        List<String> reads = reads(fn, a.value());
        String callee = expr(fn, a.value());
        if (key == null) { fn.gaps.add("assignment to a non-local"); return; }
        fn.ref(key, true);
        assignFlows(fn, key, a.value(), reads, callee);
    }

    private String pushGuard(Fn fn, String form, int arm, List<String> reads, List<String> negates) {
        String id = fn.id + "/g" + fn.guardCount++;
        fn.guards.add("{\"kind\":\"guard\",\"id\":" + esc(id) + ",\"fn\":" + esc(fn.id) + ",\"parent\":" + fn.guard()
            + ",\"form\":" + esc(form) + ",\"arm\":" + arm + ",\"line\":0,\"col\":0,\"text\":\"\",\"reads\":" + list(reads)
            + ",\"negates\":" + list(negates) + "}");
        fn.guardStack.push(id);
        return id;
    }

    private static final Set<String> BOOL_OPS = Set.of("==", "!=", "<", "<=", ">", ">=", "&&", "||", "and", "or", "eq", "ne", "lt", "le", "gt", "ge");

    /**
     * Type of an initializer the checker already accepted (so this is not
     * inference, only reading off the checked operand types). Unknown forms
     * report "?" rather than guessing, and parity then flags them.
     */
    private String typeOf(Fn fn, Ast.Expr e) {
        switch (e) {
            case Ast.LiteralExpr l -> { return l.value() instanceof Boolean ? "bool" : (l.value() instanceof Byte || l.value() instanceof Short || l.value() instanceof Integer || l.value() instanceof Long) ? "int" : "?"; }
            case Ast.NameExpr n -> { String k = fn.lookup(n.name()); return k == null ? "?" : fn.types.getOrDefault(k, "?"); }
            case Ast.UnaryExpr u -> { return u.operator().equals("!") || u.operator().equals("not") ? "bool" : typeOf(fn, u.operand()); }
            // int / int is a double, which these facts have no name for.
            case Ast.BinaryExpr b when b.operator().equals("/") && "int".equals(typeOf(fn, b.left())) -> { return "?"; }
            case Ast.BinaryExpr b -> { return BOOL_OPS.contains(b.operator()) ? "bool" : typeOf(fn, b.left()); }
            case Ast.CallExpr c when c.callee() instanceof Ast.NameExpr n && directLocalCall(fn, c, n) -> {
                return functionReturns.get(n.name());
            }
            case Ast.CallExpr c when divTrunc(fn, c) -> { return "int"; }
            default -> { return "?"; }
        }
    }

    /** Same rule as the rs exporter: a direct call -> RETURNED_FROM; else copy or derive per read. */
    private void assignFlows(Fn fn, String dst, Ast.Expr src, List<String> reads, String callee) {
        if (callee != null && src instanceof Ast.CallExpr) { fn.flow(dst, callee + "#return", "RETURNED_FROM"); return; }
        String rel = src instanceof Ast.NameExpr ? "COPIED_FROM" : "DERIVED_FROM"; // scalar subset: copies
        for (String r : reads) fn.flow(dst, r, rel);
    }

    /** Bindings read by {@code e}, resolved in the current scope, de-duplicated in order. */
    private List<String> reads(Fn fn, Ast.Expr e) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        collect(fn, e, out);
        return new ArrayList<>(out);
    }

    private void collect(Fn fn, Ast.Expr e, Set<String> out) {
        switch (e) {
            case Ast.NameExpr n -> { String k = fn.lookup(n.name()); if (k != null) out.add(k); }
            case Ast.BinaryExpr b -> { collect(fn, b.left(), out); collect(fn, b.right(), out); }
            case Ast.UnaryExpr u -> collect(fn, u.operand(), out);
            case Ast.CallExpr c -> { for (Ast.Expr a : c.arguments()) collect(fn, a, out); }
            case Ast.MemberExpr m -> collect(fn, m.receiver(), out);
            default -> { }
        }
    }

    /** Record refs and calls inside {@code e}; returns the callee key if {@code e} itself is a resolved call. */
    private String expr(Fn fn, Ast.Expr e) {
        switch (e) {
            case Ast.NameExpr n -> { String k = fn.lookup(n.name()); if (k != null) fn.ref(k, false); else fn.gaps.add("unresolved non-local read"); return null; }
            case Ast.LiteralExpr l -> { if ("?".equals(typeOf(fn, l))) fn.gaps.add("non-scalar literal"); return null; }
            case Ast.BinaryExpr b -> { expr(fn, b.left()); expr(fn, b.right()); return null; }
            case Ast.UnaryExpr u -> { expr(fn, u.operand()); return null; }
            // An operator with a name, not an edge to a function.
            case Ast.CallExpr c when divTrunc(fn, c) -> {
                for (Ast.Expr operand : c.arguments()) expr(fn, operand);
                return null;
            }
            case Ast.CallExpr c -> { return call(fn, c); }
            default -> { skipped(fn, "expression " + e.getClass().getSimpleName() + " is not indexed"); return null; }
        }
    }

    private static boolean divTrunc(Fn fn, Ast.CallExpr c) {
        return c.origin() == Ast.CallOrigin.DIRECT && !c.typeArgumentsPresent() && c.arguments().size() == 2
            && c.callee() instanceof Ast.MemberExpr m && m.member().equals("div_trunc")
            && m.receiver() instanceof Ast.NameExpr r && r.name().equals("Integer") && fn.lookup(r.name()) == null;
    }

    private boolean directLocalCall(Fn fn, Ast.CallExpr c, Ast.NameExpr n) {
        return c.origin() == Ast.CallOrigin.DIRECT && !c.typeArgumentsPresent()
            && functionKeys.containsKey(n.name()) && functionParams.get(n.name()).size() == c.arguments().size()
            && fn.lookup(n.name()) == null;
    }

    private String call(Fn fn, Ast.CallExpr c) {
        String callee;
        String kind = "call";
        if (c.origin() != Ast.CallOrigin.DIRECT || c.typeArgumentsPresent()) {
            skipped(fn, "non-direct or generic call");
            return null;
        }
        if (c.callee() instanceof Ast.NameExpr n && directLocalCall(fn, c, n)) {
            callee = functionKeys.get(n.name());
        } else if (c.callee() instanceof Ast.MemberExpr m && m.receiver() instanceof Ast.NameExpr r && r.name().equals("stdio") && fn.lookup(r.name()) == null) {
            callee = "builtin:stdio." + m.member();
            kind = "builtin";
        } else {
            skipped(fn, "unresolved call");
            return null;
        }
        StringJoiner args = new StringJoiner(",", "[", "]");
        List<List<String>> argReads = new ArrayList<>();
        for (Ast.Expr a : c.arguments()) {
            List<String> rs = reads(fn, a);
            argReads.add(rs);
            expr(fn, a);
            args.add("{\"reads\":" + list(rs) + ",\"direct\":" + (a instanceof Ast.NameExpr) + "}");
        }
        fn.calls.add("{\"kind\":\"call\",\"fn\":" + esc(fn.id) + ",\"callee\":" + esc(callee) + ",\"call_kind\":" + esc(kind)
            + ",\"certainty\":\"EXACT\",\"line\":0,\"col\":0,\"guard\":" + fn.guard() + ",\"args\":" + args + "}");
        if (dependencyEvidence != null) dependencyEvidence.call(fn.id,callee,kind.equals("call"));
        for (int i = 0; i < argReads.size(); i++) {
            String rel = c.arguments().get(i) instanceof Ast.NameExpr ? "PASSED_AS" : "PASSED_DERIVED";
            for (String r : argReads.get(i)) fn.flow(callee + "#param" + i, r, rel);
        }
        return kind.equals("call") ? callee : null;
    }
}
