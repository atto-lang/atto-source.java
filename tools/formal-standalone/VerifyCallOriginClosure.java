import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Reference for may-reach explicit origins, not escaping effects or dispatch proof. */
public final class VerifyCallOriginClosure {
    enum Channel { THROW, RAISE, PANIC }
    enum Kind { DIRECT, TRAP, TASK_START, JOIN, UNRESOLVED }
    record Origin(int function, int site, Channel channel) {
        Origin { Objects.requireNonNull(channel); }
    }
    record Call(int caller, int site, Kind kind, int target) {
        Call { Objects.requireNonNull(kind); }
    }
    record Graph(int functions, List<Origin> origins, List<Call> calls) {
        Graph {
            origins = List.copyOf(origins); calls = List.copyOf(calls);
            if (functions < 1 || functions > 128 || origins.size() > 4096 || calls.size() > 4096)
                throw new IllegalArgumentException("graph budget");
            Set<Long> sites = new HashSet<>();
            for (Origin o : origins) validateSite(sites, functions, o.function(), o.site());
            for (Call c : calls) {
                validateSite(sites, functions, c.caller(), c.site());
                boolean known = c.kind() == Kind.DIRECT || c.kind() == Kind.TRAP;
                if (known ? c.target() < 0 || c.target() >= functions : c.target() != -1)
                    throw new IllegalArgumentException("unresolved or invalid target");
            }
        }
    }
    static void validateSite(Set<Long> sites, int functions, int f, int s) {
        if (f < 0 || f >= functions || s < 0 || s >= 4096 || !sites.add(((long) f << 32) | s))
            throw new IllegalArgumentException("duplicate or invalid site");
    }
    record Summary(List<Origin> origins, boolean encounteredGap) {
        Summary { origins = List.copyOf(origins); }
        boolean complete() { return false; }
    }
    // DIRECT and TRAP include evaluated callee origins, not claimed escapes.
    // A trap is an unresolved disposition; task start/join are not ordinary calls.
    static List<Summary> solve(Graph g) {
        int n = g.functions();
        var bits = new BitSet[n];
        var gap = new boolean[n];
        var parents = new ArrayList<List<Integer>>(n);
        for (int i = 0; i < n; i++) { bits[i] = new BitSet(); parents.add(new ArrayList<>()); }
        for (int i = 0; i < g.origins().size(); i++) bits[g.origins().get(i).function()].set(i);
        for (Call c : g.calls()) {
            if (c.kind() == Kind.DIRECT || c.kind() == Kind.TRAP) parents.get(c.target()).add(c.caller());
            if (c.kind() != Kind.DIRECT) gap[c.caller()] = true;
        }
        var queue = new ArrayDeque<Integer>();
        boolean[] queued = new boolean[n];
        for (int i = 0; i < n; i++) { queue.add(i); queued[i] = true; }
        while (!queue.isEmpty()) {
            int target = queue.removeFirst(); queued[target] = false;
            for (int caller : parents.get(target)) {
                int before = bits[caller].cardinality();
                boolean oldGap = gap[caller];
                bits[caller].or(bits[target]); gap[caller] |= gap[target];
                if ((bits[caller].cardinality() != before || oldGap != gap[caller]) && !queued[caller]) {
                    queue.add(caller); queued[caller] = true;
                }
            }
        }
        var result = new ArrayList<Summary>();
        for (int i = 0; i < n; i++) {
            var os = new ArrayList<Origin>();
            for (int b = bits[i].nextSetBit(0); b >= 0; b = bits[i].nextSetBit(b + 1)) os.add(g.origins().get(b));
            result.add(new Summary(os, gap[i]));
        }
        return List.copyOf(result);
    }
    // Independent forward reachability oracle, never uses the solver's parents.
    static Summary oracle(Graph g, int root) {
        var seen = new HashSet<Integer>();
        var queue = new ArrayDeque<Integer>();
        seen.add(root); queue.add(root); boolean gap = false;
        while (!queue.isEmpty()) {
            int f = queue.remove();
            for (Call c : g.calls()) if (c.caller() == f) {
                if (c.kind() != Kind.DIRECT) gap = true;
                if ((c.kind() == Kind.DIRECT || c.kind() == Kind.TRAP) && seen.add(c.target())) queue.add(c.target());
            }
        }
        return new Summary(g.origins().stream().filter(o -> seen.contains(o.function())).toList(), gap);
    }
    static void require(boolean b, String msg) { if (!b) throw new AssertionError(msg); }
    static void rejected(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid graph accepted");
    }
    public static void main(String[] args) {
        int checks = 0;
        for (int edges = 0; edges < 512; edges++) for (int origins = 0; origins < 8; origins++)
            for (int gaps = 0; gaps < 8; gaps++) {
                var os = new ArrayList<Origin>(); var cs = new ArrayList<Call>();
                for (int f = 0; f < 3; f++) {
                    if ((origins & (1 << f)) != 0) {
                        os.add(new Origin(f, 0, Channel.THROW)); os.add(new Origin(f, 1, Channel.THROW));
                        os.add(new Origin(f, 2, Channel.RAISE)); os.add(new Origin(f, 3, Channel.PANIC));
                    }
                    if ((gaps & (1 << f)) != 0) cs.add(new Call(f, 4, Kind.UNRESOLVED, -1));
                    for (int t = 0; t < 3; t++) if ((edges & (1 << (f * 3 + t))) != 0)
                        cs.add(new Call(f, 5 + t, Kind.DIRECT, t));
                }
                Graph g = new Graph(3, os, cs); var got = solve(g);
                for (int f = 0; f < 3; f++) {
                    require(got.get(f).equals(oracle(g, f)) && !got.get(f).complete(), "closure mismatch"); checks++;
                }
            }
        var origin = new Origin(1, 0, Channel.THROW);
        for (Kind k : Kind.values()) {
            int target = k == Kind.DIRECT || k == Kind.TRAP ? 1 : -1;
            var row = solve(new Graph(2, List.of(origin), List.of(new Call(0, 0, k, target)))).getFirst();
            require(row.origins().equals(target == 1 ? List.of(origin) : List.of()), "boundary reachability");
            require(row.encounteredGap() == (k != Kind.DIRECT) && !row.complete(), "boundary gap");
        }
        rejected(() -> new Graph(2, List.of(origin), List.of(new Call(0, 0, Kind.DIRECT, 2))));
        rejected(() -> new Graph(2, List.of(origin), List.of(new Call(0, 0, Kind.JOIN, 1))));
        rejected(() -> new Graph(2, List.of(origin, origin), List.of()));
        rejected(() -> new Graph(2, List.of(origin), List.of(new Call(1, 0, Kind.DIRECT, 0))));
        rejected(() -> new Graph(129, List.of(), List.of()));
        require(!solve(new Graph(1, List.of(), List.of())).getFirst().complete(), "empty not proof");
        System.out.println("PASS " + checks + " bounded closure rows and 16 controls (reference only)");
    }
}
