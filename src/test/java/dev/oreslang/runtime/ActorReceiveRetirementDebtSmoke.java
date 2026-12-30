package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Host-only exercise of the actual admission class used by ActorRuntime.ActorCell. */
public final class ActorReceiveRetirementDebtSmoke {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void denies(Runnable operation) {
        try { operation.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) throws Exception {
        var serial = ActorReceiveAdmission.serial(7);
        var first = serial.tryEnter(7);
        check(first != null && serial.tryEnter(7) == null, "serial capacity");
        first.close();
        var next = serial.tryEnter(7);
        check(next.ticket() > first.ticket(), "unique invocation ticket");
        first.close();
        check(serial.activeReceives() == 1 && !next.isRetired(), "duplicate retirement");
        denies(serial::close);
        check(!serial.isClosed() && serial.activeReceives() == 1 && !next.isRetired(),
                "premature closure erased live debt");
        denies(() -> serial.tryEnter(7));
        next.close();
        serial.close();
        serial.close();
        check(serial.isClosed() && serial.activeReceives() == 0, "drained closure");

        var concurrent = ActorReceiveAdmission.concurrent(7, 2);
        var a = concurrent.tryEnter(7);
        var b = concurrent.tryEnter(7);
        check(a != null && b != null && concurrent.peakReceives() == 2, "logical concurrency");
        next.close(); // old gate cannot affect a same-incarnation new gate
        check(concurrent.activeReceives() == 2, "foreign gate replay");
        concurrent.fence();
        denies(concurrent::close);
        a.close();
        denies(concurrent::close);
        check(!b.isRetired(), "partial debt");
        b.close();
        concurrent.close();

        for (int i = 0; i < 128; i++) {
            var gate = ActorReceiveAdmission.serial(i + 1);
            var ticket = gate.tryEnter(i + 1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread closer = new Thread(() -> {
                try {
                    start.await();
                    try { gate.close(); }
                    catch (IllegalStateException pending) { /* legitimate live debt */ }
                } catch (Throwable unexpected) { failure.set(unexpected); }
            });
            closer.start();
            start.countDown();
            ticket.close();
            closer.join();
            check(failure.get() == null, "closure race");
            gate.close();
            check(gate.isClosed() && ticket.isRetired() && gate.activeReceives() == 0,
                    "race must drain exactly once");
        }
        System.out.println("ACTOR_RECEIVE_RETIREMENT_DEBT_PASS race_rounds=128 host_only=true");
    }
}
