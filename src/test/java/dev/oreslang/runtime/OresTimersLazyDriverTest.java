package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Run in a dedicated fresh test JVM (see native-init focused workflow). */
final class OresTimersLazyDriverTest {
    private static long driverThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith("ores-monotonic-timer-"))
                .count();
    }

    @Test @Timeout(20)
    void idleOwnerAndReadyTimeoutDoNotStartClockButAdmittedTimerDoes() throws Exception {
        // The broad suite may already have started the process-wide singleton.
        // The dedicated exact-head job requires the stronger fresh-process gate.
        long before = driverThreads();
        if (Boolean.getBoolean("ores.test.requireFreshTimerDriver")) {
            assertEquals(0L, before, "fresh JVM required");
        }
        int slots = OresTimers.availableGlobalTimerSlots();
        try (var owner = new OresTimers()) {
            assertEquals(42, owner.timeoutNanos(0, OresFuture.completed(42))
                    .get(5, TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class, () -> owner.afterNanos(-1));
            assertEquals(before, driverThreads(), "idle/ready/rejected paths must not start driver");
            assertEquals(slots, OresTimers.availableGlobalTimerSlots());
            var deadline = owner.afterNanos(TimeUnit.HOURS.toNanos(1));
            assertFalse(deadline.isDone());
            assertEquals(Math.max(1L, before), driverThreads());
            assertTrue(deadline.cancel(false));
            assertEquals(0, owner.activeTimerCount());
            assertEquals(slots, OresTimers.availableGlobalTimerSlots());
            owner.afterNanos(0).get(5, TimeUnit.SECONDS);
        }
        try (var closed = new OresTimers()) {
            closed.close();
            assertThrows(RejectedExecutionException.class, () -> closed.afterNanos(0));
        }
    }
}
