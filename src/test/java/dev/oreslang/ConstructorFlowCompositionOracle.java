package dev.oreslang;

import dev.oreslang.types.ConstructorFlowState;
import java.util.List;
import java.util.Set;

/** Bounded composition oracle over the production assignment-interval state. */
public final class ConstructorFlowCompositionOracle {
    private static final List<String> FIELDS = List.of("a", "b");
    private static final List<Set<String>> FIXED = List.of(
            Set.of(), Set.of("a"), Set.of("b"), Set.of("a", "b"));

    private static int count(int state, int field) {
        return field == 0 ? state % 3 : state / 3;
    }

    private static ConstructorFlowState apply(ConstructorFlowState start, int effect) {
        var result = start;
        for (int f = 0; f < 2; f++)
            for (int n = 0; n < count(effect, f); n++) result = result.write(FIELDS.get(f));
        return result;
    }

    private static int compose(int a, int b) {
        return Math.min(2, count(a, 0) + count(b, 0))
                + 3 * Math.min(2, count(a, 1) + count(b, 1));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void verify() {
        var blank = ConstructorFlowState.blank(FIELDS);
        var abstractSets = new ConstructorFlowState[512];
        for (int paths = 1; paths < 512; paths++) {
            ConstructorFlowState merged = null;
            for (int p = 0; p < 9; p++) if ((paths & (1 << p)) != 0) {
                var next = apply(blank, p);
                merged = merged == null ? next : merged.join(next);
            }
            abstractSets[paths] = merged;
        }
        int compositions = 0, publicationChecks = 0, exceptionalChecks = 0;
        for (int paths = 1; paths < 512; paths++) {
            var before = abstractSets[paths];
            var saved = before.snapshot();
            // One or two possible normal effects of a subsequent constructor stage.
            for (int left = 0; left < 9; left++) for (int right = left; right < 9; right++) {
                var result = apply(before, left).join(apply(before, right));
                int expectedPaths = 0;
                for (int p = 0; p < 9; p++) if ((paths & (1 << p)) != 0) {
                    expectedPaths |= (1 << compose(p, left)) | (1 << compose(p, right));
                }
                require(result.equals(abstractSets[expectedPaths]), "composition interval mismatch");
                compositions++;
                for (var fixed : FIXED) {
                    boolean expected = true;
                    for (int p = 0; p < 9; p++) if ((expectedPaths & (1 << p)) != 0) {
                        for (int f = 0; f < 2; f++) {
                            int n = count(p, f);
                            expected &= n >= 1 && (!fixed.contains(FIELDS.get(f)) || n == 1);
                        }
                    }
                    require(result.completeWithFixedFields(fixed) == expected, "publication mismatch");
                    publicationChecks++;
                }
                // A failed RHS contributes its precommit state to a handler join,
                // not the state containing the successful write.
                for (int f = 0; f < 2; f++) {
                    int handlerPaths = expectedPaths;
                    for (int p = 0; p < 9; p++) if ((expectedPaths & (1 << p)) != 0)
                        handlerPaths |= 1 << compose(p, f == 0 ? 1 : 3);
                    require(result.join(result.write(FIELDS.get(f))).equals(abstractSets[handlerPaths]),
                            "exceptional precommit join mismatch");
                    exceptionalChecks++;
                }
            }
            require(before.snapshot().equals(saved), "branch mutated incoming state");
        }
        require(compositions == 22995 && publicationChecks == 91980 && exceptionalChecks == 45990,
                "unexpected oracle coverage");
        System.out.println("CONSTRUCTOR_COMPOSITION_PASS compositions=" + compositions
                + " publication=" + publicationChecks + " exception_joins=" + exceptionalChecks);
    }

    public static void main(String[] args) {
        verify();
    }
}
