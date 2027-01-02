package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.SealedOwnedState;
import dev.oreslang.runtime.SealedScalarState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * A serial receive may bind a bare critical-write block's final expression.
 * Desugar to the existing leased scalar operation before checking. Only the
 * copied scalar payload can enter a loan, never the mailbox envelope itself.
 */
final class SerialValueGuard {
    private static final String PAYLOAD = "$serialMailValue";
    private final Ast.Param mail;
    private final Set<Ast.RuntimeCallExpr> guards = Collections.newSetFromMap(new IdentityHashMap<>());

    private SerialValueGuard(Ast.Param mail) { this.mail = mail; }

    static SerialValueGuard forMail(List<Ast.Param> parameters) {
        if (parameters.size() != 1) return null;
        var mail = parameters.getFirst();
        if (mail.mutable() || mail.consuming() || mail.structural() || mail.type().isBorrow()
                || !mail.type().name().equals("ActorMail") || mail.type().arguments().size() != 1
                || !SealedOwnedState.scalar(mail.type().arguments().getFirst())) return null;
        return new SerialValueGuard(mail);
    }

    boolean used() { return !guards.isEmpty(); }

    Ast.RuntimeCallExpr write(Ast.LambdaExpr lambda) {
        var block = lambda.blockBody();
        if (lambda.parameters().size() != 1 || lambda.parameters().getFirst().name().equals(mail.name())
                || block == null || block.isEmpty() || !(block.getLast() instanceof Ast.ExprStmt tail)
                || tail.expression() instanceof Ast.AssignExpr)
            throw refused("expected a final scalar expression and a distinct state binder");
        List<Ast.Stmt> lowered = new ArrayList<>();
        for (var statement : block.subList(0, block.size() - 1)) {
            if (!(statement instanceof Ast.ExprStmt expr) || !(expr.expression() instanceof Ast.AssignExpr set))
                throw refused("only state assignments may precede the result");
            lowered.add(new Ast.ExprStmt(new Ast.AssignExpr(set.target(), capture(set.value(), 0))));
        }
        lowered.add(new Ast.ReturnStmt(capture(tail.expression(), 0)));
        var checked = new Ast.LambdaExpr(lambda.parameters(), null, lowered, lambda.nonLexical(),
                lambda.declaredReturnType(), lambda.suspends());
        var call = new Ast.RuntimeCallExpr(SealedScalarState.WRITE, List.of(checked));
        guards.add(call);
        return call;
    }

    private Ast.Expr capture(Ast.Expr expression, int depth) {
        if (depth > 64) throw refused("critical expression nesting limit");
        return switch (expression) {
            case Ast.MemberExpr member when member.receiver() instanceof Ast.NameExpr owner
                    && owner.name().equals(mail.name()) && member.member().equals("value") -> new Ast.NameExpr(PAYLOAD);
            case Ast.BinaryExpr binary -> new Ast.BinaryExpr(binary.operator(),
                    capture(binary.left(), depth + 1), capture(binary.right(), depth + 1));
            case Ast.UnaryExpr unary -> new Ast.UnaryExpr(unary.operator(), capture(unary.operand(), depth + 1));
            // SealedScalarState checks all operators, state fields, captures and result types.
            default -> expression;
        };
    }

    List<Ast.Stmt> lower(List<Ast.Stmt> body) {
        for (var statement : body) {
            if (statement instanceof Ast.BindingStmt binding && binding.kind() != Ast.BindingKind.LET
                    && binding.initializer() instanceof Ast.RuntimeCallExpr op) guards.remove(op);
        }
        if (!guards.isEmpty()) throw refused("bind a bare guard directly in receive, outside closures and tasks");
        List<Ast.Stmt> lowered = new ArrayList<>();
        lowered.add(new Ast.BindingStmt(Ast.BindingKind.VAL, mail.type().arguments().getFirst(), PAYLOAD,
                new Ast.MemberExpr(new Ast.NameExpr(mail.name()), "value"), false));
        lowered.addAll(body);
        return List.copyOf(lowered);
    }

    private static IllegalArgumentException refused(String detail) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: " + detail);
    }
}
