import java.util.*;

/** Exhaustive reachable-state check of the historical host-only receipt gate. */
public final class ProxyReceiptGateModelProbe {
    private static final ProxyReceiptGateV1.Identity ID =
            new ProxyReceiptGateV1.Identity(1, 11, 12, 13, 14, 15, 16, 17, 18);
    private record State(int stage, int outcome, boolean inbox, boolean result) {}
    private record Edge(boolean accepted, State next) {}
    private static final State INITIAL = new State(0, 0, false, false);
    // Columns: ADMITTED, STARTED, PROCESSED, DURABLE_INBOX, DURABLE_RESULT,
    //          REJECTED, FAILED, INDETERMINATE. Rows: stage before receipt.
    private static final String[] ALLOWED = {"10000101", "11010011", "11110011", "11111000"};
    private static Edge expected(State s, int event, boolean correlated) {
        if (!correlated || event < 0 || s.outcome != 0 || ALLOWED[s.stage].charAt(event) != '1') {
            return new Edge(false, s);
        }
        int stage = event < 3 ? Math.max(s.stage, event + 1) : s.stage;
        int outcome = event >= 5 ? event - 4 : s.outcome;
        return new Edge(true, new State(stage, outcome, s.inbox || event == 3, s.result || event == 4));
    }
    private static State snapshot(ProxyReceiptGateV1 gate) {
        State s = new State(gate.stage().ordinal(), gate.outcome().ordinal(), gate.durable_inbox(), gate.durable_result());
        require(gate.destination_admitted() == (s.stage >= 1), "admission getter");
        require(!s.inbox || s.stage >= 1, "inbox before admission");
        require(!s.result || s.stage == 3, "result before processing");
        return s;
    }
    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    private static ProxyReceiptGateV1.Identity changed(int field, long value) {
        long[] v = {1,11,12,13,14,15,16,17,18};
        v[field] = value;
        return new ProxyReceiptGateV1.Identity((int)v[0],v[1],v[2],v[3],v[4],v[5],v[6],v[7],v[8]);
    }
    public static void main(String[] args) {
        var events = ProxyReceiptGateV1.Event.values();
        require(events.length == 8 && ProxyReceiptGateV1.Stage.values().length == 4
                && ProxyReceiptGateV1.Outcome.values().length == 4, "model enum coverage");
        Map<State,List<Integer>> seen = new LinkedHashMap<>();
        ArrayDeque<State> queue = new ArrayDeque<>();
        seen.put(INITIAL,List.of()); queue.add(INITIAL);
        int edges = 0, mismatches = 0, invalid = 0;
        while (!queue.isEmpty()) {
            State s = queue.remove();
            for (int e = 0; e < events.length; e++) {
                ProxyReceiptGateV1 gate = new ProxyReceiptGateV1(ID);
                for (int w : seen.get(s)) require(gate.apply_verified(ID,events[w]),"witness replay");
                require(snapshot(gate).equals(s),"witness state");
                for (int f = 0; f < 9; f++) {
                    require(!gate.apply_verified(changed(f,99),events[e]),"wrong identity field " + f);
                    require(snapshot(gate).equals(s),"mismatch mutated state");
                    mismatches++;
                }
                require(!gate.apply_verified(null,events[e]) && snapshot(gate).equals(s),"null identity");
                require(!gate.apply_verified(ID,null) && snapshot(gate).equals(s),"null event");
                Edge x = expected(s,e,true);
                require(gate.apply_verified(ID,events[e]) == x.accepted,"acceptance " + s + " " + events[e]);
                require(snapshot(gate).equals(x.next),"transition " + s + " " + events[e]);
                edges++;
                if (!seen.containsKey(x.next)) {
                    var witness = new ArrayList<>(seen.get(s)); witness.add(e);
                    seen.put(x.next,List.copyOf(witness)); queue.add(x.next);
                }
            }
        }
        for (int f = 0; f < 9; f++) for (long value : new long[]{0,-1}) {
            var bad = changed(f,value);
            for (var e : events) {
                var gate = new ProxyReceiptGateV1(bad);
                require(!bad.valid() && !gate.apply_verified(bad,e) && snapshot(gate).equals(INITIAL),"invalid expected identity");
                invalid++;
            }
        }
        System.out.printf("PROXY_RECEIPT_MODEL states=%d transitions=%d mismatches=%d invalid=%d%n",seen.size(),edges,mismatches,invalid);
    }
}
