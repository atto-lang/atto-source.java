package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.KeyState;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.KeyStatus;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Moved;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Resume;
import dev.oreslang.runtime.AttoDurableKeyedActorsV1.Status;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Node;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Durable keyed .atto actors on a real SQLite file. Guests keep a running total,
 * so a message that was lost, repeated or reordered shows in what they compute.
 */
@Timeout(180)
class AttoDurableKeyedActorsGuestTest {
    /** Adds the message and sends the total. 0 crashes after changing the state; a negative number is slow. */
    static final String COUNTER = """
            define actor Counter as
              state { let int count = 0; }

              receive(ActorMail<int> mail): void {
                val int add = mail.value;
                let int i = 0 - add;
                loop {
                  if i <= 0 then break; fi
                  set i <- i - 1;
                }
                self.handle_state(critical-write |s| -> { set s.count <- s.count + add; });
                self.send(self.handle_state(critical-read |s| -> s.count) + Integer.div_trunc(0, add));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** The same actor with its field renamed, and the way there and back. */
    static final String RENAMED = COUNTER.replace("s.count", "s.total").replace("let int count = 0; }", """
            let int total = 0; }

              upgrade from (int count) as |old, s| -> { s.total = old.count; }
              downgrade to (int count) as |cur, s| -> { s.count = cur.total; }
            """);

    @TempDir Path folder;

    /** Where the store is; see {@link AttoTestStores}. */
    String where(String name) { return folder.resolve(name).toString(); }
    /** Another connection to the same tables. */
    java.sql.Connection connect() throws Exception { return java.sql.DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("actors.db")); }

    final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach void closeAll() throws Exception {
        for (int i = open.size() - 1; i >= 0; i--) open.get(i).close();
    }

    static Node link(List<Context> contexts, String name, String source) {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        contexts.add(context);
        context.eval(Source.newBuilder(OresLanguage.ID, source, "counter.atto").buildLiteral());
        context.enter();
        try {
            OresContext runtime = OresContext.get(null);
            return new Node(name, runtime.actors(), runtime.sourceActorExecutor("counter.atto"));
        } finally {
            context.leave();
        }
    }

    /** Fails or holds chosen calls of the real store. */
    static final class Faults implements DurableActorStore {
        final DurableActorStore real;
        volatile boolean failBeforeCommit, failAfterCommit, failAcknowledge, failRemoval;
        volatile CountDownLatch holdCommit;
        final CountDownLatch atCommit = new CountDownLatch(1);
        volatile Throwable lateCommit;

        Faults(DurableActorStore real) { this.real = real; }
        @Override public List<SavedStates> savedStates(String t, String w, String r) { return real.savedStates(t, w, r); }
        @Override public List<WaitingMessages> waitingMessages(String t, String w, String r) { return real.waitingMessages(t, w, r); }
        @Override public Backlog backlog(String t, String w, String r) { return real.backlog(t, w, r); }
        @Override public void describeState(String generation, String descriptor) { real.describeState(generation, descriptor); }
        @Override public String stateDescription(String generation) { return real.stateDescription(generation); }
        @Override public boolean exists(Address a) { return real.exists(a); }
        @Override public boolean bootstrap(Address a, Snapshot s) { return real.bootstrap(a, s); }
        @Override public Activation activate(Address a) { return real.activate(a); }
        @Override public boolean enqueue(Address a, Inbound m) { return real.enqueue(a, m); }
        @Override public void hibernate(Address a, long epoch) { real.hibernate(a, epoch); }
        @Override public ReceiptPass beginReceiptPass(long now, long acceptedUntil) {
            if (failRemoval) throw new IllegalStateException("no such table");
            return real.beginReceiptPass(now, acceptedUntil);
        }
        @Override public ReceiptPass forgetReceipts(String t, String w, String r, ReceiptPass pass, int limit) {
            if (failRemoval) throw new IllegalStateException("no such table");
            return real.forgetReceipts(t, w, r, pass, limit);
        }
        @Override public List<String> savedByOthers(String t, String w, String r, String generation, String after, int limit) {
            return real.savedByOthers(t, w, r, generation, after, limit);
        }
        @Override public void convert(Address a, long epoch, Snapshot next, String from) {
            if (failBeforeCommit) { failBeforeCommit = false; throw new IllegalStateException("disk full"); }
            real.convert(a, epoch, next, from);
        }
        @Override public long commitTurn(Turn turn) {
            if (failBeforeCommit) { failBeforeCommit = false; throw new IllegalStateException("disk full"); }
            CountDownLatch hold = holdCommit;
            if (hold != null) {
                atCommit.countDown();
                assertDoesNotThrow(() -> hold.await(60, TimeUnit.SECONDS));
            }
            long version;
            try {
                version = real.commitTurn(turn);
            } catch (RuntimeException refused) {
                lateCommit = refused;
                throw refused;
            }
            if (failAfterCommit) { failAfterCommit = false; throw new IllegalStateException("connection lost"); }
            return version;
        }
        @Override public boolean acknowledge(Address a, long epoch, String intent, String receipt) {
            if (failAcknowledge) { failAcknowledge = false; throw new IllegalStateException("connection lost"); }
            return real.acknowledge(a, epoch, intent, receipt);
        }
    }

    /** One host process's worth of owners: two nodes, a connection of its own and a table. */
    final class Host implements AutoCloseable {
        final List<Context> contexts = new ArrayList<>();
        final SharedDurableActorStore real;
        final Faults store;
        final ExecutorService storage = Executors.newFixedThreadPool(4, task -> new Thread(task, "storage"));
        final Map<String, List<String>> outputs = new ConcurrentHashMap<>();
        final List<Node> nodes;
        AttoDurableKeyedActorsV1 table;

        Host() throws Exception { this(COUNTER, 8); }

        Host(String source, int shards) throws Exception { this(source, shards, null); }

        /** @param newer a later version that may have saved some of the keys, or null */
        Host(String source, int shards, String newer) throws Exception { this(source, source, shards, newer); }

        Host(String source, String sourceOfB, int shards, String newer) throws Exception {
            real = AttoTestStores.open(where("actors.db"));
            store = new Faults(real);
            nodes = List.of(link(contexts, "a", source), link(contexts, "b", sourceOfB));
            table = new AttoDurableKeyedActorsV1(store, storage, "tenant", "test", "Counter",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), shards,
                    nodes, (key, id, value) -> {
                assertEquals("storage", Thread.currentThread().getName());
                outputs.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add(id + "=" + value);
            }, newer == null ? null : link(contexts, "newer", newer).executor());
            open.add(this);
        }

        /** The store without the faults, which are not for several processes. */
        Host shared(String process, java.time.Duration lease) throws Exception {
            return shared(process, lease, real);
        }

        Host shared(String process, java.time.Duration lease, SharedDurableActorStore sharedStore) throws Exception {
            table.close();
            table = new AttoDurableKeyedActorsV1(sharedStore, storage, "tenant", "test", "Counter", ActorRuntime.ActorKind.SHARED,
                    IsolatePolicy.developer(), table.shardCount(), nodes, (key, id, value) ->
                    outputs.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add(id + "=" + value))
                    .share(process, lease);
            return this;
        }
        int shards() throws RuntimeException { return table.shards().size(); }

        Status tell(String key, String id, Object message) throws Exception {
            return table.tell(key, id, message).get(60, TimeUnit.SECONDS);
        }
        KeyStatus status(String key) throws Exception { return table.keyStatus(key).get(60, TimeUnit.SECONDS); }
        Status resume(String key, Resume how) throws Exception { return table.resume(key, how).get(60, TimeUnit.SECONDS); }
        List<String> out(String key) { return List.copyOf(outputs.getOrDefault(key, List.of())); }
        void awaitOut(String key, String... expected) throws Exception {
            try {
                await(() -> out(key).size() >= expected.length);
            } finally {
                assertEquals(List.of(expected), out(key));
            }
        }
        KeyStatus awaitStopped(String key) throws Exception {
            await(() -> assertDoesNotThrow(() -> status(key)).state() == KeyState.STOPPED);
            return status(key);
        }
        String other(int shard) { return table.placement(shard).owner().equals("a") ? "b" : "a"; }

        @Override public void close() throws Exception {
            if (store.holdCommit != null) store.holdCommit.countDown();
            table.close();
            storage.shutdown();
            assertTrue(storage.awaitTermination(30, TimeUnit.SECONDS));
            AttoTestStores.close(real);
            for (Context context : contexts) context.close(true);
        }
    }

    static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(condition.getAsBoolean(), "timed out");
    }

    @Test void stateSurvivesARestartOfTheHost() throws Exception {
        try (Host h = new Host()) {
            for (int i = 1; i <= 3; i++) for (String key : List.of("x", "y")) assertEquals(Status.OK, h.tell(key, "m" + i, (long) i));
            h.awaitOut("x", "m1/0=1", "m2/0=3", "m3/0=6");
            h.awaitOut("y", "m1/0=1", "m2/0=3", "m3/0=6");
        }
        open.clear();
        Host h = new Host();
        assertEquals(new KeyStatus(KeyState.IDLE, ""), h.status("x"));
        assertEquals(Status.DUPLICATE, h.tell("x", "m3", 3L), "remembered across the restart");
        assertEquals(Status.OK, h.tell("x", "m4", 4L));
        h.awaitOut("x", "m4/0=10");
        var reused = assertThrows(java.util.concurrent.ExecutionException.class, () -> h.tell("x", "m3", 99L));
        assertInstanceOf(IllegalArgumentException.class, reused.getCause());
    }

    @Test void oldReceiptsAreRemoved() throws Exception {
        try (Host h = new Host()) { // for 7 days
            for (int i = 1; i <= 300; i++) h.tell("x", "m" + i, 1L);
            await(() -> h.out("x").size() == 300);
            h.tell("y", "m1", 1L);
            h.awaitOut("y", "m1/0=1");
            h.store.failAcknowledge = true;
            h.tell("y", "m2", 2L);
            h.awaitStopped("y");
            assertEquals(Status.DUPLICATE, h.tell("x", "m1", 1L));
        }
        open.clear();
        Host h = new Host();
        h.table.remember(java.time.Duration.ofMillis(1));
        for (int i = 0; i < 6; i++) {
            Thread.sleep(5);
            h.tell("z", "m" + i, 1L);
        }
        // Telling y would also deliver the output that waits. So this looks at the file.
        assertFalse(h.real.enqueue(new DurableActorStore.Address("tenant", "test", "Counter", "y"),
                new DurableActorStore.Inbound("m2", AttoDurableKeyedActorsV1.encode(2L))), "its output waits");
        assertEquals(Status.OK, h.tell("y", "m3", 3L));
        h.awaitOut("y", "m2/0=3", "m3/0=6");
        for (int i = 6; i < 12; i++) {
            Thread.sleep(5);
            h.tell("z", "m" + i, 1L);
        }
        assertEquals(Status.OK, h.tell("y", "m2", 2L), "this ID is new again");
        for (int i : new int[] {1, 256, 257, 300}) assertEquals(Status.OK, h.tell("x", "m" + i, 1L));
        h.awaitOut("x", "m1/0=301", "m256/0=302", "m257/0=303", "m300/0=304");
        h.awaitOut("y", "m2/0=3", "m3/0=6", "m2/0=8");
    }

    @Test void theReportShowsWhatWaitsAndWhatStopped() throws Exception {
        Host h = new Host();
        h.table.remember(java.time.Duration.ofMillis(1));
        for (String key : List.of("a", "b", "c")) {
            h.tell(key, "m1", 1L);
            h.awaitOut(key, "m1/0=1");
        }
        await(() -> h.table.report(1).join().waitingOutputs() == 0);
        h.store.failBeforeCommit = true;
        h.tell("b", "m2", 2L);
        h.awaitStopped("b");
        h.tell("b", "m3", 3L);
        h.store.failAcknowledge = true;
        h.tell("c", "m2", 2L);
        h.awaitStopped("c");
        h.store.failRemoval = true;
        h.tell("a", "m2", 2L);
        h.awaitOut("a", "m1/0=1", "m2/0=3");
        await(() -> h.table.report(1).join().waitingOutputs() == 1);

        AttoDurableReportV1 all = h.table.report(9).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of("b", "c"), Set.copyOf(all.stoppedKeys().stream().map(AttoDurableReportV1.StoppedKey::key).toList()));
        for (var one : all.stoppedKeys()) {
            assertEquals(h.table.shardOf(one.key()), one.shard());
            assertEquals(h.table.keyStatus(one.key()).get(30, TimeUnit.SECONDS).reason(), one.reason());
        }
        assertEquals(1, h.table.report(1).get(30, TimeUnit.SECONDS).stoppedKeys().size());
        assertEquals(List.of(1L, 2L, 2L, 1L), List.of(all.active(), all.stopped(), all.waitingMessages(), all.waitingOutputs()));
        assertEquals("no such table", all.removalProblem());
        // 7 accepted, 6 run and one of them in vain, 5 delivered and one of them in vain
        assertEquals(List.of(7L + 6 + 5, 2L), List.of(all.saves().count(), all.saves().failed()));
        assertTrue(all.saves().nanos() > 0);

        h.store.failRemoval = false;
        h.tell("a", "m3", 3L);
        h.awaitOut("a", "m1/0=1", "m2/0=3", "m3/0=6");
        assertEquals("", h.table.report(0).get(30, TimeUnit.SECONDS).removalProblem(), "the next one worked");
        h.table.resume("b", Resume.RETRY).get(30, TimeUnit.SECONDS);
        h.table.resume("c", Resume.RETRY).get(30, TimeUnit.SECONDS);
        await(() -> h.table.report(1).join() instanceof AttoDurableReportV1 r && r.stopped() + r.waitingMessages() + r.waitingOutputs() == 0);
    }

    @Test void theReportIsOpenMetrics() throws Exception {
        var saves = new AttoDurableReportV1.Saves(1, 1_500_000_002L, List.of(0L, 2L, 3L, 3L, 3L, 4L, 4L, 4L));
        assertEquals(java.nio.file.Files.readString(Path.of(getClass().getResource("/durable-general-actors/report.txt").toURI())),
                new AttoDurableReportV1("Order", 8, 3, 2, List.of(new AttoDurableReportV1.StoppedKey("private", 1, "v1", "why")),
                        Map.of("v2", new AttoDurableKeyedActorsV1.NodeStats(7, 1, 5), "v\"1\\", new AttoDurableKeyedActorsV1.NodeStats(40, 1, 0)), 6, 1, saves, "disk full").openMetrics());
    }

    @Test void keysThatWereIdleForLongestAreDropped() throws Exception {
        Host h = new Host();
        h.table.keepIdle(2);
        List<String> keys = new ArrayList<>();
        for (int i = 0; keys.size() < 6; i++) if (h.table.shardOf("i" + i) == 0) keys.add("i" + i);
        for (long round = 1; round <= 3; round++)
            for (String key : keys) {
                h.tell(key, "m" + round, round);
                h.awaitOut(key, java.util.stream.LongStream.rangeClosed(1, round)
                        .mapToObj(n -> "m" + n + "/0=" + (n * (n + 1) / 2)).toArray(String[]::new));
            }
        await(() -> keys.stream().filter(key -> active(h, key)).toList().equals(keys.subList(4, 6)));
        h.tell(keys.get(4), "m4", 1L);
        h.awaitOut(keys.get(4), "m1/0=1", "m2/0=3", "m3/0=6", "m4/0=7");
        h.tell(keys.get(0), "m4", 1L);
        h.awaitOut(keys.get(0), "m1/0=1", "m2/0=3", "m3/0=6", "m4/0=7");
        await(() -> keys.stream().filter(key -> active(h, key)).toList().equals(List.of(keys.get(0), keys.get(4))));
    }

    /** Processes that start together all find a new file. Connections lock each other out in the same way. */
    @Test void aNewFileIsOpenedTogether() throws Exception {
        for (int round = 0; round < 40; round++) {
            Path file = folder.resolve("new-" + round + ".db");
            var ready = new java.util.concurrent.CyclicBarrier(6);
            try (var owners = java.util.concurrent.Executors.newFixedThreadPool(6)) {
                var opened = java.util.stream.IntStream.range(0, 6).mapToObj(i -> owners.submit(() -> {
                    ready.await();
                    SqliteDurableActorStore.open(file).close();
                    return null;
                })).toList();
                for (var one : opened) one.get(60, TimeUnit.SECONDS);
            }
        }
    }

    @Test void savesThatWaitShareATransaction() throws Exception {
        Path file = folder.resolve("together.db");
        try (SqliteDurableActorStore store = SqliteDurableActorStore.open(file);
                var other = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file); var sql = other.createStatement()) {
            List<String> keys = java.util.stream.IntStream.range(0, 20).mapToObj(i -> "k" + i).toList();
            for (String key : keys) store.bootstrap(new DurableActorStore.Address("t", "f", "r", key), new DurableActorStore.Snapshot(0, 0, "s", 0, new byte[0]));
            assertTrue(tell(store, "k7", "m0", "a"));

            // While another process writes, the first save waits for it and the rest wait for the first.
            sql.execute("BEGIN IMMEDIATE");
            List<CompletableFuture<Boolean>> told = tellTogether(store, keys, key -> key.equals("k7") ? "m0" : "m1");
            sql.execute("COMMIT");
            var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> told.get(7).get(60, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, refused.getCause(), "the same ID with other contents");
            for (int i = 0; i < 20; i++) if (i != 7) assertTrue(told.get(i).get(60, TimeUnit.SECONDS), "k" + i);
            for (int i = 0; i < 20; i++) assertFalse(tell(store, "k" + i, i == 7 ? "m0" : "m1", i == 7 ? "a" : "b"), "k" + i);

            // A failure that ends the transaction fails all that are in it, and none of them is saved.
            sql.execute("CREATE TRIGGER ends BEFORE INSERT ON durable_inbox WHEN NEW.node='k9' BEGIN SELECT RAISE(ROLLBACK,'disk full'); END");
            sql.execute("BEGIN IMMEDIATE");
            List<CompletableFuture<Boolean>> lost = tellTogether(store, keys, key -> "m2");
            sql.execute("COMMIT");
            assertTrue(lost.get(0).get(60, TimeUnit.SECONDS), "it was alone");
            for (var one : lost.subList(1, 20)) {
                var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> one.get(60, TimeUnit.SECONDS));
                assertTrue(String.valueOf(failure.getCause().getCause()).contains("disk full"), "" + failure.getCause().getCause());
            }
            sql.execute("DROP TRIGGER ends");
            assertFalse(tell(store, "k0", "m2", "b"));
            for (String key : keys.subList(1, 20)) assertTrue(tell(store, key, "m2", "b"), key);
        }
    }

    /** The first is alone in its transaction, and the others wait until it ends. */
    private static List<CompletableFuture<Boolean>> tellTogether(SqliteDurableActorStore store, List<String> keys,
            java.util.function.UnaryOperator<String> id) throws Exception {
        List<CompletableFuture<Boolean>> told = new ArrayList<>();
        for (String key : keys) {
            var one = new CompletableFuture<Boolean>();
            Thread thread = new Thread(() -> {
                try { one.complete(tell(store, key, id.apply(key), "b")); } catch (RuntimeException failure) { one.completeExceptionally(failure); }
            });
            thread.start();
            told.add(one);
            if (told.size() == 1) Thread.sleep(200);
            else await(() -> thread.getState() == Thread.State.WAITING);
        }
        return told;
    }

    private static boolean tell(SqliteDurableActorStore store, String key, String id, String text) {
        return store.enqueue(new DurableActorStore.Address("t", "f", "r", key),
                new DurableActorStore.Inbound(id, text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static boolean active(Host h, String key) {
        return h.table.keyStatus(key).join().state() == AttoDurableKeyedActorsV1.KeyState.ACTIVE;
    }

    private static void until(BooleanSupplier done, Host... hosts) throws Exception {
        for (long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60); !done.getAsBoolean(); Thread.sleep(1)) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            for (Host host : hosts) host.table.shareShards().get(60, TimeUnit.SECONDS);
        }
    }

    @Test void transferAfterGuestExecutionFencesTheFirstCommitAttempt() throws Exception {
        var lease = java.time.Duration.ofMinutes(2);
        Host old = new Host(COUNTER, 1);
        Host next = new Host(COUNTER, 1).shared("next", lease);
        var denied = new java.util.concurrent.CompletableFuture<String>();
        var owner = new java.util.concurrent.atomic.AtomicReference<String>();

        // Use the existing guest, scheduler and stores. Interpose only to move
        // the shard at the exact boundary between a completed receive and its save.
        var api = SharedDurableActorStore.class;
        var boundary = (SharedDurableActorStore) java.lang.reflect.Proxy.newProxyInstance(
                api.getClassLoader(), new Class<?>[] {api}, (self, method, args) -> {
                    // The scheduler appends a unique incarnation to the display name.
                    if (method.getName().equals("activate") && args.length == 2)
                        owner.set(((SharedDurableActorStore.ShardClaim) args[1]).process());
                    boolean move = method.getName().equals("commitTurn")
                            && args[0] instanceof DurableActorStore.Turn turn
                            && turn.consumedDeliveryId().equals("m2");
                    try {
                        if (move) {
                            next.real.leave("tenant", "test", "Counter", java.util.Objects.requireNonNull(owner.get()));
                            // Claim the shard without opening the key. The actor epoch still matches.
                            var claims = next.real.share("tenant", "test", "Counter", "handoff", 1, lease, List.of());
                            if (claims.claims().size() != 1) throw new IllegalStateException("transfer failed");
                        }
                        var result = method.invoke(old.real, args);
                        if (move) denied.completeExceptionally(new AssertionError("old owner saved m2"));
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException invoked) {
                        var cause = invoked.getCause();
                        if (move && cause instanceof IllegalStateException
                                && cause.getMessage().contains("no longer owns")) denied.complete(cause.getMessage());
                        else if (move) denied.completeExceptionally(cause);
                        throw cause;
                    } catch (Throwable failure) {
                        if (move) denied.completeExceptionally(failure);
                        throw failure;
                    }
                });
        old.shared("old", lease, boundary);
        assertEquals(1, old.table.shareShards().get(60, TimeUnit.SECONDS).size());
        old.tell("k", "m1", 5L);
        old.awaitOut("k", "m1/0=5");
        old.tell("k", "m2", 6L);
        denied.get(60, TimeUnit.SECONDS);
        var address = new DurableActorStore.Address("tenant", "test", "Counter", "k");
        assertEquals(List.of("m2"), next.real.unread(address).stream().map(DurableActorStore.Inbound::deliveryId).toList());
        next.real.leave("tenant", "test", "Counter", "handoff");
        until(() -> next.out("k").size() >= 1, next);
        next.tell("k", "m3", 8L);
        next.awaitOut("k", "m2/0=11", "m3/0=19");
        assertEquals(List.of("m1/0=5"), old.out("k"));
        assertTrue(next.real.unread(address).isEmpty());
    }

    @Test void processesShareTheShards() throws Exception {
        var lease = java.time.Duration.ofMillis(600);
        List<String> keys = java.util.stream.IntStream.range(0, 16).mapToObj(i -> "k" + i).toList();
        Host a = new Host(COUNTER, 9).shared("a", lease), b = new Host(COUNTER, 9).shared("b", lease);
        assertEquals(9, a.table.shareShards().get(60, TimeUnit.SECONDS).size());
        assertEquals(List.of(), b.table.shareShards().get(60, TimeUnit.SECONDS));
        // b accepts messages for shards of a, between those that a accepts.
        for (String key : keys) {
            a.tell(key, "m1", 1L);
            b.tell(key, "m2", 2L);
            a.tell(key, "m3", 3L);
        }
        until(() -> keys.stream().allMatch(key -> a.out(key).size() == 3), a);
        for (String key : keys) assertEquals(List.of("m1/0=1", "m2/0=3", "m3/0=6"), a.out(key));

        until(() -> a.shards() == 5 && b.shards() == 4 || a.shards() == 4 && b.shards() == 5, a, b);
        Host other = new Host(COUNTER, 8).shared("c", lease);
        var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> other.table.shareShards().get(60, TimeUnit.SECONDS));
        assertTrue(refused.getCause().getMessage().contains("into 9 shards, not 8"), refused.toString());
        other.close();
        open.remove(other);

        // a stands still, and its lease ends. b gets all, and a can save nothing more for the keys that b went on with.
        for (String key : keys) b.tell(key, "m4", 4L);
        until(() -> b.shards() == 9 && keys.stream().allMatch(key -> b.out(key).contains("m4/0=10")), b);
        for (String key : keys) a.tell(key, "m5", 5L);
        until(() -> keys.stream().allMatch(key -> b.out(key).contains("m5/0=15")), b);
        for (String key : keys) {
            assertEquals(List.of("m4/0=10", "m5/0=15"), b.out(key));
        }

        // It comes back, and ends. b does not wait for its lease.
        until(() -> a.shards() >= 4 && b.shards() <= 5, a, b);
        for (String key : keys) a.tell(key, "m6", 6L);
        a.close();
        open.remove(a);
        until(() -> b.shards() == 9 && keys.stream().allMatch(key -> a.out(key).contains("m6/0=21") || b.out(key).contains("m6/0=21")), b);
    }

    @Test void anActorThatHoldsAReferenceCannotBeStored() throws Exception {
        var refused = assertThrows(IllegalArgumentException.class,
                () -> new Host(AttoActorMigrationBlockTest.LOGS_TO + "\npub routine main(): void { return; }\n", 8));
        assertEquals("actor Counter cannot be saved: field 'log' holds an ActorRef", refused.getMessage());
        // It starts as Link.Nobody, which could be stored, but that is not what it will hold.
        var inEnum = assertThrows(IllegalArgumentException.class,
                () -> new Host(AttoActorMigrationBlockTest.LINKS_TO + "\npub routine main(): void { return; }\n", 8));
        assertEquals("actor Counter cannot be saved: field 'link' holds an ActorRef", inEnum.getMessage());
    }

    @Test void messagesSentTogetherToANewKeyKeepTheirOrder() throws Exception {
        Host h = new Host();
        List<CompletableFuture<Status>> accepted = new ArrayList<>();
        for (long i = 1; i <= 200; i++) accepted.add(h.table.tell("new", "m" + i, i));
        for (var one : accepted) assertEquals(Status.OK, one.get(60, TimeUnit.SECONDS));
        h.awaitOut("new", LongStream.rangeClosed(1, 200).mapToObj(i -> "m" + i + "/0=" + i * (i + 1) / 2).toArray(String[]::new));
    }

    @Test void aMoveFinishesTheRunningMessageAndTheRestRunOnTheNewOwner() throws Exception {
        Host h = new Host();
        int shard = h.table.shardOf("k");
        String target = h.other(shard);
        h.store.holdCommit = new CountDownLatch(1);
        h.tell("k", "m1", 1L);
        assertTrue(h.store.atCommit.await(60, TimeUnit.SECONDS));
        // The lane is busy committing m1, so these wait behind it.
        var second = h.table.tell("k", "m2", 2L);
        var move = h.table.move(shard, target, 1);
        var third = h.table.tell("k", "m3", 3L);
        h.store.holdCommit.countDown();
        assertEquals(new Moved(Status.OK, 2), move.get(60, TimeUnit.SECONDS));
        assertEquals(Status.OK, second.get(60, TimeUnit.SECONDS));
        assertEquals(Status.OK, third.get(60, TimeUnit.SECONDS));
        h.awaitOut("k", "m1/0=1", "m2/0=3", "m3/0=6");
        assertEquals(new AttoKeyedActorShardsV1.Placement(shard, target, 2, false), h.table.placement(shard));
        assertEquals(Status.STALE_EPOCH, h.table.move(shard, target, 1).get(60, TimeUnit.SECONDS).status());
    }

    @Test void aTakeoverRunsTheUnfinishedMessageAgainOnTheNewOwner() throws Exception {
        Host h = new Host();
        int shard = h.table.shardOf("k");
        h.tell("k", "m1", 5L);
        h.awaitOut("k", "m1/0=5");
        h.tell("k", "slow", -20_000_000_000L); // far longer than this test
        h.tell("k", "m3", 7L);
        var move = h.table.move(shard, h.other(shard), 1);
        assertEquals(Status.BUSY, h.table.move(shard, h.other(shard), 1).get(60, TimeUnit.SECONDS).status());
        assertFalse(move.isDone(), "waits for the running message");
        assertEquals(new Moved(Status.OK, 2), h.table.takeOver(shard, h.other(shard), 1).get(60, TimeUnit.SECONDS));
        assertEquals(new Moved(Status.SUPERSEDED, 2), move.get(60, TimeUnit.SECONDS));
        assertEquals(KeyState.ACTIVE, h.status("k").state());
        assertEquals(List.of("m1/0=5"), h.out("k"), "the slow message did not finish, and m3 may not overtake it");
        // Drop it on the third owner instead of waiting.
        assertEquals(Status.OK, h.table.takeOver(shard, h.other(shard), 2).get(60, TimeUnit.SECONDS).status());
    }

    @Test void aMessageForAnIdleKeyDuringAMoveRunsOnTheNewOwner() throws Exception {
        Host h = new Host(COUNTER, 1);
        h.tell("idle", "m1", 1L);
        h.awaitOut("idle", "m1/0=1");
        h.tell("k", "slow", -20_000_000_000L); // far longer than this test
        var move = h.table.move(0, "b", 1);
        assertEquals(Status.OK, h.tell("idle", "m2", 2L));
        assertEquals(Status.OK, h.tell("new", "m1", 5L));
        assertFalse(move.isDone(), "waits for the running message");
        assertEquals(new Moved(Status.OK, 2), h.table.takeOver(0, "b", 1).get(60, TimeUnit.SECONDS));
        h.awaitOut("idle", "m1/0=1", "m2/0=3");
        h.awaitOut("new", "m1/0=5");
    }

    @Test void aReplacedHostCannotCommitOrPublish() throws Exception {
        Host old = new Host();
        old.tell("k", "m1", 1L);
        old.awaitOut("k", "m1/0=1");
        old.store.holdCommit = new CountDownLatch(1);
        old.tell("k", "m2", 2L); // stuck just before its commit

        Host next = new Host(); // another connection to the same file, as another process would have
        assertEquals(Status.OK, next.tell("k", "m3", 3L));
        next.awaitOut("k", "m2/0=3", "m3/0=6");

        old.store.holdCommit.countDown();
        KeyStatus stopped = old.awaitStopped("k");
        assertTrue(stopped.reason().contains("no longer owns k"), stopped.reason());
        assertNotNull(old.store.lateCommit);
        assertEquals(List.of("m1/0=1"), old.out("k"));
        next.tell("k", "m4", 4L);
        next.awaitOut("k", "m2/0=3", "m3/0=6", "m4/0=10");
    }

    @Test void aCrashingMessageStopsTheKeyAndCanBeRetriedOrDropped() throws Exception {
        Host h = new Host();
        h.tell("k", "m1", 1L);
        h.tell("k", "bad", 0L);
        assertEquals(KeyState.STOPPED, h.awaitStopped("k").state());
        assertEquals(Status.OK, h.tell("k", "m3", 3L), "a stopped key still accepts");
        assertEquals(Status.OK, h.resume("k", Resume.RETRY));
        h.awaitStopped("k"); // it crashes again
        assertEquals(List.of("m1/0=1"), h.out("k"), "nothing of the failed message leaves, and nothing overtakes it");
        assertEquals(Status.OK, h.resume("k", Resume.DISCARD));
        h.awaitOut("k", "m1/0=1", "m3/0=4");
    }

    @Test void aStorageFailureStopsTheKeyWithoutLosingOrRepeatingTheMessage() throws Exception {
        Host h = new Host();
        h.store.failBeforeCommit = true;
        h.tell("k", "m1", 1L);
        assertTrue(h.awaitStopped("k").reason().contains("disk full"));
        assertEquals(List.of(), h.out("k"), "unsaved output does not leave");
        h.resume("k", Resume.RETRY);
        h.awaitOut("k", "m1/0=1");

        h.store.failAfterCommit = true; // saved, but the table does not know
        h.tell("k", "m2", 2L);
        h.awaitStopped("k");
        h.resume("k", Resume.RETRY);
        h.awaitOut("k", "m1/0=1", "m2/0=3");

        h.store.failAcknowledge = true; // sent, but not recorded as sent
        h.tell("k", "m3", 3L);
        h.awaitStopped("k");
        h.resume("k", Resume.RETRY);
        h.awaitOut("k", "m1/0=1", "m2/0=3", "m3/0=6", "m3/0=6");
        h.tell("k", "m4", 4L);
        h.awaitOut("k", "m1/0=1", "m2/0=3", "m3/0=6", "m3/0=6", "m4/0=10");
    }

    /** State behind declared effects is saved like any other, and either form can read it back. */
    @Test void stateBehindDeclaredEffectsIsSavedAndReadBack() throws Exception {
        String using = COUNTER.replace("mail): void {", "mail): void using state.read, state.write {");
        assertNotEquals(COUNTER, using);
        long total = 0;
        for (String source : List.of(using, using, COUNTER, using)) {
            try (Host h = new Host(source, 8)) {
                for (long add = 1; add <= 3; add++) {
                    String id = "m" + total + "-" + add;
                    assertEquals(Status.OK, h.tell("k", id, add));
                    total += add;
                }
                await(() -> h.out("k").size() == 3);
                assertTrue(h.out("k").getLast().endsWith("=" + total), h.out("k") + " should end at " + total);
            }
            open.clear();
        }
    }

    @Test void stateOfAnotherSchemaIsRefused() throws Exception {
        try (Host h = new Host()) {
            h.tell("k", "m1", 1L);
            h.awaitOut("k", "m1/0=1");
        }
        open.clear();
        try (Host h = new Host(COUNTER.replace("count", "total"), 8)) {
            assertEquals(Status.OK, h.tell("k", "m2", 2L));
            String reason = h.awaitStopped("k").reason();
            assertTrue(reason.contains("another state schema") && reason.contains("removed field count"), reason);
        }
        open.clear();
        Host h = new Host();
        h.resume("k", Resume.RETRY);
        h.awaitOut("k", "m2/0=3");
    }

    // State saved by another version of the code.

    static String version(String name) throws Exception {
        try (var in = AttoDurableKeyedActorsGuestTest.class.getResourceAsStream("/atto-actor-migration/" + name + ".atto")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** Sends the messages, named after their position in the key's life, and checks the last output. */
    private void run(String source, String newer, String key, int first, long last, long... messages) throws Exception {
        try (Host h = new Host(source, 8, newer)) {
            for (int i = 0; i < messages.length; i++) h.tell(key, "m" + (first + i), messages[i]);
            await(() -> h.out(key).size() == messages.length || assertDoesNotThrow(() -> h.status(key)).state() == KeyState.STOPPED);
            assertEquals("m" + (first + messages.length - 1) + "/0=" + last,
                    h.out(key).isEmpty() ? h.status(key).reason() : h.out(key).getLast());
        }
        open.clear();
    }

    @Test void anUpgradeBlockConvertsSavedStateAndADowngradeBlockGoesBack() throws Exception {
        String v1 = version("v1"), v2 = version("v2");
        run(v1, null, "k", 1, 10027, 4, 6);     // total 10, count 2, scratch 7
        run(v1, null, "quiet", 1, 1017, 1);
        run(v2, null, "k", 3, 12035, 2);        // sum 12, count 3, average 10 / 2
        run(v2, null, "k", 4, 13045, 1);        // saved as the new version's: not converted again
        run(v1, null, "quiet", 2, 3027, 2);     // v2 never ran this key, so nothing changed for it
        try (Host h = new Host(v1, 8)) {
            h.tell("k", "m5", 1L);
            assertTrue(h.awaitStopped("k").reason().contains("another state schema"), h.status("k").reason());
        }
        open.clear();
        run(v1, v2, "quiet", 3, 6037, 3);
        try (Host h = new Host(v1, 8, v2)) {    // scratch 5 comes from the downgrade block
            h.resume("k", Resume.RETRY);
            h.awaitOut("k", "m5/0=14055");
        }
        open.clear();
        run(v1, null, "k", 6, 15065, 1);        // it is v1's own state again
    }

    @Test void aFailedConversionStopsTheKeyAndChangesNothing() throws Exception {
        String v1 = version("v1"), v2 = version("v2"), v3 = version("v3-one-way");
        run(v1, null, "k", 1, 13017, 13);
        try (Host h = new Host(v3, 8)) {        // its block divides by total - 13
            h.tell("k", "m2", 1L);
            String reason = h.awaitStopped("k").reason();
            assertTrue(reason.contains("saved state cannot be used") && reason.contains("DIVISION_BY_ZERO"), reason);
            h.resume("k", Resume.RETRY);
            h.awaitStopped("k");
            h.resume("k", Resume.DISCARD);      // drops m2; the state stays v1's
            h.tell("k", "m3", 2L);
            assertEquals(reason, h.awaitStopped("k").reason());
        }
        open.clear();
        try (Host h = new Host(v2, 8)) {
            h.resume("k", Resume.RETRY);
            h.awaitOut("k", "m3/0=15033");      // average 13 / 1
        }
        open.clear();
    }

    @Test void aVersionWithoutAWayFromTheSavedStateSaysWhy() throws Exception {
        String v1 = version("v1"), v2 = version("v2"), v3 = version("v3-one-way"), v5 = version("v5-on-start");
        run(v1, null, "k", 1, 4017, 4);
        run(v2, null, "k", 2, 6024, 2);
        try (Host h = new Host(v3, 8)) {
            h.tell("k", "m3", 1L);
            String reason = h.awaitStopped("k").reason();
            assertTrue(reason.contains("removed field average"), reason);
        }
        open.clear();
        // v5 can read v2's state. Its on_start would set origin to 100, but this actor started long ago.
        try (Host h = new Host(v5, 8)) {
            h.resume("k", Resume.RETRY);
            h.awaitOut("k", "m3/0=7026");       // origin is minus the average, -4
        }
        open.clear();
    }

    /** Adds up in an enum's payload. */
    private static final String LEVEL = """
            define enum Level { Low, High { by: int } }
            define actor Counter as
              state { let Level level = Level.Low; }

              receive(ActorMail<int> mail): void {
                val int add = mail.value;
                val before = self.handle_state(critical-read |s| -> s.level);
                val sum = add + (match before over on Level.Low -> 0, on Level.High { by } -> by end);
                val next = Level.High { by: sum };
                self.handle_state(critical-write |s| -> { s.level = next; });
                self.send(sum);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** LEVEL with a case more, in an enum with a name of its own. */
    private static final String MOOD = LEVEL
            .replace("define actor", "define enum Mood { Calm, Loud { by: int }, Silent }\ndefine actor")
            .replace("state { let Level level = Level.Low; }", """
                    state { let Mood mood = Mood.Calm; }
                      upgrade from (Level level) as |old, s| -> {
                        s.mood = match old.level over on Level.Low -> Mood.Calm, on Level.High { by } -> Mood.Loud { by: by + 100 } end;
                      }
                      downgrade to (Level level) as |s, old| -> {
                        old.level = match s.mood over on Mood.Calm -> Level.Low, on Mood.Loud { by } -> Level.High { by: by - 100 }, on Mood.Silent -> Level.Low end;
                      }
                    """)
            .replace("s.level", "s.mood")
            .replace("on Level.Low -> 0, on Level.High { by } -> by end", "on Mood.Calm -> 0, on Mood.Loud { by } -> by, on Mood.Silent -> 0 end")
            .replace("val next = Level.High", "val next = Mood.Loud");

    @Test void anEnumInTheStateIsConverted() throws Exception {
        try (Host h = new Host(LEVEL, 8)) {
            for (String key : List.of("x", "y")) {
                h.tell(key, "m1", 5L);
                h.awaitOut(key, "m1/0=5");
            }
        }
        open.clear();
        // The same enum beside a new field.
        String more = LEVEL.replace("= Level.Low;", "= Level.Low; let int extra = 1;");
        var states = check(more, null);
        assertTrue(states.ok(), states.toString());
        assertTrue(states.states().getFirst().descriptor().contains("|0:level:Level#"), states.toString());
        try (Host h = new Host(more, 8)) {
            h.tell("x", "m2", 6L);
            h.awaitOut("x", "m2/0=11");
        }
        open.clear();
        // Another enum, converted by a block, and back by the newer version's block.
        try (Host h = new Host(MOOD, 8)) {
            h.tell("y", "m2", 6L);
            h.awaitOut("y", "m2/0=111");
        }
        open.clear();
        assertFalse(check(LEVEL, null).ok());
        assertEquals(1, check(LEVEL, MOOD).states().stream().filter(saved -> saved.problem() != null).count()); // x has `extra`
        try (Host h = new Host(LEVEL, 8, MOOD)) {
            h.tell("y", "m3", 1L);
            h.awaitOut("y", "m3/0=12");
        }
        open.clear();
    }

    @Test void anEnumWhoseCasesChangedIsAnotherType() throws Exception {
        try (Host h = new Host(LEVEL, 8)) {
            h.tell("x", "m1", 5L);
            h.awaitOut("x", "m1/0=5");
        }
        open.clear();
        for (String changed : List.of(
                LEVEL.replace("{ Low, High { by: int } }", "{ Low, High { by: int }, Top }").replace("-> by end", "-> by, on Level.Top -> 0 end"),
                LEVEL.replace("{ Low, High { by: int } }", "{ High { by: int }, Low }"))) {
            String problem = check(changed, null).states().getFirst().problem();
            assertTrue(problem != null && problem.contains("field level retyped Level#"), problem);
            try (Host h = new Host(changed, 8)) {
                h.tell("x", "m2", 1L);
                assertTrue(h.awaitStopped("x").reason().contains("field level retyped Level#"), h.status("x").toString());
            }
            open.clear();
        }
        try (Host h = new Host(LEVEL, 8)) {
            h.resume("x", Resume.RETRY);
            h.awaitOut("x", "m2/0=6");
        }
        open.clear();
    }

    /** Actors saved before the table kept descriptions, and a damaged description. */
    @Test void anEnumWithoutItsDescriptionIsNotConverted() throws Exception {
        try (Host h = new Host(LEVEL, 8)) {
            h.tell("x", "m1", 5L);
            h.awaitOut("x", "m1/0=5");
        }
        open.clear();
        sql("DELETE FROM durable_state_schemas");
        var same = check(LEVEL, null);
        assertTrue(same.ok(), same.toString());
        try (Host h = new Host(LEVEL, 8)) {
            h.tell("x", "m2", 6L);
            h.awaitOut("x", "m2/0=11");
        }
        open.clear();
        sql("DELETE FROM durable_state_schemas");
        String more = LEVEL.replace("= Level.Low;", "= Level.Low; let int extra = 1;");
        var states = check(more, null).states();
        assertEquals(1, states.size());
        assertTrue(states.getFirst().problem().contains("field level is an enum"), states.toString());
        try (Host h = new Host(more, 8)) {
            h.tell("x", "m3", 1L);
            assertTrue(h.awaitStopped("x").reason().contains("field level is an enum"), h.status("x").toString());
        }
        open.clear();
        try (Host h = new Host(LEVEL, 8)) {
            h.awaitOut("x");
            assertEquals(Status.OK, h.tell("x", "m4", 2L));
            h.awaitOut("x", "m3/0=12", "m4/0=14");
        }
        open.clear();
        assertTrue(check(more, null).ok()); // the version that saved it has run again
        sql("UPDATE durable_state_schemas SET descriptor=replace(descriptor, 'Low', 'low') || 'x'");
        assertTrue(check(more, null).states().getFirst().problem().contains("description of the saved state is damaged"));
        assertTrue(check(LEVEL, null).ok(), "it needs no description");
    }

    /** The stored bytes do not show that the cases moved, so nothing may be read as another case. */
    @Test void anEnumWithMovedCasesAndNoDescriptionKeepsItsState() throws Exception {
        try (Host h = new Host(LEVEL, 8)) {
            h.tell("x", "m1", 5L);
            h.awaitOut("x", "m1/0=5");
        }
        open.clear();
        sql("DELETE FROM durable_state_schemas");
        String before = storedState();
        String moved = LEVEL.replace("{ Low, High { by: int } }", "{ High { by: int }, Low }");
        assertTrue(check(moved, null).states().getFirst().problem().contains("field level is an enum"));
        try (Host h = new Host(moved, 8)) {
            h.tell("x", "m2", 1L);
            assertTrue(h.awaitStopped("x").reason().contains("field level is an enum"), h.status("x").toString());
        }
        open.clear();
        assertEquals(before, storedState());
        try (Host h = new Host(LEVEL, 8)) {
            h.resume("x", Resume.RETRY);
            h.awaitOut("x", "m2/0=6");
        }
        open.clear();
    }

    String storedState() throws Exception {
        try (var db = connect();
                var row = db.createStatement().executeQuery(
                        "SELECT code_generation || '/' || state_version || '/' || hex(state) FROM durable_actors")) {
            assertTrue(row.next());
            return row.getString(1);
        }
    }

    /** Chapter 22 of the spec: the declaration says that the runtime stores the actor. */
    static final String DURABLE = COUNTER.replace("define actor", "define durable actor");

    @Test void aDurableActorIsSaved() throws Exception {
        run(DURABLE, null, "k", 1, 3, 1, 2);
        run(DURABLE, null, "k", 3, 6, 3);
        // The word adds no state, so an actor may gain or lose it between versions.
        run(COUNTER, null, "k", 4, 10, 4);
        run(DURABLE.replace("durable actor", "serial durable actor"), null, "k", 5, 15, 5);
        run(DURABLE.replace("durable actor", "durable serial actor"), null, "k", 6, 21, 6);
    }

    /** Its messages are stored all the same. .NET stores the same bytes for it. */
    @Test void aDurableActorMayHaveNoFields() throws Exception {
        String echo = """
                define durable actor Counter as
                  state { }

                  receive(ActorMail<int> mail): void { self.send(mail.value); return; }
                end
                pub routine main(): void { return; }
                """;
        try (Host h = new Host(echo, 8)) {
            h.tell("x", "m1", 5L);
            h.awaitOut("x", "m1/0=5");
        }
        open.clear();
        assertTrue(storedState().endsWith("/1/4154544F4153303100000000"), storedState());
        try (Host h = new Host(echo, 8)) {
            h.tell("x", "m1", 5L);
            h.tell("x", "m2", 6L);
            h.awaitOut("x", "m2/0=6");
        }
        open.clear();
    }

    @Test void aDurableActorDoesNotRunInMemoryOnly() throws Exception {
        List<Context> contexts = new ArrayList<>();
        try {
            Node durable = link(contexts, "a", DURABLE), plain = link(contexts, "b", COUNTER);
            for (ActorRuntime.ActorKind kind : List.of(ActorRuntime.ActorKind.SHARED, ActorRuntime.ActorKind.PRIVATE)) {
                var refused = assertThrows(IllegalArgumentException.class, () -> durable.actors().spawnCodeActor(
                        kind, IsolatePolicy.developer(), durable.executor(), "Counter"));
                assertTrue(refused.getMessage().startsWith("E_PERSISTENCE_IO: actor Counter is durable"), refused.getMessage());
            }
            var live = plain.actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), plain.executor(), "Counter");
            var refused = assertThrows(Exception.class, () -> live.upgrade(ActorUpgrade.source_checkpoint(durable.executor()))
                    .get(60, TimeUnit.SECONDS));
            assertTrue(refused.toString().contains("E_PERSISTENCE_IO: the new version of Counter is durable"), refused.toString());
        } finally {
            contexts.forEach(Context::close);
        }
        String spawns = DURABLE.replace("  return;\n}\n", "  val c = spawn Counter();\n  return;\n}\n");
        assertNotEquals(DURABLE, spawns);
        refused(spawns, "E_PERSISTENCE_IO: spawn has no storage for the durable actor 'Counter'");
    }

    @Test void whatADurableActorMayNotDeclare() {
        String state = "state { let int count = 0; }";
        refused(DURABLE.replace("durable actor", "persistent durable actor"), "E_ACTOR_PERSISTENCE_MODIFIER");
        refused(DURABLE.replace("durable actor", "durable persistent actor"), "E_ACTOR_PERSISTENCE_MODIFIER");
        refused(DURABLE.replace("durable actor", "durable durable actor"), "E_ACTOR_PERSISTENCE_MODIFIER");
        refused(DURABLE.replace("durable actor", "persistent actor"), "persistent actors");
        refused("define durable class Cart as\nend\n", "E_ACTOR_PERSISTENCE_MODIFIER");
        refused(DURABLE.replace("durable actor", "durable http actor"), "a durable actor cannot have a transport");
        refused(DURABLE.replace(state, ""), "a durable actor needs a state block");
        refused(DURABLE.replace(state, state + "\n" + state), "duplicate sealed actor state container");
        refused(DURABLE.replace(state, "state { let int count = 0; let Option<Counter> other = None; }"), "E_NON_PERSISTABLE_STATE");
        for (String hook : List.of("load_state", "save_state"))
            refused(DURABLE.replace(state, state + "\n  susp fnc " + hook + "(int snapshot): int { return snapshot; }"),
                    "E_DURABLE_HOOK_OVERRIDE");
    }

    private static void refused(String source, String reason) {
        var problem = assertThrows(IllegalArgumentException.class, () -> dev.oreslang.types.TypeChecker.check(
                dev.oreslang.parser.Parser.parse(source)));
        assertTrue(problem.getMessage().contains(reason), problem.getMessage());
    }

    void sql(String statement) throws Exception {
        try (var db = connect()) {
            assertTrue(db.createStatement().executeUpdate(statement) > 0);
        }
    }

    @Test void newFieldsStartFromTheirLiteralsWithoutABlock() throws Exception {
        String more = COUNTER.replace("let int count = 0; }", "let String label = \"b\"; let int count = 0; let bool armed = true; }")
                .replace("s.count) +", "if s.armed then (if s.label eq \"b\" then s.count else 0 - 1 fi) else 0 - 1 fi) +");
        run(COUNTER, null, "k", 1, 3, 1, 2);
        run(more, null, "k", 3, 6, 3);
        run(more, null, "k", 4, 10, 4);
    }

    @Test void aStorageFailureDuringTheConversionIsNotHalfDone() throws Exception {
        run(COUNTER, null, "k", 1, 3, 1, 2);
        try (Host h = new Host(RENAMED, 8)) {
            h.store.failBeforeCommit = true;
            h.tell("k", "m3", 3L);
            assertTrue(h.awaitStopped("k").reason().contains("disk full"));
        }
        open.clear();
        try (Host h = new Host(COUNTER, 8)) {   // the earlier version can still continue it
            h.resume("k", Resume.RETRY);
            h.awaitOut("k", "m3/0=6");
        }
        open.clear();
        try (Host h = new Host(RENAMED, 8)) {
            h.store.failAfterCommit = true;     // saved and converted, but the table does not know
            h.tell("k", "m4", 4L);
            h.awaitStopped("k");
            h.resume("k", Resume.RETRY);
            h.awaitOut("k", "m4/0=10");
            h.tell("k", "m5", 5L);
            h.awaitOut("k", "m4/0=10", "m5/0=15");
        }
        open.clear();
    }

    @Test void aStoredMessageOfAnotherTypeIsNotGivenToTheActor() throws Exception {
        try (Host h = new Host()) {
            h.store.failBeforeCommit = true;
            h.tell("k", "m1", 1L);
            h.awaitStopped("k");
        }
        open.clear();
        String text = COUNTER.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value", "if mail.value eq \"x\" then 1 else 2 fi");
        Host h = new Host(text, 8);
        h.resume("k", Resume.RETRY);
        String reason = h.awaitStopped("k").reason();
        assertTrue(reason.contains("message m1 is not of a type"), reason);
        assertThrows(IllegalArgumentException.class, () -> h.tell("k", "m2", 2L));
        h.resume("k", Resume.DISCARD);
        h.tell("k", "m2", "x");
        h.awaitOut("k", "m2/0=1");
    }

    private AttoDurableKeyedActorsV1.UpgradeCheck check(String source, String newer) throws Exception {
        List<Context> contexts = new ArrayList<>();
        SharedDurableActorStore store = AttoTestStores.open(where("actors.db"));
        try {
            return AttoDurableKeyedActorsV1.check(store, "tenant", "test", "Counter", link(contexts, "new", source).executor(),
                    newer == null ? null : link(contexts, "newer", newer).executor());
        } finally {
            AttoTestStores.close(store);
            for (Context context : contexts) context.close(true);
        }
    }

    @Test void aVersionIsCheckedAgainstStorageBeforeItRuns() throws Exception {
        assertTrue(check(COUNTER, null).ok());  // nothing stored
        String text = COUNTER.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value", "if mail.value eq \"x\" then 1 else 2 fi");
        try (Host h = new Host()) {
            for (String key : List.of("a", "b", "c")) {
                h.tell(key, "m1", 1L);
                h.awaitOut(key, "m1/0=1");
            }
            h.tell("c", "m2", 0L);              // crashes, and stays stored with the one after it
            h.awaitStopped("c");
            h.tell("c", "m3", 3L);

            // The old version is still running while the new ones are checked.
            var good = check(RENAMED, null);
            assertTrue(good.ok(), good.toString());
            assertEquals(3, good.states().getFirst().actors());
            assertTrue(good.states().getFirst().descriptor().contains(":count:int:"), good.toString());
            assertEquals(List.of(new AttoDurableKeyedActorsV1.WaitingType("int", 2, null)), good.messages());

            var noWay = check(COUNTER.replace("count", "total"), null);
            assertFalse(noWay.ok());
            assertTrue(noWay.states().getFirst().problem().contains("removed field count"), noWay.toString());

            var unsavable = check(AttoActorMigrationBlockTest.LOGS_TO + "\npub routine main(): void { return; }\n", null);
            assertEquals("actor Counter cannot be saved: field 'log' holds an ActorRef", unsavable.states().getFirst().problem());

            var otherMail = check(text, null);
            assertNull(otherMail.states().getFirst().problem());
            assertEquals(List.of(new AttoDurableKeyedActorsV1.WaitingType("int", 2, "not received by this version")), otherMail.messages());
            assertFalse(otherMail.ok());

            h.tell("a", "m2", 2L);
            h.awaitOut("a", "m1/0=1", "m2/0=3"); // the check took nothing over
        }
        open.clear();
        run(RENAMED, null, "b", 2, 3, 2);
        var back = check(COUNTER, null);
        assertEquals(2, back.states().size());
        assertEquals(List.of(1L), back.states().stream().filter(s -> s.problem() != null)
                .map(AttoDurableKeyedActorsV1.SavedVersion::actors).toList());
        assertTrue(check(COUNTER, RENAMED).ok());
    }

    private static Moved move(Host h, int shard, String to) throws Exception {
        return h.table.move(shard, to, h.table.placement(shard).epoch()).get(60, TimeUnit.SECONDS);
    }

    @Test void aVersionIsTriedOnOneShardAndTakenBack() throws Exception {
        String v1 = version("v1"), v2 = version("v2");
        try (Host h = new Host(v1, v2, 8, null)) {
            for (int shard = 0; shard < 8; shard++) assertEquals("a", h.table.placement(shard).owner());
            int tried = h.table.shardOf("k");
            String quiet = LongStream.range(0, 1000).mapToObj(i -> "q" + i).filter(q -> h.table.shardOf(q) == tried).findFirst().orElseThrow();
            String other = LongStream.range(0, 1000).mapToObj(i -> "o" + i).filter(o -> h.table.shardOf(o) != tried).findFirst().orElseThrow();
            for (String key : List.of("k", quiet, other)) {
                h.tell(key, "m1", 4L);
                h.awaitOut(key, "m1/0=4017");
            }
            assertEquals(new Moved(Status.OK, 2), move(h, tried, "b"));
            h.tell("k", "m2", 2L);
            h.tell(other, "m2", 2L);
            h.awaitOut("k", "m1/0=4017", "m2/0=6024");      // v2: the average of the state before is 4
            h.awaitOut(other, "m1/0=4017", "m2/0=6027");    // v1: scratch is 7
            String fresh = LongStream.range(0, 1000).mapToObj(i -> "n" + i).filter(n -> h.table.shardOf(n) == tried).findFirst().orElseThrow();
            h.tell(fresh, "m1", 1L);                        // starts as v2's
            await(() -> h.out(fresh).size() == 1);

            assertEquals(new Moved(Status.OK, 3), move(h, tried, "a"));
            h.tell("k", "m3", 1L);
            h.tell(quiet, "m2", 1L);
            h.tell(fresh, "m2", 1L);
            h.awaitOut("k", "m1/0=4017", "m2/0=6024", "m3/0=7035");  // v2's downgrade block sets scratch to 5
            h.awaitOut(quiet, "m1/0=4017", "m2/0=5027");             // never ran on v2
            await(() -> h.out(fresh).size() == 2);
            assertEquals("m2/0=2025", h.out(fresh).getLast());
        }
        open.clear();
        run(v1, null, "k", 4, 8045, 1);         // all of it is v1's again
    }

    /** The next process starts with the stable version, and has the candidate only later. */
    @Test void aTrialThatWasCutShortStopsOnlyWhatItSaved() throws Exception {
        String v1 = version("v1"), v2 = version("v2");
        List<String> keys = LongStream.range(0, 12).mapToObj(i -> "k" + i).toList();
        Set<String> saved = new java.util.TreeSet<>();
        try (Host h = new Host(v1, v2, 4, null)) {
            for (String key : keys) h.tell(key, "m1", 4L);
            for (String key : keys) h.awaitOut(key, "m1/0=4017");
            for (int shard = 0; shard < 2; shard++) move(h, shard, "b");
            for (String key : keys) {
                h.tell(key, "m2", 2L);
                if (h.table.shardOf(key) < 2) saved.add(key);
            }
            for (String key : keys) await(() -> h.out(key).size() == 2);
            assertTrue(!saved.isEmpty() && saved.size() < keys.size(), "keys on both");
        }
        open.clear();
        try (Host h = new Host(v1, 4)) {
            for (String key : keys) assertEquals(Status.OK, h.tell(key, "m3", 1L), "accepted");
            for (String key : keys)
                if (saved.contains(key)) h.awaitStopped(key);
                else await(() -> h.out(key).size() == 1);
            AttoDurableReportV1 report = h.table.report(99).get(60, TimeUnit.SECONDS);
            assertEquals(saved, new java.util.TreeSet<>(report.stoppedKeys().stream().map(AttoDurableReportV1.StoppedKey::key).toList()));
            assertEquals(saved.size(), report.waitingMessages(), "their messages wait");
        }
        open.clear();
        Host h = new Host(v1, 4, v2);
        for (String key : saved) {
            h.resume(key, Resume.RETRY);
            h.awaitOut(key, "m3/0=7035"); // from the state of v2, through its downgrade block
        }
    }

    @Test void versionsThatCannotGoBothWaysAreNotMixed() throws Exception {
        String v1 = version("v1"), v3 = version("v3-one-way");
        String oneWay = assertThrows(IllegalArgumentException.class, () -> new Host(v1, v3, 8, null)).getMessage();
        assertTrue(oneWay.contains("from node b to a") && oneWay.contains("state schema"), oneWay);
        String text = COUNTER.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value", "if mail.value eq \"x\" then 1 else 2 fi");
        String mail = assertThrows(IllegalArgumentException.class, () -> new Host(COUNTER, text, 8, null)).getMessage();
        assertTrue(mail.contains("message ABI"), mail);
    }

    /** v1 cannot go to v3-one-way and back. That does not matter when nothing ran on v1 here. */
    @Test void aNewTableCanStartOnAVersionThatItsOwnCannotComeBackFrom() throws Exception {
        String v1 = version("v1"), v3 = version("v3-one-way");
        run(v1, null, "old", 1, 4017, 4);
        try (Host h = new Host(v1, 8)) {
            Node c = link(h.contexts, "c", v3), d = link(h.contexts, "d", v3);
            assertThrows(IllegalArgumentException.class, () -> h.table.addNode(c));
            assertThrows(IllegalArgumentException.class, () -> h.table.startOn(List.of(c, link(h.contexts, "a", v3))));
            assertThrows(IllegalArgumentException.class, () -> h.table.startOn(List.of(c, link(h.contexts, "e", v1))));
            String text = COUNTER.replace("ActorMail<int>", "ActorMail<String>").replace("mail.value", "if mail.value eq \"x\" then 1 else 2 fi");
            assertEquals("the version receives other messages", assertThrows(IllegalArgumentException.class,
                    () -> h.table.startOn(List.of(link(h.contexts, "e", text)))).getMessage());
            assertEquals(Set.of("a", "b"), h.table.nodes());
            assertTrue(h.table.startOn(List.of(c, d)));
            for (int shard = 0; shard < 8; shard++) assertEquals(shard % 2 == 0 ? "c" : "d", h.table.placement(shard).owner());
            h.tell("old", "m2", 1L);
            await(() -> h.out("old").size() == 1);
            assertEquals(1, h.table.stats("c").converted() + h.table.stats("d").converted());
            assertEquals(REMOVED, remove(h, "a"));
            assertEquals(REMOVED, remove(h, "b"));
            assertFalse(h.table.startOn(List.of(link(h.contexts, "e", v3))), "it is in use");
        }
        open.clear();
    }

    private static AttoDurableKeyedActorsV1.Removed remove(Host h, String node) throws Exception {
        return h.table.removeNode(node).get(60, TimeUnit.SECONDS);
    }
    private static final AttoDurableKeyedActorsV1.Removed REMOVED = new AttoDurableKeyedActorsV1.Removed(Status.OK, "");

    @Test void aRunningTableGetsANewVersionAndForgetsTheOldOne() throws Exception {
        try (Host h = new Host(version("v1"), 8)) {
            h.tell("k", "m1", 4L);
            h.awaitOut("k", "m1/0=4017");
            h.table.addNode(link(h.contexts, "c", version("v2")));
            assertThrows(IllegalArgumentException.class, () -> h.table.addNode(link(h.contexts, "c", version("v2"))));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> h.table.addNode(link(h.contexts, "d", version("v3-one-way"))))
                    .getMessage().contains("state schema"));
            assertEquals(java.util.Set.of("a", "b", "c"), h.table.nodes());
            assertEquals("it owns shards or is starting an actor", remove(h, "a").reason());
            for (int shard = 0; shard < 8; shard++) assertEquals(Status.OK, move(h, shard, "c").status());
            assertEquals(REMOVED, remove(h, "a"));
            assertEquals(REMOVED, remove(h, "b"));
            assertEquals(new AttoDurableKeyedActorsV1.Removed(Status.BUSY, "it owns shards or is starting an actor"), remove(h, "c"));
            assertThrows(IllegalArgumentException.class, () -> h.table.move(0, "a", 2));
            assertThrows(IllegalArgumentException.class, () -> h.table.removeNode("a"));
            h.contexts.getFirst().close(true);      // its code is gone
            h.tell("k", "m2", 2L);
            h.awaitOut("k", "m1/0=4017", "m2/0=6024");
            h.tell("new", "m1", 1L);
            await(() -> h.out("new").size() == 1);
        }
        open.clear();
    }

    @Test void aNodeThatWillGetAShardStays() throws Exception {
        Host h = new Host(COUNTER, 8);
        h.table.addNode(link(h.contexts, "c", RENAMED));
        int shard = h.table.shardOf("k");
        h.tell("k", "slow", -20_000_000_000L);
        await(() -> assertDoesNotThrow(() -> h.status("k")).state() == KeyState.ACTIVE);
        var waiting = h.table.move(shard, "c", 1);
        await(() -> h.table.placement(shard).moving());
        assertEquals("it owns shards or is starting an actor", remove(h, "c").reason());
        assertFalse(waiting.isDone());
        assertEquals(new Moved(Status.OK, 2), h.table.takeOver(shard, h.table.placement(shard).owner(), 1).get(60, TimeUnit.SECONDS));
        assertEquals(REMOVED, remove(h, "c"));
    }

    @Test void aVersionStaysWhileSavedActorsNeedItsDowngradeBlock() throws Exception {
        try (Host h = new Host(version("v1"), 8)) {
            h.tell("k", "m1", 4L);
            h.awaitOut("k", "m1/0=4017");
            Node c = link(h.contexts, "c", version("v2"));
            h.table.addNode(c);
            h.table.addNode(new Node("d", c.actors(), c.executor()));
            h.table.addNode(link(h.contexts, "e", version("v2")));
            int shard = h.table.shardOf("k");
            move(h, shard, "c");
            h.tell("k", "m2", 2L);
            h.awaitOut("k", "m1/0=4017", "m2/0=6024");
            move(h, shard, "a");
            assertEquals(REMOVED, remove(h, "c"));  // d and e have the same version
            assertEquals(REMOVED, remove(h, "d"));
            h.contexts.get(2).close(true);
            assertEquals("1 saved actors still need its downgrade block", remove(h, "e").reason());
            assertEquals(java.util.Set.of("a", "b", "e"), h.table.nodes());
            assertEquals(1, h.table.convertIdle(null, 10).get(60, TimeUnit.SECONDS).converted());
            assertEquals(REMOVED, remove(h, "e"));
            h.tell("k", "m3", 1L);
            h.awaitOut("k", "m1/0=4017", "m2/0=6024", "m3/0=7035");
        }
        open.clear();
    }

    /** Moves, first starts and removals at the same moment: no shard belongs to a node that is gone, and no message is lost. */
    @Test void removingANodeWhileItIsInUseIsSafe() throws Exception {
        try (Host h = new Host(COUNTER, 8)) {
            Node c = link(h.contexts, "c", RENAMED);
            int[] removed = new int[3];
            int rounds = 300;
            for (int round = 0; round < rounds; round++) {
                int order = round % 3;
                String key = "n" + round;
                int shard = h.table.shardOf(key);
                h.table.addNode(c);
                if (order == 0) assertEquals(Status.OK, move(h, shard, "c").status());
                CompletableFuture<Status> told = h.table.tell(key, "m1", 1L);
                CompletableFuture<Moved> moved;
                CompletableFuture<AttoDurableKeyedActorsV1.Removed> gone;
                if (order == 2) {
                    gone = h.table.removeNode("c");
                    moved = moveOrRefuse(h, shard, "c");
                } else {    // 0: the key's first start may still run on c. 1: the move to c is under way.
                    moved = moveOrRefuse(h, shard, order == 0 ? "a" : "c");
                    gone = h.table.removeNode("c");
                }
                boolean left = gone.get(60, TimeUnit.SECONDS).status() == Status.OK;
                if (left) removed[order]++;
                boolean adopted = moved.handle((m, refused) -> refused == null && m.status() == Status.OK).get(60, TimeUnit.SECONDS);
                if (order != 0) assertFalse(left && adopted);
                assertEquals(!left, h.table.nodes().contains("c"));
                assertTrue(h.table.nodes().contains(h.table.placement(shard).owner()));
                assertEquals(Status.OK, told.get(60, TimeUnit.SECONDS));
                await(() -> h.out(key).size() == 1);
                if (left) continue;
                assertEquals(Status.OK, move(h, shard, "a").status());
                while (remove(h, "c").status() == Status.BUSY) h.table.convertIdle(null, 10).get(60, TimeUnit.SECONDS);
            }
            System.out.println("ATTO_DURABLE_REMOVALS " + java.util.Arrays.toString(removed) + " at once of " + rounds / 3);
        }
        open.clear();
    }

    private static CompletableFuture<Moved> moveOrRefuse(Host h, int shard, String to) {
        try {
            return h.table.move(shard, to, h.table.placement(shard).epoch());
        } catch (IllegalArgumentException alreadyGone) {
            return CompletableFuture.failedFuture(alreadyGone);
        }
    }

    private static AttoDurableCanaryV1.Policy policy(long minSaved, java.util.function.BooleanSupplier healthy) {
        return new AttoDurableCanaryV1.Policy(List.of(1000, 5000, 10_000), minSaved, 10, 0, healthy);
    }

    static long shardsOn(Host h, String node) {
        return java.util.stream.IntStream.range(0, 8).filter(s -> h.table.placement(s).owner().equals(node)).count();
    }

    /** One key for each of the 8 shards. */
    private static List<String> aKeyPerShard(Host h) {
        List<String> keys = new ArrayList<>();
        for (int shard = 0; shard < 8; shard++) {
            int wanted = shard;
            keys.add(LongStream.range(0, 10_000).mapToObj(i -> "k" + i).filter(k -> h.table.shardOf(k) == wanted).findFirst().orElseThrow());
        }
        return keys;
    }

    private static void awaitRolledBack(AttoDurableCanaryV1 canary, long now) throws Exception {
        await(() -> canary.tick(now).phase() == AttoDurableCanaryV1.Phase.ROLLED_BACK);
    }

    @Test void aGoodVersionIsRolledOutInSteps() throws Exception {
        try (Host h = new Host(version("v1"), version("v2"), 8, null)) {
            List<String> keys = aKeyPerShard(h);
            for (String key : keys) h.tell(key, "m1", 4L);
            await(() -> h.outputs.size() == 8);
            h.store.failBeforeCommit = true;
            h.tell(keys.get(1), "m2", 2L);
            h.awaitStopped(keys.get(1));
            var canary = new AttoDurableCanaryV1(h.table, List.of("b"), policy(1, null), 100);
            assertThrows(IllegalArgumentException.class, () -> new AttoDurableCanaryV1(h.table, List.of("a"), policy(1, null), 100));
            long[] shards = {1, 4, 8};
            for (int step = 0; step < 3; step++) {
                long on = shards[step], now = 101 + step;
                await(() -> shardsOn(h, "b") == on);
                var waiting = canary.tick(now);
                assertEquals(new AttoDurableCanaryV1.Report(AttoDurableCanaryV1.Phase.RUNNING, step, (int) on, 0, 0, "", false), waiting);
                h.tell(keys.get(step == 0 ? 0 : step == 1 ? 3 : 7), "s" + step, 2L);   // only a shard of this step has it
                await(() -> h.table.stats("b").saved() == canary.savedInTotal() && canary.savedInTotal() == waiting.step() + 1);
                canary.tick(now);
            }
            assertEquals(List.of("m1/0=4017"), h.out(keys.get(1)), "what stopped on the old version waits for the end");
            assertEquals(AttoDurableCanaryV1.Phase.PROMOTED, canary.tick(104).phase());
            h.awaitOut(keys.get(1), "m1/0=4017", "m2/0=6024");
            assertEquals(AttoDurableCanaryV1.Phase.PROMOTED, canary.cancel().phase());
            assertEquals(8, shardsOn(h, "b"));
            h.awaitOut(keys.get(7), "m1/0=4017", "s2/0=6024");
            assertEquals(new AttoDurableKeyedActorsV1.NodeStats(4, 0, 4), h.table.stats("b"));
        }
        open.clear();
    }

    @Test void aVersionThatCrashesIsTakenBackAndItsMessagesRunOnTheOldOne() throws Exception {
        String crashesOn7 = COUNTER.replace("Integer.div_trunc(0, add)", "Integer.div_trunc(0, add - 7)");
        Host h = new Host(COUNTER, crashesOn7, 8, null);
        List<String> keys = aKeyPerShard(h);
        h.tell(keys.get(5), "poison", 0L);      // stopped by the old version: not the new one's fault, and not retried
        h.awaitStopped(keys.get(5));
        var canary = new AttoDurableCanaryV1(h.table, List.of("b"), policy(1000, null), 1);
        await(() -> shardsOn(h, "b") == 1);
        for (String key : keys) h.tell(key, "m1", 1L);
        h.awaitOut(keys.get(0), "m1/0=1");
        assertEquals(AttoDurableCanaryV1.Phase.RUNNING, canary.tick(2).phase());
        h.tell(keys.get(0), "m2", 7L);
        h.awaitStopped(keys.get(0));
        h.tell(keys.get(0), "m3", 1L);
        var report = canary.tick(3);
        assertEquals("1 failures", report.reason());
        awaitRolledBack(canary, 4);
        assertEquals(8, shardsOn(h, "a"));
        h.awaitOut(keys.get(0), "m1/0=1", "m2/0=8", "m3/0=9");
        assertEquals(KeyState.STOPPED, h.status(keys.get(5)).state());
        assertEquals(1, h.table.stats("a").stopped());
    }

    @Test void aVersionThatHangsOrShowsNoHealthIsTakenBack() throws Exception {
        String hangsOn7 = COUNTER.replace("let int i = 0 - add;", "let int i = if add eq 7 then 20000000000 else 0 - add fi;");
        Host h = new Host(COUNTER, hangsOn7, 8, null);
        List<String> keys = aKeyPerShard(h);
        var hangs = new AttoDurableCanaryV1(h.table, List.of("b"), policy(2, null), 1);
        await(() -> shardsOn(h, "b") == 1);
        h.tell(keys.get(0), "m1", 7L);
        assertEquals(AttoDurableCanaryV1.Phase.RUNNING, hangs.tick(10).phase());
        assertEquals("step 0 took too long", hangs.tick(11).reason());
        awaitRolledBack(hangs, 12);
        h.awaitOut(keys.get(0), "m1/0=7");

        var unhealthy = new AttoDurableCanaryV1(h.table, List.of("b"), policy(1, () -> { throw new IllegalStateException("no answer"); }), 1);
        assertEquals("1 failures", unhealthy.tick(2).reason());
        awaitRolledBack(unhealthy, 3);

        // The old version is busy, so the shard never gets to the new one.
        h.tell(keys.get(0), "slow", -20_000_000_000L);
        var waits = new AttoDurableCanaryV1(h.table, List.of("b"), policy(1, null), 1);
        assertEquals(AttoDurableCanaryV1.Phase.RUNNING, waits.tick(2).phase());
        waits.cancel();
        awaitRolledBack(waits, 3);
        assertEquals(8, shardsOn(h, "a"));
        h.tell(keys.get(1), "m1", 2L);
        h.awaitOut(keys.get(1), "m1/0=2");
    }

    /** Cancelled before the lanes have run the moves, a shard may not end up on the new version afterwards. */
    @Test void aRolloutCancelledAtOnceLeavesNoShardBehind() throws Exception {
        Host h = new Host(COUNTER, RENAMED, 8, null);
        var all = new AttoDurableCanaryV1.Policy(List.of(10_000), 1, 10, 0, null);
        for (int round = 0; round < Integer.getInteger("atto.durable.cancels", 500); round++) {
            var canary = new AttoDurableCanaryV1(h.table, List.of("b"), all, 1);
            canary.cancel();
            awaitRolledBack(canary, 2);
            assertEquals(8, shardsOn(h, "a"), "round " + round);
        }
    }

    /** Calls convertIdle to the end, in small steps. Returns how many it converted and which keys have stopped. */
    private static Map.Entry<Integer, List<String>> convertAll(Host h) throws Exception {
        int converted = 0;
        List<String> stopped = new ArrayList<>();
        String after = null;
        do {
            var step = h.table.convertIdle(after, 2).get(60, TimeUnit.SECONDS);
            converted += step.converted();
            stopped.addAll(step.stopped());
            after = step.last();
        } while (after != null);
        return Map.entry(converted, stopped);
    }

    @Test void keysWithoutMessagesAreConverted() throws Exception {
        String v1 = version("v1"), v2 = version("v2"), v3 = version("v3-one-way");
        try (Host h = new Host(v1, 8)) {
            for (int i = 0; i < 5; i++) h.tell("k" + i, "m1", 4L);
            h.tell("unlucky", "m1", 13L);
            await(() -> h.outputs.size() == 6);
            assertEquals(Map.entry(0, List.of()), convertAll(h));   // all of this version
        }
        open.clear();
        try (Host h = new Host(v2, 8)) {
            h.store.failBeforeCommit = true;
            assertEquals(new AttoDurableKeyedActorsV1.Converted("k0", 0, List.of("k0")), h.table.convertIdle(null, 1).get(60, TimeUnit.SECONDS));
            h.resume("k0", Resume.RETRY);
            h.tell("k4", "m2", 2L);             // converted by its message
            h.awaitOut("k4", "m2/0=6024");
            assertEquals(Map.entry(5, List.of()), convertAll(h));
            assertEquals(Map.entry(0, List.of()), convertAll(h));
            assertEquals(new KeyStatus(KeyState.IDLE, ""), h.status("k1"));
            h.tell("k1", "m2", 2L);
            h.awaitOut("k1", "m2/0=6024");      // as if the message had converted it
        }
        open.clear();
        var all = check(v2, null);
        assertEquals(1, all.states().size(), all.toString());
        assertEquals(6, all.states().getFirst().actors());
        run(v1, v2, "k2", 2, 6025, 2);

        folder = Files.createDirectory(folder.resolve("second"));
        run(v1, null, "fine", 1, 4017, 4);
        run(v1, null, "unlucky", 1, 13017, 13);
        try (Host h = new Host(v3, 8)) {        // its block divides by total - 13
            assertEquals(Map.entry(1, List.of("unlucky")), convertAll(h));
            assertTrue(h.status("unlucky").reason().contains("DIVISION_BY_ZERO"), h.status("unlucky").reason());
            assertEquals(Map.entry(0, List.of("unlucky")), convertAll(h));
        }
        open.clear();
        run(v1, null, "unlucky", 2, 14027, 1);  // its data did not change
    }

    @Test void messagesThatArriveDuringTheConversionRunAfterIt() throws Exception {
        int keys = 40;
        try (Host h = new Host(COUNTER, 8)) {
            for (int i = 0; i < keys; i++) h.tell("k" + i, "m1", 1L);
            await(() -> h.outputs.size() == keys);
        }
        open.clear();
        try (Host h = new Host(RENAMED, 8)) {
            var converting = h.table.convertIdle(null, keys);
            List<CompletableFuture<Status>> sent = new ArrayList<>();
            List<CompletableFuture<Moved>> moves = new ArrayList<>();
            for (int i = 0; i < keys; i++) {
                sent.add(h.table.tell("k" + i, "m2", 2L));
                if (i % 5 == 0) moves.add(h.table.move(i / 5, h.other(i / 5), 1));
                sent.add(h.table.tell("k" + i, "m3", 3L));
            }
            for (var status : sent) assertEquals(Status.OK, status.get(60, TimeUnit.SECONDS));
            for (var moved : moves) assertEquals(new Moved(Status.OK, 2), moved.get(60, TimeUnit.SECONDS));
            assertEquals(List.of(), converting.get(60, TimeUnit.SECONDS).stopped());
            for (int i = 0; i < keys; i++) h.awaitOut("k" + i, "m2/0=3", "m3/0=6");
        }
        open.clear();
        assertEquals(1, check(RENAMED, null).states().size());
    }

    /** Sends 1, waits, then adds the message. */
    private static final String WAITING = COUNTER.replace("receive(", "susp receive(")
            .replace("let int i =", "self.send(1); await process.sleep_async(100); let int i =");

    @Test void aReceiveThatWaitsIsSavedOnceWhenItEnds() throws Exception {
        Host h = new Host(WAITING, 1);
        h.store.holdCommit = new CountDownLatch(1);
        h.tell("k", "m1", 5L);
        h.tell("k", "m2", 6L);
        assertTrue(h.store.atCommit.await(60, TimeUnit.SECONDS));
        assertEquals(List.of(), h.out("k"), "output sent before the wait is held back too");
        h.store.holdCommit.countDown();
        h.awaitOut("k", "m1/0=1", "m1/1=5", "m2/0=1", "m2/1=11");
    }

    // Kill a real process.

    /** Arguments: database, output log, "old" for {@link #COUNTER}, "new" for {@link #RENAMED}, or "both". Reads message numbers and prints each one once it is accepted. */
    static final class Child {
        public static void main(String[] args) throws Exception {
            List<Context> contexts = new ArrayList<>();
            Path log = Path.of(args[1]);
            var table = new AttoDurableKeyedActorsV1(AttoTestStores.open(args[0]),
                    Executors.newSingleThreadExecutor(), "tenant", "test", "Counter",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 4,
                    List.of(link(contexts, "a", args[2].equals("new") ? RENAMED : COUNTER),
                            link(contexts, "b", args[2].equals("old") ? COUNTER : RENAMED)),
                    (key, id, value) -> assertDoesNotThrow(() -> Files.writeString(log, key + " " + id + " " + value + "\n",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND)),
                    link(contexts, "newer", RENAMED).executor());
            for (int k = 0; k < 3; k++) table.resume("k" + k, Resume.RETRY).get();
            if (args[2].equals("new")) table.convertIdle(null, 8); // the keys without a message
            System.out.println("ready");
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            for (String line; (line = in.readLine()) != null; ) {
                long n = Long.parseLong(line);
                table.tell("k" + n % 3, "m" + n, n).get();
                int shard = (int) (n % 4);
                table.move(shard, table.placement(shard).owner().equals("a") ? "b" : "a", table.placement(shard).epoch());
                System.out.println(n);
            }
            Runtime.getRuntime().halt(0);
        }
    }

    /** Restarts go through the old version, both at once and the new one, and shards move all the time, so some kills hit a conversion. */
    @Test @DisabledOnOs(OS.WINDOWS)
    void killedAtRandomMomentsNoMessageIsLostOrAppliedTwice() throws Exception {
        long seed = Long.getLong("atto.durable.seed", System.nanoTime());
        Random random = new Random(seed);
        Path log = folder.resolve("killed.log");
        int rounds = Integer.getInteger("atto.durable.kills", 4);
        long next = 1;
        int killed = 0;
        for (int round = 0; round <= rounds; round++) {
            boolean last = round == rounds;
            Path errors = folder.resolve("child-" + round + ".err");
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-D" + AttoTestStores.DATABASE + "=" + System.getProperty(AttoTestStores.DATABASE, ""),
                    "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED", "-cp",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    Child.class.getName(), where("killed.db"), log.toString(), List.of("old", "both", "new", "both").get(round % 4))
                    .redirectError(errors.toFile()).start();
            try (var in = child.inputReader(); var out = child.outputWriter()) {
                assertEquals("ready", in.readLine(), () -> assertDoesNotThrow(() -> Files.readString(errors)));
                CompletableFuture<Void> killer = last ? null : CompletableFuture.runAsync(child::destroyForcibly,
                        CompletableFuture.delayedExecutor(20 + random.nextInt(600), TimeUnit.MILLISECONDS));
                // Send the unanswered number again after a kill, as a caller would. The last round sends 30 more.
                for (long stop = next + 30; !last || next < stop; next++) {
                    String answer;
                    try {
                        out.write(next + "\n");
                        out.flush();
                        answer = in.readLine();
                    } catch (java.io.IOException gone) {
                        answer = null;
                    }
                    if (answer == null) break;
                    assertEquals(Long.toString(next), answer);
                }
                if (last) {
                    long total = next - 1;
                    await(() -> totals(log).values().stream().mapToLong(Map::size).sum() == total);
                } else {
                    killer.join();
                    killed++;
                }
            } catch (java.io.IOException closingADeadProcess) {
                assertFalse(last);
            } finally {
                child.destroyForcibly().waitFor();
            }
        }
        assertEquals(rounds, killed, "seed " + seed);
        // Per key: every accepted message exactly once, in order, each on the state the previous one saved.
        Map<String, Map<String, Long>> totals = totals(log);
        for (int k = 0; k < 3; k++) {
            Map<String, Long> expected = new LinkedHashMap<>();
            long sum = 0;
            for (long n = 1; n < next; n++) if (n % 3 == k) expected.put("m" + n + "/0", sum += n);
            assertEquals(List.copyOf(expected.entrySet()), List.copyOf(totals.get("k" + k).entrySet()), "seed " + seed);
        }
        System.out.println("ATTO_DURABLE_KILLS kills=" + killed + " messages=" + (next - 1) + " seed=" + seed);
    }

    /** First delivery of each output, per key. A repeat must carry the same value. */
    private static Map<String, Map<String, Long>> totals(Path log) {
        Map<String, Map<String, Long>> totals = new LinkedHashMap<>();
        List<String> lines = assertDoesNotThrow(() -> Files.exists(log) ? Files.readAllLines(log) : List.<String>of());
        for (String line : lines) {
            String[] f = line.split(" ");
            Long earlier = totals.computeIfAbsent(f[0], k -> new LinkedHashMap<>()).putIfAbsent(f[1], Long.parseLong(f[2]));
            assertTrue(earlier == null || earlier == Long.parseLong(f[2]), line);
        }
        return totals;
    }
}
