package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.AttoDoubleText;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** How a double prints, and int next to double: atto-spec decisions/2026-12-31-double-text-and-mixing.md. */
final class DoubleTextAndMixingTest {
    @TempDir Path temp;

    private static String resource(String name) throws Exception {
        try (var in = DoubleTextAndMixingTest.class.getResourceAsStream("/double-v1/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** What the program prints, then its result. */
    private static String run(String source) throws Exception {
        var out = new ByteArrayOutputStream();
        int result;
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            result = context.eval(Source.newBuilder(OresLanguage.ID, source, "double.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asInt();
        }
        return out.toString(StandardCharsets.UTF_8) + result;
    }

    @ParameterizedTest
    @CsvSource({
        "2.0, 2.0", "-2.5, -2.5", "0.1, 0.1", "0.30000000000000004, 0.30000000000000004", "0.0, 0.0", "-0.0, -0.0",
        "100.0, 100.0", "1234.5678, 1234.5678", "1e7, 10000000.0", "12345678.9, 12345678.9", "0.001, 0.001",
        "0.0001, 0.0001", "9.999999999999999e-5, 9.999999999999999e-5", "0.00010000000000000002, 0.00010000000000000002",
        "0.00001, 1.0e-5", "1.25e-7, 1.25e-7", "9999999999999998.0, 9999999999999998.0", "1e16, 1.0e16",
        "1.0000000000000002e16, 1.0000000000000002e16", "1.5e300, 1.5e300", "9007199254740993, 9007199254740992.0",
        "1.7976931348623157e308, 1.7976931348623157e308", "2.2250738585072014e-308, 2.2250738585072014e-308",
        // Java writes these with two digits although one is enough.
        "4.9e-324, 5.0e-324", "2e23, 2.0e23", "9.5367431640625e-07, 9.5367431640625e-7",
        "Infinity, Infinity", "-Infinity, -Infinity", "NaN, NaN",
    })
    void text(double value, String expected) {
        assertEquals(expected, AttoDoubleText.of(value));
        if (value == value) assertEquals(expected.startsWith("-") ? expected.substring(1) : "-" + expected,
                AttoDoubleText.of(-value));
    }

    /** Every text reads back, and no text with one digit less does. */
    @Test
    void theTextIsTheShortestThatReadsBack() {
        var random = new Random(20270102);
        for (int i = 0; i < 200_000; i++) {
            // Few bits give short numbers, all bits give long ones, and the smallest have the fewest digits.
            long bits = switch (i % 4) {
                case 0 -> random.nextLong();
                case 1 -> random.nextLong() & 0xfff8_0000_0000_0000L;
                case 2 -> random.nextInt(5000);
                default -> Double.doubleToRawLongBits(random.nextInt(1000) / Math.pow(10, random.nextInt(30)));
            };
            double value = Math.abs(Double.longBitsToDouble(bits));
            if (!Double.isFinite(value) || value == 0) continue;
            String text = AttoDoubleText.of(value);
            assertEquals(value, Double.parseDouble(text), text);
            assertTrue(text.contains("."), text);
            String digits = text.replaceAll("e.*", "").replace(".", "").replaceAll("^0+|0+$", "");
            if (digits.length() > 1) {
                var exact = new java.math.BigDecimal(value);
                for (var mode : new java.math.RoundingMode[] {java.math.RoundingMode.DOWN, java.math.RoundingMode.UP}) {
                    var shorter = exact.round(new java.math.MathContext(digits.length() - 1, mode));
                    assertNotEquals(value, shorter.doubleValue(), () -> text + " could be " + shorter);
                }
            }
        }
    }

    /** The checks that Cranelift, LLVM and .NET run. */
    @Test
    void sharedValues() throws Exception {
        assertEquals("1.5\n2.0\n42", run(resource("values.atto")));
    }

    @Test
    void sharedActor() throws Exception {
        Path file = Files.writeString(temp.resolve("actor.atto"), resource("actor.atto"));
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, out);
        assertEquals("at -0.8\n1.6\nInfinity\nNaN\n2.0\n1.0e17\n1.0e-5\n", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void textInTemplates() throws Exception {
        assertEquals("half of 5 is 2.5\n42", run("pub fnc main(): int { val int n = 5; "
                + "stdio.println(`half of ${to_string(n)} is ${to_string(n / 2)}`); return 42; }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "val int n = 1; val double x = n; return 1;",
        "val double x = 1; return 1;",
        "val double x = 1.5; val int n = x + 1; return 1;",
        "let int n = 1; set n <- n + 1.5; return 1;",
        "return half(3);",
    })
    void nothingElseConverts(String body) {
        var error = assertThrows(PolyglotException.class,
                () -> run("fnc half(double x): int { return 1; } pub fnc main(): int { " + body + " }"));
        assertTrue(error.getMessage().contains("INT") && error.getMessage().contains("FLOAT"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "val int n = 7; val double x = n * 1.5; return 1;",
        "val double x = 1.5; if x > 0 && 2 != x then return 1; fi return 2;",
        "val i32 n = 7; val double x = n + 1.5 - n / 2; return 1;",
    })
    void strictModeKnowsTheResult(String body) {
        assertDoesNotThrow(() -> TypeChecker.checkTypesWithDiagnostics(
                Parser.parse("pub fnc main(): int { " + body + " }"), true));
    }
}
