package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Each isolated source actor has a pool of its own, with one carrier, that ends with it. */
@Timeout(60)
final class IsolatedActorPoolsTest {
    private static final String CARRIERS = "ores.runtime.carriers";
    private static final ActorRuntime.DispatcherConfig ONE_EACH = new ActorRuntime.DispatcherConfig(1, 1, 8, 256);
    private String previousCarriers, previousLimit;

    @BeforeEach void save() {
        previousCarriers = System.getProperty(CARRIERS);
        previousLimit = System.getProperty(IsolatedActorPools.LIMIT_PROPERTY);
    }

    @AfterEach void restore() {
        set(CARRIERS, previousCarriers);
        set(IsolatedActorPools.LIMIT_PROPERTY, previousLimit);
    }

    private static void set(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    /** Runs its mail on the calling carrier and records which thread that was. */
    private static final class Code implements ActorRuntime.ActorCodeExecutor {
        private final SharedCodeImageStore.CodeImage image;
        final Map<ActorRuntime.ActorId, Set<Thread>> threads = new ConcurrentHashMap<>();
        private final List<Runnable> jobs = java.util.Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.CompletableFuture<List<?>> received = new java.util.concurrent.CompletableFuture<>();

        Code(SharedCodeImageStore.CodeImage image) { this.image = image; }

        /** Mail must be plain data, so it names the work by number. */
        long job(Runnable work) {
            synchronized (jobs) { jobs.add(work); return jobs.size() - 1; }
        }

        @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
        @Override public ActorRuntime.ActorOwnedGuestState initializeActor(
                String type, ActorRuntime.ActorContext<Object> context) {
            record(context);
            return context.self()::id;
        }
        @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState state,
                ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) throws Exception {
            record(context);
            if (mail.value() instanceof Long job) jobs.get(job.intValue()).run();
            if (mail.value() instanceof List<?> list) received.complete(list);
        }
        private void record(ActorRuntime.ActorContext<Object> context) {
            threads.computeIfAbsent(context.self().id(), ignored -> ConcurrentHashMap.newKeySet())
                    .add(Thread.currentThread());
        }
        Thread only(ActorRuntime.ActorRef<Object> actor) {
            Set<Thread> seen = threads.get(actor.id());
            assertEquals(1, seen.size(), "one carrier for the whole life of the actor");
            return seen.iterator().next();
        }
    }

    private static SharedCodeImageStore.CodeImage image(SharedCodeImageStore store) {
        return store.publish("isolated-pools.atto", Parser.parse("pub fnc main(): void { return; }"));
    }

    private interface Body { void run(ActorRuntime runtime, Code code) throws Exception; }

    private static void withRuntime(Body body) throws Exception {
        try (var images = new SharedCodeImageStore();
                var runtime = new ActorRuntime(IsolatePolicy.developer(), ONE_EACH)) {
            body.run(runtime, new Code(image(images)));
        }
    }

    private static void eventually(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() - deadline < 0, message);
            Thread.sleep(2);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    /** atto-spec chapter 27: with an isolated actor on either side, the receiver gets its own copy. */
    @ParameterizedTest @ValueSource(strings = {"PRIVATE to SHARED", "SHARED to PRIVATE", "PRIVATE to PRIVATE"})
    void mailIsCopiedWhenEitherSideIsIsolated(String kinds) throws Exception {
        String[] kind = kinds.split(" to ");
        withRuntime((runtime, code) -> {
            var from = runtime.spawnCodeActor(ActorRuntime.ActorKind.valueOf(kind[0]), code, "From");
            var to = runtime.spawnCodeActor(ActorRuntime.ActorKind.valueOf(kind[1]), code, "To");
            List<Object> inner = new ArrayList<>(List.of(1L));
            List<Object> sent = new ArrayList<>(List.of(inner, "text"));
            from.send(code.job(() -> {
                to.send(sent);
                inner.set(0, 2L);
                sent.add("later");
            }));
            List<?> received = code.received.get(20, TimeUnit.SECONDS);
            assertEquals(List.of(List.of(1L), "text"), received);
            assertNotSame(sent, received);
            assertNotSame(inner, received.getFirst());
        });
    }

    @ParameterizedTest @ValueSource(strings = {"auto", "java"})
    void blockedIsolatedActorsHoldUpNobodyElse(String carriers) throws Exception {
        System.setProperty(CARRIERS, carriers);
        withRuntime((runtime, code) -> {
            int count = 5;
            var entered = new CountDownLatch(count);
            var release = new CountDownLatch(1);
            List<ActorRuntime.ActorRef<Object>> isolated = new ArrayList<>();
            for (int i = 0; i < count; i++)
                isolated.add(runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own"));
            try {
                // One carrier in the private pool could enter only one of these.
                for (var actor : isolated) actor.send(code.job(() -> { entered.countDown(); await(release); }));
                await(entered);
                assertEquals(count, runtime.startedActorCarriers().privateCarriers());

                var sharedRan = new CountDownLatch(1);
                var shared = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, code, "Shared");
                shared.send(code.job(sharedRan::countDown));
                await(sharedRan);
                var hostRan = new CountDownLatch(1);
                var host = runtime.<Object>spawn(() -> (message, context) -> hostRan.countDown());
                host.send("go");
                await(hostRan);

                Set<Thread> used = ConcurrentHashMap.newKeySet();
                for (var actor : isolated) {
                    Thread thread = code.only(actor);
                    assertTrue(thread.getName().startsWith("own:Own-"), thread.getName());
                    assertTrue(used.add(thread), "two isolated actors shared a carrier");
                    assertEquals("own", runtime.placementFor(actor).orElseThrow().affinity());
                }
                assertTrue(used.add(code.only(shared)), "a shared actor ran on an isolated carrier");
                assertTrue(code.only(shared).getName().startsWith("ores-shared-actor-dispatcher-"));
            } finally {
                release.countDown();
            }
        });
    }

