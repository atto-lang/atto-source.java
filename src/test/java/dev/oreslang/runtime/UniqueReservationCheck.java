package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class UniqueReservationCheck {
    private static final long EPISODE = 9007199254740993L;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("unique reservation invariant"); }
    private static boolean issue(CohortStagingClaimV1<CohortStagingClaimV1.Reservation> c,
            CohortStagingClaimV1.Reservation token) {
        try { c.finishReservation(token); return true; }
        catch (IllegalStateException denied) { return false; }
    }
    private static CohortStagingClaimV1<CohortStagingClaimV1.Reservation> begin(long ep) {
        var c = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(ep);
        c.begin(ep); return c;
    }
    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 256; ++round) {
                var token = new CohortPublicationV1.BoundReservation(EPISODE, 0, new long[]{1},
                        List.of(new CohortPublicationV1.Entry(2,new Object(),new Object(),new Object())));
                var wrong = begin(EPISODE + 1);
                check(!issue(wrong, token));
                wrong.failReservation();
                var claims = new java.util.ArrayList<CohortStagingClaimV1<CohortStagingClaimV1.Reservation>>();
                var jobs = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                var start = new CountDownLatch(1);
                for (int i=0; i<8; ++i) {
                    var claim = begin(EPISODE); claims.add(claim);
                    jobs.add(pool.submit(() -> { start.await(); return issue(claim, token); }));
                }
                start.countDown();
                int wins = 0;
                CohortStagingClaimV1<CohortStagingClaimV1.Reservation> winner = null;
                for (int i=0; i<8; ++i) {
                    if (jobs.get(i).get(5, TimeUnit.SECONDS)) { ++wins; winner = claims.get(i); }
                    else { check(claims.get(i).phase() == CohortStagingClaimV1.Phase.RESERVING); claims.get(i).failReservation(); }
                }
                check(wins == 1 && winner != null);
                var during = begin(EPISODE); check(!issue(during, token)); during.failReservation();
                if ((round & 1) == 0) {
                    var registry = new CohortPublicationV1(List.of(new CohortPublicationV1.Entry(1,null,null,null)));
                    var p = registry.prepareStaged(EPISODE, winner, token);
                    check(registry.commitStaged(p, EPISODE, winner));
                } else {
                    check(winner.takeForDiscard(EPISODE) == token);
                    var discarding = begin(EPISODE); check(!issue(discarding, token)); discarding.failReservation();
                    token.confirmCleanupReleased();
                    winner.finishDiscard();
                }
                var after = begin(EPISODE); check(!issue(after, token)); after.failReservation();
                check(winner.phase() == CohortStagingClaimV1.Phase.CLOSED);
            }
        } finally { pool.shutdownNow(); }
        System.out.println("PASS UNIQUE_RESERVATION rounds=256 competitors=2048 winners=256 losers=1792 wrong_episode=256 replay_denials=640");
    }
}
