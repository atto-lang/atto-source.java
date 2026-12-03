package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Structural lexical evidence only; no dynamic routing or proof authority. */
public final class ExceptionalSiteSkeletonV1 {
    private ExceptionalSiteSkeletonV1() {}
    public static final int MAX_NODES = 4096, MAX_DEPTH = 64;
    public enum Kind { ROOT, BLOCK, TRY, PROTECTED, CATCH, FINALLY, BRANCH, THROW, RAISE, PANIC, GAP, CALL_GAP, TRAP_GAP, RECOVER_GAP, AWAIT_GAP, TASK_GAP, DEFER_GAP }
    public record Node(int parent, Kind kind) {
        public Node { Objects.requireNonNull(kind); }
    }
    public record Origin(int site, Kind channel, List<Integer> lexicalCatchCandidates) {
        public Origin { lexicalCatchCandidates = List.copyOf(lexicalCatchCandidates); }
    }
    public record Projection(List<Origin> origins, boolean proofAvailable) {
        public Projection {
            origins = List.copyOf(origins);
            if (proofAvailable) throw new IllegalArgumentException("structural projection is not proof");
        }
    }

    /** Check bounded parent/role structure, then walk the ancestor chain of each origin. */
    public static Projection project(List<Node> input) {
        if (input.isEmpty() || input.size() > MAX_NODES) throw new IllegalArgumentException("node budget");
        List<Node> nodes = List.copyOf(input);
        if (!nodes.getFirst().equals(new Node(-1, Kind.ROOT))) throw new IllegalArgumentException("root");
        int[] depth = new int[nodes.size()];
        int[] protectedChild = new int[nodes.size()], catchChild = new int[nodes.size()], finallyChild = new int[nodes.size()];
        java.util.Arrays.fill(catchChild, -1);
        for (int i = 1; i < nodes.size(); i++) {
            Node n = nodes.get(i);
            if (n.parent() < 0 || n.parent() >= i || n.kind() == Kind.ROOT) throw new IllegalArgumentException("parent");
            int p = n.parent();
            if ((depth[i] = depth[p] + 1) > MAX_DEPTH) throw new IllegalArgumentException("depth budget");
            Kind parent = nodes.get(p).kind();
            boolean arm = n.kind() == Kind.PROTECTED || n.kind() == Kind.CATCH || n.kind() == Kind.FINALLY;
            if (arm != (parent == Kind.TRY) || isLeaf(parent)) throw new IllegalArgumentException("role");
            switch (n.kind()) {
                case PROTECTED -> { if (++protectedChild[p] != 1) throw new IllegalArgumentException("duplicate protected arm"); }
                case CATCH -> { if (catchChild[p] != -1) throw new IllegalArgumentException("duplicate catch"); catchChild[p] = i; }
                case FINALLY -> { if (++finallyChild[p] != 1) throw new IllegalArgumentException("duplicate finally"); }
                default -> { }
            }
        }
        for (int i = 0; i < nodes.size(); i++) if (nodes.get(i).kind() == Kind.TRY
                && (protectedChild[i] != 1 || (catchChild[i] < 0 && finallyChild[i] == 0)))
            throw new IllegalArgumentException("incomplete try");
        List<Origin> origins = new ArrayList<>();
        for (int i = 1; i < nodes.size(); i++) {
            Kind k = nodes.get(i).kind();
            if (k != Kind.THROW && k != Kind.RAISE && k != Kind.PANIC) continue;
            List<Integer> candidates = new ArrayList<>();
            if (k == Kind.THROW) for (int p = nodes.get(i).parent(); p >= 0; p = nodes.get(p).parent()) {
                Node a = nodes.get(p);
                if (a.kind() == Kind.PROTECTED && catchChild[a.parent()] >= 0)
                    candidates.add(catchChild[a.parent()]);
            }
            origins.add(new Origin(i, k, candidates));
        }
        return new Projection(origins, false);
    }
    private static boolean isLeaf(Kind k) {
        return k == Kind.THROW || k == Kind.RAISE || k == Kind.PANIC || k == Kind.GAP || k == Kind.CALL_GAP
                || k == Kind.TRAP_GAP || k == Kind.RECOVER_GAP || k == Kind.AWAIT_GAP
                || k == Kind.TASK_GAP || k == Kind.DEFER_GAP;
    }
}
