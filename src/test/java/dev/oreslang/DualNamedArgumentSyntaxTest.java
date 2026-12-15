package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Production-parser differential tests, not checked-call or guest evidence. */
final class DualNamedArgumentSyntaxTest {
    private static final String HEAD = "fnc f(int a, int b): int { return a*10+b; } ";
    private static Ast.CallExpr call(String args) {
        Ast.Program program = Parser.parseStrictAtto(HEAD
                + "pub fnc main(): int { return f(" + args + "); }");
        Ast.FunctionDecl main = program.modules().stream()
                .flatMap(m -> m.declarations().stream())
                .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals("main"))
                .map(Ast.FunctionDecl.class::cast).findFirst().orElseThrow();
        return assertInstanceOf(Ast.CallExpr.class,
                assertInstanceOf(Ast.ReturnStmt.class, main.body().getFirst()).value());
    }

    @Test
    void exactSameSemanticAstForAllSeparatorMasks() {
        Ast.CallExpr expected = call("b: 2, a: 4");
        for (String args : List.of("b = 2, a = 4", "b: 2, a = 4", "b = 2, a: 4",
                "b /* gap */ = 2, a: 4", "b /* gap */ : 2, a = 4")) {
            assertEquals(expected, call(args), args);
        }
        assertEquals(List.of("b", "a"), expected.arguments().stream()
                .map(a -> assertInstanceOf(Ast.NamedArgExpr.class, a).name()).toList());
        assertEquals(call("4, b: 2"), call("4, b = 2"));
        assertEquals(call("b: f(a: 1, b: 2), a: 4"),
                call("b = f(a = 1, b: 2), a = 4"));
    }

    @Test
    void mixedDuplicateAndLatePositionalRejectBeforeBinding() {
        for (String args : List.of("a: 4, a = 2", "a = 4, a: 2", "a = 4, 2")) {
            assertThrows(IllegalArgumentException.class, () -> call(args), args);
        }
    }

    @Test
    void explicitWholeValueAndPunAreDistinctSyntaxRoles() {
        Ast.NamedArgExpr explicit = assertInstanceOf(Ast.NamedArgExpr.class,
                call("a = a, b: 2").arguments().getFirst());
        Ast.NamedArgExpr pun = assertInstanceOf(Ast.NamedArgExpr.class,
                call(":a, b = 2").arguments().getFirst());
        assertFalse(explicit.pun());
        assertTrue(pun.pun());
        assertEquals(explicit.value(), pun.value());
        assertEquals(explicit.name(), pun.name());
    }
}
