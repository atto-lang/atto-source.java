package dev.oreslang.runtime;

import java.util.ArrayList;
import dev.oreslang.runtime.ProtocolSessionLedgerV1.Cancellation;

final class ProtocolSessionLedgerV1Capacity {
    private record Opened() { }
    private record Closed() { }
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("capacity/identity invariant");
    }
    private static ProtocolSessionLedgerV1 ledger(int cap, long limit) {
        return new ProtocolSessionLedgerV1("Start", "End", cap, limit,
                new ProtocolSessionLedgerV1.Rule("Start", "Read", "Start", Opened.class),
                new ProtocolSessionLedgerV1.Rule("Start", "Close", "End", Closed.class));
    }
    static void run() {
        int cases = 0;
        for (int cap = 1; cap <= 4; cap++) {
            for (int extra = 1; extra <= 4; extra++) {
                for (int settlement = 0; settlement < 5; settlement++) {
                    var l = ledger(cap, cap + extra);
                    var handles = new ArrayList<ProtocolSessionLedgerV1.Handle>();
                    for (int i = 0; i < cap; i++) handles.add(l.open().orElseThrow());
                    for (int i = 0; i < 3; i++) check(l.open().isEmpty());
                    var victim = handles.removeLast();
                    if (settlement == 0) check(l.abort(victim));
                    else {
                        var p = l.prepare(victim, "Close").orElseThrow();
                        check(l.open().isEmpty());
                        if (settlement >= 2) check(l.admit(p) && l.open().isEmpty());
                        if (settlement >= 3) check(l.commit(p) && l.open().isEmpty());
                        if (settlement == 4) {
                            var h = l.reply(p, new Closed()).orElseThrow();
                            check(l.open().isEmpty() && l.complete(h));
                        } else {
                            var expected = settlement == 1 ? Cancellation.NOT_ADMITTED :
                                    settlement == 2 ? Cancellation.OUTCOME_UNKNOWN : Cancellation.COMMITTED;
                            check(l.cancelOutcome(p) == expected);
                        }
                        check(!l.cancel(p) && l.reply(p, new Closed()).isEmpty());
                    }
                    check(!l.abort(victim));
                    for (int i = 0; i < extra; i++) {
                        var h = l.open().orElseThrow();
                        check(l.open().isEmpty() && l.abort(h));
                    }
                    check(l.open().isEmpty());
                    for (var h : handles) {
                        var p = l.prepare(h, "Close").orElseThrow();
                        check(l.admit(p) && l.commit(p));
                        check(l.complete(l.reply(p, new Closed()).orElseThrow()));
                    }
                    check(l.open().isEmpty());
                    cases++;
                }
            }
        }
        check(cases == 80);
        System.out.println("PASS capacity matrix cases=" + cases + " HOST_ONLY");
        cases = 0;
        for (long limit = 1; limit <= 4; limit++) {
            for (long generation = 1; generation <= limit; generation++) {
                var l = ledger(1, limit); var m = ledger(1, limit);
                for (long g = 1; g < generation; g++) check(l.restart() && m.restart());
                var h = l.open().orElseThrow(); var foreign = m.open().orElseThrow();
                check(l.prepare(foreign, "Read").isEmpty() && m.prepare(h, "Read").isEmpty());
                for (long ordinal = 1; ordinal <= limit; ordinal++) {
                    var p = l.prepare(h, "Read").orElseThrow(); var q = m.prepare(foreign, "Read").orElseThrow();
                    check(!l.admit(q) && !m.admit(p)); check(l.admit(p) && m.admit(q));
                    check(!l.commit(q) && !m.commit(p)); check(l.commit(p) && m.commit(q));
                    check(l.reply(q, new Opened()).isEmpty() && m.reply(p, new Opened()).isEmpty());
                    check(l.cancelOutcome(q) == Cancellation.REJECTED && m.cancelOutcome(p) == Cancellation.REJECTED);
                    check(l.reply(p, new Closed()).isEmpty() && m.reply(q, new Closed()).isEmpty());
                    h = l.reply(p, new Opened()).orElseThrow(); foreign = m.reply(q, new Opened()).orElseThrow();
                    check(!l.abort(foreign) && !m.abort(h));
                    cases++;
                }
                check(l.abort(h) && m.abort(foreign));
            }
        }
        check(cases == 30);
        System.out.println("PASS colliding authority matrix cases=" + cases + " HOST_ONLY");
    }
    public static void main(String[] args) { run(); }
}
