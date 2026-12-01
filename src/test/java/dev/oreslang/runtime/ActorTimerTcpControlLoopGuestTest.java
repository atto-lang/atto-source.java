package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Records physical carrier identity at guest output boundaries. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class ActorTimerTcpControlLoopGuestTest {
    private static final String WORKERS = "ores.runtime.control.parallelism";
    private static final String SELECTOR = "ores.runtime.nio.shared-selector";

    private record Turn(Thread carrier, OresScheduler scheduler, Object task,
            long dispatch, ActorRuntime.ActorKind actorKind) {}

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
                        ActorRuntime.currentActorKind());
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

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @Timeout(35)
    void guestMakesProgressWhileTcpReadIsPending(int rootCarriers) throws Exception {
        String oldWorkers = System.setProperty(WORKERS, Integer.toString(rootCarriers));
        String oldSelector = System.setProperty(SELECTOR, "true");
        try (var file = getClass().getResourceAsStream("/control-loop/actor_timer_tcp.atto")) {
            assertNotNull(file);
            String program = new String(file.readAllBytes(), StandardCharsets.UTF_8);
            run(program, rootCarriers);
        } finally {
            restore(WORKERS, oldWorkers);
            restore(SELECTOR, oldSelector);
        }
    }

    private static void run(String program, int rootCarriers) throws Exception {
        Capture capture = new Capture();
        var ready = new CompletableFuture<OresVM>();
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

        OresVM vm = ready.get(8, TimeUnit.SECONDS);
        OresScheduler root = vm.rootScheduler();
        assertEquals(rootCarriers, root.parallelism());
        int port = Integer.parseInt(capture.next());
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
            assertEquals(ActorRuntime.ActorKind.SHARED, shared.actorKind());
            assertEquals(ActorRuntime.ActorKind.PRIVATE, isolated.actorKind());
            assertNotSame(shared.carrier(), isolated.carrier());
            assertNotSame(armed.carrier(), shared.carrier());
            assertNotSame(armed.carrier(), isolated.carrier());
            if (rootCarriers == 1) assertSame(armed.carrier(), timer.carrier());

            // Only now can the socket Future settle and allow the echo.
            client.getOutputStream().write(42);
            assertEquals(42, client.getInputStream().read());
            assertEquals(-1, client.getInputStream().read());
            assertEquals("reader-resumed", capture.next());
            assertEquals("done:1", capture.next());
            Turn resumed = capture.turns.get("reader-resumed");
            assertSame(root, resumed.scheduler());
            assertSame(armed.task(), resumed.task());
            assertTrue(armed.dispatch() > 0);
            assertTrue(resumed.dispatch() > 0);
            assertNotEquals(armed.dispatch(), resumed.dispatch());
            if (rootCarriers == 1) assertSame(armed.carrier(), resumed.carrier());
        }
        capture.retired.get(8, TimeUnit.SECONDS);
        assertTrue(capture.lines.isEmpty(), "unexpected output after guest retirement");
    }

    private static void restore(String property, String value) {
        if (value == null) System.clearProperty(property);
        else System.setProperty(property, value);
    }
}
