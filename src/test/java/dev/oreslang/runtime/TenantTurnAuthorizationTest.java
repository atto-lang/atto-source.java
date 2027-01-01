package dev.oreslang.runtime;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantTurnAuthorizationTest {
    private static <T> OresFuture<T> start(OresScheduler scheduler,
            OresScheduler.Task<T> task, BooleanSupplier guard) {
        return scheduler.startTenantTask(task, () -> {}, TimeUnit.SECONDS.toNanos(30),
                new IllegalStateException("deadline"), () -> {}, guard);
    }

    @Test void trustedDirectAndMissingAuthority() throws Exception {
        try (var scheduler = new OresScheduler(1)) {
            assertEquals("ok", scheduler.start(r -> OresScheduler.done("ok")).get(5, TimeUnit.SECONDS));
            assertThrows(NullPointerException.class, () ->
                    start(scheduler, r -> OresScheduler.done("bad"), null));
        }
    }

    @Test void deniedOrUnavailableAuthorityNeverEntersTask() throws Exception {
        try (var scheduler = new OresScheduler(1)) {
            var calls = new AtomicInteger();
            for (BooleanSupplier check : new BooleanSupplier[]{
                    () -> false, () -> { throw new IllegalStateException("offline"); }}) {
                var future = start(scheduler, r -> OresScheduler.done(calls.incrementAndGet()), check);
                assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(0, calls.get());
        }
    }

    @Test void revocationBetweenTurnsStopsContinuation() throws Exception {
        try (var scheduler = new OresScheduler(1)) {
            var checks = new AtomicInteger();
            var calls = new AtomicInteger();
            OresFuture<String> future = start(scheduler, r ->
                    calls.incrementAndGet() == 1 ? OresScheduler.cooperate() : OresScheduler.done("bad"),
                    () -> checks.incrementAndGet() == 1);
            var failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertInstanceOf(SecurityException.class, failure.getCause());
            assertEquals(1, calls.get());
            assertEquals(2, checks.get());
        }
    }

    @Test void deniedCleanupAwareResumeQuarantinesFrames() throws Exception {
        try (var scheduler = new OresScheduler(1)) {
            var calls = new AtomicInteger();
            OresScheduler.CleanupAwareTask<String> task = r ->
                    calls.incrementAndGet() == 1 ? OresScheduler.cooperate() : OresScheduler.done("bad");
            var future = start(scheduler, task, () -> calls.get() == 0);
            assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertEquals(1, calls.get());
            assertTrue(scheduler.hasIncompleteCleanup());
        }
    }
}
