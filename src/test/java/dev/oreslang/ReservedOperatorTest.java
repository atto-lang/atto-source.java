package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** % and single ^ remain reserved; ^^ is integer XOR (spec ch. 16), Boolean XOR is Xor(bool, bool). */
final class ReservedOperatorTest {
    private static void reserved(String source, String operator, String replacement) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Parser.parse(source));
        String message = error.getMessage();
        assertTrue(message.contains("'" + operator + "' is reserved")
                || message.contains("noncanonical '" + operator + "'"), message);
        assertTrue(error.getMessage().contains(replacement), error.getMessage());
    }

    @Test
    void percentAndSingleCaretAreRejected() {
        reserved("fnc f(int a, int b): int { return a % b; }", "%", "Integer.rem");
        reserved("fnc f(int a, int b): int { return a ^ b; }", "^", "a ^^ b");
        reserved("fnc f(int a): int { return 1 + a % 2; }", "%", "Integer.rem");
    }
}
