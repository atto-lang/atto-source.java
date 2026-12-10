package dev.oreslang.runtime;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class PreparedAuthorityCheck {
    private static final long E = 9007199254740993L;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("prepared authority invariant"); }
    private static CohortPublicationV1 registry() {
        return new CohortPublicationV1(List.of(new CohortPublicationV1.Entry(1,null,null,null)));
    }
    private static CohortPublicationV1.BoundReservation token() {
        return new CohortPublicationV1.BoundReservation(E,0,new long[]{1},
                List.of(new CohortPublicationV1.Entry(2,new Object(),new Object(),new Object())));
    }
    private static CohortStagingClaimV1<CohortPublicationV1.BoundReservation> claim(CohortPublicationV1.BoundReservation token) {
        var c = new CohortStagingClaimV1<CohortPublicationV1.BoundReservation>(E);
        c.begin(E); c.finishReservation(token); return c;
    }
    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i=0; i<256; ++i) {
                var left=registry(); var right=registry(); var before=left.snapshot();
                var t=token(); var c=claim(t); var u=token(); var foreign=claim(u);
                var p=left.prepareStaged(E,c,t);
                check(!p.apply(null));
                check(!c.commitPublication(E,null,left));
                check(!c.commitPublication(E+1,p,left));
                check(!foreign.commitPublication(E,p,left));
                check(!c.commitPublication(E,p,right));
                check(left.snapshot()==before && c.ownsStaged(E,t));
                var q=left.prepareStaged(E,foreign,u);
                var start=new CountDownLatch(1);
                var a=pool.submit(()->{start.await();return c.commitPublication(E,p,left);});
                var b=pool.submit(()->{start.await();return foreign.commitPublication(E,q,left);});
                start.countDown();
                boolean first=a.get(5,TimeUnit.SECONDS),second=b.get(5,TimeUnit.SECONDS);
                check(first!=second);
                var loser=first?foreign:c; var lost=first?u:t;
                check(loser.ownsStaged(E,lost));
                check(loser.takeForDiscard(E)==lost);lost.confirmCleanupReleased();loser.finishDiscard();
                check(!c.commitPublication(E,p,left)&&!foreign.commitPublication(E,q,left));
                check(left.snapshot()!=before && right.snapshot().entries().get(0).retired());
            }
        } finally {pool.shutdownNow();}
        System.out.println("PASS PREPARED_AUTHORITY races=256 null_permit=256 null_ticket=256 wrong_episode=256 foreign_claim=256 foreign_registry=256 stale_cleanup=256");
    }
}
