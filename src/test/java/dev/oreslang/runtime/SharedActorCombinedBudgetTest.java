package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class SharedActorCombinedBudgetTest {
    private static final long MIB = 1024L * 1024;
    private static IsolatePolicy childPolicy() {
        var parent = IsolatePolicy.developer();
        return new IsolatePolicy(parent.capabilities(), 16 * MIB, 32,
                parent.maxWallTime(), false);
    }

    @Test
    void retainedOutputCountsAgainstNextMailboxAdmissionAndDrainRestoresBudget() throws Exception {
        // Each string costs approximately 10 MiB; each fits alone but not together.
        String payload = "x".repeat(5 * 1024 * 1024);
        try (var runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var emitted = new CompletableFuture<Void>();
            var delivered = new CompletableFuture<String>();
            var ref = runtime.<String>spawnSharedTrusted(childPolicy(), factory ->
                    (message, context) -> {
                        if (message.equals("emit")) {
                            try {
                                context.runtime().emitCurrentActorOutput(payload);
                                emitted.complete(null);
                            } catch (Throwable failure) {
                                emitted.completeExceptionally(failure);
                            }
                        } else {
                            delivered.complete(message);
                        }
                    });
            ref.send("emit");
            emitted.get(10, TimeUnit.SECONDS);
            var failure = assertThrows(IllegalStateException.class, () -> ref.send(payload));
            assertTrue(failure.getMessage().contains("shared actor mailbox memory limit exceeded"));
            assertEquals(payload, ref.outputs().tryNext().orElseThrow().value());
            ref.send(payload);
            assertEquals(payload, delivered.get(10, TimeUnit.SECONDS));
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }

    @Test
    void activeMailCountsAgainstOutputAdmission() throws Exception {
        String payload = "y".repeat(5 * 1024 * 1024);
        try (var runtime = new ActorRuntime(IsolatePolicy.developer())) {
            var checked = new CompletableFuture<Void>();
            var ref = runtime.<String>spawnSharedTrusted(childPolicy(), factory ->
                    (message, context) -> {
                        try {
                            var failure = assertThrows(IllegalStateException.class,
                                    () -> context.runtime().emitCurrentActorOutput(payload));
                            assertTrue(failure.getMessage().contains("actor output memory limit exceeded"));
                            checked.complete(null);
                        } catch (Throwable failure) {
                            checked.completeExceptionally(failure);
                        }
                    });
            ref.send(payload);
            checked.get(10, TimeUnit.SECONDS);
            assertTrue(ref.outputs().tryNext().isEmpty());
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }
}
