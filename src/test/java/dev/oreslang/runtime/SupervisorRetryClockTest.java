package dev.oreslang.runtime;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class SupervisorRetryClockTest {
    private record Ticket(long id, long delay, Runnable fire) { }

    private static final class Clock implements SupervisorStrategy.RetryClock {
        final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 7);
        final LinkedBlockingQueue<Ticket> armed = new LinkedBlockingQueue<>();
        final java.util.Set<Long> cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private long serial;
        public long now() { return now.get(); }
        public long arm(long delay, Runnable fire) {
            var next = new Ticket(++serial, delay, fire);
            armed.add(next);
            return next.id();
        }
        public void cancel(long id) { cancelled.add(id); }
        Ticket next(long delay) throws InterruptedException {
            var ticket = armed.poll(5, TimeUnit.SECONDS);
            assertNotNull(ticket);
            assertEquals(delay, ticket.delay());
            return ticket;
        }
    }

    private static SupervisorStrategy.ChildSpec<Object> worker(String name) {
        return new SupervisorStrategy.ChildSpec<>(name, ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(),
                SupervisorStrategy.Restart.PERMANENT, context -> (message, turn) -> {
                    throw new IllegalStateException("test failure");
                });
    }

    private static void checkpoint(ActorRuntime runtime, ActorRuntime.ActorRef<?> root) throws Exception {
        var seen = new CountDownLatch(1);
        assertTrue(runtime.enqueueOnTurn(root, seen::countDown));
        assertTrue(seen.await(5, TimeUnit.SECONDS));
    }

    @Test void overlappingRetriesIgnoreStaleWakeupsAcrossWrapAndStop() throws Exception {
        var clock = new Clock();
        var children = new SupervisorStrategy.Children();
        var defaults = SupervisorStrategy.Decision.DEFAULT;
        var recovery = new SupervisorStrategy.Recovery(defaults, defaults, 10, 20, clock);
        var factory = SupervisorStrategy.declarative(SupervisorStrategy.Mode.ONE_FOR_ONE, 4,
                Duration.ofNanos(100), List.of(worker("a"), worker("b")), clock::now, children, recovery);
        try (var runtime = new ActorRuntime()) {
            var root = runtime.spawnShared(IsolatePolicy.developer(), factory);
            root.ready().get(5, TimeUnit.SECONDS);
            var a = children.current("a", Object.class).orElseThrow();
            var b = children.current("b", Object.class).orElseThrow();
            a.send(1L);
            var first = clock.next(10);
            assertTrue(a.awaitTermination(5, TimeUnit.SECONDS));
            b.send(1L);
            var second = clock.next(20);
            assertTrue(b.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(clock.cancelled.contains(first.id()));
            clock.now.addAndGet(19);
            first.fire().run();
            checkpoint(runtime, root);
            assertEquals(1, children.starts("a"));
            assertEquals(1, children.starts("b"));
            clock.now.incrementAndGet();
            second.fire().run();
            checkpoint(runtime, root);
            var fresh = children.current("a", Object.class).orElseThrow();
            fresh.ready().get(5, TimeUnit.SECONDS);
            while (children.starts("b") < 2) checkpoint(runtime, root);
            children.current("b").orElseThrow().ready().get(5, TimeUnit.SECONDS);
            assertEquals(2, children.starts("a"));
            assertEquals(2, children.starts("b"));
            clock.now.addAndGet(100);
            fresh.send(1L);
            var third = clock.next(10);
            root.stop();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(clock.cancelled.contains(third.id()));
            clock.now.addAndGet(10);
            third.fire().run();
            assertEquals(2, children.starts("a"));
            assertTrue(children.current("a").isEmpty());
        }
    }

    @Test void exhaustedCloseBudgetStillChecksPhysicalExit() throws Exception {
        var dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor();
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        try {
            dispatcher.execute(() -> {
                entered.countDown();
                try { release.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            dispatcher.shutdown();
            long expired = System.nanoTime() - 1;
            assertFalse(ActorRuntime.awaitDispatcherTermination(dispatcher, expired));
            release.countDown();
            assertTrue(dispatcher.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(ActorRuntime.awaitDispatcherTermination(dispatcher, expired));
        } finally {
            release.countDown();
            dispatcher.shutdownNow();
        }
    }
}
