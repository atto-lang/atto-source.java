package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Strict exceptional effects require the synthesized Error, not its spelling. */
final class StrictErrorIdentityTest {
    private static final String SHADOW = """
            define class Error as
              pub let string message;
            end
            """;

    private static String program(String declarations, String effect) {
        return declarations + "pub fnc main(): void { " + effect + " Error(\"message\"); }";
    }

    @Test
    void synthesizedErrorRemainsAdmittedForExistingStrictRaiseAndPanicLane() {
        for (String effect : new String[]{"raise", "raise!", "panic", "panic!"}) {
            String source = program("", effect);
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source), effect);
        }
    }

    @Test
    void shadowErrorCannotSatisfyStrictExceptionalEffectBySpelling() {
        for (String effect : new String[]{"raise", "raise!", "panic", "panic!"}) {
            String source = program(SHADOW, effect);
            assertDoesNotThrow(() -> Parser.parseStrictAtto(source), effect);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source), effect);
            assertTrue(failure.getMessage().contains("requires an Error value"), failure::getMessage);
        }
    }

    @Test
    void shadowErrorRemainsAnOrdinaryClassButNeverAnEffectPayload() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(SHADOW + """
                pub fnc main(): int {
                  val Error local = Error("ordinary");
                  return 42;
                }
                """));
        for (String effect : new String[]{"raise", "panic"}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(program(SHADOW, effect)), effect);
            assertTrue(failure.getMessage().contains("requires an Error value"), failure::getMessage);
        }
    }

    @Test
    void strictThrowAndTrapRemainExplicitlyGated() {
        for (String source : new String[]{program("", "throw"), program("", "throw!"),
                "pub fnc main(): int { return trap! 42; }"}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
            assertTrue(failure.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"),
                    failure::getMessage);
        }
    }
}
