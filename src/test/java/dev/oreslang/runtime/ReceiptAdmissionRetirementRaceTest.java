package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

/** Actual registry refinement checks for the dynamic receipt admission model. */
class ReceiptAdmissionRetirementRaceTest {
    @Test void retirementWaitsForEveryAcceptedReceiptAndRejectsLateAdmission() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 100; round++) {
                var registry = new TaskOwnedLeases.Registry();
                var anchor = new CompletableFuture<Void>();
                registry.trackPhysicalSettlement(anchor);
                var start = new CountDownLatch(1);
                var receipts = List.of(new CompletableFuture<Void>(), new CompletableFuture<Void>(),
                        new CompletableFuture<Void>());
                var failures = List.of(new IllegalStateException("first"),
                        new IllegalStateException("second"), new IllegalStateException("third"));
                var admissions = new ArrayList<Future<Boolean>>();
                for (var receipt : receipts) {
                    admissions.add(pool.submit(() -> {
                        assertTrue(start.await(3, TimeUnit.SECONDS));
                        try {
                            registry.trackPhysicalSettlement(receipt);
                            return true;
                        } catch (IllegalStateException denied) {
                            assertEquals("task physical settlement registered after retirement",
                                    denied.getMessage());
                            return false;
                        }
                    }));
                }
                var retire = pool.submit(() -> {
                    assertTrue(start.await(3, TimeUnit.SECONDS));
                    return registry.releaseOnRetirementAsync();
                });
                start.countDown();
                var terminal = retire.get(3, TimeUnit.SECONDS);
                assertSame(terminal, registry.releaseOnRetirementAsync());
                var expected = new ArrayList<Throwable>();
                for (int i = 0; i < receipts.size(); i++) {
                    boolean admitted = admissions.get(i).get(3, TimeUnit.SECONDS);
                    if (admitted) expected.add(failures.get(i));
                }
                assertFalse(terminal.isDone(), "anchor still pending");
                assertThrows(IllegalStateException.class,
                        () -> registry.trackPhysicalSettlement(new CompletableFuture<>()));
                // Complete denied receipts too: they must never affect this snapshot.
                for (int i = 0; i < receipts.size(); i++) {
                    assertTrue(receipts.get(i).completeExceptionally(failures.get(i)));
                    assertFalse(receipts.get(i).completeExceptionally(new AssertionError("replay")));
                    assertFalse(terminal.isDone(), "anchor still pending");
                }
                anchor.complete(null);
                var actual = terminal.get(3, TimeUnit.SECONDS);
                assertEquals(expected.size(), actual.size());
                for (var failure : expected)
                    assertEquals(1L, actual.stream().filter(x -> x == failure).count());
            }
        }
    }

    @Test void duplicatePendingReceiptCannotConsumeAnotherAdmission() throws Exception {
        var registry = new TaskOwnedLeases.Registry();
        var receipt = new CompletableFuture<Void>();
        var failure = new IllegalStateException("once");
        registry.trackPhysicalSettlement(receipt);
        var denied = assertThrows(IllegalStateException.class,
                () -> registry.trackPhysicalSettlement(receipt));
        assertEquals("duplicate task physical settlement", denied.getMessage());
        var terminal = registry.releaseOnRetirementAsync();
        assertFalse(terminal.isDone());
        assertTrue(receipt.completeExceptionally(failure));
        assertFalse(receipt.complete(null));
        assertEquals(List.of(failure), terminal.get(3, TimeUnit.SECONDS));
    }

    @Test void rejectedReceiptCannotPoisonAnotherRegistry() throws Exception {
        var retired = new TaskOwnedLeases.Registry();
        assertEquals(List.of(), retired.releaseOnRetirement());
        var live = new TaskOwnedLeases.Registry();
        var receipt = new CompletableFuture<Void>();
        var failure = new IllegalStateException("live owner");
        assertThrows(IllegalStateException.class, () -> retired.trackPhysicalSettlement(receipt));
        live.trackPhysicalSettlement(receipt);
        var terminal = live.releaseOnRetirementAsync();
        assertFalse(terminal.isDone());
        receipt.completeExceptionally(failure);
        assertEquals(List.of(failure), terminal.get(3, TimeUnit.SECONDS));
        assertEquals(List.of(), retired.releaseOnRetirement());
    }
}
