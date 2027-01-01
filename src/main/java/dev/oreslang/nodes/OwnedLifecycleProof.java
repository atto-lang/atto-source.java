package dev.oreslang.nodes;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.SealedOwnedState;
import dev.oreslang.runtime.SealedScalarState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Synchronous lifecycle proof for a checked actor holding a SQLite capability.
 * The generic scheduler conservatively promotes imported calls. Track builtin
 * receiver provenance from the linked module or an authenticated state slot
 * here. Unknown calls, dynamic callbacks and backedges remain inadmissible.
 */
record OwnedLifecycleProof(Ast.ClassDecl actor, Predicate<String> sqliteModule,
                           Predicate<String> unambiguousHelper) {
    private enum Value { STRING, OPEN, OPTION, CONNECTION, CLOSED, BOOL, UNIT }

    boolean synchronous(Ast.MethodDecl hook) {
        if (!SealedOwnedState.selected(actor) || hook.async() || hook.suspends()
                || !actor.actorConcurrency().serialReceive()
                || hook.annotations().stream().noneMatch(a -> a.name().equals(SealedScalarState.WRITE_AUTHORITY)))
            return false;
        Map<String, Value> locals = new HashMap<>();
        for (var param : hook.parameters()) {
            if (!List.of("String", "string").contains(param.type().name())) return false;
            locals.put(param.name(), Value.STRING);
        }
        return block(hook.body(), locals);
    }

    private boolean block(List<Ast.Stmt> statements, Map<String, Value> locals) {
        for (var statement : statements) {
            if (statement instanceof Ast.BindingStmt binding && binding.kind() == Ast.BindingKind.VAL) {
                Value value = classify(binding.initializer(), locals);
                if (value == null || locals.putIfAbsent(binding.name(), value) != null) return false;
            } else if (statement instanceof Ast.IfStmt guard) {
                for (var arm : guard.branches()) {
                    if (classify(arm.condition(), locals) != Value.BOOL
                            || !block(arm.body(), new HashMap<>(locals))) return false;
                }
                if (!block(guard.elseBody(), new HashMap<>(locals))) return false;
            } else if (statement instanceof Ast.ExprStmt expression) {
                if (classify(expression.expression(), locals) == null) return false;
            } else if (!(statement instanceof Ast.ReturnStmt ret && ret.value() == null)) return false;
        }
        return true;
    }

    private Value classify(Ast.Expr expr, Map<String, Value> locals) {
        if (expr instanceof Ast.NameExpr name) return locals.get(name.name());
        if (expr instanceof Ast.LiteralExpr literal && literal.value() instanceof String) return Value.STRING;
        if (expr instanceof Ast.RuntimeCallExpr intrinsic && intrinsic.arguments().size() == 1) {
            Ast.Expr arg = intrinsic.arguments().getFirst();
            if (intrinsic.operation().equals("take") && arg instanceof Ast.NameExpr) return classify(arg, locals);
            if (intrinsic.operation().equals("throw") && arg instanceof Ast.NewExpr error
                    && error.type().name().equals("Error") && error.arguments().size() == 1
                    && error.arguments().getFirst() instanceof Ast.LiteralExpr message
                    && message.value() instanceof String) return Value.UNIT;
            if (intrinsic.operation().equals(SealedScalarState.WRITE)) return guard(intrinsic);
        }
        if (!(expr instanceof Ast.CallExpr call) || call.origin() != Ast.CallOrigin.DIRECT
                || call.typeArgumentsPresent()) return null;
        if (call.callee() instanceof Ast.NameExpr name && call.arguments().isEmpty()
                && !locals.containsKey(name.name()) && unambiguousHelper.test(name.name())) {
            // A private actor helper may return a direct state projection.
            var helpers = actor.methods().stream().filter(m -> m.name().equals(name.name())).toList();
            if (helpers.size() != 1) return null;
            var helper = helpers.getFirst();
            if (helper.isStatic() || helper.async() || helper.suspends() || !helper.parameters().isEmpty()
                    || helper.body().size() != 1 || !(helper.body().getFirst() instanceof Ast.ReturnStmt ret)
                    || !(ret.value() instanceof Ast.RuntimeCallExpr extract)
                    || !extract.operation().equals(SealedScalarState.WRITE)) return null;
            return guard(extract);
        }
        if (!(call.callee() instanceof Ast.MemberExpr member)) return null;
        if (member.receiver() instanceof Ast.NameExpr alias && !locals.containsKey(alias.name())
                && member.member().equals("open_readonly") && call.arguments().size() == 1
                && classify(call.arguments().getFirst(), locals) == Value.STRING && sqliteModule.test(alias.name()))
            return Value.OPEN;
        if (!call.arguments().isEmpty()) return null;
        Value receiver = classify(member.receiver(), locals);
        if (receiver == null) return null;
        return switch (member.member()) {
            case "is_err", "is_ok" -> receiver == Value.OPEN || receiver == Value.CLOSED ? Value.BOOL : null;
            case "is_some", "is_none" -> receiver == Value.OPTION ? Value.BOOL : null;
            case "unwrap" -> switch (receiver) {
                case OPTION, OPEN -> Value.CONNECTION;
                case CLOSED -> Value.BOOL;
                default -> null;
            };
            case "close" -> receiver == Value.CONNECTION ? Value.CLOSED : null;
            default -> null;
        };
    }

    private Value guard(Ast.RuntimeCallExpr call) {
        var plan = SealedOwnedState.plan(actor, call);
        if (plan.resultField() == null) return Value.UNIT;
        var type = plan.result();
        if (!plan.movesResult() || !type.name().equals("Option") || type.arguments().size() != 1) return null;
        String name = type.arguments().getFirst().name();
        int dot = name.indexOf('.');
        return dot > 0 && name.substring(dot).equals(".Connection")
                && sqliteModule.test(name.substring(0, dot)) ? Value.OPTION : null;
    }
}
