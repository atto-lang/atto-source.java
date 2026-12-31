package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code Integer.div_trunc(a, b)}: whole-number division that truncates toward
 * zero and returns an int (atto-spec decisions/2026-12-31-int-division.md).
 */
final class IntegerDivTruncGuestTest {
    private static long run(String source, String name) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, name)
                    .mimeType(OresLanguage.MIME_TYPE).build()).asLong();
        }
    }

    private static String literal(long value) {
        return value == Long.MIN_VALUE ? "(-9223372036854775807 - 1)" : Long.toString(value);
    }

    @Test
    void quotientsMatchExactArithmeticInBothSourceProfiles() throws Exception {
        long[] edges = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -9007199254740993L, -7, -2, -1, 0, 1, 2, 3, 7,
                9007199254740993L, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        StringBuilder checks = new StringBuilder();
        int failure = 0;
        for (long a : edges) {
            for (long b : edges) {
                if (b == 0 || (a == Long.MIN_VALUE && b == -1)) continue;
                // BigInteger.divide truncates toward zero, independently of Java's long division.
                long expected = BigInteger.valueOf(a).divide(BigInteger.valueOf(b)).longValueExact();
                checks.append("if q(").append(literal(a)).append(", ").append(literal(b)).append(") != ")
                        .append(literal(expected)).append(" do return ").append(++failure).append("; fi\n");
            }
        }
        String source = "fnc q(int a, int b): int { return Integer.div_trunc(a, b); }\n"
                + "pub fnc main(): int {\n" + checks + "return 1000; }";
        assertEquals(1000L, run(source, "quotients.atto"));
        assertEquals(1000L, run(source, "quotients.ores"));
    }

    @Test
    void quotientAndRemainderRebuildTheDividend() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  for (let int a = -20; a <= 20; set a <- a + 1) do
                    for (let int b = -6; b <= 6; set b <- b + 1) do
                      if b != 0 && Integer.div_trunc(a, b) * b + Integer.rem(a, b) != a do return 1; fi
                    done
                  done
                  let int n = 12345;
                  let int digits = 0;
                  while n != 0 do
                    set n <- Integer.div_trunc(n, 10);
                    set digits <- digits + 1;
                  done
                  return digits == 5 ? 42 : 2;
                }
                """, "rebuild.atto"));
    }

    @Test
    void bothFailuresAreOrdinaryErrorsAGuestCanCatch() throws Exception {
        String guest = """
                fnc attempt(int a, int b): int {
                  try { return Integer.div_trunc(a, b); }
                  catch (e) {
                    if e is type DivisionByZeroError do return 70; fi
                    if e is type ArithmeticOverflowError do return 71; fi
                    return 72;
                  } finally {}
                }
                pub fnc main(): int {
                  if attempt(9, 0) != 70 do return 1; fi
                  if attempt(0, 0) != 70 do return 2; fi
                  if attempt(-9223372036854775807 - 1, -1) != 71 do return 3; fi
                  if attempt(-9223372036854775807, -1) != 9223372036854775807 do return 4; fi
                  return 42;
                }
                """;
        assertEquals(42L, run(guest, "failures.atto"));
        assertEquals(42L, run(guest, "failures.ores"));
    }

    @Test
    void onlyTwoIntsAreAccepted() {
        for (String call : new String[]{"Integer.div_trunc(5)", "Integer.div_trunc(5, 2, 1)",
                "Integer.div_trunc(5.0, 2)", "Integer.div_trunc(5, \"2\")", "Integer.div_trunc<int>(5, 2)"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck("pub fnc main(): int { return " + call + "; }"), call);
        }
    }

    @Test
    void aUserClassNamedIntegerWins() throws Exception {
        assertEquals(42L, run("""
                define class Integer as
                  pub div_trunc(int a, int b): int { return a + b; }
                end
                pub fnc main(): int { let Integer Integer = new Integer(); return Integer.div_trunc(40, 2); }
                """, "shadow.atto"));
    }
}
