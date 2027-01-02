package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class TypedReadyExpressionSelectGuestTest {
    private static long run(String code) {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, code, "typed-ready-select.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
        }
    }

    @Test void exactCanonicalSharedScalarSourcesExecute() {
        assertEquals(42L, run("""
                pub susp fnc main(): int {
                  const Future<int> f = select<int> { default: -> 7 };
                  return (await f) + 35;
                }
                """));
        assertEquals(42L, run("""
                pub susp fnc main(): int {
                  const int v = await select<int> { default: -> 7 };
                  return v + 35;
                }
                """));
        assertEquals(42L, run("""
                pub susp fnc main(): int {
                  await select<int> { default: -> 7 };
                  return 42;
                }
                """));
        assertEquals(42L, run("pub susp fnc main(): int { return await select<int> over default: -> 40 + 2 end; }"));
    }

    @Test void typedClosedExpressionDoesNotAdmitImplicitAwaitOrWrongArmType() {
        for (String code : new String[]{
                "pub susp fnc main(): int { const int v = select<int> { default: -> 7 }; return v + 35; }",
                "pub susp fnc main(): int { await select<int> { default: -> true }; return 42; }",
                "pub susp fnc main(): int { const int n = 7; return await select<int> { default: -> n }; }",
                "pub susp fnc main(): int { const Future<int> f = nb select<int> { default: -> 7 }; return (await f) + 35; }"
        }) assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(code), code);
    }

    @Test void uponAndReadyAreReadinessArmsLikeWhenAndCase() {
        for (String word : new String[]{"when", "case", "upon", "ready"}) {
            assertEquals(42L, run("""
                    pub susp fnc main(): int {
                      val Channel<int> ch = Channel.new<int>(1);
                      writech ch, 41;
                      return await select { %s readch ch: val v -> v + 1 };
                    }
                    """.formatted(word)), word);
        }
        // `once` carries a lifetime commit limit this select does not implement.
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub susp fnc main(): int { val Channel<int> ch = Channel.new<int>(1); writech ch, 42; "
                        + "return await select { once readch ch: val v -> v }; }"));
    }
}
