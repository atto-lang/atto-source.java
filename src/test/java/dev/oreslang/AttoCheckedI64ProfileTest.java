package dev.oreslang;

import dev.oreslang.runtime.AttoCheckedI64Profile;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Exact-source guest tests shared with atto-source.js; not a Native Image receipt. */
final class AttoCheckedI64ProfileTest {
    private static final String HEADER = "// oreslang:checked-i64-v1\n";
    private static final String EXPECTED_CORPUS_SHA256 =
            "e56dfccea11757ff18fc72a81ba5d643380e69184ab309eedf45e1e7b940e133";
    private static final String FUNCTIONS = """
            fnc sum(int a,int b): int {return a+b;}
            fnc subtract(int a,int b): int {return a-b;}
            fnc multiply(int a,int b): int {return a*b;}
            fnc opposite(int a): int {return -a;}
            fnc remainder(int a,int b): int {return Integer.rem(a,b);}
            """;

    @Test
    void lineCommentsCannotHideDisplacedOrDuplicateSelectors() {
        for (String ending : List.of("\r", "\n", "\r\n")) {
            String note = "// ordinary comment" + ending;
            for (String unit : List.of("main.ores", "main.atto")) {
                assertThrows(IllegalArgumentException.class,
                        () -> AttoCheckedI64Profile.select(note + HEADER, unit));
                assertThrows(IllegalArgumentException.class,
                        () -> AttoCheckedI64Profile.select(HEADER + note + HEADER, unit));
                assertThrows(IllegalArgumentException.class,
                        () -> AttoCheckedI64Profile.select(note + "// oreslang:checked-i64-v2\n", unit));
                assertEquals(unit.endsWith(".atto"),
                        AttoCheckedI64Profile.select(note + "/* " + HEADER + " */", unit));
            }
        }
    }

