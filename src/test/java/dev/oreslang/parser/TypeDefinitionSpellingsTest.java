package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * atto-spec decisions/2027-01-01-type-definitions-and-bare-shapes.md, parser half:
 * TDS-01, TDS-02 and the open-shape spellings of TDS-05. Closing a bare
 * {@code {x: int}} (rule 2, TDS-03/04) is not part of this class.
 */
final class TypeDefinitionSpellingsTest {
    private static Ast.TypeAliasDecl alias(String source) {
        return Parser.parse(source).modules().getFirst().declarations().stream()
                .filter(Ast.TypeAliasDecl.class::isInstance).map(Ast.TypeAliasDecl.class::cast)
                .findFirst().orElseThrow();
    }

    private static String refusal(String source) {
        return assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source).getMessage();
    }

    @Test void tds01EqualsAndAsDefineTheSameType() {
        for (String target : List.of("int", "int | string", "Map<string, int>", "{x: int, y: string}",
                "struct{x: int}", "Tuple<int, int>")) {
            assertEquals(alias("define type X = " + target + ";"), alias("define type X as " + target + ";"), target);
        }
        assertEquals(alias("define type Pair<T> = Tuple<T, T>;"), alias("define type Pair<T> as Tuple<T, T>;"));
        assertEquals(alias("define pub type X = int;"), alias("define pub type X as int;"));
        assertEquals(Ast.Visibility.PUBLIC, alias("define pub type X as int;").visibility());
    }

    @Test void tds01AnAsAliasTypeChecksLikeAnEqualsAlias() {
        String body = " fnc twice(N n): int { return n + n; } pub fnc main(): int { return twice(21); }";
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("define type N = int;" + body)));
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("define type N as int;" + body)));
    }

    @Test void tds01AsWorksInsideAModule() {
        var module = Parser.parse("define module m as define type M as int; end").modules().getFirst();
        assertTrue(module.declarations().stream().anyMatch(d -> d instanceof Ast.TypeAliasDecl a
                && a.name().equals("M") && a.target().equals(Ast.TypeRef.simple("int"))));
    }

    @Test void tds01AUnionNeedsATypeOnBothSides() {
        refusal("define type X as | int;");
        refusal("define type X = | int;");
    }

    @Test void tds02DeclareAndDenoteKeepEqualsOnly() {
        refusal("declare type X as int;");
        assertTrue(refusal("denote type X as int;").contains("expected '='"));
        assertDoesNotThrow(() -> Parser.parse("declare type X = int;"));
        assertDoesNotThrow(() -> Parser.parse("denote type X = int;"));
    }

    @Test void asNeedsDefine() {
        // Only `define type` takes both spellings; the older bare forms are unchanged.
        assertTrue(refusal("type P as int;").contains("expected '='"));
        assertDoesNotThrow(() -> Parser.parse("type P = int;"));
        assertDoesNotThrow(() -> Parser.parse("type alias P as int;"));
    }

    @Test void tds05OpenShapeAliasesParse() {
        Ast.TypeRef shape = alias("define type P = {x: int};").target();
        for (String open : List.of("define type P = ~{x: int};", "define type P as ~{x: int};",
                "define type P = structural {x: int};", "define type P as structural {x: int};")) {
            Ast.TypeRef target = alias(open).target();
            assertEquals(Ast.TypeRef.OPEN_SHAPE, target.name(), open);
            assertEquals(List.of(shape), target.arguments(), open);
        }
        assertEquals("$readonly_record$", shape.name());
    }

    @Test void tds05OpenShapeAliasIsNotLoweredYet() {
        var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                "define type P = ~{x: int}; pub fnc main(): int { return 0; }")));
        assertTrue(failure.getMessage().contains("E_SURFACE_NOT_LOWERED"), failure.getMessage());
    }

    @Test void tildeStillNeedsAShape() {
        assertTrue(refusal("define type P = ~int;").contains("'~' marks structural typing"));
        refusal("define type E = ~{x?: int};");
    }

    @Test void parametersAlreadyTakeEveryOpenSpelling() {
        for (String parameter : List.of("~{x: int} p", "structural {x: int} p", "struct{x: int} p", "{x: int} p")) {
            assertDoesNotThrow(() -> Parser.parse("fnc f(" + parameter + "): int { return p.x; }"), parameter);
        }
    }
}
