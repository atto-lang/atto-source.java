package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Strict single-unit builds before backend emission. These checks do not execute a guest. */
public final class StrictListBuildTest {
    private final Function<String, Ast.Program> build;

    StrictListBuildTest(Function<String, Ast.Program> build) {
        this.build = build;
    }

    private static void require(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private void reject(String source, String diagnostic) {
        try {
            build.apply(source);
            throw new AssertionError("accepted " + source);
        } catch (IllegalArgumentException bad) {
            if (!bad.getMessage().contains(diagnostic)) throw new AssertionError(source, bad);
        }
    }

    private List<Ast.Stmt> body(String source, String name) {
        for (var module : build.apply(source).modules())
            for (var decl : module.declarations())
                if (decl instanceof Ast.FunctionDecl fn && fn.name().equals(name)) return fn.body();
        throw new AssertionError("missing function " + name);
    }

    private static String squares(String code) {
        return "pub fnc squares(List<int> numbers): List<int> { " + code + " return result; }";
    }

    private static Ast.IfBranch guard(Ast.ForOfStmt loop) {
        require(loop.body().size() == 1, loop);
        var test = (Ast.IfStmt) loop.body().getFirst();
        require(test.branches().size() == 1 && test.elseBody().isEmpty(), test);
        return test.branches().getFirst();
    }

    private static Ast.CallExpr append(Ast.IfBranch branch, String owner) {
        require(branch.body().size() == 1, branch);
        var statement = (Ast.ExprStmt) branch.body().getFirst();
        var call = (Ast.CallExpr) statement.expression();
        require(call.callee().equals(new Ast.MemberExpr(new Ast.NameExpr(owner), "add")), call);
        require(call.arguments().size() == 1, call);
        return call;
    }

    private void compareLoops() {
        var explicit = body(squares("""
                val List<int> acc = [];
                for (const x of numbers) do
                    do if x > 3 then acc.add(x * x); fi
                done
                val List<int> result = take! acc;
                """), "squares");
        String clauses = "for x in numbers, when x > 3, -> x * x";
        var expected = (Ast.ForOfStmt) explicit.get(1);
        for (String expr : List.of("list! " + clauses, "std.comprehension! " + clauses,
                                   "std.comprehension(" + clauses + ")")) {
            var actual = body(squares("val List<int> result = " + expr + ";"), "squares");
            require(actual.size() == 4, actual);
            var temp = (Ast.BindingStmt) actual.get(0);
            require(temp.name().startsWith("$") && temp.initializer().equals(new Ast.ListExpr(List.of())), temp);
            require(temp.declaredType().equals(((Ast.BindingStmt) explicit.get(0)).declaredType()), temp);
            var loop = (Ast.ForOfStmt) actual.get(1);
            require(loop.bindingName().equals(expected.bindingName()) && loop.iterable().equals(expected.iterable())
                    && loop.bindingKind() == expected.bindingKind() && !loop.mutableReferent()
                    && !loop.asyncIteration(), loop);
            require(guard(loop).condition().equals(guard(expected).condition()), loop);
            require(append(guard(loop), temp.name()).arguments().equals(append(guard(expected), "acc").arguments()), loop);
            var result = (Ast.BindingStmt) actual.get(2);
            require(result.name().equals("result") && result.initializer().equals(
                    new Ast.RuntimeCallExpr("take", List.of(new Ast.NameExpr(temp.name())))), result);
            require(actual.getLast().equals(explicit.getLast()), actual);
        }
    }

    static String fixture(Path root, String id) throws Exception {
        String file = switch (id) {
            case "LC27" -> "inferred";
            case "LC28" -> "ownership";
            default -> id;
        };
        Path regular = root.resolve("cases").resolve(file + ".atto");
        return Files.readString(Files.isRegularFile(regular) ? regular : root.resolve(id + ".atto"));
    }

    private static void checkOrdinaryPasses() {
        for (String source : List.of(
                "pub fnc main(): int { const cell = Signal<int>(7); return cell.get(); }",
                "define struct Point { int x; } pub fnc main(): int { const Point p = Point::make{7}; return p.x; }")) {
            var ordinary = Parser.parseStrictAtto(source);
            require(ordinary.equals(Parser.parseForStrictBuild(source)), source);
        }
    }

    void verify(Path cases) throws Exception {
        checkOrdinaryPasses();
        compareLoops();
        for (String name : List.of("LC01", "LC02", "LC03", "LC04", "LC05", "LC06", "LC07", "LC27",
                                   "LC28", "LC30", "LC31"))
            body(fixture(cases, name), "main");
        for (var e : Map.of("LC11", "E_LIST_GUARD", "LC12", "E_LIST_ITERABLE", "LC13", "E_LIST_PROJECTION",
                "LC14", "E_LIST_COMPREHENSION_MIXED", "LC15", "E_MOVED", "LC16", "E_LIST_BORROW_ESCAPE",
                "LC29", "E_LIST_EMPTY_SOURCE", "LC32", "E_BANG_KEYWORD_WHITESPACE").entrySet())
            reject(fixture(cases, e.getKey()), e.getValue());

        var flags = body("pub fnc flags(List<int> xs): List<bool> { val f = list! for x in xs, when false, -> x > 1; return f; }", "flags");
        require(((Ast.BindingStmt) flags.getFirst()).declaredType().equals(
                new Ast.TypeRef("List", List.of(Ast.TypeRef.simple("bool")), false)), flags);
        var shadow = body(squares("val result = list! for numbers in numbers, -> numbers;"), "squares");
        var loop = (Ast.ForOfStmt) shadow.get(1);
        require(loop.bindingName().equals("numbers") && loop.iterable().equals(new Ast.NameExpr("numbers")), loop);
        var nested = body(squares("""
                val result = list! for x in numbers, when x > 0,
                    for y in std.comprehension(for z in [x, x + 1], -> z), -> x * y;
                """), "squares");
        var inside = guard((Ast.ForOfStmt) nested.get(1)).body();
        var child = (Ast.BindingStmt) inside.get(0);
        require(inside.size() == 3 && inside.get(1) instanceof Ast.ForOfStmt
                && !child.name().equals(((Ast.BindingStmt) nested.getFirst()).name())
                && ((Ast.ForOfStmt) inside.get(2)).iterable().equals(new Ast.NameExpr(child.name())), nested);

        reject(squares("val result = list! for x in numbers, when false, for y in take! numbers, -> y;"), "E_LIST_MOVE_CONTEXT");
        reject(squares("val result = list! for x in numbers, -> x; val int leaked = x;"), "unknown name");
        reject(squares("val result = list! for x in numbers, when x eq 1, -> x;"), "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH");
        reject(squares("val List<int> xs = [1,2]; val r = list! for x in xs, -> x; val result = list! for x in xs, when x eq 1, -> x;"),
                "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH");
        reject(squares("val List<int> xs = [1,2]; val result = list! for x in xs, when x eq 1, for y in xs, -> y;"),
                "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH");
        reject("pub fnc f(List<i32> xs): List<int> { val out = list! for x in xs, -> x; return out; }", "E_LIST_ELEMENT");
        reject("pub fnc ident(List<i32> ys): List<i32> { return ys; } "
                + "pub fnc f(List<i32> xs): List<int> { val out = list! for x in ident(xs), -> x; return out; }",
                "E_LIST_ELEMENT");
        reject("pub fnc f(i32 n): List<int> { val out = list! for x in [n], -> x; return out; }",
                "E_LIST_ELEMENT");
        reject("pub fnc f(List<int> xs, i32 n): List<int> { val out = list! for x in xs, when false, -> n; return out; }",
                "E_LIST_PROJECTION");
        reject("pub fnc f(List<int> xs, i32 n): List<int> { val out = list! for x in xs, -> n + x; return out; }",
                "E_LIST_PROJECTION");
        body("pub fnc f(List<int> xs, int n): List<int> { val out = list! for x in xs, -> n + x; return out; }", "f");
        reject("pub fnc f(List<int> std): List<int> { val out = std.comprehension(for x in std, -> x); return out; }",
                "E_LIST_STD_SHADOW");
        reject("pub fnc f(List<int> xs): List<int> { return std.comprehension(for x in xs, -> x); }", "E_LIST_BUILD_CONTEXT");
        reject(squares("val result = list! " + "for x in numbers, ".repeat(33) + "-> x;"), "E_LIST_DEPTH");
        System.out.println("Strict list build passed 19 fixtures, explicit-loop comparisons and scope checks");
    }
}
