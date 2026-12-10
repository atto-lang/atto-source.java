package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class ReleaseReceiptCheck {
    private static final long E = 9007199254740993L;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("release receipt invariant"); }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalStateException denied) { return; }
        throw new AssertionError("unconfirmed release admitted");
    }
    private static CohortStagingClaimV1<CohortStagingClaimV1.Reservation> staged(CohortStagingClaimV1.Reservation token) {
        var c = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(E);
        c.begin(E); c.finishReservation(token); return c;
    }
    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i=0; i<256; ++i) {
                var token = new CohortStagingClaimV1.Reservation(E);
                reject(token::confirmCleanupReleased);
                var c = staged(token);
                reject(token::confirmCleanupReleased);
                if ((i&1)==0) check(c.takeForDiscard(E)==token);
                else check(token.fenceCleanup());
                check(!token.cleanupReleased() && !c.reconcileReleased(E));
                reject(c::finishDiscard);
                var before = c.phase();
                check(before != CohortStagingClaimV1.Phase.CLOSED);
                // Independent release authority; fencing or simulated fault is insufficient.
                var foreign = new CohortStagingClaimV1.Reservation(E);
                check(foreign.fenceCleanup()); foreign.confirmCleanupReleased();
                check(!c.reconcileReleased(E) && c.phase()==before);
                token.confirmCleanupReleased();
                check(!c.reconcileReleased(E+1));
                var start = new CountDownLatch(1);
                var a = pool.submit(() -> { start.await(); return c.reconcileReleased(E); });
                var b = pool.submit(() -> { start.await(); return c.reconcileReleased(E); });
                start.countDown();
                check(a.get(5, TimeUnit.SECONDS) != b.get(5, TimeUnit.SECONDS));
                check(c.phase()==CohortStagingClaimV1.Phase.CLOSED);
                check(token.fenceCleanup() && token.cleanupReleased());
                reject(token::confirmCleanupReleased);
                reject(() -> staged(token));
            }
            for (int i=0; i<256; ++i) {
                var token = new CohortPublicationV1.BoundReservation(E,0,new long[]{1},
                        List.of(new CohortPublicationV1.Entry(2,new Object(),new Object(),new Object())));
                var c = staged(token);
                var r = new CohortPublicationV1(List.of(new CohortPublicationV1.Entry(1,null,null,null)));
                var p = r.prepareStaged(E,c,token);
                check(r.commitStaged(p,E,c));
                check(!token.fenceCleanup() && !token.cleanupReleased() && !c.reconcileReleased(E));
                reject(token::confirmCleanupReleased);
            }
        } finally { pool.shutdownNow(); }
        System.out.println("PASS RELEASE_RECEIPT reconciliation_races=256 foreign_receipts=256 unconfirmed_rejections=256 published_rejections=256");
    }
}
