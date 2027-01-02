package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Strict numeric equality must not be laundered through permissive legacy
 * assignment or invocation typing. Compile-negative only; native guest proof
 * is a separate gate.
 */
final class StrictAttoNumericFlowTest {

    private static void rejects(String code, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(code));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test
    void rejectsCrossWidthSourceInTypedLocalBeforeEquality() {
        rejects("""
                pub fnc bad(i64 source): bool {
                  val i32 narrower = source;
                  return narrower eq narrower;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(i32 source): bool {
                  val i32 copy = source;
                  return copy eq source;
                }
                """));
    }

    @Test
    void rejectsCrossWidthDirectCallArgumentEvenWhenReturnSeemsExact() {
        rejects("""
                pub fnc consume(i32 value): i32 { return value; }
                pub fnc bad(i64 source): bool {
                  return consume(source) eq consume(source);
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc consume(i32 value): i32 { return value; }
                pub fnc good(i32 source): bool {
                  return consume(source) eq consume(source);
                }
                """));
    }

    @Test
    void rejectsReassignmentAcrossErasedNumericWidths() {
        rejects("""
                pub fnc bad(i64 source): bool {
                  let i32 target = 7;
                  set target <- source;
                  return target eq target;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test
    void boundsSignedAndUnsignedIntegerLiteralsBeforeAdmission() {
        rejects("""
                pub fnc bad(): bool {
                  val i8 value = 128;
                  return value eq value;
                }
                """, "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
        rejects("""
                pub fnc bad(): bool {
                  val u8 value = 256;
                  return value eq value;
                }
                """, "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(): bool {
                  val u8 value = 255;
                  return value eq value;
                }
                """));
    }

    @Test
    void floatingLiteralsAllowIeeeRoundingButRejectOverflow() {
        // Untyped 0.1 becomes the nearest representable f32; it is not
        // required to be exactly representable as a binary float.
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(): bool {
                  val f32 value = 0.1;
                  return value eq value;
                }
                """));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(): bool {
                  val f32 value = 0.5;
                  return value eq value;
                }
                """));
        rejects("""
                pub fnc bad(): bool {
                  val f32 value = 1.0e40;
                  return value eq value;
                }
                """, "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
    }

    @Test
    void legacyFlowsRemainUnchangedWhileStrictRejectsImplicitNarrowing() {
        String source = """
                pub fnc legacy(i64 source): bool {
                  val i32 target = source;
                  return target == target;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        rejects(source.replace("==", "eq"), "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test
    void signedLiteralSpecializationWorksInLocalsReturnsAndCalls() {
        for (String[] pair : new String[][] {
                {"i8", "-128"}, {"i16", "-32768"},
                {"i32", "-2147483648"}, {"i64", "-1"},
                {"i32", "-1"}, {"u8", "-0"}}) {
            String type = pair[0], value = pair[1];
            String source = "pub fnc identity(" + type + " x): " + type
                    + " { return x; } pub fnc local(): " + type
                    + " { const " + type + " x = " + value
                    + "; return x; } pub fnc direct(): " + type
                    + " { return " + value + "; } pub fnc call(): " + type
                    + " { return identity(" + value + "); }";
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source), source);
        }
    }

    @Test
    void negativeLiteralRangeErrorsAreConsistentAtAllThreeFlowBoundaries() {
        for (String[] pair : new String[][] {
                {"i8", "-129"}, {"i16", "-32769"}, {"i32", "-2147483649"},
                {"u8", "-1"}, {"u16", "-1"}, {"u32", "-1"},
                {"u64", "-1"}, {"uint", "-1"}}) {
            String type = pair[0], value = pair[1];
            for (String source : new String[] {
                    "pub fnc bad(): " + type + " { const " + type + " x = " + value + "; return x; }",
                    "pub fnc bad(): " + type + " { return " + value + "; }",
                    "pub fnc identity(" + type + " x): " + type + " { return x; } pub fnc bad(): " + type
                            + " { return identity(" + value + "); }"}) {
                rejects(source, "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
            }
        }
    }

    @Test
    void signedLiteralRuleDoesNotCoerceTypedExpressionsOrMixedEquality() {
        rejects("pub fnc bad(int value): i32 { return -value; }",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        rejects("pub fnc bad(): i32 { return -(1 + 2); }",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        rejects("pub fnc bad(i32 value): bool { return value eq -1; }",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

}
