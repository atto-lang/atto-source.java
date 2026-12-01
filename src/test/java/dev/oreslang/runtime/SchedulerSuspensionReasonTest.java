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
            assertEquals(TIMER_WAIT, OresScheduler.sleepNanos(timers, 0).potentialSuspensionReason());
        }
    }
}
