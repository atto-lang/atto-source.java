package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Explicit trusted-host pilot, not normal source admission or AOT support.
 * Only one closed scalar main, no imports, callbacks, actors or user macros.
 */
public final class DebugMacroPilot {
    public static final String OP = "$debug_scalar_pilot_v1";
    public record Site(dev.oreslang.runtime.DebugScalarRecord.Site recordSite, String sourceSha256) {
        public String path() { return recordSite.path(); }
        public int line() { return recordSite.line(); }
        public int column() { return recordSite.column(); }
        public String expression() { return recordSite.approvedExpression(); }
    }

    // Bounds cover retained compiler metadata, not guest heaps. A full table
    // rejects new compilation until dead weak keys have been reclaimed.
    private static final DebugIdentityRegistry<Ast.RuntimeCallExpr, Site> SITES =
            new DebugIdentityRegistry<>(4096);
    private static final DebugIdentityRegistry<Ast.Program, ExecutionBinding> PROGRAMS =
            new DebugIdentityRegistry<>(64);
    private final IdentityHashMap<Ast.RuntimeCallExpr, Site> admitted = new IdentityHashMap<>();

    private Ast.RuntimeCallExpr register(List<Ast.Expr> operands, DebugSourceGrant.Site s) {
        var expr = new Ast.RuntimeCallExpr(OP, operands);
        var site = new Site(new dev.oreslang.runtime.DebugScalarRecord.Site(
                s.path(), s.line(), s.column(), s.expression()), s.sourceSha256());
        SITES.putNew(expr, site);
        admitted.put(expr, site);
        return expr;
    }

    /** Compiler static checks use the bounded weak identity registry. */
    public static Site requireSite(Ast.RuntimeCallExpr expr) {
        return validateSite(expr, SITES.lookup(expr));
    }

    private static Site validateSite(Ast.RuntimeCallExpr expr, Site site) {
        if (!OP.equals(expr.operation()) || site == null ||
                expr.arguments().size() != (site.expression() == null ? 0 : 1)) throw unsupported();
        return site;
    }

    /** Immutable evaluator-local binding; no global registry lookup per operand. */
    public static final class ExecutionBinding {
        private final DebugProgramBinding<Ast.RuntimeCallExpr, Site> binding;
        private ExecutionBinding(String path, String digest, IdentityHashMap<Ast.RuntimeCallExpr, Site> sites) {
            binding = new DebugProgramBinding<>(path, digest, sites);
        }
        public Site requireSite(Ast.RuntimeCallExpr expr) {
            return validateSite(expr, binding.requireSite(expr));
        }
    }

    public static ExecutionBinding executionBinding(Ast.Program program) {
        return PROGRAMS.lookup(program);
    }

    /** Called at the exact checked-source parse lease boundary. */
    public static void verifyProgramSource(Ast.Program program, String codeUnitId, String source) {
        ExecutionBinding binding = executionBinding(program);
        if (binding != null) binding.binding.verifySource(codeUnitId, source);
    }

    private final DebugSourceGrant grant;
    private int nodes;
    private int invocations;
    private DebugMacroPilot(DebugSourceGrant grant) { this.grant = grant; }

