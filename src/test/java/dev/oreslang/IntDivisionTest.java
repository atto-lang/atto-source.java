package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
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

    /** Sized integers follow the same rule: decisions/2026-12-31-sized-integer-division.md. */
    @ParameterizedTest
    @ValueSource(strings = {"i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "uint"})
    void sizedIntegersGiveADouble(String type) throws Exception {
        assertEquals(42, run(("fnc f(T a, T b): float { return a / b; } "
                + "pub fnc main(): int { val T zero = 0; if f(7, 2) eq 3.5 && f(1, zero) > 1000000.0 "
                + "&& !(f(zero, zero) eq f(zero, zero)) then return 42; fi return 1; }").replace("T ", type + " ")));
        var error = assertThrows(PolyglotException.class, () -> run(
                "pub fnc main(): int { val T a = 4; val T b = 2; val T n = a / b; return 1; }".replace("T ", type + " ")));
        assertTrue(error.getMessage().contains("FLOAT") && error.getMessage().contains("INT"), error::getMessage);
    }

    @Test
    void sizedFieldsGiveADouble() throws Exception {
        assertEquals(42, run("define class Box as let i32 n; constructor(i32 n) { self.n = n; } "
                + "pub half(i32 d): float { return self.n / d; } end "
                + "pub fnc main(): int { val Box b = new Box(7); val i32 two = 2; "
                + "if b.half(two) eq 3.5 then return 42; fi return 1; }"));
    }

    private static void strict(String source) {
        TypeChecker.checkTypesWithDiagnostics(Parser.parse(source), true);
    }

    /** Integer.div_trunc takes two values of any one integer type and returns that type: rule 4. */
    @ParameterizedTest
    @ValueSource(strings = {"i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "uint", "int"})
    void divTruncKeepsTheIntegerType(String type) throws Exception {
        String functions = ("fnc f(T a, T b): T { return Integer.div_trunc(a, b); } "
                + "fnc half(T a): T { return Integer.div_trunc(a, 2); } "
                + "fnc quotient(T a, T b): float { return a / b; } ")
                .replace("T ", type + " ").replace("): T", "): " + type);
        strict(functions + "pub fnc main(): int { return 1; }");
        assertEquals(42, run(functions + "pub fnc main(): int { "
                + "if f(7, 2) eq 3 && half(9) eq 4 && quotient(7, 2) eq 3.5 then return 42; fi return 1; }"));
        var error = assertThrows(IllegalArgumentException.class, () -> strict(
                "fnc f(T a, T b): float { return Integer.div_trunc(a, b); } pub fnc main(): int { return 1; }"
                        .replace("T ", type + " ")));
        assertTrue(error.getMessage().contains("FLOAT"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"i32 a, u8 b", "i32 a, int b", "u64 a, i64 b"})
    void divTruncRefusesTwoDifferentTypes(String parameters) {
        var error = assertThrows(PolyglotException.class, () -> run("fnc f(" + parameters
                + "): int { return Integer.div_trunc(a, b); } pub fnc main(): int { return 1; }"));
        assertTrue(error.getMessage().contains("two values of one integer type"), error::getMessage);
    }

    @Test
    void intAndI64AreOneType() throws Exception {
        assertEquals(42, run("fnc f(int a, i64 b): int { return Integer.div_trunc(a, b); } "
                + "pub fnc main(): int { return f(84, 2); }"));
    }
}
