package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Runtime witnesses for the bounded early-failure accounting abstraction. */
final class PhysicalReceiptDiagnosticRefinementTest {
    @Test
    void suppressedCountSaturatesWithoutWrapOrFalseCleanRetirement() throws Exception {
        var registry = new TaskOwnedLeases.Registry();
        var failures = new ArrayList<Throwable>();
        for (int i = 0; i < 64; i++) {
            var cause = new IllegalStateException("retained-" + i);
            failures.add(cause);
            registry.trackPhysicalSettlement(CompletableFuture.failedFuture(cause));
        }

        // Seed only the unreachable-in-practice prefix count, on a quiescent
        // test-only registry. Every subsequent transition uses production code.
        Field counter = TaskOwnedLeases.Registry.class.getDeclaredField("suppressedEarlyFailures");
        assertTrue(counter.trySetAccessible());
        counter.setLong(registry, Long.MAX_VALUE - 1);
        registry.trackPhysicalSettlement(CompletableFuture.failedFuture(
                new IllegalStateException("reach maximum")));
        assertEquals(Long.MAX_VALUE, counter.getLong(registry));
        registry.trackPhysicalSettlement(CompletableFuture.failedFuture(
                new IllegalStateException("must not wrap")));
        assertEquals(Long.MAX_VALUE, counter.getLong(registry));
        registry.trackPhysicalSettlement(CompletableFuture.completedFuture(null));
        assertEquals(Long.MAX_VALUE, counter.getLong(registry));

        var retirement = registry.releaseOnRetirementAsync();
        var observed = retirement.get(3, TimeUnit.SECONDS);
        assertEquals(65, observed.size());
        for (int i = 0; i < 64; i++) assertSame(failures.get(i), observed.get(i));
        assertEquals("at least " + Long.MAX_VALUE + " additional early lease release failures",
                observed.get(64).getMessage());
        assertSame(retirement, registry.releaseOnRetirementAsync());
        assertSame(observed, retirement.get(3, TimeUnit.SECONDS));
    }

    @Test
    void saturatedEarlyDiagnosticsCannotHidePendingReceiptFailure() throws Exception {
        var registry = new TaskOwnedLeases.Registry();
        var early = new IllegalStateException("early failure");
        for (int i = 0; i < 80; i++) {
            registry.trackPhysicalSettlement(CompletableFuture.failedFuture(early));
        }
        var pending = new CompletableFuture<Void>();
        var late = new IllegalArgumentException("snapshot-owned failure");
        registry.trackPhysicalSettlement(pending);
        var retirement = registry.releaseOnRetirementAsync();
        assertFalse(retirement.isDone());
        pending.completeExceptionally(late);
        List<Throwable> errors = retirement.get(3, TimeUnit.SECONDS);
        assertEquals(66, errors.size());
        for (int i = 0; i < 64; i++) assertSame(early, errors.get(i));
        assertEquals("16 additional early lease release failures", errors.get(64).getMessage());
        assertSame(late, errors.get(65));
        assertSame(retirement, registry.releaseOnRetirementAsync());
    }
}
