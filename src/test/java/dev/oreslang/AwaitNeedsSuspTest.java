package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * atto-spec language/susp-effect-shorthand-v1.md: {@code await} needs a susp
 * caller, whether or not the awaited value is already there.
 */
final class AwaitNeedsSuspTest {
    private static final String ANSWER = "fnc answer(): Future<int> { return task { return 42; }; }\n";

    @ParameterizedTest
    @ValueSource(strings = {
            "pub fnc main(): int { return await 42; }",
            "pub fnc main(): int { return 42 |> await; }",
            "pub fnc main(): int { return await answer(); }",
            "pub fnc main(): int { return answer() |> std.await; }",
            "pub fnc main(): int { if false; do return await 42; fi return 42; }",
            "pub fnc main(): int { val t = answer(); return await select { when await t: int v -> v; }; }",
            "pub fnc main(): int { val r = trap await answer(); return 0; }",
            "pub fnc main(): int { val s = `${await 42}`; return 0; }",
            "pub routine main(): int { return await 42; }",
            "fnc unused(): int { return await 42; }\npub fnc main(): int { return 42; }",
            "fnc helper(): int { return await 42; }\npub susp fnc main(): int { return helper(); }",
            "pub susp fnc main(): int { val f = |int x| -> await x; return f(42); }",
            "define class Box as\n  pub mtd get(): int { return await 42; }\nend\npub fnc main(): int { return 42; }",
            "define class Box as\n  static fnc get(): int { return await 42; }\nend\npub fnc main(): int { return 42; }",
            "define actor Worker as\n  receive(ActorMail<int> mail): void { val n = await answer(); return; }\nend\n"
                    + "pub fnc main(): int { return 42; }",
    })
    void anUnmarkedCallableCannotAwait(String source) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(ANSWER + source));
        assertTrue(error.getMessage().contains("E_SUSP_REQUIRED"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pub susp fnc main(): int { return await 42; }",
            "pub suspends fnc main(): int { return await 42; }",
            "pub async fnc main(): int { return await 42; }",
            "pub susp fnc main(): int { return 42 |> await; }",
            "pub susp fnc main(): int { return await answer(); }",
            "pub susp fnc main(): int { return answer() |> std.await; }",
            "pub susp fnc main(): int { val t = answer(); return await select { when await t: int v -> v; }; }",
            // A plain function may start a task only when it returns it (E_EFFECT otherwise).
            "fnc start(): Future<int> { return task { return await 42; }; }\npub fnc main(): int { return 0; }",
            "define class Box as\n  static susp fnc get(): int { return await 42; }\nend\npub fnc main(): int { return 42; }",
            "define actor Worker as\n  susp receive(ActorMail<int> mail): void { val n = await 42; return; }\nend\n"
                    + "pub fnc main(): int { return 42; }",
    })
    void aMarkedCallableOrATaskCan(String source) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(ANSWER + source));
    }

    @Test
    void aMutexCallbackIsToldWhyItCannotAwait() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        define class Counter as
                          pub let int value = 0;
                        end
                        pub susp fnc main(): void {
                          val mutex = Mutex.new(new Counter());
                          mutex.with_lock(|counter| -> { val n = await 42; return; });
                          return;
                        }
                        """));
        assertTrue(error.getMessage().contains("cannot await while holding a MutexGuard"), error.getMessage());
        assertEquals(-1, error.getMessage().indexOf("declare the enclosing callable susp"), error.getMessage());
    }
}
