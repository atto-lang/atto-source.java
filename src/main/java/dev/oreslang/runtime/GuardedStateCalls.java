package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.List;

/**
 * A single checked call may use one lexical state-slot loan. The binder is
 * never materialized as a guest object; the synthetic name is available only
 * to the normal call checker and to the evaluator inside that slot's guard.
 */
public final class GuardedStateCalls {
    public static final String LOAN = "$sealed_state_call_loan";

    private GuardedStateCalls() { }

    public record Site(Ast.ProtectedStateField field, boolean write, Ast.CallExpr call,
                       String moduleQualifier) { }

    private static IllegalArgumentException denied(String detail) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: " + detail);
    }

    public static Site site(Ast.ClassDecl actor, Ast.RuntimeCallExpr guard) {
        if (!SealedOwnedState.selected(actor) || guard.arguments().size() != 1
                || !(guard.arguments().getFirst() instanceof Ast.LambdaExpr callback)
                || !(callback.expressionBody() instanceof Ast.CallExpr source)) return null;
        if (callback.nonLexical() || callback.parameters().size() != 1
                || callback.parameters().getFirst().mutable()
                || !callback.parameters().getFirst().type().name().equals("$infer$")
                || callback.declaredReturnType() != null || source.typeArgumentsPresent()
                || source.origin() != Ast.CallOrigin.DIRECT)
            throw denied("guarded call requires one inferred inline state binder and direct call");
        String binder = callback.parameters().getFirst().name();
        String field = null;
        String qualifier = null;
        Ast.Expr callee = source.callee();
        if (callee instanceof Ast.MemberExpr member && projection(member.receiver(), binder) != null) {
            field = projection(member.receiver(), binder);
            callee = new Ast.MemberExpr(new Ast.NameExpr(LOAN), member.member());
        } else if (callee instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr ns
                && !ns.name().equals(binder) && !ns.name().equals("self")) {
            qualifier = ns.name();
        } else {
            throw denied("guarded call requires an exact state method or qualified source function");
        }
        var arguments = new ArrayList<Ast.Expr>();
        for (Ast.Expr argument : source.arguments()) {
            if (argument instanceof Ast.RuntimeCallExpr ownership && ownership.operation().equals("borrow")
                    && ownership.arguments().size() == 1
                    && projection(ownership.arguments().getFirst(), binder) != null) {
                if (field != null) throw denied("only one state projection may enter a guarded call");
                field = projection(ownership.arguments().getFirst(), binder);
                arguments.add(new Ast.RuntimeCallExpr("borrow", List.of(new Ast.NameExpr(LOAN))));
            } else {
                if (!capture(argument, binder, true)) throw denied("guarded call argument requires a stable outer value or explicit loan/move");
                arguments.add(argument);
            }
        }
        if (field == null) throw denied("guarded call must use one sealed slot");
        String selected = field;
        Ast.ProtectedStateField slot = actor.sealedStateFields().stream()
                .filter(value -> value.name().equals(selected)).findFirst()
                .orElseThrow(() -> denied("unknown guarded call field"));
        if (SealedOwnedState.scalar(slot.type()) || !slot.type().arguments().isEmpty())
            throw denied("guarded method call requires an owned nominal class slot");
        return new Site(slot, guard.operation().equals(SealedScalarState.WRITE),
                new Ast.CallExpr(callee, List.copyOf(arguments)), qualifier);
    }

    private static String projection(Ast.Expr value, String binder) {
        return value instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(binder) ? member.member() : null;
    }

    private static boolean capture(Ast.Expr expr, String binder, boolean ownershipAllowed) {
        if (expr instanceof Ast.NameExpr name)
            return !List.of(binder, "self", LOAN).contains(name.name());
        if (expr instanceof Ast.LiteralExpr literal)
            return literal.value() instanceof Long || literal.value() instanceof Boolean || literal.value() instanceof String;
        if (expr instanceof Ast.MemberExpr member)
            return capture(member.receiver(), binder, false);
        return ownershipAllowed && expr instanceof Ast.RuntimeCallExpr operation
                && List.of("take", "borrow").contains(operation.operation())
                && operation.arguments().size() == 1
                && capture(operation.arguments().getFirst(), binder, false);
    }

    public static Ast.MethodDecl method(Ast.ClassDecl owner, String name, int arity) {
        if (owner == null || owner.actorKind() != Ast.ActorKind.NONE || owner.isAbstract()
                || !owner.parents().isEmpty() || !owner.genericParameters().isEmpty())
            throw denied("guarded call requires an exact concrete ordinary class");
        List<Ast.MethodDecl> candidates = owner.methods().stream().filter(m ->
                m.name().equals(name) && !m.isStatic() && m.arity() == arity).toList();
        if (candidates.size() != 1) throw denied("guarded call requires a unique nominal method");
        return candidates.getFirst();
    }
}
