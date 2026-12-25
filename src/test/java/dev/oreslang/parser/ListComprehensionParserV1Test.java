package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import java.util.List;

/** Standalone syntax regression, runnable with the parser on the classpath. */
public final class ListComprehensionParserV1Test {
    private static void reject(String expr, String diagnostic) {
        try {
            Parser.parseStrictAtto("pub fnc main(): int { val List<int> r = " + expr + "; return 42; }");
            throw new AssertionError("unexpected admission of " + expr);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(diagnostic)) throw new AssertionError(expr, e);
        }
    }

    public static void main(String[] args) {
        Parser.parseStrictAtto("pub fnc main(): int { val List<int> a = []; val List<int> b = [1, 2]; return 42; }");
        Parser p = new Parser(new Lexer("for x in xs if x > 1 if x < 4 for y in [x, x + 1] if y > 2]").scan());
        var syntax = p.parseListComprehensionTail(List.of(new Ast.NameExpr("y")));
        var clauses = syntax.clauses();
        if (!syntax.projection().equals(new Ast.NameExpr("y")) || clauses.size() != 5
                || !(clauses.get(0) instanceof Parser.GeneratorClause outer)
                || !outer.binder().lexeme().equals("x") || outer.keyword().column() != 1
                || !outer.source().equals(new Ast.NameExpr("xs"))
                || !(clauses.get(1) instanceof Parser.GuardClause)
                || !(clauses.get(2) instanceof Parser.GuardClause)
                || !(clauses.get(3) instanceof Parser.GeneratorClause inner)
                || !inner.binder().lexeme().equals("y")
                || !(inner.source() instanceof Ast.ListExpr list) || list.elements().size() != 2
                || !(clauses.get(4) instanceof Parser.GuardClause)
                || syntax.close().type() != Token.Type.RBRACKET)
            throw new AssertionError(syntax);

        String unsupported = "E_LIST_COMPREHENSION_UNSUPPORTED";
        reject("[x for x in xs]", unsupported);
        reject("[y for x in xs if x eq 2 for y in [x, x + 1] if y > 2]", unsupported);
        reject("[x for x in xs if x]", unsupported); // guard type belongs to the checker
        reject("[0, x for x in xs]", "E_LIST_COMPREHENSION_MIXED");
        reject("[x for 1 in xs]", "expected a list comprehension binding");
        reject("[x for x of xs]", "expected 'in'");
        reject("[x for x in ]", "expected expression");
        reject("[x for x in xs if ]", "expected expression");
        reject("[x for x in xs,]", "expected ']' after list comprehension");
        reject("[x for x in xs, y]", "expected ']' after list comprehension");
        reject("arr[x for x in xs]", "expected ']' after arr literal");
    }
}
