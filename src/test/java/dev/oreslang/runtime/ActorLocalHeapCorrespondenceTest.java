package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Forward-port legacy allocation-domain/local-heap witnesses onto native arenas. */
final class ActorLocalHeapCorrespondenceTest {
    @Test
    void sharedActorLocalNativeHeapRemainsSeparateFromExplicitSharedState() throws Exception {
        try (var runtime = new ActorRuntime();
             var shared = runtime.syncCell("independent shared state")) {
            long baseline = runtime.actorMemoryBytes();
            assertTrue(baseline > 0);
            var regionRef = new CompletableFuture<ActorNativeArena.Region>();
            var domainRef = new CompletableFuture<ActorRuntime.AllocationDomain>();
            var owner = runtime.<String>spawnSharedTrusted(factory -> {
                assertTrue(factory.privateMemory().isEmpty());
                assertEquals(ActorRuntime.AllocationDomainKind.ACTOR_LOCAL,
                        factory.allocationDomain().kind());
                var region = factory.heap().region(4096);
                region.writeLong(0, 41L);
                regionRef.complete(region);
                domainRef.complete(factory.allocationDomain());
                return (mail, turn) -> {
                    assertEquals(domainRef.join(), turn.allocationDomain());
                    assertEquals(41L, region.readLong(0));
                };
            });
            owner.ready().get(10, TimeUnit.SECONDS);
            var region = regionRef.get(10, TimeUnit.SECONDS);
            assertEquals(baseline + 4096, runtime.actorMemoryBytes());
            assertEquals(0, runtime.privateMemoryBytes());
            assertThrows(SecurityException.class, () -> region.readLong(0));

            var checked = new CompletableFuture<Void>();
            var peer = runtime.<String>spawnSharedTrusted(factory -> (mail, turn) -> {
                try {
                    assertNotEquals(domainRef.join(), turn.allocationDomain());
                    assertThrows(SecurityException.class, () -> region.readLong(0));
                    checked.complete(null);
                } catch (Throwable failure) {
                    checked.completeExceptionally(failure);
                }
            });
            peer.send("check");
            checked.get(10, TimeUnit.SECONDS);
            peer.drain().get(10, TimeUnit.SECONDS);
            peer.stop();
            assertTrue(peer.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(baseline + 4096, runtime.actorMemoryBytes());
            owner.send("check");
            owner.drain().get(10, TimeUnit.SECONDS);
            owner.stop();
            assertTrue(owner.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(owner.failure().isEmpty());
            assertTrue(peer.failure().isEmpty());
            assertTrue(region.closed());
            assertThrows(IllegalStateException.class, () -> region.readLong(0));
            assertEquals(baseline, runtime.actorMemoryBytes());
            assertEquals("independent shared state", shared.snapshot());
            assertEquals(ActorRuntime.AllocationDomainKind.RUNTIME_SHARED,
                    shared.allocationDomain().kind());
        }
    }

    @Test
    void eachTrustedPrivateActorOwnsDistinctNativeHeapAndConfinedSlice() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var firstRegion = new CompletableFuture<ActorNativeArena.Region>();
            var secondRegion = new CompletableFuture<ActorNativeArena.Region>();
            var first = runtime.<String>spawnPrivateTrusted(runtime.policyCeiling(), factory -> {
                assertTrue(factory.privateMemory().isPresent());
                assertEquals(ActorRuntime.AllocationDomainKind.ACTOR_PRIVATE,
                        factory.allocationDomain().kind());
                var region = factory.heap().region(1024);
                region.writeLong(0, 11L);
                firstRegion.complete(region);
                return (mail, turn) -> assertEquals(11L, region.readLong(0));
            });
            first.ready().get(10, TimeUnit.SECONDS);
            var second = runtime.<String>spawnPrivateTrusted(runtime.policyCeiling(), factory -> {
                assertTrue(factory.privateMemory().isPresent());
                var region = factory.heap().region(2048);
                region.writeLong(0, 22L);
                secondRegion.complete(region);
                return (mail, turn) -> {
                    assertEquals(22L, region.readLong(0));
                    assertThrows(RuntimeException.class, () -> firstRegion.join().readLong(0));
                };
            });
            second.ready().get(10, TimeUnit.SECONDS);
            assertNotSame(firstRegion.get(10, TimeUnit.SECONDS), secondRegion.get(10, TimeUnit.SECONDS));
            assertEquals(3072, runtime.actorMemoryBytes());
            first.stop();
            assertTrue(first.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(firstRegion.join().closed());
            assertFalse(secondRegion.join().closed());
            assertEquals(2048, runtime.actorMemoryBytes());
            second.send("check");
            second.drain().get(10, TimeUnit.SECONDS);
            second.stop();
            assertTrue(second.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(first.failure().isEmpty());
            assertTrue(second.failure().isEmpty());
            assertTrue(secondRegion.join().closed());
            assertEquals(0, runtime.actorMemoryBytes());
        }
    }
}
