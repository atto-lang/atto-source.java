import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.ArrayList;

/** Finite CFG certificate reference; no claim about source-to-CFG soundness. */
public final class VerifyRecoveryPostconditions {
    static final int STATES = 4, NODES = 3, SIZE = STATES * NODES;
    enum Kind { WORK, RESOLVE, DELEGATE, FAIL }
    record Edge(int from, int to) {} // vertices encode program point and finite state
    record Graph(List<Kind> kinds, List<Edge> edges, int pre, int post) {
        Graph {
            kinds = List.copyOf(kinds);
            edges = List.copyOf(edges);
            if (kinds.size() != NODES || kinds.get(0) != Kind.WORK || edges.size() > SIZE * SIZE
                    || pre <= 0 || pre >= 16 || post < 0 || post >= 16)
                throw new IllegalArgumentException("invalid model");
            var seen = new java.util.HashSet<Edge>();
            for (Edge e : edges) {
                if (e.from() < 0 || e.from() >= SIZE || e.to() < 0 || e.to() >= SIZE
                        || kinds.get(e.from() / STATES) != Kind.WORK || !seen.add(e))
                    throw new IllegalArgumentException("invalid edge");
            }
        }
        String digest() {
            // Closed, unambiguous, deterministic encoding; not a production ABI.
            StringBuilder s = new StringBuilder("atto-recovery-finite-v1|");
            kinds.forEach(k -> s.append(k.name()).append('|'));
            s.append(pre).append('|').append(post).append('|');
            edges.stream().sorted(java.util.Comparator.comparingInt(Edge::from).thenComparingInt(Edge::to))
                    .forEach(e -> s.append(e.from()).append(':').append(e.to()).append(';'));
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(s.toString().getBytes(StandardCharsets.US_ASCII)));
            } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        }
        boolean goodExit(int v) {
            return kinds.get(v / STATES) == Kind.RESOLVE && (post & (1 << (v % STATES))) != 0;
        }
    }
    record Receipt(String digest, List<Integer> ranks) {
        Receipt { ranks = List.copyOf(ranks); }
    }
    // Independent checker: -1 outside invariant; nonnegative ranks inside.
    // All admissible starts covered; all nondeterministic steps stay inside and
    // strictly decrease rank; every terminal is a satisfying local resolution.
    static boolean check(Graph g, Receipt receipt) {
        if (receipt == null || !g.digest().equals(receipt.digest()) || receipt.ranks().size() != SIZE)
            return false;
        List<Integer> rank = receipt.ranks();
        for (int v = 0; v < SIZE; v++) {
            int r = rank.get(v);
            if (r < -1 || r >= SIZE) return false;
            if (v < STATES && (g.pre() & (1 << v)) != 0 && r < 0) return false;
            if (r < 0) continue;
            if (g.kinds().get(v / STATES) != Kind.WORK) {
                if (!g.goodExit(v) || r != 0) return false;
                continue;
            }
            boolean outgoing = false;
            for (Edge e : g.edges()) if (e.from() == v) {
                outgoing = true;
                int next = rank.get(e.to());
                if (next < 0 || next >= r) return false;
            }
            if (!outgoing) return false;
        }
        return true;
    }
    // Candidate producer: backward least fixed point, not trusted by checker.
    static Receipt propose(Graph g) {
        int[] ranks = new int[SIZE];
        Arrays.fill(ranks, -1);
        for (int v = 0; v < SIZE; v++) if (g.goodExit(v)) ranks[v] = 0;
        for (int round = 1; round < SIZE; round++) {
            int[] previous = ranks.clone();
            for (int v = 0; v < SIZE; v++) {
                if (previous[v] >= 0 || g.kinds().get(v / STATES) != Kind.WORK) continue;
                boolean has = false, all = true;
                for (Edge e : g.edges()) if (e.from() == v) {
                    has = true;
                    if (previous[e.to()] < 0) all = false;
                }
                if (has && all) ranks[v] = round;
            }
        }
        return new Receipt(g.digest(), Arrays.stream(ranks).boxed().toList());
    }
    // Third algorithm: explicit depth-first exploration, cycles fail even if
    // an exit is available. No fairness assumption or forced branch choice.
    static boolean allPaths(Graph g, int v, int path) {
        if ((path & (1 << v)) != 0) return false;
        if (g.kinds().get(v / STATES) != Kind.WORK) return g.goodExit(v);
        boolean has = false;
        for (Edge e : g.edges()) if (e.from() == v) {
            has = true;
            if (!allPaths(g, e.to(), path | (1 << v))) return false;
        }
        return has;
    }
    static boolean oracle(Graph g) {
        for (int v = 0; v < STATES; v++)
            if ((g.pre() & (1 << v)) != 0 && !allPaths(g, v, 0)) return false;
        return true;
    }
    static Graph graph(int edges, int offset, int pre, int post, Kind end) {
        var list = new ArrayList<Edge>();
        for (int from = 0; from < 2; from++) for (int to = 0; to < NODES; to++)
            if ((edges & (1 << (from * NODES + to))) != 0)
                for (int state = 0; state < STATES; state++)
                    list.add(new Edge(from * STATES + state, to * STATES + (state + offset + to) % STATES));
        return new Graph(List.of(Kind.WORK, Kind.WORK, end), list, pre, post);
    }
    static void require(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    static Receipt change(Graph g, Receipt r, int v, int value) {
        var ranks = new ArrayList<>(r.ranks()); ranks.set(v, value);
        return new Receipt(g.digest(), ranks);
    }
    public static void main(String[] args) {
        require(args.length == 0, "no arguments");
        int cases = 0, accepted = 0;
        for (int edges = 0; edges < 64; edges++) for (int offset = 0; offset < STATES; offset++)
            for (int pre = 1; pre < 16; pre++) for (int post = 0; post < 16; post++) {
                Graph g = graph(edges, offset, pre, post, Kind.RESOLVE);
                boolean got = check(g, propose(g));
                require(got == oracle(g), "certificate/oracle mismatch " + edges + "/" + offset + "/" + pre + "/" + post);
                cases++; if (got) accepted++;
            }
        Graph g = graph(4, 0, 1, 4, Kind.RESOLVE); // start state 0 -> resolve state 2
        Receipt r = propose(g);
        require(check(g, r), "positive control");
        require(!check(graph(4, 0, 1, 8, Kind.RESOLVE), r), "stale postcondition receipt");
        require(!check(graph(5, 0, 1, 4, Kind.RESOLVE), r), "stale graph receipt");
        require(!check(graph(36, 0, 1, 4, Kind.RESOLVE), r), "stale even if changed edge is unreachable");
        require(!check(changeGraph(g, Kind.DELEGATE), new Receipt(changeGraph(g, Kind.DELEGATE).digest(), r.ranks())), "delegation not resolution");
        require(!check(changeGraph(g, Kind.FAIL), new Receipt(changeGraph(g, Kind.FAIL).digest(), r.ranks())), "failure not resolution");
        require(!check(g, change(g, r, 0, -1)), "missing entry");
        require(!check(g, change(g, r, 10, -1)), "missing successor");
        require(!check(g, change(g, r, 0, 0)), "nondecreasing rank");
        require(!check(g, change(g, r, 0, SIZE)), "out of range rank");
        require(!check(g, new Receipt(g.digest(), List.of())), "truncated receipt");
        Graph cycle = graph(5, 0, 1, 15, Kind.RESOLVE);
        require(!check(cycle, propose(cycle)), "cycle with exit");
        require(!check(graph(0, 0, 1, 15, Kind.RESOLVE), propose(graph(0, 0, 1, 15, Kind.RESOLVE))), "dead end");
        Graph dead = graph(0, 0, 1, 15, Kind.RESOLVE);
        require(!check(dead, change(dead, propose(dead), 0, 1)), "forged dead-end certificate");
        boolean emptyRejected = false;
        try { graph(4, 0, 0, 15, Kind.RESOLVE); } catch (IllegalArgumentException expected) { emptyRejected = true; }
        require(emptyRejected, "vacuous precondition");
        var reordered = new ArrayList<>(g.edges()); java.util.Collections.reverse(reordered);
        require(check(new Graph(g.kinds(), reordered, g.pre(), g.post()), r), "canonical edge ordering");
        System.out.println("PASS " + cases + " finite recovery certificates (" + accepted + " admitted), 16 controls");
    }
    static Graph changeGraph(Graph g, Kind end) {
        return new Graph(List.of(Kind.WORK, Kind.WORK, end), g.edges(), g.pre(), g.post());
    }
}
