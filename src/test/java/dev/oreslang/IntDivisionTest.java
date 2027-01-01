package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** int / int is a double: atto-spec decisions/2026-12-31-int-division.md. */
final class IntDivisionTest {
    private static int run(String source) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "division.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asInt();
        }
    }

    private static String when(String condition) {
        return "pub fnc main(): int { val int a = 7; val int b = 2; val int zero = 0; "
                + "if " + condition + " then return 42; fi return 1; }";
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "(a / b) eq 3.5",
        "(a / 7) eq 1.0",
        "(-a / b) eq -3.5",
        // Truncating would make this true without any type error.
        "!(4 > 9 / b)",
        "(1 / zero) > 1000000.0",
        "(-1 / zero) < -1000000.0",
        "!((zero / zero) < 1.0 || (zero / zero) >= 1.0)",
        "(true ? a / b : 1.0) eq 3.5",
        "Integer.div_trunc(-a, b) eq -3",
    })
    void intByIntIsADouble(String condition) throws Exception {
        assertEquals(42, run(when(condition)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "pub fnc main(): int { val int a = 4; val int n = a / 2; return n; }",
        "fnc half(int a): int { return a / 2; } pub fnc main(): int { return half(4); }",
        "fnc id(int a): int { return a; } pub fnc main(): int { val int a = 4; return id(a / 2); }",
    })
    void theResultIsNotAnInt(String source) {
        var error = assertThrows(PolyglotException.class, () -> run(source));
        assertTrue(error.getMessage().contains("FLOAT") && error.getMessage().contains("INT"), error::getMessage);
    }

    /** Open in the spec (S-71): unchanged until it is decided. */
    @ParameterizedTest
    @ValueSource(strings = {
        "fnc f(i32 a, i32 b): i32 { return a / b; } fnc g(int a, int b): float { return a / b; } "
            + "pub fnc main(): int { val i32 a = 7; val i32 b = 2; "
            + "if f(a, b) eq 3 && g(7, 2) eq 3.5 then return 42; fi return 1; }",
        "define class Box as let i32 n; constructor(i32 n) { self.n = n; } "
            + "pub half(i32 d): i32 { return self.n / d; } end "
            + "pub fnc main(): int { val Box b = new Box(7); val i32 two = 2; "
            + "if b.half(two) eq 3 then return 42; fi return 1; }",
        "fnc f(i32 a, i32 b): i32 { return a / b; } "
            + "pub fnc main(): int { val r = trap! f(1, 0); do match r over "
            + "on Ok(v) -> { return 1; } on Err(e) -> { return 42; } end return 2; }",
    })
    void sizedIntegersKeepWholeNumberDivision(String source) throws Exception {
        assertEquals(42, run(source));
    }
}
