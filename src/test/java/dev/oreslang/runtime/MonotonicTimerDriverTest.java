package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class MonotonicTimerDriverTest {
    @Test
    void throwingFailureReporterCannotTerminateTimerDriver() throws InterruptedException {
        MonotonicTimerDriver driver = new MonotonicTimerDriver();
        CountDownLatch reported = new CountDownLatch(1);
        CountDownLatch later = new CountDownLatch(1);
        AtomicReference<Throwable> observed = new AtomicReference<>();
        AssertionError original = new AssertionError("runtime callback failed");
        driver.armAfter(0, () -> {
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> {
                observed.compareAndSet(null, failure);
                reported.countDown();
                throw new IllegalStateException("failure reporter failed");
            });
            throw original;
        });
        assertTrue(reported.await(5, TimeUnit.SECONDS), "failure must reach the reporter");
        assertSame(original, observed.get());
        driver.armAfter(0, later::countDown);
        assertTrue(later.await(5, TimeUnit.SECONDS), "timer driver must survive reporting failure");
        assertEquals(0, driver.outstanding());
    }
}
