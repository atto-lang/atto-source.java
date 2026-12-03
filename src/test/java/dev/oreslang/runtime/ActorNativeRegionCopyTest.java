package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Actual JNI primitive-region copies; not compiler lowering or guest AOT certification. */
final class ActorNativeRegionCopyTest {
    private static ActorNativeArena.Budget tracked(AtomicLong bytes) {
        return size -> {
            bytes.addAndGet(size);
            return () -> bytes.addAndGet(-size);
        };
    }

    @Test
    void independentCopyUsesExactChargeAndExplicitLifetime() {
        var charged = new AtomicLong();
        try (var arena = new ActorNativeArena(64, () -> {}, tracked(charged));
             var source = arena.region(16)) {
            source.writeLong(0, Long.MIN_VALUE);
            source.writeLong(8, Long.MAX_VALUE);
            try (var copy = arena.copyPrimitiveRegion(source)) {
                assertNotEquals(source.nativeOffset(), copy.nativeOffset());
                assertEquals(32L, charged.get());
                assertEquals(32L, arena.committedBytes());
                assertEquals(Long.MIN_VALUE, copy.readLong(0));
                assertEquals(Long.MAX_VALUE, copy.readLong(8));
                copy.writeLong(0, 42);
                source.writeLong(8, -7);
                assertEquals(Long.MIN_VALUE, source.readLong(0));
                assertEquals(Long.MAX_VALUE, copy.readLong(8));
            }
            assertEquals(16L, charged.get());
            assertEquals(16L, arena.committedBytes());
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void quotaRejectionDoesNotChangeSourceOrAllocateDestination() {
        var charged = new AtomicLong();
        try (var arena = new ActorNativeArena(31, () -> {}, tracked(charged));
             var source = arena.region(16)) {
            source.writeLong(0, 99);
            assertThrows(IllegalArgumentException.class, () -> arena.copyPrimitiveRegion(source));
            assertEquals(16L, charged.get());
            assertEquals(16L, arena.committedBytes());
            assertEquals(99L, source.readLong(0));
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void foreignAndRetiredRegionsAreRejectedBeforeDestinationCharge() {
        var firstCharge = new AtomicLong();
        var secondCharge = new AtomicLong();
        try (var first = new ActorNativeArena(64, () -> {}, tracked(firstCharge));
             var second = new ActorNativeArena(64, () -> {}, tracked(secondCharge));
             var source = first.region(16)) {
            assertThrows(IllegalArgumentException.class, () -> second.copyPrimitiveRegion(source));
            assertEquals(0L, secondCharge.get());
            assertEquals(16L, firstCharge.get());
            source.close();
            assertThrows(IllegalStateException.class, () -> first.copyPrimitiveRegion(source));
            assertEquals(0L, firstCharge.get());
        }
    }

    @Test
    void failedNativeAdmissionRefundsAndPreservesSource() {
        var charged = new AtomicLong();
        var deny = new AtomicBoolean();
        try (var arena = new ActorNativeArena(64, () -> {}, tracked(charged),
                bytes -> { if (deny.get()) throw new OutOfMemoryError("injected admission fault"); });
             var source = arena.region(16)) {
            source.writeLong(0, -19);
            deny.set(true);
            assertThrows(OutOfMemoryError.class, () -> arena.copyPrimitiveRegion(source));
            assertEquals(16L, charged.get());
            assertEquals(16L, arena.committedBytes());
            assertEquals(-19L, source.readLong(0));
            deny.set(false);
            try (var copy = arena.copyPrimitiveRegion(source)) {
                assertEquals(source.nativeOffset() + 16, copy.nativeOffset());
                assertEquals(-19L, copy.readLong(0));
            }
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void ownerGuardRunsBeforeCopyAdmission() {
        var allowed = new AtomicBoolean(true);
        var charged = new AtomicLong();
        try (var arena = new ActorNativeArena(64, () -> {
                 if (!allowed.get()) throw new SecurityException("not owner");
             }, tracked(charged)); var source = arena.region(16)) {
            allowed.set(false);
            try {
                assertThrows(SecurityException.class, () -> arena.copyPrimitiveRegion(source));
                assertEquals(16L, charged.get());
            } finally {
                allowed.set(true);
            }
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void readLoanSurvivesCopyAndOnlyItsOwnReleaseUnpinsSource() {
        var charged = new AtomicLong();
        try (var arena = new ActorNativeArena(64, () -> {}, tracked(charged));
             var source = arena.region(16)) {
            source.writeLong(0, 71L);
            try (var loan = source.leaseReadOnly(0, 8);
                 var copy = arena.copyPrimitiveRegion(source)) {
                assertEquals(32L, charged.get());
                assertEquals(71L, loan.readLong(0));
                copy.writeLong(0, 72L);
                assertEquals(71L, loan.readLong(0));
                assertEquals(72L, copy.readLong(0));
                assertThrows(IllegalStateException.class, () -> source.writeLong(0, 73L));
                assertThrows(IllegalStateException.class, source::close);
                assertEquals(32L, charged.get());
            }
            assertEquals(16L, charged.get());
            source.writeLong(0, 74L);
            assertEquals(74L, source.readLong(0));
        }
        assertEquals(0L, charged.get());
    }

    @Test
    void copyAdmissionUsesLiveActorCombinedQuotaAndRetirementRefundsResult() throws Exception {
        final int mib = 1024 * 1024;
        final int nativeBytes = 6 * mib;
        String output = "o".repeat(3 * mib);
        var ceiling = IsolatePolicy.developer();
        var policy = new IsolatePolicy(ceiling.capabilities(), 16L * mib, 32,
                ceiling.maxWallTime(), false);
        try (var runtime = new ActorRuntime(ceiling)) {
            var rejected = new java.util.concurrent.CompletableFuture<Void>();
            var copied = new java.util.concurrent.CompletableFuture<ActorNativeArena.Region>();
            var ref = runtime.<String>spawnSharedTrusted(policy, factory -> {
                var source = factory.heap().region(nativeBytes);
                source.writeLong(0, 123L);
                return (mail, turn) -> {
                    try {
                        if (mail.equals("reject")) {
                            turn.runtime().emitCurrentActorOutput(output);
                            assertThrows(IllegalStateException.class,
                                    () -> turn.heap().copyPrimitiveRegion(source));
                            assertEquals(nativeBytes, turn.heap().committedBytes());
                            assertEquals(123L, source.readLong(0));
                            rejected.complete(null);
                        } else if (mail.equals("copy")) {
                            var result = turn.heap().copyPrimitiveRegion(source);
                            assertEquals(2L * nativeBytes, turn.heap().committedBytes());
                            assertEquals(123L, result.readLong(0));
                            result.writeLong(0, 456L);
                            assertEquals(123L, source.readLong(0));
                            source.close();
                            copied.complete(result);
                        }
                    } catch (Throwable failure) {
                        rejected.completeExceptionally(failure);
                        copied.completeExceptionally(failure);
                        throw failure;
                    }
                };
            });
            ref.ready().get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(nativeBytes, runtime.actorMemoryBytes());
            ref.send("reject");
            rejected.get(10, java.util.concurrent.TimeUnit.SECONDS);
            ref.drain().get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(runtime.actorMemoryBytes() > 2L * nativeBytes);
            assertEquals(output, ref.outputs().tryNext().orElseThrow().value());
            assertEquals(nativeBytes, runtime.actorMemoryBytes());
            ref.send("copy");
            var result = copied.get(10, java.util.concurrent.TimeUnit.SECONDS);
            ref.drain().get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(nativeBytes, runtime.actorMemoryBytes());
            ref.stop();
            assertTrue(ref.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertTrue(result.closed());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }
}
