package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Conservative, single-module scalar profile. Never infer purity from a call's spelling alone. */
final class ConditionalPurity {
    private final Set<String> pure = new HashSet<>();

    /** Constructors of Option and Result that the program does not declare or import itself. They only store their argument. */
    private final Set<String> constructors = new HashSet<>();

    private boolean regionOnly;
    private boolean sawCall;

    // Inspect only source value regions. Unrelated imperative bodies must not
    // inherit the scalar profile's statement restrictions. Calls require the
    // full lexical, closed-module proof to rule out shadowing and overloads.
    static void checkStrict(Ast.Program program, List<Ast.FunctionDecl> verified, List<Ast.Expr> roots) {
        if (roots.isEmpty()) return;
        var pass = new ConditionalPurity();
        pass.regionOnly = true;
        for (var fn : verified) pass.pure.add(fn.name());
        pass.constructors.addAll(Set.of("Some", "Ok", "Err"));
        for (var imported : program.imports()) pass.constructors.removeAll(imported.names());
        for (var module : program.modules())
            for (var declaration : module.declarations())
                if (declaration instanceof Ast.FunctionDecl fn) pass.constructors.remove(fn.name());
        for (var root : roots) pass.expression(root, Set.of(), true);
        if (pass.sawCall) check(program, verified);
    }

    static void check(Ast.Program program, List<Ast.FunctionDecl> verified) {
        var pass = new ConditionalPurity();
        if (!program.imports().isEmpty() || program.modules().size() != 1) throw reject("module boundary");
        // Parser has already run PureEffectChecker. Restrict the namespace and recheck
        // each pure body under the same no-mutation policy as the caller's arms.
        for (var fn : verified) {
            if (!fn.effects().isEmpty() || !fn.annotations().isEmpty() || !scalar(fn.returnType())
                    || fn.kind() != Ast.CallableKind.FNC || fn.actorKind() != Ast.ActorKind.NONE)
                throw reject("unproved callable contract " + fn.name());
            pass.pure.add(fn.name());
        }
        var names = new HashSet<String>();
        for (var declaration : program.modules().getFirst().declarations()) {
            if (!(declaration instanceof Ast.FunctionDecl fn) || !names.add(fn.name())
                    || !fn.genericParameters().isEmpty()) throw reject("unresolved declaration or overload");
            var locals = new HashSet<String>();
            for (var param : fn.parameters()) {
                if (!scalar(param.type()) || param.mutable() || param.consuming()) throw reject("parameter");
                locals.add(param.name());
            }
            pass.body(fn.body(), locals, pass.pure.contains(fn.name()));
        }
        if (!names.containsAll(pass.pure)) throw reject("missing pure declaration");
    }

    private static boolean scalar(Ast.TypeRef type) {
        return type != null && type.arguments().isEmpty() && Set.of("int", "bool").contains(type.name());
    }

    private static void predicate(Ast.Expr expr) {
        if (expr instanceof Ast.LiteralExpr literal && !(literal.value() instanceof Boolean)) {
            throw new IllegalArgumentException("E_IF_BOOL: expected boolean predicate");
        }
    }

    private static IllegalArgumentException reject(String reason) {
        return new IllegalArgumentException("E_IF_EFFECT: " + reason + " in scalar conditional profile");
    }

    private Set<String> body(List<Ast.Stmt> statements, Set<String> outer, boolean restricted) {
        var locals = new HashSet<>(outer);
        for (var stmt : statements) {
            if (stmt instanceof Ast.BindingStmt b) {
                if (b.declaredType() != null && !scalar(b.declaredType())) throw reject("non-scalar binding");
                if (restricted && (b.kind() != Ast.BindingKind.CONST || b.mutableReferent()
                        || b.initializer() == null)) throw reject("mutable binding");
                if (b.initializer() != null) expression(b.initializer(), locals, restricted);
                locals.add(b.name());
            } else if (stmt instanceof Ast.ReturnStmt r) {
                if (r.value() != null) expression(r.value(), locals, restricted);
            } else if (stmt instanceof Ast.ExprStmt e) {
                expression(e.expression(), locals, restricted);
            } else if (stmt instanceof Ast.IfStmt branch) {
                for (var arm : branch.branches()) {
                    predicate(arm.condition());
                    expression(arm.condition(), locals, restricted);
                    body(arm.body(), locals, restricted);
                }
                body(branch.elseBody(), locals, restricted);
            } else if (stmt instanceof Ast.BlockStmt block) {
                body(block.body(), locals, restricted);
            } else throw reject(stmt.getClass().getSimpleName());
        }
        return locals;
    }

