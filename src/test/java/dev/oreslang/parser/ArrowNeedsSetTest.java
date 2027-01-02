package dev.oreslang.parser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code set a <- b;} gives {@code a} a new value. Without {@code set} it is an error
 * (atto-spec language/copyable-ownership-v1.md, "bare arrow"). It used to be read as {@code a < -b}.
 */
final class ArrowNeedsSetTest {
    private static String inMain(String body) { return "pub fnc main(): int { " + body + " }"; }

    private static String refusal(String body) {
        var failure = assertThrows(RuntimeException.class, () -> Parser.parse(inMain(body)));
        assertTrue(failure.getMessage().contains("E_ARROW_NEEDS_SET"), failure::getMessage);
        return failure.getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "let a = 0; a <- 42; return a;",
            "let a = 0; a <-42; return a;",
            "let a = 0; let b = 1; a <- take! b; return a;",
            "let a = 0; if true do a <- 42; fi return a;",
            "let p = new Parcel(); p.value <- 42; return p.value;",
            "let p = new Parcel(); p.items[0].value <- 42; return 0;",
            "self.value <- 42; return 0;",
            "let n = 0; for (let int i = 0; i < 3; i <- i + 1) { set n <- n + 1; } return n;"})
    void anArrowStatementNeedsSet(String body) {
        assertTrue(refusal(body).contains("'set a <- value'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"xs[0] <- 42;", "xs[i + 1] <- 42;", "p.items[0] <- 42;"})
    void anElementIsReplacedWithEquals(String statement) {
        assertTrue(refusal(statement + " return 0;").contains("'items[0] = value'"));
        Parser.parse(inMain(statement.replace("<-", "=") + " return 0;"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "let a = 0; set a <- 42; return a;",
            "let a = 0; set a <-42; return a;",
            "let a <- 42; return a;",
            "let p = new Parcel(); set p.value <- 42; return p.value;",
            "let n = 0; for (let int i = 0; i < 3; set i <- i + 1) { set n <- n + 1; } return n;"})
    void setAndLetStayLegal(String body) { Parser.parse(inMain(body)); }

    /** Inside an expression it is still "less than minus". */
    @Test
    void aComparisonWithANegativeNumberStaysLegal() {
        Parser.parse(inMain("let a = 0; if a <-1 do return 1; fi return a < -1 ? 2 : 3;"));
        Parser.parse(inMain("let a = 0; let b = a <-1; return b ? 1 : 2;"));
    }

    /** Here the arrow gives the return type of a function. */
    @Test
    void returnTypesBeforeAFunctionStayLegal() {
        Parser.parse("int <- twice(int x) { return x * 2; }\npub fnc int <- main() { return twice(21); }");
    }
}
