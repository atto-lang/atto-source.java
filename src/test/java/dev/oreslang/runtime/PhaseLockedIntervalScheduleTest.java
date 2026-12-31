package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class PhaseLockedIntervalScheduleTest {
    @Test
    void phaseDoesNotDriftAndBacklogIsSkipped() {
        assertEquals(new PhaseLockedIntervalSchedule.Release(1, 10, 0),
                PhaseLockedIntervalSchedule.next(10, 0, 0));
        assertEquals(new PhaseLockedIntervalSchedule.Release(2, 7, 0),
                PhaseLockedIntervalSchedule.next(10, 1, 13));
        assertEquals(new PhaseLockedIntervalSchedule.Release(3, 0, 1),
                PhaseLockedIntervalSchedule.next(10, 1, 35));
        assertEquals(new PhaseLockedIntervalSchedule.Release(4, 5, 0),
                PhaseLockedIntervalSchedule.next(10, 3, 35));
        assertEquals(new PhaseLockedIntervalSchedule.Release(4, 0, 0),
                PhaseLockedIntervalSchedule.next(10, 3, 40));
    }

    @Test
    void delayedReceiptRecomputesLatestDueWithoutPublishingEarly() {
        var arm = PhaseLockedIntervalSchedule.next(10, 1, 13);
        assertEquals(2, arm.index());
        assertThrows(IllegalStateException.class,
                () -> PhaseLockedIntervalSchedule.receipt(10, 1, arm.index(), 19));
        assertEquals(new PhaseLockedIntervalSchedule.Release(5, 0, 3),
                PhaseLockedIntervalSchedule.receipt(10, 1, arm.index(), 59));
        assertThrows(ArithmeticException.class,
                () -> PhaseLockedIntervalSchedule.receipt(1, 0, 1, Long.MAX_VALUE));
        assertThrows(IllegalStateException.class,
                () -> PhaseLockedIntervalSchedule.receipt(10, 1, 1, 59));
    }

    @Test
    void invalidAndOverflowInputsReject() {
        assertThrows(IllegalArgumentException.class,
                () -> PhaseLockedIntervalSchedule.next(0, 0, 0));
        assertThrows(IllegalArgumentException.class,
                () -> PhaseLockedIntervalSchedule.next(1, -1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> PhaseLockedIntervalSchedule.next(1, 0, -1));
        assertThrows(ArithmeticException.class,
                () -> PhaseLockedIntervalSchedule.next(1, Long.MAX_VALUE, 0));
        assertThrows(ArithmeticException.class,
                () -> PhaseLockedIntervalSchedule.next(Long.MAX_VALUE, 1, 0));
        assertThrows(ArithmeticException.class,
                () -> PhaseLockedIntervalSchedule.next(1, 0, Long.MAX_VALUE));
        assertThrows(ArithmeticException.class,
                () -> PhaseLockedIntervalSchedule.next(1, Long.MAX_VALUE - 1, Long.MAX_VALUE - 1));
        assertEquals(new PhaseLockedIntervalSchedule.Release(Long.MAX_VALUE - 1, 0, Long.MAX_VALUE - 2),
                PhaseLockedIntervalSchedule.next(1, 0, Long.MAX_VALUE - 1));
    }

    @Test
    void realTimerOwnerAndCancellationUseExistingAdmission() throws Exception {
        int permits = OresTimers.availableGlobalIntervalSlots();
        try (OresTimers timers = new OresTimers();
             OresTimers.Interval interval = timers.phaseLockedIntervalNanos(
                     TimeUnit.MILLISECONDS.toNanos(1))) {
            long first = interval.next().get(5, TimeUnit.SECONDS);
            long second = interval.next().get(5, TimeUnit.SECONDS);
            assertTrue(first > 0 && second > first);
            assertEquals(second, interval.delivered());
            assertTrue(interval.cancel());
            assertFalse(interval.cancel());
            assertEquals(permits, OresTimers.availableGlobalIntervalSlots());
        }
    }
}
