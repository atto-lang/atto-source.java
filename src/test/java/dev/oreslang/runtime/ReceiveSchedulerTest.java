package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

final class ReceiveSchedulerTest {
    @org.junit.jupiter.api.Test
    void checkpointAbortReopensDataWithoutRetiringPeer() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            var frames = new ReceiveFrames<Integer>(4);
            var gate = ActorReceiveAdmission.concurrent(1, 4);
            frames.enter(0, 0, gate, 1);
            var peer = frames.suspend(1, 0);
            frames.returned(0);
            frames.enter(1, 1, gate, 1);
            var decisions = new AtomicInteger();
            var ticket = frames.requestCheckpoint(1, 1,
                    cancel ? TimeUnit.SECONDS.toNanos(30) : 1L, d -> {
                check(d == (cancel ? ReceiveFrames.Decision.CANCELLED : ReceiveFrames.Decision.TIMED_OUT));
                decisions.incrementAndGet();
            });
            try {
                frames.requestCheckpoint(1, 1, 1, d -> {});
                throw new AssertionError("duplicate checkpoint");
            } catch (ReceiveFrames.Busy expected) { }
            frames.returned(1);
            var signal = new CountDownLatch(1);
            ticket.arm(signal::countDown);
            if (cancel) check(ticket.cancel());
            await(signal);
            check(!ticket.cancel() && !frames.available());
            var wake = frames.pollCheckpoint(ticket);
            check(wake != null && frames.claim(wake) && frames.consume(wake));
            frames.takeCapture(wake).run();
            check(decisions.get() == 1 && frames.account(1) == -1);
            frames.retire(1);
            check(frames.available() && frames.parked(0) && gate.activeReceives() == 1);
            frames.enter(2, 2, gate, 1);
            frames.returned(2);
            check(frames.account(2) == -1);
            frames.retire(2);
            check(frames.claim(peer) && frames.consume(peer));
            check(frames.account(0) == 2);
            frames.retire(0);
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void cancellationWinsUntilCaptureClaimAndCannotAffectReplacement() {
        var frames = new ReceiveFrames<Integer>(1);
        var gate = ActorReceiveAdmission.serial(1);
        ReceiveFrames.Checkpoint previous = null;
        for (int i = 0; i < 1000; i++) {
            frames.enter(i, i, gate, 1);
            var ticket = frames.requestCheckpoint(1, i, TimeUnit.SECONDS.toNanos(30),
                    d -> check(d == ReceiveFrames.Decision.CANCELLED));
            frames.returned(i);
            if (previous != null) check(frames.pollCheckpoint(previous) == null);
            var wake = frames.pollCheckpoint();
            check(frames.claim(wake));
            ticket.arm(() -> check(frames.pollCheckpoint(ticket) == null));
            check(ticket.cancel());
            check(frames.consume(wake));
            frames.takeCapture(wake).run();
            check(!ticket.cancel() && frames.account(i) == i);
            frames.retire(i);
            previous = ticket;
        }
        gate.close();
    }

