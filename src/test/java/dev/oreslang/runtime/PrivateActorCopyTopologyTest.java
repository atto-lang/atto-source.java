package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
final class PrivateActorCopyTopologyTest {
    @Test
    void preservesRepeatedEdgesOnlyWithinEachDelivery() throws Exception {
        var delivered = new CountDownLatch(2);
        // Trusted host observers retain the snapshots for identity comparisons.
        var left = new AtomicReference<List<?>>();
        var right = new AtomicReference<List<?>>();
        try (var runtime = new ActorRuntime()) {
            var a = runtime.<List<?>>spawnPrivate(() -> (message, ctx) -> { left.set(message); delivered.countDown(); });
            var b = runtime.<List<?>>spawnPrivate(() -> (message, ctx) -> { right.set(message); delivered.countDown(); });
            var child = new ArrayList<>(List.of(7));
            var equal = new ArrayList<>(child);
            var source = List.of(child, child, equal);
            a.send(source);
            b.send(source);
            child.clear();
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertNotNull(left.get());
            assertNotNull(right.get());
            for (var received : List.of(left.get(), right.get())) {
                assertEquals(List.of(List.of(7), List.of(7), List.of(7)), received);
                assertSame(received.get(0), received.get(1));
                assertNotSame(received.get(0), received.get(2));
                assertNotSame(child, received.get(0));
                assertNotSame(equal, received.get(2));
            }
            assertNotSame(left.get(), right.get());
            assertNotSame(left.get().get(0), right.get().get(0));
            assertNotSame(left.get().get(2), right.get().get(2));
            assertNotSame(left.get().get(0), right.get().get(2));
            assertNotSame(left.get().get(2), right.get().get(0));
        }
    }

    @Test
    void privateSenderToSharedReceiverSnapshotsBeforeWaiting() throws Exception {
        var base = IsolatePolicy.developer();
        var one = new IsolatePolicy(base.capabilities(), base.maxHeapBytes(), 1, base.maxWallTime());
        var gate = new OresFuture<Void>();
        var suspended = new CountDownLatch(1);
        var submitted = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var admission = new AtomicReference<OresFuture<Void>>();
        var snapshot = new AtomicReference<List<?>>();
        try (var runtime = new ActorRuntime()) {
            var receiver = runtime.<Object>spawnShared(one, () -> (message, ctx) -> {
                if ("pause".equals(message)) {
                    runtime.suspendCurrentUserMailboxUntil(gate);
                    suspended.countDown();
                } else if (message instanceof List<?> graph) {
                    snapshot.set(graph);
                    delivered.countDown();
                }
            });
            var sender = runtime.<Integer>spawnPrivate(() -> (message, ctx) -> {
                var leaf = new ArrayList<>(List.of(message));
                admission.set(receiver.sendAsync(List.of(leaf, leaf)));
                leaf.clear();
                submitted.countDown();
            });
            try {
                receiver.send("pause");
                assertTrue(suspended.await(5, TimeUnit.SECONDS));
                assertTrue(receiver.trySend("fill"));
                assertFalse(receiver.trySend("overflow"));
                sender.send(42);
                assertTrue(submitted.await(5, TimeUnit.SECONDS));
                assertFalse(admission.get().isDone());
            } finally {
                gate.completeFromRuntime(null);
            }
            admission.get().get(5, TimeUnit.SECONDS);
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(List.of(42), List.of(42)), snapshot.get());
            assertSame(snapshot.get().get(0), snapshot.get().get(1));
        }
    }

    @Test
    void sharedAndPrivateRoundTripPreservesRepeatedEdges() throws Exception {
        var done = new CountDownLatch(2);
        var result = new AtomicReference<List<?>>();
        var middle = new AtomicReference<List<?>>();
        try (var runtime = new ActorRuntime()) {
            var sink = runtime.<List<?>>spawnShared(() -> (message, ctx) -> {
                result.set(message);
                done.countDown();
            });
            var relay = runtime.<List<?>>spawnPrivate(() -> (message, ctx) -> {
                middle.set(message);
                sink.send(message);
            });
            var start = runtime.<Integer>spawnShared(() -> (message, ctx) -> {
                var child = new ArrayList<>(List.of(message));
                relay.send(List.of(child, child));
                child.clear();
                done.countDown();
            });
            start.send(7);
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(List.of(7), List.of(7)), result.get());
            assertSame(middle.get().get(0), middle.get().get(1));
            assertSame(result.get().get(0), result.get().get(1));
            assertNotSame(middle.get().get(0), result.get().get(0));
        }
    }
}
