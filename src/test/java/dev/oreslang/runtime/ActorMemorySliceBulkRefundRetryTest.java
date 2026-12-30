package dev.oreslang.runtime;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorMemorySliceBulkRefundRetryTest {
    private static ActorRuntime.ActorMemorySlice newSlice(
            ActorRuntime runtime, ActorChargeLedger ledger) throws Exception {
        Constructor<ActorRuntime.ActorMemorySlice> c = ActorRuntime.ActorMemorySlice.class
                .getDeclaredConstructor(ActorRuntime.class, ActorRuntime.ActorId.class,
                        long.class, ActorChargeLedger.class);
        assertTrue(c.trySetAccessible());
        return c.newInstance(runtime, ActorRuntime.ActorId.create(), 16L, ledger);
    }

    private static ActorRuntime.MemoryReservation reserve(
            ActorRuntime.ActorMemorySlice slice, long bytes) throws Exception {
        Method m = ActorRuntime.ActorMemorySlice.class.getDeclaredMethod(
                "reserve", long.class, String.class);
        assertTrue(m.trySetAccessible());
        return (ActorRuntime.MemoryReservation) m.invoke(slice, bytes, "bulk retry test");
    }

    private static AtomicLong aggregate(ActorRuntime runtime) throws Exception {
        Field f = ActorRuntime.class.getDeclaredField("privateMemoryBytes");
        assertTrue(f.trySetAccessible());
        return (AtomicLong) f.get(runtime);
    }

    @Test
    void failedBulkRefundRetainsDebtAndLaterCloseRetriesWithoutRepeatingCleanup() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            ActorChargeLedger ledger = new ActorChargeLedger(16);
            ActorRuntime.ActorMemorySlice slice = newSlice(runtime, ledger);
            reserve(slice, 3);
            reserve(slice, 4);
            AtomicLong aggregate = aggregate(runtime);
            assertEquals(7, aggregate.get());
            aggregate.set(0); // Force a pre-effect aggregate-accounting rejection.
            assertThrows(IllegalStateException.class, slice::close);
            assertTrue(slice.closed());
            assertEquals(0, slice.usedBytes());
            assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));
            assertEquals(0, aggregate.get());

            // A second failed attempt must retain the exact same debt.
            assertThrows(IllegalStateException.class, slice::close);
            assertEquals(7, ledger.used(ActorChargeLedger.Kind.SLICE));

            aggregate.set(7);
            slice.close();
            assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
            assertEquals(0, aggregate.get());
            slice.close(); // Settled close is idempotent.
            assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
            assertEquals(0, aggregate.get());
        }
    }

    @Test
    void concurrentRetryAndDuplicateCloseSettleBulkDebtExactlyOnce() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            ActorChargeLedger ledger = new ActorChargeLedger(16);
            ActorRuntime.ActorMemorySlice slice = newSlice(runtime, ledger);
            reserve(slice, 5);
            AtomicLong aggregate = aggregate(runtime);
            aggregate.set(0);
            assertThrows(IllegalStateException.class, slice::close);
            aggregate.set(5);

            ExecutorService workers = Executors.newFixedThreadPool(8);
            try {
                CountDownLatch start = new CountDownLatch(1);
                Future<?>[] results = new Future<?>[8];
                for (int i = 0; i < results.length; i++) {
                    results[i] = workers.submit(() -> {
                        start.await();
                        slice.close();
                        return null;
                    });
                }
                start.countDown();
                for (Future<?> result : results) result.get(5, TimeUnit.SECONDS);
                assertEquals(0, ledger.used(ActorChargeLedger.Kind.SLICE));
                assertEquals(0, aggregate.get());
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}
