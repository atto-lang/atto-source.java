package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Characterizes the distinct open, sealed and physically closed accounting phases. */
@Timeout(30)
final class ActorShutdownAccountingPhaseTest {
    private static ActorRuntime.ActorRef<String> retainedOutput(ActorRuntime runtime)
            throws Exception {
        var emitted = new CompletableFuture<Void>();
        var ref = runtime.<String>spawnSharedTrusted(IsolatePolicy.developer(), factory ->
                (message, context) -> {
                    try {
                        context.runtime().emitCurrentActorOutput("retained-output");
                        emitted.complete(null);
                    } catch (Throwable failure) {
                        emitted.completeExceptionally(failure);
                    }
                });
        ref.send("emit");
        emitted.get(10, TimeUnit.SECONDS);
        return ref;
    }

    @Test
    void openRuntimeRefundsOnOutputConsumptionAndActorRetirement() throws Exception {
        try (var runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var ref = retainedOutput(runtime);
            assertTrue(runtime.sharedMemoryBytes() > 0);
            assertEquals("retained-output", ref.outputs().tryNext().orElseThrow().value());
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }

    @Test
    void sealedRuntimeKeepsAggregateChargeUntilPhysicalClose() throws Exception {
        try (var runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var ref = retainedOutput(runtime);
            assertTrue(runtime.sharedMemoryBytes() > 0);
            runtime.sealShutdownAdmission();
            assertTrue(ref.outputs().tryNext().isEmpty(),
                    "sealed admission must not deliver retained output");
            assertTrue(runtime.sharedMemoryBytes() > 0,
                    "admission seal is not a physical reclamation receipt");
            runtime.close();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(0L, runtime.privateMemoryBytes());
            assertEquals(0L, runtime.sharedMemoryBytes());
            runtime.close();
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }
}
