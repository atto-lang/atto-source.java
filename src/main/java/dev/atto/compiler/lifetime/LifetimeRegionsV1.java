package dev.atto.compiler.lifetime;

import java.util.Optional;

/** Bounded compiler-host solver, not a source/MIR admission or runtime capability. */
public final class LifetimeRegionsV1 {
    private LifetimeRegionsV1() {}

    /** Each edge is {longer, shorter}; compute the least feasible region assignment. */
    public static Optional<long[]> solve(int points, long[] required, long[] allowed, int[][] edges) {
        if (points < 1 || points > 64 || required == null || allowed == null || edges == null
                || required.length < 1 || required.length > 64 || allowed.length != required.length
                || edges.length > 4096) throw new IllegalArgumentException("E_LIFETIME_REGION_INPUT");
        int n = required.length;
        long mask = points == 64 ? -1L : (1L << points) - 1;
        long[] r = required.clone(), upper = allowed.clone();
        int[][] copy = new int[edges.length][2];
        for (int i = 0; i < n; i++) {
            if (((r[i] | upper[i]) & ~mask) != 0) throw new IllegalArgumentException("E_LIFETIME_REGION_INPUT");
        }
        for (int i = 0; i < edges.length; i++) {
            int[] e = edges[i];
            if (e == null || e.length != 2 || e[0] < 0 || e[0] >= n || e[1] < 0 || e[1] >= n)
                throw new IllegalArgumentException("E_LIFETIME_REGION_INPUT");
            copy[i][0] = e[0]; copy[i][1] = e[1];
        }
        for (int i = 0; i < n; i++) if ((r[i] & ~upper[i]) != 0) return Optional.empty();
        for (int pass = 0; pass < n; pass++) {
            boolean changed = false;
            for (int[] e : copy) {
                long next = r[e[0]] | r[e[1]];
                if (next == r[e[0]]) continue;
                if ((next & ~upper[e[0]]) != 0) return Optional.empty();
                r[e[0]] = next; changed = true;
            }
            if (!changed) return Optional.of(r);
        }
        throw new IllegalStateException("E_LIFETIME_REGION_NONCONVERGENT");
    }
}
