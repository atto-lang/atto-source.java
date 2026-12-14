package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Two real host dispatch threads; no claim of global FIFO or scheduler correctness. */
public final class TaskCancellationTwoLaneContractTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void await(CountDownLatch latch) {
        try { require(latch.await(5, TimeUnit.SECONDS), "latch timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static void join(Thread thread) throws InterruptedException {
        thread.join(5000);
        require(!thread.isAlive(), "lane did not terminate");
    }
    // mode: 0/1 ordered winner, 2 simultaneous release, 3 retirement, 4 close lane zero.
    private static void run(int mode) throws Exception {
        var target = new TaskCancellation();
        var sources = new TaskCancellation[]{new TaskCancellation(), new TaskCancellation()};
        var notifications = new AtomicInteger();
        target.onCancel(notifications::incrementAndGet);
        var links = new TaskCancellation.Subscription[]{target.linkCancellationFrom(sources[0]), target.linkCancellationFrom(sources[1])};
        var prepared = new CountDownLatch(2);
        var release = new CountDownLatch[]{new CountDownLatch(1), new CountDownLatch(1)};
        var failure = new AtomicReference<Throwable>();
        var threads = new Thread[2];
        for (int i = 0; i < 2; i++) {
            final int lane = i;
            threads[i] = Thread.startVirtualThread(() -> {
                try {
                    TaskCancellationDispatch.dispatch(() -> {
                        require(sources[lane].cancel("lane" + lane), "source cancellation rejected");
                        prepared.countDown();
                        await(release[lane]);
                    });
                } catch (Throwable error) { failure.compareAndSet(null, error); }
            });
        }
        try {
            await(prepared);
            require(!target.isCancelled() && notifications.get() == 0, "notification before drain");
            if (mode < 2) {
                release[mode].countDown();
                join(threads[mode]);
                require(("linked:lane" + mode).equals(target.cancellationReason()), "ordered winner mismatch");
                require(notifications.get() == 1, "ordered winner count");
            } else if (mode == 3) {
                target.retire();
            } else if (mode == 4) {
                links[0].close();
            }
        } finally {
            release[0].countDown(); release[1].countDown();
            join(threads[0]); join(threads[1]);
        }
        if (failure.get() != null) throw new AssertionError("lane failed", failure.get());
        String reason = target.cancellationReason();
        if (mode == 3) {
            require(reason == null && notifications.get() == 0, "retired target revived");
            require(!target.cancel("direct"), "direct retirement fence lost");
        } else {
            require(notifications.get() == 1, "duplicate or missing notification");
            require("linked:lane0".equals(reason) || "linked:lane1".equals(reason), "unknown winner");
            if (mode < 2 || mode == 4) require(("linked:lane" + (mode == 4 ? 1 : mode)).equals(reason), "first reason overwritten or closed lane won");
            require(!target.cancel("second") && reason.equals(target.cancellationReason()), "first reason not stable");
        }
        for (var source : sources) TaskCancellationLinkReceiptTest.empty(source, target);
    }
    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 128; i++) for (int mode = 0; mode < 5; mode++) run(mode);
        System.out.println("JAVA_TWO_LANE_CANCELLATION_PASS histories=640 modes=5 lanes=2");
    }
}
