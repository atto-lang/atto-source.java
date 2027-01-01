package dev.atto.tenancy;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/** The asynchronous turns of one host, with the thread that takes their ends out of the core's queue. */
final class TurnQueue {
    /** {@code OresVmCTurnEnd} */
    private static final StructLayout END = MemoryLayout.structLayout(
            JAVA_LONG.withName("token"), ADDRESS.withName("reply"), JAVA_INT.withName("reply_length"),
            JAVA_INT.withName("status"), ADDRESS.withName("owner"));
    private static final long REPLY = 8, REPLY_LENGTH = 16, STATUS = 20;
    private static final int BATCH = 64;

    /** Keeps the actor reachable, because the garbage collector would otherwise end its tenant during the turn. */
    private record Pending(CompletableFuture<TenantActor.Turn> future, TenantActor actor) {}

    private final TenantVmCore core;
    private final MemorySegment raw;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicLong tokens = new AtomicLong();
    private final Semaphore due = new Semaphore(0); // one permit for each accepted turn whose end was not taken yet
    private volatile boolean closed;

    TurnQueue(TenantVmCore core) {
        this.core = core;
        raw = core.queueNew();
        boolean started = false;
        try {
            Thread.ofPlatform().daemon().name("tenant VM turns").start(this::drain);
            started = true;
        } finally {
            if (!started) core.queueFree(raw);
        }
    }

    CompletableFuture<TenantActor.Turn> start(TenantActor actor, TenantVmCore.Handle handle, byte[] input) {
        var future = new CompletableFuture<TenantActor.Turn>();
        long token = tokens.incrementAndGet();
        pending.put(token, new Pending(future, actor)); // first, because the turn can end before start returns
        TenantVmStatus status = null;
        try {
            status = core.start(handle, input, raw, token);
        } finally {
            if (status != TenantVmStatus.OK) pending.remove(token); // a refused turn gets no end
        }
        if (status != TenantVmStatus.OK) return CompletableFuture.completedFuture(new TenantActor.Turn(status, new byte[0], 0));
        due.release();
        return future;
    }

    /** Lets the thread end. The caller has freed the host, which ended every turn. */
    void close() {
        core.queueClose(raw);
        closed = true;
        due.release();
    }

    /**
     * Blocks inside the core only while a turn runs, and otherwise in Java. Tearing down a Graal isolate interrupts its
     * threads and waits for them, and would wait for ever if this one were in the core with no turn to come.
     */
    private void drain() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment ends = arena.allocate(END, BATCH);
            due.acquire();
            while (!closed) {
                int count = core.queueTake(raw, ends, BATCH);
                end(ends, count);
                due.acquire(count); // the turns just taken, except for the permit already held, and one that is due
            }
            for (int count; (count = core.queueTake(raw, ends, BATCH)) != 0;) end(ends, count);
        } catch (InterruptedException tornDown) {
            return; // the isolate is going away, and its host may still use the queue
        }
        core.queueFree(raw); // closed, and nobody starts turns on it any more
    }

    private void end(MemorySegment ends, int count) {
        for (int i = 0; i < count; ++i) end(ends.asSlice(i * END.byteSize(), END));
    }

    private void end(MemorySegment end) {
        CompletableFuture<TenantActor.Turn> future = pending.remove(end.get(JAVA_LONG, 0)).future;
        try {
            byte[] reply = new byte[end.get(JAVA_INT, REPLY_LENGTH)];
            MemorySegment.copy(end.get(ADDRESS, REPLY).reinterpret(reply.length), JAVA_BYTE, 0, reply, 0, reply.length);
            var turn = new TenantActor.Turn(TenantVmStatus.of(end.get(JAVA_INT, STATUS)), reply, reply.length);
            future.completeAsync(() -> turn); // what depends on it must not run on, and so block, this thread
        } catch (Throwable thrown) { // such as no memory; the other turns still need this thread
            future.completeExceptionally(thrown);
        } finally {
            core.turnEndFree(end);
        }
    }
}
