package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

public final class ActorChargeLedgerCheck {
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        var kinds = ActorChargeLedger.Kind.values();
        int rounds = 1000;
        long accepted = 0, rejected = 0;
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int round = 0; round < rounds; round++) {
                var ledger = new ActorChargeLedger(2);
                var global = new AtomicLong();
                LongConsumer charge = n -> global.addAndGet(n);
                LongConsumer refund = n -> global.addAndGet(-n);
                var gate = new CountDownLatch(1);
                var heap = pool.submit(() -> attempt(ledger, kinds[0], gate, charge));
                var mail = pool.submit(() -> attempt(ledger, kinds[1], gate, charge));
                var output = pool.submit(() -> attempt(ledger, kinds[2], gate, charge));
                gate.countDown();
                int count = (heap.get(5, TimeUnit.SECONDS) ? 1 : 0)
                        + (mail.get(5, TimeUnit.SECONDS) ? 1 : 0)
                        + (output.get(5, TimeUnit.SECONDS) ? 1 : 0);
                require(count == 2 && global.get() == 2 && ledger.remaining() == 0);
                accepted += count; rejected += 3 - count;
                for (var kind : kinds) ledger.release(kind, ledger.used(kind), refund);
                require(global.get() == 0 && ledger.remaining() == 2);
            }
        }
        var ledger = new ActorChargeLedger(Long.MAX_VALUE);
        var heap = kinds[0];
        var mail = kinds[1];
        LongConsumer ignore = n -> { };
        LongConsumer fail = n -> { throw new IllegalStateException("injected callback failure"); };
        expectFailure(() -> ledger.reserve(heap, 1, fail));
        require(ledger.remaining() == Long.MAX_VALUE && ledger.used(heap) == 0);
        ledger.reserve(heap, Long.MAX_VALUE, ignore);
        expectFailure(() -> ledger.reserve(mail, 1, ignore));
        expectFailure(() -> ledger.release(heap, 1, fail));
        expectFailure(() -> ledger.release(mail, 1, ignore));
        require(ledger.remaining() == 0 && ledger.used(heap) == Long.MAX_VALUE);
        ledger.release(heap, Long.MAX_VALUE, ignore);
        require(ledger.remaining() == Long.MAX_VALUE);
        System.out.printf("rounds=%d concurrentAttempts=%d accepted=%d rejected=%d negativeControls=4%n",
                rounds, accepted + rejected, accepted, rejected);
    }
    private static boolean attempt(ActorChargeLedger ledger, ActorChargeLedger.Kind kind,
                                   CountDownLatch gate, LongConsumer charge) throws InterruptedException {
        if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("gate timeout");
        try { ledger.reserve(kind, 1, charge); return true; }
        catch (IllegalStateException expected) { return false; }
    }
    private static void expectFailure(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected rejection");
    }
}
