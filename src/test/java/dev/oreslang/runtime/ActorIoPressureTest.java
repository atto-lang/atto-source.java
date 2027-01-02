package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.runtime.ActorRuntime.ActorKind.SHARED;
import static dev.oreslang.runtime.SupervisorStrategy.Restart.PERMANENT;

import dev.oreslang.OresLanguage;
import dev.oreslang.runtime.ActorRuntime.ActorRef;
import dev.oreslang.runtime.SupervisorStrategy.ChildSpec;
import dev.oreslang.runtime.SupervisorStrategy.Children;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Host wiring, real guest turns. No peer answers until DATA and CONTROL both make progress. */
@Timeout(60)
final class ActorIoPressureTest {
    private static final String HOST = "127.0.0.1";
    private static final int SILENT = 40;
    private static final int NEIGHBORS = 2048;
    private static final int CRASHES = 32;
    private static final String LANES = "ores.runtime.actor.shared.parallelism";
    private static final String COMPLETIONS = "ores.runtime.nio.completion-threads";

    private static void probe(ActorRef<Object> actor, int prior, int pending) throws Exception {
        long[] ns = new long[500];
        for (int i = 0; i < ns.length + 50; i++) {
            long start = System.nanoTime();
            actor.send(1L);
            assertEquals(prior + i + 1L, next(actor));
            if (i >= 50) ns[i - 50] = System.nanoTime() - start;
        }
        Arrays.sort(ns);
        System.out.printf("IO_SIBLING readers=%d n=500 p50_ns=%d p95_ns=%d p99_ns=%d%n",
                pending, ns[249], ns[474], ns[494]);
    }

    private static Object next(ActorRef<Object> actor) throws Exception {
        return actor.outputs().next().get(5, TimeUnit.SECONDS).value().value();
    }

    private static ActorRef<Object> fresh(Children children, String name, ActorRef<Object> old)
            throws Exception {
        long start = System.nanoTime();
        do {
            var ref = children.current(name, Object.class).orElse(null);
            if (ref != null && ref != old) {
                ref.ready().get(5, TimeUnit.SECONDS);
                return ref;
            }
            Thread.yield();
        } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
        throw new AssertionError("missing replacement for " + name);
    }

