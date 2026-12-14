package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Actual two-destination contention over one opaque promotion token. */
public final class ActorSlabPromotionRaceProbe {
    private static final int TRIALS = 64;
    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
    private static void denied(Runnable action) {
        try { action.run(); throw new AssertionError("unexpected admission"); }
        catch (IllegalStateException expected) {
            require(expected.getMessage().startsWith("E_TEMPORAL "), "unexpected denial");
        }
    }
    private static ActorSlabTemporalHeap heap() {
        return new ActorSlabTemporalHeap(65536, 65536, 2, 2, 2, 2);
    }
    private static void verify(ActorSlabTemporalHeap heap, ActorSlabHeap.ScopedHandle handle,
                               byte[] expected) {
        byte[] actual = new byte[expected.length];
        try (var loan = heap.acquire(handle, ActorSlabTemporalHeap.Mode.READ)) {
            loan.read(actual);
        }
        require(Arrays.equals(expected, actual), "destination payload differs");
    }
    private static Thread contender(ActorSlabTemporalHeap heap,
                                    ActorSlabTemporalHeap.PromotionSource source,
                                    CountDownLatch ready, CountDownLatch start,
                                    AtomicReference<ActorSlabHeap.ScopedHandle> result,
                                    AtomicReference<Throwable> failure) {
        Thread t = new Thread(() -> {
            try {
                ready.countDown();
                require(start.await(5, TimeUnit.SECONDS), "start barrier timeout");
                try { result.set(heap.promoteBytes(source)); }
                catch (IllegalStateException expected) {
                    require(expected.getMessage().startsWith("E_TEMPORAL "), "unexpected denial");
                }
            } catch (Throwable unexpected) {
                failure.compareAndSet(null, unexpected);
            }
        });
        t.setDaemon(true);
        return t;
    }
    public static void main(String[] args) throws Exception {
        int success = 0, preserved = 0;
        for (int mask = 0; mask < 4; mask++) {
            for (int i = 0; i < TRIALS; i++) {
                boolean leftFull = (mask & 1) != 0, rightFull = (mask & 2) != 0;
                try (var left = heap(); var right = heap()) {
                    ActorSlabHeap.ScopedHandle leftBlock = null;
                    if (leftFull) { leftBlock = left.allocate(1); left.allocate(1); }
                    if (rightFull) { right.allocate(1); right.allocate(1); }
                    byte[] expected = new byte[16];
                    Arrays.fill(expected, (byte) (17 + i));
                    byte[] input = expected.clone();
                    var source = new ActorSlabTemporalHeap.PromotionSource(input);
                    input[0] ^= 127;
                    var ready = new CountDownLatch(2);
                    var start = new CountDownLatch(1);
                    var l = new AtomicReference<ActorSlabHeap.ScopedHandle>();
                    var r = new AtomicReference<ActorSlabHeap.ScopedHandle>();
                    var failure = new AtomicReference<Throwable>();
                    Thread a = contender(left, source, ready, start, l, failure);
                    Thread b = contender(right, source, ready, start, r, failure);
                    a.start(); b.start();
                    boolean bothReady;
                    try { bothReady = ready.await(5, TimeUnit.SECONDS); }
                    finally { start.countDown(); }
                    a.join(5000); b.join(5000);
                    require(bothReady && !a.isAlive() && !b.isAlive(), "contenders did not terminate");
                    if (failure.get() != null) throw new AssertionError(failure.get());
                    int winners = (l.get() == null ? 0 : 1) + (r.get() == null ? 0 : 1);
                    require(winners == (leftFull && rightFull ? 0 : 1), "nonlinearizable publication count");
                    require(!leftFull || l.get() == null, "full left admitted");
                    require(!rightFull || r.get() == null, "full right admitted");
                    require(left.liveObjects() == (leftFull ? 2 : (l.get() == null ? 0 : 1)), "left accounting");
                    require(right.liveObjects() == (rightFull ? 2 : (r.get() == null ? 0 : 1)), "right accounting");
                    if (winners == 0) {
                        require(Arrays.equals(source.snapshot(), expected), "both denials consumed source");
                        left.destroy(leftBlock);
                        var recovered = left.promoteBytes(source);
                        verify(left, recovered, expected);
                        preserved++;
                    } else {
                        if (l.get() != null) verify(left, l.get(), expected);
                        if (r.get() != null) verify(right, r.get(), expected);
                        success++;
                    }
                    denied(source::snapshot);
                    denied(() -> left.promoteBytes(source));
                    denied(() -> right.promoteBytes(source));
                    require(left.activeLoans() == 0 && right.activeLoans() == 0, "leaked loan");
                }
            }
        }
        require(success == 192 && preserved == 64, "wrong trial counts");
        System.out.println("JAVA_PROMOTION_RACE_PASS trials=256 single_winner=192 both_denied_retry=64");
    }
}
