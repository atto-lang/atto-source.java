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
final class AttoDurableKeyedActorsGuestTest {
    /** Adds the message and sends the total. 0 crashes after changing the state; a negative number is slow. */
    private static final String COUNTER = """
            define actor Counter as
              state { let int count = 0; }

              receive(ActorMail<int> mail): void {
                val int add = mail.value;
                let int i = 0 - add;
                loop {
                  if i <= 0 then break; fi
                  i = i - 1;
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

    @TempDir Path folder;
    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach void closeAll() throws Exception {
        for (int i = open.size() - 1; i >= 0; i--) open.get(i).close();
    }

    private static Node link(List<Context> contexts, String name, String source) {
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
    private static final class Faults implements DurableActorStore {
        final DurableActorStore real;
        volatile boolean failBeforeCommit, failAfterCommit, failAcknowledge;
        volatile CountDownLatch holdCommit;
        final CountDownLatch atCommit = new CountDownLatch(1);
        volatile Throwable lateCommit;

        Faults(DurableActorStore real) { this.real = real; }
        @Override public boolean exists(Address a) { return real.exists(a); }
        @Override public boolean bootstrap(Address a, Snapshot s) { return real.bootstrap(a, s); }
        @Override public Activation activate(Address a) { return real.activate(a); }
        @Override public boolean enqueue(Address a, Inbound m) { return real.enqueue(a, m); }
        @Override public void hibernate(Address a, long epoch) { real.hibernate(a, epoch); }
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
    private final class Host implements AutoCloseable {
        final List<Context> contexts = new ArrayList<>();
        final SqliteDurableActorStore sqlite;
        final Faults store;
        final ExecutorService storage = Executors.newFixedThreadPool(4, task -> new Thread(task, "storage"));
        final Map<String, List<String>> outputs = new ConcurrentHashMap<>();
        final AttoDurableKeyedActorsV1 table;

        Host() throws Exception { this(COUNTER, 8); }

        Host(String source, int shards) throws Exception {
            sqlite = SqliteDurableActorStore.open(folder.resolve("actors.db"));
            store = new Faults(sqlite);
            table = new AttoDurableKeyedActorsV1(store, storage, "tenant", "test", "Counter",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), shards,
                    List.of(link(contexts, "a", source), link(contexts, "b", source)), (key, id, value) -> {
                assertEquals("storage", Thread.currentThread().getName());
                outputs.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add(id + "=" + value);
            });
            open.add(this);
        }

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
            sqlite.close();
            for (Context context : contexts) context.close(true);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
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
        Host h = new Host(COUNTER.replace("count", "total"), 8);
        assertEquals(Status.OK, h.tell("k", "m2", 2L));
        assertTrue(h.awaitStopped("k").reason().contains("another state schema"), h.status("k").reason());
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

    /** Arguments: database, output log. Reads message numbers and prints each one once it is accepted. */
    static final class Child {
        public static void main(String[] args) throws Exception {
            List<Context> contexts = new ArrayList<>();
            Path log = Path.of(args[1]);
            var table = new AttoDurableKeyedActorsV1(SqliteDurableActorStore.open(Path.of(args[0])),
                    Executors.newSingleThreadExecutor(), "tenant", "test", "Counter",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 4,
                    List.of(link(contexts, "a", COUNTER)),
                    (key, id, value) -> assertDoesNotThrow(() -> Files.writeString(log, key + " " + id + " " + value + "\n",
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND)));
            for (int k = 0; k < 3; k++) table.resume("k" + k, Resume.RETRY).get();
            System.out.println("ready");
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
            for (String line; (line = in.readLine()) != null; ) {
                long n = Long.parseLong(line);
                table.tell("k" + n % 3, "m" + n, n).get();
                System.out.println(n);
            }
            Runtime.getRuntime().halt(0);
        }
    }

    @Test @DisabledOnOs(OS.WINDOWS)
    void killedAtRandomMomentsNoMessageIsLostOrAppliedTwice() throws Exception {
        long seed = Long.getLong("atto.durable.seed", System.nanoTime());
        Random random = new Random(seed);
        Path db = folder.resolve("killed.db"), log = folder.resolve("killed.log");
        int rounds = Integer.getInteger("atto.durable.kills", 4);
        long next = 1;
        int killed = 0;
        for (int round = 0; round <= rounds; round++) {
            boolean last = round == rounds;
            Path errors = folder.resolve("child-" + round + ".err");
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED", "-cp",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    Child.class.getName(), db.toString(), log.toString())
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