    /**
     * A finished connect wakes its actor first and is counted down right after. So while the actor already
     * waits for its read, the connect may still count for a moment.
     */
    private static void onlyTheReadIsOutstanding(OresContext language, ActorRef<Object> reader) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (language.nativeIo().outstandingActorOperations(reader.id()) > 1 && System.nanoTime() < end) Thread.yield();
        assertEquals(1, language.nativeIo().outstandingActorOperations(reader.id()));
    }

    private static Source reader(int port) {
        return Source.newBuilder(OresLanguage.ID, """
                define serial actor Reader as
                  susp receive(ActorMail<String> mail): void {
                    val socket = await network.connect("127.0.0.1", %d);
                    if mail.value == "marker"; do
                      await socket.write_text("!");
                      await socket.close();
                      self.end();
                      return;
                    fi
                    if mail.value == "idle"; do
                      self.send("connected");
                      self.end();
                      return;
                    fi
                    val pending = socket.read_line();
                    self.send(mail.value);
                    val reply = await pending;
                    await socket.close();
                    self.send(reply.unwrap());
                    self.end();
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(port), "reader.atto").buildLiteral();
    }

    @Test void restartStormAndFullMailboxesWhileTcpReadsAreSilent() throws Exception {
        String previous = System.getProperty(LANES);
        String previousCompletions = System.getProperty(COMPLETIONS);
        System.setProperty(LANES, "1");
        System.setProperty(COMPLETIONS, "2");
        try (var listener = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(HOST, 0))) {
            int port = ((InetSocketAddress) listener.getLocalAddress()).getPort();
            var base = IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK);
            var policy = new IsolatePolicy(base.capabilities(), base.maxHeapBytes(), 4, base.maxWallTime());
            var permissions = RuntimePermissions.denyAll().withAllowed(
                    RuntimePermissions.Permission.NET, HOST + ":" + port);
            try (var context = base.restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of(),
                    permissions, PermissionCheckMode.RUNTIME).build()) {
                context.eval(reader(port));
                context.eval(DirectorInventoryTest.counterSource("counter.atto", 1));
                context.enter();
                OresContext language;
                try { language = OresContext.get(null); }
                finally { context.leave(); }
                var runtime = language.actors();
                assertEquals(1, runtime.dispatcherConfig().sharedParallelism());
                var read = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("reader.atto");
                var count = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("counter.atto");
                var children = new Children();
                var root = runtime.spawnShared(SupervisorStrategy.supervisor(SupervisorStrategy.Mode.ONE_FOR_ONE,
                        CRASHES + 1, Duration.ofMinutes(1), List.of(
                                ChildSpec.source("reader", SHARED, policy, PERMANENT, read, "Reader"),
                                ChildSpec.source("worker", SHARED, policy, PERMANENT, count, "Counter")), children));
                root.ready().get(5, TimeUnit.SECONDS);
                var peers = new ArrayList<AsynchronousSocketChannel>();
                var readers = new ArrayList<ActorRef<Object>>();
                try {
                    var sibling = runtime.spawnCodeActor(SHARED, policy, count, "Counter");
                    probe(sibling, 0, 0);
                    for (int i = 0; i < SILENT; i++) {
                        var ref = i == 0 ? fresh(children, "reader", null)
                                : runtime.spawnCodeActor(SHARED, policy, read, "Reader");
                        readers.add(ref);
                        var accepted = listener.accept();
                        ref.send("armed-" + i);
                        peers.add(accepted.get(5, TimeUnit.SECONDS));
                        assertEquals("armed-" + i, next(ref));
                        for (int k = 0; k < policy.maxMailboxMessages(); k++) assertTrue(ref.trySend("old"));
                        assertFalse(ref.trySend("overflow"));
                    }
                    for (var reader : readers) onlyTheReadIsOutstanding(language, reader);
                    var marker = runtime.spawnCodeActor(SHARED, policy, read, "Reader");
                    var incomingMarker = listener.accept();
                    var signal = ByteBuffer.allocate(1);
                    long markerStart = System.nanoTime();
                    marker.send("marker");
                    try (var peer = incomingMarker.get(5, TimeUnit.SECONDS)) {
                        assertEquals(1, peer.read(signal).get(5, TimeUnit.SECONDS));
                        assertEquals('!', signal.get(0));
                    }
                    long markerNs = System.nanoTime() - markerStart;
                    assertTrue(markerNs < TimeUnit.SECONDS.toNanos(5), "marker deadline missed");
                    assertTrue(marker.awaitTermination(5, TimeUnit.SECONDS));
                    probe(sibling, 550, SILENT);
                    var neighbors = new ArrayList<ActorRef<Object>>();
                    for (int i = 0; i < NEIGHBORS; i++) {
                        neighbors.add(runtime.spawnCodeActor(SHARED, policy, count, "Counter"));
                    }
                    var worker = fresh(children, "worker", null);
                    long[] ns = new long[CRASHES];
                    long start = System.nanoTime();
                    for (int i = 0; i < CRASHES; i++) {
                        int first = i * NEIGHBORS / CRASHES;
                        int limit = (i + 1) * NEIGHBORS / CRASHES;
                        for (int j = first; j < limit; j++) neighbors.get(j).send(j + 1L);
                        long crash = System.nanoTime();
                        worker.send(0L);
                        for (int j = first; j < limit; j++) assertEquals(j + 1L, next(neighbors.get(j)));
                        var replacement = fresh(children, "worker", worker);
                        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
                        assertTrue(worker.terminalFailureNotice().isPresent());
                        replacement.send(1L);
                        assertEquals(1L, next(replacement));
                        ns[i] = System.nanoTime() - crash;
                        worker = replacement;
                    }
                    long elapsed = System.nanoTime() - start;
                    assertEquals(CRASHES, children.restartEvents());
                    for (var reader : readers) onlyTheReadIsOutstanding(language, reader);

                    // Cancel through a full mailbox. Its peer still hasn't sent a byte.
                    var old = readers.getFirst();
                    old.cancel();
                    assertTrue(old.awaitTermination(5, TimeUnit.SECONDS), "cancel must revoke the native read");
                    assertEquals(0, language.nativeIo().outstandingActorOperations(old.id()));
                    assertEquals(-1, peers.getFirst().read(ByteBuffer.allocate(1)).get(5, TimeUnit.SECONDS));
                    var replacement = fresh(children, "reader", old);
                    assertEquals(CRASHES + 1, children.restartEvents());
                    assertThrows(RuntimeException.class, () -> old.send("late"));
                    var accepted = listener.accept();
                    // Mail queued behind the cancelled read carries over (spec chapter 18):
                    // the first message starts now and waits on its own silent peer.
                    peers.add(accepted.get(5, TimeUnit.SECONDS));
                    assertEquals("old", next(replacement));
                    // The next crash must exhaust the budget, seal the replacement
                    // reader and leave the other 39 actors' reads untouched.
                    worker.send(0L);
                    assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
                    assertInstanceOf(SupervisorStrategy.RestartIntensityExceededException.class,
                            root.failure().orElseThrow());
                    assertEquals(CRASHES + 1, children.restartEvents());
                    assertEquals(CRASHES + 1, children.starts("worker"));
                    assertEquals(2, children.starts("reader"));
                    assertTrue(replacement.awaitTermination(5, TimeUnit.SECONDS));
                    // Nothing follows the replacement, so the rest of that mail is counted.
                    assertEquals(policy.maxMailboxMessages() - 1, children.abandonedMail());
                    assertEquals(0, language.nativeIo().outstandingActorOperations(replacement.id()));
                    assertEquals(-1, peers.getLast().read(ByteBuffer.allocate(1)).get(5, TimeUnit.SECONDS));
                    neighbors.getFirst().send(1L);
                    assertEquals(2L, next(neighbors.getFirst()));
                    // Reverse completion order catches misrouted responses and stale continuations.
                    for (int i = SILENT - 1; i >= 1; i--) {
                        var line = ByteBuffer.wrap(("reply-" + i + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        while (line.hasRemaining()) peers.get(i).write(line).get(5, TimeUnit.SECONDS);
                    }
                    for (int i = 1; i < SILENT; i++) {
                        assertEquals("reply-" + i, next(readers.get(i)));
                        assertTrue(readers.get(i).awaitTermination(5, TimeUnit.SECONDS));
                        assertEquals(0, language.nativeIo().outstandingActorOperations(readers.get(i).id()));
                    }
                    for (var neighbor : neighbors) neighbor.cancel();
                    for (var neighbor : neighbors) assertTrue(neighbor.awaitTermination(5, TimeUnit.SECONDS));
                    probe(sibling, 1100, 0);
                    sibling.cancel();
                    assertTrue(sibling.awaitTermination(5, TimeUnit.SECONDS));

                    // An actor may end between connect and the next operation.
                    // There is then no in-flight TCP Future to cancel.
                    var idle = runtime.spawnCodeActor(SHARED, policy, read, "Reader");
                    var incoming = listener.accept();
                    idle.send("idle");
                    peers.add(incoming.get(5, TimeUnit.SECONDS));
                    assertEquals("connected", next(idle));
                    assertTrue(idle.awaitTermination(5, TimeUnit.SECONDS));
                    assertEquals(-1, peers.getLast().read(ByteBuffer.allocate(1)).get(5, TimeUnit.SECONDS));
                    int created = language.vm().nioCompletionThreadsCreated();
                    assertTrue(created > 0 && created <= 2, "NIO completion budget exceeded: " + created);
                    assertEquals(0, language.nativeIo().peakDataWorkers(), "TCP fell back to data workers");
                    System.out.printf("IO_MARKER latency_ns=%d completion_threads=%d legacy_peak=0%n",
                            markerNs, created);
                    Arrays.sort(ns);
                    System.out.printf("IO_PRESSURE java readers=%d neighbors=%d crashes=%d elapsed_ns=%d "
                            + "batch_p50_ns=%d batch_p95_ns=%d batch_max_ns=%d%n",
                            SILENT, NEIGHBORS, CRASHES, elapsed, ns[(CRASHES - 1) / 2],
                            ns[(CRASHES * 95 - 1) / 100], ns[CRASHES - 1]);
                } finally {
                    root.cancel();
                    listener.close();
                    for (var peer : peers) peer.close();
                }
                assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
            }
        } finally {
            if (previousCompletions == null) System.clearProperty(COMPLETIONS);
            else System.setProperty(COMPLETIONS, previousCompletions);
            if (previous == null) System.clearProperty(LANES);
            else System.setProperty(LANES, previous);
        }
    }
}
