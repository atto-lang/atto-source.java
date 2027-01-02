package dev.oreslang.runtime;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A removed physical affinity wrapper is harmless only when it never owned a
 * logical turn or another carrier already won that exact turn's claim. */
final class ActorAffinityWithdrawalReceiptTest {
    @TempDir Path directory;
    private static final int CAPACITY = 64;

    private static ActorAffinityDispatcher lanes(JavaPoolReceipt receipt, boolean nativeBackend,
            long graceNanos, List<ExecutorService> executors) {
        JavaPoolReceipt.Pool observed = receipt.pool(JavaPoolReceipt.SHARED);
        return new ActorAffinityDispatcher(2, CAPACITY, new int[0], lane -> {
            ExecutorService executor;
            if (nativeBackend) {
                var nativeLane = new NativeCarrierExecutor(1, 1, CAPACITY, "withdrawal-test-" + lane);
                nativeLane.receipt = observed;
                executor = nativeLane;
            } else {
                executor = new ActorRuntime.ReceiptActorExecutor(1, CAPACITY,
                        Thread.ofPlatform().daemon(true).factory(), observed);
            }
            executors.add(executor);
            return executor;
        }, false, graceNanos);
    }

    // shutdownNow interrupts a carrier. Keep this test barrier held through
    // that interrupt so the original physical wrapper cannot escape the drain.
    private static Runnable held(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        if (!release.await(10, TimeUnit.SECONDS))
                            throw new AssertionError("test barrier was never released");
                        return;
                    } catch (InterruptedException shutdown) { interrupted = true; }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        };
    }

    private static void entered(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(5, TimeUnit.SECONDS));
    }

    private static void verifyReceipt(Path file, int work, int accepted, int withdrawn,
            int abandoned, boolean drained) throws Exception {
        String json = Files.readString(file);
        int pools = json.indexOf("\"pools\":");
        int shared = json.indexOf("\"shared\":{", pools);
        int isolated = json.indexOf("\"isolated\":{", shared);
        assertTrue(pools >= 0 && shared >= 0 && isolated > shared, json);
        String stats = json.substring(shared, isolated);
        assertTrue(stats.contains("\"work_items\":" + work + ",\"accepted\":" + accepted
                + ",\"rejected\":0,\"abandoned\":" + abandoned + ",\"withdrawn\":" + withdrawn), stats);
        assertTrue(stats.contains("\"queued\":0,\"running\":0"), stats);
        assertTrue(json.contains("\"drained\":" + drained), json);
        assertTrue(json.contains("\"actors\":0") && json.contains("\"reactor_watches\":0"), json);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stolenTurnWithdrawsOnlyTheInertOriginal(boolean nativeBackend) throws Exception {
        Path file = directory.resolve("stolen.json");
        var layout = new JavaPoolReceipt.Layout(1, 2, 1, file);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch stolen = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        AtomicInteger actualLane = new AtomicInteger(-1);
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var executors = new ArrayList<ExecutorService>();
                var dispatcher = lanes(receipt, nativeBackend, TimeUnit.MICROSECONDS.toNanos(50), executors);
                try {
                    dispatcher.executeOnLane(0, held(blockerEntered, release));
                    entered(blockerEntered);
                    dispatcher.executeOnLane(0, lane -> {
                        count.incrementAndGet();
                        actualLane.set(lane);
                        stolen.countDown();
                    });
                    entered(stolen);
                    assertEquals(1, actualLane.get());
                    // Lane 0 is still blocked: its original accepted entry is
                    // physically removed only now, after lane 1 claimed it.
                    assertTrue(dispatcher.shutdownNow().isEmpty());
                } finally {
                    release.countDown();
                    dispatcher.shutdownNow();
                    assertTrue(dispatcher.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(1, count.get());
                assertEquals(CAPACITY, dispatcher.availableQueueSlots());
                assertEquals(0, dispatcher.outstandingTurns());
            }
            receipt.write(true);
        }
        verifyReceipt(file, 2, 3, 1, 0, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pendingTurnRemainsAbandonedAndPreventsDrain(boolean nativeBackend) throws Exception {
        Path file = directory.resolve("pending.json");
        var layout = new JavaPoolReceipt.Layout(1, 2, 1, file);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        Runnable pending = count::incrementAndGet;
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var dispatcher = lanes(receipt, nativeBackend, -1, new ArrayList<>());
                try {
                    dispatcher.executeOnLane(0, held(blockerEntered, release));
                    entered(blockerEntered);
                    dispatcher.executeOnLane(0, pending);
                    var removed = dispatcher.shutdownNow();
                    assertEquals(1, removed.size());
                    assertSame(pending, removed.getFirst());
                } finally {
                    release.countDown();
                    dispatcher.shutdownNow();
                    assertTrue(dispatcher.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(0, count.get());
                assertEquals(CAPACITY, dispatcher.availableQueueSlots());
                assertEquals(0, dispatcher.outstandingTurns());
            }
            // The VM and every physical carrier joined. A never-claimed
            // logical command still makes the receipt a failed drain.
            receipt.write(true);
        }
        verifyReceipt(file, 1, 2, 0, 1, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void queuedProbeWithdrawsWithoutConcealingItsPendingHomeTurn(boolean nativeBackend) throws Exception {
        Path file = directory.resolve("probe-and-home.json");
        var layout = new JavaPoolReceipt.Layout(1, 2, 1, file);
        CountDownLatch releaseHome = new CountDownLatch(1), releasePeer = new CountDownLatch(1);
        CountDownLatch homeEntered = new CountDownLatch(1), peerEntered = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        Runnable pending = count::incrementAndGet;
        try (var receipt = new JavaPoolReceipt(layout)) {
            try (OresVM vm = OresVM.createCompiled(layout, receipt)) {
                var executors = new ArrayList<ExecutorService>();
                var dispatcher = lanes(receipt, nativeBackend, TimeUnit.MICROSECONDS.toNanos(50), executors);
                try {
                    // A host executor blocker holds lane 1 without an actor
                    // claim. Affinity sees an idle peer and queues a steal
                    // probe behind it. Both physical wrappers remain queued.
                    executors.get(1).execute(held(peerEntered, releasePeer));
                    entered(peerEntered);
                    dispatcher.executeOnLane(0, held(homeEntered, releaseHome));
                    entered(homeEntered);
                    dispatcher.executeOnLane(0, pending);
                    var removed = dispatcher.shutdownNow();
                    assertEquals(1, removed.size());
                    assertSame(pending, removed.getFirst());
                } finally {
                    releaseHome.countDown();
                    releasePeer.countDown();
                    dispatcher.shutdownNow();
                    assertTrue(dispatcher.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(0, count.get());
                assertEquals(CAPACITY, dispatcher.availableQueueSlots());
            }
            receipt.write(true);
        }
        verifyReceipt(file, 2, 4, 1, 1, false);
    }
}
