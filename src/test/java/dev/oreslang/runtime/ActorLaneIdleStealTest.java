package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Idle soft lanes take a turn that is queued behind a busy lane once it has
 * waited the steal grace; the turn still runs exactly once.
 */
final class ActorLaneIdleStealTest {
    private static final int CAPACITY = 1_024;

    private static ActorAffinityDispatcher lanes(int parallelism, long graceNanos,
            List<Thread> laneThreads) {
        return lanes(parallelism, graceNanos, laneThreads, false);
    }

    private static ActorAffinityDispatcher lanes(int parallelism, long graceNanos,
            List<Thread> laneThreads, boolean demandGrowth) {
        return new ActorAffinityDispatcher(parallelism, CAPACITY, new int[0], lane -> {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(CAPACITY), r -> {
                        Thread thread = Thread.ofPlatform().daemon(true)
                                .name("steal-test-lane-" + lane).unstarted(r);
                        synchronized (laneThreads) {
                            while (laneThreads.size() <= lane) laneThreads.add(null);
                            laneThreads.set(lane, thread);
                        }
                        return thread;
                    });
            if (!demandGrowth) pool.prestartAllCoreThreads();
            return pool;
        }, demandGrowth, graceNanos);
    }

    private static void close(ExecutorService lanes) throws InterruptedException {
        lanes.shutdownNow();
        assertTrue(lanes.awaitTermination(10, TimeUnit.SECONDS));
    }

    private static Runnable blocker(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Test
    void aTurnQueuedBehindABlockedLaneRunsOnAnIdleLaneAfterTheGrace() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MICROSECONDS.toNanos(200), threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch ran = new CountDownLatch(1);
            long start = System.nanoTime();
            lanes.executeOnLane(0, () -> {
                runs.incrementAndGet();
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turn stranded behind a blocked lane");
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
            assertSame(threads.get(1), ranOn.get(), "an idle lane takes the turn");
            // The thief counts the steal after the turn that woke this thread.
            long counted = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (lanes.steals() == 0 && System.nanoTime() < counted) Thread.onSpinWait();
            assertEquals(1, lanes.steals());
            release.countDown();
            Thread.sleep(50); // the home lane now reaches the original entry
            assertEquals(1, runs.get(), "the original queue entry must not run it again");
            assertEquals(CAPACITY, lanes.availableQueueSlots());
            assertEquals(0, lanes.outstandingTurns());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aTurnWhoseHomeLaneIsIdleStaysHomeAndSendsNoProbe() throws Exception {
        List<Thread> threads = new ArrayList<>();
        // Longer than any OS delay in waking the home lane; on a busy machine
        // that delay alone can exceed a microsecond grace and allow a real steal.
        ActorAffinityDispatcher lanes = lanes(4, TimeUnit.SECONDS.toNanos(5), threads);
        try {
            for (int i = 0; i < 200; i++) {
                AtomicReference<Thread> ranOn = new AtomicReference<>();
                CountDownLatch ran = new CountDownLatch(1);
                lanes.executeOnLane(2, () -> {
                    ranOn.set(Thread.currentThread());
                    ran.countDown();
                });
                assertTrue(ran.await(5, TimeUnit.SECONDS));
                assertSame(threads.get(2), ranOn.get());
            }
            assertEquals(0, lanes.steals());
        } finally {
            close(lanes);
        }
    }

    @Test
    void stealingDisabledLeavesTheTurnOnItsHomeLane() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, -1L, threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            lanes.executeOnLane(0, () -> {
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            assertTrue(!ran.await(100, TimeUnit.MILLISECONDS), "ran before its home lane was free");
            release.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            assertSame(threads.get(0), ranOn.get());
            assertEquals(0, lanes.steals());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aTurnQueuedWhileEveryLaneWasBusyRunsOnTheFirstLaneToGoIdle() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MICROSECONDS.toNanos(50), threads);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch releaseOther = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(2);
            lanes.executeOnLane(0, blocker(entered, release));
            lanes.executeOnLane(1, blocker(entered, releaseOther));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // No lane is idle now, so nothing can be offered these turns yet.
            List<Thread> ranOn = java.util.Collections.synchronizedList(new ArrayList<>());
            CountDownLatch ran = new CountDownLatch(3);
            for (int i = 0; i < 3; i++) {
                lanes.executeOnLane(0, () -> {
                    ranOn.add(Thread.currentThread());
                    ran.countDown();
                });
            }
            assertEquals(3, ran.getCount());
            releaseOther.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turns stranded behind a blocked lane");
            assertEquals(1, release.getCount(), "lane 0 is still blocked");
            for (Thread thread : ranOn) assertSame(threads.get(1), thread);
        } finally {
            release.countDown();
            releaseOther.countDown();
            close(lanes);
        }
    }

    @Test
    void aProbeWhoseLaneGetsItsOwnWorkRunsThatFirstAndThenTakesTheTurn() throws Exception {
        List<Thread> threads = new ArrayList<>();
        // A long grace makes the race deterministic: lane 1's own turn arrives
        // while its probe is still waiting.
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MILLISECONDS.toNanos(300), threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            lanes.executeOnLane(0, () -> {
                order.add("waiting");
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            lanes.executeOnLane(1, () -> order.add("own"));
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turn stranded behind a blocked lane");
            assertEquals(1, release.getCount(), "lane 0 is still blocked");
            assertEquals(List.of("own", "waiting"), order, "a lane runs its own work before it steals");
            assertSame(threads.get(1), ranOn.get());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @ParameterizedTest(name = "demandGrowth {0}")
    @ValueSource(booleans = {false, true})
    void noTurnWaitsForABlockedLaneWhateverTheSubmissionTiming(boolean demandGrowth) throws Exception {
        final int submitters = 3;
        for (int round = 0; round < 150; round++) {
            ActorAffinityDispatcher lanes = lanes(3, TimeUnit.MICROSECONDS.toNanos(20),
                    new ArrayList<>(), demandGrowth);
            CountDownLatch release = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            try {
                CountDownLatch ran = new CountDownLatch(submitters * 20);
                CountDownLatch entered = new CountDownLatch(1);
                java.util.concurrent.CyclicBarrier start =
                        new java.util.concurrent.CyclicBarrier(submitters + 1);
                for (int i = 0; i < submitters; i++) {
                    long seed = round * 31L + i;
                    Thread thread = Thread.ofPlatform().daemon(true).start(() -> {
                        Random random = new Random(seed);
                        try {
                            start.await();
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        for (int turn = 0; turn < 20; turn++) {
                            lanes.executeOnLane(random.nextInt(3), ran::countDown);
                        }
                    });
                    threads.add(thread);
                }
                start.await();
                lanes.executeOnLane(0, blocker(entered, release));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(ran.await(5, TimeUnit.SECONDS), "round " + round + ": "
                        + ran.getCount() + " turns stranded behind a blocked lane");
            } finally {
                release.countDown();
                for (Thread thread : threads) thread.join();
                close(lanes);
            }
        }
    }

    @Test
    void aTurnDroppedByOneLanesProbeIsOfferedToAnotherIdleLane() throws Exception {
        List<Thread> threads = new ArrayList<>();
        // The long grace keeps lane 1 or 2 waiting on its probe while it is
        // given a second blocker, so the turn must go to the remaining lane.
        ActorAffinityDispatcher lanes = lanes(3, TimeUnit.MILLISECONDS.toNanos(200), threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int probed = 1; probed <= 2; probed++) {
                // Whichever lane holds the probe, one of these two rounds hits it.
                CountDownLatch ran = new CountDownLatch(1);
                CountDownLatch ownEntered = new CountDownLatch(1);
                CountDownLatch ownRelease = new CountDownLatch(1);
                lanes.executeOnLane(0, ran::countDown);
                lanes.executeOnLane(probed, blocker(ownEntered, ownRelease));
                try {
                    assertTrue(ran.await(5, TimeUnit.SECONDS),
                            "turn stranded with a lane idle, second blocker on lane " + probed);
                } finally {
                    ownRelease.countDown();
                }
            }
            assertEquals(1, release.getCount(), "lane 0 is still blocked");
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void stolenTurnsLeaveNoEntriesBehindInABlockedLanesBoundedQueue() throws Exception {
        final int capacity = 8;
        ActorAffinityDispatcher lanes = new ActorAffinityDispatcher(2, capacity, new int[0],
                lane -> new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                        new java.util.concurrent.ArrayBlockingQueue<>(capacity),
                        r -> Thread.ofPlatform().daemon(true).unstarted(r)),
                false, TimeUnit.MICROSECONDS.toNanos(20));
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < capacity * 5; i++) {
                CountDownLatch ran = new CountDownLatch(1);
                lanes.executeOnLane(0, ran::countDown); // a full queue would reject this
                assertTrue(ran.await(5, TimeUnit.SECONDS), "turn " + i + " stranded");
            }
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aStolenTurnsPermitIsReturnedOnlyOnceItsQueuePlaceIsFree() throws Exception {
        // Lane 1 has a second place for its steal probe, as in ActorRuntime.
        // Lane 0 stays blocked, so it never gets one.
        ActorAffinityDispatcher lanes = new ActorAffinityDispatcher(2, 1, new int[0],
                lane -> new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                        new java.util.concurrent.ArrayBlockingQueue<>(lane + 1),
                        r -> Thread.ofPlatform().daemon(true).unstarted(r)),
                false, 0L);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicInteger ran = new AtomicInteger();
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (System.nanoTime() < until) {
                try {
                    lanes.executeOnLane(0, ran::incrementAndGet);
                } catch (java.util.concurrent.RejectedExecutionException full) {
                    // Without a permit is right; with one, the lane must have room.
                    assertEquals("actor lane queue unavailable", full.getMessage());
                }
            }
            assertTrue(ran.get() > 0);
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aLanesOwnWorkDoesNotWaitOutItsProbesGrace() throws Exception {
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.SECONDS.toNanos(10), new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            lanes.executeOnLane(0, () -> { }); // lane 1 now waits on a probe for this
            Thread.sleep(50);
            CountDownLatch own = new CountDownLatch(1);
            lanes.executeOnLane(1, own::countDown);
            assertTrue(own.await(5, TimeUnit.SECONDS), "own work waited for the probe");
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void anIdleLaneBeyondTheFirstSixtyFourTakesAWaitingTurn() throws Exception {
        final int parallelism = 100;
        ActorAffinityDispatcher lanes = lanes(parallelism, TimeUnit.MICROSECONDS.toNanos(20),
                new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(parallelism - 1);
            for (int lane = 0; lane < parallelism - 1; lane++) {
                lanes.executeOnLane(lane, blocker(entered, release));
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            for (int i = 0; i < parallelism; i++) {
                CountDownLatch ran = new CountDownLatch(1);
                lanes.executeOnLane(0, ran::countDown);
                assertTrue(ran.await(5, TimeUnit.SECONDS), "turn " + i + " stranded");
            }
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1L, 8L, 64L, 2_048L, 99_991L})
    void everyTurnRunsExactlyOnceAndAccountingReturnsToZero(long seed) throws Exception {
        Random random = new Random(seed);
        final int parallelism = 4;
        final int turns = 3_000;
        ActorAffinityDispatcher lanes = lanes(parallelism, TimeUnit.MICROSECONDS.toNanos(30),
                new ArrayList<>());
        AtomicIntegerArray runs = new AtomicIntegerArray(turns);
        try {
            for (int i = 0; i < turns; i++) {
                int id = i;
                long spin = random.nextInt(10) == 0 ? random.nextInt(500_000) : random.nextInt(2_000);
                Runnable turn = () -> {
                    runs.incrementAndGet(id);
                    long until = System.nanoTime() + spin;
                    while (System.nanoTime() < until) Thread.onSpinWait();
                };
                int home = random.nextInt(parallelism);
                while (true) {
                    try {
                        lanes.executeOnLane(home, turn);
                        break;
                    } catch (java.util.concurrent.RejectedExecutionException full) {
                        Thread.sleep(1); // bounded queue: back off, as a producer would
                    }
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (lanes.outstandingTurns() > 0 && System.nanoTime() < deadline) Thread.sleep(5);
            Thread.sleep(20); // late duplicates would land here
            for (int i = 0; i < turns; i++) {
                if (runs.get(i) != 1) fail("seed " + seed + ": turn " + i + " ran " + runs.get(i) + " times");
            }
            assertEquals(0, lanes.outstandingTurns(), "seed " + seed);
            assertEquals(CAPACITY, lanes.availableQueueSlots(), "seed " + seed + ": leaked queue slots");
        } finally {
            close(lanes);
        }
    }

    @Test
    void shutdownNowReturnsEachUnrunTurnOnceAndIgnoresProbes() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(3, TimeUnit.SECONDS.toNanos(5), threads);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        lanes.executeOnLane(0, blocker(entered, release));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AtomicInteger ran = new AtomicInteger();
        List<Runnable> queued = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Runnable turn = ran::incrementAndGet;
            queued.add(turn);
            lanes.executeOnLane(0, turn); // each sends a probe to an idle lane
        }
        List<Runnable> abandoned = lanes.shutdownNow();
        release.countDown();
        assertTrue(lanes.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(6, abandoned.size(), "every unrun turn exactly once, no probe objects");
        for (Runnable turn : queued) assertTrue(abandoned.contains(turn));
        assertEquals(0, ran.get());
        assertNotSame(null, threads.get(0));
    }

    /** An actor with more work stays on the lane that its ending turn is about to free. */
    @Test
    void endingTurnContinuesOnItsOwnLane() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(4, 0L, threads);
        try {
            int turns = 2_000;
            AtomicInteger moved = new AtomicInteger();
            CountDownLatch finished = new CountDownLatch(1);
            AtomicInteger left = new AtomicInteger(turns);
            java.util.function.IntConsumer[] turn = new java.util.function.IntConsumer[1];
            turn[0] = lane -> {
                if (lane != 2) moved.incrementAndGet();
                if (left.decrementAndGet() == 0) finished.countDown();
                else if (lanes.continueOnLane(lane, turn[0]) != lane) moved.incrementAndGet();
            };
            lanes.executeOnLane(2, turn[0]);
            assertTrue(finished.await(30, TimeUnit.SECONDS));
            assertEquals(0, moved.get());
            assertEquals(0, lanes.steals());
        } finally {
            close(lanes);
        }
    }

    /** Work already queued on the lane still goes first, so another lane may take the turn. */
    @Test
    void endingTurnBehindQueuedWorkMayMove() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, 0L, threads);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch queued = new CountDownLatch(1);
            CountDownLatch ran = new CountDownLatch(1);
            AtomicInteger ranOn = new AtomicInteger(-1);
            lanes.executeOnLane(0, lane -> {
                try {
                    assertTrue(queued.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                lanes.continueOnLane(lane, next -> {
                    ranOn.set(next);
                    ran.countDown();
                });
            });
            lanes.executeOnLane(0, lane -> blocker(entered, release).run());
            queued.countDown();
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTrue(ran.await(10, TimeUnit.SECONDS), "the other lane must take the turn");
            assertTrue(ranOn.get() == 0 || ranOn.get() == 1);
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    /**
     * Other work slips in ahead of a turn that has just decided to stay, and
     * starts before its submitter looks whether anything waits. That submitter
     * then has nothing to offer, so the staying turn must be offered itself.
     */
    @Test
    void aStayingTurnBehindWorkThatSlippedInIsTakenByAnIdleLane() throws Exception {
        AtomicReference<Runnable> beforeStayingTurnIsQueued = new AtomicReference<>();
        CountDownLatch blockerQueued = new CountDownLatch(1);
        CountDownLatch blockerEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ActorAffinityDispatcher lanes = new ActorAffinityDispatcher(2, CAPACITY, new int[0], lane -> {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(CAPACITY),
                    r -> Thread.ofPlatform().daemon(true).name("slip-lane-" + lane).unstarted(r)) {
                @Override public void execute(Runnable entry) {
                    String caller = Thread.currentThread().getName();
                    if (caller.equals("slip-lane-0")) {
                        Runnable first = beforeStayingTurnIsQueued.getAndSet(null);
                        if (first != null) first.run();
                    }
                    super.execute(entry);
                    if (caller.equals("slip-submitter")) {
                        blockerQueued.countDown();
                        awaitQuietly(blockerEntered);
                    }
                }
            };
            pool.prestartAllCoreThreads();
            return pool;
        }, false, TimeUnit.MILLISECONDS.toNanos(200)); // long enough that no lane steals the blocker
        try {
            CountDownLatch ran = new CountDownLatch(1);
            AtomicInteger ranOn = new AtomicInteger(-1);
            AtomicInteger blockedLane = new AtomicInteger(-1);
            beforeStayingTurnIsQueued.set(() -> {
                Thread.ofPlatform().daemon(true).name("slip-submitter").start(() ->
                        lanes.executeOnLane(0, lane -> {
                            blockedLane.set(lane);
                            blocker(blockerEntered, release).run();
                        }));
                awaitQuietly(blockerQueued);
            });
            lanes.executeOnLane(0, lane -> lanes.continueOnLane(lane, next -> {
                ranOn.set(next);
                ran.countDown();
            }));
            assertTrue(blockerEntered.await(10, TimeUnit.SECONDS));
            assertTrue(ran.await(5, TimeUnit.SECONDS), "the idle lane must take the staying turn");
            assertEquals(0, blockedLane.get());
            assertEquals(1, ranOn.get());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    /**
     * A blocking turn reaches the idle lane after it was chosen for the probe
     * and before the probe is queued there. The probe then waits behind that
     * turn, so the waiting turn must be offered to the third lane too.
     */
    @Test
    void aProbeThatLandsBehindABlockingTurnIsOfferedToAnotherLane() throws Exception {
        AtomicReference<Runnable> beforeProbeIsQueued = new AtomicReference<>();
        AtomicInteger probedLane = new AtomicInteger(-1);
        CountDownLatch release = new CountDownLatch(1);
        ActorAffinityDispatcher lanes = new ActorAffinityDispatcher(3, CAPACITY, new int[0], lane -> {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(CAPACITY),
                    r -> Thread.ofPlatform().daemon(true).name("probe-lane-" + lane).unstarted(r)) {
                @Override public void execute(Runnable entry) {
                    if (entry.getClass().getSimpleName().equals("StealProbe")) {
                        Runnable first = beforeProbeIsQueued.getAndSet(null);
                        if (first != null) {
                            probedLane.set(lane);
                            first.run();
                        }
                    }
                    super.execute(entry);
                }
            };
            pool.prestartAllCoreThreads();
            return pool;
        }, false, TimeUnit.MICROSECONDS.toNanos(200));
        try {
            CountDownLatch homeEntered = new CountDownLatch(1);
            CountDownLatch probedEntered = new CountDownLatch(1);
            CountDownLatch ran = new CountDownLatch(1);
            AtomicInteger ranOn = new AtomicInteger(-1);
            beforeProbeIsQueued.set(() -> {
                Thread.ofPlatform().daemon(true).start(() -> lanes.executeOnLane(probedLane.get(),
                        lane -> blocker(probedEntered, release).run()));
                awaitQuietly(probedEntered);
            });
            lanes.executeOnLane(0, lane -> blocker(homeEntered, release).run());
            assertTrue(homeEntered.await(10, TimeUnit.SECONDS));
            lanes.executeOnLane(0, lane -> {
                ranOn.set(lane);
                ran.countDown();
            });
            assertEquals(0, probedEntered.getCount(), "a blocking turn must get ahead of the probe");
            assertTrue(ran.await(5, TimeUnit.SECONDS), "the third lane must take the waiting turn");
            assertEquals(3 - probedLane.get(), ranOn.get());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    /**
     * The lane that took a turn counts it once. With only two lanes, no third
     * lane's probe is counted for a moment and nothing else can take the next turn.
     */
    @Test
    void theNextTurnOfATakenTurnStaysOnTheLaneThatTookIt() throws Exception {
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MICROSECONDS.toNanos(50), new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            AtomicInteger blocked = new AtomicInteger(-1);
            lanes.executeOnLane(0, lane -> {
                blocked.set(lane);
                blocker(entered, release).run();
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            CountDownLatch ran = new CountDownLatch(1);
            AtomicInteger takenBy = new AtomicInteger(-1);
            AtomicInteger counted = new AtomicInteger(-1);
            AtomicInteger nextRanOn = new AtomicInteger(-1);
            lanes.executeOnLane(blocked.get(), lane -> {
                takenBy.set(lane);
                counted.set(lanes.outstandingTurns());
                lanes.continueOnLane(lane, next -> {
                    nextRanOn.set(next);
                    ran.countDown();
                });
            });
            assertTrue(ran.await(10, TimeUnit.SECONDS));
            assertEquals(1 - blocked.get(), takenBy.get());
            assertEquals(2, counted.get(), "the blocker and the taken turn");
            assertEquals(takenBy.get(), nextRanOn.get());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    /**
     * With a limit on active turns, an actor's next turn can wait for a permit
     * and then be queued by another carrier. By then its home lane may be
     * blocked by another actor, so the turn must not stay there.
     */
    @Test
    @ResourceLock(value = Resources.SYSTEM_PROPERTIES, mode = ResourceAccessMode.READ_WRITE)
    void aTurnThatWaitedForAPermitDoesNotStayBehindAnotherActor() throws Exception {
        String key = "ores.runtime.actor.max-active-turns";
        String prior = System.getProperty(key);
        System.setProperty(key, "3");
        List<CountDownLatch> releases = new ArrayList<>();
        try (ActorRuntime runtime = new ActorRuntime(IsolatePolicy.developer(),
                new ActorRuntime.DispatcherConfig(2, 2, 1, 32))) {
            try {
                Gated shared = new Gated(releases), sharedLater = new Gated(releases);
                Gated blockerFirst = new Gated(releases), blockerNext = new Gated(releases);
                Gated other = new Gated(releases), actorFirst = new Gated(releases);
                CountDownLatch actorNext = new CountDownLatch(1);
                var c = runtime.<Integer>spawnSharedTrusted(f -> (mail, turn) -> shared.run());
                var z = runtime.<Integer>spawnSharedTrusted(f -> (mail, turn) -> sharedLater.run());
                var x = runtime.<Integer>spawnPrivateTrusted(
                        f -> (mail, turn) -> (mail == 0 ? blockerFirst : blockerNext).run());
                var y = runtime.<Integer>spawnPrivateTrusted(f -> (mail, turn) -> other.run());
                var a = runtime.<Integer>spawnPrivateTrusted(f -> (mail, turn) -> {
                    if (mail == 0) actorFirst.run();
                    else actorNext.countDown();
                });
                c.send(0);
                shared.awaitEntered();
                x.send(0);
                blockerFirst.awaitEntered();
                y.send(0);
                other.awaitEntered(); // all three permits are in use
                a.send(0);
                a.send(1);
                x.send(1);
                blockerFirst.release.countDown(); // a runs on x's lane; x waits for a permit
                actorFirst.awaitEntered();
                z.send(0);
                actorFirst.release.countDown(); // x blocks that lane; a waits for a permit
                blockerNext.awaitEntered();
                other.release.countDown(); // the other private lane is now idle
                sharedLater.awaitEntered();
                Thread.sleep(50);
                shared.release.countDown(); // this shared carrier passes its permit to a
                assertTrue(actorNext.await(5, TimeUnit.SECONDS),
                        "the idle private lane must take the turn");
            } finally {
                releases.forEach(CountDownLatch::countDown);
            }
        } finally {
            if (prior == null) System.clearProperty(key);
            else System.setProperty(key, prior);
        }
    }

    /** A turn that reports when it starts and then blocks until released. */
    private static final class Gated {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Gated(List<CountDownLatch> releases) { releases.add(release); }

        void run() { blocker(entered, release).run(); }

        void awaitEntered() throws InterruptedException {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
