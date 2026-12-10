package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class CleanupFenceCheck {
    private static final long EPISODE = 9007199254740993L;
    private static void check(boolean b) { if (!b) throw new AssertionError("cleanup fence invariant"); }
    private static CohortStagingClaimV1<CohortStagingClaimV1.Reservation> begin() {
        var claim = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(EPISODE);
        claim.begin(EPISODE);
        return claim;
    }
    private static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException expected) { return; }
        throw new AssertionError("invalid transition admitted");
    }
    private static CohortPublicationV1 registry() {
        return new CohortPublicationV1(List.of(new CohortPublicationV1.Entry(1, null, null, null)));
    }
    private static List<CohortPublicationV1.Entry> replacement() {
        return List.of(new CohortPublicationV1.Entry(2, new Object(), new Object(), new Object()));
    }
    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i=0; i<256; ++i) {
                var token = new CohortPublicationV1.BoundReservation(EPISODE, 0, new long[]{1}, replacement());
                var claim = begin(); claim.finishReservation(token);
                var registry = registry(); var before = registry.snapshot();
                var prepared = registry.prepareStaged(EPISODE, claim, token);
                var start = new CountDownLatch(1);
                var publish = pool.submit(() -> { start.await(); return registry.commitStaged(prepared, EPISODE, claim); });
                var cleanup = pool.submit(() -> { start.await(); return token.fenceCleanup(); });
                start.countDown();
                boolean published = publish.get(5, TimeUnit.SECONDS);
                check(published != cleanup.get(5, TimeUnit.SECONDS));
                check(published != (registry.snapshot() == before));
                check(!claim.ownsStaged(EPISODE, token));
                check(!registry.commitStaged(prepared, EPISODE, claim));
                reject(() -> claim.takeForDiscard(EPISODE));
                reject(() -> begin().finishReservation(token));
                check(token.fenceCleanup() != published);
            }
            for (int i=0; i<256; ++i) {
                var token = new CohortPublicationV1.BoundReservation(EPISODE, 0, new long[]{1}, replacement());
                var claim = begin();
                var start = new CountDownLatch(1);
                var issue = pool.submit(() -> {
                    start.await();
                    try { claim.finishReservation(token); return true; }
                    catch (IllegalStateException denied) { return false; }
                });
                var cleanup = pool.submit(() -> { start.await(); return token.fenceCleanup(); });
                start.countDown();
                issue.get(5, TimeUnit.SECONDS); check(cleanup.get(5, TimeUnit.SECONDS));
                check(!claim.ownsStaged(EPISODE, token));
                reject(() -> registry().prepareStaged(EPISODE, claim, token));
                reject(() -> begin().finishReservation(token));
            }
            for (int i=0; i<256; ++i) {
                var token = new CohortPublicationV1.BoundReservation(EPISODE, 0, new long[]{1}, replacement());
                var claim = begin(); claim.finishReservation(token);
                var registry = registry(); var before = registry.snapshot();
                var prepared = registry.prepareStaged(EPISODE, claim, token);
                if ((i&1)==0) {
                    check(registry.commitStaged(prepared, EPISODE, claim));
                    check(!token.fenceCleanup());
                } else {
                    check(claim.takeForDiscard(EPISODE)==token);
                    check(token.fenceCleanup());
                    check(!registry.commitStaged(prepared, EPISODE, claim));
                    check(registry.snapshot()==before);
                    token.confirmCleanupReleased();
                    claim.finishDiscard();
                }
            }
        } finally { pool.shutdownNow(); }
        System.out.println("PASS CLEANUP_FENCE publish_cleanup_races=256 issue_cleanup_races=256 forced_orderings=256");
    }
}
