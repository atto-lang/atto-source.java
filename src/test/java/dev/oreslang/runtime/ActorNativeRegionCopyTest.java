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
}
