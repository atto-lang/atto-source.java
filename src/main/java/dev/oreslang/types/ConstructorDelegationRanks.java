package dev.oreslang.types;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Exact distance-to-terminal certificate for arity-indexed class constructor families.
 * The class owner and typed arguments are authenticated by the caller. This
 * validates termination only, not constructor-body effects or initialization.
 */
public final class ConstructorDelegationRanks {
    private ConstructorDelegationRanks() {}

    public static Map<Integer, Integer> certify(Set<Integer> vertices, Map<Integer, Integer> edges) {
        checkGraph(vertices, edges);
        Map<Integer, Integer> ranks = new HashMap<>();
        for (int start : vertices) {
            if (ranks.containsKey(start)) continue;
            ArrayList<Integer> path = new ArrayList<>();
            Set<Integer> active = new HashSet<>();
            int current = start;
            while (!ranks.containsKey(current)) {
                if (!active.add(current)) {
                    throw new IllegalArgumentException("delegation cycle at arity " + current);
                }
                path.add(current);
                Integer next = edges.get(current);
                if (next == null) {
                    ranks.put(current, 0);
                    path.remove(path.size() - 1);
                    break;
                }
                current = next;
            }
            int rank = ranks.get(current);
            for (int i = path.size() - 1; i >= 0; i--) {
                ranks.put(path.get(i), ++rank);
            }
        }
        validate(vertices, edges, ranks);
        return Map.copyOf(ranks);
    }

    public static void validate(Set<Integer> vertices, Map<Integer, Integer> edges,
                                Map<Integer, Integer> ranks) {
        checkGraph(vertices, edges);
        Objects.requireNonNull(ranks, "ranks");
        if (!vertices.equals(ranks.keySet())) {
            throw new IllegalArgumentException("rank domain mismatch");
        }
        for (int v : vertices) {
            Integer rank = ranks.get(v);
            if (rank == null || rank < 0 || rank >= vertices.size()) {
                throw new IllegalArgumentException("rank out of bounds");
            }
            Integer next = edges.get(v);
            if (next == null) {
                if (rank != 0) throw new IllegalArgumentException("invalid terminal rank");
            } else {
                Integer target = ranks.get(next);
                if (target == null || target < 0 || target >= vertices.size()
                        || (long) rank != (long) target + 1L) {
                    throw new IllegalArgumentException("invalid delegation rank edge");
                }
            }
        }
    }

    private static void checkGraph(Set<Integer> vertices, Map<Integer, Integer> edges) {
        Objects.requireNonNull(vertices, "vertices");
        Objects.requireNonNull(edges, "edges");
        for (Integer v : vertices) {
            if (v == null || v < 0) throw new IllegalArgumentException("invalid constructor arity");
        }
        for (Map.Entry<Integer, Integer> edge : edges.entrySet()) {
            if (edge.getKey() == null || edge.getValue() == null
                    || !vertices.contains(edge.getKey()) || !vertices.contains(edge.getValue())) {
                throw new IllegalArgumentException("unresolved delegation edge");
            }
        }
    }
}
