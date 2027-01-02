package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.InterruptedByTimeoutException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
final class NioReadinessGroupTest {
    @Test
    void constructionIsColdAndInvalidWatchDoesNotStartReactor() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(2, 4);
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            assertEquals(0, group.reactorCount());
            OresFuture<Integer> invalid = group.watch(source, SelectionKey.OP_WRITE);
            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> invalid.get(2, TimeUnit.SECONDS));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            assertEquals(0, group.reactorCount());
            assertEquals(0, group.pendingCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void oneShotReadinessStartsLazilyAndRetiresExactlyOnce() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(4, 8);
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            OresFuture<Integer> ready = group.watch(source, SelectionKey.OP_READ);
            assertEquals(1, group.pendingCount());

            sink.write(ByteBuffer.wrap(new byte[] { 1 }));
            int mask = ready.get(5, TimeUnit.SECONDS);

            assertNotEquals(0, mask & SelectionKey.OP_READ);
            assertEquals(0, group.pendingCount());
            assertEquals(1, group.reactorCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
        assertEquals(0, group.reactorCount());
    }

    @Test
    void duplicateChannelAndGlobalCapacityFailClosed() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(1, 4);
        Pipe first = Pipe.open();
        Pipe second = Pipe.open();
        try (Pipe.SourceChannel firstSource = first.source();
             Pipe.SinkChannel firstSink = first.sink();
             Pipe.SourceChannel secondSource = second.source();
             Pipe.SinkChannel secondSink = second.sink()) {
            OresFuture<Integer> admitted =
                    group.watch(firstSource, SelectionKey.OP_READ);

            OresFuture<Integer> duplicate =
                    group.watch(firstSource, SelectionKey.OP_READ);
            ExecutionException duplicateFailure = assertThrows(
                    ExecutionException.class,
                    () -> duplicate.get(2, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class,
                    duplicateFailure.getCause());

            OresFuture<Integer> saturated =
                    group.watch(secondSource, SelectionKey.OP_READ);
            ExecutionException capacityFailure = assertThrows(
                    ExecutionException.class,
                    () -> saturated.get(2, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class,
                    capacityFailure.getCause());

            assertTrue(admitted.cancel(false));
            assertTrue(admitted.isCancelled());
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS),
                    "cancellation must retire channel ownership");
            assertEquals(0, group.pendingCount());

            OresFuture<Integer> rearmed =
                    group.watch(firstSource, SelectionKey.OP_READ);
            assertFalse(rearmed.isDone(),
                    "the same channel must be reusable after cancellation retirement");
            assertTrue(rearmed.cancel(false));
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void reactorCompletionCanImmediatelyRearmSameChannel() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(4, 8);
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            OresFuture<Integer> first = group.watch(source, SelectionKey.OP_READ);
            CompletableFuture<OresFuture<Integer>> next = new CompletableFuture<>();
            // Runtime plumbing only: publish a new registration, never guest code.
            // The first pipe byte is not written until this waiter is installed.
            first.whenCompleteRuntime((mask, failure) -> {
                if (failure != null) {
                    next.completeExceptionally(failure);
                    return;
                }
                try {
                    next.complete(group.watch(source, SelectionKey.OP_READ));
                } catch (Throwable error) {
                    next.completeExceptionally(error);
                }
            });
            sink.write(ByteBuffer.wrap(new byte[] { 1 }));
            assertNotEquals(0, first.get(5, TimeUnit.SECONDS) & SelectionKey.OP_READ);
            OresFuture<Integer> second = next.get(5, TimeUnit.SECONDS);
            // The unread byte is still ready; the new watch must not see the
            // cancelled SelectionKey of the old watch or lose the wakeup.
            assertNotEquals(0, second.get(5, TimeUnit.SECONDS) & SelectionKey.OP_READ);
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
            assertEquals(0, group.pendingCount());
            assertEquals(1, group.reactorCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void repeatedReadinessAndRearmKeepsBothChannelsLive() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(4, 8);
        Pipe a = Pipe.open();
        Pipe b = Pipe.open();
        try (Pipe.SourceChannel aSource = a.source();
             Pipe.SinkChannel aSink = a.sink();
             Pipe.SourceChannel bSource = b.source();
             Pipe.SinkChannel bSink = b.sink()) {
            aSink.write(ByteBuffer.wrap(new byte[] { 1 }));
            bSink.write(ByteBuffer.wrap(new byte[] { 2 }));
            for (int i = 0; i < 128; i++) {
                OresFuture<Integer> first = group.watch(aSource, SelectionKey.OP_READ);
                OresFuture<Integer> second = group.watch(bSource, SelectionKey.OP_READ);
                assertNotEquals(0, first.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
                assertNotEquals(0, second.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
            }
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
            assertEquals(0, group.pendingCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void nioAwaitReleasesOnlyCarrierAndPreservesExecutionAcrossTwoResumes() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(4, 8);
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink();
             OresScheduler scheduler = new OresScheduler(1, 16)) {
            AtomicInteger phase = new AtomicInteger();
            AtomicReference<ExecutionContext> context = new AtomicReference<>();
            AtomicLong dispatch = new AtomicLong();
            CountDownLatch suspended = new CountDownLatch(1);
            OresFuture<Integer> result = scheduler.start(resume -> {
                int turn = phase.getAndIncrement();
                assertSame(scheduler, OresScheduler.current());
                assertFalse(OresVM.onNioWorker(),
                        "reactor must never execute scheduler continuation");
                long currentDispatch = OresScheduler.currentDispatchId();
                assertNotEquals(0L, currentDispatch);
                if (turn == 0) {
                    assertTrue(resume.initial());
                    context.set(OresScheduler.currentExecutionContext());
                    assertNotNull(context.get());
                    dispatch.set(currentDispatch);
                    OresFuture<Integer> watch = group.watch(source, SelectionKey.OP_READ);
                    suspended.countDown();
                    return OresScheduler.await(watch);
                }
                assertFalse(resume.initial());
                assertNull(resume.failure());
                assertEquals(SelectionKey.OP_READ, resume.value());
                assertSame(context.get(), OresScheduler.currentExecutionContext());
                assertNotEquals(dispatch.getAndSet(currentDispatch), currentDispatch);
                if (turn == 1) {
                    return OresScheduler.await(group.watch(source, SelectionKey.OP_READ));
                }
                assertEquals(2, turn, "each readiness must resume exactly once");
                return OresScheduler.done(42);
            });
            assertTrue(suspended.await(5, TimeUnit.SECONDS));
            OresFuture<Integer> peer = scheduler.start(resume -> {
                assertNotSame(context.get(), OresScheduler.currentExecutionContext());
                return OresScheduler.done(7);
            });
            assertEquals(7, peer.get(5, TimeUnit.SECONDS),
                    "unresolved I/O must release the only carrier");
            assertFalse(result.isDone());
            sink.write(ByteBuffer.wrap(new byte[] { 1 }));
            assertEquals(42, result.get(5, TimeUnit.SECONDS));
            assertEquals(3, phase.get());
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
            assertEquals(0, group.pendingCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void closeFailsPendingWatchAndPhysicallyStopsReactor() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(2, 4);
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            OresFuture<Integer> pending =
                    group.watch(source, SelectionKey.OP_READ);

            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
            assertEquals(0, group.pendingCount());
            assertEquals(0, group.reactorCount());

            ExecutionException failure = assertThrows(
                    ExecutionException.class,
                    () -> pending.get(2, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class,
                    failure.getCause());

            OresFuture<Integer> afterClose =
                    group.watch(source, SelectionKey.OP_READ);
            ExecutionException closedFailure = assertThrows(
                    ExecutionException.class,
                    () -> afterClose.get(2, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class,
                    closedFailure.getCause());
        } finally {
            group.close();
        }
    }

    @Test
    void stalledReadDoesNotStarvePeerAndCancelledWatchCannotConsumeLaterReadiness() throws Exception {
        int completed = 0;
        int[] capacities = {4, 8};
        for (int capacity : capacities) {
            completed += verifyStalledReadAndRearm(capacity);
        }
        assertEquals(128, completed);
        System.out.println("JAVA_NIO_STALLED_PEER_REARM_PASS peers=" + completed
                + " profiles=" + capacities.length);
    }

    private static int verifyStalledReadAndRearm(int commandCapacity) throws Exception {
        NioReadinessGroup group = new NioReadinessGroup(2, commandCapacity);
        int completed = 0;
        Pipe stalled = Pipe.open();
        Pipe peer = Pipe.open();
        try (Pipe.SourceChannel stalledSource = stalled.source();
             Pipe.SinkChannel stalledSink = stalled.sink();
             Pipe.SourceChannel peerSource = peer.source();
             Pipe.SinkChannel peerSink = peer.sink()) {
            OresFuture<Integer> old = group.watch(stalledSource, SelectionKey.OP_READ);
            // Neither producer nor peer uses timing sleeps: an unread byte
            // makes the peer level-triggered while stalled remains unready.
            peerSink.write(ByteBuffer.wrap(new byte[] { 7 }));
            for (int i = 0; i < 64; i++) {
                OresFuture<Integer> next = group.watch(peerSource, SelectionKey.OP_READ);
                assertNotEquals(0, next.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
                assertFalse(old.isDone(), "peer progress must not settle stalled watch");
                assertEquals(1, group.pendingCount(), "peer credit must retire");
                completed++;
            }
            assertTrue(old.cancel(false));
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
            OresFuture<Integer> replacement = group.watch(stalledSource, SelectionKey.OP_READ);
            assertFalse(replacement.isDone(), "old cancellation cannot settle new watch");
            stalledSink.write(ByteBuffer.wrap(new byte[] { 9 }));
            assertNotEquals(0, replacement.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
            assertTrue(old.isCancelled(), "late readiness cannot change cancelled result");
            assertTrue(group.awaitIdle(5, TimeUnit.SECONDS));
            assertEquals(0, group.pendingCount());
        } finally {
            group.close();
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
        return completed;
    }
    @Test
    void duplexInterestsRetireIndependentlyAndTimeoutAllowsRearm() throws Exception {
        NioReadinessGroup group = new NioReadinessGroup();
        try (group; ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel client = SocketChannel.open(listener.getLocalAddress());
                    SocketChannel server = listener.accept()) {
                OresFuture<Integer> read = group.watchDirection(server, SelectionKey.OP_READ, 0);
                OresFuture<Integer> write = group.watchDirection(server, SelectionKey.OP_WRITE, 0);
                assertEquals(SelectionKey.OP_WRITE, write.get(5, TimeUnit.SECONDS));
                assertFalse(read.isDone(), "writable readiness must leave a read armed");
                client.write(ByteBuffer.wrap(new byte[] { 1 }));
                assertEquals(SelectionKey.OP_READ, read.get(5, TimeUnit.SECONDS));
                assertEquals(1, server.read(ByteBuffer.allocate(1)));

                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
                OresFuture<Integer> timed = group.watchDirection(server, SelectionKey.OP_READ, deadline);
                var expired = assertThrows(ExecutionException.class, () -> timed.get(5, TimeUnit.SECONDS));
                assertInstanceOf(InterruptedByTimeoutException.class, expired.getCause());
                OresFuture<Integer> rearmed = group.watchDirection(server, SelectionKey.OP_READ, 0);
                client.write(ByteBuffer.wrap(new byte[] { 2 }));
                assertEquals(SelectionKey.OP_READ, rearmed.get(5, TimeUnit.SECONDS));
            }
        } finally {
            assertTrue(group.awaitStopped(5, TimeUnit.SECONDS));
        }
    }
}
