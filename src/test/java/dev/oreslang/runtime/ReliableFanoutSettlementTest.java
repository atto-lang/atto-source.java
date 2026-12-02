package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ReliableFanoutSettlementTest {
    private static final int[][] ORDERS = {
        {0, 1, 2}, {0, 2, 1}, {1, 0, 2},
        {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };

    private static List<OresFuture<Void>> children(AtomicIntegerArray revocations) {
        List<OresFuture<Void>> writes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int slot = i;
            writes.add(new OresFuture<>(() -> { revocations.incrementAndGet(slot); }));
        }
        return writes;
    }

    @Test
    void failureRevokesEveryPendingSiblingBeforeReceiptAndNeverRecallsCommittedWrites() {
        // Bounded deterministic enumeration: 6 orders x 3 failure positions.
        // All prefixes before the failing child are already committed.
        for (int[] order : ORDERS) {
            for (int failureAt = 0; failureAt < 3; failureAt++) {
                AtomicIntegerArray revocations = new AtomicIntegerArray(3);
                List<OresFuture<Void>> writes = children(revocations);
                OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(writes);
                RuntimeException primary = new IllegalStateException("primary");
                AtomicReference<Throwable> seen = new AtomicReference<>();
                AtomicIntegerArray seenRevocations = new AtomicIntegerArray(3);
                receipt.whenCompleteRuntime((v, failure) -> {
                    seen.set(failure);
                    for (int i = 0; i < 3; i++) {
                        seenRevocations.set(i, revocations.get(i));
                    }
                });
                for (int i = 0; i < failureAt; i++) {
                    assertTrue(writes.get(order[i]).completeFromRuntime(null));
                }
                assertFalse(receipt.isDone());
                assertTrue(writes.get(order[failureAt]).failFromRuntime(primary));
                assertTrue(receipt.isCompletedExceptionally());
                assertFalse(receipt.isCancelled());
                assertSame(primary, seen.get());
                for (int i = 0; i < 3; i++) {
                    int child = order[i];
                    boolean pendingAtFailure = i > failureAt;
                    assertEquals(pendingAtFailure, writes.get(child).isCancelled());
                    assertEquals(pendingAtFailure ? 1 : 0, revocations.get(child));
                    assertEquals(pendingAtFailure ? 1 : 0, seenRevocations.get(child));
                    assertFalse(writes.get(child).completeFromRuntime(null));
                }
            }
        }
    }

    @Test
    void callerCancellationRevokesOnlyPendingChildrenForEveryCommitPrefix() {
        // 6 orders x 3 nonterminal prefixes.
        for (int[] order : ORDERS) {
            for (int prefix = 0; prefix < 3; prefix++) {
                AtomicIntegerArray revocations = new AtomicIntegerArray(3);
                List<OresFuture<Void>> writes = children(revocations);
                OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(writes);
                for (int i = 0; i < prefix; i++) {
                    assertTrue(writes.get(order[i]).completeFromRuntime(null));
                }
                assertTrue(receipt.cancel(false));
                assertFalse(receipt.cancel(false));
                for (int i = 0; i < 3; i++) {
                    int child = order[i];
                    assertEquals(i >= prefix, writes.get(child).isCancelled());
                    assertEquals(i >= prefix ? 1 : 0, revocations.get(child));
                    assertFalse(writes.get(child).completeFromRuntime(null));
                }
            }
        }
    }

    @Test
    void successNeverCancelsChildrenInAnySettlementOrder() {
        for (int[] order : ORDERS) {
            AtomicIntegerArray revocations = new AtomicIntegerArray(3);
            List<OresFuture<Void>> writes = children(revocations);
            OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(writes);
            for (int i = 0; i < 3; i++) {
                assertTrue(writes.get(order[i]).completeFromRuntime(null));
                assertEquals(i == 2, receipt.isDone());
            }
            assertFalse(receipt.isCompletedExceptionally());
            assertFalse(receipt.cancel(false));
            for (int i = 0; i < 3; i++) assertEquals(0, revocations.get(i));
        }
    }

    @Test
    void prefailedChildRevokesOtherWritesBeforeCombineReturns() {
        AtomicIntegerArray revocations = new AtomicIntegerArray(3);
        List<OresFuture<Void>> writes = children(revocations);
        assertTrue(writes.get(1).failFromRuntime(new IllegalStateException("prefailed")));
        OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(writes);
        assertTrue(receipt.isCompletedExceptionally());
        assertFalse(receipt.isCancelled());
        assertEquals(1, revocations.get(0));
        assertEquals(0, revocations.get(1));
        assertEquals(1, revocations.get(2));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void failureWaitsForIndependentlyClaimedRevocation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OresFuture<Void> racing = new OresFuture<>(() -> {
            entered.countDown();
            awaitLatch(release);
        });
        OresFuture<Void> failing = new OresFuture<>();
        OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(List.of(failing, racing));
        AtomicReference<Throwable> seen = new AtomicReference<>();
        receipt.whenCompleteRuntime((v, failure) -> seen.set(failure));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var cancellation = pool.submit(() -> racing.cancel(false));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(racing.isDone(), "terminal CAS precedes revocation");
                var primary = new IllegalStateException("independent failure");
                assertTrue(failing.failFromRuntime(primary));
                assertFalse(receipt.isDone(), "owned receipt must await physical drain");
                assertNull(seen.get());
                release.countDown();
                assertTrue(cancellation.get(5, TimeUnit.SECONDS));
                assertSame(primary, seen.get());
                assertTrue(receipt.isCompletedExceptionally());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void callerCancellationWaitsForIndependentlyClaimedRevocation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OresFuture<Void> racing = new OresFuture<>(() -> {
            entered.countDown();
            awaitLatch(release);
        });
        OresFuture<Void> pending = new OresFuture<>();
        OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(List.of(racing, pending));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var cancellation = pool.submit(() -> racing.cancel(false));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(receipt.cancel(false));
                assertTrue(pending.isCancelled());
                assertFalse(receipt.isDone());
                assertFalse(receipt.cancel(false));
                release.countDown();
                assertTrue(cancellation.get(5, TimeUnit.SECONDS));
                assertTrue(receipt.isCancelled());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void throwingRevokerIsNotReportedAsCleanCancellationOrFailure() {
        for (boolean callerCancel : new boolean[] {false, true}) {
            var cleanup = new IllegalStateException("revoker failed");
            OresFuture<Void> broken = new OresFuture<>(() -> { throw cleanup; });
            OresFuture<Void> other = new OresFuture<>();
            OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(List.of(other, broken));
            AtomicReference<Throwable> seen = new AtomicReference<>();
            receipt.whenCompleteRuntime((v, failure) -> seen.set(failure));
            var primary = new IllegalStateException("child failed");
            if (callerCancel) assertTrue(receipt.cancel(false));
            else assertTrue(other.failFromRuntime(primary));
            assertTrue(receipt.isCompletedExceptionally());
            assertFalse(receipt.isCancelled());
            assertNotNull(seen.get());
            assertSame(cleanup, seen.get().getCause());
            if (!callerCancel) assertTrue(List.of(seen.get().getSuppressed()).contains(primary));
        }
    }

    @Test
    void cancellationAdmissionFailureCannotArriveAfterCleanReceipt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cleanup = new IllegalStateException("late admission failure");
        OresFuture<Void> racing = new OresFuture<>(() -> {
            entered.countDown();
            awaitLatch(release);
            throw cleanup;
        }, () -> {});
        OresFuture<Void> other = new OresFuture<>();
        OresFuture<List<Void>> receipt = ActorEventBus.combineReliableWrites(List.of(racing, other));
        AtomicReference<Throwable> seen = new AtomicReference<>();
        receipt.whenCompleteRuntime((v, failure) -> seen.set(failure));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var cancellation = pool.submit(() -> receipt.cancel(false));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(other.failFromRuntime(new IllegalStateException("child failed")));
                assertTrue(racing.completeFromRuntime(null));
                assertFalse(receipt.isDone(), "all child drains are not enough while abort is active");
                assertNull(seen.get());
                release.countDown();
                assertTrue(cancellation.get(5, TimeUnit.SECONDS));
                assertTrue(receipt.isCompletedExceptionally());
                assertFalse(receipt.isCancelled());
                assertNotNull(seen.get());
                assertSame(cleanup, seen.get().getCause());
            } finally {
                release.countDown();
            }
        }
    }
}
