package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Direct production route-ledger test, independent of the compiler and HTTP stack. */
public final class ActorRollingGenerationRouteRaceProbe {
    private record Target(long epoch, int contender) { }
    private record Observation(long epoch, Target target) { }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void denied(Runnable action, Class<? extends RuntimeException> type) {
        try { action.run(); }
        catch (RuntimeException e) { if (type.isInstance(e)) return; throw e; }
        throw new AssertionError("expected " + type.getSimpleName());
    }
    @SuppressWarnings("removal")
    public static void main(String[] args) throws Exception {
        final int rounds = 64, publishers = 4, readers = 4, reads = 16;
        Target current = new Target(1, -1);
        int observations = 0;
        try (var route = new ActorRollingGenerationRoute<>(7L, current, rounds + 1);
             var pool = Executors.newFixedThreadPool(publishers + readers)) {
            for (int round = 1; round <= rounds; round++) {
                final long epoch = round;
                final Target old = current;
                try (var held = route.acquire()) {
                    check(held.target() == old && held.epoch() == epoch, "old admission");
                    var start = new CountDownLatch(1);
                    List<Future<Target>> writes = new ArrayList<>();
                    List<Future<List<Observation>>> batches = new ArrayList<>();
                    for (int i = 0; i < publishers; i++) {
                        var target = new Target(epoch + 1, i);
                        writes.add(pool.submit(() -> {
                            check(start.await(5, TimeUnit.SECONDS), "publication start");
                            return route.publishReady(epoch, target) ? target : null;
                        }));
                    }
                    for (int i = 0; i < readers; i++) {
                        Callable<List<Observation>> reader = () -> {
                            check(start.await(5, TimeUnit.SECONDS), "reader start");
                            List<Observation> result = new ArrayList<>();
                            for (int j = 0; j < reads; j++) {
                                try (var lease = route.acquire()) {
                                    result.add(new Observation(lease.epoch(), lease.target()));
                                }
                            }
                            return result;
                        };
                        batches.add(pool.submit(reader));
                    }
                    start.countDown();
                    int wins = 0;
                    Target winner = null;
                    for (var write : writes) {
                        var candidate = write.get(5, TimeUnit.SECONDS);
                        if (candidate != null) { wins++; winner = candidate; }
                    }
                    check(wins == 1, "publication CAS must have one winner");
                    for (var batch : batches) {
                        for (var obs : batch.get(5, TimeUnit.SECONDS)) {
                            check((obs.epoch() == epoch && obs.target() == old) ||
                                  (obs.epoch() == epoch + 1 && obs.target() == winner),
                                  "mixed or losing route identity");
                            observations++;
                        }
                    }
                    check(held.target() == old && !route.admissionsDrained(epoch), "retained admission lost");
                    check(!route.publishReady(epoch, new Target(epoch + 1, -2)), "stale publication");
                    check(route.snapshot().activeEpoch() == epoch + 1, "wrong active epoch");
                    check(route.snapshot().liveGenerations() == epoch + 1, "wrong retention count");
                    current = winner;
                    held.close();
                    held.close();
                    check(held.released() && route.admissionsDrained(epoch), "drain after idempotent release");
                    denied(held::target, IllegalStateException.class);
                    denied(() -> route.acknowledgePhysicallyRetired(epoch), IllegalStateException.class);
                }
            }
            for (long invalid : new long[]{Long.MIN_VALUE, -1, 0, rounds + 2L, (1L << 32) + 1L, Long.MAX_VALUE}) {
                check(route.drainingTarget(invalid) == null, "invalid epoch aliases target");
                check(!route.admissionsDrained(invalid), "invalid epoch aliases drain");
            }
            var before = route.snapshot();
            denied(() -> route.preflightPublication(rounds + 1), IllegalStateException.class);
            denied(() -> route.publishReady(rounds + 1, new Target(rounds + 2, -1)), IllegalStateException.class);
            check(before.equals(route.snapshot()), "capacity denial changed state");
            try (var held = route.acquire()) {
                route.close();
                denied(route::acquire, IllegalStateException.class);
                check(held.target() == current && !route.admissionsDrained(rounds + 1), "close lost held admission");
            }
            check(route.admissionsDrained(rounds + 1), "close drain");
        }
        check(observations == rounds * readers * reads, "incomplete observation coverage");
        System.out.printf("ROUTE_LEDGER_HOST_PASS rounds=%d publications=%d admissions=%d%n",
                rounds, rounds * publishers, observations);
    }
}
