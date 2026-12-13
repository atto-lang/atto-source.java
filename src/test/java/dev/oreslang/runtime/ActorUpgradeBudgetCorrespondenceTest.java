package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Old and candidate native heaps share the physical incarnation's quota. */
final class ActorUpgradeBudgetCorrespondenceTest {
    private static final int MIB = 1024 * 1024;

    @Test
    void migrationAdmissionRollbackAndCommitPreserveExactHeapCharges() throws Exception {
        var parent = IsolatePolicy.developer();
        var policy = new IsolatePolicy(parent.capabilities(), 16L * MIB, 32,
                parent.maxWallTime(), false);
        try (var runtime = new ActorRuntime(parent)) {
            var initial = new CompletableFuture<Void>();
            var observed = new CompletableFuture<Long>();
            var ref = runtime.<String>spawnSharedTrusted(policy, factory -> {
                var oldRegion = factory.heap().region(10 * MIB);
                oldRegion.writeLong(0, 42L);
                initial.complete(null);
                return (message, context) -> observed.complete(oldRegion.readLong(0));
            });
            // ready() schedules an otherwise unstarted actor and surfaces factory errors.
            ref.ready().get(10, TimeUnit.SECONDS);
            initial.get(10, TimeUnit.SECONDS);
            assertEquals(10L * MIB, runtime.actorMemoryBytes());

            var refused = ref.upgrade(ActorUpgrade.<String>migrating((previous, oldHeap, newHeap, context) -> {
                newHeap.region(7 * MIB);
                return previous;
            })).get(10, TimeUnit.SECONDS);
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, refused.outcome());
            assertFalse(refused.heapMigrated());
            assertEquals(10L * MIB, runtime.actorMemoryBytes());

            var rolledBack = ref.upgrade(ActorUpgrade.<String>migrating((previous, oldHeap, newHeap, context) -> {
                newHeap.region(4 * MIB);
                throw new IllegalStateException("injected migration failure");
            })).get(10, TimeUnit.SECONDS);
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, rolledBack.outcome());
            assertEquals(refused.codeGeneration(), rolledBack.codeGeneration());
            assertEquals(10L * MIB, runtime.actorMemoryBytes());

            ref.send("read old");
            assertEquals(42L, observed.get(10, TimeUnit.SECONDS).longValue());
            ref.drain().get(10, TimeUnit.SECONDS);
            var upgraded = new CompletableFuture<Long>();
            var committed = ref.upgrade(ActorUpgrade.<String>migrating((previous, oldHeap, newHeap, context) -> {
                var replacement = newHeap.region(5 * MIB);
                replacement.writeLong(0, 43L);
                return (message, turn) -> upgraded.complete(replacement.readLong(0));
            })).get(10, TimeUnit.SECONDS);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, committed.outcome());
            assertTrue(committed.heapMigrated());
            assertEquals(rolledBack.codeGeneration() + 1, committed.codeGeneration());
            assertEquals(5L * MIB, runtime.actorMemoryBytes());
            ref.send("read new");
            assertEquals(43L, upgraded.get(10, TimeUnit.SECONDS).longValue());
            ref.drain().get(10, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertEquals(0L, runtime.actorMemoryBytes());
        }
    }

    @Test
    void bufferedOutputSurvivesActorRetirementAndRefundsOnDrain() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var emitted = new CompletableFuture<Void>();
            var ref = runtime.<String>spawnSharedTrusted(factory -> (message, context) -> {
                try {
                    context.runtime().emitCurrentActorOutput("retained");
                    emitted.complete(null);
                } catch (Throwable failure) {
                    emitted.completeExceptionally(failure);
                }
            });
            ref.send("emit");
            emitted.get(10, TimeUnit.SECONDS);
            ref.drain().get(10, TimeUnit.SECONDS);
            ref.stop();
            assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(ref.failure().isEmpty());
            assertTrue(runtime.actorMemoryBytes() > 0);
            assertEquals("retained", ref.outputs().tryNext().orElseThrow().value());
            assertEquals(0L, runtime.actorMemoryBytes());
            assertTrue(ref.outputs().tryNext().isEmpty());
        }
    }
}
