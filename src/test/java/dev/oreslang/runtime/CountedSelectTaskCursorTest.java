package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
final class CountedSelectTaskCursorTest {
    @Test void schedulerIdentitySurvivesResumesAndRejectsForeignTask() throws Exception {
        var channel = new ChannelRuntime.Channel<Long>(2);
        var producer = new OresFuture<Long>();
        var armed = new CountDownLatch(1);
        var cursor = new AtomicReference<CountedSelectReadCursor>();
        var domain = new AtomicReference<Object>();
        try (var scheduler = new OresScheduler(2)) {
            var task = scheduler.<List<Long>>startTracked(resume -> {
                if (resume.initial()) {
                    domain.set(OresScheduler.currentTaskDomain());
                    var c = CountedSelectReadCursor.taskOwnedOrdered(3,
                            List.of(ChannelRuntime.read(channel), ChannelRuntime.await(producer)),
                            ChannelRuntime.SelectPolicy.FAIR);
                    cursor.set(c);
                    var ready = c.beginTaskRound();
                    armed.countDown();
                    return OresScheduler.await(ready);
                }
                assertSame(domain.get(), OresScheduler.currentTaskDomain());
                var c = cursor.get();
                assertTrue(c.retireRound());
                if (c.state() == CountedSelectReadCursor.State.SUCCESS)
                    return OresScheduler.done(c.result());
                return OresScheduler.await(c.beginTaskRound());
            });
            assertTrue(armed.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, cursor.get()::state);
            var foreign = scheduler.startTracked(resume -> {
                assertThrows(IllegalStateException.class, cursor.get()::state);
                return OresScheduler.done(1);
            });
            assertEquals(1, foreign.result().get(5, TimeUnit.SECONDS));
            assertTrue(channel.tryWrite(10L));
            assertTrue(producer.completeFromRuntime(20L));
            assertTrue(channel.tryWrite(30L));
            assertEquals(List.of(10L,20L,30L), task.result().get(5, TimeUnit.SECONDS));
            assertInstanceOf(TaskHandle.Success.class, task.getDone().get(5, TimeUnit.SECONDS));
            assertEquals(0, channel.pendingRegistrations());
            assertEquals(0, producer.pendingRuntimeWaiterCount());
        }
    }

