package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoReturnOfTest {
    private static void check(String source) {
        TypeChecker.check(Parser.parseVersionedAtto(source, 2));
    }

    @Test
    void projectsNamedFunctionAndCallableAlias() {
        assertDoesNotThrow(() -> check("""
                fnc xyz(): int { return 42; }
                denote type X = ReturnOf<xyz>;
                denote type F = ((). -> int);
                denote type Y = ReturnOf<F>;
                pub fnc main(): int {
                    const X a = 21;
                    const Y b = 21;
                    return a + b;
                }
                """));
    }

    @Test
    void projectsInferredModuleLambdaWithoutInvokingIt() {
        assertDoesNotThrow(() -> check("""
                const v = -> "foo";
                denote type R = ReturnOf<v>;
                pub fnc main(): int {
                    val R result = v();
                    return 42;
                }
                """));
    }

    @Test
    void rejectsNoncallablesWrongArityAmbiguityAndCycles() {
        for (String source : new String[] {
                "const v = 42; denote type R = ReturnOf<v>;",
                "denote type R = ReturnOf<int>;",
                "denote type R = ReturnOf<int, bool>;",
                "denote type F = ((). -> ReturnOf<F>);",
                "fnc f(): int { return 42; } fnc f(int n): int { return n; } denote type R = ReturnOf<f>;",
                "fnc f(): int { return 42; } denote type R = ReturnOf<f()>;"
        }) {
            assertThrows(IllegalArgumentException.class, () -> check(source), source);
        }
    }

    @Test
    void projectedTypeCannotAcceptIncompatibleValue() {
        assertThrows(IllegalArgumentException.class, () -> check("""
                fnc xyz(): int { return 42; }
                denote type R = ReturnOf<xyz>;
                pub fnc main(): int { val R v = "wrong"; return 42; }
                """));
    }
}
