package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Differential check of the actual strict front end against a separate width oracle.
 * Covers direct fixed-arity calls, concrete callers and known numeric witnesses only.
 */
final class GenericChannelWidthDifferentialTest {
    private static final String[] WIDTHS = {"i8", "int"};

    private static String width(int bits, int position) {
        return WIDTHS[(bits >>> position) & 1];
    }

    private static void check(String source, boolean expected, String context) {
        if (expected) {
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source), context);
        } else {
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source), context);
            assertTrue(ex.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    () -> context + ": unrelated diagnostic: " + ex.getMessage());
        }
    }

    @Test void explicitTwoSlotFourArgumentMatrix() {
        int accepted = 0, rejected = 0;
        for (int bits = 0; bits < 64; bits++) {
            String t = width(bits, 0), u = width(bits, 1);
            String a = width(bits, 2), b = width(bits, 3);
            String c = width(bits, 4), d = width(bits, 5);
            // Independent specification: every source witness equals its declared slot.
            boolean expected = t.equals(a) && t.equals(c) && u.equals(b) && u.equals(d);
            String source = """
                fnc choose<T, U>(Channel<T> a, Channel<U> b, Channel<T> c, Channel<U> d): Channel<T> {
                    return a;
                }
                fnc compute(): int {
                    val a = Channel.new<%s>(1);
                    val b = Channel.new<%s>(1);
                    val c = Channel.new<%s>(1);
                    val d = Channel.new<%s>(1);
                    val output = choose<%s, %s>(a, b, c, d);
                    return 42;
                }
                """.formatted(a, b, c, d, t, u);
            check(source, expected, "explicit matrix bits=" + bits);
            if (expected) accepted++; else rejected++;
        }
        assertEquals(4, accepted);
        assertEquals(60, rejected);
        System.out.println("CHANNEL_EXPLICIT_DIFFERENTIAL cases=64 accepted=4 rejected=60");
    }

    @Test void inferredSlotThreeArgumentMatrix() {
        int accepted = 0, rejected = 0;
        for (int bits = 0; bits < 8; bits++) {
            String a = width(bits, 0), b = width(bits, 1), c = width(bits, 2);
            boolean expected = a.equals(b) && b.equals(c);
            String source = """
                fnc choose<T>(Channel<T> a, Channel<T> b, Channel<T> c, T seed): Channel<T> {
                    return a;
                }
                fnc compute(): int {
                    val a = Channel.new<%s>(1);
                    val b = Channel.new<%s>(1);
                    val c = Channel.new<%s>(1);
                    val output = choose(a, b, c, 42);
                    return 42;
                }
                """.formatted(a, b, c);
            check(source, expected, "inferred matrix bits=" + bits);
            if (expected) accepted++; else rejected++;
        }
        assertEquals(2, accepted);
        assertEquals(6, rejected);
        System.out.println("CHANNEL_INFERRED_DIFFERENTIAL cases=8 accepted=2 rejected=6");
    }
}
