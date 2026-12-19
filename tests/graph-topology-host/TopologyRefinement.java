import dev.oreslang.types.GraphTopology;
import dev.oreslang.types.GraphTopology.Node;
import dev.oreslang.types.GraphTopology.Limits;
import java.util.*;

/** Independent shortest-path ordering oracle for the closed host graph primitive. */
public final class TopologyRefinement {
    static long graphs, permutations, budgets, rejected, negative;
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    static void refuses(Runnable r) {
        try { r.run(); throw new AssertionError("accepted invalid input"); }
        catch (IllegalArgumentException e) { require(e.getMessage().startsWith("E_GRAPH_TOPOLOGY:")); }
    }
    static List<Node> oracle(List<Node> g, int root) {
        int n = g.size();
        String[] paths = new String[n];
        paths[root] = "";
        // Enumerate all ordered paths of length at most n-1, not a BFS queue.
        for (int len = 1; len < n; len++) for (int bits = 0; bits < (1 << len); bits++) {
            int at = root;
            StringBuilder p = new StringBuilder();
            for (int j = len - 1; j >= 0 && at >= 0; j--) {
                int edge = (bits >>> j) & 1;
                p.append(edge);
                at = g.get(at).edges().get(edge);
            }
            if (at >= 0 && paths[at] == null) paths[at] = p.toString();
        }
        if (Arrays.asList(paths).contains(null)) return null;
        var order = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) order.add(i);
        order.sort(Comparator.comparingInt((Integer i) -> paths[i].length()).thenComparing(i -> paths[i]));
        var out = new ArrayList<Node>();
        for (int i : order) {
            Node a = g.get(i);
            out.add(new Node(a.type(), a.value(), a.edges().stream().map(x -> x < 0 ? -1 : order.indexOf(x)).toList()));
        }
        return out;
    }
    static void permute(List<Node> g, int root, List<Node> expected, int[] map, boolean[] used, int at) {
        if (at < map.length) {
            for (int i = 0; i < map.length; i++) if (!used[i]) {
                used[i] = true; map[at] = i;
                permute(g, root, expected, map, used, at + 1);
                used[i] = false;
            }
            return;
        }
        var renamed = new ArrayList<Node>(Collections.nCopies(map.length, null));
        for (int i = 0; i < map.length; i++) {
            Node a = g.get(i);
            renamed.set(map[i], new Node(a.type(), a.value(), a.edges().stream().map(x -> x < 0 ? -1 : map[x]).toList()));
        }
        require(expected.equals(GraphTopology.canonicalize(renamed, map[root], new Limits(map.length, 2 * map.length, 9 * map.length))));
        permutations++;
    }
    public static void main(String[] args) {
        for (int n = 1; n <= 3; n++) {
            final int size = n;
            int total = (int) Math.pow(n + 1, 2 * n);
            for (int code = 0; code < total; code++) {
                int v = code;
                var g = new ArrayList<Node>();
                for (int i = 0; i < n; i++) {
                    int a = v % (n + 1) - 1; v /= n + 1;
                    int b = v % (n + 1) - 1; v /= n + 1;
                    g.add(new Node(1 + i % 2, i - 1, List.of(a, b)));
                }
                List<Node> before = List.copyOf(g);
                for (int root = 0; root < n; root++) {
                    final int r = root;
                    graphs++;
                    List<Node> want = oracle(g, root);
                    if (want == null) {
                        refuses(() -> GraphTopology.canonicalize(g, r, new Limits(size, 2 * size, 9 * size)));
                        rejected++;
                    } else {
                        require(want.equals(GraphTopology.canonicalize(g, root, new Limits(n, 2 * n, 9 * n))));
                        permute(g, root, want, new int[n], new boolean[n], 0);
                        refuses(() -> GraphTopology.canonicalize(g, r, new Limits(size, 2 * size - 1, 9 * size)));
                        refuses(() -> GraphTopology.canonicalize(g, r, new Limits(size, 2 * size, 9 * size - 1)));
                        budgets += 2;
                    }
                    require(before.equals(g));
                }
            }
        }
        var single = List.of(new Node(1, 0, List.of(-1, 0)));
        refuses(() -> GraphTopology.canonicalize(single, -1, new Limits(1, 2, 9))); negative++;
        refuses(() -> GraphTopology.canonicalize(single, 1, new Limits(1, 2, 9))); negative++;
        refuses(() -> GraphTopology.canonicalize(List.of(new Node(0, 0, List.of())), 0, new Limits(1, 2, 9))); negative++;
        refuses(() -> GraphTopology.canonicalize(List.of(new Node(1, 0, List.of(1))), 0, new Limits(1, 2, 9))); negative++;
        refuses(() -> GraphTopology.canonicalize(List.of(new Node(1, 0, List.of(-2))), 0, new Limits(1, 2, 9))); negative++;
        System.out.printf("graphs=%d rejected=%d renamings=%d budget_refusals=%d negative=%d%n", graphs, rejected, permutations, budgets, negative);
    }
}
