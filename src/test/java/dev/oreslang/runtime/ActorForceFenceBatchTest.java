package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

final class ActorForceFenceBatchTest {
    @Test @Timeout(30)
    void failedRevocationPreservesNextEnvelopeUntilRollback() throws Exception {
        exercise(false);
    }

    @Test @Timeout(30)
    void committedRevocationNeverRunsNextEnvelope() throws Exception {
        exercise(true);
    }

    private static void exercise(boolean revoke) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var inHook = new AtomicBoolean();
        var deliveries = new AtomicInteger();
        var duringFence = new AtomicInteger();
        var config = new ActorRuntime.DispatcherConfig(1, 1, 8, 4);
        try (var runtime = new ActorRuntime(IsolatePolicy.developer(), config, turn -> {
            turn.run();
            if (inHook.get()) returned.countDown();
        })) {
            runtime.setForceCancellationTreeHook(request -> {
                inHook.set(true);
                release.countDown();
                try {
                    if (!returned.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("claimed turn did not exit");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } finally {
                    inHook.set(false);
                }
                return revoke;
            });
            ActorRuntime.ActorRef<Integer> actor = runtime.spawnPrivate(() -> (value, context) -> {
                if (value == 1) {
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS))
                        throw new AssertionError("revoker did not start");
                } else {
                    if (inHook.get()) duringFence.incrementAndGet();
                    deliveries.incrementAndGet();
                    delivered.countDown();
                }
            });
            try {
                actor.send(1);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                actor.send(2);
                var mode = ActorRuntime.CancellationMode.FORCE_ISOLATED;
                if (revoke) {
                    assertTrue(runtime.cancel(actor, mode));
                } else {
                    var failure = assertThrows(IllegalStateException.class,
                            () -> runtime.cancel(actor, mode));
                    assertTrue(failure.getMessage().contains("atomic revocation"));
                    assertTrue(delivered.await(5, TimeUnit.SECONDS));
                }
            } finally {
                release.countDown();
            }
        }
        assertEquals(0, duringFence.get());
        assertEquals(revoke ? 0 : 1, deliveries.get());
    }
}
