package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ActorUpgrade.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * In-place hot upgrade of a compiled source actor (ActorUpgrade.source_checkpoint):
 * generation N checkpoints its own state on the actor's turn, generation N+1
 * restores it, and executor, code image and state are published together.
 */
@Timeout(30)
final class SourceActorHotUpgradeTest {
    private static final String SCHEMA = "a".repeat(64);
    private static final String ABI = "b".repeat(64);
    private static final String CONTROL = "c".repeat(64);

    private static final class Count implements ActorRuntime.ActorOwnedGuestState {
        final ActorRuntime.ActorId owner;
        long value;

        Count(ActorRuntime.ActorId owner, long value) {
            this.owner = owner;
            this.value = value;
        }

        @Override public ActorRuntime.ActorId ownerActorId() { return owner; }
    }

    /** Counter whose generations differ only in their per-message step. */
    private static final class Counter implements ActorRuntime.ActorCodeExecutor {
        final SharedCodeImageStore.CodeImage image;
        final String label;
        final long step;
        final List<String> log;
        String schema = SCHEMA;
        String abi = ABI;
        String control = CONTROL;
        boolean failRestore;
        int checkpointBytes = Long.BYTES;
        volatile CountDownLatch receiveEntered;
        volatile CountDownLatch releaseReceive;

        Counter(SharedCodeImageStore.CodeImage image, String label, long step, List<String> log) {
            this.image = image;
            this.label = label;
            this.step = step;
            this.log = log;
        }

        @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }

