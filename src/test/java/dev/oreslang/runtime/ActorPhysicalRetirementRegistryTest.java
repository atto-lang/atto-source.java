package dev.oreslang.runtime;

import java.nio.channels.Pipe;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorPhysicalRetirementRegistryTest {
    @Test
    void twoRealChannelsHoldActorRetirementUntilExactSettlement() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var a = runtime.<Integer>spawn(() -> (message, context) -> {});
            var b = runtime.<Integer>spawn(() -> (message, context) -> {});
            a.getReady().get(5, TimeUnit.SECONDS);
            b.getReady().get(5, TimeUnit.SECONDS);
            var ra = runtime.registerHostPhysicalResource(a, ActorPhysicalRetirementRegistry.Kind.CHANNEL);
            var rb = runtime.registerHostPhysicalResource(a, ActorPhysicalRetirementRegistry.Kind.CHANNEL);
            var peer = runtime.registerHostPhysicalResource(b, ActorPhysicalRetirementRegistry.Kind.CHANNEL);
            Pipe first = Pipe.open();
            Pipe second = Pipe.open();
            try (var f = first.source(); var fs = first.sink();
                 var s = second.source(); var ss = second.sink()) {
                var timeout = assertThrows(IllegalStateException.class, a::stop);
                assertTrue(timeout.getMessage().contains("did not finalize within the stop deadline"));
                assertFalse(a.isAlive());
                assertFalse(a.awaitTermination(0, TimeUnit.NANOSECONDS));
                assertFalse(a.tryClaimCleanRetirement(a.address()));
                assertThrows(RuntimeException.class, () -> runtime.registerHostPhysicalResource(
                        a, ActorPhysicalRetirementRegistry.Kind.OTHER));
                assertFalse(runtime.settleHostPhysicalResource(a, peer, null));
                f.close(); fs.close();
                assertFalse(f.isOpen()); assertFalse(fs.isOpen());
                assertTrue(runtime.settleHostPhysicalResource(a, ra, null));
                assertFalse(runtime.settleHostPhysicalResource(a, ra, null));
                assertFalse(a.awaitTermination(0, TimeUnit.NANOSECONDS));
                s.close(); ss.close();
                assertFalse(s.isOpen()); assertFalse(ss.isOpen());
                assertTrue(runtime.settleHostPhysicalResource(a, rb, null));
                assertTrue(a.awaitTermination(5, TimeUnit.SECONDS));
                assertTrue(a.tryClaimCleanRetirement(a.address()));
                assertFalse(a.tryClaimCleanRetirement(a.address()));
                assertFalse(runtime.settleHostPhysicalResource(a, rb, null));
            } finally {
                // All channel scopes have physically closed before this retry.
                runtime.settleHostPhysicalResource(a, ra, null);
                runtime.settleHostPhysicalResource(a, rb, null);
                runtime.settleHostPhysicalResource(b, peer, null);
            }
        }
    }

    @Test
    void registryConservesCapacityAndQuarantinesFailure() {
        var r = new ActorPhysicalRetirementRegistry(2);
        var p = new ActorPhysicalRetirementRegistry(1);
        var a = r.register(ActorPhysicalRetirementRegistry.Kind.CHANNEL);
        var b = r.register(ActorPhysicalRetirementRegistry.Kind.FFI);
        var foreign = p.register(ActorPhysicalRetirementRegistry.Kind.OTHER);
        assertThrows(IllegalStateException.class, () -> r.register(ActorPhysicalRetirementRegistry.Kind.OTHER));
        r.seal();
        assertThrows(IllegalStateException.class, () -> r.register(ActorPhysicalRetirementRegistry.Kind.OTHER));
        assertFalse(r.settle(foreign, null));
        assertTrue(r.settle(a, null));
        assertFalse(r.settle(a, null));
        assertFalse(r.tryRetire());
        var failure = new IllegalStateException("uncertain release");
        assertFalse(r.settle(b, failure));
        assertSame(failure, r.failure());
        assertFalse(r.settle(b, null));
        assertEquals(1, r.snapshot().pending());
        assertFalse(r.tryRetire());
    }

    @Test
    void registerVersusStopHasOnlyTwoOutcomes() throws Exception {
        try (var workers = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 64; ++i) {
                var r = new ActorPhysicalRetirementRegistry(1);
                var gate = new CountDownLatch(1);
                var admit = workers.submit(() -> {
                    gate.await();
                    try { return r.register(ActorPhysicalRetirementRegistry.Kind.CHANNEL); }
                    catch (IllegalStateException denied) { return null; }
                });
                var close = workers.submit(() -> { gate.await(); r.seal(); return r.tryRetire(); });
                gate.countDown();
                var receipt = admit.get(5, TimeUnit.SECONDS);
                boolean retired = close.get(5, TimeUnit.SECONDS);
                assertEquals(receipt == null, retired);
                if (receipt != null) assertTrue(r.settle(receipt, null));
                assertTrue(r.tryRetire());
                assertThrows(IllegalStateException.class, () -> r.register(ActorPhysicalRetirementRegistry.Kind.OTHER));
            }
        }
    }
}
