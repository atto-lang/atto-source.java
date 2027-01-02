package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

/** Standalone front-end tests. No guest interpreter or runtime required. */
public final class PureConditionalProbe {
    private static int checks;

    private static Ast.Program accept(String source) {
        var p = Parser.parsePureConditionals(source);
        checks++;
        return p;
    }

    private static void reject(String source, String diagnostic) {
        try {
            Parser.parsePureConditionals(source);
            throw new AssertionError("accepted " + source);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(diagnostic)) throw new AssertionError(source, e);
            checks++;
        }
    }

    private static String value(String expression) {
        return "fnc f(int x): int { const int y = " + expression + "; return y; }";
    }

    public static void main(String[] args) {
        var p = accept(value("if x > 1 then const int a = x + 2; a * 3; elif false then 5 else 9 fi"));
        var f = (Ast.FunctionDecl) p.modules().getFirst().declarations().getFirst();
        var c = (Ast.ConditionalExpr) ((Ast.BindingStmt) f.body().getFirst()).initializer();
        var arm = ((Ast.MatchExpr) c.whenTrue()).arms().getFirst();
        if (!(arm.prefixStatements().getFirst() instanceof Ast.BindingStmt b) || !b.name().equals("a")
                || !(arm.value() instanceof Ast.BinaryExpr op) || !op.operator().equals("*")
                || !(c.whenFalse() instanceof Ast.ConditionalExpr next)
                || !next.whenFalse().equals(new Ast.LiteralExpr(9L))) throw new AssertionError(c);
        checks++;
        accept(value("if true then 1, 2 else 3; 4; fi"));
        accept(value("if true then if false then 1 else 2 fi else 3 fi"));
        accept("pure fnc twice(int n): int { return n * 2; } " + value("if true then twice(x) else 0 fi"));
        accept("fnc f(): int { if true do return 1; elif false do return 2; else do return 3; fi }");
        accept("fnc f(): int { if false do return 1; else return 2; fi }");
        accept("fnc f(): int { if false do return 1; else\n do if true then return 2; else return 3; fi fi }");
        accept("fnc f(): int { if true do stdio.stdout.write(1); fi return 0; }");
        for (String expr : new String[]{
                "if io() then 1 else 2 fi", "if true then 1 elif io() then 2 else 3 fi",
                "if true then 1 else io() fi", "if true then io(); 1 else 2 fi",
                "if true then const int a = io(); a else 2 fi",
                "if true then const int a = 2; a else a fi",
                "if true then set x <- 3; x else 0 fi", "if true then let int z = 4; z else 0 fi",
                "if true then stdio.stdout.write(x); 2 else 3 fi",
                "if true then 1 else if false then io() else 0 fi fi",
                "true ? 1 : io()", "if true then global_counter else 0 fi"}) {
            reject(value(expr), "E_IF_EFFECT");
        }
        reject("pure fnc leak(): int { return io(); } " + value("if true then leak() else 1 fi"), "E_PURE_EFFECT");
        reject(value("if true then const int a = 2; else 1 fi"), "E_VALUE_ARM");
        reject(value("if true then 2, else 3 fi"), "E_VALUE_ARM");
        reject(value("if true then 1 fi"), "requires an 'else'");
        reject(value("if true then 1 else do 2 fi"), "E_VALUE_ARM");
        reject(value("if 3 then 4 elif 4 then 5 else 8 fi"), "E_IF_BOOL");
        reject(value("if false then 4 elif 4 then 5 else 8 fi"), "E_IF_BOOL");
        reject("pure fnc twice(int n): int { return n * 2; } "
                + value("if true then const int twice = 1; twice(x) else 0 fi"), "E_IF_EFFECT");
        accept("fnc f(): int { if false do return 1; else do if true then return 2; else return 3; fi fi }");
        for (String bad : new String[]{"if true then 1 else io() fi",
                "if io() then 2 else 1 fi", "if true then 1 elif io() then 2 else 3 fi",
                "if true then set x <- 2; x else 1 fi", "true ? 1 : io()",
                "if false then stdio.stdout.write(x); x else 1 fi"}) {
            try {
                Parser.parseStrictAtto(value(bad));
                throw new AssertionError("strict accepted " + bad);
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains("E_IF_EFFECT")) throw e;
                checks++;
            }
        }
        Parser.parseStrictAtto(value("if x > 0 then const int y = x + 1; y; else 0 fi"));
        Parser.parseStrictAtto("fnc f(): int { if true do stdio.stdout.write(1); fi return 0; }");
        checks += 2;
        System.out.println(checks + " front-end checks passed");
    }
}