    @ParameterizedTest @ValueSource(strings = {"auto", "java"})
    void thePlaceAndTheThreadEndWithTheActor(String carriers) throws Exception {
        System.setProperty(CARRIERS, carriers);
        System.setProperty(IsolatedActorPools.LIMIT_PROPERTY, "2");
        withRuntime((runtime, code) -> {
            for (int round = 0; round < 50; round++) {
                var a = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own");
                var b = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own");
                var refused = assertThrows(IllegalStateException.class,
                        () -> runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own"));
                assertTrue(refused.getMessage().startsWith("E_SPAWN_QUOTA: isolated actor limit"));
                // Not isolated, so not counted.
                var shared = runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, code, "Shared");
                a.send("mail");
                a.stop(); b.stop(); shared.stop();
                // done comes after the place is free: the next round needs no wait.
                a.done().get(20, TimeUnit.SECONDS);
                b.done().get(20, TimeUnit.SECONDS);
                shared.done().get(20, TimeUnit.SECONDS);
            }
            eventually(() -> runtime.startedActorCarriers().privateCarriers() == 0, "carriers left behind");
            for (var seen : code.threads.values())
                for (Thread thread : seen)
                    if (thread.getName().startsWith("own:"))
                        eventually(() -> !thread.isAlive(), "thread left behind: " + thread.getName());
        });
    }

    @ParameterizedTest @ValueSource(strings = {"auto", "java"})
    void aFailedActorGivesItsPlaceBack(String carriers) throws Exception {
        System.setProperty(CARRIERS, carriers);
        System.setProperty(IsolatedActorPools.LIMIT_PROPERTY, "1");
        withRuntime((runtime, code) -> {
            for (int round = 0; round < 20; round++) {
                var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own");
                actor.send(code.job(() -> { throw new IllegalStateException("asked to fail"); }));
                assertThrows(Exception.class, () -> actor.done().get(20, TimeUnit.SECONDS));
            }
        });
    }

    @ParameterizedTest @ValueSource(strings = {"auto", "java"})
    void closingEndsTheThreadsOfLivingActors(String carriers) throws Exception {
        System.setProperty(CARRIERS, carriers);
        List<Thread> threads = new ArrayList<>();
        withRuntime((runtime, code) -> {
            for (int i = 0; i < 4; i++) {
                var ran = new CountDownLatch(1);
                var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own");
                actor.send(code.job(ran::countDown));
                await(ran);
                threads.add(code.only(actor));
            }
        });
        // close() waits for the carriers, so there is nothing to wait for here.
        for (Thread thread : threads) eventually(() -> !thread.isAlive(), thread.getName());
    }

    @Test void keyedActorsStayOnThePrivatePool() throws Exception {
        System.setProperty(IsolatedActorPools.LIMIT_PROPERTY, "0");
        withRuntime((runtime, code) -> {
            var ran = new CountDownLatch(1);
            var keyed = runtime.spawnKeyedCodeActor(ActorRuntime.ActorKind.PRIVATE, IsolatePolicy.developer(), code, "Keyed");
            keyed.send(code.job(ran::countDown));
            await(ran);
            assertTrue(code.only(keyed).getName().startsWith("ores-private-actor-dispatcher-"));
            assertThrows(IllegalStateException.class,
                    () -> runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own"));
        });
    }

    @Test void receiptsCountThePoolsAndFindThemDrained(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("receipt.json");
        var layout = new JavaPoolReceipt.Layout(1, 1, 1, file);
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (var images = new SharedCodeImageStore(); OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var runtime = vm.createActorRuntime(IsolatePolicy.developer(), layout.actorConfig(), ActorRuntime.TurnExecutor.direct());
                var code = new Code(image(images));
                for (int i = 0; i < 30; i++) {
                    var actor = runtime.spawnCodeActor(ActorRuntime.ActorKind.PRIVATE, code, "Own");
                    actor.send("mail");
                    actor.stop();
                    actor.done().get(20, TimeUnit.SECONDS);
                }
            }
            receipt.write(true);
        }
        String text = Files.readString(file);
        assertTrue(text.contains("\"isolated\":30"), text);
        assertTrue(text.contains("\"drained\":true"), text);
    }

    @Test void theLimitIsAPlainNumber() {
        assertEquals(64, IsolatedActorPools.configuredLimit(null, null));
        assertEquals(0, IsolatedActorPools.configuredLimit(null, "0"));
        assertEquals(1024, IsolatedActorPools.configuredLimit(null, "1024"));
        assertEquals(3, IsolatedActorPools.configuredLimit("3", "9"), "the flag wins");
        for (String bad : List.of("", "-1", "1025", "007", "two", " 4", "99999"))
            assertThrows(IllegalArgumentException.class, () -> IsolatedActorPools.configuredLimit(null, bad), bad);
    }
}
