package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code double} is the spec's name for binary64; {@code float} is the same type here. */
final class DoubleTypeNameTest {
    private static int run(String source) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "double.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asInt();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "pub fnc main(): int { val double x = 7.0; val double y = x / 2.0; if y eq 3.5 then return 42; fi return 1; }",
        "fnc half(double x): double { return x / 2.0; } "
            + "pub fnc main(): int { if half(7.0) eq 3.5 then return 42; fi return 1; }",
        "fnc half(float x): double { return x / 2.0; } "
            + "pub fnc main(): int { val float y = half(7.0); if y eq 3.5 then return 42; fi return 1; }",
        "pub fnc main(): int { val Option<double> x = Some(3.5); "
            + "do match x over on Some(v) -> { if v eq 3.5 then return 42; fi return 1; } on None -> { return 2; } end return 3; }",
        // Still an ordinary name everywhere else.
        "fnc double(int x): int { return x * 2; } pub fnc main(): int { return double(21); }",
    })
    void doubleNamesBinary64(String source) throws Exception {
        assertEquals(42, run(source));
    }

    @Test
    void anIntIsNotADouble() {
        var error = assertThrows(PolyglotException.class,
                () -> run("pub fnc main(): int { val int n = 1; val double x = n; return 42; }"));
        assertTrue(error.getMessage().contains("INT") && error.getMessage().contains("FLOAT"), error::getMessage);
    }
}
