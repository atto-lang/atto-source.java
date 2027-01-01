package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Imperative `do` forms, and the reserved words that may not name a value (spec chapter 16). */
class ImperativeFormSyntaxTest {
    @ParameterizedTest
    @ValueSource(strings = {
        "let int i = 0; while i < 2 do set i <- i + 1; done return i;",
        "loop do break; done return 0;",
        "val x = Some(1); do match<void> x over on Some(v) -> {}, on None -> {} end; return 0;",
        "val x = Some(1); do match x over on Some(v) -> { return v; } on None -> { return 0; } end return 1;",
        "do task<int> { return 1; }; return 0;",
        "do task { return; }; return 0;",
        "do await work(); return 0;"})
    void acceptsImperativeForms(String body) {
        assertDoesNotThrow(() -> Parser.parse("pub susp fnc main(): int { " + body + " }"));
    }

    @Test
    void keepsStopAndMatchesAsOperators() {
        assertDoesNotThrow(() -> Parser.parse(
                "pub susp fnc main(): int { val a = spawn Echo(); stop! a; return 0; }"));
        assertDoesNotThrow(() -> Parser.parse(
                "pub fnc main(): int { val stop = 1; return 0; }"));
        assertDoesNotThrow(() -> Parser.parse(
                "pub fnc main(): int { val x = Some(1); if x matches Some(v) do return 1; fi return 0; }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "let int while = 1; return 0;",
        "val done = true; return 0;",
        "let bool matches = true; return 0;",
        "do 1 + 1; return 0;",
        "val x = Some(1); do match<int> x over on Some(v) -> {} on None -> {} end return 0;"})
    void rejectsReservedNamesAndMalformedForms(String body) {
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("pub fnc main(): int { " + body + " }"));
    }
}
