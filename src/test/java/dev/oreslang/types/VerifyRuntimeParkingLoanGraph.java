package dev.oreslang.types;

import java.util.Objects;

/** Exhaustive host-only check of known parking, not a nonparking proof. */
public final class VerifyRuntimeParkingLoanGraph {
    private static final int[][] ORDERS = {
        {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };

    private VerifyRuntimeParkingLoanGraph() { }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static RuntimeParkingLoanGraph graph(int edges, int seeds, Object[] ids) {
        var graph = new RuntimeParkingLoanGraph();
        for (int i = 0; i < 3; i++) {
            if ((seeds & (1 << i)) != 0) graph.markParking(ids[i]);
            for (int j = 0; j < 3; j++) {
                if ((edges & (1 << (3 * i + j))) != 0) graph.edge(ids[i], ids[j], null);
            }
        }
        return graph;
    }

    public static void main(String[] args) {
        require(args.length == 0, "no arguments accepted");
        int checked = 0;
        int oneHopCounterexamples = 0;
        // Deliberately equal by value but distinct by declaration identity.
        Object[] ids = {new String("same"), new String("same"), new String("same")};
        for (int edges = 0; edges < 512; edges++) {
            boolean[][] reach = new boolean[3][3];
            for (int i = 0; i < 3; i++)
                for (int j = 0; j < 3; j++)
                    reach[i][j] = i == j || (edges & (1 << (3 * i + j))) != 0;
            for (int k = 0; k < 3; k++)
                for (int i = 0; i < 3; i++)
                    for (int j = 0; j < 3; j++)
                        reach[i][j] |= reach[i][k] && reach[k][j];
            for (int seeds = 0; seeds < 8; seeds++) {
                boolean[] expected = new boolean[3];
                for (int root = 0; root < 3; root++) {
                    boolean oneHop = (seeds & (1 << root)) != 0;
                    for (int j = 0; j < 3; j++) {
                        boolean seed = (seeds & (1 << j)) != 0;
                        expected[root] |= reach[root][j] && seed;
                        oneHop |= seed && (edges & (1 << (3 * root + j))) != 0;
                    }
                    var graph = graph(edges, seeds, ids);
                    graph.edge(null, ids[root], "loan" + root);
                    require(Objects.equals(graph.firstViolation(), expected[root] ? "loan" + root : null),
                        "closure mismatch: " + edges + "/" + seeds + "/" + root);
                    if (oneHop != expected[root]) oneHopCounterexamples++;
                    checked++;
                }
                // First eligible diagnostic follows insertion order, not graph traversal order.
                for (int[] order : ORDERS) {
                    var graph = graph(edges, seeds, ids);
                    String first = null;
                    for (int root : order) {
                        graph.edge(null, ids[root], "loan" + root);
                        if (first == null && expected[root]) first = "loan" + root;
                    }
                    require(Objects.equals(first, graph.firstViolation()), "diagnostic order mismatch");
                    checked++;
                }
            }
        }
        require(checked == 36864, "incomplete census");
        require(oneHopCounterexamples > 0, "one-hop mutation not detected");
        System.out.println("PASS rows=" + checked + " one-hop counterexamples=" + oneHopCounterexamples);
    }
}
