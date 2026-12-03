package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Return and generic equality boundaries must retain strict scalar identity. */
final class StrictAttoNumericReturnTest {

    @Test
    void declaredRecordParametersPreserveExactMemberWidth() {
        for (String type : new String[]{"int", "i32", "i64", "f32", "f64"}) {
            String source = "pub fnc read(record {x: " + type + "} value): "
                    + type + " { return value.x; }";
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source), source);
        }
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc sum(record {x: int} a, record {x: int} b): int {
                    return a.x + b.x;
                }
                """));
    }

    @Test
    void recordMemberProvenanceCannotLaunderDifferentWidths() {
        for (String[] pair : new String[][]{
                {"i32", "i64"}, {"i64", "i32"}, {"f32", "f64"}, {"f64", "f32"}}) {
            rejects("pub fnc bad(record {x: " + pair[0] + "} value): "
                    + pair[1] + " { return value.x; }",
                    "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        }
    }

    @Test
    void nestedDeclaredRecordsRetainMemberWidth() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc read(record {inner: record {x: i32}} value): i32 {
                    return value.inner.x;
                }
                """));
        rejects("""
                pub fnc bad(record {inner: record {x: i32}} value): i64 {
                    return value.inner.x;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    private static void rejects(String source, String code) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(failure.getMessage().contains(code), failure::getMessage);
    }

    @Test
    void rejectsImplicitNarrowingOrWideningOfReturnedInteger() {
        rejects("""
                pub fnc bad(i64 source): i32 {
                  return source;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        rejects("""
                pub fnc bad(i32 source): i64 {
                  return source;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(i32 source): i32 {
                  return source;
                }
                """));
    }

    @Test
    void rejectsDifferentFloatReturnPrecision() {
        rejects("""
                pub fnc bad(f64 source): f32 {
                  return source;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(f32 source): f32 {
                  return source;
                }
                """));
    }

    @Test
    void allowsLiteralSpecializationInTypedReturnAndRejectsOverflow() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                pub fnc good(): i8 { return 127; }
                """));
        rejects("""
                pub fnc bad(): i8 { return 128; }
                """, "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
    }

    @Test
    void legacyReturnWideningRemainsAvailableOnlyOutsideStrictProfile() {
        String source = """
                pub fnc f(i64 value): i32 { return value; }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        rejects(source, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test
    void genericEqualityNeedsMonomorphizationOrStaticallyProvenContract() {
        rejects("""
                pub fnc compare<T>(T left, T right): bool {
                  return left eq right;
                }
                """, "ATTO_STRICT_UNRESOLVED_EQUALITY_TYPE");
    }

    @Test
    void lexicalMethodCannotBorrowSameNamedFreeFunctionWidth() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc width(): int { return 7; }
                fnc good(): int { return width(); }
                """));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto("""
                        fnc width(): int { return 7; }
                        define class Box as
                          pub width(): i8 { return 7; }
                          pub bad(): int { return width(); }
                        end
                        """));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH")
                || failure.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                failure::getMessage);
    }

    @Test
    void typedLocalAliasPreservesReturnWidth() {
        rejects("""
                pub fnc bad(i32 value): i64 {
                  val i32 alias = value;
                  return alias;
                }
                """, "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }
}
