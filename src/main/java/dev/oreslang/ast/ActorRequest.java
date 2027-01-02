package dev.oreslang.ast;

import java.util.List;

/** The two ways to ask an actor: {@code ref.request(message)} and {@code ref.ask(message, timeout_ms = n)}. */
public final class ActorRequest {
    private ActorRequest() { }

    /** True for the shape only. Whether the receiver is an actor is for its type to tell. */
    public static boolean is(Ast.Expr value) {
        if (!(value instanceof Ast.CallExpr call) || !(call.callee() instanceof Ast.MemberExpr member)) return false;
        List<Ast.Expr> arguments = call.arguments();
        return switch (member.member()) {
            case "request" -> true;
            case "ask" -> arguments.size() == 1 || timeout(call) != null;
            default -> false;
        };
    }

    /** The limit in milliseconds, or null if the caller waits for as long as it takes. */
    public static Ast.Expr timeout(Ast.CallExpr call) {
        return call.callee() instanceof Ast.MemberExpr member && member.member().equals("ask") && call.arguments().size() == 2
                && call.arguments().get(1) instanceof Ast.NamedArgExpr limit && limit.name().equals("timeout_ms") ? limit.value() : null;
    }
}
