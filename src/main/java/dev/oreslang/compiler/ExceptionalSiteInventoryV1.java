package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.CheckedDispatchPlansV1;
import java.util.IdentityHashMap;
import java.util.Map;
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
    public enum CallBoundary { DIRECT, TRAP }
    public record DeclarationSite(int module, int declaration) {}
    /** Selected declaration identity only, NOT proof of reachability or an escaping effect. */
    public record CheckedTarget(DeclarationSite caller, int node, DeclarationSite target, CallBoundary boundary) {}
    public record Report(String sourceSha256, Profile profile, List<Function> functions,
                         List<String> gaps, List<CheckedTarget> checkedTargets) {
        public Report {
            functions = List.copyOf(functions); gaps = List.copyOf(gaps);
            checkedTargets = List.copyOf(checkedTargets);
        }
        public boolean proofAvailable() { return false; }
        public boolean complete() { return false; }
    }

    /** Neither caller-supplied checked AST nor caller-supplied proof labels are admitted. */
    public static Report analyze(String source, Profile profile) {
        return analyzeProgram(source, profile, checkedProgram(source, profile));
    }

    private static Ast.Program checkedProgram(String source, Profile profile) {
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
        return program;
    }

    private static Report analyzeProgram(String source, Profile profile, Ast.Program program) {
        if (program.modules().size() > 4096) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
        List<Function> functions = new ArrayList<>();
        List<String> gaps = new ArrayList<>(List.of("operand-and-implicit-effects",
                "call-context-and-dynamic-matching", "cleanup-registration-and-precedence",
                "reachability-and-lowering", "source-position-unavailable"));
        // The map belongs to this exact admitted AST, not a re-parsed source
        // or a name/arity table. Missing metadata is an unresolved call gap.
        Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> plans = CheckedDispatchPlansV1.forProgram(program);
        var identities = new IdentityHashMap<Ast.FunctionDecl, DeclarationSite>();
        int inventoryDeclarations = 0;
        for (int m = 0; m < program.modules().size(); m++) {
            var module = program.modules().get(m);
            for (int d = 0; d < module.declarations().size(); d++) {
                if (++inventoryDeclarations > 4096) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
                if (module.declarations().get(d) instanceof Ast.FunctionDecl fn && supported(fn)) {
                    if (identities.put(fn, new DeclarationSite(m, d)) != null)
                        throw new IllegalArgumentException("E_ERROR_SITE_DUPLICATE_DECLARATION");
                }
            }
        }
        List<CheckedTarget> targets = new ArrayList<>();
        int remaining = ExceptionalSiteSkeletonV1.MAX_NODES;
        int declarations = 0;
        for (int m = 0; m < program.modules().size(); m++) {
            var module = program.modules().get(m);
            for (int d = 0; d < module.declarations().size(); d++) {
                if (++declarations > 4096) throw new IllegalArgumentException("E_ERROR_SITE_BUDGET");
                var decl = module.declarations().get(d);
                if (!(decl instanceof Ast.FunctionDecl fn) || !supported(fn)) {
                    gaps.add("unsupported-declaration:" + m + ":" + d);
                    continue;
                }
                Walker w = new Walker(remaining, identities.get(fn), identities, plans, targets);
                int root = w.add(-1, Kind.ROOT);
                w.walk(fn.body(), root, 1);
                remaining -= w.nodes.size();
                var projection = ExceptionalSiteSkeletonV1.project(w.nodes);
                functions.add(new Function(m, d, fn.name(), fn.parameters().size(), w.nodes, projection));
            }
        }
        return new Report(digest(source), profile, functions, gaps, targets);
    }

    private static boolean supported(Ast.FunctionDecl fn) {
        return fn.kind() == Ast.CallableKind.FNC && fn.actorKind() == Ast.ActorKind.NONE
                && !fn.async() && !fn.suspends() && !fn.generator() && !fn.trapped()
                && !fn.structural() && !fn.nonLexical() && fn.genericParameters().isEmpty()
                && fn.annotations().isEmpty();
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

    /** Both streams derive from one checked AST and the same structural inventory. */
    public static ExceptionalCallSidecarV1.Bundle emitCallBundle(String source, String unit, Profile profile) {
        if (!ExceptionalSiteSidecarV1.validUnit(unit))
            throw new IllegalArgumentException("E_ERROR_SITE_UNIT");
        return callBundle(unit, analyze(source, profile), profile);
    }

    private static ExceptionalCallSidecarV1.Bundle callBundle(String unit, Report report, Profile profile) {
        var functions = report.functions().stream().map(f ->
                new ExceptionalSiteSidecarV1.Function(f.moduleOrdinal(), f.declarationOrdinal(),
                        f.arity(), f.name(), f.nodes())).toList();
        var links = report.checkedTargets().stream().map(t ->
                new ExceptionalCallSidecarV1.Link(
                        new ExceptionalCallSidecarV1.Decl(t.caller().module(), t.caller().declaration()),
                        t.node(), new ExceptionalCallSidecarV1.Decl(t.target().module(), t.target().declaration()),
                        ExceptionalCallSidecarV1.Boundary.valueOf(t.boundary().name()))).toList();
        return ExceptionalCallSidecarV1.encode(unit, report.sourceSha256(),
                ExceptionalSiteSidecarV1.Profile.valueOf(profile.name()), functions, links);
    }

    /** Same checked AST produces the existing parent bundle and the new path projection.
     * Boundary is supplied by the operator, not inferred or certified by this API.
     * Unsupported bodies produce GAP, never a proof or a complete inventory.
     */
    public record PathBundle(ExceptionalCallSidecarV1.Bundle parent, String path) {}
    public static PathBundle emitPathBundle(String source, String unit, Profile profile,
            int module, int declaration, ExceptionalPathSidecarV1.Boundary boundary) {
        if (!ExceptionalSiteSidecarV1.validUnit(unit))
            throw new IllegalArgumentException("E_ERROR_SITE_UNIT");
        Ast.Program program = checkedProgram(source, profile);
        Report report = analyzeProgram(source, profile, program);
        if (report.functions().stream().noneMatch(f -> f.moduleOrdinal() == module
                && f.declarationOrdinal() == declaration))
            throw new IllegalArgumentException("E_ERROR_PATH_DECLARATION");
        var fn = (Ast.FunctionDecl) program.modules().get(module).declarations().get(declaration);
        var parent = callBundle(unit, report, profile);
        return new PathBundle(parent, CheckedPathProjectionV1.emit(fn.body(), parent.calls(),
                module, declaration, boundary));
    }

    /** Source-checked, partial issue-only evidence. Constructor spelling
     * hints are not authenticated nominal identities; no disposition is asserted.
     */
    public record ObligationBundle(ExceptionalCallSidecarV1.Bundle parent, String path, String obligations) {}
    public static ObligationBundle emitObligationBundle(String source, String unit, Profile profile,
            int module, int declaration, ExceptionalPathSidecarV1.Boundary boundary) {
        if (!ExceptionalSiteSidecarV1.validUnit(unit))
            throw new IllegalArgumentException("E_ERROR_SITE_UNIT");
        Ast.Program program = checkedProgram(source, profile);
        Report report = analyzeProgram(source, profile, program);
        if (report.functions().stream().noneMatch(f -> f.moduleOrdinal() == module
                && f.declarationOrdinal() == declaration))
            throw new IllegalArgumentException("E_ERROR_PATH_DECLARATION");
        var fn = (Ast.FunctionDecl) program.modules().get(module).declarations().get(declaration);
        var parent = callBundle(unit, report, profile);
        var projection = CheckedPathProjectionV1.project(fn.body());
        var bundle = ExceptionalObligationSidecarV1.encode(parent.calls(),module,declaration,boundary,
                report.sourceSha256(),projection.nodes(),projection.hints());
        return new ObligationBundle(parent,bundle.path(),bundle.obligations());
    }

    private static final class Walker {
        final int limit;
        final List<Node> nodes = new ArrayList<>();
        final DeclarationSite caller;
        final IdentityHashMap<Ast.FunctionDecl, DeclarationSite> identities;
        final Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> plans;
        final List<CheckedTarget> targets;
        Walker(int limit, DeclarationSite caller,
               IdentityHashMap<Ast.FunctionDecl, DeclarationSite> identities,
               Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> plans, List<CheckedTarget> targets) {
            this.limit = limit; this.caller = caller; this.identities = identities;
            this.plans = plans; this.targets = targets;
        }
        void expression(int parent, Ast.Expr expr) {
            int node = add(parent, expressionGap(expr));
            CallBoundary boundary = CallBoundary.DIRECT;
            if (expr instanceof Ast.TrapExpr trap) {
                boundary = CallBoundary.TRAP;
                expr = trap.expression();
            }
            if (!(expr instanceof Ast.CallExpr call) || call.origin() != Ast.CallOrigin.DIRECT) return;
            var plan = plans.get(call);
            if (plan == null || plan.kind() != AotDispatchPlannerV1.CallKind.FREE_FUNCTION
                    || plan.strategy() != AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL) return;
            DeclarationSite target = identities.get(plan.function());
            if (target == null) return; // external, unsupported or stale declaration identity
            plan.requireCallShape(call);
            targets.add(new CheckedTarget(caller, node, target, boundary));
        }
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
                    expression(parent, expr.expression());
                } else if (statement instanceof Ast.ReturnStmt ret) {
                    expression(parent, ret.value());
                } else if (statement instanceof Ast.BindingStmt bind) {
                    expression(parent, bind.initializer());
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
