package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

final class ProtocolSessionLedgerV1CapacityRace {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("capacity race invariant");
    }
    private static void race(Runnable a, Runnable b) throws InterruptedException {
        var ready = new CountDownLatch(2);
        var failure = new AtomicReference<Throwable>();
        java.util.function.Consumer<Runnable> run = action -> {
            try { ready.countDown(); ready.await(); action.run(); }
            catch (Throwable t) { failure.compareAndSet(null, t); }
        };
        var left = new Thread(() -> run.accept(a));
        var right = new Thread(() -> run.accept(b));
        left.start(); right.start(); left.join(); right.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    public static void main(String[] args) throws InterruptedException {
        for (int n = 0; n < 100; n++) {
            for (boolean lastId : new boolean[]{false, true}) {
                var l = new ProtocolSessionLedgerV1("Start", "End", lastId ? 2 : 1, lastId ? 1 : 3);
                var a = new AtomicReference<ProtocolSessionLedgerV1.Handle>();
                var b = new AtomicReference<ProtocolSessionLedgerV1.Handle>();
                race(() -> a.set(l.open().orElse(null)), () -> b.set(l.open().orElse(null)));
                check((a.get() != null) != (b.get() != null)); check(l.open().isEmpty());
                check(l.abort(a.get() != null ? a.get() : b.get()));
                for (int i = 0; i < (lastId ? 0 : 2); i++) check(l.abort(l.open().orElseThrow()));
                check(l.open().isEmpty());
            }
            for (boolean full : new boolean[]{false, true}) {
                var l = new ProtocolSessionLedgerV1("Start", "End", full ? 1 : 2, 3);
                var old = l.open().orElseThrow();
                var fresh = new AtomicReference<ProtocolSessionLedgerV1.Handle>();
                var settled = new AtomicBoolean();
                race(() -> fresh.set(l.open().orElse(null)), () -> settled.set(l.abort(old)));
                check(settled.get() && !l.abort(old));
                if (!full) check(fresh.get() != null);
                if (fresh.get() != null) check(l.abort(fresh.get()));
                for (int i = 0; i < (fresh.get() != null ? 1 : 2); i++) check(l.abort(l.open().orElseThrow()));
                check(l.open().isEmpty());
            }
        }
        System.out.println("PASS capacity races=400 HOST_ONLY");
    }
}
