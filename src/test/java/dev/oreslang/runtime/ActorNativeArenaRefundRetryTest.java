package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Actual host arena admission/refund paths; failures injected before JNI. */
final class ActorNativeArenaRefundRetryTest {
    private static final class Ledger {
        final AtomicLong charged = new AtomicLong();
        final AtomicInteger reserves = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger refunds = new AtomicInteger();
        final AtomicInteger failuresRemaining = new AtomicInteger();
        final IllegalStateException refundFault =
                new IllegalStateException("injected retryable refund failure");

        Runnable reserve(int bytes) {
            reserves.incrementAndGet();
            charged.addAndGet(bytes);
            return () -> {
                attempts.incrementAndGet();
                if (failuresRemaining.getAndUpdate(n -> Math.max(0, n - 1)) > 0)
                    throw refundFault; // Contract: throwing does not change charge.
                charged.addAndGet(-bytes);
                refunds.incrementAndGet();
            };
        }
    }

    @Test
    void failedSlabRefundRetriesBeforeAnyNewRegionReservation() {
        Ledger ledger = new Ledger();
        ledger.failuresRemaining.set(2);
        AtomicInteger probes = new AtomicInteger();
        var admission = new OutOfMemoryError("injected pre-native admission");
        try (var arena = new ActorNativeArena(256, () -> {}, ledger::reserve, bytes -> {
            probes.incrementAndGet();
            throw admission;
        })) {
            assertSame(admission, assertThrows(OutOfMemoryError.class,
                    () -> arena.fields(List.of("value"), null)));
            assertEquals(1, admission.getSuppressed().length);
            assertSame(ledger.refundFault, admission.getSuppressed()[0]);
            assertEquals(256, ledger.charged.get());
            assertEquals(1, ledger.reserves.get());
            assertEquals(1, probes.get());

            assertSame(ledger.refundFault, assertThrows(IllegalStateException.class,
                    () -> arena.region(16)));
            assertEquals(256, ledger.charged.get());
            assertEquals(1, ledger.reserves.get());
            assertEquals(1, probes.get(), "retry must precede new native admission");
            assertEquals(0, ledger.refunds.get());

            assertSame(admission, assertThrows(OutOfMemoryError.class,
                    () -> arena.region(16)));
            assertEquals(0, ledger.charged.get());
            assertEquals(2, ledger.reserves.get());
            assertEquals(2, probes.get());
            assertEquals(2, ledger.refunds.get());
            assertEquals(4, ledger.attempts.get());
        }
        assertEquals(2, ledger.refunds.get());
        assertEquals(4, ledger.attempts.get(), "close cannot refund again");
    }

    @Test
    void failedRegionRefundSurvivesFailedCloseAndRetriesExactlyOnce() {
        Ledger ledger = new Ledger();
        ledger.failuresRemaining.set(3);
        var admission = new IllegalStateException("injected region admission");
        var arena = new ActorNativeArena(256, () -> {}, ledger::reserve,
                bytes -> { throw admission; });
        try {
            assertSame(admission, assertThrows(IllegalStateException.class,
                    () -> arena.region(32)));
            assertEquals(32, ledger.charged.get());
            assertEquals(1, ledger.reserves.get());
            assertSame(ledger.refundFault, admission.getSuppressed()[0]);
            for (int i = 0; i < 2; i++) {
                assertSame(ledger.refundFault, assertThrows(IllegalStateException.class, arena::close));
                assertEquals(32, ledger.charged.get());
                assertEquals(0, ledger.refunds.get());
                assertThrows(IllegalStateException.class, () -> arena.region(1));
                assertEquals(1, ledger.reserves.get());
            }
            arena.close();
            assertEquals(0, ledger.charged.get());
            assertEquals(1, ledger.refunds.get());
            assertEquals(4, ledger.attempts.get());
            arena.close();
            assertEquals(4, ledger.attempts.get());
        } finally {
            ledger.failuresRemaining.set(0);
            arena.close();
        }
    }

    @Test
    void budgetAdmissionFailureDoesNotInvokeNativeProbeOrRefund() {
        AtomicInteger reserves = new AtomicInteger();
        AtomicInteger probes = new AtomicInteger();
        var admission = new IllegalArgumentException("injected budget denial");
        try (var arena = new ActorNativeArena(256, () -> {}, bytes -> {
            reserves.incrementAndGet();
            throw admission;
        }, bytes -> probes.incrementAndGet())) {
            for (int i = 0; i < 64; i++) {
                assertSame(admission, assertThrows(IllegalArgumentException.class,
                        () -> arena.region(16)));
                assertSame(admission, assertThrows(IllegalArgumentException.class,
                        () -> arena.fields(List.of("value"), null)));
            }
        }
        assertEquals(128, reserves.get());
        assertEquals(0, probes.get());
    }
}
