package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Exhaustive bounded abstract model, not a proof of the Java implementation. */
public final class DebugPortModelChecks {
    enum Stage { IDLE, EVALUATED, FAILED, RETURNED, THROWN }
    enum Fault { NONE, REOPEN, LEAK_DENIED, DUPLICATE_EVAL, CHANGED_VALUE, RETAIN_ON_CLOSE, ADMIT_FAILED, OVERFLOW }
    record Producer(Stage stage, int evaluations, int value) { }
    record State(boolean enabled, boolean closed, List<Producer> producers,
                 List<Integer> queue, int admitted, int delivered) {
        State { producers = List.copyOf(producers); queue = List.copyOf(queue); }
    }
    record Config(boolean contextAllowed, int allowedMask, int capacity) { }
    record Edge(String operation, State state) { }
    record Node(State state, List<String> trace) { }
    record Result(int states, long transitions, String violation, List<String> trace) { }
    static final Producer IDLE = new Producer(Stage.IDLE, 0, 0);
    static int value(int id) { return id == 0 ? 42 : -7; }
    static boolean allowed(Config c, int id) { return c.contextAllowed && (c.allowedMask & (1 << id)) != 0; }
    static State withProducer(State s, int id, Producer p, List<Integer> queue, int admitted) {
        var ps = new ArrayList<>(s.producers); ps.set(id, p);
        return new State(s.enabled, s.closed, ps, queue, admitted, s.delivered);
    }
    static List<Edge> successors(Config c, State s, Fault fault) {
        var out = new ArrayList<Edge>();
        if (c.contextAllowed && !s.enabled && (!s.closed || fault == Fault.REOPEN))
            out.add(new Edge("enable", new State(true, s.closed, s.producers, s.queue, s.admitted, s.delivered)));
        if (!s.closed) out.add(new Edge("close", new State(false, true, s.producers,
                fault == Fault.RETAIN_ON_CLOSE ? s.queue : List.of(), s.admitted, s.delivered)));
        if (s.enabled && !s.closed && !s.queue.isEmpty()) {
            int id = s.queue.getFirst();
            out.add(new Edge("poll " + id, new State(true, false, s.producers,
                    s.queue.subList(1, s.queue.size()), s.admitted, s.delivered | (1 << id))));
        }
        for (int id = 0; id < s.producers.size(); id++) {
            Producer p = s.producers.get(id);
            if (p.stage == Stage.IDLE) {
                out.add(new Edge("evaluate " + id, withProducer(s, id,
                        new Producer(Stage.EVALUATED, 1, value(id)), s.queue, s.admitted)));
                out.add(new Edge("fail " + id, withProducer(s, id,
                        new Producer(Stage.FAILED, 1, 0), s.queue, s.admitted)));
            } else if (p.stage == Stage.EVALUATED || p.stage == Stage.FAILED) {
                boolean success = p.stage == Stage.EVALUATED;
                Producer done = new Producer(success ? Stage.RETURNED : Stage.THROWN,
                        p.evaluations + (fault == Fault.DUPLICATE_EVAL ? 1 : 0),
                        success && fault == Fault.CHANGED_VALUE ? p.value + 1 : p.value);
                // Dropping is permitted even with space (tryLock contention).
                out.add(new Edge("finish/drop " + id, withProducer(s, id, done, s.queue, s.admitted)));
                if ((success || fault == Fault.ADMIT_FAILED) && s.enabled && !s.closed
                        && (allowed(c, id) || fault == Fault.LEAK_DENIED)
                        && (s.queue.size() < c.capacity || fault == Fault.OVERFLOW)) {
                    var queue = new ArrayList<>(s.queue); queue.add(id);
                    out.add(new Edge("finish/admit " + id, withProducer(s, id, done, queue, s.admitted | (1 << id))));
                }
            }
        }
        return out;
    }
    static String invariant(Config c, State s) {
        if (s.closed && (s.enabled || !s.queue.isEmpty())) return "closed port resurrected or retains records";
        if (!c.contextAllowed && s.enabled) return "denied context enabled";
        if (s.queue.size() > c.capacity) return "capacity exceeded";
        if ((s.delivered & ~s.admitted) != 0) return "delivery without admission";
        Set<Integer> unique = new HashSet<>();
        for (int id : s.queue) {
            if (!unique.add(id) || (s.delivered & (1 << id)) != 0) return "duplicate queued/delivered record";
            if ((s.admitted & (1 << id)) == 0) return "unadmitted queued record";
        }
        for (int id = 0; id < s.producers.size(); id++) {
            Producer p = s.producers.get(id);
            if (p.evaluations != (p.stage == Stage.IDLE ? 0 : 1)) return "operand evaluation count";
            if ((p.stage == Stage.EVALUATED || p.stage == Stage.RETURNED) && p.value != value(id)) return "value changed";
            if ((s.admitted & (1 << id)) != 0 && (!allowed(c, id) || p.stage != Stage.RETURNED))
                return "unauthorized or failed operand admission";
        }
        return null;
    }
    static Result explore(Config c, Fault fault) {
        var start = new State(false, false, List.of(IDLE, IDLE), List.of(), 0, 0);
        var pending = new ArrayDeque<Node>(); pending.add(new Node(start, List.of()));
        var seen = new HashSet<State>(); seen.add(start);
        long transitions = 0;
        while (!pending.isEmpty()) {
            Node node = pending.removeFirst();
            String failure = invariant(c, node.state);
            if (failure != null) return new Result(seen.size(), transitions, failure, node.trace);
            for (Edge edge : successors(c, node.state, fault)) {
                transitions++;
                if (seen.add(edge.state)) {
                    var trace = new ArrayList<>(node.trace); trace.add(edge.operation);
                    pending.addLast(new Node(edge.state, List.copyOf(trace)));
                }
            }
        }
        return new Result(seen.size(), transitions, null, List.of());
    }
    public static void main(String[] args) {
        long states = 0, transitions = 0; int configurations = 0;
        for (boolean context : List.of(false, true)) for (int mask = 0; mask < 4; mask++) for (int cap = 1; cap <= 2; cap++) {
            Result r = explore(new Config(context, mask, cap), Fault.NONE);
            if (r.violation != null) throw new AssertionError(r);
            states += r.states; transitions += r.transitions; configurations++;
        }
        int detected = 0;
        for (Fault fault : Fault.values()) if (fault != Fault.NONE) {
            Result witness = null;
            for (int mask = 0; mask < 4; mask++) {
                Result r = explore(new Config(true, mask, 1), fault);
                if (r.violation != null) { witness = r; break; }
            }
            if (witness == null) throw new AssertionError("undetected mutation " + fault);
            System.out.println(fault + ": " + witness.violation + " via " + witness.trace); detected++;
        }
        System.out.printf("bounded model: %d configurations, %d reachable states, %d transitions, %d/%d mutations detected%n",
                configurations, states, transitions, detected, Fault.values().length - 1);
    }
}
