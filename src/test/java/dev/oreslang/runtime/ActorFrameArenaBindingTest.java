package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

final class ActorFrameArenaBindingTest {
    @Test
    void trustedPhysicalTurnsReuseOnlyTheirOwnArenaAndStopRetiresIt() throws Exception {
        assertNull(ActorRuntime.currentActorFrameArena());
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 8))) {
            var first = new AtomicReference<ActorFrameArena>();
            var second = new AtomicReference<ActorFrameArena>();
            var execution = new AtomicReference<ExecutionContext>();
            var frame = new AtomicReference<ActorFrameArena.FrameRef>();
            var admitted = new CountDownLatch(1);
            var observed = new CountDownLatch(1);
            var peer = new CountDownLatch(1);
            var a = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                var arena = ActorRuntime.currentActorFrameArena();
                assertNotNull(arena);
                assertEquals(ActorRuntime.currentActorExecutionContext().allocationDomain(),
                        arena.allocationDomain());
                switch (message) {
                    case "start" -> {
                        first.set(arena);
                        var e = arena.newSynchronousExecution();
                        execution.set(e);
                        var f = arena.push(e, 8);
                        frame.set(f);
                        arena.write(e, f, 0, new byte[] {42});
                        arena.suspend(e, f);
                        admitted.countDown();
                    }
                    case "probe" -> {
                        assertSame(first.get(), arena);
                        arena.resume(execution.get(), frame.get());
                        assertArrayEquals(new byte[] {42}, arena.read(execution.get(), frame.get(), 0, 1));
                        arena.pop(execution.get(), frame.get());
                        observed.countDown();
                    }
                    case "stop" -> turn.self().stop();
                    default -> throw new AssertionError("unexpected message");
                }
            });
            var b = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                var arena = ActorRuntime.currentActorFrameArena();
                assertNotNull(arena);
                if ("stop".equals(message)) { turn.self().stop(); return; }
                second.set(arena);
                assertNotSame(first.get(), arena);
                assertThrows(SecurityException.class,
                        () -> arena.read(execution.get(), frame.get(), 0, 1));
                peer.countDown();
            });
            a.send("start");
            assertTrue(admitted.await(5, TimeUnit.SECONDS));
            assertEquals(8, first.get().usedBytes());
            assertNull(ActorRuntime.currentActorFrameArena());
            b.send("probe");
            assertTrue(peer.await(5, TimeUnit.SECONDS));
            a.send("probe");
            assertTrue(observed.await(5, TimeUnit.SECONDS));
            assertEquals(0, first.get().usedBytes());
            a.send("stop");
            assertTrue(a.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(a.failure().isEmpty());
            assertTrue(first.get().isRetired());
            assertFalse(second.get().isRetired());
            b.send("stop");
            assertTrue(b.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(b.failure().isEmpty());
            assertTrue(second.get().isRetired());
        }
        assertNull(ActorRuntime.currentActorFrameArena());
    }
}
