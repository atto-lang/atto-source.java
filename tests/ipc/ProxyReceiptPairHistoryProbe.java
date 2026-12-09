import java.util.*;
import java.util.concurrent.*;

/** Bounded two-call history refinement; not a proof of arbitrary concurrency. */
public final class ProxyReceiptPairHistoryProbe {
    private static final ProxyReceiptGateV1.Identity ID =
            new ProxyReceiptGateV1.Identity(1, 11, 12, 13, 14, 15, 16, 17, 18);
    private static final ProxyReceiptGateV1.Event[] EVENTS = ProxyReceiptGateV1.Event.values();
    private record State(int stage, int outcome, boolean inbox, boolean result) {}
    private record Edge(boolean accepted, State state) {}
    private record History(boolean a, boolean b, State state) {}
    private static final State INIT = new State(0, 0, false, false);
    private static final String[] ADMIT = {"10000101", "11010011", "11110011", "11111000"};
    private static Edge step(State s, int e) {
        if (e >= 8 || s.outcome != 0 || ADMIT[s.stage].charAt(e) != '1') return new Edge(false, s);
        return new Edge(true, new State(e < 3 ? Math.max(s.stage, e + 1) : s.stage,
                e >= 5 ? e - 4 : s.outcome, s.inbox || e == 3, s.result || e == 4));
    }
    private static History serial(State s, int a, int b, boolean reverse) {
        Edge first = step(s, reverse ? b : a);
        Edge second = step(first.state, reverse ? a : b);
        return new History(reverse ? second.accepted : first.accepted,
                reverse ? first.accepted : second.accepted, second.state);
    }
    private static State snapshot(ProxyReceiptGateV1 g) {
        return new State(g.stage().ordinal(), g.outcome().ordinal(), g.durable_inbox(), g.durable_result());
    }
    private static boolean apply(ProxyReceiptGateV1 g, int e) {
        return e < 8 ? g.apply_verified(ID, EVENTS[e]) :
                e == 8 ? g.apply_verified(null, EVENTS[0]) : g.apply_verified(ID, null);
    }
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        require(EVENTS.length == 8 && ProxyReceiptGateV1.Stage.values().length == 4
                && ProxyReceiptGateV1.Outcome.values().length == 4, "enum coverage");
        Map<State,List<Integer>> witnesses = new LinkedHashMap<>();
        ArrayDeque<State> queue = new ArrayDeque<>();
        witnesses.put(INIT, List.of()); queue.add(INIT);
        while (!queue.isEmpty()) {
            State s = queue.remove();
            for (int e = 0; e < 8; e++) {
                State n = step(s,e).state;
                if (!witnesses.containsKey(n)) {
                    var w = new ArrayList<>(witnesses.get(s)); w.add(e);
                    witnesses.put(n,List.copyOf(w)); queue.add(n);
                }
            }
        }
        int pairs = 0, orderSensitive = 0, races = 0, impossible = 0;
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (var entry : witnesses.entrySet()) for (int a = 0; a < 10; a++) for (int b = 0; b < 10; b++) {
                State s = entry.getKey();
                History ab = serial(s,a,b,false), ba = serial(s,a,b,true);
                pairs++;
                if (!ab.equals(ba)) orderSensitive++;
                // A history that flips both outcomes but retains the final state is not always legal.
                History fabricated = new History(!ab.a,!ab.b,ab.state);
                if (!fabricated.equals(ab) && !fabricated.equals(ba)) impossible++;
                final int x = a, y = b;
                for (int trial = 0; trial < 4; trial++) {
                    var g = new ProxyReceiptGateV1(ID);
                    for (int e : entry.getValue()) require(apply(g,e), "witness");
                    require(snapshot(g).equals(s), "initial state");
                    var ready = new CountDownLatch(2);
                    var start = new CountDownLatch(1);
                    Future<Boolean> left = pool.submit(() -> { ready.countDown(); start.await(); return apply(g,x); });
                    Future<Boolean> right = pool.submit(() -> { ready.countDown(); start.await(); return apply(g,y); });
                    try { require(ready.await(5,TimeUnit.SECONDS), "worker readiness"); }
                    finally { start.countDown(); }
                    History actual = new History(left.get(5,TimeUnit.SECONDS),right.get(5,TimeUnit.SECONDS),snapshot(g));
                    require(actual.equals(ab) || actual.equals(ba), "nonserial history: " + s + " " + a + " " + b + " " + actual);
                    races++;
                }
            }
        }
        require(witnesses.size() == 19 && pairs == 1900 && races == 7600 && orderSensitive > 0 && impossible > 0, "coverage");
        System.out.printf("PROXY_PAIR_HISTORY states=%d pairs=%d order_sensitive=%d races=%d impossible_controls=%d%n",
                witnesses.size(),pairs,orderSensitive,races,impossible);
    }
}
