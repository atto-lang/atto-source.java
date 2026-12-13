package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Exhaustive bounded differential replay of actual host ledger operations. */
public final class ProtocolSessionLedgerV1Refinement {
    record Opened() { }
    record Closed() { }
    enum Op { OPEN, CLOSE, ADMIT, COMMIT, REPLY, WRONG_REPLY, CANCEL, COMPLETE, ABORT, RESTART }
    record Event(int slot, Op op) { }
    // 0 owned unopened; 1..3 open pending; 4 owned opened;
    // 5..7 close pending; 8 owned closed; 9 retired.
    record State(int a, int b, int generation) { }
    record Outcome(State state, boolean accepted) { }
    record Work(State state, List<Event> trace) { }
    static Outcome oracle(State s, Event e) {
        if (e.op() == Op.RESTART) {
            return new Outcome(new State(9, 9, Math.min(2, s.generation() + 1)), s.generation() == 0);
        }
        int old = e.slot() == 0 ? s.a() : s.b();
        int next = switch (e.op()) {
            case OPEN -> old == 0 ? 1 : old;
            case CLOSE -> old == 4 ? 5 : old;
            case ADMIT -> old == 1 || old == 5 ? old + 1 : old;
            case COMMIT -> old == 2 || old == 6 ? old + 1 : old;
            case REPLY -> old == 3 || old == 7 ? old + 1 : old;
            case WRONG_REPLY -> old;
            case CANCEL -> old >= 1 && old <= 3 || old >= 5 && old <= 7 ? 9 : old;
            case COMPLETE -> old == 8 ? 9 : old;
            case ABORT -> old == 0 || old == 4 || old == 8 ? 9 : old;
            case RESTART -> throw new AssertionError();
        };
        return new Outcome(e.slot() == 0 ? new State(next, s.b(), s.generation()) :
                new State(s.a(), next, s.generation()), next != old);
    }
    static final class Replay {
        final ProtocolSessionLedgerV1 ledger = new ProtocolSessionLedgerV1("Unopened", "Closed", 2, 2,
                new ProtocolSessionLedgerV1.Rule("Unopened", "Open", "Opened", Opened.class),
                new ProtocolSessionLedgerV1.Rule("Opened", "Close", "Closed", Closed.class));
        final ProtocolSessionLedgerV1.Handle[] handles = {ledger.open().orElseThrow(), ledger.open().orElseThrow()};
        final ProtocolSessionLedgerV1.Pending[] pending = new ProtocolSessionLedgerV1.Pending[2];
        final boolean[] closing = new boolean[2];
        boolean apply(Event e, State before) {
            int i = e.slot();
            return switch (e.op()) {
                case OPEN, CLOSE -> {
                    var p = ledger.prepare(handles[i], e.op() == Op.OPEN ? "Open" : "Close");
                    if (p.isPresent()) { pending[i] = p.get(); closing[i] = e.op() == Op.CLOSE; }
                    yield p.isPresent();
                }
                case ADMIT -> ledger.admit(pending[i]);
                case COMMIT -> ledger.commit(pending[i]);
                case REPLY -> {
                    var h = ledger.reply(pending[i], closing[i] ? new Closed() : new Opened());
                    if (h.isPresent()) {
                        if (!h.get().state().equals(closing[i] ? "Closed" : "Opened")) throw new AssertionError("successor");
                        handles[i] = h.get();
                    }
                    yield h.isPresent();
                }
                case WRONG_REPLY -> ledger.reply(pending[i], closing[i] ? new Opened() : new Closed()).isPresent();
                case CANCEL -> {
                    int old = i == 0 ? before.a() : before.b();
                    var expected = switch (old) {
                        case 1, 5 -> ProtocolSessionLedgerV1.Cancellation.NOT_ADMITTED;
                        case 2, 6 -> ProtocolSessionLedgerV1.Cancellation.OUTCOME_UNKNOWN;
                        case 3, 7 -> ProtocolSessionLedgerV1.Cancellation.COMMITTED;
                        default -> ProtocolSessionLedgerV1.Cancellation.REJECTED;
                    };
                    var actual = ledger.cancelOutcome(pending[i]);
                    if (actual != expected) throw new AssertionError("cancellation outcome: " + before + " / " + e);
                    yield actual != ProtocolSessionLedgerV1.Cancellation.REJECTED;
                }
                case COMPLETE -> ledger.complete(handles[i]);
                case ABORT -> ledger.abort(handles[i]);
                case RESTART -> ledger.restart();
            };
        }
    }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("ledger boundary");
    }
    private static ProtocolSessionLedgerV1.Rule rule(String from, String request, String to) {
        return new ProtocolSessionLedgerV1.Rule(from, request, to, Opened.class);
    }
    private static void rejects(String initial, String terminal, ProtocolSessionLedgerV1.Rule edge) {
        try {
            new ProtocolSessionLedgerV1(initial, terminal, 2, 3, edge);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("empty graph name admitted");
    }
    private static void boundary() {
        rejects("", "Closed", rule("Unopened", "Open", "Opened"));
        rejects("Unopened", "", rule("Unopened", "Open", "Opened"));
        rejects("Unopened", "Closed", rule("", "Open", "Opened"));
        rejects("Unopened", "Closed", rule("Unopened", "", "Opened"));
        rejects("Unopened", "Closed", rule("Unopened", "Open", ""));
        var l = new ProtocolSessionLedgerV1("Unopened", "Closed", 2, 3,
                rule("Unopened", "Open", "Opened"),
                rule("Opened", "Read", "Opened"),
                new ProtocolSessionLedgerV1.Rule("Opened", "Close", "Closed", Closed.class));
        var oldHandle = l.open().orElseThrow();
        var old = l.prepare(oldHandle, "Open").orElseThrow();
        check(l.admit(old) && l.commit(old) && l.restart());
        var fresh = l.open().orElseThrow();
        var pending = l.prepare(fresh, "Open").orElseThrow();
        check(l.admit(pending) && l.commit(pending));
        check(l.reply(old, new Opened()).isEmpty());
        check(l.cancelOutcome(old) == ProtocolSessionLedgerV1.Cancellation.REJECTED);
        check(l.prepare(oldHandle, "Open").isEmpty());
        var opened = l.reply(pending, new Opened()).orElseThrow();
        var read = l.prepare(opened, "Read").orElseThrow();
        check(l.admit(read) && l.commit(read));
        check(l.reply(pending, new Opened()).isEmpty());
        var afterRead = l.reply(read, new Opened()).orElseThrow();
        var close = l.prepare(afterRead, "Close").orElseThrow();
        check(l.admit(close) && l.commit(close));
        check(l.reply(read, new Opened()).isEmpty());
        var closed = l.reply(close, new Closed()).orElseThrow();
        check(l.complete(closed) && !l.complete(closed));
        check(l.restart() && !l.restart() && l.open().isEmpty());
    }
    private static void restartMatrix() {
        int cases = 0;
        for (long limit = 1; limit <= 4; limit++) {
            for (int phase = 0; phase < 4; phase++) {
                for (long generation = 1; generation <= limit; generation++) {
                    var l = new ProtocolSessionLedgerV1("Start", "End", 1, limit,
                            new ProtocolSessionLedgerV1.Rule("Start", "Close", "End", Closed.class));
                    for (long g = 1; g < generation; g++) check(l.restart());
                    for (long id = 1; id < limit; id++) check(l.abort(l.open().orElseThrow()));
                    var h = l.open().orElseThrow();
                    ProtocolSessionLedgerV1.Pending p = null;
                    if (phase >= 1) p = l.prepare(h, "Close").orElseThrow();
                    if (phase >= 2) check(l.admit(p));
                    if (phase >= 3) check(l.commit(p));
                    check(l.restart() == (generation < limit));
                    var fresh = l.open();
                    check(fresh.isPresent() == (generation < limit));
                    ProtocolSessionLedgerV1.Pending next = null;
                    if (fresh.isPresent()) {
                        next = l.prepare(fresh.orElseThrow(), "Close").orElseThrow();
                        check(l.admit(next) && l.commit(next));
                    }
                    check(l.prepare(h, "Close").isEmpty() && !l.abort(h) && !l.complete(h));
                    check(!l.admit(p) && !l.commit(p) && !l.cancel(p) && l.reply(p, new Closed()).isEmpty());
                    if (next != null) {
                        var terminal = l.reply(next, new Closed()).orElseThrow();
                        check(l.complete(terminal) && !l.complete(terminal));
                    }
                    if (generation == limit) check(!l.restart() && l.open().isEmpty());
                    cases++;
                }
            }
        }
        // Retirement must deny new sessions even with unused session IDs.
        for (long limit = 2; limit <= 4; limit++) {
            var l = new ProtocolSessionLedgerV1("Start", "End", 1, limit,
                    new ProtocolSessionLedgerV1.Rule("Start", "Close", "End", Closed.class));
            for (long g = 1; g < limit; g++) check(l.restart());
            check(!l.restart() && l.open().isEmpty() && !l.restart());
            cases++;
        }
        check(cases == 43);
        System.out.println("PASS restart matrix cases=" + cases + " HOST_ONLY");
    }
    private static void ordinalMatrix() {
        int cases = 0;
        for (long limit = 1; limit <= 4; limit++) {
            for (boolean terminal : new boolean[] {false, true}) {
                var l = new ProtocolSessionLedgerV1("Start", "End", 2, limit,
                        new ProtocolSessionLedgerV1.Rule("Start", "Read", "Start", Closed.class),
                        new ProtocolSessionLedgerV1.Rule("Start", "Close", "End", Closed.class));
                var h = l.open().orElseThrow();
                ProtocolSessionLedgerV1.Pending previous = null;
                for (long i = 1; i <= limit; i++) {
                    var p = l.prepare(h, terminal && i == limit ? "Close" : "Read").orElseThrow();
                    check(!l.abort(h) && l.admit(p) && l.commit(p));
                    check(l.reply(previous, new Closed()).isEmpty() && !l.cancel(previous));
                    h = l.reply(p, new Closed()).orElseThrow(); previous = p;
                }
                check(l.reply(previous, new Closed()).isEmpty() && !l.cancel(previous));
                if (terminal) { check(l.complete(h) && !l.complete(h)); }
                else {
                    check(l.prepare(h, "Unknown").isEmpty());
                    check(l.prepare(h, "Read").isEmpty());
                    check(!l.abort(h) && !l.complete(h));
                }
                var fresh = l.open(); check(fresh.isPresent() == (limit > 1));
                if (fresh.isPresent()) {
                    var p = l.prepare(fresh.orElseThrow(), "Close").orElseThrow();
                    check(l.admit(p) && l.commit(p)); check(l.complete(l.reply(p, new Closed()).orElseThrow()));
                }
                cases++;
            }
            var l = new ProtocolSessionLedgerV1("Start", "End", 1, limit,
                    new ProtocolSessionLedgerV1.Rule("Start", "Read", "Start", Closed.class));
            var h = l.open().orElseThrow();
            for (long i = 1; i <= limit; i++) {
                var p = l.prepare(h, "Read").orElseThrow(); check(l.admit(p) && l.commit(p)); h = l.reply(p, new Closed()).orElseThrow();
            }
            check(l.prepare(h, "Unknown").isEmpty() && l.abort(h) && !l.abort(h));
            cases++;
        }
        check(cases == 12);
        System.out.println("PASS ordinal matrix cases=" + cases + " HOST_ONLY");
    }
    public static void main(String[] args) {
        boundary();
        restartMatrix();
        ordinalMatrix();
        var events = new ArrayList<Event>();
        for (int i = 0; i < 2; i++) for (Op op : Op.values()) if (op != Op.RESTART) events.add(new Event(i, op));
        events.add(new Event(0, Op.RESTART));
        var initial = new State(0, 0, 0);
        var seen = new LinkedHashMap<State, List<Event>>();
        var queue = new ArrayList<Work>();
        seen.put(initial, List.of()); queue.add(new Work(initial, List.of()));
        int attempts = 0, accepted = 0;
        for (int k = 0; k < queue.size(); k++) {
            Work w = queue.get(k);
            for (Event e : events) {
                var replay = new Replay(); State s = initial;
                for (Event before : w.trace()) {
                    Outcome expected = oracle(s, before);
                    if (replay.apply(before, s) != expected.accepted()) throw new AssertionError("prefix: " + w.trace());
                    s = expected.state();
                }
                if (!s.equals(w.state())) throw new AssertionError("trace state");
                Outcome expected = oracle(s, e); attempts++;
                if (replay.apply(e, s) != expected.accepted()) throw new AssertionError("edge: " + w.trace() + " / " + e);
                if (expected.accepted()) accepted++;
                if (!seen.containsKey(expected.state())) {
                    var trace = new ArrayList<>(w.trace()); trace.add(e);
                    seen.put(expected.state(), trace); queue.add(new Work(expected.state(), trace));
                }
            }
        }
        if (seen.size() != 102 || attempts != 1938 || accepted != 460) throw new AssertionError("coverage: " + seen.size() + "/" + attempts);
        System.out.println("PASS ledger differential replay states=" + seen.size() + " edges=" + attempts + " accepted=" + accepted + " HOST_ONLY");
    }
}
