package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class StaticSelectReturnModeAdmissionTest {
    private static String program(String expression) {
        return """
                pub fnc main(): int {
                    const pending = %s;
                    return 0;
                }
                """.formatted(expression);
    }

    @Test
    void typedDefaultSelectAndCountedSelectRejectObsoleteNbModifier() {
        String[] canonical = {
                "select<int> { default: -> { return 7; } }",
                "select(1) over when readch incoming: int item -> { return item; } end",
                "select<int>(1) over when readch incoming: int item -> { return item; } end"
        };
        for (String expression : canonical) {
            // Parser-only positive control: source capability resolution and
            // Future ownership/consumption are separate checker/runtime gates.
            assertDoesNotThrow(() -> Parser.parse(program(expression)), expression);
            var error = assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(program("nb " + expression)), expression);
            assertTrue(error.getMessage().contains("'nb select' is not a static value form"),
                    error.getMessage());
        }
    }

    @Test
    void ordinaryStaticValueSelectStillRejectsNb() {
        String expression = "select { default: -> 7 }";
        assertDoesNotThrow(() -> Parser.parse(program(expression)));
        var error = assertThrows(IllegalArgumentException.class,
                () -> Parser.parse(program("nb " + expression)));
        assertTrue(error.getMessage().contains("already returns a Future"), error.getMessage());
    }
}
