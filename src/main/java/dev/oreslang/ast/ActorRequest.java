package dev.oreslang.ast;

/**
 * {@code ref.send(message)} and {@code ref.send(message, timeout_ms = n)} whose message has an answer. Mail goes to an
 * actor with {@code send} only, so the type of the message tells whether there is one: the type checker records it.
 */
public final class ActorRequest {
    private ActorRequest() { }

    /** True for a call that the type checker accepted as a send with an answer. */
    public static boolean is(Ast.Expr value) {
        return value instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && member.member().equals("send") && Ast.CheckedActorRequest.contains(call);
    }

    /** The limit in milliseconds, or null if the caller waits for as long as it takes. */
    public static Ast.Expr timeout(Ast.CallExpr call) {
        return call.callee() instanceof Ast.MemberExpr member && member.member().equals("send") && call.arguments().size() == 2
                && call.arguments().get(1) instanceof Ast.NamedArgExpr limit && limit.name().equals("timeout_ms") ? limit.value() : null;
    }
}
