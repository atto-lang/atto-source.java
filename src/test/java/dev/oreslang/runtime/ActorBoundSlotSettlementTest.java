package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

// Trusted host integration fixture. No guest API or external receipt authority.
// The slot monitor serializes actual claim consumption and logical release.
final class ActorBoundSlotSettlementTest {
    private static final int CAPACITY = 64;
    private static final int FREE = 0, RESERVED = 1, LIVE = 2, RETIRING = 3;
    private record Ticket(int index, int generation) {}
    private static final class Slots {
        final ActorRuntime runtime;
        final int[] generation = new int[CAPACITY];
        final int[] phase = new int[CAPACITY];
        final ActorRuntime.ActorRef<?>[] refs = new ActorRuntime.ActorRef<?>[CAPACITY];
        Slots(ActorRuntime runtime) { this.runtime = runtime; }
        synchronized Ticket reserve() {
            for (int i = 0; i < CAPACITY; i++) {
                if (phase[i] == FREE && generation[i] < 65535) {
                    phase[i] = RESERVED;
                    return new Ticket(i, ++generation[i]);
                }
            }
            return null;
        }
        private boolean matches(Ticket t, int expected) {
            return t != null && t.index >= 0 && t.index < CAPACITY &&
                generation[t.index] == t.generation && phase[t.index] == expected;
        }
        synchronized void bind(Ticket t, ActorRuntime.ActorRef<?> ref) {
            if (!matches(t, RESERVED) || refs[t.index] != null || ref == null)
                throw new IllegalStateException("invalid binding");
            for (var bound : refs) if (bound == ref) throw new IllegalStateException("duplicate handle");
            refs[t.index] = ref;
            phase[t.index] = LIVE;
        }
        synchronized void beginRetire(Ticket t) {
            if (!matches(t, LIVE)) throw new IllegalStateException("not live");
            phase[t.index] = RETIRING;
            refs[t.index].stop();
        }
        synchronized boolean settle(Ticket t) {
            if (!matches(t, RETIRING)) return false;
            var ref = refs[t.index];
            // Only the retained handle can authorize this slot. No caller
            // address, boolean, or completed future can fabricate a receipt.
            if (ref == null || !ref.tryClaimCleanRetirement(ref.address())) return false;
            refs[t.index] = null;
            phase[t.index] = FREE;
            return true;
        }
        synchronized int occupied() {
            int n = 0;
            for (int p : phase) if (p != FREE) n++;
            return n;
        }
    }

    @Test
    void twoClaimsRaceButOnlyOneSlotReleaseAndReuseOccurs() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            Slots slots = new Slots(runtime);
            var t = slots.reserve();
            var ref = runtime.<Integer>spawn(() -> (m,c) -> {});
            ref.getReady().get(5, TimeUnit.SECONDS);
            slots.bind(t, ref);
            assertFalse(slots.settle(t));
            slots.beginRetire(t);
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            try (var pool = Executors.newFixedThreadPool(2)) {
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return slots.settle(t); });
                var b = pool.submit(() -> { start.await(); return slots.settle(t); });
                start.countDown();
                assertNotEquals(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
            }
            assertEquals(0, slots.occupied());
            var next = slots.reserve();
            assertEquals(t.index, next.index);
            assertEquals(t.generation + 1, next.generation);
            var second = runtime.<Integer>spawn(() -> (m,c) -> {});
            second.getReady().get(5, TimeUnit.SECONDS);
            slots.bind(next, second);
            slots.beginRetire(next);
            assertTrue(second.awaitTermination(5, TimeUnit.SECONDS));
            assertFalse(slots.settle(t));
            assertEquals(1, slots.occupied());
            assertTrue(slots.settle(next));
            assertFalse(slots.settle(next));
            assertEquals(0, slots.occupied());
        }
    }

    @Test
    void failedCleanupQuarantinesFullCapacityRatherThanRefundingIt() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            Slots slots = new Slots(runtime);
            runtime.setActorExitHook(domain -> { throw new IllegalStateException("injected cleanup failure"); });
            var t = slots.reserve();
            var ref = runtime.<Integer>spawn(() -> (m,c) -> {});
            ref.getReady().get(5, TimeUnit.SECONDS);
            slots.bind(t, ref);
            slots.beginRetire(t);
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(ref.failure().isPresent());
            assertFalse(slots.settle(t));
            for (int i = 1; i < CAPACITY; i++) assertEquals(i, slots.reserve().index);
            assertNull(slots.reserve());
            assertEquals(CAPACITY, slots.occupied());
            assertFalse(slots.settle(t));
        }
    }
}
