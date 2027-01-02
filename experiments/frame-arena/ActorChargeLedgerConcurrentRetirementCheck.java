package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the actual ledger monitor; physical-return authority remains external. */
final class ActorChargeLedgerConcurrentRetirementCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void await(CountDownLatch latch) {
        try { check(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static Thread launch(Runnable body, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try { body.run(); } catch (Throwable e) { failure.compareAndSet(null, e); }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
    private static void join(Thread thread) throws InterruptedException {
        thread.join(5000); check(!thread.isAlive());
    }
    private static void blocked(Thread thread) {
        long start = System.nanoTime();
        while (thread.getState() != Thread.State.BLOCKED) {
            check(thread.isAlive() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
            Thread.yield();
        }
    }
    private static final class Budget {
        long used;
        int charges, refunds;
        final long limit;
        Budget(long limit) { this.limit = limit; }
        void charge(long n) { check(n >= 0 && n <= limit - used); used += n; charges++; }
        void refund(long n) { check(n >= 0 && n <= used); used -= n; refunds++; }
    }
    private static final class InjectedRefundFailure extends IllegalStateException {
        private static final long serialVersionUID = 1L;
    }
    public static void main(String[] args) throws InterruptedException {
        int races = 0, successes = 0, denials = 0, failedRefunds = 0;
        for (long limit : new long[]{1, 2, 64, Long.MAX_VALUE}) {
            for (var from : ActorChargeLedger.Kind.values()) {
                for (var to : ActorChargeLedger.Kind.values()) {
                    for (boolean failRefund : new boolean[]{false, true}) {
                        var ledger = new ActorChargeLedger(limit);
                        var budget = new Budget(limit);
                        ledger.reserve(from, limit, budget::charge);
                        var entered = new CountDownLatch(1);
                        var proceed = new CountDownLatch(1);
                        var failure = new AtomicReference<Throwable>();
                        boolean[] released = {false}, admitted = {false};
                        Thread releaser = launch(() -> {
                            try {
                                ledger.release(from, limit, n -> {
                                    entered.countDown(); await(proceed);
                                    if (failRefund) throw new InjectedRefundFailure();
                                    budget.refund(n);
                                });
                                released[0] = true;
                            } catch (InjectedRefundFailure expected) { check(failRefund); }
                        }, failure);
                        Thread contender = null;
                        try {
                            await(entered);
                            contender = launch(() -> {
                                try { ledger.reserve(to, limit, budget::charge); admitted[0] = true; }
                                catch (IllegalStateException expected) { check(failRefund); }
                            }, failure);
                            // The ledger must hold the monitor for the complete refund callback.
                            blocked(contender);
                        } finally { proceed.countDown(); }
                        join(releaser); check(contender != null); join(contender);
                        if (failure.get() != null) throw new AssertionError(failure.get());
                        check(released[0] == !failRefund && admitted[0] == !failRefund);
                        check(ledger.remaining() == 0 && budget.used == limit);
                        check(budget.charges == (failRefund ? 1 : 2));
                        check(budget.refunds == (failRefund ? 0 : 1));
                        var held = failRefund ? from : to;
                        for (var kind : ActorChargeLedger.Kind.values())
                            check(ledger.used(kind) == (kind == held ? limit : 0));
                        ledger.release(held, limit, budget::refund);
                        check(ledger.remaining() == limit && budget.used == 0);
                        for (var kind : ActorChargeLedger.Kind.values()) check(ledger.used(kind) == 0);
                        races++;
                        if (failRefund) { failedRefunds++; denials++; } else successes++;
                    }
                }
            }
        }
        // Four limits, seven source categories, seven destination categories.
        check(races == 392 && successes == 196 && denials == 196 && failedRefunds == 196);
        System.out.printf("JAVA_CHARGE_CONCURRENT_PASS races=%d admitted=%d denied=%d failed_refunds=%d%n",
            races, successes, denials, failedRefunds);
    }
}
