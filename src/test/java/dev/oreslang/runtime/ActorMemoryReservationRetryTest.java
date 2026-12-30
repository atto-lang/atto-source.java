package dev.oreslang.runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class ActorMemoryReservationRetryTest {
    private static ActorRuntime.ActorMemorySlice slice(ActorRuntime runtime, ActorChargeLedger ledger)
            throws Exception {
        Constructor<ActorRuntime.ActorMemorySlice> c = ActorRuntime.ActorMemorySlice.class
                .getDeclaredConstructor(ActorRuntime.class, ActorRuntime.ActorId.class,
                        long.class, ActorChargeLedger.class);
        assertTrue(c.trySetAccessible());
        return c.newInstance(runtime, ActorRuntime.ActorId.create(), 16L, ledger);
    }

    private static ActorRuntime.MemoryReservation reserve(ActorRuntime.ActorMemorySlice slice, long bytes)
            throws Exception {
        Method m = ActorRuntime.ActorMemorySlice.class.getDeclaredMethod("reserve", long.class, String.class);
        assertTrue(m.trySetAccessible());
        return (ActorRuntime.MemoryReservation) m.invoke(slice, bytes, "retry test");
    }

    private static AtomicLong aggregate(ActorRuntime runtime) throws Exception {
        Field f = ActorRuntime.class.getDeclaredField("privateMemoryBytes");
        assertTrue(f.trySetAccessible());
        return (AtomicLong) f.get(runtime);
    }

    @Test
    void failedRefundRetainsReservationIdentityForRetry() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            ActorChargeLedger ledger = new ActorChargeLedger(16);
            try (ActorRuntime.ActorMemorySlice slice = slice(runtime, ledger)) {
                ActorRuntime.MemoryReservation first = reserve(slice, 3);
                ActorRuntime.MemoryReservation sibling = reserve(slice, 4);
                AtomicLong aggregate = aggregate(runtime);
                assertEquals(7, aggregate.get());
                // Simulate a pre-effect aggregate refund rejection. Restore
                // the synthetic inconsistency before retrying or closing.
                aggregate.set(0);
                try {
                    assertThrows(IllegalStateException.class, first::close);
                    assertEquals(7, slice.usedBytes());
                    assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));
                    assertEquals(0, aggregate.get());
                } finally {
                    aggregate.set(7);
                }
                first.close();
                first.close();
                assertEquals(4, slice.usedBytes());
                assertEquals(4, ledger.used(ActorChargeLedger.Kind.SLICE));
                assertEquals(4, runtime.privateMemoryBytes());
                sibling.close();
                assertEquals(0, slice.usedBytes());
                assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
                assertEquals(0, runtime.privateMemoryBytes());
            }
        }
    }

    @Test
    void duplicateHandleCloseAndBulkCloseRefundOnlyOnce() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            ExecutorService pool = Executors.newFixedThreadPool(3);
            try {
                for (int i = 0; i < 100; i++) {
                    ActorChargeLedger ledger = new ActorChargeLedger(16);
                    try (ActorRuntime.ActorMemorySlice slice = slice(runtime, ledger)) {
                        ActorRuntime.MemoryReservation first = reserve(slice, 3);
                        ActorRuntime.MemoryReservation sibling = reserve(slice, 4);
                        CountDownLatch start = new CountDownLatch(1);
                        Future<?> a = pool.submit(() -> { start.await(); first.close(); return null; });
                        Future<?> b = pool.submit(() -> { start.await(); first.close(); return null; });
                        Future<?> c = pool.submit(() -> { start.await(); slice.close(); return null; });
                        start.countDown();
                        a.get(5, TimeUnit.SECONDS);
                        b.get(5, TimeUnit.SECONDS);
                        c.get(5, TimeUnit.SECONDS);
                        sibling.close();
                        first.close();
                        assertEquals(0, slice.usedBytes());
                        assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
                        assertEquals(0, runtime.privateMemoryBytes());
                    }
                }
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void bulkRefundFailureRetainsDebtForConcurrentRetry() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            ActorChargeLedger ledger = new ActorChargeLedger(16);
            try (ActorRuntime.ActorMemorySlice slice = slice(runtime, ledger)) {
                ActorRuntime.MemoryReservation first = reserve(slice, 3);
                ActorRuntime.MemoryReservation sibling = reserve(slice, 4);
                AtomicLong aggregate = aggregate(runtime);
                aggregate.set(0);
                try {
                    assertThrows(IllegalStateException.class, slice::close);
                    assertTrue(slice.closed());
                    assertEquals(0, slice.usedBytes());
                    assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));
                    assertEquals(0, aggregate.get());
                    assertThrows(IllegalStateException.class, slice::close);
                    assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));
                    first.close();
                    sibling.close();
                    assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));
                } finally {
                    aggregate.set(7);
                }
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    CountDownLatch start = new CountDownLatch(1);
                    java.util.List<Future<?>> retries = new java.util.ArrayList<>();
                    for (int i=0; i<16; i++) {
                        retries.add(pool.submit(() -> { start.await(); slice.close(); return null; }));
                    }
                    start.countDown();
                    for (Future<?> retry : retries) retry.get(5, TimeUnit.SECONDS);
                } finally {
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
                assertEquals(0, runtime.privateMemoryBytes());
                slice.close();
                first.close();
                sibling.close();
                assertEquals(0, runtime.privateMemoryBytes());
            }
        }
    }
}
