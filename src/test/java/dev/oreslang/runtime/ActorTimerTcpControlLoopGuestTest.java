package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Records physical carrier identity at guest output boundaries. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class ActorTimerTcpControlLoopGuestTest {
    private static final String ROOT_WORKERS = "ores.runtime.root.parallelism";
    private record Turn(Thread carrier, OresScheduler scheduler, Object task,
            long dispatch, ActorRuntime.ActorKind actorKind, boolean nioWorker) {}

    private static final class Capture extends OutputStream {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final ConcurrentHashMap<String, Turn> turns = new ConcurrentHashMap<>();
        private final CompletableFuture<Void> retired = new CompletableFuture<>();

        @Override public synchronized void write(int value) {
            if (value == '\n') {
                String text = line.toString(StandardCharsets.UTF_8).stripTrailing();
                line.reset();
                Turn turn = new Turn(Thread.currentThread(), OresScheduler.current(),
                        OresScheduler.currentTaskDomain(), OresScheduler.currentDispatchId(),
                        ActorRuntime.currentActorKind(), OresVM.onNioWorker());
                if (turns.putIfAbsent(text, turn) != null) {
                    lines.add("duplicate guest output: " + text);
                } else {
                    lines.add(text);
                }
            } else {
                line.write(value);
            }
        }

        private String next() throws Exception {
            String value = lines.poll(8, TimeUnit.SECONDS);
            if (retired.isCompletedExceptionally()) retired.get();
            assertNotNull(value, () -> "guest output so far: " + turns.keySet());
            return value;
        }
    }

    @Test
    @Timeout(15)
    void bufferedReadyOperationsStayInTurnAndBackpressureResumesFreshTurns() throws Exception {
        var capture = new Capture();
        String previousWorkers = System.getProperty(ROOT_WORKERS);
        System.setProperty(ROOT_WORKERS, "1");
        try (var file = getClass().getResourceAsStream("/control-loop/channel_ready_or_park.atto");
             Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                     .out(capture).build()) {
            assertNotNull(file);
            String program = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            context.eval(Source.newBuilder(OresLanguage.ID, program, "channel_ready_or_park.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral());
        } finally {
            if (previousWorkers == null) System.clearProperty(ROOT_WORKERS);
            else System.setProperty(ROOT_WORKERS, previousWorkers);
        }
        Turn readyStart = capture.turns.get("ready-start");
        assertNotNull(readyStart);
        assertTrue(readyStart.dispatch() > 0);
        assertEquals(readyStart, capture.turns.get("ready:42"));
        assertResumed(capture, "root-before-empty", "root-after-empty:1");
        assertResumed(capture, "writer-before", "writer-after");
        assertTrue(capture.turns.containsKey("answer:42"));
    }

    private static void assertResumed(Capture capture, String beforeMessage, String afterMessage) {
        Turn before = capture.turns.get(beforeMessage);
        Turn after = capture.turns.get(afterMessage);
        assertNotNull(before);
        assertNotNull(after);
        assertTrue(before.dispatch() > 0);
        assertTrue(after.dispatch() > 0);
        assertSame(before.task(), after.task());
        assertSame(before.carrier(), after.carrier());
        assertNotEquals(before.dispatch(), after.dispatch());
    }

    @ParameterizedTest
    @CsvSource({"locality,1,73", "locality,2,127", "fifo,1,73", "fifo,2,127"})
    @Timeout(35)
    void guestMakesProgressWhileTcpReadIsPending(String policy, int workers, int payload) throws Exception {
        int port;
        try (var probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress("127.0.0.1", 0));
            port = probe.getLocalPort();
        }
        try (var file = getClass().getResourceAsStream("/control-loop/actor_timer_tcp.atto")) {
            assertNotNull(file);
            String program = new String(file.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__TEST_PORT__", Integer.toString(port));
            run(program, port, payload, workers, policy);
        }
    }

    private static final class OccupiedCarrier implements AutoCloseable {
        private final CountDownLatch release = new CountDownLatch(1);
        private final CompletableFuture<Thread> carrier = new CompletableFuture<>();
        private final OresFuture<Boolean> retired;

        private OccupiedCarrier(OresScheduler scheduler) {
            retired = scheduler.startSync(() -> {
                carrier.complete(Thread.currentThread());
                return release.await(20, TimeUnit.SECONDS);
            });
        }

        private Thread thread() throws Exception {
            return carrier.get(5, TimeUnit.SECONDS);
        }

        private void release() {
            release.countDown();
        }

        @Override public void close() throws Exception {
            release();
            assertTrue(retired.get(5, TimeUnit.SECONDS));
        }
    }

    private static void run(String program, int port, int payload, int workers, String policy)
            throws Exception {
        Capture capture = new Capture();
        var ready = new CompletableFuture<OresVM>();
        String previousWorkers = System.getProperty(ROOT_WORKERS);
        System.setProperty(ROOT_WORKERS, Integer.toString(workers));
        String previousPolicy = System.setProperty(ReadyQueuePolicies.PROPERTY, policy);
        Thread.ofPlatform().daemon().name("atto-event-loop-guest-driver").start(() -> {
            try {
                try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                        .arguments(OresLanguage.ID, new String[]{
                            "--ores-capabilities=NETWORK,STDOUT,ACTOR_SPAWN,SHARED_MEMORY"})
                        .out(capture).build()) {
                    context.initialize(OresLanguage.ID);
                    context.enter();
                    try {
                        ready.complete(OresContext.get(null).vm());
                    } finally {
                        context.leave();
                    }
                    context.eval(Source.newBuilder(OresLanguage.ID, program, "actor_timer_tcp.atto")
                            .mimeType(OresLanguage.MIME_TYPE).build());
                }
                capture.retired.complete(null);
            } catch (Throwable failure) {
                ready.completeExceptionally(failure);
                capture.retired.completeExceptionally(failure);
                capture.lines.add("guest execution failed");
            }
        });

        OresVM vm;
        try {
            vm = ready.get(8, TimeUnit.SECONDS);
        } finally {
            if (previousWorkers == null) System.clearProperty(ROOT_WORKERS);
            else System.setProperty(ROOT_WORKERS, previousWorkers);
            if (previousPolicy == null) System.clearProperty(ReadyQueuePolicies.PROPERTY);
            else System.setProperty(ReadyQueuePolicies.PROPERTY, previousPolicy);
        }
        assertEquals(policy, vm.readyQueueDiagnostics().get("root_ready_queue"));
        OresScheduler root = vm.rootScheduler();
        assertEquals(workers, root.parallelism());
        assertEquals(workers, vm.rootCarrierCount());
        assertEquals(Integer.toString(port), capture.next());
        try (var first = workers == 2 ? new OccupiedCarrier(root) : null) {
            if (first != null) first.thread();
            checkGuest(capture, vm, port, payload, first);
        }
        capture.retired.get(8, TimeUnit.SECONDS);
        assertTrue(capture.lines.isEmpty(), "unexpected output after guest retirement");
    }

    private static void checkGuest(Capture capture, OresVM vm, int port, int payload,
            OccupiedCarrier first) throws Exception {
        OresScheduler root = vm.rootScheduler();
        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            client.setSoTimeout(5000);
            // Four arbitrary-order markers, then the root's joined result.
            for (int i = 0; i < 4; ++i) {
                String marker = capture.next();
                assertTrue(Set.of("reader-armed", "timer-resumed",
                        "shared-resumed", "isolated-resumed").contains(marker), marker);
            }
            assertEquals("progress:19|23|7|8|10|20|30", capture.next());
            Turn armed = capture.turns.get("reader-armed");
            Turn timer = capture.turns.get("timer-resumed");
            Turn shared = capture.turns.get("shared-resumed");
            Turn isolated = capture.turns.get("isolated-resumed");
            assertSame(root, armed.scheduler());
            assertSame(root, timer.scheduler());
            assertNotNull(armed.task());
            assertNotSame(armed.task(), timer.task());
            assertTrue(root.hasReleasedPendingAwaitForTest(armed.task()),
                    "guest TCP await must release its actual carrier");
            assertEquals(1, vm.nioReadiness().pendingCount(), "the TCP read is on the VM selector");
            assertEquals(0, vm.nioReactorCount(), "the VM creates no dedicated selector thread");
            assertFalse(vm.nioCompletionGroupLive(), "the guest TCP path uses no NIO2 group");
            assertEquals(ActorRuntime.ActorKind.SHARED, shared.actorKind());
            assertEquals(ActorRuntime.ActorKind.PRIVATE, isolated.actorKind());
            assertNotSame(shared.carrier(), isolated.carrier());
            assertNotSame(armed.carrier(), shared.carrier());
            assertNotSame(armed.carrier(), isolated.carrier());
            assertSame(armed.carrier(), timer.carrier());
            assertFalse(armed.nioWorker());
            assertFalse(timer.nioWorker());
            assertFalse(shared.nioWorker());
            assertFalse(isolated.nioWorker());

            // Move the open slot to the first worker to prove that the exact
            // parked guest continuation can resume on a different pthread.
            try (var second = first == null ? null : new OccupiedCarrier(root)) {
                if (second != null) {
                    assertSame(armed.carrier(), second.thread());
                    assertNotSame(first.thread(), second.thread());
                    first.release();
                }
                checkEcho(capture, client, root, payload, armed, first);
            }
        }
    }

    private static void checkEcho(Capture capture, Socket client, OresScheduler root,
            int payload, Turn armed, OccupiedCarrier first) throws Exception {
        // Only now can the socket Future settle and allow the echo.
        client.getOutputStream().write(payload);
        assertEquals(payload, client.getInputStream().read());
        assertEquals(-1, client.getInputStream().read());
        assertEquals("reader-resumed", capture.next());
        assertEquals("done:1", capture.next());
        Turn resumed = capture.turns.get("reader-resumed");
        assertSame(root, resumed.scheduler());
        assertSame(armed.task(), resumed.task());
        assertTrue(armed.dispatch() > 0);
        assertTrue(resumed.dispatch() > 0);
        assertNotEquals(armed.dispatch(), resumed.dispatch());
        assertSame(first == null ? armed.carrier() : first.thread(), resumed.carrier());
        assertFalse(resumed.nioWorker());
    }
}
