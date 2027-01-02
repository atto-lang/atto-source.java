package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.KeyState;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Move;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Node;
import dev.oreslang.runtime.AttoKeyedActorShardsV1.Status;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Keyed .atto actors on two separate ActorRuntimes (two contexts, each with
 * its own compiled copy of the code), with shards moving between them. Checked
 * by what the guests compute: a lost, repeated or reordered message, or state
 * that did not travel, changes a running total.
 */
@Timeout(120)
final class AttoKeyedActorShardsGuestTest {
    private static final int SHARDS = 16;

    /** Adds the message. 0 crashes; a negative number announces the turn, then stays busy that long. */
    private static final String COUNTER = """
            define serial actor Counter as
              state { let int count; }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 0; });
                return;
              }

              receive(ActorMail<int> mail): void {
                if mail.value < 0 then
                  self.send(0);
                  let int i = 0 - mail.value;
                  loop {
                    if i <= 0 then break; fi
                    set i <- i - 1;
                  }
                  self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                  self.send(self.handle_state(critical-read |s| -> s.count));
                  return;
                fi
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count) + Integer.div_trunc(0, mail.value));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    private static final class Cluster implements AutoCloseable {
        /** The first node's CONTROL pool, which runs the table's own work. */
        ActorRuntime.ControlDispatcher control;
        final List<Context> contexts = new ArrayList<>();
        final List<Node> nodes = new ArrayList<>();
        /** Outputs per key, in order, and the epochs they carried. */
        final Map<String, List<Long>> outputs = new ConcurrentHashMap<>();
        final Map<String, List<Long>> epochs = new ConcurrentHashMap<>();
        /** Threads that ran the table's work. */
        final java.util.Set<String> deliveredOn = ConcurrentHashMap.newKeySet();
        /** Outputs for this key wait here, which holds up the table's outputs. */
        volatile String heldKey;
        final CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        final AttoKeyedActorShardsV1 table;

        Cluster(int parkedCapacity, Duration drain) { this(COUNTER, parkedCapacity, drain); }

        Cluster(String source, int parkedCapacity, Duration drain) {
            for (String name : List.of("a", "b")) nodes.add(link(name, source));
            table = new AttoKeyedActorShardsV1(control, "test", "Counter", ActorRuntime.ActorKind.SHARED,
                    IsolatePolicy.developer(), SHARDS, parkedCapacity, nodes, (key, epoch, value) -> {
                deliveredOn.add(Thread.currentThread().getName());
                if (key.equals(heldKey)) {
                    held.countDown();
                    assertDoesNotThrow(() -> release.await(60, TimeUnit.SECONDS));
                }
                outputs.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add((Long) value);
                epochs.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>())).add(epoch);
            }, drain);
        }

        Node link(String name, String source) {
            Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
            contexts.add(context);
            context.eval(Source.newBuilder(OresLanguage.ID, source, "counter.atto").buildLiteral());
            context.enter();
            try {
                OresContext runtime = OresContext.get(null);
                if (control == null) control = runtime.vm()::executeControl;
                return new Node(name, runtime.actors(), runtime.sourceActorExecutor("counter.atto"));
            } finally {
                context.leave();
            }
        }

        List<Long> out(String key) { return outputs.getOrDefault(key, List.of()); }

        Move move(int shard, String to) throws Exception {
            return table.move(shard, to, table.placement(shard).epoch()).get(60, TimeUnit.SECONDS);
        }

        /** The other node than the shard's owner. */
        String other(int shard) { return table.placement(shard).owner().equals("a") ? "b" : "a"; }

        @Override public void close() {
            release.countDown();
            table.close();
            for (Context context : contexts) context.close(true);
        }
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out: " + what);
            Thread.sleep(1);
        }
    }

    private static List<String> keys(int n) {
        return IntStream.range(0, n).mapToObj(i -> "user-" + i).toList();
    }

    private static List<Long> upTo(long n) { return LongStream.rangeClosed(1, n).boxed().toList(); }

    @Test
    void keysActivateOnTheirShardOwnerAndCarryStateToTheNextOwner() throws Exception {
        try (Cluster c = new Cluster(1024, Duration.ofSeconds(60))) {
            List<String> keys = keys(100);
            for (int round = 1; round <= 3; round++) for (String key : keys) assertEquals(Status.OK, c.table.tell(key, 1L));
            for (String key : keys) await(key, () -> c.out(key).size() == 3);

            String key = keys.get(0);
            int shard = c.table.shardOf(key);
            long inShard = keys.stream().filter(k -> c.table.shardOf(k) == shard).count();
            assertTrue(inShard > 1 && inShard < keys.size());
            String target = c.other(shard);
            Move moved = c.move(shard, target);
            assertEquals(new Move(Status.OK, 2, (int) inShard, ""), moved);
            assertEquals(new AttoKeyedActorShardsV1.Placement(shard, target, 2, false), c.table.placement(shard));

            for (String k : keys) {
                boolean travelled = c.table.shardOf(k) == shard;
                assertEquals(travelled ? 2 : 1, c.table.placement(c.table.shardOf(k)).epoch(), "only this shard moved");
                assertEquals(Status.OK, c.table.tell(k, 1L));
            }
            for (String k : keys) {
                await(k, () -> c.out(k).size() == 4);
                assertEquals(upTo(4), c.out(k), k);
                assertEquals(c.table.shardOf(k) == shard ? 2L : 1L, c.epochs.get(k).get(3), k);
            }
            // And back: a restored actor can itself be moved.
            assertEquals(Status.OK, c.move(shard, c.other(shard)).status());
            assertEquals(Status.OK, c.table.tell(key, 1L));
            await(key, () -> c.out(key).size() == 5);
            assertEquals(upTo(5), c.out(key));
            assertEquals(0, c.table.staleOutputs());
            assertEquals(0, c.table.undeliverable());
        }
    }

    /** The runtime refuses an upgrade that changes how an actor admits receives, the last one before a move included. */
    /** The move is refused before the source stops, so the actor and its logger keep counting. */
    @Test
    void anActorThatHoldsAReferenceStaysWhereItIs() throws Exception {
        try (Cluster c = new Cluster(AttoActorMigrationBlockTest.LOGS_TO + "\npub routine main(): void { return; }\n", 64, Duration.ofSeconds(60))) {
            int shard = c.table.shardOf("k");
            assertEquals(Status.OK, c.table.tell("k", 2L));
            await("first", () -> c.out("k").size() == 1);
            Move refused = c.move(shard, c.other(shard));
            assertEquals(Status.ROLLED_BACK, refused.status(), refused::toString);
            assertEquals(Status.OK, c.table.tell("k", 3L));
            await("second", () -> c.out("k").size() == 2);
            assertEquals(List.of(2L, 5L), c.out("k"));
        }
    }

    @Test
    void guardedAndStatelessActorsMoveToo() throws Exception {
        String main = "\npub routine main(): void { return; }\n";
        String guarded = """
                define actor Counter as
                  state { let int count = 0; }
                  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                    self.send(self.handle_state(critical-read |s| -> s.count));
                    return;
                  }
                end
                """;
        String stateless = """
                define actor Counter as
                  receive(ActorMail<int> mail): void {
                    self.send(mail.value);
                    return;
                  }
                end
                """;
        for (String source : List.of(guarded, stateless)) {
            try (Cluster c = new Cluster(source + main, 64, Duration.ofSeconds(60))) {
                int shard = c.table.shardOf("k");
                for (int n = 1; n <= 3; n++) {
                    assertEquals(Status.OK, c.table.tell("k", 1L));
                    int seen = n;
                    await("output " + n, () -> c.out("k").size() == seen);
                    assertEquals(new Move(Status.OK, n + 1, 1, ""), c.move(shard, c.other(shard)), source);
                }
                assertEquals(source.equals(guarded) ? upTo(3) : List.of(1L, 1L, 1L), c.out("k"));
            }
        }
    }

    @Test
    void nothingIsLostRepeatedOrReorderedWhileShardsKeepMoving() throws Exception {
        final int minMessages = 1000, minMoves = 40;
        try (Cluster c = new Cluster(100_000, Duration.ofSeconds(60))) {
            List<String> keys = keys(24);
            AtomicReference<Throwable> trouble = new AtomicReference<>();
            AtomicInteger moves = new AtomicInteger();
            Thread mover = new Thread(() -> {
                try {
                    for (int i = 0; !Thread.currentThread().isInterrupted(); i++) {
                        Status status = c.move(i % SHARDS, c.other(i % SHARDS)).status();
                        assertTrue(status == Status.OK || status == Status.BUSY, "" + status);
                        if (status == Status.OK) moves.incrementAndGet();
                    }
                } catch (InterruptedException done) {
                    // finished
                } catch (Throwable failure) {
                    trouble.set(failure);
                }
            }, "shard-mover");
            mover.start();
            int sent = 0;
            try {
                while ((sent < minMessages || moves.get() < minMoves) && trouble.get() == null) {
                    // Stay ahead of the actors, so moves meet unread mail, without an endless backlog.
                    int behind = sent - 50;
                    for (String key : keys) await(key, () -> c.out(key).size() >= behind);
                    sent += 50;
                    for (String key : keys) for (int burst = 0; burst < 50; burst++) {
                        Status status;
                        while ((status = c.table.tell(key, 1L)) == Status.BACKPRESSURE) Thread.onSpinWait();
                        assertEquals(Status.OK, status);
                    }
                }
                int all = sent;
                for (String key : keys) await(key, () -> c.out(key).size() >= all);
            } finally {
                mover.interrupt();
                mover.join();
            }
            assertNull(trouble.get());
            assertTrue(moves.get() >= minMoves, "moved under load: " + moves.get());
            for (String key : keys) {
                assertEquals(upTo(sent), c.out(key), key);
                assertEquals(c.epochs.get(key).stream().sorted().toList(), c.epochs.get(key), "epochs only grow");
            }
            assertEquals(0, c.table.undeliverable());
            for (int s = 0; s < SHARDS; s++) { // an interrupted wait leaves its move running
                int shard = s;
                await("settled", () -> !c.table.placement(shard).moving());
            }
        }
    }

    @Test
    void mailUnreadAtTheMoveIsDeliveredBeforeMailSentDuringIt() throws Exception {
        try (Cluster c = new Cluster(3, Duration.ofSeconds(60))) {
            String key = "slow";
            int shard = c.table.shardOf(key);
            c.table.tell(key, -4_000_000L);
            await("turn started", () -> c.out(key).size() == 1);
            for (long v : new long[]{10, 200}) assertEquals(Status.OK, c.table.tell(key, v)); // unread
            var move = c.table.move(shard, c.other(shard), 1);
            assertTrue(c.table.placement(shard).moving());
            assertEquals(Status.BUSY, c.table.move(shard, c.other(shard), 1).get().status());
            assertEquals(Status.BUSY, c.table.takeOver(shard, c.other(shard), 1).status());
            for (long v : new long[]{3000, 40000, 500000}) assertEquals(Status.OK, c.table.tell(key, v)); // parked
            assertEquals(Status.BACKPRESSURE, c.table.tell(key, 1L), "parking is bounded");
            assertEquals(Status.OK, move.get(60, TimeUnit.SECONDS).status());
            await("all", () -> c.out(key).size() == 7);
            assertEquals(List.of(0L, 1L, 11L, 211L, 3211L, 43211L, 543211L), c.out(key));
            assertEquals(List.of(1L, 1L, 2L, 2L, 2L, 2L, 2L), c.epochs.get(key), "the running turn ended on the old owner");
        }
    }

    @Test
    void aMoveThatCannotDrainIsUndoneForTheWholeShard() throws Exception {
        try (Cluster c = new Cluster(1024, Duration.ofMillis(100))) {
            String busy = "busy";
            int shard = c.table.shardOf(busy);
            List<String> others = keys(200).stream().filter(k -> c.table.shardOf(k) == shard).toList();
            assertFalse(others.isEmpty());
            for (String key : others) c.table.tell(key, 1L);
            for (String key : others) await(key, () -> c.out(key).size() == 1);
            // Long enough to outlast the 100 ms limit on a fast, warmed-up machine.
            c.table.tell(busy, -50_000_000L);
            await("turn started", () -> c.out(busy).size() == 1);
            String owner = c.table.placement(shard).owner();
            var move = c.table.move(shard, c.other(shard), 1);
            for (String key : others) assertEquals(Status.OK, c.table.tell(key, 1L));
            c.table.tell(busy, 1L);
            Move undone = move.get(60, TimeUnit.SECONDS);
            assertEquals(Status.ROLLED_BACK, undone.status(), undone.detail());
            assertTrue(undone.detail().contains("DRAIN_TIMEOUT"), undone.detail());
            assertEquals(new AttoKeyedActorShardsV1.Placement(shard, owner, 1, false), c.table.placement(shard));
            for (String key : others) {
                await(key, () -> c.out(key).size() == 2);
                assertEquals(upTo(2), c.out(key), key);
            }
            await("busy", () -> c.out(busy).size() == 3);
            assertEquals(List.of(0L, 1L, 2L), c.out(busy));
        }
    }

    @Test
    void takeoverFencesTheOldOwnerAndNeverHidesLostState() throws Exception {
        try (Cluster c = new Cluster(1024, Duration.ofSeconds(60))) {
            String key = "zombie";
            int shard = c.table.shardOf(key);
            c.table.tell(key, 41L);
            await("active", () -> c.out(key).size() == 1);

            // Hold the output thread, so the old owner's last reply is still on its way
            // when the shard changes hands.
            String elsewhere = keys(200).stream().filter(k -> c.table.shardOf(k) != shard).findFirst().orElseThrow();
            c.heldKey = elsewhere;
            c.table.tell(elsewhere, 1L);
            assertTrue(c.held.await(60, TimeUnit.SECONDS));
            c.table.tell(key, 1L);
            for (Node node : c.nodes) assertTrue(node.actors().awaitAllAcceptedMailProcessed(60_000));

            assertEquals(Status.STALE_EPOCH, c.table.takeOver(shard, c.other(shard), 7).status());
            assertEquals(new Move(Status.OK, 2, 0, "1 actors lost"), c.table.takeOver(shard, c.other(shard), 1));
            assertEquals(KeyState.LOST, c.table.keyState(key));
            assertEquals(Status.KEY_UNAVAILABLE, c.table.tell(key, 1L));
            assertEquals(Status.STALE_EPOCH, c.table.tellAt(key, 1L, 1), "a cached route to the old owner");
            assertEquals(Status.OK, c.table.resetKey(key));
            assertEquals(Status.OK, c.table.tellAt(key, 5L, 2));
            c.release.countDown();

            await("new owner serves", () -> c.out(key).size() == 2);
            await("the old owner's reply was refused", () -> c.table.staleOutputs() == 1);
            assertEquals(List.of(41L, 5L), c.out(key), "fresh state, and nothing from the old owner");
            assertEquals(List.of(1L, 2L), c.epochs.get(key));
        }
    }

    @Test
    void aCrashStaysWithItsKeyAcrossAMove() throws Exception {
        try (Cluster c = new Cluster(1024, Duration.ofSeconds(60))) {
            String key = "crash";
            int shard = c.table.shardOf(key);
            String neighbour = keys(200).stream().filter(k -> c.table.shardOf(k) == shard).findFirst().orElseThrow();
            c.table.tell(neighbour, 1L);
            c.table.tell(key, 1L);
            c.table.tell(key, 0L);
            await("crashed", () -> c.table.keyState(key) == KeyState.CRASHED);
            assertEquals(Status.OK, c.move(shard, c.other(shard)).status());
            assertEquals(2, c.table.placement(shard).epoch());
            assertEquals(Status.KEY_UNAVAILABLE, c.table.tell(key, 1L));
            assertEquals(Status.OK, c.table.tell(neighbour, 1L));
            await("neighbour", () -> c.out(neighbour).size() == 2);
            assertEquals(upTo(2), c.out(neighbour));
            assertEquals(Status.OK, c.table.resetKey(key));
            c.table.tell(key, 1L);
            await("restarted", () -> c.out(key).size() == 2);
            assertEquals(List.of(1L, 1L), c.out(key), "fresh state");
        }
    }

    /**
     * The smallest runtime: one CONTROL carrier per VM. Moves must finish while
     * outputs keep coming, and the table must not start threads of its own.
     */
    @Test
    void worksOnASingleControlCarrierAndStartsNoThreads() throws Exception {
        String property = "ores.runtime.control.parallelism", before = System.getProperty(property);
        System.setProperty(property, "1");
        var known = Thread.getAllStackTraces().keySet();
        try (Cluster c = new Cluster(1024, Duration.ofSeconds(60))) {
            List<String> keys = keys(32);
            for (String key : keys) assertEquals(Status.OK, c.table.tell(key, 1L));
            for (String key : keys) await(key, () -> c.out(key).size() == 1);
            for (int round = 2; round <= 200; round++) {
                for (String key : keys) {
                    Status status;
                    while ((status = c.table.tell(key, 1L)) == Status.BACKPRESSURE) Thread.sleep(1);
                    assertEquals(Status.OK, status);
                }
                if (round % 20 == 0) {
                    int shard = c.table.shardOf(keys.get(round / 20));
                    assertEquals(Status.OK, c.move(shard, c.other(shard)).status());
                }
            }
            for (String key : keys) {
                await(key, () -> c.out(key).size() == 200);
                assertEquals(upTo(200), c.out(key), key);
            }
            // The runtime starts its own carriers lazily, and stops actors on JDK virtual threads.
            List<String> started = Thread.getAllStackTraces().keySet().stream()
                    .filter(thread -> !known.contains(thread)).map(Thread::getName)
                    .filter(name -> !name.matches("(ores-|ForkJoinPool-\\d+-worker-|VirtualThread-unblocker).*")).toList();
            assertEquals(List.of(), started, "threads the table started");
            assertEquals(java.util.Set.of("ores-control-plane-0"), c.deliveredOn, "the one CONTROL carrier");
        } finally {
            if (before == null) System.clearProperty(property);
            else System.setProperty(property, before);
        }
    }

    /** A full CONTROL pool delays the table's work and loses none of it. */
    @Test
    void refusedControlTurnsAreRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (Cluster c = new Cluster(1024, Duration.ofSeconds(60))) {
            var pool = c.control;
            Map<String, List<Long>> seen = new ConcurrentHashMap<>();
            try (var table = new AttoKeyedActorShardsV1(turn -> switch (calls.incrementAndGet() % 3) {
                case 0 -> throw new java.util.concurrent.RejectedExecutionException("full");
                case 1 -> OresFuture.failed(new java.util.concurrent.RejectedExecutionException("full, reported later"));
                default -> pool.execute(turn);
            }, "test", "Counter", ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 1, 1024, c.nodes,
                    (key, epoch, value) -> seen.computeIfAbsent(key,
                            k -> Collections.synchronizedList(new ArrayList<>())).add((Long) value))) {
                for (int i = 1; i <= 20; i++) {
                    assertEquals(Status.OK, table.tell("k", 1L));
                    if (i % 10 == 0) assertEquals(Status.OK, table.move(0, i == 10 ? "b" : "a", i / 10)
                            .get(60, TimeUnit.SECONDS).status());
                }
                await("outputs", () -> seen.getOrDefault("k", List.of()).size() == 20);
                assertEquals(upTo(20), seen.get("k"));
            }
        }
    }

    @Test
    void refusesWrongRequestsAndUnequalNodes() throws Exception {
        try (Cluster c = new Cluster(1, Duration.ofSeconds(60))) {
            assertEquals(Status.STALE_EPOCH, c.table.move(0, "b", 9).get().status());
            assertThrows(IllegalArgumentException.class, () -> c.table.move(0, "nowhere", 1));
            assertThrows(IllegalArgumentException.class, () -> c.table.tell("k", new Object()));
            assertThrows(IllegalArgumentException.class, () -> c.table.tell("", 1L));
            assertEquals(Status.OK, c.table.move(0, "a", 1).get().status());
            assertEquals(1, c.table.placement(0).epoch(), "already there: nothing changed");
            Node different = c.link("c", COUNTER.replace("+ 1;", "+ 2;"));
            assertThrows(IllegalArgumentException.class, () -> new AttoKeyedActorShardsV1(c.control, "test", "Counter",
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), 1, 1,
                    List.of(c.nodes.get(0), different), (k, e, v) -> { }));
        }
    }
}
