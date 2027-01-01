package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Suspended frames live in the actor's private heap and give their blocks back. */
final class ActorNativeFrameStorageTest {
    private static final ExecutionContext ACTOR = ExecutionContext.actor(1, 1, 1, 1, 1, 0, 0);

    private final AtomicLong charged = new AtomicLong();
    private final AtomicBoolean onTurn = new AtomicBoolean(true);

    private ActorNativeArena heap(long limit) {
        return new ActorNativeArena(limit,
                () -> { if (!onTurn.get()) throw new SecurityException("outside the actor's turn"); },
                bytes -> {
                    charged.addAndGet(bytes);
                    return () -> charged.addAndGet(-bytes);
                });
    }

    private static ActorFrameArena frames(ActorNativeFrameStorage storage, int maxFrames, int maxBytes) {
        return new ActorFrameArena(ACTOR.allocationDomain(), maxFrames, maxBytes, storage, 8);
    }

    private static byte[] filled(int size, int value) {
        byte[] bytes = new byte[size];
        java.util.Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    @Test
    void manyReceivesReuseOneBlockAndOneHeapPage() {
        try (ActorNativeArena heap = heap(1 << 20)) {
            ActorFrameArena arena = frames(new ActorNativeFrameStorage(() -> heap), 4, 4096);
            for (int i = 0; i < 200_000; i++) {
                ExecutionContext receive = arena.newSynchronousExecution();
                var frame = arena.push(receive, 64);
                arena.write(receive, frame, 0, new byte[] {(byte) i});
                arena.suspend(receive, frame);
                arena.resume(receive, frame);
                assertEquals((byte) i, arena.read(receive, frame, 0, 1)[0]);
                arena.pop(receive, frame);
            }
            assertEquals(256, heap.allocatedBytes(), "one page serves every receive");
            assertEquals(256, charged.get());
        }
        assertEquals(0, charged.get(), "closing the heap gives the page back");
    }

    @Test
    void pausedFramesKeepTheirOwnBytesAndAReusedBlockStartsEmpty() {
        try (ActorNativeArena heap = heap(1 << 20)) {
            ActorFrameArena arena = frames(new ActorNativeFrameStorage(() -> heap), 64, 64 * 1024);
            int[] sizes = {1, 16, 63, 64, 65, 100, 128, 129, 700, 4096, 5000};
            for (int round = 0; round < 50; round++) {
                List<ExecutionContext> receives = new ArrayList<>();
                List<ActorFrameArena.FrameRef> refs = new ArrayList<>();
                for (int i = 0; i < sizes.length; i++) {
                    ExecutionContext receive = arena.newSynchronousExecution();
                    var frame = arena.push(receive, sizes[i]);
                    assertArrayEquals(new byte[sizes[i]], arena.read(receive, frame, 0, sizes[i]));
                    arena.write(receive, frame, 0, filled(sizes[i], i + 1));
                    arena.suspend(receive, frame);
                    receives.add(receive);
                    refs.add(frame);
                }
                for (int i = 0; i < sizes.length; i++) {
                    arena.resume(receives.get(i), refs.get(i));
                    assertArrayEquals(filled(sizes[i], i + 1),
                            arena.read(receives.get(i), refs.get(i), 0, sizes[i]));
                }
                // Another order each round, so blocks move between receives.
                for (int i = 0; i < sizes.length; i++) {
                    int at = (i * 3 + round) % sizes.length;
                    arena.pop(receives.get(at), refs.get(at));
                }
            }
            assertEquals(0, arena.liveFrames());
            assertTrue(heap.allocatedBytes() <= 64 * 1024,
                    "50 rounds took " + heap.allocatedBytes() + " heap bytes");
        }
        assertEquals(0, charged.get());
    }

    @Test
    void manyPausedFramesFillTheirPages() {
        try (ActorNativeArena heap = heap(1 << 20)) {
            ActorFrameArena arena = new ActorFrameArena(ACTOR.allocationDomain(), 1024, 1 << 20,
                    new ActorNativeFrameStorage(() -> heap), 8);
            for (int round = 0; round < 3; round++) {
                List<ExecutionContext> paused = new ArrayList<>();
                List<ActorFrameArena.FrameRef> refs = new ArrayList<>();
                for (int i = 0; i < 1000; i++) {
                    paused.add(arena.newSynchronousExecution());
                    refs.add(arena.push(paused.get(i), 64));
                    arena.write(paused.get(i), refs.get(i), 0, filled(64, i));
                }
                for (int i = 0; i < 1000; i++) {
                    assertArrayEquals(filled(64, i), arena.read(paused.get(i), refs.get(i), 0, 64));
                    arena.pop(paused.get(i), refs.get(i));
                }
                // Pages of 256 bytes up to 32 KiB hold 1,020 blocks of 64 bytes.
                assertEquals(65_280, heap.allocatedBytes());
            }
        }
        assertEquals(0, charged.get());
    }

    @Test
    void aCancelledFrameIsFreedOutsideTheTurnAndItsBlockIsUsedAgain() {
        try (ActorNativeArena heap = heap(1 << 20)) {
            ActorFrameArena arena = frames(new ActorNativeFrameStorage(() -> heap), 4, 4096);
            ExecutionContext cancelled = arena.newSynchronousExecution();
            var frame = arena.push(cancelled, 200);
            arena.write(cancelled, frame, 0, filled(200, 42));
            arena.suspend(cancelled, frame);
            onTurn.set(false);
            arena.cancel(cancelled);
            assertEquals(0, arena.usedBytes());
            ExecutionContext next = arena.newSynchronousExecution();
            assertThrows(SecurityException.class, () -> arena.push(next, 200));
            onTurn.set(true);
            var reused = arena.push(next, 200);
            assertArrayEquals(new byte[200], arena.read(next, reused, 0, 200));
            assertEquals(256, heap.allocatedBytes());
            onTurn.set(false);
            arena.retireQuiesced();
            assertTrue(arena.isRetired());
            onTurn.set(true);
        }
        assertEquals(0, charged.get());
    }

    @Test
    void aFullHeapRefusesTheFrameAndKeepsThePausedOnes() {
        try (ActorNativeArena heap = heap(320)) {
            ActorFrameArena arena = frames(new ActorNativeFrameStorage(() -> heap), 8, 4096);
            ExecutionContext paused = arena.newSynchronousExecution();
            var frame = arena.push(paused, 256);
            arena.write(paused, frame, 0, filled(256, 7));
            arena.suspend(paused, frame);
            // The next page would be 512 bytes; the last 64 bytes still serve a small frame.
            ExecutionContext small = arena.newSynchronousExecution();
            var fits = arena.push(small, 64);
            ExecutionContext refused = arena.newSynchronousExecution();
            assertThrows(IllegalStateException.class, () -> arena.push(refused, 64));
            assertFalse(arena.isPoisoned());
            assertEquals(320, arena.usedBytes());
            assertEquals(0, arena.pendingBytes());
            arena.resume(paused, frame);
            assertArrayEquals(filled(256, 7), arena.read(paused, frame, 0, 256));
            arena.pop(paused, frame);
            arena.pop(small, fits);
            var later = arena.push(refused, 64);
            arena.pop(refused, later);
        }
        assertEquals(0, charged.get());
    }

    @Test
    void anUpgradedHeapStartsItsOwnPages() {
        ActorNativeArena old = heap(1 << 20);
        ActorNativeArena fresh = heap(1 << 20);
        AtomicReference<ActorNativeArena> current = new AtomicReference<>(old);
        ActorFrameArena arena = frames(new ActorNativeFrameStorage(current::get), 4, 4096);
        ExecutionContext before = arena.newSynchronousExecution();
        var oldFrame = arena.push(before, 64);
        current.set(fresh);
        ExecutionContext after = arena.newSynchronousExecution();
        var newFrame = arena.push(after, 64);
        assertEquals(256, fresh.allocatedBytes());
        // A block of the old heap is never handed out for the new one.
        arena.pop(before, oldFrame);
        old.close();
        ExecutionContext more = arena.newSynchronousExecution();
        var second = arena.push(more, 64);
        arena.write(more, second, 0, filled(64, 9));
        assertArrayEquals(new byte[64], arena.read(after, newFrame, 0, 64));
        assertEquals(256, fresh.allocatedBytes());
        arena.retireQuiesced();
        fresh.close();
        assertEquals(0, charged.get());
    }

    @Test
    void aRunningActorKeepsItsPausedFramesInItsHeap() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(1, 1, 8))) {
            var measured = new CompletableFuture<long[]>();
            var execution = new AtomicReference<ExecutionContext>();
            var frame = new AtomicReference<ActorFrameArena.FrameRef>();
            var actor = runtime.<String>spawnSharedTrusted(factory -> (message, turn) -> {
                try {
                    var arena = ActorRuntime.currentActorFrameArena();
                    if (message.equals("pause")) {
                        long before = ActorFrameTestProbe.currentHeapBytes();
                        execution.set(arena.newSynchronousExecution());
                        frame.set(arena.push(execution.get(), 64));
                        arena.write(execution.get(), frame.get(), 0, filled(64, 5));
                        arena.suspend(execution.get(), frame.get());
                        assertEquals(before + 256, ActorFrameTestProbe.currentHeapBytes());
                        return;
                    }
                    arena.resume(execution.get(), frame.get());
                    assertArrayEquals(filled(64, 5), arena.read(execution.get(), frame.get(), 0, 64));
                    arena.pop(execution.get(), frame.get());
                    for (int i = 0; i < 1_000; i++) {
                        assertEquals(List.of(1L, true), ActorRuntime.withScalarCallArguments(
                                List.of(1L, true), values -> values));
                    }
                    measured.complete(new long[] {ActorFrameTestProbe.currentHeapBytes()});
                } catch (Throwable failure) {
                    measured.completeExceptionally(failure);
                    throw failure;
                }
            });
            actor.send("pause");
            actor.send("resume");
            assertEquals(256, measured.get(20, TimeUnit.SECONDS)[0]);
        }
    }
}
