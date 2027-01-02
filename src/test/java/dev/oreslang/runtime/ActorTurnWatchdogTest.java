package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
final class ActorTurnWatchdogTest {
    @Test
    void watchdogObservesBusyActorWithoutInterruptingOrReenteringItsCarrier()
            throws Exception {
        AtomicBoolean release = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch flagged = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                entered.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!release.get() && System.nanoTime() < deadline) {
                    context.runtime().schedulerSafepoint();
                    if (context.runtime().watchdogPreemptionRequested()) {
                        flagged.countDown();
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        interrupted.set(true);
                    }
                    Thread.onSpinWait();
                }
                context.self().stop();
            });
            try {
                actor.send("busy");
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(flagged.await(3, TimeUnit.SECONDS),
                        "independent watchdog must run while a carrier is occupied");
                ActorRuntime.WatchdogNotice notice = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (notice == null && System.nanoTime() < deadline) {
                    notice = runtime.pollWatchdogNotice().orElse(null);
                    if (notice == null) Thread.onSpinWait();
                }
                assertTrue(notice != null, "trusted host must observe the overrun");
                assertEquals(actor.id(), notice.actorId());
                assertEquals(ActorRuntime.ActorKind.SHARED, notice.kind());
                assertTrue(notice.elapsedNanos() >= ActorTurnWatchdog.OVERRUN_NANOS);
                assertTrue(runtime.watchdogOverruns() >= 1);
                assertFalse(interrupted.get(), "watchdog must never interrupt the carrier");
            } finally {
                release.set(true);
            }
            assertTrue(actor.awaitTermination(3, TimeUnit.SECONDS));
            assertFalse(interrupted.get());
        }
    }

    @Test
    void retiringLeaseSuppressesStaleNoticesForReusedCarriers() throws Exception {
        AtomicInteger notices = new AtomicInteger();
        ActorTurnWatchdog.Lease lease =
                ActorTurnWatchdog.enter(ignored -> notices.incrementAndGet());
        lease.close();
        Thread.sleep(20);
        assertEquals(0, notices.get());
        assertFalse(lease.preemptionRequested());
    }

    @Test
    void brokenObserverCannotStarveIndependentWatchdogLeases() throws Exception {
        long priorErrors = ActorTurnWatchdog.observerFailures();
        AtomicInteger survivingNotices = new AtomicInteger();
        try (ActorTurnWatchdog.Lease broken = ActorTurnWatchdog.enter(
                     ignored -> { throw new IllegalStateException("observer failed"); });
             ActorTurnWatchdog.Lease healthy = ActorTurnWatchdog.enter(
                     ignored -> survivingNotices.incrementAndGet())) {
            // Independent scanner may race this deterministic explicit scan.
            ActorTurnWatchdog.scanAt(System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(8));
            assertTrue(broken.preemptionRequested());
            assertTrue(healthy.preemptionRequested(),
                    "failure in one callback must not suppress peer lease");
            assertEquals(1, survivingNotices.get(),
                    "each lease must be observed at most once");
            assertTrue(ActorTurnWatchdog.observerFailures() >= priorErrors + 1);
            ActorTurnWatchdog.scanAt(System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(12));
            assertEquals(1, survivingNotices.get(),
                    "failed/retired callback must not replay");
        }
    }

    @Test
    void actorCannotDrainHostWatchdogNoticesOrReadGlobalMetrics() throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger denied = new AtomicInteger();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                try {
                    context.runtime().pollWatchdogNotice();
                } catch (SecurityException expected) {
                    denied.incrementAndGet();
                }
                try {
                    context.runtime().watchdogOverruns();
                } catch (SecurityException expected) {
                    denied.incrementAndGet();
                }
                try {
                    context.runtime().watchdogNoticesDropped();
                } catch (SecurityException expected) {
                    denied.incrementAndGet();
                }
                try {
                    context.runtime().watchdogObserverFailures();
                } catch (SecurityException expected) {
                    denied.incrementAndGet();
                }
                completed.countDown();
                context.self().stop();
            });
            actor.send("probe");
            assertTrue(completed.await(3, TimeUnit.SECONDS));
            assertTrue(actor.awaitTermination(3, TimeUnit.SECONDS));
            assertEquals(4, denied.get(), "all global diagnostics are host-only");
            // Host/supervisor access remains available.
            assertTrue(runtime.watchdogOverruns() >= 0);
            assertTrue(runtime.watchdogNoticesDropped() >= 0);
            assertTrue(runtime.watchdogObserverFailures() >= 0);
            runtime.pollWatchdogNotice();
        }
    }

    @Test
    void logicalSchedulerTaskReceivesRequestAndReleasesLease() throws Exception {
        try (OresScheduler scheduler = new OresScheduler(1)) {
            var result = scheduler.start(resume -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!OresScheduler.preemptionRequested()
                        && System.nanoTime() < deadline) {
                    OresScheduler.checkpointCurrentTurn();
                    Thread.onSpinWait();
                }
                return OresScheduler.done(OresScheduler.preemptionRequested());
            });
            assertTrue(result.get(5, TimeUnit.SECONDS));
            assertTrue(scheduler.watchdogOverruns() >= 1);
            assertFalse(OresScheduler.preemptionRequested(),
                    "host must not retain the carrier's watchdog identity");
        }
    }

    @Test
    void idleWatchdogStopsPeriodicScanning() throws Exception {
        // Make sure the monitor exists, then let it observe that no lease is active.
        ActorTurnWatchdog.enter(ignored -> { }).close();
        assertTrue(ActorTurnWatchdog.monitorStarted());
        Thread.sleep(50);
        long before = ActorTurnWatchdog.scans();
        Thread.sleep(300);
        long idleScans = ActorTurnWatchdog.scans() - before;
        // A 2 ms fixed-rate scanner would do ~150 scans here.
        assertTrue(idleScans <= 2, "idle watchdog kept scanning: " + idleScans);
    }

    @Test
    void leaseAfterIdleWakesWatchdogPromptly() throws Exception {
        ActorTurnWatchdog.enter(ignored -> { }).close();
        Thread.sleep(50); // monitor is now parked idle
        java.util.concurrent.CountDownLatch noticed = new java.util.concurrent.CountDownLatch(1);
        long start = System.nanoTime();
        try (ActorTurnWatchdog.Lease lease = ActorTurnWatchdog.enter(ignored -> noticed.countDown())) {
            assertTrue(noticed.await(2, TimeUnit.SECONDS));
            long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            // The idle park is bounded at 1 s; an overrun must be seen well before that.
            assertTrue(waitedMillis < 500, "overrun noticed only after " + waitedMillis + " ms");
            assertTrue(lease.preemptionRequested());
        }
    }

    @Test
    void nestedLeasesAreEachWatchedUntilTheyClose() {
        AtomicInteger outerNotices = new AtomicInteger();
        AtomicInteger innerNotices = new AtomicInteger();
        ActorTurnWatchdog.Lease outer = ActorTurnWatchdog.enter(ignored -> outerNotices.incrementAndGet());
        ActorTurnWatchdog.Lease inner = ActorTurnWatchdog.enter(ignored -> innerNotices.incrementAndGet());
        try {
            inner.close();
            int before = innerNotices.get(); // the monitor may have run before the close
            ActorTurnWatchdog.scanAt(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(8));
            assertEquals(before, innerNotices.get(), "a closed inner turn is not reported");
            assertEquals(1, outerNotices.get(), "the turn around it is still watched");
        } finally {
            outer.close();
        }
    }

    @Test
    void leaseClosedBeforeTheOneInsideItLeavesThatOneWatched() {
        AtomicInteger outerNotices = new AtomicInteger();
        AtomicInteger innerNotices = new AtomicInteger();
        ActorTurnWatchdog.Lease outer = ActorTurnWatchdog.enter(ignored -> outerNotices.incrementAndGet());
        ActorTurnWatchdog.Lease inner = ActorTurnWatchdog.enter(ignored -> innerNotices.incrementAndGet());
        outer.close();
        int before = outerNotices.get(); // the monitor may have run before the close
        try {
            ActorTurnWatchdog.scanAt(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(8));
            assertEquals(before, outerNotices.get());
            assertEquals(1, innerNotices.get());
        } finally {
            inner.close();
        }
    }

    @Test
    void endedThreadsAreForgotten() throws Exception {
        for (int i = 0; i < 50; i++) {
            Thread turn = Thread.ofPlatform().start(() -> ActorTurnWatchdog.enter(ignored -> { }).close());
            turn.join();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        // Other tests may keep a few carriers; the fifty ended threads must go.
        while (ActorTurnWatchdog.slotCount() >= 50 && System.nanoTime() < deadline) Thread.sleep(20);
        assertTrue(ActorTurnWatchdog.slotCount() < 50, "slots: " + ActorTurnWatchdog.slotCount());
    }
}
