package dev.oreslang.parser;

import dev.oreslang.ast.Ast;

/** No parser entry point may admit projection-first list syntax. */
public final class ListComprehensionParserV1Test {
    private static void check(String expression, String diagnostic) {
        String source = "pub fnc main(): int { val List<int> r = " + expression + "; return 42; }";
        for (boolean strict : new boolean[]{true, false}) {
            try {
                if (strict) Parser.parseStrictAtto(source);
                else Parser.parse(source);
                if (diagnostic != null) throw new AssertionError("unexpected admission of " + expression);
            } catch (IllegalArgumentException e) {
                if (diagnostic == null || !e.getMessage().contains(diagnostic))
                    throw new AssertionError(expression, e);
            }
        }
    }

    public static void main(String[] args) {
        String pending = "E_STD_COMP_LOWERING";
        String body = "for x in numbers, when x > 3, -> x * x";
        var baseline = new Parser(new Lexer("std.comprehension(" + body + ")").scan()).parseComprehensionBody();
        if (baseline.qualifiers().size() != 2 || !(baseline.qualifiers().getFirst() instanceof Ast.CompFor)
                || !(baseline.qualifiers().getLast() instanceof Ast.CompWhen)
                || !(baseline.projection().value() instanceof Ast.BinaryExpr))
            throw new AssertionError(baseline);
        for (String expr : new String[]{"std.comprehension(" + body + ")",
                "std.comprehension!\n " + body, "list!\n " + body}) {
            check(expr, pending);
            var syntax = new Parser(new Lexer(expr + ";").scan()).parseComprehensionBody();
            if (!baseline.equals(syntax)) throw new AssertionError(expr);
        }
        check("std.comprehension(1, -> 2)", null);
        check("list! for x in f(1, 2), when ok(x, 2), for y in [x, 3], -> y", pending);
        check("list! for x in xs, -> if x > 3 then x else 0 fi", pending);
        check("list! for x of xs, -> x", "expected 'in'");
        check("list! for x in xs when x > 3, -> x", "expected ','");
        check("list! for x in xs, => x", "E_COMP_CLAUSE");
        check("list! for x in xs, -> x, -> y", "E_COMP_FINAL");
        check("list! for x in xs, -> x, 2", "E_COMP_FINAL");
        String pairs = "for x in xs, for y in ys, when x > y, -> x * y";
        var product = new Parser(new Lexer("std.comprehension(" + pairs + ")").scan()).parseComprehensionBody();
        if (product.qualifiers().size() != 3
                || !(product.qualifiers().get(0) instanceof Ast.CompFor x) || !x.binder().equals("x")
                || !(product.qualifiers().get(1) instanceof Ast.CompFor y) || !y.binder().equals("y")
                || !(product.qualifiers().get(2) instanceof Ast.CompWhen guard)
                || !(guard.predicate() instanceof Ast.BinaryExpr predicate) || !predicate.operator().equals(">")
                || !(product.projection().value() instanceof Ast.BinaryExpr value) || !value.operator().equals("*"))
            throw new AssertionError(product);
        var lambda = new Parser(new Lexer("std.comprehension(for x in xs, -> -> x)").scan()).parseComprehensionBody();
        if (!(lambda.projection().value() instanceof Ast.LambdaExpr)) throw new AssertionError(lambda);
        for (String open : new String[]{"list! ", "std.comprehension! ", "std.comprehension("}) {
            String end = open.endsWith("(") ? ")" : "";
            check(open + pairs + end, pending);
            check(open + "for x in , -> x" + end, "missing source expression");
            check(open + "for x in xs, when , -> x" + end, "missing guard expression");
            check(open + "for x in xs, ->" + end, "missing projection expression");
            check(open + "for x in xs, " + end, "E_COMP_CLAUSE");
            check(open + pairs + ", when true" + end, "E_COMP_FINAL");
            check(open + pairs + "," + end, "E_COMP_FINAL");
            check(open + "for x in xs, when a(x), when b(x), -> f(x, 2)" + end, pending);
        }
        check("list!for x in xs, -> x", "E_COMP_BOUNDARY");
        check("std.comprehension!for x in xs, -> x", "E_COMP_BOUNDARY");
        check("list", null);
        check("list(1, -> 2)", null);
        check("items.list(1)", null);
        check("list(for x in xs, -> x)", "expected expression");
        check("list ! for x in xs, -> x", "binding should end");
        check("items.list! for x in xs, -> x", "binding should end");
        check("std.comp(for x in xs, -> x)", "expected expression");
        check("std.comp! for x in xs, -> x", "binding should end");
        check("std.comprehension(-> 2)", null);
        check("std.comprehension(for x in xs, -> -> x)", pending);
        check("std.comprehension(for x in xs, -> f(1, -> x))", pending);
        check("for x in xs, -> x", "expected expression");
        check("other.comp(for x in xs, -> x)", "expected expression");
        check("f(list! for x in xs, -> x, 1)", "expected ')'");
        check("f((list! for x in xs, -> x), 1)", "expected ')'");
        check("f(std.comprehension(for x in xs, -> x), 1)", pending);
        check("list! for x in xs, -> f(1, x), other", "E_COMP_FINAL");
        check("list! for x in xs, when true, -> x, for y in ys", "E_COMP_FINAL");
        check("list! for x in xs, -> (x + 1)", pending);
        check("list! for x in [1, 2], when f(1, 2), -> g(x, 3)", pending);
        check("other.comp(1, -> 2)", null);
        check("comp(1, 2)", null);
        check("[]", null);
        check("[1, 2]", null);
        check("[if 1 eq 1 then 5 else 2 fi]", null);
        check("[numbers[0], numbers[1]]", null);
        check("[1, 2][0]", null);
        String rejected = "E_LIST_PROJECTION_FIRST";
        check("[x for x in xs]", rejected);
        check("[x * x\n for x in numbers\n if x > 3]", rejected);
        check("[y for x in xs if x eq 2 for y in [x, x + 1] if y > 2]", rejected);
        check("[[x for x in xs]]", rejected);
        check("[0, x for x in xs]", "E_LIST_COMPREHENSION_MIXED");
        check("arr[x for x in xs]", "expected ']' after arr literal");
        Parser.parseStrictAtto("pub fnc main(): int { for x in [1, 2] do return x; done return 42; }");
    }
}
