package dev.oreslang.compiler;

import java.util.*;

/** Full-string scalar language. No host regex engine or backtracking. */
final class RegexAutomatonV1 {
    static final String BAD = "E_REGEX_SYNTAX";
    static final String LIMIT = "E_REGEX_BUDGET";
    static void require(boolean ok, String code) {
        if (!ok) throw new IllegalArgumentException(code);
    }

    sealed interface Expr permits Atom, Seq, Alt, Repeat {}
    private record Range(int lo, int hi) {}
    private record Atom(List<Range> ranges, boolean negate) implements Expr {}
    private record Seq(List<Expr> parts) implements Expr {}
    private record Alt(List<Expr> choices) implements Expr {}
    private record Repeat(Expr body, int min, int max) implements Expr {}
    record Plan(int[] cuts, int[] rows, long[] results) {}

    private final int[] input;
    private int at;
    private RegexAutomatonV1(String source) { input = source.codePoints().toArray(); }
    private int peek() { return at < input.length ? input[at] : -1; }
    private int take() { require(peek() >= 0, BAD); return input[at++]; }
    private boolean eat(int c) {
        if (peek() != c) return false;
        at++;
        return true;
    }
    private int bound() {
        int start = at, n = 0;
        while (peek() >= '0' && peek() <= '9') {
            n = n * 10 + take() - '0';
            require(n <= 128, LIMIT);
        }
        require(at != start, BAD);
        return n;
    }
    static Expr parse(String source) {
        var reader = new RegexAutomatonV1(source);
        Expr expr = reader.expression(0);
        require(reader.peek() < 0, BAD);
        return expr;
    }
    private Expr expression(int depth) {
        require(depth <= 24, LIMIT);
        List<Expr> choices = new ArrayList<>();
        do {
            List<Expr> parts = new ArrayList<>();
            while (peek() >= 0 && peek() != ')' && peek() != '|') {
                Expr expr = atom(depth);
                int min, max;
                if (eat('*')) { min = 0; max = -1; }
                else if (eat('+')) { min = 1; max = -1; }
                else if (eat('?')) { min = 0; max = 1; }
                else if (eat('{')) {
                    min = bound();
                    max = eat(',') ? (peek() == '}' ? -1 : bound()) : min;
                    require(eat('}') && (max < 0 || min <= max), BAD);
                } else {
                    parts.add(expr);
                    continue;
                }
                eat('?'); // Lazy and greedy have identical Boolean acceptance.
                parts.add(new Repeat(expr, min, max));
            }
            choices.add(new Seq(parts));
        } while (eat('|'));
        return new Alt(choices);
    }
    private Expr atom(int depth) {
        int c = take();
        if (c == '(') {
            if (eat('?')) require(eat(':'), "E_REGEX_UNSUPPORTED");
            Expr e = expression(depth + 1);
            require(eat(')'), BAD);
            return e;
        }
        if (c == '[') {
            boolean negate = eat('^');
            List<Range> ranges = new ArrayList<>();
            while (!eat(']')) {
                int lo = take(), hi = lo;
                if (peek() == '-' && at + 1 < input.length && input[at+1] != ']') {
                    at++;
                    hi = take();
                }
                require(lo != '\\' && hi != '\\', "E_REGEX_UNSUPPORTED");
                require(lo <= hi, BAD);
                ranges.add(new Range(lo, hi));
            }
            require(!ranges.isEmpty(), BAD);
            return new Atom(ranges, negate);
        }
        if (c == '.') return new Atom(List.of(new Range(10, 10), new Range(13, 13)), true);
        if (c == '\\') {
            c = take();
            if (c == 'd') return new Atom(List.of(new Range('0','9')), false);
            require(c >= 33 && c <= 126 && !Character.isLetterOrDigit(c), "E_REGEX_UNSUPPORTED");
        } else require("^$*+?{}".indexOf(c) < 0, BAD);
        return new Atom(List.of(new Range(c, c)), false);
    }

