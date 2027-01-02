package dev.oreslang.runtime;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorMailTimersTest {
    static final class Clock implements ActorMailTimers.Clock {
        final LinkedHashMap<Long, Runnable> pending = new LinkedHashMap<>();
        long next;
        public long arm(long nanos, Runnable action) {
            pending.put(++next, action);
            return next;
        }
        public void cancel(long id) { pending.remove(id); }
        void tick() { pending.pollFirstEntry().getValue().run(); }
    }

    @Test void pipeRoutesFailedFuturesAndFencesCancellationAndRetirement() {
        var queue = new java.util.concurrent.LinkedBlockingQueue<ActorMailTimers.Alarm>();
        var timers = new ActorMailTimers(new Clock(), Runnable::run, queue::add);
        timers.pipe(OresFuture.failed(new IllegalStateException()), 7L, 42L);
        var failed = queue.remove();
        assertEquals(42L, failed.payload);
        assertTrue(timers.begin(failed));
        assertFalse(timers.begin(failed));
        long id = timers.pipe(OresFuture.completed(1L), 7L, 42L);
        assertTrue(timers.cancel(id));
        assertFalse(timers.begin(queue.remove()));
        var late = new OresFuture<Long>();
        timers.pipe(late, 7L, 42L);
        timers.close();
        late.completeFromRuntime(1L);
        assertTrue(queue.isEmpty());
    }

    @Test void replacementAndCancellationFenceAlreadyQueuedEvents() {
        var clock = new Clock();
        var queue = new ArrayDeque<ActorMailTimers.Alarm>();
        var timers = new ActorMailTimers(clock, Runnable::run, queue::add);
        long old = timers.schedule("refresh", 0, 1L, false, false);
        clock.tick();
        long fresh = timers.schedule("refresh", 1, 2L, false, false);
        assertFalse(timers.cancel(old));
        assertFalse(timers.begin(queue.remove()));
        clock.tick();
        assertTrue(timers.cancel(fresh));
        assertFalse(timers.begin(queue.remove()));
        assertFalse(timers.cancel("refresh"));
        assertTrue(clock.pending.isEmpty());
    }

    @Test void fullMailboxRetriesOneDeliveryAndPeriodicTicksNeverPileUp() {
        var clock = new Clock();
        var queue = new ArrayDeque<ActorMailTimers.Alarm>();
        int[] count = {0};
        var timers = new ActorMailTimers(clock, Runnable::run, alarm -> ++count[0] > 1 && queue.add(alarm));
        long key = timers.schedule(null, 10, 42L, true, false);
        clock.tick();
        assertTrue(queue.isEmpty());
        clock.tick();
        assertEquals(1, queue.size());
        assertTrue(clock.pending.isEmpty());
        assertTrue(timers.begin(queue.remove()));
        assertEquals(1, clock.pending.size());
        assertTrue(timers.cancel(key));
        assertTrue(clock.pending.isEmpty());
    }

    @Test void ordinaryMailResetsInactivityAndCloseRetiresAllCallbacks() {
        var clock = new Clock();
        var queue = new ArrayDeque<ActorMailTimers.Alarm>();
        var timers = new ActorMailTimers(clock, Runnable::run, queue::add);
        timers.schedule(null, 5, 42L, false, true);
        clock.tick();
        assertTrue(timers.begin(null));
        assertFalse(timers.begin(queue.remove()));
        clock.tick();
        assertTrue(timers.begin(queue.remove()));
        assertTrue(clock.pending.isEmpty());
        for (int i = 0; i < 64; i++) timers.schedule(null, 1, 0L, false, false);
        assertThrows(RejectedExecutionException.class, () -> timers.schedule(null, 1, 0L, false, false));
        var racing = clock.pending.firstEntry().getValue();
        timers.close();
        racing.run();
        assertTrue(queue.isEmpty());
        assertTrue(clock.pending.isEmpty());
    }
}
