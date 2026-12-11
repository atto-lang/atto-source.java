package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone host test, no Atto guest execution or mailbox integration. */
public final class ProtocolSessionLedgerV1Smoke {
    record Opened() { }
    record Read() { }
    record Closed() { }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static ProtocolSessionLedgerV1 ledger(long limit) {
        return new ProtocolSessionLedgerV1("Unopened", "Closed", 2, limit,
                new ProtocolSessionLedgerV1.Rule("Unopened", "Open", "Opened", Opened.class),
                new ProtocolSessionLedgerV1.Rule("Opened", "Read", "Opened", Read.class),
                new ProtocolSessionLedgerV1.Rule("Opened", "Close", "Closed", Closed.class));
    }
    public static void main(String[] args) throws InterruptedException {
        var l = ledger(4);
        var a = l.open().orElseThrow(); var b = l.open().orElseThrow();
        check(l.open().isEmpty()); check(l.prepare(a, "Read").isEmpty());
        var p = l.prepare(a, "Open").orElseThrow(); var q = l.prepare(b, "Open").orElseThrow();
        check(l.prepare(a, "Open").isEmpty()); check(!l.commit(p)); check(l.reply(p, new Opened()).isEmpty());
        check(l.admit(p)); check(l.admit(q)); check(l.commit(p)); check(l.commit(q));
        check(l.reply(p, new Closed()).isEmpty()); check(ledger(4).reply(p, new Opened()).isEmpty());
        var opened = l.reply(p, new Opened()).orElseThrow(); check(l.reply(p, new Opened()).isEmpty());
        check(l.cancel(q)); check(l.reply(q, new Opened()).isEmpty()); check(!l.complete(opened));
        var read = l.prepare(opened, "Read").orElseThrow(); check(l.admit(read)); check(l.commit(read));
        var after = l.reply(read, new Read()).orElseThrow(); check(after.state().equals("Opened"));
        var close = l.prepare(after, "Close").orElseThrow(); check(l.admit(close)); check(l.commit(close));
        var closed = l.reply(close, new Closed()).orElseThrow(); check(l.complete(closed)); check(!l.complete(closed));
        check(l.restart()); check(l.reply(close, new Closed()).isEmpty());
        check(l.restart()); check(l.restart()); check(!l.restart()); check(l.open().isEmpty());
        var tiny = ledger(1); var h = tiny.open().orElseThrow(); var t = tiny.prepare(h, "Open").orElseThrow();
        check(tiny.admit(t)); check(tiny.commit(t)); var h2 = tiny.reply(t, new Opened()).orElseThrow();
        check(tiny.prepare(h2, "Read").isEmpty()); check(tiny.prepare(h2, "Close").isEmpty()); check(tiny.open().isEmpty());
        var outcomes = ledger(4);
        var h0 = outcomes.open().orElseThrow(); var p0 = outcomes.prepare(h0, "Open").orElseThrow();
        check(outcomes.cancelOutcome(p0) == ProtocolSessionLedgerV1.Cancellation.NOT_ADMITTED);
        check(outcomes.cancelOutcome(p0) == ProtocolSessionLedgerV1.Cancellation.REJECTED);
        var h1 = outcomes.open().orElseThrow(); var p1 = outcomes.prepare(h1, "Open").orElseThrow();
        check(outcomes.admit(p1));
        check(outcomes.cancelOutcome(p1) == ProtocolSessionLedgerV1.Cancellation.OUTCOME_UNKNOWN);
        var h3 = outcomes.open().orElseThrow(); var p3 = outcomes.prepare(h3, "Open").orElseThrow();
        check(outcomes.admit(p3) && outcomes.commit(p3));
        check(outcomes.cancelOutcome(p3) == ProtocolSessionLedgerV1.Cancellation.COMMITTED);
        check(outcomes.reply(p3, new Opened()).isEmpty());
        var h4 = outcomes.open().orElseThrow(); check(outcomes.abort(h4) && !outcomes.abort(h4));
        check(outcomes.restart()); check(outcomes.prepare(h4, "Open").isEmpty());
        for (int i = 0; i < 200; i++) {
            var race = ledger(4); var x = race.prepare(race.open().orElseThrow(), "Open").orElseThrow();
            check(race.admit(x)); check(race.commit(x));
            var start = new CountDownLatch(1); var wins = new AtomicInteger();
            var r = new Thread(() -> { await(start); if (race.reply(x, new Opened()).isPresent()) wins.incrementAndGet(); });
            var c = new Thread(() -> { await(start); if (race.cancel(x)) wins.incrementAndGet(); });
            r.start(); c.start(); start.countDown(); r.join(); c.join();
            check(wins.get() == 1); check(race.reply(x, new Opened()).isEmpty());
        }
        System.out.println("PASS protocol ledger lifecycle, exhaustion, isolation and 200 reply/cancel races; HOST_ONLY");
    }
    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
