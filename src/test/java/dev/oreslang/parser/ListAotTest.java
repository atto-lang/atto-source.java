package dev.oreslang.parser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class ListAotTest {
    private static void reject(String source, String code) {
        try {
            ListAot.compileSource(source);
            throw new AssertionError("admitted " + source);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(code)) throw new AssertionError(source, e);
        }
    }

    // Exercise the general visitors directly so that a bounded-profile
    // diagnostic cannot accidentally satisfy these regression checks.
    private static void rejectInChecker(String source, String code, boolean ownership) {
        var program = Parser.parseListProgram(source);
        try {
            if (ownership) dev.oreslang.types.OwnershipChecker.check(program);
            else dev.oreslang.types.TypeChecker.checkTypes(program);
            throw new AssertionError("checker admitted " + source);
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains(code)) throw new AssertionError(source, e);
        }
    }

    public static void main(String[] args) throws Exception {
        Path cases = Path.of(args[0]);
        for (var entry : Map.of("LC11", "E_LIST_GUARD", "LC12", "E_LIST_ITERABLE",
                "LC13", "E_LIST_PROJECTION", "LC14", "E_LIST_COMPREHENSION_MIXED",
                "LC15", "E_LIST_USE_AFTER_MOVE").entrySet()) {
            Path src = cases.resolve(entry.getKey() + ".atto");
            Path out = Path.of(args[1], entry.getKey());
            try {
                ListAot.main(new String[]{src.toString(), out.toString()});
                throw new AssertionError(entry.getKey());
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains(entry.getValue()) || Files.exists(out)) throw new AssertionError(e);
            }
        }
        String prefix = "pub fnc main(): int { val List<int> xs = [1, 2]; val List<int> r = list! ";
        String suffix = "; return 42; }";
        rejectInChecker(Files.readString(cases.resolve("LC11.atto")), "E_LIST_GUARD", false);
        rejectInChecker(Files.readString(cases.resolve("LC12.atto")), "E_LIST_ITERABLE", false);
        rejectInChecker(Files.readString(cases.resolve("LC13.atto")), "E_LIST_PROJECTION", false);
        rejectInChecker(Files.readString(cases.resolve("LC15.atto")), "E_MOVED", true);
        rejectInChecker(prefix + "for x in borrow! xs, -> borrow! x" + suffix, "E_LIFETIME", true);
        rejectInChecker(prefix + "for x in take! xs, for y in xs, -> y" + suffix, "E_MOVED", true);
        reject(prefix + "for x in [], -> x > 0" + suffix, "E_LIST_EMPTY_SOURCE");
        rejectInChecker(prefix + "for x in [], -> x" + suffix, "E_LIST_EMPTY_SOURCE", false);
        reject(prefix.replace("List<int> r", "r") + "for x in [], -> x" + suffix, "E_LIST_EMPTY_SOURCE");
        reject(prefix + "for x in ([]), -> x" + suffix, "E_LIST_EMPTY_SOURCE");
        reject(prefix + "for x in xs, when false, for y in [], -> y" + suffix, "E_LIST_EMPTY_SOURCE");
        reject(prefix + "for x in xs, when false, -> missing" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in [x], -> x" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in xs, -> x * 2147483647" + suffix, "E_LIST_RANGE");
        reject(prefix + "for x in xs, ".repeat(14) + "-> x" + suffix, "E_LIST_STORAGE");
        reject(prefix + "for x in xs, ".repeat(17) + "-> x" + suffix, "E_LIST_WORK");
        reject(prefix + "for x in xs, -> x; val int leak = x" + suffix, "E_LIST_SCOPE");
        reject(prefix + "for x in xs, -> x; val List<int> alias = r" + suffix, "E_LIST_DESTINATION");
        reject(prefix + "for x in take! xs, for y in xs, -> y" + suffix, "E_LIST_USE_AFTER_MOVE");
        reject(prefix + "for x in take! xs, when xs eq xs, -> x" + suffix, "E_LIST_USE_AFTER_MOVE");
        reject(prefix + "for xs in take! xs, -> xs; val next = list! for y in borrow! xs, -> y" + suffix, "E_LIST_USE_AFTER_MOVE");
        reject(prefix + "for x in take! xs, -> x; val next = list! for y in take! xs, -> y" + suffix, "E_LIST_USE_AFTER_MOVE");
        reject(prefix + "for x in xs, -> x; val List<int> empty = []; val a = list! for y in take! empty, -> y; val b = list! for z in empty, -> z" + suffix, "E_LIST_USE_AFTER_MOVE");
        reject(prefix + "for x in xs, when false, for y in take! xs, -> y" + suffix, "E_LIST_MOVE_CONTEXT");
        reject(prefix + "for x in std.comprehension(for y in take! xs, -> y), -> x" + suffix, "E_LIST_MOVE_CONTEXT");
        reject(prefix + "for x in take! [1, 2], -> x" + suffix, "E_LIST_OWNER");
        reject(prefix + "for x in borrow! xs, for y in borrow! x, -> y" + suffix, "E_LIST_ITERABLE");
        reject(prefix + "for x in borrow! xs, -> borrow! x" + suffix, "E_LIST_BORROW_ESCAPE");
        reject(prefix + "for x in xs, -> borrow! xs" + suffix, "E_LIST_BORROW_ESCAPE");
        String longHead = "pub fnc main(): int { val List<int> xs = [1, 2]; val List<int> r = ";
        String body = "for x in xs, when x > 1, -> x * 2";
        var ast = Parser.parseListProgram(prefix + body + suffix);
        var main = (dev.oreslang.ast.Ast.FunctionDecl) ast.modules().getFirst().declarations().getFirst();
        var binding = (dev.oreslang.ast.Ast.BindingStmt) main.body().get(1);
        if (!(binding.initializer() instanceof dev.oreslang.ast.Ast.ComprehensionExpr c)
                || c.form() != dev.oreslang.ast.Ast.ComprehensionForm.LIST_BANG
                || c.line() != 1 || c.column() != prefix.indexOf("list!") + 1)
            throw new AssertionError(binding);
        reject(prefix + "for std in xs, for y in std.comprehension(for n in xs, -> n), -> y"
                + suffix, "E_LIST_STD_SHADOW");
        reject(prefix + "for a in xs, ".repeat(10)
                + "for b in std.comprehension(" + "for c in xs, ".repeat(6) + "-> c), -> b"
                + suffix, "E_LIST_WORK");
        reject(prefix + "for x in [1, false], -> x" + suffix, "E_LIST_ELEMENT");
        reject(prefix + "for b in [true], -> b + 1" + suffix, "E_LIST_OPERAND");
        reject(prefix + "for b in [false], -> b" + suffix, "E_LIST_PROJECTION");
        reject(prefix + "for x in xs, -> x; val List<bool> wrong = [1]" + suffix, "E_LIST_DESTINATION");
        reject(prefix + "for x in xs, -> x; val List<bool> flags = []; val List<int> bad = list! for b in flags, -> b + 1" + suffix, "E_LIST_OPERAND");
        var plan = ListPlan.check(prefix + body + suffix);
        var loop = plan.steps().stream().filter(ListPlan.Loop.class::isInstance)
                .map(ListPlan.Loop.class::cast).findFirst().orElseThrow();
        if (loop.source().kind() != ListPlan.Kind.LIST || loop.binder().kind() != ListPlan.Kind.INT
                || loop.access() != ListPlan.Access.READ
                || !(loop.body().getLast() instanceof ListPlan.Guard guard)
                || guard.predicate().kind() != ListPlan.Kind.BOOL
                || !(guard.body().getLast() instanceof ListPlan.Append append)
                || append.list().capacity() != 2) throw new AssertionError(plan.steps());
        var shortForm = ListAot.compileSource(prefix + body + suffix);
        var inferred = prefix.replace("List<int> r", "r");
        if (!shortForm.equals(ListAot.compileSource(inferred + body + suffix)))
            throw new AssertionError("inferred result changed code generation");
        reject(inferred + "for x in xs, when false, -> x > 0; val bad = list! for b in r, -> b + 1" + suffix, "E_LIST_OPERAND");
        reject(inferred + "for x in xs, when later, for later in [true], -> x" + suffix, "E_LIST_SCOPE");
        reject(inferred + "for x in xs, -> x; val alias = r" + suffix, "E_LIST_DESTINATION");
        reject(longHead + "std.comprehension(for x in xs, -> x, 2)" + suffix, "E_COMP_FINAL");
        for (String form : new String[]{"std.comprehension! " + body, "std.comprehension(" + body + ")"}) {
            if (!shortForm.equals(ListAot.compileSource(longHead + form + suffix)))
                throw new AssertionError("aliases emitted different code");
        }
        reject(longHead + "std.comp(for x in xs, -> x)" + suffix, "expected expression");
        reject(longHead + "list!for x in xs, -> x" + suffix, "E_COMP_BOUNDARY");
        reject(longHead + "list! for x in xs, -> -> x" + suffix, "E_LIST_EXPRESSION");
        reject(longHead + "list! for x in xs, -> x, when true" + suffix, "E_COMP_FINAL");
        reject(longHead + "list! for x in xs, -> x, -> x" + suffix, "E_COMP_FINAL");
        reject(longHead + "list! for x in xs, when x > 0, -> x return 42; }", "expected ';'");
        try (var paths = Files.list(cases)) {
            for (Path path : paths.sorted().toList()) {
                String file = path.getFileName().toString();
                if (!file.endsWith(".atto") || file.matches("LC1[1-5]\\.atto")) continue;
                ListAot.main(new String[]{path.toString(), Path.of(args[1], file.replace(".atto", "")).toString()});
            }
        }
    }
}
