package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

final class ReceiveSchedulerTest {
    @org.junit.jupiter.api.Test
    void schedulerCloseDetachesBorrowedProducerAndFencesLateWake() throws Exception {
        var gate = ActorReceiveAdmission.serial(1);
        var producer = new OresFuture<Integer>();
        var turns = new AtomicInteger();
        var retired = new AtomicInteger();
        try (var scheduler = new OresScheduler(1)) {
            var a = scheduler.tryStartReceive(gate, 1, r -> {
                turns.incrementAndGet();
                return r.initial() ? OresScheduler.await(producer) : OresScheduler.done(1);
            }, retired::incrementAndGet);
            until(() -> producer.pendingRuntimeWaiterCount() == 1);
            scheduler.close();
            check(a.isCancelled());
            check(producer.pendingRuntimeWaiterCount() == 0);
            check(producer.completeFromRuntime(7));
            check(turns.get() == 1 && retired.get() == 1);
            check(gate.activeReceives() == 0);
            try {
                scheduler.tryStartReceive(gate, 1, r -> OresScheduler.done(0), retired::incrementAndGet);
                throw new AssertionError("closed scheduler admitted a new receive");
            } catch (java.util.concurrent.RejectedExecutionException expected) {
                check(retired.get() == 1 && gate.activeReceives() == 0);
            }
            gate.close();
        }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - end >= 0) throw new AssertionError("condition timed out");
            Thread.sleep(1);
        }
    }

    @org.junit.jupiter.api.Test
    void exactWakeAndSlotReuse() {
        var gate = ActorReceiveAdmission.serial(1);
        var first = gate.tryEnter(1);
        var a = first.suspend(2, 3);
        check(!first.consume(a));
        check(first.claim(a) && !first.claim(a));
        check(first.consume(a) && !first.consume(a));
        var b = first.suspend(2, 3);
        check(!first.claim(a) && first.claim(b));
        first.close();
        var next = gate.tryEnter(1);
        var c = next.suspend(2, 3);
        check(!first.consume(b) && !next.claim(b) && !next.consume(b));
        check(next.claim(c) && next.consume(c));
        next.close();
        gate.close();
    }

    @org.junit.jupiter.api.Test
    void oneCarrierTwoReceivesAndSerialBackpressure() throws Exception {
        try (var scheduler = new OresScheduler(1)) {
            for (boolean serial : new boolean[]{false, true}) {
                var gate = serial ? ActorReceiveAdmission.serial(1)
                        : ActorReceiveAdmission.concurrent(1, 2);
                var producer = new OresFuture<Integer>();
                var retired = new AtomicInteger();
                OresFuture<Integer> a = scheduler.tryStartReceive(gate, 1,
                        r -> r.initial() ? OresScheduler.await(producer)
                                : OresScheduler.done((Integer) r.value()), retired::incrementAndGet);
                until(() -> producer.pendingRuntimeWaiterCount() == 1);
                OresFuture<Integer> b = scheduler.tryStartReceive(gate, 1,
                        r -> OresScheduler.done(20), retired::incrementAndGet);
                if (serial) check(b == null);
                else check(b.get(10, TimeUnit.SECONDS) == 20);
                check(!a.isDone() && gate.peakReceives() == (serial ? 1 : 2));
                check(producer.completeFromRuntime(10));
                check(a.get(10, TimeUnit.SECONDS) == 10);
                until(() -> gate.activeReceives() == 0);
                check(retired.get() == (serial ? 1 : 2));
                gate.close();
            }
        }
    }

    @org.junit.jupiter.api.Test
    void cancellationDoesNotReleaseRunningOrCleaningFrame() throws Exception {
        var gate = ActorReceiveAdmission.serial(1);
        var running = new CountDownLatch(1);
        var returnTurn = new CountDownLatch(1);
        var cleaning = new CountDownLatch(1);
        var returnCleanup = new CountDownLatch(1);
        try (var scheduler = new OresScheduler(1)) {
            var a = scheduler.tryStartReceive(gate, 1, r -> {
                running.countDown();
                await(returnTurn);
                return OresScheduler.done(1);
            }, () -> {
                cleaning.countDown();
                await(returnCleanup);
            });
            try {
                await(running);
                check(a.cancel(false));
                check(a.isCancelled() && gate.tryEnter(1) == null);
                returnTurn.countDown();
                await(cleaning);
                check(gate.tryEnter(1) == null);
            } finally {
                returnTurn.countDown();
                returnCleanup.countDown();
            }
            until(() -> gate.activeReceives() == 0);
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void completionObserverRetainsReceiveAfterCleanup() throws Exception {
        var gate = ActorReceiveAdmission.serial(1);
        var producer = new OresFuture<Integer>();
        var observing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cleaned = new AtomicInteger();
        try (var scheduler = new OresScheduler(1)) {
            var a = scheduler.tryStartReceive(gate, 1,
                    r -> r.initial() ? OresScheduler.await(producer)
                            : OresScheduler.done(1), cleaned::incrementAndGet);
            a.whenCompleteRuntime((value, failure) -> {
                observing.countDown();
                await(release);
            });
            try {
                check(producer.completeFromRuntime(1));
                await(observing);
                check(cleaned.get() == 1 && gate.tryEnter(1) == null);
            } finally {
                release.countDown();
            }
            until(() -> gate.activeReceives() == 0);
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void failedCleanupKeepsAdmissionFencedByDebt() throws Exception {
        var gate = ActorReceiveAdmission.serial(1);
        try (var scheduler = new OresScheduler(1)) {
            var failure = new IllegalStateException("deliberate cleanup failure");
            var a = scheduler.tryStartReceive(gate, 1,
                    r -> OresScheduler.done(1), () -> { throw failure; });
            try {
                a.get(10, TimeUnit.SECONDS);
                throw new AssertionError("success reported after cleanup failure");
            } catch (java.util.concurrent.ExecutionException expected) {
                check(expected.getCause() == failure);
            }
            check(scheduler.hasIncompleteCleanup() && gate.tryEnter(1) == null);
        }
    }

    @org.junit.jupiter.api.Test
    void mailboxCompletionPreservesTheNextReceive() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var first = new OresFuture<Integer>();
            var second = new OresFuture<Integer>();
            var received = new AtomicInteger();
            var ref = runtime.<Integer>spawnShared(() -> (message, context) -> {
                check(received.incrementAndGet() == message);
                runtime.suspendCurrentUserMailboxUntil(message == 1 ? first : second);
            });
            ref.send(1);
            ref.send(2);
            var drain = ref.drain();
            until(() -> first.pendingRuntimeWaiterCount() == 1);
            check(received.get() == 1 && !drain.isDone());
            check(first.completeFromRuntime(1));
            until(() -> second.pendingRuntimeWaiterCount() == 1);
            check(!first.completeFromRuntime(1));
            check(received.get() == 2 && !drain.isDone());
            check(second.completeFromRuntime(2));
            drain.get(10, TimeUnit.SECONDS);
            check(received.get() == 2);
        }
    }
}
