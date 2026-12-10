package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class CohortPublicationV1Standalone {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("publication invariant violated");
    }
    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) { return; }
        throw new AssertionError("invalid preparation admitted");
    }
    private static CohortPublicationV1.Entry retired(long generation) {
        return new CohortPublicationV1.Entry(generation, null, null, null);
    }
    private static CohortPublicationV1.Entry live(long generation) {
        return new CohortPublicationV1.Entry(generation, new Object(), new Object(), new Object());
    }
    private static CohortStagingClaimV1<CohortPublicationV1.BoundReservation> staged(
            long episode, CohortPublicationV1.BoundReservation token) {
        var claim = new CohortStagingClaimV1<CohortPublicationV1.BoundReservation>(episode);
        claim.begin(episode); claim.finishReservation(token); return claim;
    }
    private static CohortPublicationV1.Prepared prepare(CohortPublicationV1 registry,
            long episode, int first, long[] old, List<CohortPublicationV1.Entry> entries) {
        var token = new CohortPublicationV1.BoundReservation(episode, first, old, entries);
        return registry.prepareStaged(episode, staged(episode, token), token);
    }
    public static void main(String[] args) throws Exception {
        final int rounds = 256, reads = 512;
        var pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < rounds; ++round) {
                var untouched = live(7);
                var initial = List.of(untouched, retired(8), retired(9));
                var registry = new CohortPublicationV1(initial);
                var foreign = new CohortPublicationV1(initial);
                var before = registry.snapshot();
                var a = live(10);
                var b = live(11);
                var c = live(12);
                var d = live(13);
                reject(() -> new CohortPublicationV1.Entry(1, new Object(), null, null));
                reject(() -> prepare(registry, 1, 0, new long[]{7}, List.of(a)));
                reject(() -> prepare(registry, 1, 1, new long[]{8, 7}, List.of(a, b)));
                reject(() -> prepare(registry, 1, 1, new long[]{8, 9}, List.of(a, retired(11))));
                reject(() -> prepare(registry, 1, 1, new long[]{8, 9}, List.of(a, live(9))));
                reject(() -> prepare(registry, 1, 1, new long[]{8, 9}, List.of(a, a)));
                reject(() -> prepare(registry, 1, 1, new long[]{8}, List.of(
                        new CohortPublicationV1.Entry(10, untouched.actor(), new Object(), new Object()))));
                check(registry.snapshot() == before);
                var pt = new CohortPublicationV1.BoundReservation(1, 1, new long[]{8, 9}, List.of(a, b));
                var qt = new CohortPublicationV1.BoundReservation(2, 1, new long[]{8, 9}, List.of(c, d));
                var pc = staged(1, pt);
                var qc = staged(2, qt);
                var p = registry.prepareStaged(1, pc, pt);
                var q = registry.prepareStaged(2, qc, qt);
                check(registry.snapshot() == before);
                check(!foreign.commitStaged(p, 1, pc));
                check(!registry.commitStaged(p, 2, pc));
                var start = new CountDownLatch(1);
                var first = pool.submit(() -> { start.await(); return registry.commitStaged(p, 1, pc); });
                var second = pool.submit(() -> { start.await(); return registry.commitStaged(q, 2, qc); });
                var reader = (java.util.concurrent.Callable<Integer>) () -> {
                    start.await();
                    for (int i = 0; i < reads; ++i) {
                        var v = registry.snapshot().entries();
                        check(v.get(0) == untouched);
                        boolean old = v.get(1).retired() && v.get(2).retired();
                        boolean left = v.get(1) == a && v.get(2) == b;
                        boolean right = v.get(1) == c && v.get(2) == d;
                        check(old || left || right);
                    }
                    return reads;
                };
                var r1 = pool.submit(reader);
                var r2 = pool.submit(reader);
                start.countDown();
                boolean won = first.get(5, TimeUnit.SECONDS);
                check(won != second.get(5, TimeUnit.SECONDS));
                check(r1.get(5, TimeUnit.SECONDS) == reads && r2.get(5, TimeUnit.SECONDS) == reads);
                var after = registry.snapshot();
                check(after.entries().get(1) == (won ? a : c));
                check(after.entries().get(2) == (won ? b : d));
                check(before.entries().get(1).retired() && before.entries().get(2).retired());
                check(!registry.commitStaged(p, 1, pc) && !registry.commitStaged(q, 2, qc));
                check(registry.snapshot() == after);
            }
        } finally { pool.shutdownNow(); }
        System.out.printf("PASS COHORT_PUBLICATION rounds=%d competing_commits=%d reader_snapshots=%d denied_preparations=%d%n",
                rounds, rounds * 2, rounds * reads * 2, rounds * 7);
    }
}
