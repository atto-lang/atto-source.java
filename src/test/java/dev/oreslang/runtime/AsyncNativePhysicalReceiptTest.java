package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AsyncNativePhysicalReceiptTest {
    private static void bind(AsyncNativeIo io, ActorRuntime runtime) {
        runtime.setNativeIoLoanRetirementGate(io::actorPhysicallyRetired);
        io.setActorLoanRetiredListener(runtime::onNativeIoLoanRetired);
        io.bindActorPhysicalReceipts(runtime);
    }

    @Test void retirementHookRemainsChargedAfterLegacyCounterDrains() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var future = new AtomicReference<OresFuture<Integer>>();
        try (var io = new AsyncNativeIo(2); var runtime = new ActorRuntime()) {
            bind(io, runtime);
            var actor = runtime.<Integer>spawnShared(() -> (message, context) -> {
                future.set(io.submitWithRetirementHook("native-hook", () -> 42, () -> {
                    entered.countDown();
                    try {
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("hook timeout");
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
                }));
            });
            try {
                actor.send(1);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(0, io.outstandingActorOperations(actor.id()));
                var timeout = assertThrows(IllegalStateException.class, actor::stop);
                assertTrue(timeout.getMessage().contains("did not finalize within the stop deadline"));
                assertFalse(actor.awaitTermination(0, TimeUnit.NANOSECONDS));
                assertFalse(actor.tryClaimCleanRetirement(actor.address()));
            } finally { release.countDown(); }
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(42, future.get().get(5, TimeUnit.SECONDS));
            assertTrue(actor.tryClaimCleanRetirement(actor.address()));
        }
    }

    @Test void rejectedAndQueuedAdmissionsSettleExactlyOnce() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var admitted = new CountDownLatch(1);
        var rejected = new AtomicReference<OresFuture<Integer>>();
        try (var io = new AsyncNativeIo(3, 1, 1); var runtime = new ActorRuntime()) {
            bind(io, runtime);
            var actor = runtime.<Integer>spawnShared(() -> (message, context) -> {
                if (message == 1) io.submit("held", () -> {
                    entered.countDown(); release.await(); return 1;
                });
                else {
                    io.submit("queued", () -> 2);
                    rejected.set(io.submit("rejected", () -> {
                        throw new AssertionError("rejected native worker executed");
                    }));
                    admitted.countDown();
                }
            });
            try {
                actor.send(1);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                actor.send(2);
                assertTrue(admitted.await(5, TimeUnit.SECONDS));
                assertInstanceOf(RejectedExecutionException.class,
                        assertThrows(ExecutionException.class, () -> rejected.get().get(5, TimeUnit.SECONDS)).getCause());
                assertEquals(2, io.outstandingActorOperations(actor.id()));
                actor.cancel();
                assertFalse(actor.awaitTermination(0, TimeUnit.NANOSECONDS));
            } finally { release.countDown(); }
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, io.outstandingActorOperations(actor.id()));
        }
    }
}
