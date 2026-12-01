package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
final class OresVMCarrierTimerTest {
    @Test
    void earlierTimerInterruptsSelectorWithoutConsumingSocketReadiness() throws Exception {
        Pipe pipe = Pipe.open();
        try (var vm = OresVM.createConfigured(Runnable::run, null, null, "1");
                var source = pipe.source(); var sink = pipe.sink()) {
            Thread worker = rootWorker(vm);
            var clock = vm.nioReadiness().timerClock();
            var longTimer = vm.guestTimers().afterNanos(TimeUnit.HOURS.toNanos(1));
            var readable = vm.nioReadiness().watch(source, SelectionKey.OP_READ);
            // Hold the peer silent until the sole worker has entered its
            // original Selector sleep with the far-future alarm.
            awaitStack(worker, NioReadinessGroup.class, "select");

            var fired = new CompletableFuture<Thread>();
            long start = System.nanoTime();
            long delay = TimeUnit.MILLISECONDS.toNanos(15);
            clock.armAfter(delay, () -> {
                try {
                    assertTrue(System.nanoTime() - start >= delay);
                    assertTrue(MonotonicTimerDriver.settlingTimer());
                    assertNull(OresScheduler.current());
                    assertFalse(OresVM.onNioWorker());
                    assertThrows(IllegalStateException.class, vm::close);
                    fired.complete(Thread.currentThread());
                } catch (Throwable failure) {
                    fired.completeExceptionally(failure);
                }
            });
            assertSame(worker, fired.get(5, TimeUnit.SECONDS));
            assertFalse(longTimer.isDone());
            assertFalse(readable.isDone());
            assertEquals(1, vm.nioReadiness().pendingCount());

            sink.write(ByteBuffer.wrap(new byte[] {42}));
            assertEquals(SelectionKey.OP_READ, readable.get(5, TimeUnit.SECONDS));
            assertTrue(longTimer.cancel(false));
            assertEquals(0, clock.outstanding());
        }
    }

    @Test
    void firstSocketWatchWakesTimerOnlyParkAndCloseCancelsTheTimer() throws Exception {
        Pipe pipe = Pipe.open();
        try (var vm = OresVM.createConfigured(Runnable::run, null, null, "1");
                var source = pipe.source(); var sink = pipe.sink()) {
            Thread worker = rootWorker(vm);
            var longTimer = vm.guestTimers().afterNanos(TimeUnit.HOURS.toNanos(1));
            var readiness = vm.nioReadiness();
            awaitStack(worker, NioReadinessGroup.class, "pollShared");
            awaitStack(worker, java.util.concurrent.locks.LockSupport.class, "parkNanos");

            var readable = readiness.watch(source, SelectionKey.OP_READ);
            sink.write(ByteBuffer.wrap(new byte[] {7}));
            assertEquals(SelectionKey.OP_READ, readable.get(5, TimeUnit.SECONDS));
            assertFalse(longTimer.isDone());

            vm.close();
            assertThrows(CancellationException.class, () -> longTimer.get(5, TimeUnit.SECONDS));
            assertEquals(0, readiness.timerClock().outstanding());
            assertTrue(worker.join(Duration.ofSeconds(1)));
        }
    }

    @Test
    void hotWorkerChecksTimersBeforeItsNextCooperativeTurn() throws Exception {
        try (var vm = OresVM.createConfigured(Runnable::run, null, null, "1")) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var fired = new CompletableFuture<Void>();
            var busy = vm.rootScheduler().start(new OresScheduler.Task<Integer>() {
                private int turns;

                @Override
                public OresScheduler.Step<Integer> resume(OresScheduler.Resume resume)
                        throws InterruptedException {
                    if (++turns == 1) {
                        entered.countDown();
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    }
                    if (fired.isDone()) return OresScheduler.done(turns);
                    return OresScheduler.cooperate();
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                vm.nioReadiness().timerClock().armAfter(0, () -> fired.complete(null));
                assertFalse(fired.isDone());
            } finally {
                release.countDown();
            }
            assertEquals(2, busy.get(5, TimeUnit.SECONDS));
        }
    }

    private static Thread rootWorker(OresVM vm) throws Exception {
        return vm.rootScheduler().startSync(Thread::currentThread).get(5, TimeUnit.SECONDS);
    }

    private static void awaitStack(Thread worker, Class<?> owner, String method) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
                    frame.getClassName().equals(owner.getName())
                            && frame.getMethodName().equals(method))) return;
            Thread.sleep(1);
        } while (System.nanoTime() - deadline < 0);
        fail("worker did not enter " + owner.getSimpleName() + "." + method);
    }
}
