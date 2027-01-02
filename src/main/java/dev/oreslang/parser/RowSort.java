package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code rows.sort_by_key(|row| -> row.field);} puts the rows of an InvertedArray in
 * ascending order of a key. Rows with the same key keep their order.
 *
 * <p>The call becomes a loop that lends each row to the key function and keeps the keys,
 * and one reorder of the columns. The checks for loans therefore apply unchanged, and
 * nothing moves before every key is known.
 */
final class RowSort {
    static final String WORD = "sort_by_key";
    private static final String KEYS = "$sort_keys";

    private RowSort() { }

    private static IllegalArgumentException refused(String reason) {
        return new IllegalArgumentException("E_SORT_KEY: " + reason);
    }

    /** The steps of a statement that sorts rows, and the statement itself for any other. */
    static Ast.Stmt statement(Ast.Expr expression) {
        if (!(expression instanceof Ast.CallExpr call) || call.typeArgumentsPresent()
                || !(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals(WORD)
                || call.arguments().size() != 1) return new Ast.ExprStmt(expression);
        if (!place(member.receiver())) throw refused("sort_by_key needs rows that have a name");
        Ast.Expr key = call.arguments().getFirst();
        Ast.Expr rows = member.receiver();
        String row = "$sort_row";
        List<Ast.Stmt> body = new ArrayList<>();
        Ast.Expr value;
        Ast.TypeRef result = null;
        if (key instanceof Ast.LambdaExpr lambda) {
            if (lambda.suspends()) throw refused("the key of sort_by_key cannot wait");
            if (lambda.parameters().size() != 1 || lambda.discardsRest())
                throw refused("the key of sort_by_key is a function of one row");
            row = lambda.parameters().getFirst().name();
            result = lambda.declaredReturnType();
            value = lambda.expressionBody();
            if (value == null) {
                List<Ast.Stmt> block = lambda.blockBody();
                if (block.isEmpty() || !(block.getLast() instanceof Ast.ReturnStmt last) || last.value() == null
                        || returns(block.subList(0, block.size() - 1)))
                    throw refused("a key function with a block returns once, at its end");
                body.addAll(block.subList(0, block.size() - 1));
                value = last.value();
            }
            pure(List.of(body, value), new HashSet<>());
        } else if (key instanceof Ast.NameExpr || key instanceof Ast.MemberExpr) {
            value = new Ast.CallExpr(key, List.of(new Ast.NameExpr(row)));
        } else {
            throw refused("sort_by_key takes a function of one row, such as |row| -> row.id");
        }
        if (result != null) {
            body.add(new Ast.BindingStmt(Ast.BindingKind.VAL, result, "$sort_value", value));
            value = new Ast.NameExpr("$sort_value");
        }
        Ast.Expr keys = new Ast.NameExpr(KEYS);
        body.add(new Ast.ExprStmt(new Ast.RuntimeCallExpr("$sort_key", List.of(keys, value))));
        return new Ast.BlockStmt(List.of(
                new Ast.BindingStmt(Ast.BindingKind.VAL, null, KEYS, new Ast.RuntimeCallExpr(KEYS, List.of())),
                new Ast.ForOfStmt(Ast.BindingKind.VAL, row, rows, false, body, false),
                new Ast.ExprStmt(new Ast.CallExpr(new Ast.MemberExpr(rows, "$sort_rows"), List.of(keys)))),
                false, Ast.Hold.TURN);
    }

    /** A variable or a field of one, which can be named twice. */
    private static boolean place(Ast.Expr expression) {
        return expression instanceof Ast.NameExpr
                || expression instanceof Ast.MemberExpr member && place(member.receiver());
    }

    private static boolean returns(Object node) {
        if (node instanceof Ast.ReturnStmt) return true;
        if (node instanceof Ast.LambdaExpr || node instanceof Ast.TaskExpr) return false;
        return dev.oreslang.ast.SealedActorState.children(node).stream().anyMatch(RowSort::returns);
    }

    /** A key function may change only its own locals. */
    private static void pure(Object node, Set<String> locals) {
        if (node instanceof Ast.AwaitExpr) throw refused("the key of sort_by_key cannot wait");
        if (node instanceof Ast.BindingStmt binding) locals.add(binding.name());
        if (node instanceof Ast.AssignExpr assign && assign.target() instanceof Ast.NameExpr name
                && !locals.contains(name.name()))
            throw refused("the key of sort_by_key cannot change '" + name.name() + "', which is outside it");
        for (Object child : dev.oreslang.ast.SealedActorState.children(node)) pure(child, locals);
    }
}