    @org.junit.jupiter.api.Test
    void selfCheckpointWaitsForPeersButKeepsItsOwnPermit() {
        for (int window : new int[]{1, 4}) {
            var gate = ActorReceiveAdmission.concurrent(1, window);
            var frames = new ReceiveFrames<Integer>(window);
            var count = new AtomicInteger();
            for (int cycle = 0; cycle < 1000; cycle++) {
                long sequence = (long) cycle * (window == 1 ? 1 : 2);
                if (window > 1) {
                    frames.enter(sequence, 1, gate, 1);
                    var peer = frames.suspend(1, sequence);
                    frames.returned(sequence);
                    frames.enter(sequence + 1, 2, gate, 1);
                    frames.requestCheckpoint(1, sequence + 1, TimeUnit.SECONDS.toNanos(10), d -> {
                        check(d == ReceiveFrames.Decision.CAPTURE);
                        count.incrementAndGet();
                    });
                    frames.returned(sequence + 1);
                    check(!frames.available() && frames.pollCheckpoint() == null);
                    check(frames.claim(peer) && frames.consume(peer));
                    check(frames.takeCapture(peer) == null);
                    check(frames.account(sequence) == sequence && frames.pollCheckpoint() == null);
                    frames.retire(sequence++);
                } else {
                    frames.enter(sequence, 1, gate, 1);
                    frames.requestCheckpoint(1, sequence, TimeUnit.SECONDS.toNanos(10), d -> {
                        check(d == ReceiveFrames.Decision.CAPTURE);
                        count.incrementAndGet();
                    });
                    frames.returned(sequence);
                }
                var wake = frames.pollCheckpoint();
                check(wake != null && frames.pollCheckpoint() == null);
                check(frames.claim(wake) && !frames.claim(wake));
                check(frames.consume(wake) && !frames.consume(wake));
                check(!frames.available() && gate.activeReceives() == 1);
                frames.takeCapture(wake).run();
                check(count.get() == cycle + 1 && frames.account(sequence) == sequence);
                check(!frames.available());
                frames.retire(sequence);
                check(frames.available() && frames.empty() && gate.activeReceives() == 0);
                check(!frames.claim(wake));
            }
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void stopDiscardsClaimedCheckpoint() {
        var frames = new ReceiveFrames<Integer>(1);
        var gate = ActorReceiveAdmission.serial(1);
        frames.enter(0, 1, gate, 1);
        frames.requestCheckpoint(1, 0, TimeUnit.SECONDS.toNanos(10), d -> { throw new AssertionError(); });
        frames.returned(0);
        var wake = frames.pollCheckpoint();
        check(frames.claim(wake));
        gate.fence();
        frames.retireAll();
        check(!frames.consume(wake) && frames.takeCapture(wake) == null);
        gate.close();
    }

    @org.junit.jupiter.api.Test
    void captureDrainsOneActorWithoutOccupyingTheCarrier() throws Exception {
        var gate = ActorReceiveAdmission.concurrent(1, 3);
        var other = ActorReceiveAdmission.serial(2);
        var left = new OresFuture<Integer>();
        var right = new OresFuture<Integer>();
        var retired = new AtomicInteger();
        try (var scheduler = new OresScheduler(1)) {
            for (var input : java.util.List.of(left, right)) {
                check(scheduler.tryStartReceive(gate, 1, r -> r.initial()
                        ? OresScheduler.await(input) : OresScheduler.done(r.value()),
                        retired::incrementAndGet) != null);
            }
            until(() -> left.pendingRuntimeWaiterCount() == 1 && right.pendingRuntimeWaiterCount() == 1);
            var snapshot = gate.tryCapture(scheduler, 1, () -> {
                check(!Thread.holdsLock(gate) && OresScheduler.current() == scheduler);
                check(gate.activeReceives() == 0 && gate.tryEnter(1) == null);
                return retired.get();
            });
            check(gate.tryCapture(scheduler, 1, () -> 0) == null);
            check(scheduler.tryStartReceive(gate, 1, r -> OresScheduler.done(0), () -> {}) == null);
            right.completeFromRuntime(2);
            until(() -> retired.get() == 1);
            check(scheduler.tryStartReceive(other, 2, r -> OresScheduler.done(7), () -> {})
                    .get(10, TimeUnit.SECONDS) == 7);
            check(!snapshot.isDone());
            left.completeFromRuntime(1);
            check(snapshot.get(10, TimeUnit.SECONDS) == 2);
            check(gate.tryCapture(scheduler, 1, () -> 3).get(10, TimeUnit.SECONDS) == 3);
            until(() -> other.activeReceives() == 0);
            gate.close();
            other.close();
        }
    }

    @org.junit.jupiter.api.Test
    void cancelledCaptureCannotReopenItsReplacementOrBypassFence() throws Exception {
        var gate = ActorReceiveAdmission.concurrent(1, 2);
        var debt = gate.tryEnter(1);
        var calls = new AtomicInteger();
        try (var scheduler = new OresScheduler(1)) {
            try {
                gate.tryCapture(scheduler, 2, calls::incrementAndGet);
                throw new AssertionError("stale incarnation");
            } catch (SecurityException expected) { }
            var cancelled = gate.tryCapture(scheduler, 1, calls::incrementAndGet);
            scheduler.start(r -> OresScheduler.done(1)).get(10, TimeUnit.SECONDS);
            check(cancelled.cancel(false));
            until(() -> {
                var p = gate.tryEnter(1);
                if (p == null) return false;
                p.close();
                return true;
            });
            var next = gate.tryCapture(scheduler, 1, calls::incrementAndGet);
            check(gate.tryEnter(1) == null);
            gate.fence();
            debt.close();
            try {
                next.get(10, TimeUnit.SECONDS);
                throw new AssertionError("fenced capture");
            } catch (java.util.concurrent.ExecutionException expected) {
                check(expected.getCause() instanceof IllegalStateException);
            }
            check(calls.get() == 0);
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void runningCaptureRetainsAdmissionUntilPhysicalExit() throws Exception {
        var gate = ActorReceiveAdmission.serial(1);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var scheduler = new OresScheduler(1)) {
            var snapshot = gate.tryCapture(scheduler, 1, () -> {
                started.countDown();
                await(finish); // Test-only stall to expose physical retirement.
                return 1;
            });
            try {
                await(started);
                check(snapshot.cancel(false));
                check(gate.tryEnter(1) == null);
            } finally {
                finish.countDown();
            }
            scheduler.start(r -> OresScheduler.done(1)).get(10, TimeUnit.SECONDS);
            var failed = gate.tryCapture(scheduler, 1, () -> { throw new IllegalArgumentException(); });
            try {
                failed.get(10, TimeUnit.SECONDS);
                throw new AssertionError("missing freeze failure");
            } catch (java.util.concurrent.ExecutionException expected) {
                check(expected.getCause() instanceof IllegalArgumentException);
            }
        }
        var stopped = new OresScheduler(1);
        stopped.close();
        try {
            gate.tryCapture(stopped, 1, () -> 0);
            throw new AssertionError("admitted to closed scheduler");
        } catch (java.util.concurrent.RejectedExecutionException | IllegalStateException expected) { }
        gate.close();
    }

    @org.junit.jupiter.api.Test
    void thousandSuspendedReceivesShareOneWorker() throws Exception {
        final int count = 1_000;
        var gate = ActorReceiveAdmission.concurrent(1, count);
        var producers = new java.util.ArrayList<OresFuture<Integer>>();
        var results = new java.util.ArrayList<OresFuture<Integer>>();
        var retired = new AtomicInteger();
        try (var scheduler = new OresScheduler(1)) {
            for (int i = 0; i < count; i++) {
                var producer = new OresFuture<Integer>();
                producers.add(producer);
                final int id = i;
                results.add(scheduler.tryStartReceive(gate, 1, turn -> {
                    if (turn.initial()) return OresScheduler.await(producer);
                    check(turn.failure() == null && Integer.valueOf(id).equals(turn.value()));
                    return OresScheduler.done(id);
                }, retired::incrementAndGet));
            }
            until(() -> producers.stream().allMatch(p -> p.pendingRuntimeWaiterCount() == 1));
            check(gate.activeReceives() == count && retired.get() == 0);
            check(scheduler.tryStartReceive(gate, 1, r -> OresScheduler.done(0),
                    retired::incrementAndGet) == null);
            check(scheduler.startSync(() -> 42).get(10, TimeUnit.SECONDS) == 42);
            for (int i = count - 1; i >= 0; i--) {
                if (i % 7 == 0) check(results.get(i).cancel(false));
                check(producers.get(i).completeFromRuntime(i));
            }
            for (int i = 0; i < count; i++) {
                if (i % 7 == 0) check(results.get(i).isCancelled());
                else check(results.get(i).get(10, TimeUnit.SECONDS) == i);
            }
            until(() -> gate.activeReceives() == 0);
            check(retired.get() == count && gate.peakReceives() == count);
            gate.close();
        }
    }

    @org.junit.jupiter.api.Test
    void completedGapsBoundMemoryAndPreserveDrainOrder() {
        var gate = ActorReceiveAdmission.concurrent(1, 1000);
        var frames = new ReceiveFrames<Integer>(1000);
        var wakes = new ActorReceiveAdmission.Wake[1000];
        for (int i = 0; i < wakes.length; i++) {
            frames.enter(i, i, gate, 1);
            check(frames.mail() == i);
            wakes[i] = frames.suspend(1, i);
            frames.returned(i);
            check(frames.mail() == null);
        }
        for (int i = 999; i >= 0; i--) {
            check(!frames.available());
            check(frames.claim(wakes[i]) && !frames.claim(wakes[i]));
            check(frames.consume(wakes[i]) && !frames.consume(wakes[i]));
            check(frames.account(i) == (i == 0 ? 999 : -1));
            frames.retire(i);
            check(!frames.claim(wakes[i]));
        }
        check(frames.empty() && frames.available());
        frames.enter(1000, 1000, gate, 1);
        var last = frames.suspend(1, 1000);
        frames.returned(1000);
        gate.fence();
        check(gate.activeReceives() == 1);
        frames.retireAll();
        check(!frames.claim(last) && gate.activeReceives() == 0);
        gate.close();
    }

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
    @org.junit.jupiter.api.Test
    void sharedHostOverlapsSuspensionsWithoutSkippingDrainGaps() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var oldest = new OresFuture<Integer>();
            var later = new OresFuture<Integer>();
            var last = new OresFuture<Integer>();
            var received = new AtomicInteger();
            var ref = runtime.<Integer>spawnShared(() -> new ActorRuntime.IndependentReceives<Integer>() {
                @Override public int receiveWindow() { return 3; }

                @Override public void onMessage(Integer message, ActorRuntime.ActorContext<Integer> ctx) {
                    check(ctx.currentMail().orElseThrow().sequence() == message.longValue());
                    check(received.getAndIncrement() == message);
                    if (message == 0) runtime.suspendCurrentUserMailboxUntil(oldest);
                    if (message == 1) runtime.suspendCurrentUserMailboxUntil(later);
                    // Message 2 completes synchronously while 0 and 1 are parked.
                    if (message == 3) runtime.suspendCurrentUserMailboxUntil(last);
                }
            });
            ref.send(0);
            ref.send(1);
            ref.send(2);
            var prefix = ref.drain();
            ref.send(3);
            var all = ref.drain();
            until(() -> received.get() == 3);
            check(!prefix.isDone() && !all.isDone());
            check(later.completeFromRuntime(1));
            check(oldest.completeFromRuntime(0));
            prefix.get(10, TimeUnit.SECONDS);
            until(() -> last.pendingRuntimeWaiterCount() == 1);
            check(received.get() == 4 && !all.isDone());
            check(last.completeFromRuntime(3));
            all.get(10, TimeUnit.SECONDS);
        }
    }
    @org.junit.jupiter.api.Test
    void actorCellSelfCheckpointRunsBeforeNextData() throws Exception {
        for (boolean concurrent : new boolean[]{false, true}) {
            try (var runtime = new ActorRuntime()) {
                var peer = new OresFuture<Integer>();
                var phase = new AtomicInteger();
                ActorRuntime.Behavior<Integer> handler = (message, ctx) -> {
                    if (message == 0) {
                        runtime.suspendCurrentUserMailboxUntil(peer);
                    } else if (message == 1) {
                        runtime.checkpointCurrentReceive(TimeUnit.SECONDS.toNanos(10), d -> {
                            check(d == ReceiveFrames.Decision.CAPTURE);
                            check(!concurrent || peer.isDone());
                            check(phase.compareAndSet(1, 2));
                        });
                        check(phase.compareAndSet(0, 1));
                    } else {
                        check(phase.compareAndSet(2, 3));
                    }
                };
                var ref = runtime.<Integer>spawnShared(() -> {
                    if (!concurrent) return handler;
                    return new ActorRuntime.IndependentReceives<Integer>() {
                        @Override public int receiveWindow() { return 4; }
                        @Override public void onMessage(Integer m, ActorRuntime.ActorContext<Integer> ctx) throws Exception {
                            handler.onMessage(m, ctx);
                        }
                    };
                });
                if (concurrent) ref.send(0);
                ref.send(1);
                ref.send(2);
                var all = ref.drain();
                if (concurrent) {
                    until(() -> phase.get() == 1);
                    check(!all.isDone());
                    check(peer.completeFromRuntime(0));
                }
                all.get(10, TimeUnit.SECONDS);
                check(phase.get() == 3);
            }
        }
    }

    @org.junit.jupiter.api.Test
    void laterMessageCanResolveOlderPeerAfterCheckpointAbort() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            try (var runtime = new ActorRuntime()) {
                var peer = new OresFuture<Integer>();
                var phase = new AtomicInteger();
                var ref = runtime.<Integer>spawnShared(() -> new ActorRuntime.IndependentReceives<Integer>() {
                    @Override public int receiveWindow() { return 4; }

                    @Override public void onMessage(Integer m, ActorRuntime.ActorContext<Integer> ctx) {
                        if (m == 0) {
                            runtime.suspendCurrentUserMailboxUntil(peer);
                        } else if (m == 1) {
                            var ticket = runtime.checkpointCurrentReceive(
                                    cancel ? TimeUnit.SECONDS.toNanos(30) : TimeUnit.MILLISECONDS.toNanos(5),
                                    decision -> {
                                        check(decision == (cancel ? ReceiveFrames.Decision.CANCELLED
                                                : ReceiveFrames.Decision.TIMED_OUT));
                                        check(!peer.isDone() && phase.compareAndSet(1, 2));
                                    });
                            if (cancel) check(ticket.cancel());
                            check(phase.compareAndSet(0, 1));
                        } else {
                            check(phase.compareAndSet(2, 3));
                            check(peer.completeFromRuntime(1));
                        }
                    }
                });
                ref.send(0);
                ref.send(1);
                ref.send(2);
                ref.drain().get(10, TimeUnit.SECONDS);
                check(phase.get() == 3);
            }
        }
    }

    @org.junit.jupiter.api.Test
    void checkpointRechecksOwnershipAndRestoresAdmission() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var nativeReady = new java.util.concurrent.atomic.AtomicBoolean(false);
            runtime.setNativeIoLoanRetirementGate(id -> nativeReady.get());
            var operation = new OresFuture<Integer>();
            var phase = new AtomicInteger();
            var ref = runtime.<Integer>spawnShared(() -> (message, ctx) -> {
                if (message == 3) {
                    var next = runtime.ownCurrentActorFuture(new OresFuture<Integer>());
                    check(next.completeFromRuntime(1));
                    check(phase.compareAndSet(3, 4));
                    return;
                }
                if (message == 1) {
                    nativeReady.set(true);
                    runtime.ownCurrentActorFuture(operation);
                }
                if (message == 2) check(operation.completeFromRuntime(1));
                runtime.checkpointCurrentReceive(TimeUnit.SECONDS.toNanos(10), d -> {
                    if (message < 2) {
                        check(d == ReceiveFrames.Decision.OWNERSHIP_BUSY);
                        check(!operation.isDone());
                    } else {
                        check(d == ReceiveFrames.Decision.CAPTURE);
                        var denied = runtime.ownCurrentActorFuture(new OresFuture<Integer>());
                        check(denied.isCancelled());
                    }
                    check(phase.compareAndSet(message, message + 1));
                });
            });
            try {
                for (int i = 0; i < 4; i++) ref.send(i);
                ref.drain().get(10, TimeUnit.SECONDS);
                check(phase.get() == 4);
            } finally {
                nativeReady.set(true);
            }
        }
    }

    @org.junit.jupiter.api.Test
    void settledFutureStillFencesCheckpointUntilObserversDrain() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var operation = new OresFuture<Integer>();
            var observing = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var phase = new AtomicInteger();
            var ref = runtime.<Integer>spawnShared(() -> (message, ctx) -> {
                if (message == 0) {
                    runtime.ownCurrentActorFuture(operation);
                    operation.whenCompleteRuntime((value, failure) -> {
                        observing.countDown();
                        await(release);
                    });
                    return;
                }
                check(operation.isDone());
                runtime.checkpointCurrentReceive(TimeUnit.SECONDS.toNanos(10), d -> {
                    check(d == (message == 1 ? ReceiveFrames.Decision.OWNERSHIP_BUSY
                            : ReceiveFrames.Decision.CAPTURE));
                    check(phase.compareAndSet(message - 1, message));
                });
            });
            ref.send(0);
            ref.drain().get(10, TimeUnit.SECONDS);
            var producer = Thread.ofVirtual().start(() -> operation.completeFromRuntime(7));
            try {
                await(observing);
                ref.send(1);
                ref.drain().get(10, TimeUnit.SECONDS);
                check(phase.get() == 1);
            } finally {
                release.countDown();
                producer.join(10_000);
            }
            check(!producer.isAlive());
            ref.send(2);
            ref.drain().get(10, TimeUnit.SECONDS);
            check(phase.get() == 2);
        }
    }

    @org.junit.jupiter.api.Test
    void sealedCheckpointRejectsLoansAndDetachesScalarState() throws Exception {
        try (var images = new SharedCodeImageStore(); var runtime = new ActorRuntime()) {
            var image = images.publish("checkpoint-test", new dev.oreslang.ast.Ast.Program(java.util.List.of()));
            var captured = new java.util.concurrent.atomic.AtomicReference<ActorRuntime.SealedImage>();
            var rejected = new AtomicInteger();
            var cancelled = new AtomicInteger();
            var executor = new ActorRuntime.ActorCodeExecutor() {
                public SharedCodeImageStore.CodeImage codeImage() { return image; }

                public ActorRuntime.ActorOwnedGuestState initializeActor(String name,
                        ActorRuntime.ActorContext<Object> ctx) {
                    return SealedActorStateRegion.allocate(java.util.Map.of("count", 0L, "ready", false));
                }

                public void receiveActor(String name, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> ctx) {
                    var region = (SealedActorStateRegion) state;
                    long value = (Long) mail.value();
                    region.write(view -> {
                        view.writeInt("count", value);
                        view.writeBool("ready", value == 1);
                        check(region.trySnapshot() == null);
                        try {
                            runtime.checkpointSealedReceive(this, 1, (d, s) -> { throw new AssertionError(); });
                            throw new AssertionError("checkpoint admitted during write");
                        } catch (ReceiveFrames.Busy expected) {
                            rejected.incrementAndGet();
                        }
                        return null;
                    });
                    region.read(view -> {
                        check(region.trySnapshot() == null);
                        try {
                            runtime.checkpointSealedReceive(this, 1, (d, s) -> { throw new AssertionError(); });
                            throw new AssertionError("checkpoint admitted during read");
                        } catch (ReceiveFrames.Busy expected) {
                            rejected.incrementAndGet();
                        }
                        return null;
                    });
                    if (value == 1) {
                        runtime.checkpointSealedReceive(this, TimeUnit.SECONDS.toNanos(10), (d, snapshot) -> {
                            check(d == ReceiveFrames.Decision.CAPTURE && captured.compareAndSet(null, snapshot));
                        });
                    } else if (value == 2) {
                        check(captured.get() != null);
                        var request = runtime.checkpointSealedReceive(this, TimeUnit.SECONDS.toNanos(10),
                                (d, snapshot) -> {
                                    check(d == ReceiveFrames.Decision.CANCELLED && snapshot == null);
                                    cancelled.incrementAndGet();
                                });
                        check(request.cancel());
                    } else {
                        check(cancelled.get() == 1);
                    }
                }
            };
            var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, executor, "Counter");
            actor.send(1L);
            actor.send(2L);
            actor.send(3L);
            actor.drain().get(10, TimeUnit.SECONDS);
            var snapshot = captured.get();
            check(rejected.get() == 6 && snapshot.actor().equals(actor.id()));
            check(snapshot.incarnation() == actor.generation() && snapshot.sequence() == 0);
            check(snapshot.actorType().equals("Counter") && snapshot.codeUnit().equals("checkpoint-test"));
            check(snapshot.fields().equals(java.util.Map.of("count", 1L, "ready", true)));
            try {
                snapshot.fields().clear();
                throw new AssertionError("mutable image");
            } catch (UnsupportedOperationException expected) { }
        }
    }
}
