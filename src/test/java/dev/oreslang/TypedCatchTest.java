package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/** {@code catch (T e)} handles only a T; every other error goes to the next catch or to the caller. */
final class TypedCatchTest {
    private static final String ERRORS = """
            define module files as
              define pub class Base extends Error as
                pub val int code;
              end
              define pub class Missing extends Base as
                pub val String path;
              end
            end
            define pub class Root extends Error as
              pub val int code;
            end
            fnc fail(int n): void {
              if n == 1 do throw! new files.Missing("low", 7, "pp"); fi
              if n == 2 do throw! new Root("abcd", 50); fi
              if n == 3 do throw! new files.Base("b", 60); fi
              if n == 4 do throw! new Error("plain"); fi
              if n == 5 do val int gone = Integer.div_trunc(1, 0); fi
              return;
            }
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(ERRORS + program);
        try (Context context = Context.create(OresLanguage.ID)) {
            return context.eval(OresLanguage.ID, ERRORS + program).asLong();
        }
    }

    @ParameterizedTest
    @CsvSource({"0,0", "1,9", "2,50", "3,60", "4,5", "5,25"})
    void theFirstCatchThatFitsRuns(int which, int expected) {
        assertEquals(expected, run("""
                pub fnc main(): int {
                  try { fail(%d); }
                  catch (files.Missing e) { return e.code + e.path.length; }
                  catch (files.Base e) { return e.code; }
                  catch (Root other) { return other.code; }
                  catch (e) { return e.message.length; }
                  return 0;
                }""".formatted(which)));
    }

    @Test
    void anErrorThatNoCatchFitsGoesOnAfterFinally() {
        assertEquals(714, run("""
                fnc inner(mut Array<int> seen): int {
                  try { fail(1); } catch (Root e) { return 1; } finally { seen[0] = 7; }
                  return 2;
                }
                pub fnc main(): int {
                  let mut Array<int> seen = [0];
                  try { return inner(borrow! seen); }
                  catch (files.Missing e) { return seen[0] * 100 + e.code * e.path.length; }
                  return 3;
                }"""));
    }

    @Test
    void theKeywordFormTakesSeveralToo() {
        assertEquals(8, run("""
                pub fnc main(): int {
                  let mut int n = 0;
                  try fail(1);
                  catch (Root e) set n <- 100;
                  catch (files.Base e) set n <- e.code;
                  finally set n <- n + 1;
                  end
                  return n;
                }"""));
    }

    @Test
    void aBracedTryLeavesTheCatchOfTheKeywordTryAroundIt() {
        assertEquals(7, run("""
                pub fnc main(): int {
                  let mut int n = 0;
                  try
                    try { fail(1); } catch (Root e) { set n <- 100; }
                  catch (files.Missing e)
                    set n <- e.code;
                  end
                  return n;
                }"""));
    }

    @Test
    void emptyParenthesesHandleTheRest() {
        assertEquals(2, run("pub fnc main(): int { try { fail(4); } catch (Root e) { return 1; } catch () { return 2; } return 3; }"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "try { fail(1); } catch (e) { return 1; } catch (Root r) { return 2; } | never reached",
            "try { fail(1); } catch (Error e) { return 1; } catch (Root r) { return 2; } | never reached",
            "try { fail(1); } catch (int e) { return 1; } | impossible type test",
            "try { fail(1); } catch (Nope e) { return 1; } | Nope",
    })
    void mistakesAreRefused(String body, String expected) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(
                ERRORS + "pub fnc main(): int { " + body + " return 0; }"));
        assertTrue(refused.getMessage().contains(expected), refused::getMessage);
    }
}
