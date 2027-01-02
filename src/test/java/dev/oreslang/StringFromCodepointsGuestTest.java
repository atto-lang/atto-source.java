package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code String.from_codepoints(borrow! Array<int>) -> Result<String, Error>}
 * (atto-spec language/string-scalar-snapshot-v1.md).
 */
final class StringFromCodepointsGuestTest {
    private static long run(String source) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "from-codepoints.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asLong();
        }
    }

    private static String refusal(String source) {
        return assertThrows(PolyglotException.class, () -> run(source)).getMessage();
    }

    @Test
    void textSurvivesARoundTripAndTheArrayStaysUsable() throws Exception {
        assertEquals(42L, run("""
                fnc same(String text): bool {
                  let points = text.codepoints();
                  let before = points.length;
                  match String.from_codepoints(borrow! points) over
                    on Ok(back) -> { return back eq text && points.length == before; }
                    on Err(reason) -> { return false; }
                  end
                }
                pub fnc main(): int {
                  if !same("") do return 1; fi
                  if !same("plain ascii") do return 2; fi
                  if !same("café 😀 漢字") do return 3; fi
                  if !same("a\\u0000b") do return 4; fi
                  return 42;
                }
                """));
    }

    @Test
    void laterChangesToTheArrayDoNotReachTheString() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let mut Array<int> points = [104, 105];
                  let first = String.from_codepoints(borrow! points).unwrap();
                  points.push(33);
                  let second = String.from_codepoints(borrow! points).unwrap();
                  return first eq "hi" && second eq "hi!" ? 42 : 1;
                }
                """));
    }

    @Test
    void anOrdinaryArgumentIsBorrowedToo() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let points = "ok".codepoints();
                  let text = String.from_codepoints(points).unwrap();
                  return points.length == 2 && text eq "ok" ? 42 : 1;
                }
                """));
    }

    @Test
    void eachScalarFromCodepointsIsAnOrdinaryCopyableInt() throws Exception {
        assertEquals(390L, run("""
                fnc same(int value): int { return value; }
                pub fnc main(): int {
                  let points = "ab".codepoints();
                  let mut int sum = 0;
                  for (const point of points) {
                    set sum <- sum + same(point);
                    set sum <- sum + point;
                  }
                  return sum;
                }
                """));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 0x7F, 0x80, 0xD7FF, 0xE000, 0xFFFD, 0xFFFF, 0x10000, 0x10FFFF})
    void everyBoundaryScalarIsKept(long scalar) throws Exception {
        assertEquals(scalar, run("""
                pub fnc main(): int {
                  let Array<int> points = [%d];
                  let text = String.from_codepoints(borrow! points).unwrap();
                  let again = text.codepoints();
                  return again.length == 1 ? again[0] : -1;
                }
                """.formatted(scalar)));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0xD800, 0xDBFF, 0xDC00, 0xDFFF, 0x110000, 4294967361L, Long.MAX_VALUE})
    void aNumberThatIsNotAScalarIsAnOrdinaryErr(long scalar) throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let Array<int> points = [65, %d, 66];
                  match String.from_codepoints(borrow! points) over
                    on Ok(text) -> { return 1; }
                    on Err(reason) -> { return points.length == 3 ? 42 : 2; }
                  end
                }
                """.formatted(scalar)));
    }

    @Test
    void aSurrogatePairIsNotJoinedIntoOneScalar() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let Array<int> points = [55357, 56832];
                  match String.from_codepoints(borrow! points) over
                    on Ok(text) -> { return 1; }
                    on Err(reason) -> { return 42; }
                  end
                }
                """));
    }

    @Test
    void anAsyncCallerGetsTheSameAnswer() throws Exception {
        assertEquals(42L, run("""
                async fnc points(): Array<int> { return [111, 107]; }
                pub async fnc main(): int {
                  let text = String.from_codepoints(await points()).unwrap();
                  return text eq "ok" ? 42 : 1;
                }
                """));
    }

    @Test
    void aGuestModuleNamedStringWins() throws Exception {
        assertEquals(42L, run("""
                define module String as
                  pub fnc from_codepoints(int n): int { return n + 1; }
                end
                pub fnc main(): int { return String.from_codepoints(41); }
                """));
    }

    @Test
    void wrongArgumentsAreRefusedBeforeTheProgramRuns() {
        assertTrue(refusal("pub fnc main(): int { let r = String.from_codepoints(); return 1; }")
                .contains("exactly one Array<int>"));
        assertTrue(refusal("pub fnc main(): int { let r = String.from_codepoints(\"a\"); return 1; }")
                .contains("String.from_codepoints argument"));
        assertTrue(refusal("""
                pub fnc main(): int {
                  let Array<String> words = ["a"];
                  let r = String.from_codepoints(borrow! words);
                  return 1;
                }
                """).contains("String.from_codepoints argument"));
    }
}