    private static final class State {
        final List<Integer> epsilon = new ArrayList<>();
        Atom atom;
        int target;
        int arm = -1;
    }
    private static final class Graph {
        final List<State> nodes = new ArrayList<>();
        final TreeSet<Integer> cuts = new TreeSet<>(List.of(0, 0xe000));
        int work = 1_000_000;
        void charge() { require(--work >= 0, LIMIT); }
        int node() {
            require(nodes.size() < 512, LIMIT);
            nodes.add(new State());
            return nodes.size() - 1;
        }
        void edge(int a, int b) {
            charge();
            nodes.get(a).epsilon.add(b);
        }
        void link(Expr e, int a, int b) {
            charge();
            switch (e) {
                case Atom atom -> {
                    int start = node();
                    edge(a, start);
                    State s = nodes.get(start);
                    s.atom = atom;
                    s.target = b;
                    for (Range r : atom.ranges) {
                        cuts.add(r.lo);
                        if (r.hi < 0x10ffff) cuts.add(r.hi + 1);
                    }
                }
                case Seq seq -> {
                    int q = a;
                    for (Expr part : seq.parts) {
                        int next = node();
                        link(part, q, next);
                        q = next;
                    }
                    edge(q, b);
                }
                case Alt alt -> {
                    for (Expr branch : alt.choices) link(branch, a, b);
                }
                case Repeat r -> {
                    // Never loop back into a sibling arm's shared start.
                    int q = node();
                    edge(a, q);
                    for (int k = 0; k < r.min; k++) {
                        int next = node();
                        link(r.body, q, next);
                        q = next;
                    }
                    edge(q, b);
                    if (r.max < 0) {
                        int next = node();
                        link(r.body, q, next);
                        edge(next, q);
                    } else for (int k = r.min; k < r.max; k++) {
                        int next = node();
                        link(r.body, q, next);
                        q = next;
                        edge(q, b);
                    }
                }
            }
        }
        BitSet close(BitSet set) {
            ArrayDeque<Integer> todo = new ArrayDeque<>();
            for (int i = set.nextSetBit(0); i >= 0; i = set.nextSetBit(i+1)) todo.add(i);
            while (!todo.isEmpty()) {
                charge();
                for (int dest : nodes.get(todo.remove()).epsilon) {
                    charge();
                    if (!set.get(dest)) {
                        set.set(dest);
                        todo.add(dest);
                    }
                }
            }
            return set;
        }
        BitSet step(BitSet current, int scalar) {
            BitSet next = new BitSet();
            for (int i = current.nextSetBit(0); i >= 0; i = current.nextSetBit(i+1)) {
                charge();
                State s = nodes.get(i);
                if (s.atom == null) continue;
                boolean hit = false;
                for (Range r : s.atom.ranges) {
                    charge();
                    if (scalar >= r.lo && scalar <= r.hi) { hit = true; break; }
                }
                if (hit != s.atom.negate) next.set(s.target);
            }
            return close(next);
        }
    }

    static Plan compile(List<Expr> arms, List<Long> values, Long fallback, boolean first) {
        Graph g = new Graph();
        g.node();
        for (int i = 0; i < arms.size(); i++) {
            int end = g.node();
            g.nodes.get(end).arm = i;
            g.link(arms.get(i), 0, end);
        }
        int[] cuts = g.cuts.stream().mapToInt(Integer::intValue)
                .filter(cp -> cp < 0xd800 || cp >= 0xe000).toArray();
        var states = new ArrayList<BitSet>();
        var ids = new HashMap<BitSet,Integer>();
        var start = new BitSet();
        start.set(0);
        states.add(g.close(start));
        ids.put(start, 0); // Interned sets are immutable from here.
        long[] output = new long[512];
        int[] rows = new int[16384];
        BitSet seen = new BitSet();
        for (int q = 0; q < states.size(); q++) {
            BitSet current = states.get(q);
            int win = arms.size();
            for (int i = current.nextSetBit(0); i >= 0; i = current.nextSetBit(i+1)) {
                int arm = g.nodes.get(i).arm;
                if (arm < 0) continue;
                require(first || win == arms.size(), "E_REGEX_OVERLAP");
                win = Math.min(win, arm);
            }
            seen.set(win);
            require(win < arms.size() || fallback != null, "E_REGEX_COVERAGE");
            output[q] = win < arms.size() ? values.get(win) : fallback;
            for (int col = 0; col < cuts.length; col++) {
                BitSet next = g.step(current, cuts[col]);
                Integer target = ids.get(next);
                if (target == null) {
                    target = states.size();
                    require(target < 512 && (target + 1) * cuts.length <= rows.length, "E_REGEX_PROOF_BUDGET");
                    ids.put(next, target);
                    states.add(next);
                }
                rows[q * cuts.length + col] = target;
            }
        }
        require(seen.cardinality() == arms.size() + (fallback == null ? 0 : 1), "E_REGEX_UNREACHABLE");
        return new Plan(cuts, Arrays.copyOf(rows, states.size()*cuts.length), Arrays.copyOf(output, states.size()));
    }
}
