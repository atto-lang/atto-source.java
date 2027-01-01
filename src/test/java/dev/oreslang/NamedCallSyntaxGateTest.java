package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.DirectNamedCallV1;
import dev.oreslang.types.TypeChecker;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NamedCallSyntaxGateTest {
    @Test
    void detectsOnlyTopLevelLabelsIncludingTrailingPunsAfterRewrites() {
        var callee = new Ast.NameExpr("f");
        var value = new Ast.NameExpr("x");
        var pun = new Ast.NamedArgExpr("x", value, true);
        var inner = new Ast.CallExpr(callee, List.of(new Ast.NamedArgExpr("label", value)));
        var outer = new Ast.CallExpr(callee, List.of(value, inner));

        assertFalse(DirectNamedCallV1.hasNamed(new Ast.CallExpr(callee, List.of())));
        assertTrue(DirectNamedCallV1.hasNamed(inner));
        assertFalse(DirectNamedCallV1.hasNamed(outer));
        assertTrue(DirectNamedCallV1.hasNamed(
                outer.rewrite(callee, List.of(), false, List.of(value, inner, pun))));
        assertFalse(DirectNamedCallV1.hasNamed(
                inner.rewrite(callee, List.of(), false, List.of(value))));
    }

    @Test
    void parserPreservesNamedValuesInTheirLexicalOrder() {
        Ast.Program program = Parser.parse("""
                fnc combine(int left, int right): int {
                    return left + right;
                }
                fnc caller(): int {
                    return combine(right: 2, left: 1);
                }
                """);
        Ast.FunctionDecl caller = (Ast.FunctionDecl)
                program.modules().getFirst().declarations().get(1);
        Ast.ReturnStmt returned = (Ast.ReturnStmt) caller.body().getFirst();
        Ast.CallExpr call = assertInstanceOf(Ast.CallExpr.class, returned.value());
        assertInstanceOf(Ast.NamedArgExpr.class, call.arguments().get(0));
        assertInstanceOf(Ast.NamedArgExpr.class, call.arguments().get(1));
        assertTrue(((Ast.NamedArgExpr) call.arguments().get(0)).name().equals("right"));
        assertTrue(((Ast.NamedArgExpr) call.arguments().get(1)).name().equals("left"));
    }

    @Test
    void shorthandRetainsUnresolvedPunRoleUntilTypeChecking() {
        String prefix = "fnc f(int a, int b): int { return a + b; } ";
        for (boolean pun : new boolean[] {true, false}) {
            String source = pun
                    ? "fnc caller(int a, int b): int { return f(:b, :a); }"
                    : "fnc caller(int a, int b): int { return f(b: b, a: a); }";
            Ast.Program program = Parser.parse(prefix + source);
            Ast.FunctionDecl caller = (Ast.FunctionDecl)
                    program.modules().getFirst().declarations().get(1);
            Ast.ReturnStmt returned = (Ast.ReturnStmt) caller.body().getFirst();
            Ast.CallExpr call = assertInstanceOf(Ast.CallExpr.class, returned.value());
            Ast.NamedArgExpr first = assertInstanceOf(Ast.NamedArgExpr.class, call.arguments().get(0));
            Ast.NamedArgExpr second = assertInstanceOf(Ast.NamedArgExpr.class, call.arguments().get(1));
            assertTrue(first.equals(new Ast.NamedArgExpr("b", new Ast.NameExpr("b"), pun)));
            assertTrue(second.equals(new Ast.NamedArgExpr("a", new Ast.NameExpr("a"), pun)));
            if (pun) {
                Ast.FunctionDecl target = (Ast.FunctionDecl)
                        program.modules().getFirst().declarations().getFirst();
                assertThrows(IllegalArgumentException.class, () ->
                        dev.oreslang.types.DirectNamedCallV1.bind(call, target));
            }
        }
    }

    @Test
    void strictCheckedPunsExecuteAndRejectUnprovedOrDuplicateOperands() throws Exception {
        String prefix = "fnc f(int a, int b): int { return a * 10 + b; } ";
        String guest = prefix
                + "pub fnc main(): int { const int a = 4; const int b = 2; return f(:b, :a); }";
        var checked = dev.oreslang.compiler.OresCompiler.parseAndTypeCheckStrictAtto(guest);
        var plans = dev.oreslang.ast.CheckedDispatchPlansV1.forProgram(checked);
        var main = (Ast.FunctionDecl) checked.modules().getFirst().declarations().getLast();
        var returned = (Ast.ReturnStmt) main.body().getLast();
        var call = assertInstanceOf(Ast.CallExpr.class, returned.value());
        var plan = plans.get(call);
        org.junit.jupiter.api.Assertions.assertNotNull(plan);
        org.junit.jupiter.api.Assertions.assertEquals(2, plan.checkedPuns().size());
        var cloned = call.rewrite(call.callee(), call.typeArguments(), call.typeArgumentsPresent(),
                call.arguments().stream().map(arg -> {
                    if (arg instanceof Ast.NamedArgExpr named)
                        return (Ast.Expr) new Ast.NamedArgExpr(named.name(), named.value(), named.pun());
                    return arg;
                }).toList());
        assertThrows(IllegalArgumentException.class, () -> plan.requireCallShape(cloned));
        String filename = "named-pun-strict.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(filename, guest, checked);
             var context = org.graalvm.polyglot.Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).build()) {
            org.junit.jupiter.api.Assertions.assertEquals(42L, context.eval(
                    org.graalvm.polyglot.Source.newBuilder(OresLanguage.ID, guest, filename).build()).asLong());
        }
        for (String args : new String[] {":a, a: 2", "a: 1, :a", ":a, :a", ":missing, :b"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    dev.oreslang.compiler.OresCompiler.parseAndTypeCheckStrictAtto(prefix
                    + "pub fnc main(): int { const int a = 4; const int b = 2; return f(" + args + "); }"));
        }
    }

    @Test
    void malformedShorthandFailsClosed() {
        for (String args : new String[] {":a, 2",
                ":a + 1, :b", ":a.b, :b", ":42, :b", ":, :b"}) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(int a, int b): int { return a + b; } "
                    + "fnc caller(int a, int b): int { return f(" + args + "); }"), args);
        }
    }

    @Test
    void parserRejectsDuplicateLabelsAndPositionalAfterNamed() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                fnc f(int a, int b): int { return a + b; }
                fnc caller(): int { return f(a: 1, a: 2); }
                """));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
                Parser.parse("""
                        fnc f(int a, int b): int { return a + b; }
                        fnc caller(): int { return f(a: 1, 2); }
                        """));
        assertTrue(failure.getMessage().contains("positional arguments cannot follow named"));
    }

    @Test
    void aListSpreadAfterNamedAndAnEmptyTrailingCallItemAreRejected() {
        IllegalArgumentException spread = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        fnc f(int a): int { return a; }
                        fnc caller(List<int> args): int { return f(a: 1, ...args); }
                        """)));
        assertTrue(spread.getMessage().contains("a call spread needs a record with known fields"), spread.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                fnc f(int a): int { return a; }
                fnc caller(): int { return f(a: 1,); }
                """));
    }

    @Test
    void namedCallsToUnsupportedCalleesFailClosed() {
        // Type, ownership and run time now all use the plan, so a plain function
        // is accepted (NamedArgumentGuestTest), as is a module function
        // (NamedMemberArgumentGuestTest). A function value has no parameter names.
        Ast.Program program = Parser.parse("""
                pub fnc main(): int {
                    val combine = |int left, int right| -> left + right;
                    return combine(right: 2, left: 1);
                }
                """);
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class, () -> TypeChecker.check(program));
        assertTrue(failure.getMessage().contains("NAMED_CALL_BINDING_UNSUPPORTED"));
    }
}
