package dev.oreslang.runtime;

import java.nio.file.Path;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The timer driver of a process starts with its first timer. The driver and the free timer slots
 * belong to the whole process, and timers that other tests left behind change both. So the checks
 * run in a JVM of their own.
 */
final class OresTimersLazyDriverTest {
    @Test @Timeout(60)
    void idleOwnerAndReadyTimeoutDoNotStartClockButAdmittedTimerDoes() throws Exception {
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Checks.class.getName()).redirectErrorStream(true).start();
        try (var out = process.inputReader()) {
            String printed = String.join("\n", out.lines().toList());
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), printed);
            assertTrue(printed.endsWith("all checks ran"), printed);
        } finally {
            process.destroyForcibly();
        }
    }

    static final class Checks {
        public static void main(String[] args) throws Exception {
            assertEquals(0L, driverThreads(), "a new JVM has no driver");
            int slots = OresTimers.availableGlobalTimerSlots();
            try (var owner = new OresTimers()) {
                assertEquals(42, owner.timeoutNanos(0, OresFuture.completed(42))
                        .get(5, TimeUnit.SECONDS));
                assertThrows(IllegalArgumentException.class, () -> owner.afterNanos(-1));
                assertEquals(0L, driverThreads(), "idle/ready/rejected paths must not start driver");
                assertEquals(slots, OresTimers.availableGlobalTimerSlots());
                var deadline = owner.afterNanos(TimeUnit.HOURS.toNanos(1));
                assertFalse(deadline.isDone());
                assertEquals(1L, driverThreads());
                assertTrue(deadline.cancel(false));
                assertEquals(0, owner.activeTimerCount());
                assertEquals(slots, OresTimers.availableGlobalTimerSlots());
                owner.afterNanos(0).get(5, TimeUnit.SECONDS);
            }
            try (var closed = new OresTimers()) {
                closed.close();
                assertThrows(RejectedExecutionException.class, () -> closed.afterNanos(0));
            }
            System.out.println("all checks ran");
        }

        private static long driverThreads() {
            return Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.isAlive() && t.getName().startsWith("ores-monotonic-timer-"))
                    .count();
        }
    }
}