    /** The trusted caller must approve the entire snapshot including numeric values.
     * A caller-supplied digest is not proof of independent security authorization.
     */
    public static Ast.Program compile(String source, String logicalPath, String approvedSourceSha256) {
        var pilot = new DebugMacroPilot(new DebugSourceGrant(source, logicalPath, approvedSourceSha256));
        Ast.Program parsed = Parser.parseStrictAtto(source);
        if (parsed.namespace() != null || !parsed.imports().isEmpty() || parsed.modules().size() != 1)
            throw unsupported();
        var module = parsed.modules().getFirst();
        if (!Parser.ROOT_MODULE.equals(module.name()) || !module.annotations().isEmpty() ||
                !module.contracts().isEmpty() || module.declarations().size() != 1 ||
                !(module.declarations().getFirst() instanceof Ast.FunctionDecl fn) ||
                !fn.name().equals("main") || fn.kind() != Ast.CallableKind.FNC ||
                fn.visibility() != Ast.Visibility.PUBLIC || fn.async() || fn.suspends() || fn.generator() ||
                fn.structural() || fn.nonLexical() || fn.trapped() || fn.actorKind() != Ast.ActorKind.NONE ||
                !fn.parameters().isEmpty() || !fn.genericParameters().isEmpty() || !fn.annotations().isEmpty() ||
                !fn.effects().isEmpty() || !Ast.TypeRef.simple("int").equals(fn.returnType()) ||
                fn.body().isEmpty() || fn.body().size() > 32) throw unsupported();

        List<Ast.Stmt> body = new ArrayList<>();
        for (int i = 0; i < fn.body().size(); i++) {
            var statement = fn.body().get(i);
            if (i == fn.body().size() - 1 && statement instanceof Ast.ReturnStmt r) {
                body.add(new Ast.ReturnStmt(pilot.lower(r.value(), 0)));
            } else if (statement instanceof Ast.ExprStmt e &&
                    e.expression() instanceof Ast.MacroInvocationExpr call && call.arguments().isEmpty()) {
                body.add(new Ast.ExprStmt(pilot.lower(call, 0)));
            } else throw unsupported();
        }
        if (pilot.invocations == 0) throw unsupported();
        var rewritten = new Ast.FunctionDecl(fn.name(), fn.kind(), fn.visibility(), fn.async(), fn.suspends(),
                fn.generator(), fn.structural(), fn.nonLexical(), fn.trapped(), fn.actorKind(),
                fn.genericParameters(), fn.parameters(), fn.returnType(), fn.annotations(), body,
                fn.genericSpecs(), fn.effects());
        var candidate = MacroSourceUnitIdentity.attach(new Ast.Program(List.of(
                new Ast.ModuleDecl(module.name(), List.of(rewritten)))), logicalPath);
        // Real production static checks, including strict numeric/equality mode.
        var checked = TypeChecker.checkTypesWithDiagnostics(candidate, true);
        OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
        PROGRAMS.putNew(checked.program(), new ExecutionBinding(logicalPath, approvedSourceSha256, pilot.admitted));
        return checked.program();
    }

    private Ast.Expr lower(Ast.Expr expr, int depth) {
        if (depth > 32 || ++nodes > 256) throw unsupported();
        if (expr instanceof Ast.LiteralExpr l && (l.value() instanceof Long || l.value() instanceof Boolean)) return l;
        if (expr instanceof Ast.BinaryExpr b && List.of("+", "-", "*").contains(b.operator()))
            return new Ast.BinaryExpr(b.operator(), lower(b.left(), depth + 1), lower(b.right(), depth + 1));
        if (expr instanceof Ast.UnaryExpr u && List.of("-", "!").contains(u.operator()))
            return new Ast.UnaryExpr(u.operator(), lower(u.operand(), depth + 1));
        if (expr instanceof Ast.ConditionalExpr c)
            return new Ast.ConditionalExpr(lower(c.condition(), depth + 1),
                    lower(c.whenTrue(), depth + 1), lower(c.whenFalse(), depth + 1));
        if (expr instanceof Ast.MacroInvocationExpr call && call.name().equals("dbg") && call.sourceSpan() != null) {
            if (++invocations > 32) throw unsupported();
            if (call.arguments().size() > 1) throw new IllegalArgumentException("DBG_MACRO_ARITY");
            var span = call.sourceSpan();
            if (call.arguments().isEmpty()) return register(List.of(), grant.site(span.startOffset(), span.endOffset(),
                    span.line(), span.column(), -1, -1));
            if (!(call.arguments().getFirst() instanceof Ast.MacroSyntaxExprArgument operand))
                throw new IllegalArgumentException("DBG_MACRO_ARGUMENT_KIND");
            if (operand.sourceSpan() == null) throw unsupported();
            var arg = operand.sourceSpan();
            var site = grant.site(span.startOffset(), span.endOffset(), span.line(), span.column(),
                    arg.startOffset(), arg.endOffset());
            return register(List.of(lower(operand.expression(), depth + 1)), site);
        }
        throw unsupported();
    }

    private static IllegalArgumentException unsupported() {
        return new IllegalArgumentException("DBG_PILOT_UNSUPPORTED: requires approved closed scalar main and exact compiler-owned site");
    }
}
