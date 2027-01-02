package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.CompletionHandler;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(30)
final class ActorTcpStopTest {
    private static final String[] CAPABILITIES = {
        "--ores-capabilities=NETWORK,STDOUT,ACTOR_SPAWN,SHARED_MEMORY"
    };

    private record OutputLine(String value, ActorRuntime.ActorId actor) {}

    private static final class Capture extends OutputStream {
        final BlockingQueue<OutputLine> lines = new LinkedBlockingQueue<>();
        final ByteArrayOutputStream partial = new ByteArrayOutputStream();

        @Override public synchronized void write(int b) {
            if (b != '\n') {
                partial.write(b);
                return;
            }
            lines.add(new OutputLine(partial.toString(StandardCharsets.UTF_8),
                    ActorRuntime.currentActorId().orElse(null)));
            partial.reset();
        }

        OutputLine expect(String expected) throws InterruptedException {
            OutputLine line = lines.poll(8, TimeUnit.SECONDS);
            assertNotNull(line, () -> "guest did not print " + expected);
            assertEquals(expected, line.value());
            return line;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void guestStopClosesTcpReadBeforeDoneWhilePeerRuns(boolean publishReadyBeforeStop) throws Exception {
        int dataPort;
        int controlPort;
        try (var data = new ServerSocket(); var control = new ServerSocket()) {
            data.bind(new InetSocketAddress("127.0.0.1", 0));
            control.bind(new InetSocketAddress("127.0.0.1", 0));
            dataPort = data.getLocalPort();
            controlPort = control.getLocalPort();
        }
        String source;
        try (var fixture = getClass().getResourceAsStream("/control-loop/actor_tcp_stop.atto")) {
            assertNotNull(fixture);
            source = new String(fixture.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__DATA_PORT__", Integer.toString(dataPort))
                    .replace("__CONTROL_PORT__", Integer.toString(controlPort));
        }
        Capture capture = new Capture();
        var language = new CompletableFuture<OresContext>();
        var finished = new CompletableFuture<Void>();
        String sharedParallelism = "ores.runtime.actor.shared.parallelism";
        String previousSharedParallelism = System.setProperty(sharedParallelism, "1");
        Thread.ofPlatform().daemon().start(() -> {
            try {
                try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                        .arguments(OresLanguage.ID, CAPABILITIES).out(capture).build()) {
                    language.complete(runtime(context));
                    context.eval(Source.newBuilder(OresLanguage.ID, source, "actor_tcp_stop.atto")
                            .mimeType(OresLanguage.MIME_TYPE).buildLiteral());
                }
                finished.complete(null);
            } catch (Throwable failure) {
                language.completeExceptionally(failure);
                finished.completeExceptionally(failure);
                capture.lines.add(new OutputLine(failure.toString(), null));
            }
        });

        OresContext runtime;
        try {
            runtime = language.get(8, TimeUnit.SECONDS);
        } finally {
            if (previousSharedParallelism == null) System.clearProperty(sharedParallelism);
            else System.setProperty(sharedParallelism, previousSharedParallelism);
        }
        capture.expect("control-listening");
        try (Socket control = connect(controlPort)) {
            capture.expect("data-listening");
            try (Socket data = connect(dataPort)) {
                ActorRuntime.ActorId reader = capture.expect("reader-armed").actor();
                assertNotNull(reader);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((runtime.nativeIo().outstandingActorOperations(reader) != 1
                            || runtime.vm().nioReadiness().pendingCount() != 2)
                        && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(100_000);
                }
                if (finished.isCompletedExceptionally()) finished.get();
                assertEquals(1, runtime.nativeIo().outstandingActorOperations(reader));
                assertEquals(2, runtime.vm().nioReadiness().pendingCount());
                assertEquals(1, runtime.vm().nioReactorCount());
                assertFalse(runtime.vm().nioCompletionGroupLive(),
                        "source TCP must use the VM carrier selector");
                if (publishReadyBeforeStop) {
                    stopAfterReady(runtime.actors(), reader, data, control, capture);
                } else {
                    control.getOutputStream().write(1);
                    capture.expect("peer:42");
                }
                capture.expect("reader-stopped");
                assertEquals(0, runtime.nativeIo().outstandingActorOperations(reader));
                assertEquals(-1, data.getInputStream().read(), "STOP must close the read's socket before DONE");
                assertFalse(finished.isDone(), "socket retirement must precede context shutdown");
                control.getOutputStream().write(2);
            }
        }
        finished.get(8, TimeUnit.SECONDS);
        assertTrue(capture.lines.isEmpty(), "no revoked guest continuation may execute");
    }

    private static void stopAfterReady(ActorRuntime actors, ActorRuntime.ActorId reader,
            Socket data, Socket control, Capture capture) throws Exception {
        assertEquals(1, actors.dispatcherConfig().sharedParallelism());
        awaitActor(actors, reader, d -> d != null && d.sourceReceiveSuspended() && !d.carrierActive()
                && !d.scheduled() && d.queuedContinuations() == 0);
        var occupied = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocker = actors.<Integer>spawnShared(() -> (value, turn) -> {
            occupied.countDown();
            assertTrue(release.await(8, TimeUnit.SECONDS), "held carrier was not released");
        });
        try {
            blocker.send(1);
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            data.getOutputStream().write(41);
            awaitActor(actors, reader, d -> d != null && d.sourceReceiveSuspended() && !d.carrierActive()
                    && d.scheduled() && d.queuedContinuations() == 1);
            control.getOutputStream().write(1);
            capture.expect("peer:42");
            // STOP may retire immediately if it can discard the queued work
            // without visiting the occupied carrier.
            awaitActor(actors, reader, d -> d == null
                    || d.lifecycle() == ActorRuntime.ActorLifecycleState.STOPPING);
        } finally {
            release.countDown();
            blocker.stop();
        }
    }

    private static void awaitActor(ActorRuntime actors, ActorRuntime.ActorId reader,
            Predicate<ActorRuntime.ActorDiagnostics> condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        ActorRuntime.ActorDiagnostics snapshot;
        do {
            snapshot = actors.actorDiagnosticsForTrace(reader).orElse(null);
            if (condition.test(snapshot)) return;
            LockSupport.parkNanos(100_000);
        } while (System.nanoTime() < deadline);
        fail("actor did not reach the expected state: " + snapshot);
    }

    @Test
    void guestTimersPublishOnTheVMControlCarrier() throws Exception {
        String property = "ores.runtime.control.parallelism";
        String previous = System.setProperty(property, "1");
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .arguments(OresLanguage.ID, CAPABILITIES).build()) {
            OresContext runtime = runtime(context);
            OresVM vm = runtime.vm();
            assertEquals(1, vm.controlParallelism());
            var controlCarrier = new CompletableFuture<Thread>();
            var release = new CountDownLatch(1);
            OresFuture<Void> occupied = vm.executeControl(() -> {
                controlCarrier.complete(Thread.currentThread());
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            Thread carrier = controlCarrier.get(5, TimeUnit.SECONDS);
            try {
                long before = System.nanoTime();
                OresFuture<Void> timer = runtime.guestTimers().afterNanos(TimeUnit.MILLISECONDS.toNanos(30));
                var published = new CompletableFuture<Thread>();
                timer.whenCompleteRuntime((ignored, failure) -> {
                    if (failure != null) published.completeExceptionally(failure);
                    else if (!OresVM.onNioWorker())
                        published.completeExceptionally(new AssertionError("timer did not publish on the VM poll lease"));
                    else published.complete(Thread.currentThread());
                });
                OresFuture<Void> cancelled = runtime.guestTimers().afterNanos(TimeUnit.MINUTES.toNanos(1));
                assertTrue(cancelled.cancel(false));
                assertFalse(timer.isDone());
                release.countDown();
                timer.get(5, TimeUnit.SECONDS);
                assertTrue(System.nanoTime() - before >= TimeUnit.MILLISECONDS.toNanos(30));
                assertSame(carrier, published.get(5, TimeUnit.SECONDS));
                assertTrue(vm.nioReadiness().awaitIdle(5, TimeUnit.SECONDS));
                assertTrue(cancelled.isCancelled());
            } finally {
                release.countDown();
                occupied.get(5, TimeUnit.SECONDS);
            }
        } finally {
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }
    }

    @Test
    void cancellationCannotEraseOwnedWriteOrAnnounceDoneBeforeTransportCallback() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .arguments(OresLanguage.ID, CAPABILITIES).build()) {
            OresContext runtime = runtime(context);
            var transport = new HeldWrite();
            var socket = new AsyncNioTcp.Connection(runtime, transport);
            runtime.nativeIo().register(socket);
            byte[] backing = {41, 42};
            var future = new CompletableFuture<OresFuture<Void>>();
            ActorRuntime.ActorRef<Integer> writer = runtime.actors().spawnShared(() ->
                    (value, turn) -> future.complete(socket.writeOwnedBytesAsync(OresBytes.fromDetached(backing))));
            writer.send(1);
            try {
                OresFuture<Void> operation = future.get(5, TimeUnit.SECONDS);
                assertEquals(1, runtime.nativeIo().outstandingActorOperations(writer.id()));
                assertTrue(writer.cancel());
                transport.closed.get(5, TimeUnit.SECONDS);
                assertTrue(operation.isCancelled());
                assertEquals(0, runtime.actors().rootSupervisionStats().published());
                assertFalse(writer.awaitTermination(0, TimeUnit.NANOSECONDS));
                assertFalse(writer.done().isDone());
                assertEquals(1, runtime.nativeIo().outstandingActorOperations(writer.id()));
                assertArrayEquals(new byte[]{41, 42}, backing, "transport still owns the original bytes");
            } finally {
                transport.settle();
            }
            assertTrue(writer.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, runtime.nativeIo().outstandingActorOperations(writer.id()));
            assertArrayEquals(new byte[2], backing);
            try (var terminal = runtime.actors().pollRootSupervisionControlStrict().orElseThrow()) {
                assertEquals(writer.id(), terminal.notice().actor());
                assertEquals(writer.generation(), terminal.notice().generation());
                assertEquals(ActorRuntime.ActorFailureKind.CANCELLED, terminal.notice().failureKind());
                terminal.ack();
            }
            assertTrue(runtime.actors().pollRootSupervisionControlStrict().isEmpty());
        }
    }

    private static OresContext runtime(Context context) {
        context.initialize(OresLanguage.ID);
        context.enter();
        try {
            return OresContext.get(null);
        } finally {
            context.leave();
        }
    }

    private static Socket connect(int port) throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        socket.setSoTimeout(5000);
        return socket;
    }

    private static final class HeldWrite implements AsyncNioTcp.TcpSocket {
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        final AtomicReference<CompletionHandler<Integer, Void>> completion = new AtomicReference<>();

        @Override public void write(ByteBuffer buffer, CompletionHandler<Integer, Void> handler) {
            assertEquals(2, buffer.remaining());
            assertTrue(completion.compareAndSet(null, handler));
        }

        void settle() {
            var handler = completion.getAndSet(null);
            if (handler != null) handler.failed(new AsynchronousCloseException(), null);
        }

        @Override public void close() { closed.complete(null); }
        @Override public void shutdownInput() { throw new UnsupportedOperationException(); }
        @Override public void shutdownOutput() { throw new UnsupportedOperationException(); }
        @Override public void read(ByteBuffer buffer, CompletionHandler<Integer, Void> handler) {
            throw new UnsupportedOperationException();
        }
    }
}
