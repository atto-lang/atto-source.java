package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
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
}