        @Override
        public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context) {
            log.add(label + ":init");
            return new Count(context.self().id(), 0);
        }

        @Override
        public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                                 ActorRuntime.ActorInboxMail<Object> mail,
                                 ActorRuntime.ActorContext<Object> context) throws Exception {
            CountDownLatch entered = receiveEntered;
            if (entered != null) {
                receiveEntered = null;
                entered.countDown();
                assertTrue(releaseReceive.await(5, TimeUnit.SECONDS));
            }
            assertSame(image, context.codeImage().orElseThrow(), "turn must see its own image");
            Count count = (Count) state;
            count.value += step;
            log.add(label + ":" + mail.value() + "=" + count.value);
        }

        @Override
        public ActorRuntime.SourceUpgradeIdentity upgradeIdentity(String type) {
            return new ActorRuntime.SourceUpgradeIdentity(
                    String.format("%064x", (long) label.hashCode() & 0xffffffffL),
                    schema, abi, control);
        }

        @Override
        public byte[] snapshotActorState(String type, ActorRuntime.ActorOwnedGuestState state,
                                         ActorRuntime.ActorContext<Object> context) {
            assertSame(image, context.codeImage().orElseThrow(), "snapshot runs under generation N");
            log.add(label + ":snapshot");
            return ByteBuffer.allocate(checkpointBytes).putLong(((Count) state).value).array();
        }

        @Override
        public ActorRuntime.ActorOwnedGuestState restoreActorState(
                String type, byte[] snapshot, ActorRuntime.ActorContext<Object> context) {
            assertSame(image, context.codeImage().orElseThrow(), "restore sees the candidate image");
            log.add(label + ":restore");
            if (failRestore) throw new IllegalStateException("restore refused");
            return new Count(context.self().id(), ByteBuffer.wrap(snapshot).getLong());
        }
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for " + what);
            Thread.sleep(2);
        }
    }

    private record Fixture(SharedCodeImageStore store, ActorRuntime runtime,
                           Counter v1, Counter v2, List<String> log) implements AutoCloseable {
        static Fixture create() {
            Ast.Program program = Parser.parse("pub routine main(): void { return; }");
            SharedCodeImageStore store = new SharedCodeImageStore();
            ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer());
            List<String> log = new CopyOnWriteArrayList<>();
            Counter v1 = new Counter(store.publish("app/counter-v1.atto", program), "v1", 1, log);
            Counter v2 = new Counter(store.publish("app/counter-v2.atto", program), "v2", 100, log);
            return new Fixture(store, runtime, v1, v2, log);
        }

        ActorRuntime.ActorRef<Object> spawn() throws Exception {
            ActorRuntime.ActorRef<Object> ref = runtime.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), v1, "Counter");
            ref.ready().get(5, TimeUnit.SECONDS);
            return ref;
        }

        @Override public void close() {
            runtime.close();
            store.close();
        }
    }

    @Test
    void stateSurvivesAndNewMailRunsOnTheCandidateUnderTheSameRef() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> ref = f.spawn();
            ref.send(1L);
            ref.send(2L);
            await(() -> f.log().contains("v1:2=2"), "generation N mail");

            ActorUpgrade.Result result =
                    ref.upgrade(ActorUpgrade.source_checkpoint(f.v2())).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.COMMITTED, result.outcome());
            assertFalse(result.heapMigrated());
            assertSame(f.v2().codeImage(), f.runtime().codeImageFor(ref).orElseThrow());

            ref.send(3L);
            await(() -> f.log().contains("v2:3=102"), "generation N+1 mail on restored state");
            assertTrue(ref.isAlive());
            assertEquals(List.of("v1:init", "v1:1=1", "v1:2=2", "v1:snapshot", "v2:restore",
                    "v2:3=102"), f.log(), "the candidate never runs its initializer");
        }
    }

    @Test
    void mailQueuedDuringTheDrainIsDeliveredInOrderToTheCandidate() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> ref = f.spawn();
            f.v1().receiveEntered = new CountDownLatch(1);
            f.v1().releaseReceive = new CountDownLatch(1);
            CountDownLatch entered = f.v1().receiveEntered;
            ref.send(1L);
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            OresFuture<ActorUpgrade.Result> upgrade = ref.upgrade(ActorUpgrade.source_checkpoint(f.v2()));
            ref.send(2L);
            ref.send(3L);
            f.v1().releaseReceive.countDown();

            assertEquals(Outcome.COMMITTED, upgrade.get(5, TimeUnit.SECONDS).outcome());
            await(() -> f.log().contains("v2:3=201"), "queued mail on N+1");
            assertEquals(List.of("v1:init", "v1:1=1", "v1:snapshot", "v2:restore",
                    "v2:2=101", "v2:3=201"), f.log());
        }
    }

    @Test
    void aFailedRestoreRollsBackToTheUntouchedGeneration() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> ref = f.spawn();
            ref.send(5L);
            await(() -> f.log().contains("v1:5=1"), "generation N mail");
            f.v2().failRestore = true;

            ActorUpgrade.Result result =
                    ref.upgrade(ActorUpgrade.source_checkpoint(f.v2())).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_MIGRATION_FAILED, result.outcome());
            assertEquals(IllegalStateException.class.getName(), result.failureType());
            assertSame(f.v1().codeImage(), f.runtime().codeImageFor(ref).orElseThrow());

            ref.send(6L);
            await(() -> f.log().contains("v1:6=2"), "admission resumes on generation N");
        }
    }

    @Test
    void anOversizedCheckpointRollsBack() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> ref = f.spawn();
            f.v1().checkpointBytes = ActorRuntime.MAX_SOURCE_CHECKPOINT_BYTES + 1;
            ActorUpgrade.Result result =
                    ref.upgrade(ActorUpgrade.source_checkpoint(f.v2())).get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.ROLLED_BACK_MIGRATION_FAILED, result.outcome());
            assertFalse(f.log().contains("v2:restore"));
            assertSame(f.v1().codeImage(), f.runtime().codeImageFor(ref).orElseThrow());
        }
    }

    @Test
    void aChangedSchemaAbiOrControlContractIsRefusedBeforeTheFreeze() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> ref = f.spawn();
            String[][] cases = {
                    {"state schema", "d".repeat(64), ABI, CONTROL},
                    {"DATA message ABI", SCHEMA, "d".repeat(64), CONTROL},
                    {"CONTROL contract", SCHEMA, ABI, "d".repeat(64)}};
            for (String[] c : cases) {
                f.v2().schema = c[1];
                f.v2().abi = c[2];
                f.v2().control = c[3];
                IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                        () -> ref.upgrade(ActorUpgrade.source_checkpoint(f.v2())));
                assertTrue(refused.getMessage().contains(c[0]), refused::getMessage);
            }
            assertFalse(f.log().contains("v1:snapshot"), "nothing was frozen or checkpointed");
            ref.send(1L);
            await(() -> f.log().contains("v1:1=1"), "admission was never frozen");
        }
    }

    @Test
    void planKindMustMatchTheActorKind() throws Exception {
        try (Fixture f = Fixture.create()) {
            ActorRuntime.ActorRef<Object> source = f.spawn();
            assertThrows(IllegalArgumentException.class, () -> source.upgrade(
                    ActorUpgrade.<Object>same_schema((previous, context) -> previous)));
            assertThrows(IllegalArgumentException.class,
                    () -> source.upgrade(ActorUpgrade.source_checkpoint(f.v1())),
                    "the installed executor is not a candidate");

            ActorRuntime.ActorRef<Object> host = f.runtime().<Object>spawnSharedTrusted(
                    context -> (message, turn) -> { });
            assertThrows(IllegalArgumentException.class,
                    () -> host.upgrade(ActorUpgrade.source_checkpoint(f.v2())));
        }
    }

    @Test
    void anExecutorWithoutDeclaredIdentityCannotBeUpgraded() throws Exception {
        Ast.Program program = Parser.parse("pub routine main(): void { return; }");
        try (SharedCodeImageStore store = new SharedCodeImageStore();
             ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer())) {
            SharedCodeImageStore.CodeImage image = store.publish("app/plain.atto", program);
            ActorRuntime.ActorCodeExecutor plain = new ActorRuntime.ActorCodeExecutor() {
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                        String type, ActorRuntime.ActorContext<Object> context) {
                    return new Count(context.self().id(), 0);
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) { }
            };
            ActorRuntime.ActorRef<Object> ref = runtime.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), plain, "Counter");
            ref.ready().get(5, TimeUnit.SECONDS);
            Counter candidate = new Counter(store.publish("app/next.atto", program), "next", 1,
                    new CopyOnWriteArrayList<>());
            assertThrows(UnsupportedOperationException.class,
                    () -> ref.upgrade(ActorUpgrade.source_checkpoint(candidate)));
        }
    }
}
