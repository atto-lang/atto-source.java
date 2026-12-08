package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Runtime correspondence witnesses for the finite allocation budget specification. */
final class ActorAllocationModelCorrespondenceTest {
    @Test
    void privateSliceRejectionAndRetirementPreserveOtherOwners() throws Exception {
        var ceiling = IsolatePolicy.developer();
        var policy = new IsolatePolicy(ceiling.capabilities(), 16L * 1024 * 1024,
                32, ceiling.maxWallTime(), false);
        try (var runtime = new ActorRuntime(ceiling)) {
            try (var shared = runtime.syncCell("independent shared value")) {
                long sharedCharge = runtime.sharedMemoryBytes();
                assertTrue(sharedCharge > 0);
                var firstReady = new CompletableFuture<ActorRuntime.MemoryReservation>();
                var secondReady = new CompletableFuture<ActorRuntime.MemoryReservation>();

                var first = runtime.<String>spawnPrivateTrusted(policy, context -> {
                    var slice = context.privateMemory().orElseThrow();
                    var reservation = slice.reserveHeap(1024);
                    return (message, turn) -> {
                        try {
                            long before = slice.usedBytes();
                            assertTrue(before >= 1024);
                            assertThrows(IllegalStateException.class,
                                    () -> slice.reserveHeap(slice.remainingBytes() + 1));
                            assertEquals(before, slice.usedBytes(),
                                    "rejected operation must preserve the local charge");
                            firstReady.complete(reservation);
                        } catch (Throwable failure) {
                            firstReady.completeExceptionally(failure);
                        }
                    };
                });
                var second = runtime.<String>spawnPrivateTrusted(policy, context -> {
                    var reservation = context.privateMemory().orElseThrow().reserveHeap(2048);
                    return (message, turn) -> secondReady.complete(reservation);
                });

                first.send("check");
                second.send("check");
                var firstLease = firstReady.get(10, TimeUnit.SECONDS);
                var secondLease = secondReady.get(10, TimeUnit.SECONDS);

                first.stop();
                assertTrue(first.awaitTermination(10, TimeUnit.SECONDS));
                assertTrue(first.failure().isEmpty());
                assertTrue(runtime.privateMemoryBytes() >= 2048,
                        "retirement must not reclaim another actor's allocation");
                long afterFirst = runtime.privateMemoryBytes();
                firstLease.close();
                firstLease.close();
                // The other actor's mailbox delivery can finish concurrently;
                // its persistent reservation must survive the stale close.
                assertTrue(runtime.privateMemoryBytes() >= 2048);
                assertTrue(runtime.privateMemoryBytes() <= afterFirst);
                assertEquals(sharedCharge, runtime.sharedMemoryBytes());

                second.stop();
                assertTrue(second.awaitTermination(10, TimeUnit.SECONDS));
                assertTrue(second.failure().isEmpty());
                assertEquals(0L, runtime.privateMemoryBytes());
                secondLease.close();
                secondLease.close();
                assertEquals(0L, runtime.privateMemoryBytes());
                assertEquals(sharedCharge, runtime.actorMemoryBytes());
            }
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }

    @Test
    void privateSliceNativeHeapAndSnapshotCompeteForOneQuota() throws Exception {
        long mib = 1024L * 1024;
        var parent = IsolatePolicy.developer();
        var policy = new IsolatePolicy(parent.capabilities(), 16 * mib,
                32, parent.maxWallTime(), false);
        try (var runtime = new ActorRuntime(parent)) {
            var checked = new CompletableFuture<Void>();
            var ref = runtime.<String>spawnPrivateTrusted(policy, factory ->
                    (message, turn) -> {
                        try {
                            var slice = turn.privateMemory().orElseThrow();
                            try (var region = turn.heap().region(8 * 1024 * 1024)) {
                                assertEquals(8 * mib, region.capacity());
                                long before = slice.usedBytes();
                                assertThrows(IllegalStateException.class,
                                        () -> slice.reserveHeap(9 * mib));
                                assertEquals(before, slice.usedBytes());
                            }
                            try (var reservation = slice.reserveHeap(9 * mib)) {
                                assertEquals(9 * mib, reservation.bytes());
                                assertThrows(IllegalStateException.class,
                                        () -> runtime.reserveActorShardSnapshot(1024 * 1024));
                            }
                            try (var snapshot = runtime.reserveActorShardSnapshot(1024 * 1024)) {
                                assertNotNull(snapshot);
                                assertThrows(IllegalStateException.class,
                                        () -> slice.reserveHeap(9 * mib));
                            }
                            checked.complete(null);
                        } catch (Throwable failure) {
                            checked.completeExceptionally(failure);
                        }
                    });
            ref.send("check");
            checked.get(10, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }
}
