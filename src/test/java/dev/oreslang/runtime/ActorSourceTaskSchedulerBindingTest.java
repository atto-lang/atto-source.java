package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

final class ActorSourceTaskSchedulerBindingTest {
    private static void awaitCondition(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(2);
        assertTrue(ready.getAsBoolean(), "source task observation timed out");
    }

    @Test
    void nestedFramesSurviveAwaitAndCooperateWithExactTaskIdentity() throws Exception {
        assertNull(OresScheduler.currentActorSourceTaskFrame());
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 8))) {
            var gate = new OresFuture<Integer>();
            var ready = new OresFuture<Integer>();
            ready.completeFromRuntime(9);
            var arenaRef = new AtomicReference<ActorFrameArena>();
            var taskRef = new AtomicReference<ActorSourceTaskFrame>();
            var execution = new AtomicReference<ExecutionContext>();
            var childExecution = new AtomicReference<ExecutionContext>();
            var chainRef = new AtomicReference<ActorCallContinuation>();
            var result = new AtomicReference<OresFuture<Integer>>();
            var child = new AtomicReference<OresFuture<Integer>>();
            var dispatch = new java.util.concurrent.atomic.AtomicLong();
            var turns = new AtomicInteger();
            var actor = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                assertNull(OresScheduler.currentActorSourceTaskFrame());
                if ("stop".equals(message)) { turn.self().stop(); return; }
                var arena = ActorRuntime.currentActorFrameArena();
                arenaRef.set(arena);
                result.set(runtime.startActorTask(resume -> {
                    var frame = OresScheduler.currentActorSourceTaskFrame();
                    assertNotNull(frame);
                    assertSame(arena, frame.arena());
                    var e = OresScheduler.currentExecutionContext();
                    assertSame(e, frame.executionContext());
                    assertEquals(arena.allocationDomain(), e.allocationDomain());
                    int phase = turns.getAndIncrement();
                    var chain = frame.callContinuation();
                    if (phase == 0) {
                        taskRef.set(frame); execution.set(e); chainRef.set(chain);
                        // A nested host CONTROL binding is not the admitted
                        // logical Task. Both ambient capabilities must be hidden.
                        OresScheduler.current().runBound(() -> {
                            assertNull(OresScheduler.currentExecutionContext());
                            assertNull(OresScheduler.currentActorSourceTaskFrame());
                        });
                        assertSame(e, OresScheduler.currentExecutionContext());
                        assertSame(frame, OresScheduler.currentActorSourceTaskFrame());
                        dispatch.set(OresScheduler.currentDispatchId());
                        chain.pushFrame(1, 0, 1, 1);
                        chain.writeLocal(0, 42L);
                        chain.pushFrame(2, 3, 1, 1);
                        chain.writeLocal(0, 17L);
                        child.set(runtime.startActorTask(childResume -> {
                            var childFrame = OresScheduler.currentActorSourceTaskFrame();
                            assertNotSame(frame, childFrame);
                            var ce = OresScheduler.currentExecutionContext();
                            assertEquals(e.id().execution(), ce.parentExecution());
                            childExecution.set(ce);
                            return OresScheduler.done(5);
                        }));
                        return OresScheduler.await(gate);
                    }
                    assertSame(taskRef.get(), frame); assertSame(execution.get(), e);
                    assertSame(chainRef.get(), chain);
                    assertNotEquals(dispatch.getAndSet(OresScheduler.currentDispatchId()),
                            OresScheduler.currentDispatchId());
                    assertEquals(2, chain.depth());
                    assertEquals(17L, chain.readLocal(0));
                    if (phase == 1) return OresScheduler.cooperate();
                    if (phase == 2) return OresScheduler.await(ready);
                    assertEquals(3, phase);
                    chain.popFrame();
                    assertEquals(42L, chain.readLocal(0));
                    chain.popFrame();
                    return OresScheduler.done(42);
                }));
            });
            actor.send("start");
            awaitCondition(() -> child.get() != null && child.get().isDone()
                    && taskRef.get() != null && taskRef.get().waiting());
            assertEquals(5, child.get().get(5, TimeUnit.SECONDS));
            assertNotNull(childExecution.get());
            assertEquals(3, arenaRef.get().liveFrames());
            assertNull(OresScheduler.currentActorSourceTaskFrame());
            gate.completeFromRuntime(1);
            awaitCondition(() -> result.get() != null && result.get().isDone());
            assertEquals(42, result.get().get(5, TimeUnit.SECONDS));
            assertEquals(4, turns.get());
            assertTrue(taskRef.get().retired());
            assertEquals(0, arenaRef.get().usedBytes());
            actor.send("stop");
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(actor.failure().isEmpty());
            assertTrue(arenaRef.get().isRetired());
        }
    }

    @Test
    void ordinaryCancellationSettlesSuspendedFramesWithoutResumingGuest() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 8))) {
            var gate = new OresFuture<Integer>();
            var ref = new AtomicReference<ActorSourceTaskFrame>();
            var result = new AtomicReference<OresFuture<Integer>>();
            var entered = new AtomicInteger();
            var actor = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                if ("stop".equals(message)) { turn.self().stop(); return; }
                result.set(runtime.startActorTask(resume -> {
                    assertEquals(0, entered.getAndIncrement());
                    var frame = OresScheduler.currentActorSourceTaskFrame();
                    ref.set(frame);
                    frame.callContinuation().pushFrame(3, 0, 0, 0);
                    return OresScheduler.await(gate);
                }));
            });
            actor.send("start");
            awaitCondition(() -> ref.get() != null && ref.get().waiting() && result.get() != null);
            assertTrue(result.get().cancel(false));
            awaitCondition(() -> ref.get().retired());
            assertEquals(0, ref.get().arena().usedBytes());
            gate.completeFromRuntime(1);
            actor.send("stop");
            assertTrue(actor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(actor.failure().isEmpty());
            assertEquals(1, entered.get());
        }
    }
}