    @Test void actorTrackedCursorStopRevokesRoundAndFencesForeignTask() throws Exception {
        var channel = new ChannelRuntime.Channel<Long>(1);
        var producer = new OresFuture<Long>();
        var armed = new CountDownLatch(1);
        var handle = new AtomicReference<TaskHandle<Integer>>();
        var cursor = new AtomicReference<CountedSelectReadCursor>();
        try (var runtime = new ActorRuntime()) {
            var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                handle.set(runtime.startTrackedActorTask(resume -> {
                    if (!resume.initial()) throw new AssertionError("stopped actor resumed guest");
                    var c = CountedSelectReadCursor.taskOwnedOrdered(2,
                            List.of(ChannelRuntime.read(channel), ChannelRuntime.await(producer)),
                            ChannelRuntime.SelectPolicy.FAIR);
                    cursor.set(c);
                    var ready = c.beginTaskRound();
                    armed.countDown();
                    return OresScheduler.await(ready);
                }));
            });
            actor.send("start");
            assertTrue(armed.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, cursor.get()::state);
            assertEquals(1, channel.pendingRegistrations());
            assertEquals(1, producer.pendingRuntimeWaiterCount());
            actor.stop();
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, channel.pendingRegistrations());
            assertEquals(0, producer.pendingRuntimeWaiterCount());
            assertFalse(producer.isDone());
            assertTrue(producer.completeFromRuntime(42L));
            assertTrue(channel.tryWrite(7L));
            assertEquals(7L, channel.tryRead().orElseThrow());
            assertInstanceOf(TaskHandle.Cancelled.class, handle.get().getDone().get(5, TimeUnit.SECONDS));
        }
    }

    @Test void abandonedTrackedTaskRevokesRoundBeforeDoneWithoutCancellingProducer() throws Exception {
        var channel = new ChannelRuntime.Channel<Long>(1);
        var producer = new OresFuture<Long>();
        var armed = new CountDownLatch(1);
        try (var scheduler = new OresScheduler(2)) {
            var task = scheduler.startTracked(resume -> {
                if (!resume.initial()) throw new AssertionError("cancelled task resumed");
                var c = CountedSelectReadCursor.taskOwnedOrdered(2,
                        List.of(ChannelRuntime.read(channel), ChannelRuntime.await(producer)),
                        ChannelRuntime.SelectPolicy.FAIR);
                var ready = c.beginTaskRound();
                assertFalse(ready.cancel(false), "receipt must be observation only");
                armed.countDown();
                return OresScheduler.await(ready);
            });
            assertTrue(armed.await(5, TimeUnit.SECONDS));
            assertEquals(1, channel.pendingRegistrations());
            assertEquals(1, producer.pendingRuntimeWaiterCount());
            assertTrue(task.cancel());
            assertInstanceOf(TaskHandle.Cancelled.class, task.getDone().get(5, TimeUnit.SECONDS));
            assertEquals(0, channel.pendingRegistrations());
            assertEquals(0, producer.pendingRuntimeWaiterCount());
            assertFalse(producer.isDone());
            assertTrue(channel.tryWrite(42L));
            assertEquals(42L, channel.tryRead().orElseThrow());
        }
    }

    @Test void mixedArmProjectionsFollowLexicalOccurrencesAfterAliasRetirement() throws Exception {
        var a = new ChannelRuntime.Channel<Long>(2);
        var b = new ChannelRuntime.Channel<Long>(1);
        assertTrue(a.tryWrite(1L)); assertTrue(a.tryWrite(4L));
        assertTrue(b.tryWrite(3L));
        var f = OresFuture.completed(2L);
        var aCase = ChannelRuntime.read(a);
        var selection = new AtomicReference<CountedTaskSelection>();
        try (var scheduler = new OresScheduler(2)) {
            var task = scheduler.<List<Long>>startTracked(resume -> {
                if (resume.initial()) {
                    var cursor = new CountedTaskSelection(4,
                            List.of(aCase, ChannelRuntime.await(f), ChannelRuntime.read(b),
                                    aCase, ChannelRuntime.await(f)),
                            ChannelRuntime.SelectPolicy.FAIR,
                            List.of(v -> v + 10, v -> v + 20, v -> v + 30,
                                    v -> v + 40, v -> { throw new AssertionError("retired alias"); }));
                    selection.set(cursor);
                    return OresScheduler.await(cursor.begin());
                }
                var cursor = selection.get();
                if (cursor.retire()) return OresScheduler.done(cursor.result());
                return OresScheduler.await(cursor.begin());
            });
            assertEquals(List.of(11L,22L,33L,44L), task.result().get(5, TimeUnit.SECONDS));
            assertInstanceOf(TaskHandle.Success.class, task.getDone().get(5, TimeUnit.SECONDS));
            assertEquals(0, a.pendingRegistrations());
            assertEquals(0, b.pendingRegistrations());
            assertEquals(0, f.pendingRuntimeWaiterCount());
        }
    }

    @Test void mismatchedArmProjectionsFailBeforeRegistration() throws Exception {
        var channel = new ChannelRuntime.Channel<Long>(1);
        try (var scheduler = new OresScheduler(2)) {
            var task = scheduler.startTracked(resume -> {
                assertThrows(IllegalStateException.class, () -> new CountedTaskSelection(1,
                        List.of(ChannelRuntime.read(channel)), ChannelRuntime.SelectPolicy.FAIR,
                        List.<java.util.function.LongUnaryOperator>of()));
                assertEquals(0, channel.pendingRegistrations());
                return OresScheduler.done(1);
            });
            assertEquals(1, task.result().get(5, TimeUnit.SECONDS));
        }
    }

    @Test void projectionFailureRetiresLosersAndNeverConsumesNextPayload() throws Exception {
        var channel = new ChannelRuntime.Channel<Long>(2);
        assertTrue(channel.tryWrite(10L)); assertTrue(channel.tryWrite(20L));
        var producer = new OresFuture<Long>();
        var selected = new AtomicReference<CountedSelectReadCursor>();
        var error = new AssertionError("projection failure");
        try (var scheduler = new OresScheduler(2)) {
            var task = scheduler.startTracked(resume -> {
                if (resume.initial()) {
                    var cursor = CountedSelectReadCursor.taskOwnedOrdered(2,
                            List.of(ChannelRuntime.read(channel), ChannelRuntime.await(producer)),
                            ChannelRuntime.SelectPolicy.PRIORITY);
                    cursor.setTaskArmProjections(List.of(v -> { throw error; }, v -> v));
                    selected.set(cursor);
                    return OresScheduler.await(cursor.beginTaskRound());
                }
                var cursor = selected.get();
                assertTrue(cursor.retireRound());
                assertEquals(CountedSelectReadCursor.State.FAILED, cursor.state());
                assertSame(error, cursor.failure());
                assertThrows(IllegalStateException.class, cursor::result);
                assertThrows(IllegalStateException.class, cursor::beginTaskRound);
                return OresScheduler.done(42);
            });
            assertEquals(42, task.result().get(5, TimeUnit.SECONDS));
            assertEquals(0, channel.pendingRegistrations());
            assertEquals(0, producer.pendingRuntimeWaiterCount());
            assertFalse(producer.isDone());
            assertEquals(20L, channel.tryRead().orElseThrow());
            assertTrue(producer.completeFromRuntime(22L));
        }
    }


    @Test void lateProjectionFailureDiscardsPrefixAndPreservesPeerSources() throws Exception {
        try (var scheduler = new OresScheduler(2)) {
            for (int round = 0; round < 128; round++) {
                var a = new ChannelRuntime.Channel<Long>(3);
                var b = new ChannelRuntime.Channel<Long>(2);
                var f = OresFuture.completed(Long.MIN_VALUE);
                var pending = new OresFuture<Long>();
                assertTrue(a.tryWrite(7L)); assertTrue(a.tryWrite(9L)); assertTrue(b.tryWrite(33L));
                var cursor = new AtomicReference<CountedSelectReadCursor>();
                var first = new java.util.concurrent.atomic.AtomicInteger();
                var failed = new java.util.concurrent.atomic.AtomicInteger();
                var losers = new java.util.concurrent.atomic.AtomicInteger();
                var error = new ArithmeticException("checked negation overflow");
                java.util.function.LongUnaryOperator loser = v -> { losers.incrementAndGet(); return v; };
                var task = scheduler.startTracked(resume -> {
                    if (resume.initial()) {
                        var c = CountedSelectReadCursor.taskOwnedOrdered(3,
                                List.of(ChannelRuntime.read(a),ChannelRuntime.await(f),ChannelRuntime.read(b),
                                        ChannelRuntime.await(f),ChannelRuntime.await(pending)),ChannelRuntime.SelectPolicy.FAIR);
                        c.setTaskArmProjections(List.of(v -> { first.incrementAndGet(); return v; }, v -> {
                            failed.incrementAndGet(); assertEquals(Long.MIN_VALUE,v);
                            assertEquals(0,a.pendingRegistrations()+b.pendingRegistrations()+f.pendingRuntimeWaiterCount()+pending.pendingRuntimeWaiterCount());
                            throw error;
                        },loser,loser,loser));
                        cursor.set(c);
                        return OresScheduler.await(c.beginTaskRound());
                    }
                    var c = cursor.get();
                    assertTrue(c.retireRound());
                    if(c.state()==CountedSelectReadCursor.State.FAILED) {
                        assertSame(error,c.failure());
                        assertThrows(IllegalStateException.class,c::result);
                        assertThrows(IllegalStateException.class,c::beginTaskRound);
                        return OresScheduler.done(42);
                    }
                    assertEquals(CountedSelectReadCursor.State.READY,c.state());
                    assertThrows(IllegalStateException.class,c::result);
                    return OresScheduler.await(c.beginTaskRound());
                });
                assertEquals(42,task.result().get(5,TimeUnit.SECONDS));
                assertEquals(1,first.get()); assertEquals(1,failed.get()); assertEquals(0,losers.get());
                assertEquals(0,a.pendingRegistrations()+b.pendingRegistrations()+f.pendingRuntimeWaiterCount()+pending.pendingRuntimeWaiterCount());
                assertFalse(pending.isDone()); assertTrue(pending.completeFromRuntime(42L));
                assertEquals(9L,a.tryRead().orElseThrow()); assertEquals(33L,b.tryRead().orElseThrow());
            }
        }
        System.out.println("LATE_PROJECTION_FAILURE_PASS rounds=128");
    }

    @Test void cancelDuringProjectionDoesNotPublishDoneBeforePhysicalExit() throws Exception {
        try (var scheduler = new OresScheduler(2)) {
            for (int round=0; round<32; round++) {
                var channel = new ChannelRuntime.Channel<Long>(2);
                var peer = new OresFuture<Long>();
                assertTrue(channel.tryWrite(7L)); assertTrue(channel.tryWrite(9L));
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var selected = new AtomicReference<CountedSelectReadCursor>();
                var exits = new java.util.concurrent.atomic.AtomicInteger();
                var task = scheduler.startTracked(resume -> {
                    if (resume.initial()) {
                        var cursor = CountedSelectReadCursor.taskOwnedOrdered(1,
                            List.of(ChannelRuntime.read(channel),ChannelRuntime.await(peer)),
                            ChannelRuntime.SelectPolicy.PRIORITY);
                        cursor.setTaskArmProjections(List.of(value -> {
                            entered.countDown();
                            boolean interrupted = false;
                            try {
                                for (;;) {
                                    try {
                                        if (!release.await(5, TimeUnit.SECONDS))
                                            throw new AssertionError("projection release timeout");
                                        break;
                                    } catch (InterruptedException e) { interrupted = true; }
                                }
                                return value;
                            } finally {
                                exits.incrementAndGet();
                                if (interrupted) Thread.currentThread().interrupt();
                            }
                        }, value -> { throw new AssertionError("loser projection"); }));
                        selected.set(cursor);
                        return OresScheduler.await(cursor.beginTaskRound());
                    }
                    assertTrue(selected.get().retireRound());
                    return OresScheduler.done(42);
                });
                try {
                    assertTrue(entered.await(5,TimeUnit.SECONDS));
                    assertTrue(task.cancel());
                    assertFalse(task.getDone().isDone(), "physical projection still running");
                    assertEquals(0,exits.get());
                    assertEquals(0,channel.pendingRegistrations());
                    assertEquals(0,peer.pendingRuntimeWaiterCount());
                    assertFalse(peer.isDone());
                } finally { release.countDown(); }
                assertInstanceOf(TaskHandle.Cancelled.class,task.getDone().get(5,TimeUnit.SECONDS));
                assertEquals(1,exits.get());
                assertEquals(9L,channel.tryRead().orElseThrow());
                assertTrue(peer.completeFromRuntime(42L));
            }
        }
        System.out.println("COUNTED_CANCEL_PROJECTION_PASS rounds=32");
    }

    @Test void actorStopDuringProjectionRetainsPhysicalTurn() throws Exception {
        try (var runtime = new ActorRuntime()) {
            for (int round=0; round<16; round++) {
                var channel = new ChannelRuntime.Channel<Long>(2);
                var peer = new OresFuture<Long>();
                assertTrue(channel.tryWrite(7L)); assertTrue(channel.tryWrite(9L));
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var exits = new java.util.concurrent.atomic.AtomicInteger();
                var handle = new AtomicReference<TaskHandle<Integer>>();
                var stopError = new AtomicReference<Throwable>();
                var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                    var selected = new AtomicReference<CountedSelectReadCursor>();
                    handle.set(runtime.startTrackedActorTask(resume -> {
                        if (resume.initial()) {
                            var c = CountedSelectReadCursor.taskOwnedOrdered(1,
                                List.of(ChannelRuntime.read(channel),ChannelRuntime.await(peer)),
                                ChannelRuntime.SelectPolicy.PRIORITY);
                            c.setTaskArmProjections(List.of(v -> {
                                entered.countDown();
                                boolean interrupted=false;
                                try {
                                    for (;;) {
                                        try {
                                            if (!release.await(5,TimeUnit.SECONDS))
                                                throw new AssertionError("projection release timeout");
                                            break;
                                        } catch (InterruptedException e) { interrupted=true; }
                                    }
                                    return v;
                                } finally {
                                    exits.incrementAndGet();
                                    if (interrupted) Thread.currentThread().interrupt();
                                }
                            },v -> { throw new AssertionError("losing projection"); }));
                            selected.set(c);
                            return OresScheduler.await(c.beginTaskRound());
                        }
                        assertTrue(selected.get().retireRound());
                        return OresScheduler.done(42);
                    }));
                });
                actor.send("start");
                Thread stopper = null;
                try {
                    assertTrue(entered.await(5,TimeUnit.SECONDS));
                    stopper = Thread.startVirtualThread(() -> {
                        try { actor.stop(); } catch (Throwable t) { stopError.set(t); }
                    });
                    // Observe logical cancellation, not a scheduling delay.
                    assertThrows(java.util.concurrent.CancellationException.class,
                        () -> handle.get().result().get(3,TimeUnit.SECONDS));
                    assertFalse(handle.get().getDone().isDone());
                    assertFalse(actor.awaitTermination(1,TimeUnit.MILLISECONDS));
                    assertEquals(0,exits.get());
                    assertEquals(0,channel.pendingRegistrations()+peer.pendingRuntimeWaiterCount());
                    assertFalse(peer.isDone());
                } finally {
                    release.countDown();
                    if (stopper != null) stopper.join(5000);
                }
                assertNull(stopError.get());
                assertTrue(actor.awaitTermination(5,TimeUnit.SECONDS));
                assertInstanceOf(TaskHandle.Cancelled.class,handle.get().getDone().get(5,TimeUnit.SECONDS));
                assertEquals(1,exits.get());
                assertEquals(9L,channel.tryRead().orElseThrow());
                assertTrue(peer.completeFromRuntime(42L));
            }
        }
        System.out.println("ACTOR_STOP_PROJECTION_PASS rounds=16");
    }
}
