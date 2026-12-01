package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.InterruptedByTimeoutException;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
final class OresVMNioReadinessLifecycleTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void vmPollsReadinessOnAnExistingCarrierAndClosesSelector(boolean callerAdmission)
            throws Exception {
        var callerTurns = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        OresVM vm = OresVM.create(Runnable::run, callerAdmission ? callerTurns::add : null);
        NioReadinessGroup readiness = vm.nioReadiness();
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            assertEquals(0, vm.nioReactorCount(),
                    "VM construction must not create a selector thread");

            OresFuture<Integer> ready =
                    readiness.watch(source, SelectionKey.OP_READ);
            var callback = new CompletableFuture<Thread>();
            ready.whenCompleteRuntime((mask, failure) -> {
                if (OresVM.onNioWorker() && OresScheduler.current() == null) {
                    callback.complete(Thread.currentThread());
                } else {
                    callback.completeExceptionally(new IllegalStateException(
                            "readiness callback entered a scheduler turn"));
                }
            });
            sink.write(ByteBuffer.wrap(new byte[] { 7 }));
            int mask = ready.get(5, TimeUnit.SECONDS);

            assertNotEquals(0, mask & SelectionKey.OP_READ);
            String pool = callerAdmission ? "ores-control-plane-" : "ores-root-process-";
            assertTrue(callback.get(5, TimeUnit.SECONDS).getName().startsWith(pool));
            assertTrue(callerTurns.isEmpty(), "readiness alone cannot re-enter the caller");
            assertEquals(0, vm.nioReactorCount());
        } finally {
            vm.close();
        }

        assertTrue(readiness.isClosed());
        assertTrue(readiness.awaitStopped(1, TimeUnit.SECONDS));
        assertEquals(0, readiness.reactorCount(),
                "OresVM.close must return only after the selector retires");
    }

    @Test
    void oneCarrierPollsReadinessWhileCooperativeWorkKeepsItsQueueHot() throws Exception {
        Pipe pipe = Pipe.open();
        try (OresVM vm = OresVM.createConfigured(Runnable::run, null, null, "1");
                var source = pipe.source();
                var sink = pipe.sink()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var readiness = vm.nioReadiness();
            OresFuture<Integer> readable = readiness.watch(source, SelectionKey.OP_READ);
            OresFuture<Integer> busy = vm.rootScheduler().start(new OresScheduler.Task<>() {
                private int turns;

                @Override public OresScheduler.Step<Integer> resume(OresScheduler.Resume resume)
                        throws InterruptedException {
                    if (++turns == 1) {
                        entered.countDown();
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    }
                    if (readable.isDone()) return OresScheduler.done(turns);
                    return OresScheduler.cooperate();
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                sink.write(ByteBuffer.wrap(new byte[]{9}));
                assertFalse(readable.isDone(), "the guest carrier still holds its turn");
            } finally {
                release.countDown();
            }
            assertEquals(SelectionKey.OP_READ, readable.get(5, TimeUnit.SECONDS));
            assertTrue(busy.get(5, TimeUnit.SECONDS) <= LocalityCarrierPool.SHARED_CHECK_INTERVAL + 1);
        }
    }

    @Test
    void socketReadAndWriteWatchesRetireIndependently() throws Exception {
        try (OresVM vm = OresVM.createConfigured(Runnable::run, null, null, "1");
                var server = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
                var peer = SocketChannel.open(server.getLocalAddress());
                var accepted = server.accept()) {
            var readiness = vm.nioReadiness();
            OresFuture<Integer> read = readiness.watchDirection(accepted, SelectionKey.OP_READ, 0);
            OresFuture<Integer> write = readiness.watchDirection(accepted, SelectionKey.OP_WRITE, 0);
            assertEquals(SelectionKey.OP_WRITE, write.get(5, TimeUnit.SECONDS));
            assertFalse(read.isDone());
            assertInstanceOf(IllegalStateException.class, assertThrows(ExecutionException.class,
                    () -> readiness.watchDirection(accepted, SelectionKey.OP_READ, 0)
                            .get(5, TimeUnit.SECONDS)).getCause());
            assertTrue(read.cancel(false));

            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20);
            OresFuture<Integer> timedRead = readiness.watchDirection(
                    accepted, SelectionKey.OP_READ, deadline);
            assertInstanceOf(InterruptedByTimeoutException.class, assertThrows(ExecutionException.class,
                    () -> timedRead.get(5, TimeUnit.SECONDS)).getCause());

            OresFuture<Integer> rearmed = readiness.watchDirection(accepted, SelectionKey.OP_READ, 0);
            peer.write(ByteBuffer.wrap(new byte[]{27}));
            assertEquals(SelectionKey.OP_READ, rearmed.get(5, TimeUnit.SECONDS));
            assertEquals(0, readiness.pendingCount());
        }
    }

    @Test
    void vmCloseFromNioWorkerIsRejectedBeforeShutdownBegins() throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        try {
            IllegalStateException failure = assertThrows(
                    IllegalStateException.class,
                    () -> OresVM.runAsNioWorker(vm::close));
            assertTrue(failure.getMessage().contains("outside actor"));
            assertTrue(vm.started(),
                    "rejected self-join must not poison VM lifecycle state");
        } finally {
            vm.close();
        }
    }
}
