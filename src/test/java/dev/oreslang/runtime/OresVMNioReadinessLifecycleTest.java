package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
final class OresVMNioReadinessLifecycleTest {
    @Test
    void vmOwnsLazyReadinessAndClosesReactorBeforeReturning() throws Exception {
        OresVM vm = OresVM.create(Runnable::run);
        NioReadinessGroup readiness = vm.nioReadiness();
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            assertEquals(0, vm.nioReactorCount(),
                    "VM construction must not create a selector thread");

            OresFuture<Integer> ready =
                    readiness.watch(source, SelectionKey.OP_READ);
            sink.write(ByteBuffer.wrap(new byte[] { 7 }));
            int mask = ready.get(5, TimeUnit.SECONDS);

            assertNotEquals(0, mask & SelectionKey.OP_READ);
            assertEquals(1, vm.nioReactorCount());
        } finally {
            vm.close();
        }

        assertTrue(readiness.isClosed());
        assertTrue(readiness.awaitStopped(1, TimeUnit.SECONDS));
        assertEquals(0, readiness.reactorCount(),
                "OresVM.close must return only after the NIO reactor exits");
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

    @Test
    void oneControlCarrierBothRunsTurnsAndPollsTheVmSelector() throws Exception {
        OresVM vm = OresVM.createConfigured(Runnable::run, null, "1");
        var readiness = vm.nioReadiness();
        Pipe pipe = Pipe.open();
        try (Pipe.SourceChannel source = pipe.source();
             Pipe.SinkChannel sink = pipe.sink()) {
            OresFuture<Integer> ready = readiness.watch(source, SelectionKey.OP_READ);
            CompletableFuture<Thread> pollCarrier = new CompletableFuture<>();
            ready.whenCompleteRuntime((mask, failure) -> {
                if (failure != null) pollCarrier.completeExceptionally(failure);
                else if (!OresVM.onNioWorker()) pollCarrier.completeExceptionally(new AssertionError("missing NIO turn marker"));
                else pollCarrier.complete(Thread.currentThread());
            });
            CompletableFuture<Thread> controlCarrier = new CompletableFuture<>();
            vm.executeControl(() -> controlCarrier.complete(Thread.currentThread())).get(2, TimeUnit.SECONDS);
            assertFalse(ready.isDone(), "an idle socket cannot prevent CONTROL work");
            sink.write(ByteBuffer.wrap(new byte[] { 42 }));
            assertNotEquals(0, ready.get(2, TimeUnit.SECONDS) & SelectionKey.OP_READ);
            assertSame(controlCarrier.get(2, TimeUnit.SECONDS), pollCarrier.get(2, TimeUnit.SECONDS));
            assertEquals(1, vm.controlCarrierCount());
        } finally {
            vm.close();
        }
        assertTrue(readiness.isClosed());
    }

    @Test
    void vmDeadlineAndReadinessShareTheExistingControlCarrier() throws Exception {
        OresVM vm = OresVM.createConfigured(Runnable::run, null, "1");
        var readiness = vm.nioReadiness();
        OresFuture<Void> outstanding;
        try {
            long before = System.nanoTime();
            OresFuture<Void> timer = readiness.afterNanos(TimeUnit.MILLISECONDS.toNanos(150));
            CompletableFuture<Thread> timerCarrier = new CompletableFuture<>();
            timer.whenCompleteRuntime((ignored, failure) -> {
                if (failure != null) timerCarrier.completeExceptionally(failure);
                else if (!OresVM.onNioWorker()) timerCarrier.completeExceptionally(new AssertionError("missing carrier poll marker"));
                else timerCarrier.complete(Thread.currentThread());
            });
            OresFuture<Void> cancelled = readiness.afterNanos(TimeUnit.MINUTES.toNanos(1));
            assertTrue(cancelled.cancel(false));
            CompletableFuture<Thread> controlCarrier = new CompletableFuture<>();
            vm.executeControl(() -> controlCarrier.complete(Thread.currentThread())).get(2, TimeUnit.SECONDS);
            timer.get(3, TimeUnit.SECONDS);
            assertTrue(System.nanoTime() - before >= TimeUnit.MILLISECONDS.toNanos(150));
            assertSame(controlCarrier.get(2, TimeUnit.SECONDS), timerCarrier.get(2, TimeUnit.SECONDS));
            assertEquals(1, vm.controlCarrierCount());
            assertTrue(readiness.awaitIdle(2, TimeUnit.SECONDS));
            outstanding = readiness.afterNanos(TimeUnit.MINUTES.toNanos(1));
        } finally {
            vm.close();
        }
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> outstanding.get(2, TimeUnit.SECONDS));
        assertTrue(readiness.awaitIdle(2, TimeUnit.SECONDS));
    }

}
