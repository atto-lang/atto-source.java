package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class CohortStagingClaimV1Standalone {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("staging invariant violated");
    }
    private static void reject(Runnable operation) {
        try { operation.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("invalid transition admitted");
    }
    public static void main(String[] args) throws Exception {
        final int rounds = 256, contenders = 8;
        int rejected = 0;
        var pool = Executors.newFixedThreadPool(contenders);
        try {
            for (int round = 0; round < rounds; round++) {
                long episode = round + 1L;
                var claim = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(episode);
                var token = new CohortStagingClaimV1.Reservation(episode);
                reject(() -> claim.begin(episode + 1));
                reject(() -> claim.finishReservation(token));
                reject(() -> claim.takeForDiscard(episode));
                reject(claim::finishDiscard);
                rejected += 4;
                var start = new CountDownLatch(1);
                var ready = new CountDownLatch(contenders);
                var done = new CountDownLatch(contenders);
                var wins = new AtomicInteger();
                var losses = new AtomicInteger();
                for (int i = 0; i < contenders; i++) pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        try { claim.begin(episode); wins.incrementAndGet(); }
                        catch (IllegalStateException expected) { losses.incrementAndGet(); }
                    } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    finally { done.countDown(); }
                });
                check(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                check(done.await(5, TimeUnit.SECONDS));
                check(wins.get() == 1 && losses.get() == contenders - 1);
                rejected += losses.get();
                reject(() -> claim.takeForDiscard(episode));
                rejected++;
                if ((round & 1) == 0) {
                    claim.finishReservation(token);
                    reject(() -> claim.takeForDiscard(episode + 1));
                    check(claim.takeForDiscard(episode) == token);
                    reject(() -> claim.takeForDiscard(episode));
                    reject(() -> claim.begin(episode));
                    token.confirmCleanupReleased();
                    claim.finishDiscard();
                    rejected += 3;
                } else claim.failReservation();
                reject(() -> claim.begin(episode));
                reject(() -> claim.takeForDiscard(episode));
                check(claim.phase() == CohortStagingClaimV1.Phase.CLOSED);
                rejected += 2;
            }
        } finally { pool.shutdownNow(); }
        System.out.printf("PASS COHORT_STAGING rounds=%d claims=%d denied=%d%n",
                rounds, rounds * contenders, rejected);
    }
}
