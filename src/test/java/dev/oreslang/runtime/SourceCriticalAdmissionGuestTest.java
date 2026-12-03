package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class SourceCriticalAdmissionGuestTest {
    private static final OresScheduler.SuspensionReason LOCK_WAIT =
            OresScheduler.SuspensionReason.LOCK_WAIT;

    private record Turn(Thread carrier, OresScheduler scheduler,
            ActorRuntime.ActorKind actorKind, long dispatch) {
        private static Turn current() {
            return new Turn(Thread.currentThread(), OresScheduler.current(),
                    ActorRuntime.currentActorKind(), OresScheduler.currentDispatchId());
        }
    }

    @Test
    @Timeout(25)
    void queuedCriticalCancellationAndTcpProgressWhileActorHoldsTheGate() throws Exception {
        var port = new CompletableFuture<Integer>();
        var root = new CompletableFuture<Turn>();
        var holder = new CompletableFuture<Turn>();
        var result = new CompletableFuture<String>();
        var letHolderRelease = new CountDownLatch(1);
        OutputStream output = new OutputStream() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override
            public void write(int value) {
                if (value != '\n') {
                    bytes.write(value);
                    return;
                }
                String line = bytes.toString(StandardCharsets.UTF_8).stripTrailing();
                bytes.reset();
                if (!port.isDone()) {
                    root.complete(Turn.current());
                    port.complete(Integer.parseInt(line));
                } else if (line.equals("holder-ready")) {
                    holder.complete(Turn.current());
                    try {
                        if (!letHolderRelease.await(8, TimeUnit.SECONDS)) {
                            throw new AssertionError("host did not release the holder");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                } else {
                    result.complete(line);
                }
            }
        };

        int testPort;
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress("127.0.0.1", 0));
            testPort = probe.getLocalPort();
        }
        String guest = fixture("critical_contention.atto")
                .replace("16397", Integer.toString(testPort));

        var finished = new CompletableFuture<Void>();
        String setting = "ores.runtime.root.parallelism";
        String previous = System.setProperty(setting, "1");
        Thread.ofPlatform().daemon().name("atto-critical-guest-driver").start(() -> {
            try {
                evaluate(guest, "critical_contention.atto", output);
                finished.complete(null);
            } catch (Throwable failure) {
                port.completeExceptionally(failure);
                holder.completeExceptionally(failure);
                result.completeExceptionally(failure);
                finished.completeExceptionally(failure);
            }
        });

        try (Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress("127.0.0.1", port.get(8, TimeUnit.SECONDS)), 3000);
            peer.setSoTimeout(5000);
            Turn holderTurn = holder.get(8, TimeUnit.SECONDS);
            Turn rootTurn = root.get(8, TimeUnit.SECONDS);
            OresScheduler scheduler = rootTurn.scheduler();
            assertNotNull(scheduler);
            assertEquals(1, scheduler.parallelism());
            assertEquals(ActorRuntime.ActorKind.SHARED, holderTurn.actorKind());
            assertNotSame(rootTurn.carrier(), holderTurn.carrier());
            // The holder stays in controlled host output on its actor worker.
            // The sole root worker must serve the socket and critical waiter.
            peer.getOutputStream().write(100);
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (scheduler.pendingWaitAttempts(LOCK_WAIT) < 2) {
                    Thread.sleep(2);
                }
            });
            peer.getOutputStream().write(101);
            assertEquals(101, peer.getInputStream().read());
            assertFalse(result.isDone());
            letHolderRelease.countDown();
            assertEquals("answer:42|#cancelled", result.get(8, TimeUnit.SECONDS));
            assertEquals(-1, peer.getInputStream().read());
            finished.get(8, TimeUnit.SECONDS);
        } finally {
            letHolderRelease.countDown();
            if (previous == null) System.clearProperty(setting);
            else System.setProperty(setting, previous);
        }
    }

    @Test
    @Timeout(15)
    void uncontendedEntryAndReturnStayOnTheSameDispatch() throws Exception {
        var turns = new ArrayList<Turn>();
        var bytes = new ByteArrayOutputStream();
        OutputStream output = new OutputStream() {
            @Override
            public void write(int value) {
                bytes.write(value);
                if (value == '\n') turns.add(Turn.current());
            }
        };
        evaluate(fixture("critical_uncontended.atto"), "critical_uncontended.atto", output);
        assertEquals("before\nanswer:42\n", bytes.toString(StandardCharsets.UTF_8));
        assertEquals(2, turns.size());
        assertNotNull(turns.getFirst().scheduler());
        assertTrue(turns.getFirst().dispatch() > 0);
        assertEquals(turns.getFirst(), turns.getLast());
        assertEquals(0, turns.getLast().scheduler().pendingWaitAttempts(LOCK_WAIT));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            fnc | SharedMutex | return; | E_CRITICAL_REQUIRES_SUSPENDS
            suspends fnc | SharedMutex | await process.sleep_async(1); | E_CRITICAL_BODY_EFFECT
            suspends fnc | SharedMutex | rt cooperate; | E_CRITICAL_BODY_EFFECT
            suspends fnc | SharedMutex | val copy = gate; | E_CRITICAL_BODY_EFFECT
            suspends fnc | Mutex | return; | E_CRITICAL_GATE_TYPE
            """)
    void compilerRejectsUnsafeCriticalEntryOrBody(
            String declaration, String gateFactory, String body, String diagnostic) {
        var error = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck("""
                        %s check_gate(): void {
                          val gate = %s.new(0);
                          critical gate { %s }
                        }
                        """.formatted(declaration, gateFactory, body)));
        assertTrue(error.getMessage().contains(diagnostic), error::getMessage);
    }

    @Test
    void compilerRejectsOrdinaryBorrowAcrossCriticalAcquisition() {
        var error = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck("""
                        define class Box as
                          pub let int value = 1;
                        end
                        pub suspends fnc main(): void {
                          let Box owner = new Box();
                          val borrow Box loan = rt borrow owner;
                          val gate = SharedMutex.new(0);
                          critical gate {}
                          stdio.println(loan.value);
                        }
                        """));
        assertTrue(error.getMessage().contains("ordinary borrow is live"), error::getMessage);
    }

    private String fixture(String name) throws Exception {
        try (var file = getClass().getResourceAsStream("/control-loop/" + name)) {
            assertNotNull(file);
            return new String(file.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void evaluate(String guest, String name, OutputStream output) throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output)
                .arguments(OresLanguage.ID, new String[]{
                    "--ores-capabilities=NETWORK,STDOUT,SHARED_MEMORY,ACTOR_SPAWN"})
                .build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, guest, name)
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
    }
}
