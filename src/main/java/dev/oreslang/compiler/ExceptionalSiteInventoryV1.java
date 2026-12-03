package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Kind;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Node;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Source-checked lexical inventory, deliberately NOT exceptional CFG or proof export. */
public final class ExceptionalSiteInventoryV1 {
    private ExceptionalSiteInventoryV1() {}
    public enum Profile { STRICT, COMPATIBILITY }
    public record Function(int moduleOrdinal, int declarationOrdinal, String name, int arity,
                           List<Node> nodes, ExceptionalSiteSkeletonV1.Projection projection) {
        public Function { nodes = List.copyOf(nodes); }
    }
    public record Report(String sourceSha256, Profile profile, List<Function> functions,
                         List<String> gaps) {
        public Report { functions = List.copyOf(functions); gaps = List.copyOf(gaps); }
        public boolean proofAvailable() { return false; }
        public boolean complete() { return false; }
    }

    /** Neither caller-supplied checked AST nor caller-supplied proof labels are admitted. */
    public static Report analyze(String source, Profile profile) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(profile);
        if (source.length() > 262144 || !AttoIndexFactsV1.exactUtf8Text(source))
            throw new IllegalArgumentException("E_ERROR_SITE_SOURCE");
        // Do not link imports via the single-unit compatibility API.
        if (profile == Profile.COMPATIBILITY && !Parser.parse(source).imports().isEmpty())
            throw new IllegalArgumentException("E_ERROR_SITE_IMPORT_GRAPH");
        Ast.Program program = profile == Profile.STRICT
                ? OresCompiler.parseAndTypeCheckStrictAtto(source)
                : OresCompiler.parseAndTypeCheck(source);
        if (!program.imports().isEmpty()) throw new IllegalArgumentException("E_ERROR_SITE_IMPORT_GRAPH");
        if (program.modules().size() > 4096) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
        List<Function> functions = new ArrayList<>();
        List<String> gaps = new ArrayList<>(List.of("operand-and-implicit-effects",
                "call-context-and-dynamic-matching", "cleanup-registration-and-precedence",
                "reachability-and-lowering", "source-position-unavailable"));
        int remaining = ExceptionalSiteSkeletonV1.MAX_NODES;
        int declarations = 0;
        for (int m = 0; m < program.modules().size(); m++) {
            var module = program.modules().get(m);
            for (int d = 0; d < module.declarations().size(); d++) {
                if (++declarations > 4096) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
                var decl = module.declarations().get(d);
                if (!(decl instanceof Ast.FunctionDecl fn) || fn.kind() != Ast.CallableKind.FNC
                        || fn.actorKind() != Ast.ActorKind.NONE || fn.async() || fn.suspends()
                        || fn.generator() || fn.trapped() || fn.structural() || fn.nonLexical()
                        || !fn.genericParameters().isEmpty() || !fn.annotations().isEmpty()) {
                    gaps.add("unsupported-declaration:" + m + ":" + d);
                    continue;
                }
                Walker w = new Walker(remaining);
                int root = w.add(-1, Kind.ROOT);
                w.walk(fn.body(), root, 1);
                remaining -= w.nodes.size();
                var projection = ExceptionalSiteSkeletonV1.project(w.nodes);
                functions.add(new Function(m, d, fn.name(), fn.parameters().size(), w.nodes, projection));
            }
        }
        return new Report(digest(source), profile, functions, gaps);
    }

    /** Emit only source-checked partial lexical evidence in a separate pilot schema. */
    public static String emitSidecar(String source, String unit, Profile profile) {
        if (!ExceptionalSiteSidecarV1.validUnit(unit))
            throw new IllegalArgumentException("E_ERROR_SITE_UNIT");
        Report report = analyze(source, profile);
        var functions = report.functions().stream().map(f ->
                new ExceptionalSiteSidecarV1.Function(f.moduleOrdinal(), f.declarationOrdinal(),
                        f.arity(), f.name(), f.nodes())).toList();
        return ExceptionalSiteSidecarV1.encode(unit, report.sourceSha256(),
                ExceptionalSiteSidecarV1.Profile.valueOf(profile.name()), functions);
    }

    private static final class Walker {
        final int limit;
        final List<Node> nodes = new ArrayList<>();
        Walker(int limit) { this.limit = limit; }
        int add(int parent, Kind kind) {
            if (nodes.size() >= limit) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
            nodes.add(new Node(parent, kind));
            return nodes.size() - 1;
        }
        void walk(List<Ast.Stmt> body, int parent, int depth) {
            if (depth > 30) throw new IllegalArgumentException("E_ERROR_SITE_DEPTH");
            for (Ast.Stmt statement : body) {
                if (statement instanceof Ast.BlockStmt block) {
                    walk(block.body(), add(parent, Kind.BLOCK), depth + 1);
                } else if (statement instanceof Ast.IfStmt iff) {
                    for (var arm : iff.branches()) {
                        int branch = add(parent, Kind.BRANCH);
                        add(branch, Kind.GAP); // condition evaluation
                        walk(arm.body(), branch, depth + 1);
                    }
                    walk(iff.elseBody(), add(parent, Kind.BRANCH), depth + 1);
                } else if (statement instanceof Ast.TryStmt attempt) {
                    int t = add(parent, Kind.TRY);
                    walk(attempt.body(), add(t, Kind.PROTECTED), depth + 1);
                    if (attempt.hasCatch()) walk(attempt.catchBody(), add(t, Kind.CATCH), depth + 1);
                    if (!attempt.hasCatch() || !attempt.finallyBody().isEmpty())
                        walk(attempt.finallyBody(), add(t, Kind.FINALLY), depth + 1);
                } else if (statement instanceof Ast.ExprStmt expr
                        && expr.expression() instanceof Ast.RuntimeCallExpr op
                        && op.arguments().size() == 1) {
                    Kind channel = switch (op.operation()) {
                        case "throw" -> Kind.THROW;
                        case "raise" -> Kind.RAISE;
                        case "panic" -> Kind.PANIC;
                        default -> Kind.GAP;
                    };
                    add(parent, Kind.GAP); // operand evaluation can fail independently
                    if (channel != Kind.GAP) add(parent, channel);
                    else if (op.operation().equals("recover")) add(parent, Kind.RECOVER_GAP);
                } else if (statement instanceof Ast.DeferStmt) {
                    add(parent, Kind.DEFER_GAP);
                } else if (statement instanceof Ast.ExprStmt expr) {
                    add(parent, expressionGap(expr.expression()));
                } else if (statement instanceof Ast.ReturnStmt ret) {
                    add(parent, expressionGap(ret.value()));
                } else if (statement instanceof Ast.BindingStmt bind) {
                    add(parent, expressionGap(bind.initializer()));
                } else {
                    // Do not pretend to scan nested deferred/lambda/task/loop bodies.
                    add(parent, Kind.GAP);
                }
            }
        }
    }
    private static Kind expressionGap(Ast.Expr expr) {
        if (expr instanceof Ast.CallExpr) return Kind.CALL_GAP;
        if (expr instanceof Ast.TrapExpr) return Kind.TRAP_GAP;
        if (expr instanceof Ast.AwaitExpr) return Kind.AWAIT_GAP;
        if (expr instanceof Ast.TaskExpr) return Kind.TASK_GAP;
        return Kind.GAP;
    }
    private static String digest(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
