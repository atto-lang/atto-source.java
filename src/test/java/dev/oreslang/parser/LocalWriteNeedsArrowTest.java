package dev.oreslang.parser;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A variable gets a new value only through {@code set a <- b;} (atto-spec grammar: {@code set place = expression}
 * is a syntax error in every position). Fields, elements, {@code +=} and {@code ++} are not affected.
 */
final class LocalWriteNeedsArrowTest {
    private static String inMain(String body) { return "pub fnc main(): int { " + body + " }"; }

    @ParameterizedTest
    @ValueSource(strings = {
            "let a = 0; a = 42; return a;",
            "let a = 0; set a = 42; return a;",
            "let a = 0; if true do a = 42; fi return a;",
            "let a = 0; if true { set a = 42; } return a;",
            "let n = 0; for (let int i = 0; i < 3; i = i + 1) { n += 1; } return n;",
            "let n = 0; for (let int i = 0; i < 3; set i = i + 1) { n += 1; } return n;",
            "let a = 0; let b = 0; a = b = 1; return a;"})
    void theOldFormsAreRefused(String body) {
        var failure = assertThrows(RuntimeException.class, () -> Parser.parse(inMain(body)));
        assertTrue(failure.getMessage().contains("E_ASSIGN_NEEDS_ARROW"), failure::getMessage);
        assertTrue(failure.getMessage().contains(" <- value'"), failure::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "let a = 0; set a <- 42; return a;",
            "let n = 0; for (let int i = 0; i < 3; set i <- i + 1) { set n <- n + 1; } return n;",
            "let n = 0; for (let int i = 0; i < 3; i++) { n += 2; } return n;",
            "let a = 1; a *= 3; return a;",
            "let p = new Parcel(); p.value = 42; set p.value = 43; return p.value;",
            "let xs = [1, 2]; xs[0] = 42; return xs[0];"})
    void theOtherWritesStayLegal(String body) { Parser.parse(inMain(body)); }
}
