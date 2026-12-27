import dev.oreslang.compiler.NominalHandlerMatchV1;
import dev.oreslang.compiler.NominalHandlerMatchV1.Type;
import dev.oreslang.compiler.NominalHandlerMatchV1.Hierarchy;
import dev.oreslang.compiler.NominalHandlerMatchV1.Evidence;
import dev.oreslang.compiler.NominalHandlerMatchV1.Payload;
import java.util.ArrayList;
import java.util.List;

public final class VerifyNominalHandlerMatch {
    static void require(boolean b, String msg) { if (!b) throw new AssertionError(msg); }
    static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException e) { return; }
        throw new AssertionError("malformed hierarchy accepted");
    }
    public static void main(String[] args) {
        int graphs = 0, checks = 0, rejected = 0;
        for (int mask = 0; mask < 1024; mask++) {
            List<Type> types = new ArrayList<>();
            boolean[][] relation = new boolean[5][5];
            int bit = 0;
            for (int i = 0; i < 5; i++) {
                var parents = new ArrayList<Integer>(); relation[i][i] = true;
                for (int j = 0; j < i; j++, bit++) if ((mask & (1 << bit)) != 0) {
                    parents.add(j); relation[i][j] = true;
                }
                types.add(new Type(i, parents));
            }
            // Independent transitive closure oracle (not topological propagation).
            for (int k = 0; k < 5; k++) for (int i = 0; i < 5; i++) for (int j = 0; j < 5; j++)
                relation[i][j] |= relation[i][k] && relation[k][j];
            boolean rooted = true;
            for (int i = 0; i < 5; i++) rooted &= relation[i][0];
            if (!rooted) { reject(() -> Hierarchy.validate(types, true)); rejected++; }
            Hierarchy partial = Hierarchy.validate(types, false);
            for (int p = 0; p < 5; p++) for (int h = 0; h < 5; h++) for (Payload mode : Payload.values()) {
                require(partial.match(p, mode, h) == Evidence.UNKNOWN, "incomplete hierarchy"); checks++;
            }
            if (!rooted) continue;
            Hierarchy complete = Hierarchy.validate(types, true); graphs++;
            for (int p = 0; p < 5; p++) for (int h = 0; h < 5; h++) for (Payload mode : Payload.values()) {
                boolean any = false, all = true;
                for (int t = 0; t < 5; t++) if (mode == Payload.EXACT ? t == p : relation[t][p]) {
                    any |= relation[t][h]; all &= relation[t][h];
                }
                Evidence want = all ? Evidence.YES : (!any && mode != Payload.UPPER_BOUND_OPEN ? Evidence.NO : Evidence.UNKNOWN);
                require(complete.match(p, mode, h) == want, "nominal match oracle"); checks++;
            }
        }
        var root = new Type(0, List.of());
        var left = new Type(1, List.of(0)); var right = new Type(2, List.of(0));
        var diamond = Hierarchy.validate(List.of(root, left, right, new Type(3, List.of(1, 2))), true);
        require(diamond.match(1, Payload.EXACT, 2) == Evidence.NO, "exact siblings");
        require(diamond.match(1, Payload.UPPER_BOUND_CLOSED, 2) == Evidence.UNKNOWN, "shared subtype");
        require(diamond.match(3, Payload.EXACT, 2) == Evidence.YES, "second parent");
        require(diamond.match(0, Payload.UPPER_BOUND_OPEN, 1) == Evidence.UNKNOWN, "upper bound not exact");
        require(diamond.match(4, Payload.EXACT, 0) == Evidence.UNKNOWN, "unknown payload identity");
        require(diamond.match(0, Payload.EXACT, -1) == Evidence.UNKNOWN, "unknown handler identity");
        reject(() -> Hierarchy.validate(List.of(), true));
        reject(() -> Hierarchy.validate(List.of(root, new Type(1, List.of(2)), new Type(2, List.of(1, 0))), true));
        reject(() -> Hierarchy.validate(List.of(root, new Type(1, List.of(2)), new Type(2, List.of(1, 0))), false));
        reject(() -> Hierarchy.validate(List.of(root, new Type(1, List.of(0, 0))), true));
        reject(() -> Hierarchy.validate(List.of(root, new Type(1, List.of(9))), true));
        reject(() -> Hierarchy.validate(List.of(root, new Type(2, List.of(0))), true));
        reject(() -> Hierarchy.validate(List.of(new Type(0, List.of(1)), left), true));
        reject(() -> Hierarchy.validate(List.of(root, new Type(1, List.of(1))), true));
        reject(() -> Hierarchy.validate(java.util.Collections.nCopies(129, root), true));
        // Non-topological declaration order is legal.
        var reordered = Hierarchy.validate(List.of(root, new Type(1, List.of(2)), new Type(2, List.of(0))), true);
        require(reordered.match(1, Payload.EXACT, 2) == Evidence.YES, "forward reference");
        System.out.println("PASS " + checks + " nominal decisions, " + graphs + " rooted graphs, " + rejected + " rejected unrooted graphs, 16 controls");
    }
}
