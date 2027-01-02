package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.ActorUpgrade.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hot upgrade of one actor incarnation (spec chapter 27, section 3): identity
 * kept; generation N drains on its own code; heap kept (same schema) or
 * migrated copy-then-switch; rollback on failure or drain timeout; queued mail
 * filtered; stale continuations refused; N and N+1 never overlap.
 */
@Timeout(60)
final class ActorHotUpgradeTest {

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(2);
        }
    }

    /** What a turn saw: which code generation handled which message, on which heap. */
    private record Seen(String version, String message, ActorNativeArena heap, long counter) { }

    /**
     * Version 1 keeps a counter in its heap. "hold" parks an owned Future
     * (generation-N work in flight); "release" completes it.
     */
    private static class V1 implements ActorRuntime.Behavior<String> {
        final List<Seen> seen;
        final AtomicReference<OresFuture<String>> held;
        ActorNativeArena.Region counter;

        V1(List<Seen> seen, AtomicReference<OresFuture<String>> held) {
            this.seen = seen;
            this.held = held;
        }

        @Override
        public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
            if (counter == null) counter = context.heap().region(8);
            counter.writeLong(0, counter.readLong(0) + 1);
            if (message.equals("hold")) {
                OresFuture<String> pending = new OresFuture<>();
                held.set(pending);
                ActorRuntime runtime = context.runtime();
                runtime.enqueueOnCompletion(pending, runtime.captureCurrentContinuationTarget(),
                        (value, failure) -> seen.add(new Seen("v1-continuation", value, null, -1)));
            }
            seen.add(new Seen("v1", message, context.heap(), counter.readLong(0)));
        }
    }

    /** Version 2 over the same schema: same counter region, different code. */
    private static final class V2 implements ActorRuntime.Behavior<String> {
        final List<Seen> seen;
        final ActorNativeArena.Region counter;

        V2(List<Seen> seen, ActorNativeArena.Region counter) {
            this.seen = seen;
            this.counter = counter;
        }

        @Override
        public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
            counter.writeLong(0, counter.readLong(0) + 100);
            seen.add(new Seen("v2", message, context.heap(), counter.readLong(0)));
        }
    }

    private static ActorUpgrade<String> toV2(List<Seen> seen) {
        return ActorUpgrade.<String>same_schema((previous, context) -> new V2(seen, ((V1) previous).counter));
    }

    private static List<String> versionsOf(List<Seen> seen) {
        return seen.stream().map(s -> s.version() + ":" + s.message()).toList();
    }

    @Test
    void sameSchemaUpgradeKeepsIdentityHeapAndState() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, new AtomicReference<>()));
            ref.send("a");
            ref.send("b");
            await(() -> seen.size() == 2, "v1 turns");
            ActorUpgrade.Result result = ref.upgrade(toV2(seen)).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            assertEquals(2, result.codeGeneration());
            assertFalse(result.heapMigrated());
            ref.send("c");
            await(() -> seen.size() == 3, "v2 turn");
            assertEquals(List.of("v1:a", "v1:b", "v2:c"), versionsOf(seen));
            assertSame(seen.get(0).heap(), seen.get(2).heap(), "same schema keeps the heap");
            assertEquals(102, seen.get(2).counter(), "state in the kept heap survives the upgrade");
            assertTrue(ref.isAlive(), "the incarnation and its ref survive");
        }
    }

    @Test
    void generationNDrainsOnItsOwnCodeBeforeTheSwitch() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held));
            ref.send("hold");
            await(() -> held.get() != null && seen.size() == 1, "v1 parked an owned Future");
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(toV2(seen));
            ref.send("during-freeze");
            Thread.sleep(100);
            assertFalse(upgrade.isDone(), "the switch waits for generation N to drain");
            assertEquals(List.of("v1:hold"), versionsOf(seen), "no new invocation is admitted while frozen");

            held.get().completeFromRuntime("done");
            ActorUpgrade.Result result = upgrade.get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            await(() -> seen.size() == 3, "drained continuation and frozen mail");
            assertEquals(List.of("v1:hold", "v1-continuation:done", "v2:during-freeze"), versionsOf(seen),
                    "the generation-N continuation ran on N; mail queued during the freeze reaches N+1");
        }
    }

    @Test
    void aContinuationCapturedUnderGenerationNIsRefusedAfterTheSwitch() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<ActorRuntime.ContinuationTarget> stale = new AtomicReference<>();
        AtomicBoolean staleRan = new AtomicBoolean();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> (message, turn) -> {
                stale.set(turn.runtime().captureCurrentContinuationTarget());
                seen.add(new Seen("v1", message, null, 0));
            });
            ref.send("capture");
            await(() -> stale.get() != null, "target captured");
            assertEquals(Outcome.COMMITTED, ref.upgrade(ActorUpgrade.<String>same_schema(
                    (previous, context) -> (message, turn) -> seen.add(new Seen("v2", message, null, 0))))
                    .get(5, TimeUnit.SECONDS).outcome());
            runtime.enqueueOnCompletion(OresFuture.completed("late"), stale.get(),
                    (value, failure) -> staleRan.set(true));
            ref.send("after");
            await(() -> seen.size() == 2, "v2 turn");
            Thread.sleep(100);
            assertFalse(staleRan.get(), "generation-N code never runs against generation N+1 state");

            // A stale target must not claim ownership of a new producer.
            // In particular STOP of generation N+1 cannot cancel it.
            var independent = new OresFuture<String>();
            runtime.enqueueOnCompletion(independent, stale.get(),
                    (value, failure) -> staleRan.set(true));
            ref.stop();
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertFalse(independent.isDone(),
                    "stale continuation registration transferred a producer to successor generation");
            assertTrue(independent.completeFromRuntime("independent"));
            assertFalse(staleRan.get(), "late independent completion cannot execute stale code");
        }
    }

    /** Version 1 of a two-field schema: [a, b]. Version 2 is [sum, a, b]. */
    private static final class PairV1 implements ActorRuntime.Behavior<List<Long>> {
        ActorNativeArena.Region pair;
        final AtomicReference<ActorNativeArena.Region> leaked;

        PairV1(AtomicReference<ActorNativeArena.Region> leaked) {
            this.leaked = leaked;
        }

        @Override
        public void onMessage(List<Long> message, ActorRuntime.ActorContext<List<Long>> context) {
            if (pair == null) {
                pair = context.heap().region(16);
                leaked.set(pair);
            }
            pair.writeLong(0, message.get(0));
            pair.writeLong(8, message.get(1));
        }
    }

    @Test
    void aSchemaChangeMigratesIntoAFreshHeapAndRetiresTheOldOne() throws Exception {
        AtomicReference<ActorNativeArena.Region> oldRegion = new AtomicReference<>();
        CompletableFuture<long[]> v2Saw = new CompletableFuture<>();
        AtomicReference<ActorNativeArena> v2Heap = new AtomicReference<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<List<Long>>spawnSharedTrusted(context -> new PairV1(oldRegion));
            ref.send(List.of(3L, 4L));
            await(() -> oldRegion.get() != null, "v1 wrote its pair");
            AtomicReference<ActorNativeArena> heapDuringMigration = new AtomicReference<>();
            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.<List<Long>>migrating(
                    (previous, oldHeap, newHeap, context) -> {
                        heapDuringMigration.set(oldHeap);
                        ActorNativeArena.Region from = ((PairV1) previous).pair;
                        ActorNativeArena.Region to = newHeap.region(24);
                        long a = from.readLong(0);
                        long b = from.readLong(8);
                        to.writeLong(0, a + b);
                        to.writeLong(8, a);
                        to.writeLong(16, b);
                        return (message, turn) -> {
                            v2Heap.set(turn.heap());
                            v2Saw.complete(new long[] {to.readLong(0), to.readLong(8), to.readLong(16)});
                        };
                    })).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            assertTrue(result.heapMigrated());
            ref.send(List.of(0L, 0L));
            long[] state = v2Saw.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(7L, 3L, 4L), List.of(state[0], state[1], state[2]),
                    "generation N+1 reads the migrated layout from the new heap");
            assertNotSame(heapDuringMigration.get(), v2Heap.get(), "a fresh heap is installed");
            assertTrue(heapDuringMigration.get().closed(), "the old heap is retired after the switch");
            assertThrows(IllegalStateException.class, () -> oldRegion.get().readLong(0),
                    "a region of the retired heap is fenced");
        }
    }

    @Test
    void aFailingMigrationRollsBackToTheUntouchedGenerationAndHeap() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<ActorNativeArena> abandoned = new AtomicReference<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, new AtomicReference<>()));
            ref.send("a");
            await(() -> seen.size() == 1, "v1 turn");
            long bytesBefore = runtime.runtimeDiagnostics().sharedMemoryBytes();
            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.<String>migrating(
                    (previous, oldHeap, newHeap, context) -> {
                        abandoned.set(newHeap);
                        newHeap.region(4096).writeLong(0, 99);
                        throw new IllegalStateException("migration bug");
                    })).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_MIGRATION_FAILED, result.outcome());
            assertEquals(IllegalStateException.class.getName(), result.failureType());
            assertEquals(1, result.codeGeneration(), "generation N stays installed");
            assertTrue(abandoned.get().closed(), "the abandoned new heap is retired");
            assertEquals(bytesBefore, runtime.runtimeDiagnostics().sharedMemoryBytes(),
                    "the abandoned heap's budget is refunded");
            ref.send("b");
            await(() -> seen.size() == 2, "v1 still serves");
            assertEquals(List.of("v1:a", "v1:b"), versionsOf(seen));
            assertSame(seen.get(0).heap(), seen.get(1).heap(), "the old heap is untouched");
            assertEquals(2, seen.get(1).counter(), "the old state is unchanged");
        }
    }

    @Test
    void aDrainThatMissesItsDeadlineRollsBackAndResumesAdmission() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held));
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(
                    toV2(seen).drain_deadline(Duration.ofMillis(100)));
            ref.send("queued");
            ActorUpgrade.Result result = upgrade.get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_DRAIN_TIMEOUT, result.outcome());
            assertEquals(1, result.codeGeneration());
            await(() -> seen.size() == 2, "admission resumed on generation N");
            assertEquals(List.of("v1:hold", "v1:queued"), versionsOf(seen));
            held.get().completeFromRuntime("late");
            await(() -> seen.size() == 3, "the parked continuation still completes on N");
        }
    }

    @Test
    void queuedMailOfARemovedMessageTypeRunsOnTheOldCodeFirst() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        List<String> rejected = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        var queued = new java.util.concurrent.CountDownLatch(1);
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held) {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> turn) {
                    super.onMessage(message, turn);
                    if (!message.equals("hold")) return;
                    try { assertTrue(queued.await(10, TimeUnit.SECONDS)); }
                    catch (InterruptedException stopped) { throw new AssertionError(stopped); }
                }
            });
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            for (String message : List.of("legacy:1", "keep:1", "legacy:2", "keep:2")) ref.send(message);
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(toV2(seen)
                    .admits_queued(message -> !message.startsWith("legacy:"))
                    .on_rejected(mail -> rejected.add(mail.value())));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send("legacy:3"));
            // Complete the message first: once its turn ends, the actor takes the next one from its queue.
            held.get().completeFromRuntime("done");
            queued.countDown();
            ActorUpgrade.Result result = upgrade.get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            assertEquals(0, result.rejectedMail());
            ref.send("fresh");
            await(() -> seen.size() == 7, "v2 turns");
            assertEquals(List.of(), rejected);
            assertEquals(List.of("v1:hold", "v1-continuation:done", "v1:legacy:1", "v1:keep:1", "v1:legacy:2",
                    "v2:keep:2", "v2:fresh"), versionsOf(seen), "every accepted message runs, in order");
        }
    }

    /** The CANCEL policy switches without the old mail that is left, and says what was lost. */
    @Test
    void oldMailLeftAfterACancelledDrainIsCountedAndReported() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        List<String> lost = new CopyOnWriteArrayList<>();
        var late = new java.util.concurrent.CountDownLatch(1);
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, new AtomicReference<>()) {
                @Override public void onMessage(String message, ActorRuntime.ActorContext<String> turn) {
                    super.onMessage(message, turn);
                    if (!message.equals("slow")) return;
                    try { assertTrue(late.await(10, TimeUnit.SECONDS)); }
                    catch (InterruptedException stopped) { throw new AssertionError(stopped); }
                }
            });
            ref.send("slow");
            await(() -> seen.size() == 1, "a running turn");
            for (String message : List.of("legacy:1", "keep:1", "legacy:2", "keep:2")) ref.send(message);
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(toV2(seen)
                    .admits_queued(message -> !message.startsWith("legacy:"))
                    .on_rejected(mail -> lost.add(mail.value()))
                    .drain_deadline(Duration.ofSeconds(1))
                    .on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL));
            Thread.sleep(1300); // past the first deadline, and before the second
            late.countDown();
            assertEquals(new ActorUpgrade.Result(Outcome.COMMITTED, 2, 2, false, ""), upgrade.get(5, TimeUnit.SECONDS));
            await(() -> seen.size() == 3, "v2 turns");
            assertEquals(List.of("legacy:1", "legacy:2"), lost);
            assertEquals(List.of("v1:slow", "v2:keep:1", "v2:keep:2"), versionsOf(seen));
        }
    }

    @Test
    void anUpgradeOfATerminatingIncarnationAborts() throws Exception {
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        List<Seen> seen = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held));
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(toV2(seen));
            ref.cancel();
            assertEquals(Outcome.ABORTED_ACTOR_TERMINATED, upgrade.get(5, TimeUnit.SECONDS).outcome());
        }
    }

    @Test
    void upgradeIsHostOnlyAndOneAtATime() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        CompletableFuture<Throwable> fromActor = new CompletableFuture<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held));
            var other = runtime.<String>spawnSharedTrusted(context -> (message, turn) -> {
                try {
                    turn.runtime().upgrade(ref, toV2(seen));
                    fromActor.complete(null);
                } catch (Throwable failure) {
                    fromActor.complete(failure);
                }
            });
            other.send("try");
            assertTrue(fromActor.get(5, TimeUnit.SECONDS) instanceof SecurityException,
                    "actor code cannot hot-upgrade another actor");
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            OresFuture<ActorUpgrade.Result> first = ref.upgrade(toV2(seen));
            assertThrows(IllegalStateException.class, () -> ref.upgrade(toV2(seen)),
                    "one upgrade at a time");
            held.get().completeFromRuntime("done");
            assertEquals(Outcome.COMMITTED, first.get(5, TimeUnit.SECONDS).outcome());
        }
    }

    @Test
    void migrationKeepsExclusiveUpgradeReservationUntilPublication() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        List<String> seen = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context ->
                    (message, turn) -> seen.add("v1:" + message));
            ref.send("first");
            await(() -> seen.size() == 1, "initial behavior");
            var first = ref.upgrade(ActorUpgrade.<String>same_schema((previous, context) -> {
                entered.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("migration release timeout");
                return (message, turn) -> seen.add("v2:" + message);
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> ref.upgrade(
                        ActorUpgrade.<String>same_schema((previous, context) -> previous)));
                ref.send("queued");
                assertFalse(first.isDone());
            } finally {
                release.countDown();
            }
            assertEquals(Outcome.COMMITTED, first.get(5, TimeUnit.SECONDS).outcome());
            await(() -> seen.size() == 2, "successor dispatch");
            assertEquals(List.of("v1:first", "v2:queued"), seen);
        }
    }

    @Test
    void stopDuringMigrationAbortsPreparedHeapWithoutPublishing() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var fresh = new AtomicReference<ActorNativeArena>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> (message, turn) -> {});
            var plan = ActorUpgrade.<String>migrating((previous, oldHeap, newHeap, context) -> {
                fresh.set(newHeap);
                entered.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("migration release timeout");
                return (message, turn) -> {};
            });
            var result = ref.upgrade(plan);
            CompletableFuture<Void> stopping;
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                // Host stop waits for finalization. Use a separate host thread
                // and release migration only after STOP seals admission.
                stopping = CompletableFuture.runAsync(ref::stop);
                await(() -> !ref.isAlive(), "STOP seals admission");
            } finally {
                release.countDown();
            }
            stopping.get(5, TimeUnit.SECONDS);
            var outcome = result.get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ABORTED_ACTOR_TERMINATED, outcome.outcome());
            assertEquals(1, outcome.codeGeneration());
            assertFalse(outcome.heapMigrated());
            assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(fresh.get().closed(), "unpublished prepared heap retired");
        }
    }

    @Test
    void reverseMigrationRetainsAcknowledgedSuccessorWritesAndIncarnation() throws Exception {
        final class Version implements ActorRuntime.Behavior<Long> {
            final boolean expanded;
            ActorNativeArena.Region region;
            Version(boolean expanded, ActorNativeArena.Region region) {
                this.expanded = expanded;
                this.region = region;
            }
            long value() { return region.readLong(expanded ? 8 : 0); }
            @Override public void onMessage(Long amount, ActorRuntime.ActorContext<Long> turn) {
                if (region == null) region = turn.heap().region(expanded ? 16 : 8);
                if (expanded) region.writeLong(0, 2);
                region.writeLong(expanded ? 8 : 0, Math.addExact(value(), amount));
            }
        }
        long pid = ProcessHandle.current().pid();
        var initial = new Version(false, null);
        var expanded = new AtomicReference<Version>();
        var restored = new AtomicReference<Version>();
        var firstHeap = new AtomicReference<ActorNativeArena>();
        var secondHeap = new AtomicReference<ActorNativeArena>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<Long>spawnSharedTrusted(context -> initial);
            var address = ref.address();
            ref.send(100L);
            ref.drain().get(5, TimeUnit.SECONDS);
            var up = ref.upgrade(ActorUpgrade.<Long>migrating((previous, oldHeap, newHeap, context) -> {
                firstHeap.set(oldHeap);
                var old = (Version) previous;
                var region = newHeap.region(16);
                region.writeLong(0, 2);
                region.writeLong(8, old.value());
                var next = new Version(true, region);
                expanded.set(next);
                return next;
            })).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, up.outcome());
            assertEquals(2L, up.codeGeneration());
            assertTrue(up.heapMigrated());
            assertEquals(address, ref.address());
            assertTrue(firstHeap.get().closed());
            ref.send(50L);
            ref.drain().get(5, TimeUnit.SECONDS);
            var down = ref.upgrade(ActorUpgrade.<Long>migrating((previous, oldHeap, newHeap, context) -> {
                secondHeap.set(oldHeap);
                var old = (Version) previous;
                // Observe the value under the owning actor turn, not from
                // the host thread. Reverse migration uses current state.
                assertEquals(2L, old.region.readLong(0));
                assertEquals(150L, old.value());
                var region = newHeap.region(8);
                region.writeLong(0, old.value());
                var next = new Version(false, region);
                restored.set(next);
                return next;
            })).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, down.outcome());
            assertEquals(3L, down.codeGeneration());
            assertTrue(down.heapMigrated());
            assertEquals(address, ref.address());
            assertTrue(secondHeap.get().closed());
            assertNotSame(firstHeap.get(), secondHeap.get());
            assertThrows(IllegalStateException.class, () -> expanded.get().region.readLong(8));
            var finalValue = new CompletableFuture<Long>();
            var inspect = ref.upgrade(ActorUpgrade.<Long>same_schema((previous, context) -> {
                var old = (Version) previous;
                assertSame(restored.get(), old);
                assertEquals(150L, old.value());
                return (amount, turn) -> {
                    old.onMessage(amount, turn);
                    finalValue.complete(old.value());
                };
            })).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, inspect.outcome());
            assertEquals(4L, inspect.codeGeneration());
            ref.send(1L);
            assertEquals(151L, finalValue.get(5, TimeUnit.SECONDS).longValue());
            ref.drain().get(5, TimeUnit.SECONDS);
            assertEquals(address, ref.address());
            assertEquals(pid, ProcessHandle.current().pid());
            assertTrue(ref.isAlive());
        }
    }

    /** Versioned behavior for the overlap property: every turn records its version. */
    private static final class Versioned implements ActorRuntime.Behavior<Integer> {
        final int version;
        final List<int[]> log;

        Versioned(int version, List<int[]> log) {
            this.version = version;
            this.log = log;
        }

        @Override
        public void onMessage(Integer message, ActorRuntime.ActorContext<Integer> context) {
            log.add(new int[] {version, message});
        }
    }

    @Test
    void generationsNeverOverlapUnderConcurrentSendsAndRepeatedUpgrades() throws Exception {
        List<int[]> log = new CopyOnWriteArrayList<>();
        int senders = 3;
        int perSender = 400;
        int upgrades = 12;
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<Integer>spawnSharedTrusted(context -> new Versioned(1, log));
            List<Thread> threads = new ArrayList<>();
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            for (int s = 0; s < senders; s++) {
                int sender = s;
                Thread thread = new Thread(() -> {
                    try {
                        for (int i = 0; i < perSender; i++) {
                            ref.sendAsync(sender * 100_000 + i).get(10, TimeUnit.SECONDS);
                        }
                    } catch (Throwable failure) {
                        failures.add(failure);
                    }
                });
                threads.add(thread);
                thread.start();
            }
            for (int u = 2; u <= upgrades + 1; u++) {
                int version = u;
                ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.<Integer>same_schema(
                        (previous, context) -> new Versioned(version, log))).get(10, TimeUnit.SECONDS);
                assertEquals(Outcome.COMMITTED, result.outcome());
                assertEquals(version, result.codeGeneration());
                Thread.sleep(2);
            }
            for (Thread thread : threads) thread.join(30_000);
            assertEquals(List.of(), failures);
            ref.drain().get(10, TimeUnit.SECONDS);
            assertEquals(senders * perSender, log.size(), "every message delivered exactly once");
            int last = 0;
            int[] lastBySender = new int[senders];
            java.util.Arrays.fill(lastBySender, -1);
            for (int[] entry : log) {
                assertTrue(entry[0] >= last, "generation " + entry[0] + " ran after generation " + last);
                last = entry[0];
                int sender = entry[1] / 100_000;
                int seq = entry[1] % 100_000;
                assertEquals(lastBySender[sender] + 1, seq, "per-sender order survives upgrades");
                lastBySender[sender] = seq;
            }
        }
    }
    /** A private actor's next generation obeys the same state confinement as its first. */
    private static ActorRuntime.Behavior<String> privateWorker(ActorRuntime.ActorContext<String> context) {
        return (message, turn) -> { };
    }

    private static final class LeakyBehavior implements ActorRuntime.Behavior<String> {
        final List<String> hostList = new ArrayList<>();

        @Override
        public void onMessage(String message, ActorRuntime.ActorContext<String> context) {
            hostList.add(message);
        }
    }

    @Test
    void aPrivateActorCannotBeUpgradedIntoRetainedHostState() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnPrivate(ActorHotUpgradeTest::privateWorker);
            ref.send("start");
            ActorUpgrade.Result leaky = ref.upgrade(ActorUpgrade.<String>same_schema(
                    (previous, context) -> new LeakyBehavior())).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_MIGRATION_FAILED, leaky.outcome(),
                    "a mutable JVM object cannot become private actor state through an upgrade");
            ActorUpgrade.Result clean = ref.upgrade(ActorUpgrade.<String>same_schema(
                    (previous, context) -> privateWorker(context))).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, clean.outcome());
            assertTrue(ref.isAlive());
        }
    }
    @Test
    void theCancelDeadlinePolicyCancelsGenerationNWorkThenSwitches() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        List<Throwable> continuationSaw = new CopyOnWriteArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime()) {
            var ref = runtime.<String>spawnSharedTrusted(context -> (message, turn) -> {
                OresFuture<String> pending = new OresFuture<>();
                held.set(pending);
                ActorRuntime actors = turn.runtime();
                actors.enqueueOnCompletion(pending, actors.captureCurrentContinuationTarget(),
                        (value, failure) -> {
                            continuationSaw.add(failure);
                            seen.add(new Seen("v1-cleanup", String.valueOf(failure != null), null, 0));
                        });
                seen.add(new Seen("v1", message, null, 0));
            });
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.<String>same_schema(
                            (previous, context) -> (message, turn) -> seen.add(new Seen("v2", message, null, 0)))
                    .drain_deadline(Duration.ofMillis(100))
                    .on_drain_deadline(ActorUpgrade.DeadlinePolicy.CANCEL)).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome(), "cancelling N's work lets the switch proceed");
            assertTrue(held.get().isCancelled(), "generation N's owned Future was cancelled");
            ref.send("next");
            await(() -> seen.size() == 3, "cleanup on N, then N+1");
            assertEquals(List.of("v1:hold", "v1-cleanup:true", "v2:next"), versionsOf(seen),
                    "the cancelled continuation ran its cleanup on generation N before the switch");
        }
    }

    /**
     * The turn has already found no work and is about to give up its carrier when
     * the upgrade arrives. No later message comes to wake the actor.
     */
    @Test
    void anUpgradeRequestedAsATurnEndsStillRuns() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<Runnable> asTurnEnds = new AtomicReference<>();
        ActorRuntime.TurnExecutor turns = turn -> {
            turn.run();
            // The actor is ready before its start turn has ended, so that turn can still come by here.
            Runnable hook = seen.isEmpty() ? null : asTurnEnds.getAndSet(null);
            if (hook != null) hook.run();
        };
        try (ActorRuntime runtime = new ActorRuntime(
                IsolatePolicy.developer(), ActorRuntime.DispatcherConfig.defaults(), turns)) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, new AtomicReference<>()));
            ref.ready().get(10, TimeUnit.SECONDS);
            var requested = new CompletableFuture<OresFuture<ActorUpgrade.Result>>();
            asTurnEnds.set(() -> {
                Thread host = new Thread(() -> {
                    try {
                        requested.complete(ref.upgrade(toV2(seen).drain_deadline(Duration.ofSeconds(3))));
                    } catch (Throwable failure) {
                        requested.completeExceptionally(failure);
                    }
                });
                host.start();
                requested.handle((upgrade, failure) -> null).join();
            });
            ref.send("last");
            ActorUpgrade.Result result = requested.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            ref.send("next");
            await(() -> seen.size() == 2, "v2 turn");
            assertEquals(List.of("v1:last", "v2:next"), versionsOf(seen));
        }
    }

    /** Mail frozen behind a draining upgrade is not runnable, so it must not keep taking turns. */
    @Test
    void frozenMailDoesNotSpinTheActorWhileGenerationNDrains() throws Exception {
        List<Seen> seen = new CopyOnWriteArrayList<>();
        AtomicReference<OresFuture<String>> held = new AtomicReference<>();
        var turnCount = new java.util.concurrent.atomic.AtomicLong();
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                ActorRuntime.DispatcherConfig.defaults(), turn -> {
                    turnCount.incrementAndGet();
                    turn.run();
                })) {
            var ref = runtime.<String>spawnSharedTrusted(context -> new V1(seen, held));
            ref.send("hold");
            await(() -> held.get() != null, "parked");
            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(toV2(seen).drain_deadline(Duration.ofSeconds(20)));
            ref.send("queued");
            long before = turnCount.get();
            Thread.sleep(200);
            long idleTurns = turnCount.get() - before;
            held.get().completeFromRuntime("done");
            assertEquals(Outcome.COMMITTED, upgrade.get(10, TimeUnit.SECONDS).outcome());
            await(() -> versionsOf(seen).contains("v2:queued"), "frozen mail admitted on v2");
            assertTrue(idleTurns <= 4, "took " + idleTurns + " turns with nothing runnable");
        }
    }
}
