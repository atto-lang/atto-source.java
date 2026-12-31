package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TenantExecutionLeaseTest {
    private static TenantExecutionLease.Binding binding(long revision) {
        return new TenantExecutionLease.Binding("a", "domain", 1, revision,
                "a".repeat(64), "b".repeat(64), 5, "separate_process");
    }

    @Test void expiryIsTerminalAndOneRuntimeOwnsTheGrant() {
        var now = new AtomicLong(50);
        var live = new AtomicReference<>(binding(1));
        var lease = new TenantExecutionLease(binding(1), live, 10, now::get);
        lease.claim();
        assertThrows(SecurityException.class, lease::claim);
        now.set(59);
        lease.requireCurrent();
        now.set(60);
        assertThrows(SecurityException.class, lease::requireCurrent);
        now.set(51);
        assertThrows(SecurityException.class, lease::requireCurrent);
    }

    @Test void losingAuthorityOrChangingRevisionCannotReopen() {
        for (var replacement : new TenantExecutionLease.Binding[]{null, binding(2)}) {
            var live = new AtomicReference<>(binding(1));
            var lease = new TenantExecutionLease(binding(1), live, 10, () -> 1);
            lease.claim();
            live.set(replacement);
            assertThrows(SecurityException.class, lease::requireCurrent);
            live.set(binding(1));
            assertThrows(SecurityException.class, lease::requireCurrent);
        }
    }

    @Test void revokeDuringFirstTurnFencesNextTurn() throws Exception {
        var lease = new TenantExecutionLease(binding(1), new AtomicReference<>(binding(1)),
                TimeUnit.SECONDS.toNanos(30));
        lease.claim();
        var calls = new AtomicLong();
        try (var scheduler = new OresScheduler(1)) {
            OresFuture<String> future = scheduler.startTenantTask(r -> {
                if (calls.incrementAndGet() != 1) return OresScheduler.done("unexpected");
                lease.revoke();
                return OresScheduler.cooperate();
            }, () -> {}, TimeUnit.SECONDS.toNanos(20), new IllegalStateException("deadline"),
                    () -> {}, lease::permits);
            var failure = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
            assertInstanceOf(SecurityException.class, failure.getCause());
            assertEquals(1L, calls.get());
        }
    }
}
