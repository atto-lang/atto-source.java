package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Forced windows around actual channel commitment and queue result publication. */
final class BoundedQueueForcedHistoryTest {
    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out at forced window");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    // White-box use of the real channel's deferred-commit protocol. No
    // synthetic queue or mocked future, and no global scheduler test hook.
    @SuppressWarnings("unchecked")
    private static ChannelRuntime.Channel<Object> channel(BoundedQueueRuntime<Object> q) throws Exception {
        var field = q.getClass().getDeclaredField("items");
        field.setAccessible(true);
        return (ChannelRuntime.Channel<Object>) field.get(q);
    }

    @Test @Timeout(30)
    void commitBeforePublicationDefeatsBothCancelsAndAllowsDrain() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 32; i++) {
                var q = new BoundedQueueRuntime<Object>(1);
                Object seed = new Object(), payload = new Object();
                assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED, q.tryPush(seed, q.newTicket()).status());
                var ticket = q.newTicket();
                var receipt = q.pushAsync(payload, ticket);
                var calls = new AtomicInteger();
                receipt.whenCompleteRuntime((value, failure) -> calls.incrementAndGet());
                try (var publication = new ChannelRuntime.DeferredCommit()) {
                    assertSame(seed, channel(q).tryReadDeferred(publication).orElseThrow());
                    assertFalse(receipt.isDone(), "commit must precede publication");
                    assertEquals(0, q.pendingRegistrations());
                    var ready = new CountDownLatch(2);
                    var go = new CountDownLatch(1);
                    Callable<Boolean> cancel = () -> { ready.countDown(); await(go); return ticket.cancel(); };
                    var first = pool.submit(cancel);
                    var second = pool.submit(cancel);
                    await(ready);
                    go.countDown();
                    assertFalse(first.get(5, TimeUnit.SECONDS));
                    assertFalse(second.get(5, TimeUnit.SECONDS));
                    assertFalse(receipt.isDone());
                    assertTrue(q.closeQueue());
                    assertSame(payload, q.tryPop().value(), "committed value must drain before receipt");
                    assertEquals(BoundedQueueRuntime.PopStatus.CLOSED_DRAINED, q.tryPop().status());
                    assertEquals(0, calls.get());
                }
                var outcome = receipt.get(5, TimeUnit.SECONDS);
                assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED, outcome.status());
                assertNull(outcome.rejectedValue());
                assertTrue(ticket.isSettled());
                assertEquals(1, calls.get());
                assertFalse(ticket.cancel());
            }
        }
        System.out.println("QUEUE_FORCED_COMMIT_PASS windows=32 cancels=64");
    }

    @Test @Timeout(30)
    void cancelPublicationCanOverlapSecondCancelReadAndClose() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 32; i++) {
                var q = new BoundedQueueRuntime<Object>(1);
                Object seed = new Object(), payload = new Object();
                assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED, q.tryPush(seed, q.newTicket()).status());
                var ticket = q.newTicket();
                var receipt = q.pushAsync(payload, ticket);
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var completed = new AtomicInteger();
                receipt.whenCompleteRuntime((value, failure) -> {
                    entered.countDown();
                    await(release);
                    completed.incrementAndGet();
                });
                var winner = pool.submit(ticket::cancel);
                try {
                    await(entered);
                    assertFalse(winner.isDone(), "cancel call must still be publishing");
                    var rival = pool.submit(ticket::cancel);
                    assertFalse(rival.get(5, TimeUnit.SECONDS));
                    assertSame(seed, q.tryPop().value());
                    assertEquals(0, q.pendingRegistrations());
                    assertTrue(q.closeQueue());
                    assertEquals(BoundedQueueRuntime.PopStatus.CLOSED_DRAINED, q.tryPop().status());
                    var result = receipt.get(5, TimeUnit.SECONDS);
                    assertEquals(BoundedQueueRuntime.PushStatus.CANCELLED, result.status());
                    assertSame(payload, result.rejectedValue());
                    assertTrue(ticket.isSettled());
                } finally {
                    release.countDown();
                }
                assertTrue(winner.get(5, TimeUnit.SECONDS));
                assertEquals(1, completed.get());
            }
        }
        System.out.println("QUEUE_FORCED_CANCEL_PASS windows=32 rival_cancels=32");
    }
}
