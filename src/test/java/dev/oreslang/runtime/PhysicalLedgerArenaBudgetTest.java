package dev.oreslang.runtime;

import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual JNI-backed arena through opt-in physical ledger adapter. */
final class PhysicalLedgerArenaBudgetTest {
    @Test void regionCopyLoanAndRetirement() {
        var ledger = new PhysicalReservationLedgerV1(32, 2);
        try (var arena = new ActorNativeArena(128, () -> {}, new PhysicalLedgerArenaBudget(ledger));
             var source = arena.region(16)) {
            source.writeLong(0, 71);
            try (var copy = arena.copyPrimitiveRegion(source);
                 var loan = source.leaseReadOnly(0, 8)) {
                assertEquals(32L, ledger.used());
                assertEquals(32L, arena.committedBytes());
                assertEquals(71L, loan.readLong(0));
                copy.writeLong(0, 72);
                assertEquals(71L, loan.readLong(0));
                assertThrows(IllegalStateException.class, source::close);
                assertThrows(IllegalStateException.class, arena::close);
                assertThrows(IllegalStateException.class, () -> arena.region(1));
                assertEquals(32L, ledger.used());
                assertEquals(32L, arena.committedBytes());
            }
            assertEquals(16L, ledger.used());
            assertEquals(16L, arena.committedBytes());
        }
        assertEquals(0L, ledger.used());
    }

    @Test void slabRetainedUntilPhysicalArenaClose() {
        var ledger = new PhysicalReservationLedgerV1(128, 2);
        var arena = new ActorNativeArena(128, () -> {}, new PhysicalLedgerArenaBudget(ledger));
        try {
            arena.fields(List.of("x"), 1);
            assertEquals(128L, arena.committedBytes());
            assertEquals(128L, ledger.used());
            arena.fields(List.of("y"), 2);
            assertEquals(128L, ledger.used());
        } finally { arena.close(); }
        assertEquals(0L, arena.committedBytes());
        assertEquals(0L, ledger.used());
        arena.close();
        assertEquals(0L, ledger.used());
    }

    @Test void admissionFaultRestoresLedgerAndPreservesOffsets() {
        var ledger = new PhysicalReservationLedgerV1(64, 2);
        var fail = new AtomicBoolean();
        var probes = new AtomicInteger();
        try (var arena = new ActorNativeArena(128, () -> {}, new PhysicalLedgerArenaBudget(ledger),
                bytes -> {
                    probes.incrementAndGet();
                    assertTrue(ledger.used() >= bytes);
                    if (fail.get()) throw new OutOfMemoryError("injected before native admission");
                });
             var source = arena.region(16)) {
            source.writeLong(0, 23);
            fail.set(true);
            assertThrows(OutOfMemoryError.class, () -> arena.copyPrimitiveRegion(source));
            assertEquals(16L, ledger.used());
            assertEquals(16L, arena.committedBytes());
            assertEquals(23L, source.readLong(0));
            fail.set(false);
            try (var copy = arena.copyPrimitiveRegion(source)) {
                assertEquals(source.nativeOffset() + 16, copy.nativeOffset());
                assertEquals(32L, ledger.used());
                assertEquals(23L, copy.readLong(0));
                assertThrows(IllegalStateException.class, () -> arena.region(1));
                assertEquals(3, probes.get()); // full slot ledger denied before native probe
            }
            assertEquals(16L, ledger.used());
        }
        assertEquals(0L, ledger.used());
    }

    @Test void sharedLedgerPreventsOvercommitAcrossArenas() {
        var ledger = new PhysicalReservationLedgerV1(24, 2);
        var adapter = new PhysicalLedgerArenaBudget(ledger);
        try (var first = new ActorNativeArena(64, () -> {}, adapter);
             var second = new ActorNativeArena(64, () -> {}, adapter);
             var source = first.region(16)) {
            source.writeLong(0, 99);
            assertThrows(IllegalStateException.class, () -> second.region(16));
            assertEquals(0L, second.committedBytes());
            try (var other = second.region(8)) {
                assertEquals(24L, ledger.used());
                other.writeLong(0, 101);
                assertEquals(99L, source.readLong(0));
                assertEquals(101L, other.readLong(0));
            }
            assertEquals(16L, ledger.used());
        }
        assertEquals(0L, ledger.used());
    }

    @Test void refundCallbackIsIdempotentAndDoesNotRefundNewReceipt() {
        var ledger = new PhysicalReservationLedgerV1(8, 1);
        var adapter = new PhysicalLedgerArenaBudget(ledger);
        // No backing allocated in this unit control.
        var refund = adapter.reserve(8);
        refund.run();
        var next = adapter.reserve(8);
        refund.run();
        assertEquals(8L, ledger.used());
        next.run();
        assertEquals(0L, ledger.used());
        assertThrows(IllegalArgumentException.class, () -> adapter.reserve(0));
        assertThrows(IllegalArgumentException.class, () -> adapter.reserve(-1));
    }
}
