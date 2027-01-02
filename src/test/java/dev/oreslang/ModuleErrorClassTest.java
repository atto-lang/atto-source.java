package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** A module may declare error classes of its own and throw them, like std.assert. */
final class ModuleErrorClassTest {
    private static final String CHECKS = """
            define module checks as
              define pub class Base extends Error as
              end
              define pub class Low extends Base as
              end
              define pub class Plain as
              end
              pub fnc low(): void { throw! new Low("low"); }
              pub fnc equal<T: Eq>(T a, T b): void {
                if !(a eq b) do throw! new Base("values differ"); fi
                return;
              }
              pub fnc seen(): int {
                let mut int n = 0;
                try { low(); } catch (e) {
                  if e is Low do set n <- n + 1; fi
                  if e is Base do set n <- n + 2; fi
                  if e.message == "low" do set n <- n + 4; fi
                }
                return n;
              }
            end
            """;

    private static long run(String main) {
        try (Context context = Context.create("ores")) {
            return context.eval("ores", CHECKS + "pub fnc main(): int { " + main + " }").asLong();
        }
    }

    @Test
    void theModuleThrowsAndRecognizesItsErrors() {
        assertEquals(7, run("return checks.seen();"));
    }

    @Test
    void callersCatchThem() {
        assertEquals(13, run("""
                checks.equal(1, 1);
                try { checks.equal("a", "b"); } catch (e) { return e.message.length; }
                return 0;"""));
        assertEquals(3, run("try { throw! new checks.Low(\"abc\"); } catch (e) { return e.message.length; } return 0;"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // Not an error at all.
            "define pub class Plain as end pub fnc go(): void { throw! new Plain(); }",
            // The module's own class named Error is not the built-in one.
            "define pub class Error as end define pub class Fake extends Error as end"
                    + " pub fnc go(): void { throw! new Fake(); }",
            "define pub class Odd<T> extends Error as end pub fnc go(): void { throw! new Odd<int>(\"x\"); }",
    })
    void onlyDescendantsOfTheBuiltInErrorAreThrown(String members) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("define module m as " + members + " end\n"
                        + "pub fnc main(): int { return 0; }"));
        assertTrue(failure.getMessage().contains("requires an Error value"), failure::getMessage);
    }
}
