package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.graalvm.polyglot.Context;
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

    @Test
    void taskAndScopeDeadlinesWaitForTheCarrierAndLeaveSharedWaitsAlone() throws Exception {
        try (var vm = OresVM.createConfigured(Runnable::run, null, null, "1")) {
            var root = vm.rootScheduler();
            try (var scope = root.newTaskScope()) {
                var shared = new OresFuture<Void>();
                var started = new CountDownLatch(2);
                OresScheduler.Task<Void> waiter = resume -> {
                    started.countDown();
                    return OresScheduler.await(shared);
                };
                var direct = root.startTracked(waiter);
                var child = scope.startTask(waiter);
                assertTrue(started.await(5, TimeUnit.SECONDS));

                var occupied = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var blocker = root.startSync(() -> {
                    occupied.countDown();
                    return release.await(5, TimeUnit.SECONDS);
                });
                try {
                    assertTrue(occupied.await(5, TimeUnit.SECONDS));
                    assertTrue(SourceTaskHandles.cancelAfter(vm.guestTimers(), direct, 15));
                    SourceTaskHandles.cancelScopeAfter(vm.guestTimers(), scope, 15);
                    assertEquals(2, vm.nioReadiness().timerClock().outstanding());
                    assertThrows(TimeoutException.class,
                            () -> scope.getDone().get(100, TimeUnit.MILLISECONDS));
                    assertFalse(direct.isCancellationRequested());
                    assertFalse(scope.isCancellationRequested());
                } finally {
                    release.countDown();
                }

                assertTrue(blocker.get(5, TimeUnit.SECONDS));
                var directOutcome = assertInstanceOf(TaskHandle.Cancelled.class,
                        direct.getDone().get(5, TimeUnit.SECONDS));
                assertEquals("timeout", directOutcome.reason());
                scope.getDone().get(5, TimeUnit.SECONDS);
                var scopeOutcome = assertInstanceOf(TaskHandle.Cancelled.class,
                        child.getDone().get(5, TimeUnit.SECONDS));
                assertEquals("timeout", scopeOutcome.reason());
                assertFalse(shared.isDone(), "the tasks did not own the awaited producer");
                assertEquals(0, vm.nioReadiness().timerClock().outstanding());
            }
        }
    }

    @Test
    void normalTaskAndScopeRetirementDisarmLongDeadlines() throws Exception {
        try (var vm = OresVM.createConfigured(Runnable::run, null, null, "1")) {
            var root = vm.rootScheduler();
            try (var scope = root.newTaskScope()) {
                var ready = new OresFuture<Integer>();
                OresScheduler.Task<Integer> task = resume -> resume.initial()
                        ? OresScheduler.await(ready) : OresScheduler.done((Integer) resume.value());
                var direct = root.startTracked(task);
                var child = scope.startTask(task);
                long millis = TimeUnit.HOURS.toMillis(1);
                assertTrue(SourceTaskHandles.cancelAfter(vm.guestTimers(), direct, millis));
                SourceTaskHandles.cancelScopeAfter(vm.guestTimers(), scope, millis);
                scope.seal();
                assertEquals(2, vm.nioReadiness().timerClock().outstanding());
                ready.completeFromRuntime(42);

                assertEquals(42, direct.result().get(5, TimeUnit.SECONDS));
                assertEquals(42, child.result().get(5, TimeUnit.SECONDS));
                scope.getDone().get(5, TimeUnit.SECONDS);
                var afterCallbacks = root.startSync(vm.nioReadiness().timerClock()::outstanding);
                assertEquals(0, afterCallbacks.get(5, TimeUnit.SECONDS));
                assertFalse(scope.isCancellationRequested());
            }
        }
    }

    @Test
    void realHttpDeadlineWaitsForAVmCarrierAndRetiresTheExchange() throws Exception {
        try (Context context = networkContext(); var client = HttpClient.newHttpClient()) {
            OresContext owner = initialize(context);
            OresVM vm = owner.vm();
            var clock = vm.nioReadiness().timerClock();
            try (var server = owner.http().listen("127.0.0.1", 0, 1, 1024, 100)) {
                var root = vm.rootScheduler();
                var occupied = new CountDownLatch(root.parallelism());
                var release = new CountDownLatch(1);
                var turns = new ArrayList<OresFuture<Boolean>>();
                for (int i = 0; i < root.parallelism(); i++) {
                    turns.add(root.startSync(() -> {
                        occupied.countDown();
                        return release.await(10, TimeUnit.SECONDS);
                    }));
                }
                var accepted = server.accept();
                CompletableFuture<HttpResponse<Void>> response;
                OresFuture<Object> completion;
                try {
                    assertTrue(occupied.await(5, TimeUnit.SECONDS));
                    response = get(client, server.port());
                    var exchange = assertInstanceOf(NativeHttp.Exchange.class, accepted.get(5, TimeUnit.SECONDS));
                    completion = exchange.completion();
                    assertEquals(1, clock.outstanding());
                    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (clock.nanosUntilAlarm() > 0 && System.nanoTime() - limit < 0) Thread.sleep(1);
                    assertEquals(0, clock.nanosUntilAlarm());
                    assertFalse(completion.isDone());
                    assertFalse(response.isDone());
                } finally {
                    release.countDown();
                }
                for (var turn : turns) assertTrue(turn.get(5, TimeUnit.SECONDS));
                assertEquals(504, response.get(5, TimeUnit.SECONDS).statusCode());
                assertEquals(504L, completion.get(5, TimeUnit.SECONDS));
                assertEquals(0, server.active());
                assertEquals(0, clock.outstanding());
            }
        }
    }

    @Test
    void normalHttpResponseAndShutdownRevokeLongVmDeadlines() throws Exception {
        try (Context context = networkContext(); var client = HttpClient.newHttpClient()) {
            OresContext owner = initialize(context);
            var clock = owner.vm().nioReadiness().timerClock();
            try (var server = owner.http().listen("127.0.0.1", 0, 1, 1024, 300_000)) {
                var accepted = server.accept();
                var response = get(client, server.port());
                var exchange = assertInstanceOf(NativeHttp.Exchange.class, accepted.get(5, TimeUnit.SECONDS));
                var done = exchange.completion();
                assertEquals(1, clock.outstanding());
                exchange.respond(200, "text/plain", "ok").get(5, TimeUnit.SECONDS);
                assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
                assertEquals(200L, done.get(5, TimeUnit.SECONDS));
                assertEquals(0, clock.outstanding());

                var next = server.accept();
                var interrupted = get(client, server.port());
                try {
                    assertInstanceOf(NativeHttp.Exchange.class, next.get(5, TimeUnit.SECONDS));
                    assertEquals(1, clock.outstanding());
                    server.shutdown(0).get(5, TimeUnit.SECONDS);
                    assertEquals(0, server.active());
                    assertEquals(0, clock.outstanding());
                } finally {
                    interrupted.cancel(true);
                }
            }
        }
    }

    private static Context networkContext() {
        return IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK)
                .restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of()).build();
    }

    private static OresContext initialize(Context context) {
        context.initialize(OresLanguage.ID);
        context.enter();
        try {
            return OresContext.get(null);
        } finally {
            context.leave();
        }
    }

    private static CompletableFuture<HttpResponse<Void>> get(HttpClient client, int port) {
        return client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                        .timeout(Duration.ofSeconds(12)).GET().build(),
                HttpResponse.BodyHandlers.discarding());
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
