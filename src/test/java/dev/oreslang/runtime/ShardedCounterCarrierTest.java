package dev.oreslang.runtime;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
final class ShardedCounterCarrierTest {
    @Test
    void growthMakesNewCellsWritableAndShrinkKeepsThem() throws Exception {
        var counter = new ShardedCounter(false, 1);
        counter.addLong(7);
        counter.setParallelism(8);
        assertEquals(7, counter.longValue());
        Thread writer;
        do {
            writer = Thread.ofPlatform().unstarted(() -> counter.addLong(11));
        } while (writer.threadId() % 8 == 0);
        writer.start();
        writer.join();
        counter.setParallelism(1);
        assertEquals(7L, counter.loadShard(0));
        assertEquals(11L, counter.loadShard(writer.threadId() % 8));
        assertEquals(8, counter.retainedShards());
        assertEquals(18, counter.longValue());
    }

    @Test
    void automaticWidthTracksNativeCarriersUntilExplicitResize() throws Exception {
        var pool = new NativeCarrierExecutor(1, 4, 16, "counter-carrier-");
        try {
            var counter = pool.submit(() -> new ShardedCounter(false)).get(5, TimeUnit.SECONDS);
            assertEquals(1, counter.retainedShards());
            pool.setCorePoolSize(4);
            int slot = pool.submit(() -> {
                counter.addLong(7);
                return NativeCarrierExecutor.currentCarrierSlot();
            }).get(5, TimeUnit.SECONDS);
            assertEquals(4, counter.retainedShards());
            assertEquals(7L, counter.loadShard(slot));
            pool.setCorePoolSize(1);
            pool.submit(() -> counter.addLong(11)).get(5, TimeUnit.SECONDS);
            assertEquals(4, counter.retainedShards());
            assertEquals(18, counter.longValue());
            assertEquals(slot == 0 ? 18L : 11L, counter.loadShard(0));
            counter.setParallelism(1);
            pool.setCorePoolSize(4);
            for (int i = 0; i < 16; i++) {
                pool.submit(() -> counter.addLong(1)).get(5, TimeUnit.SECONDS);
            }
            assertEquals(slot == 0 ? 34L : 27L, counter.loadShard(0));
            assertEquals(34L, counter.longValue());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void localityPoolChoosesItsOwnSlotAndWidth() throws Exception {
        var pool = new LocalityCarrierPool(3, 16, Thread.ofPlatform().daemon().factory(), 0, 2);
        try {
            pool.prestartAll();
            pool.submit(() -> {
                ShardedCounter counter = new ShardedCounter(true);
                assertEquals(3, counter.retainedShards());
                counter.addDouble(1.25);
                assertEquals(1.25, counter.loadShard(pool.currentSlot()));
            }).get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
