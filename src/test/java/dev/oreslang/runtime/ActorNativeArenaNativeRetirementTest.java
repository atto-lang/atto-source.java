package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Actual JNI native region/slab allocation and retirement, not a guest AOT test. */
@Timeout(30)
final class ActorNativeArenaNativeRetirementTest {
    private static final class Ledger {
        final AtomicLong charged = new AtomicLong();
        final AtomicInteger reservations = new AtomicInteger();
        final AtomicInteger refunded = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger failNext = new AtomicInteger();
        Runnable reserve(int bytes) {
            charged.addAndGet(bytes);
            reservations.incrementAndGet();
            return () -> {
                attempts.incrementAndGet();
                if (failNext.getAndUpdate(n -> Math.max(0,n-1)) > 0)
                    throw new IllegalStateException("retryable refund");
                charged.addAndGet(-bytes);
                refunded.incrementAndGet();
            };
        }
    }

    @Test
    void successfulNativeRegionRevokesBeforeRetryableRefund() {
        var ledger = new Ledger();
        try (var arena = new ActorNativeArena(256, () -> {}, ledger::reserve)) {
            var first = arena.region(32);
            var sibling = arena.region(32);
            assertEquals(0L, first.readLong(0));
            first.writeLong(0, 123L);
            sibling.writeLong(0, 456L);
            long oldOffset = first.nativeOffset();
            ledger.failNext.set(1);
            assertEquals("retryable refund",
                    assertThrows(IllegalStateException.class, first::close).getMessage());
            assertTrue(first.closed());
            assertThrows(IllegalStateException.class, () -> first.readLong(0));
            assertEquals(64, ledger.charged.get());
            assertEquals(456L, sibling.readLong(0));
            first.close();
            first.close();
            assertEquals(32, ledger.charged.get());
            assertEquals(1, ledger.refunded.get());
            var replacement = arena.region(32);
            assertTrue(replacement.nativeOffset() > oldOffset);
            assertEquals(0L, replacement.readLong(0));
            replacement.close();
            sibling.close();
            assertEquals(0, ledger.charged.get());
            assertEquals(3, ledger.refunded.get());
            assertEquals(4, ledger.attempts.get());
        }
        assertEquals(3, ledger.reservations.get());
        assertEquals(3, ledger.refunded.get());
    }

    @Test
    void nativeSlabAndRegionRetireAcrossArenaCloseRetry() {
        var ledger = new Ledger();
        var arena = new ActorNativeArena(8192, () -> {}, ledger::reserve);
        try {
            var region = arena.region(64);
            region.writeLong(0, 77);
            var fields = arena.fields(List.of("v"), null);
            fields.put("v", 42L);
            assertEquals(42L, fields.get("v"));
            assertEquals(4160, ledger.charged.get());
            ledger.failNext.set(1);
            assertEquals("retryable refund",
                    assertThrows(IllegalStateException.class, arena::close).getMessage());
            assertTrue(region.closed());
            assertThrows(IllegalStateException.class, () -> region.readLong(0));
            assertThrows(IllegalStateException.class, () -> fields.get("v"));
            assertEquals(4160, ledger.charged.get());
            arena.close();
            arena.close();
            assertEquals(0, ledger.charged.get());
            assertEquals(2, ledger.reservations.get());
            assertEquals(2, ledger.refunded.get());
            assertEquals(3, ledger.attempts.get());
        } finally {
            ledger.failNext.set(0);
            arena.close();
        }
    }

    @Test
    void liveNativeLeasePreventsRetirementUntilForeignCompletion() throws Exception {
        var ledger = new Ledger();
        try (var arena = new ActorNativeArena(256, () -> {}, ledger::reserve);
             var pool = Executors.newFixedThreadPool(2)) {
            var region = arena.region(32);
            region.writeLong(0, 91L);
            var lease = region.leaseReadOnly(0, 8);
            try {
                var gate = new CountDownLatch(1);
                var close = pool.submit(() -> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS));
                    assertThrows(IllegalStateException.class, arena::close);
                    return null;
                });
                var regionClose = pool.submit(() -> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS));
                    assertThrows(IllegalStateException.class, region::close);
                    return null;
                });
                gate.countDown();
                close.get(5, TimeUnit.SECONDS);
                regionClose.get(5, TimeUnit.SECONDS);
                assertFalse(region.closed());
                assertEquals(32, ledger.charged.get());
                assertEquals(0, ledger.attempts.get());
                assertEquals(91L, lease.readLong(0));
                assertThrows(IllegalStateException.class, () -> region.writeLong(0, 92L));
                pool.submit(lease::close).get(5, TimeUnit.SECONDS);
                assertThrows(IllegalStateException.class, () -> lease.readLong(0));
                arena.close();
                assertTrue(region.closed());
                assertEquals(0, ledger.charged.get());
                assertEquals(1, ledger.refunded.get());
                System.out.println("NATIVE_REGION_RETIREMENT_PASS actualJNI=true");
            } finally {
                lease.close();
            }
        }
    }
}
