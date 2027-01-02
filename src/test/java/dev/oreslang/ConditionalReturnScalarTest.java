package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalReturnScalarTest {
    private static long run(String source) {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            return context.eval("ores", source).asLong();
        }
    }

    @Test void signedMinimumSelectorsMatchOrdinaryDecimalLiterals() {
        for (String marker : new String[]{"^?=", "return?="}) {
            for (String literal : new String[]{"-9_223_372_036_854_775_808", "-9223372036854775808"}) {
                assertEquals(Long.MIN_VALUE, run("pub fnc main(): int { " + marker + literal
                        + " -9223372036854775808; return 1; }"));
            }
            for (String literal : new String[]{"09223372036854775808", "-09223372036854775809",
                    "-0__9223372036854775808", "-09223372036854775808_"}) {
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                        "pub fnc main(): int { " + marker + literal + " 42; return 1; }"));
            }
        }
    }

    @Test void implicitIntegerAliases() {
        for (String marker : new String[]{"^?", "return?"}) {
            assertEquals(-42, run("pub fnc main(): int { "+marker+" 0; "+marker+" -42; return 1; }"));
        }
    }

    @Test void implicitBooleanAliases() {
        for (String marker : new String[]{"^?", "return?"}) {
            assertEquals(42, run("fnc choose(): bool { "+marker+" false; "+marker+" true; return false; } "
                    +"pub fnc main(): int { if choose() then return 42; fi return 1; }"));
        }
    }

    @Test void implicitNegatedIntegerExpressions() {
        for (String marker : new String[]{"^?", "return?"}) {
            String prefix = "// oreslang:checked-i64-v1\npub fnc main(): int { " + marker + " ";
            assertEquals(-2, run(prefix + "-Integer.div_trunc(7, 3); return 17; }"));
            assertEquals(17, run(prefix + "-Integer.div_trunc(1, 3); return 17; }"));
            assertEquals(42, run(prefix + "-(-(40 + 2)); return 17; }"));
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(prefix + "-true; return 17; }"));
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(prefix + "-x; return 17; }"));
            assertThrows(RuntimeException.class, () -> run(prefix + "-(1.5 + 2.5); return 17; }"));
        }
    }

    @Test void implicitDivisionUsesCheckedIntegerSemantics() {
        String checked = "// oreslang:checked-i64-v1\n";
        for (String marker : new String[]{"^?", "return?"}) {
            String prefix = "pub fnc main(): int { " + marker + " ";
            String divide = prefix + "-Integer.div_trunc(7, 3); return 9; }";
            assertEquals(-2, run(checked + divide));
            assertEquals(9, run(checked + prefix + "Integer.div_trunc(1, 3); return 9; }"));
            assertEquals(42, run(checked + prefix + "false ? Integer.div_trunc(1, 0) : 42; return 1; }"));
            assertEquals(42, run(checked + prefix + "42; " + marker + " Integer.div_trunc(1, 0); return 1; }"));
            assertThrows(RuntimeException.class, () -> run(prefix + "7 / 3; return 9; }"));
            assertThrows(RuntimeException.class, () -> run(checked + prefix + "7 / 3; return 9; }"));
            assertThrows(RuntimeException.class, () -> run(checked + prefix + "1.5 / 2; return 1; }"));
        }
    }

    @Test void implicitCheckedOperatorOperands() {
        for (String marker : new String[]{"^?", "return?"}) {
            assertEquals(42, run("fnc candidate(int x): int { return x+1; } pub fnc main(): int { "
                    + marker + " candidate(-1)+0; " + marker + " candidate(41)+0; return 1; }"));
            assertEquals(42, run("fnc choose(int x): bool { " + marker + " x eq 42; return false; } "
                    + "pub fnc main(): int { if choose(42) then return 42; fi return 1; }"));
            assertEquals(42, run("fnc choose(int x): bool { " + marker + " x eq 42; return true; } "
                    + "pub fnc main(): int { if choose(0) then return 42; fi return 1; }"));
            assertThrows(RuntimeException.class, () -> run("pub fnc main(): int { "
                    + marker + " 1.5+2.5; return 42; }"));
            assertThrows(RuntimeException.class, () -> run("pub fnc main(): int { "
                    + marker + " 1 eq 1; return 42; }"));
        }
    }

    @Test void explicitSelectorsAndFallthrough() {
        for (String marker : new String[]{"^?=", "return?="}) {
            assertEquals(0, run("pub fnc main(): int { "+marker+"0 42; "+marker+"0 0; return 1; }"));
            assertEquals(42, run("fnc candidate(): int { return 42; } pub fnc main(): int { "
                    +marker+"[1,42] 7; "+marker+"[1,42] candidate(); return 1; }"));
            assertEquals(42, run("fnc choose(): bool { "+marker+"false false; return true; } "
                    +"pub fnc main(): int { if choose() then return 1; fi return 42; }"));
        }
    }

    @Test void explicitOperandEvaluatedOnceAndContinuationIsLazy() {
        for (String marker : new String[]{"^?=", "return?="}) {
            String source = """
                    fnc candidate(int n): int {
                        stdio.stdout.write(n);
                        stdio.stdout.write(":");
                        return n;
                    }
                    fnc chosen(): int {
                        %s[1,42] candidate(7);
                        %s[1,42] candidate(42);
                        %s[1,42] candidate(99);
                        return 1;
                    }
                    pub fnc main(): void {
                        stdio.stdout.write(chosen());
                        return;
                    }
                    """.formatted(marker, marker, marker);
            var typed = TypeChecker.check(Parser.parse(source));
            OwnershipChecker.check(typed);
            ReturnCleanupChecker.check(typed);
            var out = new ByteArrayOutputStream();
            try (Context context = Context.newBuilder("ores").allowAllAccess(false).out(out).build()) {
                context.eval("ores", source);
            }
            assertEquals("7:42:42", out.toString(StandardCharsets.UTF_8).trim());
        }
    }

    @Test void selectorBudgetAndTypedBoundary() {
        String labels = IntStream.range(0,64).mapToObj(Integer::toString).collect(Collectors.joining(","));
        for (String marker : new String[]{"^?=", "return?="}) {
            assertEquals(63, run("pub fnc main(): int { " + marker + "[" + labels + "] 63; return 1; }"));
            for (String invalid : new String[]{labels + ",64", labels + ",0"}) {
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "pub fnc main(): int { " + marker + "[" + invalid + "] 63; return 1; }"));
            }
            String checked = "// oreslang:checked-i64-v1\n"
                    + "fnc fault(): int { return Integer.rem(1,0); } ";
            assertEquals(42, run(checked + "pub fnc main(): int { " + marker + "42 42; return fault(); }"));
            var failure = assertThrows(org.graalvm.polyglot.PolyglotException.class,
                    () -> run(checked + "pub fnc main(): int { " + marker + "42 fault(); return 42; }"));
            assertTrue(failure.getMessage().contains("ORES_I64_DIVISION_BY_ZERO"), failure.getMessage());
        }
    }

    @Test void malformedAndUnsupportedMarkers() {
        for (String statement : new String[]{
                "^ ? 42;", "return ? 42;", "^? = 42 42;", "return? = 42 42;",
                "^?=[] 42;", "return?=[42,42] 42;", "^?=[1,true] 42;",
                "^?=[1,] 42;", "^?;", "^? \"yes\";", "^? candidate();",
                "val x = ^? 42;"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse("pub fnc main(): int { "+statement+" return 1; }"), statement);
        }
    }

    @Test void checkedTypeAndReturnBoundaries() {
        for (String statement : new String[]{"^? true;", "^?=[true] 42;", "return?=42 false;"}) {
            assertThrows(RuntimeException.class,
                    () -> run("pub fnc main(): int { "+statement+" return 1; }"), statement);
        }
    }
}
