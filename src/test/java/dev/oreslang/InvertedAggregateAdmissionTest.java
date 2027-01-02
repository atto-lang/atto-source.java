package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `inverted` (docs/INVERTED_CLASS_DOP_V1.md) belongs to a class or a struct and never falls back to
 * row-wise storage. It must remain an ordinary identifier outside `define`.
 */
final class InvertedAggregateAdmissionTest {

    private static String rejection(String source) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        return error.getMessage();
    }

    @Test
    void structsTakeTheSameModifiersAsClasses() {
        for (String source : new String[] {
                "define inverted struct P as let float x; end",
                "pub define inverted struct P as let float x; end",
                "define module physics as\n  pub define inverted struct P as let float x; end\nend"}) {
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)), source);
        }
        assertTrue(rejection("""
                define abstract inverted class Particle as
                  pub let float x = 0.0;
                end
                """).contains("inverted"));
        assertTrue(rejection("define inverted interface P as x(): int; end").contains("E_INVERTED_SYNTAX"));
    }

    @Test
    void danglingInvertedModifierNamesTheExpectedFollowers() {
        String message = rejection("""
                define inverted actor Particle as
                end
                """);
        assertTrue(message.contains("'inverted' must be followed by 'class' or 'struct'"), message);
    }

    @Test
    void invertedRemainsAContextualKeywordAndLegalIdentifier() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class inverted as
                end
                pub fnc flip(int inverted): int {
                  return inverted;
                }
                """)));
    }
}
