package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Host-only concurrency litmus tests; not scheduler or guest qualification. */
public final class ProtocolSessionLedgerV1Race {
    record Opened() { }
    record Closed() { }
    private static ProtocolSessionLedgerV1 ledger() {
        return new ProtocolSessionLedgerV1("Unopened", "Closed", 2, 2,
                new ProtocolSessionLedgerV1.Rule("Unopened", "Open", "Opened", Opened.class),
                new ProtocolSessionLedgerV1.Rule("Opened", "Close", "Closed", Closed.class));
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static void race(Runnable a, Runnable b) throws InterruptedException {
        var start = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var left = new Thread(() -> run(start, a, failure));
        var right = new Thread(() -> run(start, b, failure));
        left.start(); right.start(); start.countDown(); left.join(); right.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    private static void run(CountDownLatch gate, Runnable op, AtomicReference<Throwable> failure) {
        try { gate.await(); op.run(); } catch (Throwable e) { failure.compareAndSet(null, e); }
    }
    public static void main(String[] args) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            var l = ledger(); var p = l.prepare(l.open().orElseThrow(), "Open").orElseThrow();
            check(l.admit(p));
            var committed = new AtomicBoolean();
            var outcome = new AtomicReference<ProtocolSessionLedgerV1.Cancellation>();
            race(() -> committed.set(l.commit(p)), () -> outcome.set(l.cancelOutcome(p)));
            check(outcome.get() == (committed.get() ? ProtocolSessionLedgerV1.Cancellation.COMMITTED :
                    ProtocolSessionLedgerV1.Cancellation.OUTCOME_UNKNOWN));
            check(l.reply(p, new Opened()).isEmpty());
            var r = ledger(); var q = r.prepare(r.open().orElseThrow(), "Open").orElseThrow();
            check(r.admit(q) && r.commit(q));
            var reply = new AtomicReference<ProtocolSessionLedgerV1.Handle>();
            var restarted = new AtomicBoolean();
            race(() -> reply.set(r.reply(q, new Opened()).orElse(null)), () -> restarted.set(r.restart()));
            check(restarted.get());
            if (reply.get() != null) check(r.prepare(reply.get(), "Close").isEmpty());
            check(r.reply(q, new Opened()).isEmpty());
            var fresh = r.open().orElseThrow(); check(r.prepare(fresh, "Open").isPresent());
        }
        System.out.println("PASS Java commit/cancel and restart/reply: 400 races HOST_ONLY");
    }
}
