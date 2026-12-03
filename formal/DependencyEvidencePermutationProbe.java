package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Standalone host-only declared-graph projection probe. */
public final class DependencyEvidencePermutationProbe {
    private static final List<String> IDS = List.of("a/0", "b/0", "c/0");
    private static final String UNIT = "src/日本.atto";
    private static final String SOURCE = "fnc a(): int { return 42; }\n";
    private static final String FACTS = "{\"text\":\"日本😀\\n\"}\n";
    private static String bundle(int mask, int variant) {
        var g = new AttoIndexDependencyEvidenceV1();
        for (int i = 0; i < 3; i++) g.declare(IDS.get((variant + i) % 3), true);
        for (int i = 0; i < 9; i++) {
            int j = variant % 2 == 0 ? i : 8 - i;
            if ((mask & (1 << j)) != 0) {
                g.call(IDS.get(j / 3), IDS.get(j % 3), true);
                if (variant != 0) g.call(IDS.get(j / 3), IDS.get(j % 3), true);
            }
        }
        return g.bundle(UNIT, SOURCE, FACTS);
    }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid state admitted");
    }
    public static void main(String[] args) {
        for (int mask = 0; mask < 512; mask++) {
            String expected = bundle(mask, 0);
            for (int variant = 1; variant <= 3; variant++)
                if (!expected.equals(bundle(mask, variant))) throw new AssertionError("order/duplicate mismatch " + mask);
            System.out.writeBytes((expected + "\n").getBytes(StandardCharsets.UTF_8));
        }
        for (int mode = 0; mode < 8; mode++) {
            var g = new AttoIndexDependencyEvidenceV1();
            if (mode != 0) g.declare("a/0", mode != 1);
            if (mode == 2) g.declare("a/0", true);
            if (mode == 3) g.call("a/0", "b/0", true);
            if (mode == 4) g.call("a/0", "a/0", false);
            if (mode == 5) g.declare("a/00", true);
            if (mode == 6) g.call(null, "a/0", true);
            if (mode == 7) { reject(() -> g.bundle(UNIT, "\ud800", FACTS)); }
            else reject(() -> g.bundle(UNIT, SOURCE, FACTS));
        }
        System.err.println("INDEX_DEPENDENCY_PERMUTATION_PASS graphs=512 variants=2048 negatives=8");
    }
}
