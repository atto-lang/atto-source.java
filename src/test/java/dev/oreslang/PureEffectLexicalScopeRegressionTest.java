package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PureEffectLexicalScopeRegressionTest {
    @Test
    void pureDirectCallsAndExplicitInputsRemainAdmitted() {
        assertDoesNotThrow(() -> Parser.parse("""
                pure fnc increment(int value): int { return value + 1; }
                pure fnc twice(int value): int { return increment(value) + increment(value); }
                """));
    }

    @Test
    void independentBranchLocalsRemainAdmitted() {
        assertDoesNotThrow(() -> Parser.parse("""
                pure fnc choose(bool flag): int {
                    if flag then
                        const int value = 7;
                        return value;
                    else
                        const int value = 9;
                        return value;
                    fi
                }
                """));
    }

    @Test
    void enclosingLocalsRemainVisibleAfterBranch() {
        assertDoesNotThrow(() -> Parser.parse("""
                pure fnc choose(bool flag): int {
                    const int value = 7;
                    if flag then return value; fi
                    return value;
                }
                """));
    }

    @Test
    void expiredBranchLocalIsNotAdmitted() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                pure fnc choose(bool flag): int {
                    if flag then const int value = 7; fi
                    return value;
                }
                """)).getMessage().contains("E_PURE_EFFECT"));
    }

    @Test
    void unprovenCallableIsNotAdmitted() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                fnc ordinary(): int { return 7; }
                pure fnc choose(): int { return ordinary(); }
                """)).getMessage().contains("E_PURE_EFFECT"));
    }
}
