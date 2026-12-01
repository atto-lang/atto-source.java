package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.runtime.OresScheduler.SuspensionReason.*;

final class SchedulerSuspensionReasonTest {
    @Test void stableSemanticIds() {
        var reasons = OresScheduler.SuspensionReason.values();
        assertEquals(14, reasons.length);
        assertArrayEquals(new int[]{0,1,2,3,4,5,6,7,8,9,10,11,12,13},
                java.util.Arrays.stream(reasons).mapToInt(OresScheduler.SuspensionReason::id).toArray());
        assertEquals(8, BACKPRESSURE.id());
        assertEquals(13, UNKNOWN_WAIT.id());
    }

    @Test void classifyExistingStepsWithoutChangingFutureOrTimerState() {
        var pending = new OresFuture<Integer>();
        var ready = OresFuture.completed(42);
        assertEquals(NONE, OresScheduler.done(42).potentialSuspensionReason());
        assertEquals(FUTURE_WAIT, OresScheduler.await(pending).potentialSuspensionReason());
        assertFalse(pending.isDone());
        assertEquals(FUTURE_WAIT, OresScheduler.await(ready).potentialSuspensionReason());
        assertTrue(ready.isDone());
        assertEquals(COOPERATIVE_YIELD, OresScheduler.cooperate().potentialSuspensionReason());
        try (var timers = new OresTimers()) {
            assertEquals(TIMER_WAIT, new OresScheduler.Sleep<Integer>(timers, 0).potentialSuspensionReason());
        }
    }
    @Test void separateReadyPendingAndCooperativeAdmission() {
        var queue = new java.util.ArrayDeque<Runnable>();
        var scheduler = OresScheduler.runtimeOwned("reason-counter-test", 1,
                queue::add, Runnable::run);
        var pending = new OresFuture<Integer>();
        try {
            var result = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.await(pending) : OresScheduler.done(42));
            queue.remove().run();
            assertEquals(1, scheduler.pendingWaitAttempts(FUTURE_WAIT));
            assertEquals(0, scheduler.readyWaitFastPaths(FUTURE_WAIT));
            assertFalse(result.isDone());
            assertThrows(UnsupportedOperationException.class, () -> pending.complete(42),
                    "public completion must not acquire producer authority");
            assertFalse(pending.isDone());
            assertTrue(pending.completeFromRuntime(42));
            queue.remove().run();
            assertEquals(42, result.join());

            var ready = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.await(OresFuture.completed(7)) : OresScheduler.done(7));
            while (!queue.isEmpty()) queue.remove().run();
            assertEquals(7, ready.join());
            assertEquals(1, scheduler.pendingWaitAttempts(FUTURE_WAIT));
            assertEquals(1, scheduler.readyWaitFastPaths(FUTURE_WAIT));

            var yielded = scheduler.<Integer>start(resume ->
                    resume.initial() ? OresScheduler.cooperate() : OresScheduler.done(9));
            while (!queue.isEmpty()) queue.remove().run();
            assertEquals(9, yielded.join());
            assertEquals(1, scheduler.admittedCooperativeYields());
            assertEquals(0, scheduler.pendingWaitAttempts(COOPERATIVE_YIELD));
        } finally {
            pending.cancel(false);
            while (!queue.isEmpty()) queue.remove().run();
            scheduler.close();
        }
    }
}