    @Test
    void templateTextIsInertButInterpolationCommentsAreChecked() {
        String marker = "// oreslang:checked-i64-v2";
        for (String literal : List.of("`" + marker + "`", "@|" + marker + "|",
                "@@tag|" + marker + "tag|", "`${`" + marker + "`}`", "`${\"" + marker + "\"}`")) {
            assertFalse(AttoCheckedI64Profile.select(literal, "main.ores"));
            assertTrue(AttoCheckedI64Profile.select(literal, "main.atto"));
            assertTrue(AttoCheckedI64Profile.select(HEADER + literal, "main.ores"));
        }
        String hole = "${" + marker + "\n42}";
        for (String invalid : List.of("`" + hole + "`", "@|" + hole + "|",
                "@@tag|" + hole + "tag|", "`${`" + hole + "`}`")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> AttoCheckedI64Profile.select(invalid));
            assertTrue(error.getMessage().contains("checked-i64-v1"));
        }
    }

    private record Case(String id, String kind, String expression, String expected) { }

    private static List<Case> cases() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of(
                "contracts/checked-i64-java-js-v1/cases.tsv"));
        assertTrue(bytes.length > 0 && bytes.length <= 16384, "bounded corpus");
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertEquals(EXPECTED_CORPUS_SHA256, sha, "exact shared Java/JS corpus SHA-256");
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertFalse(text.contains("\r"));
        assertTrue(text.endsWith("\n"));
        String[] lines = text.split("\n", -1);
        assertEquals(16, lines.length, "15 entries plus LF");
        assertEquals("", lines[15]);
        List<Case> cases = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int good = 0, overflows = 0, zero = 0;
        for (int i = 0; i < 15; i++) {
            String[] parts = lines[i].split("\\|", -1);
            assertEquals(4, parts.length, "invalid case columns " + i);
            assertTrue(parts[0].matches("[a-z]+(?:-[a-z]+)*"), "invalid ID");
            assertTrue(seen.add(parts[0]), "duplicate case");
            assertTrue(parts[2].matches("[A-Za-z0-9(),+\\- ]{1,160}"), "unsafe fixture expression");
            switch (parts[1]) {
                case "value" -> {
                    assertTrue(parts[3].matches("(?:0|-?[1-9][0-9]*)"));
                    good++;
                }
                case "overflow" -> {
                    assertEquals("ORES_I64_OVERFLOW", parts[3]);
                    overflows++;
                }
                case "zero" -> {
                    assertEquals("DIVISION_BY_ZERO", parts[3]);
                    zero++;
                }
                default -> fail("unknown case outcome");
            }
            cases.add(new Case(parts[0], parts[1], parts[2], parts[3]));
        }
        assertEquals(7, good);
        assertEquals(7, overflows);
        assertEquals(1, zero);
        return cases;
    }

    private static String guest(String expression, boolean checked) {
        return (checked ? HEADER : "") + FUNCTIONS
                + "pub fnc main(): int {return " + expression + ";}\n";
    }

    @TestFactory
    Stream<DynamicTest> realCheckedGraalGuestsMatchPinnedJavaJsCases() throws Exception {
        return cases().stream().map(c -> DynamicTest.dynamicTest(c.id(), () -> {
            try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                String source = guest(c.expression(), true);
                if (c.kind().equals("value")) {
                    Value value = context.eval("ores", source);
                    assertTrue(value.fitsInLong(), "expected typed i64 guest result");
                    assertEquals(Long.parseLong(c.expected()), value.asLong(), c.id());
                } else {
                    PolyglotException failure = assertThrows(PolyglotException.class,
                            () -> context.eval("ores", source), c.id());
                    if (c.kind().equals("overflow")) {
                        assertTrue(failure.getMessage().contains("ORES_I64_OVERFLOW"),
                                () -> c.id() + ": missing overflow classification: "
                                        + failure.getMessage());
                    } else {
                        assertTrue(failure.getMessage().contains("ORES_I64_DIVISION_BY_ZERO"),
                                () -> "zero denominator incorrectly classified: "
                                        + failure.getMessage());
                    }
                }
            }
        }));
    }

    @Test
    void unmarkedLegacyGuestRetainsObservedWrappingBehavior() {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Value result = context.eval("ores",
                    guest("sum(9223372036854775807,1)", false));
            assertEquals(Long.MIN_VALUE, result.asLong(),
                    "legacy wrapping remains separate from explicit checked profile");
        }
    }

    @Test
    void canonicalAttoSourceDefaultsToCheckedI64AndLegacyOresStillWraps() throws Exception {
        String overflow = guest("sum(9223372036854775807,1)", false);
        String safe = guest("sum(40,2)", false);
        assertTrue(AttoCheckedI64Profile.select(safe, "/project/main.atto"));
        assertFalse(AttoCheckedI64Profile.select(safe, "/project/main.ores"));
        assertFalse(AttoCheckedI64Profile.select(safe, "/project/main.atto/other.ores"));
        assertFalse(AttoCheckedI64Profile.select(safe, "main.ATTO"));
        assertTrue(AttoCheckedI64Profile.select(HEADER + safe, "main.ores"));

        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source canonical = Source.newBuilder("ores", overflow, "checked-default.atto").build();
            PolyglotException failure = assertThrows(PolyglotException.class,
                    () -> context.eval(canonical));
            assertTrue(failure.getMessage().contains("ORES_I64_OVERFLOW"),
                    () -> "canonical .atto must not silently wrap: " + failure.getMessage());
        }
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source canonical = Source.newBuilder("ores", safe, "checked-safe.atto").build();
            assertEquals(42L, context.eval(canonical).asLong());
        }
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source historical = Source.newBuilder("ores", overflow, "legacy-wrapping.ores").build();
            assertEquals(Long.MIN_VALUE, context.eval(historical).asLong(),
                    "legacy .ores remains wrapping without an explicit checked directive");
        }
    }

    @Test
    void canonicalIntQuotientTruncatesAndExplicitFloatDivisionRemainsIeee() throws Exception {
        String signed = """
                fnc quotient(int numerator, int denominator): int {
                    return Integer.div_trunc(numerator, denominator);
                }
                pub fnc main(): int { return quotient(-5, 2); }
                """;
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source source = Source.newBuilder("ores", signed, "integer-division.atto").build();
            assertEquals(-2L, context.eval(source).asLong());
        }
        String floating = """
                fnc quotient(float numerator, float denominator): float {
                    return numerator / denominator;
                }
                pub fnc main(): float { return quotient(5.0, 2.0); }
                """;
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source source = Source.newBuilder("ores", floating, "float-division.atto").build();
            assertEquals(2.5d, context.eval(source).asDouble(), 0.0d);
        }
        // Legacy .ores without a checked selector retains its historical quotient.
        String legacy = """
                fnc quotient(int numerator, int denominator): float {
                    return numerator / denominator;
                }
                pub fnc main(): float { return quotient(5, 2); }
                """;
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source source = Source.newBuilder("ores", legacy, "legacy-division.ores").build();
            assertEquals(2.5d, context.eval(source).asDouble(), 0.0d);
        }
        String overflowText = """
                fnc quotient_after_increment(int numerator, int denominator): int {
                    return Integer.div_trunc(numerator + 1, denominator);
                }
                pub fnc main(): int {
                    return quotient_after_increment(9223372036854775807, 0);
                }
                """;
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source source = Source.newBuilder("ores", overflowText, "overflow-before-division.atto").build();
            PolyglotException failure = assertThrows(PolyglotException.class, () -> context.eval(source));
            assertTrue(failure.getMessage().contains("ORES_I64_OVERFLOW"), failure::getMessage);
            assertFalse(failure.getMessage().contains("ORES_I64_DIVISION_BY_ZERO"), failure::getMessage);
        }
    }

    private static String boundaryLiteral(long v) {
        return v == Long.MIN_VALUE ? "(-9223372036854775807 - 1)" : Long.toString(v);
    }

    @TestFactory
    Stream<DynamicTest> canonicalSignedDivisionMatchesIndependentBigIntegerOracle() {
        long[] points = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -2, -1, 0, 1, 2,
                Long.MAX_VALUE - 1, Long.MAX_VALUE};
        List<DynamicTest> cases = new ArrayList<>();
        int ok = 0, zero = 0, overflow = 0;
        for (long a : points) for (long b : points) {
            java.math.BigInteger expected = b == 0 ? null
                    : java.math.BigInteger.valueOf(a).divide(java.math.BigInteger.valueOf(b));
            String diagnostic = b == 0 ? "ORES_I64_DIVISION_BY_ZERO"
                    : expected.bitLength() > 63 ? "ORES_I64_OVERFLOW" : null;
            if (diagnostic == null) ok++;
            else if (b == 0) zero++;
            else overflow++;
            String id = a + " / " + b;
            String guest = "fnc calculate(int a,int b):int {return Integer.div_trunc(a, b);}\n"
                    + "pub fnc main():int {return calculate(" + boundaryLiteral(a)
                    + "," + boundaryLiteral(b) + ");}\n";
            cases.add(DynamicTest.dynamicTest(id, () -> {
                Source source = Source.newBuilder("ores", guest, "division-boundary.atto").build();
                try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                    if (diagnostic == null) {
                        assertEquals(expected.longValueExact(), context.eval(source).asLong(), id);
                    } else {
                        PolyglotException failure = assertThrows(PolyglotException.class,
                                () -> context.eval(source), id);
                        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
                        String other = b == 0 ? "ORES_I64_OVERFLOW" : "ORES_I64_DIVISION_BY_ZERO";
                        assertFalse(failure.getMessage().contains(other), failure::getMessage);
                    }
                }
            }));
        }
        assertEquals(71, ok);
        assertEquals(9, zero);
        assertEquals(1, overflow);
        assertEquals(81, cases.size());
        return cases.stream();
    }

    private static String i64BoundaryLiteral(long n) {
        return n == Long.MIN_VALUE ? "(-9223372036854775807 - 1)" : Long.toString(n);
    }

    @TestFactory
    Stream<DynamicTest> canonicalAttoBoundaryMatrixMatchesSharedArithmeticOracle() {
        long[] points = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -2, -1, 0, 1, 2,
                Long.MAX_VALUE - 1, Long.MAX_VALUE};
        List<DynamicTest> tests = new ArrayList<>();
        int success = 0, overflow = 0;
        // Signed division has its own independent boundary matrix above.
        // This matrix isolates checked addition, subtraction and multiplication.
        for (String op : List.of("+", "-", "*")) {
            for (long a : points) {
                for (long b : points) {
                    java.math.BigInteger lhs = java.math.BigInteger.valueOf(a);
                    java.math.BigInteger rhs = java.math.BigInteger.valueOf(b);
                    java.math.BigInteger exact = switch (op) {
                        case "+" -> lhs.add(rhs);
                        case "-" -> lhs.subtract(rhs);
                        case "*" -> lhs.multiply(rhs);
                        default -> throw new AssertionError(op);
                    };
                    boolean fits = exact.compareTo(java.math.BigInteger.valueOf(Long.MIN_VALUE)) >= 0
                            && exact.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) <= 0;
                    if (fits) success++; else overflow++;
                    String text = "fnc calculate(int a, int b): int { return a " + op + " b; }\n"
                            + "pub fnc main(): int { return calculate(" + i64BoundaryLiteral(a)
                            + ", " + i64BoundaryLiteral(b) + "); }\n";
                    String id = a + " " + op + " " + b;
                    tests.add(DynamicTest.dynamicTest(id, () -> {
                        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                            Source source = Source.newBuilder("ores", text, "boundary.atto").build();
                            if (fits) {
                                Value value = context.eval(source);
                                assertTrue(value.fitsInLong(), id);
                                assertEquals(exact.longValueExact(), value.asLong(), id);
                            } else {
                                PolyglotException error = assertThrows(PolyglotException.class,
                                        () -> context.eval(source), id);
                                assertTrue(error.getMessage().contains("ORES_I64_OVERFLOW"), id);
                            }
                        }
                    }));
                }
            }
        }
        assertEquals(243, tests.size());
        assertEquals(169, success);
        assertEquals(74, overflow);
        return tests.stream();
    }

    @Test
    void canonicalAttoIntermediateOverflowCannotBeCancelled() throws Exception {
        String text = "fnc calculate(int a, int b): int { return (a + b) - b; }\n"
                + "pub fnc main(): int { return calculate(9223372036854775807, 1); }\n";
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source source = Source.newBuilder("ores", text, "intermediate.atto").build();
            PolyglotException error = assertThrows(PolyglotException.class, () -> context.eval(source));
            assertTrue(error.getMessage().contains("ORES_I64_OVERFLOW"));
        }
    }

    @Test
    void canonicalAttoImportGraphFailsClosedBeforeGuestEvaluation() throws Exception {
        String source = "import * as imported from \"./unchecked\";\n"
                + FUNCTIONS + "pub fnc main(): int {return 42;}\n";
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source canonical = Source.newBuilder("ores", source, "import-guard.atto").build();
            PolyglotException failure = assertThrows(PolyglotException.class,
                    () -> context.eval(canonical));
            assertTrue(failure.getMessage().contains("ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED"),
                    () -> "canonical checked importer must not mix unchecked units: "
                            + failure.getMessage());
        }
    }

    @Test
    void malformedDisplacedAndDuplicateSelectorsFailClosed() {
        String body = FUNCTIONS + "pub fnc main(): int {return 42;}\n";
        for (String invalid : List.of(
                " " + HEADER + body,
                "\n" + HEADER + body,
                "//oreslang:checked-i64-v1\n" + body,
                "//  oreslang:checked-i64-v1\n" + body,
                "// oreslang:checked-i64-v2\n" + body,
                "// oreslang:checked-i64-v1 trailing\n" + body,
                HEADER + HEADER + body,
                HEADER + body + HEADER)) {
            IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                    () -> AttoCheckedI64Profile.select(invalid));
            assertTrue(rejected.getMessage().contains("checked-i64-v1"));
        }
        assertTrue(AttoCheckedI64Profile.select(HEADER + body));
        assertFalse(AttoCheckedI64Profile.select(body));
        assertFalse(AttoCheckedI64Profile.select(
                "/* outer /* // oreslang:checked-i64-v2 */ nested */\n" + body));
        assertTrue(AttoCheckedI64Profile.select(
                HEADER + "/* outer /* // oreslang:checked-i64-v2 */ nested */\n" + body));
        assertTrue(AttoCheckedI64Profile.select(
                HEADER + "fnc text(): String {return \"// oreslang:checked-i64-v2\";}\n"));
    }

    @Test
    void checkedCallerCannotSilentlyExecuteAnUncheckedImportedUnit() {
        // Java's per-code-unit evaluator profile must not be mistaken for a
        // transitive module-graph guarantee before the linker checks imports.
        String source = HEADER + "import * as imported from \"./unchecked\";\n"
                + FUNCTIONS + "pub fnc main(): int {return 42;}\n";
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            PolyglotException failure = assertThrows(PolyglotException.class,
                    () -> context.eval("ores", source));
            assertTrue(failure.getMessage().contains("ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED"),
                    () -> "no mixed-profile import graph admitted: " + failure.getMessage());
        }
    }

    @Test
    void runtimeRejectsSpoofedProfileBeforeGuestEvaluation() {
        String source = HEADER + HEADER + FUNCTIONS
                + "pub fnc main(): int {return 42;}\n";
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            PolyglotException failure = assertThrows(PolyglotException.class,
                    () -> context.eval("ores", source));
            assertTrue(failure.getMessage().contains("checked-i64-v1"));
        }
    }

    @TestFactory
    Stream<DynamicTest> canonicalAttoCheckedAddPreservesParenthesizedEvaluation() {
        long[][] triples = {
                {Long.MAX_VALUE, 1, -1}, {-1, 1, Long.MAX_VALUE},
                {Long.MIN_VALUE, -1, 1}, {1, -1, Long.MIN_VALUE},
                {Long.MAX_VALUE, 0, 1}, {Long.MIN_VALUE, 0, -1},
                {Long.MAX_VALUE, Long.MAX_VALUE, Long.MIN_VALUE},
                {Long.MIN_VALUE, Long.MIN_VALUE, Long.MAX_VALUE},
                {Long.MAX_VALUE, -Long.MAX_VALUE, 42},
                {Long.MIN_VALUE, Long.MAX_VALUE, 1}, {40, 1, 1}, {0, 0, 0}
        };
        List<DynamicTest> tests = new ArrayList<>();
        int values = 0, intermediate = 0, last = 0;
        for (long[] t : triples) {
            long a = t[0], b = t[1], c = t[2];
            var x = java.math.BigInteger.valueOf(a);
            var y = java.math.BigInteger.valueOf(b);
            var z = java.math.BigInteger.valueOf(c);
            var total = x.add(y).add(z);
            for (boolean right : new boolean[]{false, true}) {
                var middle = right ? y.add(z) : x.add(y);
                boolean midTrap = middle.bitLength() > 63;
                boolean finalTrap = total.bitLength() > 63;
                boolean trap = midTrap || finalTrap;
                if (midTrap) intermediate++; else if (finalTrap) last++; else values++;
                String expr = right ? "a+(b+c)" : "(a+b)+c";
                String code = "fnc sum3(int a,int b,int c): int { return " + expr + "; }\n"
                        + "pub fnc main(): int { return sum3(" + boundaryLiteral(a)
                        + "," + boundaryLiteral(b) + "," + boundaryLiteral(c) + "); }\n";
                String id = a + "," + b + "," + c + ":" + expr;
                tests.add(DynamicTest.dynamicTest(id, () -> {
                    try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
                        Source source = Source.newBuilder("ores", code, "checked-add-order.atto").build();
                        if (trap) {
                            PolyglotException error = assertThrows(PolyglotException.class,
                                    () -> context.eval(source), id);
                            assertTrue(error.getMessage().contains("ORES_I64_OVERFLOW"), error::getMessage);
                        } else {
                            Value value = context.eval(source);
                            assertTrue(value.fitsInLong(), id);
                            assertEquals(total.longValueExact(), value.asLong(), id);
                        }
                    }
                }));
            }
        }
        assertEquals(24, tests.size());
        assertEquals(12, values);
        assertEquals(7, intermediate);
        assertEquals(5, last);
        return tests.stream();
    }
}
