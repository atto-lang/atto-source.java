package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;

/** Finite nominal model only. Completeness and declaration identity are input assumptions. */
public final class NominalHandlerMatchV1 {
    private NominalHandlerMatchV1() {}
    public enum Evidence { YES, NO, UNKNOWN }
    public enum Payload { EXACT, UPPER_BOUND_OPEN, UPPER_BOUND_CLOSED }
    public record Type(int id, List<Integer> parents) {
        public Type { parents = List.copyOf(parents); }
    }
    public static final class Hierarchy {
        private final BitSet[] ancestors;
        private final boolean complete;
        private Hierarchy(BitSet[] ancestors, boolean complete) {
            this.ancestors = ancestors; this.complete = complete;
        }
        /** IDs are local declaration ordinals, NOT names or authenticated global IDs. */
        public static Hierarchy validate(List<Type> input, boolean completeAncestry) {
            Objects.requireNonNull(input);
            if (input.isEmpty() || input.size() > 128) throw new IllegalArgumentException("type budget");
            var types = List.copyOf(input);
            int n = types.size(), edges = 0;
            var children = new java.util.ArrayList<List<Integer>>(n);
            int[] pending = new int[n];
            BitSet[] ancestors = new BitSet[n];
            for (int i = 0; i < n; i++) { children.add(new java.util.ArrayList<>()); ancestors[i] = new BitSet(n); }
            for (int i = 0; i < n; i++) {
                Type t = types.get(i);
                if (t.id() != i || (i == 0 && !t.parents().isEmpty()) || t.parents().size() > n
                        || (edges += t.parents().size()) > 4096) throw new IllegalArgumentException("invalid type inventory");
                BitSet distinct = new BitSet(n);
                for (int p : t.parents()) {
                    if (p < 0 || p >= n || p == i || distinct.get(p)) throw new IllegalArgumentException("invalid parent");
                    distinct.set(p); children.get(p).add(i); pending[i]++;
                }
                ancestors[i].set(i);
            }
            ArrayDeque<Integer> queue = new ArrayDeque<>();
            for (int i = 0; i < n; i++) if (pending[i] == 0) queue.add(i);
            int visited = 0;
            while (!queue.isEmpty()) {
                int p = queue.remove(); visited++;
                for (int child : children.get(p)) {
                    ancestors[child].or(ancestors[p]);
                    if (--pending[child] == 0) queue.add(child);
                }
            }
            if (visited != n) throw new IllegalArgumentException("cyclic ancestry");
            if (completeAncestry) for (BitSet a : ancestors)
                if (!a.get(0)) throw new IllegalArgumentException("unproven error root");
            return new Hierarchy(ancestors, completeAncestry);
        }
        /** Match only within this hierarchy. A closed-world flag is a model assumption. */
        public Evidence match(int payload, Payload mode, int handler) {
            Objects.requireNonNull(mode);
            int n = ancestors.length;
            if (!complete || payload < 0 || payload >= n || handler < 0 || handler >= n) return Evidence.UNKNOWN;
            if (ancestors[payload].get(handler)) return Evidence.YES;
            if (mode == Payload.EXACT) return Evidence.NO;
            if (mode == Payload.UPPER_BOUND_OPEN) return Evidence.UNKNOWN;
            for (BitSet a : ancestors) if (a.get(payload) && a.get(handler)) return Evidence.UNKNOWN;
            return Evidence.NO;
        }
    }
}
