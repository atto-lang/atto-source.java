package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class CohortOwnedPublicationV1Standalone {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("owned publication invariant violated");
    }
    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("invalid ownership operation admitted");
    }
    private static CohortPublicationV1.Entry retired(long gen) {
        return new CohortPublicationV1.Entry(gen, null, null, null);
    }
    private static CohortPublicationV1.Entry live(long gen) {
        return new CohortPublicationV1.Entry(gen, new Object(), new Object(), new Object());
    }
    private static CohortStagingClaimV1<Object> staged(long episode, Object token) {
        var claim = new CohortStagingClaimV1<Object>(episode);
        claim.begin(episode);
        claim.finishReservation(token);
        return claim;
    }
    public static void main(String[] args) throws Exception {
        int rounds = 256;
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < rounds; ++round) {
                var registry = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var other = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var before = registry.snapshot();
                var next = List.of(live(3), live(4));
                Object token = new Object();
                var claim = staged(17, token);
                var wrongClaim = staged(17, token);
                reject(() -> registry.prepareStaged(17, 0, new long[]{1, 2}, next, claim, new Object()));
                reject(() -> registry.prepareStaged(18, 0, new long[]{1, 2}, next, claim, token));
                var prepared = registry.prepareStaged(17, 0, new long[]{1, 2}, next, claim, token);
                check(!registry.commit(prepared, 17));
                check(!registry.commitStaged(prepared, 17, wrongClaim));
                check(!registry.commitStaged(prepared, 18, claim));
                check(!other.commitStaged(prepared, 17, claim));
                check(registry.snapshot() == before && claim.ownsStaged(17, token));
                // Force each ordering as well as actual competing calls.
                boolean published;
                if (round % 3 == 0) {
                    published = registry.commitStaged(prepared, 17, claim);
                    check(published);
                    reject(() -> claim.takeForDiscard(17));
                } else if (round % 3 == 1) {
                    check(claim.takeForDiscard(17) == token);
                    check(!registry.commitStaged(prepared, 17, claim));
                    claim.finishDiscard();
                    published = false;
                } else {
                    var start = new CountDownLatch(1);
                    var commit = pool.submit(() -> { start.await(); return registry.commitStaged(prepared, 17, claim); });
                    var discard = pool.submit(() -> {
                        start.await();
                        Object owned;
                        try { owned = claim.takeForDiscard(17); }
                        catch (IllegalStateException denied) { return false; }
                        check(owned == token);
                        claim.finishDiscard();
                        return true;
                    });
                    start.countDown();
                    published = commit.get(5, TimeUnit.SECONDS);
                    check(published != discard.get(5, TimeUnit.SECONDS));
                }
                check(claim.phase() == CohortStagingClaimV1.Phase.CLOSED);
                check(!registry.commitStaged(prepared, 17, claim));
                reject(() -> claim.takeForDiscard(17));
                check(!claim.canBegin(17));
                var after = registry.snapshot();
                check(published ? after.entries().equals(next) : after == before);
                // A competing claim changes the baseline; losing CAS must
                // not consume its reservation or falsely report cleanup.
                var staleRegistry = new CohortPublicationV1(List.of(retired(1), retired(2)));
                var loser = staged(21, token);
                var lost = staleRegistry.prepareStaged(21, 0, new long[]{1, 2}, next, loser, token);
                var won = staleRegistry.prepare(22, 0, new long[]{1, 2}, List.of(live(5), live(6)));
                check(staleRegistry.commit(won, 22));
                check(!staleRegistry.commitStaged(lost, 21, loser));
                check(loser.ownsStaged(21, token));
                check(loser.takeForDiscard(21) == token);
                loser.finishDiscard();
            }
        } finally { pool.shutdownNow(); }
        System.out.printf("PASS OWNED_COHORT_PUBLICATION rounds=%d ownership_races=%d stale_cleanup=%d%n",
                rounds, rounds / 3, rounds);
    }
}