    private boolean integerRemainder(Ast.CallExpr call, Set<String> locals) {
        if (!(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !owner.name().equals("Integer") || locals.contains("Integer")
                || !Set.of("rem", "mod", "div_trunc").contains(member.member()) || call.arguments().size() != 2) return false;
        // Rule out a source declaration or import that shadows Integer.
        sawCall = true;
        return true;
    }

    private void expression(Ast.Expr expr, Set<String> locals, boolean restricted) {
        if (expr instanceof Ast.LiteralExpr) return;
        if (expr instanceof Ast.NameExpr n) {
            if (restricted && !regionOnly && !locals.contains(n.name())) throw reject("ambient read " + n.name());
        } else if (expr instanceof Ast.ConditionalExpr c) {
            predicate(c.condition());
            expression(c.condition(), locals, true);
            expression(c.whenTrue(), locals, true);
            expression(c.whenFalse(), locals, true);
        } else if (expr instanceof Ast.BinaryExpr b) {
            expression(b.left(), locals, restricted);
            expression(b.right(), locals, restricted);
        } else if (expr instanceof Ast.ObjectExpr object) {
            for (var field : object.fields()) {
                if (field.spread()) throw reject("unproved aggregate spread");
                expression(field.value(), locals, restricted);
            }
        } else if (expr instanceof Ast.TypeTestExpr test && test.binding() == null) {
            expression(test.value(), locals, restricted);
        } else if (expr instanceof Ast.AwaitExpr await && !await.coreAdapter()
                && await.expression() instanceof Ast.LiteralExpr l && l.value() instanceof Long) {
            // Existing immediate integer await is an identity. No Future is consumed.
            return;
        } else if (expr instanceof Ast.UnaryExpr u) {
            if (restricted && !Set.of("!", "-", "+", "~").contains(u.operator())) throw reject(u.operator());
            expression(u.operand(), locals, restricted);
        } else if (expr instanceof Ast.CallExpr c) {
            if (restricted && integerRemainder(c, locals)) {
                // A compiler-owned scalar operation, not a dispatch.
            } else if (restricted && c.callee() instanceof Ast.NameExpr n && constructors.contains(n.name()) && !locals.contains(n.name())) {
                // Checked below: the arguments.
            } else if (restricted) {
                sawCall = true;
                if (!(c.callee() instanceof Ast.NameExpr n) || locals.contains(n.name())
                        || !pure.contains(n.name())) throw reject("unverified call " + (c.callee() instanceof Ast.NameExpr callee
                                ? callee.name() : "through dynamic dispatch"));
            } else expression(c.callee(), locals, false);
            for (var arg : c.arguments()) expression(arg, locals, restricted);
        } else if (expr instanceof Ast.MatchExpr m) {
            expression(m.subject(), locals, restricted);
            for (var arm : m.arms()) {
                if (!(arm.pattern() instanceof Ast.WildcardPattern)) throw reject("unsupported pattern");
                if (arm.guard() != null) expression(arm.guard(), locals, restricted);
                var scope = body(arm.prefixStatements(), locals, restricted);
                expression(arm.value(), scope, restricted);
            }
        } else if (!restricted && expr instanceof Ast.AssignExpr a) {
            expression(a.target(), locals, false);
            expression(a.value(), locals, false);
        } else if (expr instanceof Ast.MemberExpr m) {
            // Fields are plain storage: reading one runs no source code.
            expression(m.receiver(), locals, restricted);
        } else throw reject(expr.getClass().getSimpleName());
    }
}
