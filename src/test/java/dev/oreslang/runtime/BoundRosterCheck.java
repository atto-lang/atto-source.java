package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;

final class BoundRosterCheck {
    private static final long E = 9007199254740993L;
    private static void check(boolean ok) { if (!ok) throw new AssertionError("bound roster invariant"); }
    private static void reject(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("unbound roster admitted");
    }
    private static CohortStagingClaimV1<CohortStagingClaimV1.Reservation> staged(CohortStagingClaimV1.Reservation token) {
        var c = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(E);
        c.begin(E); c.finishReservation(token); return c;
    }
    private static CohortPublicationV1.Entry live(long generation) {
        return new CohortPublicationV1.Entry(generation, new Object(), new Object(), new Object());
    }
    public static void main(String[] args) {
        for (int i=0; i<256; ++i) {
            var old = new long[]{1, 2};
            var entries = new ArrayList<>(List.of(live(3), live(4)));
            var expected = List.copyOf(entries);
            var token = new CohortPublicationV1.BoundReservation(E,0,old,entries);
            var c = staged(token);
            var foreign = new CohortPublicationV1.BoundReservation(E,0,new long[]{1,2},List.of(live(5),live(6)));
            var f = staged(foreign);
            var unbound = new CohortStagingClaimV1.Reservation(E);
            var u = staged(unbound);
            var r = new CohortPublicationV1(List.of(new CohortPublicationV1.Entry(1,null,null,null),new CohortPublicationV1.Entry(2,null,null,null)));
            var before = r.snapshot();
            old[0] = 99; entries.set(0,live(7));
            reject(() -> r.prepareStaged(E,u,unbound));
            reject(() -> r.prepareStaged(E,c,foreign));
            reject(() -> r.prepareStaged(E+1,c,token));
            var p = r.prepareStaged(E,c,token);
            check(!r.commitStaged(p,E,f));
            check(r.snapshot()==before && r.commitStaged(p,E,c));
            check(r.snapshot().entries().equals(expected));
            check(!r.commitStaged(p,E,c));
        }
        System.out.println("PASS BOUND_ROSTER rounds=256 unbound_denials=256 foreign_token_denials=256 wrong_episode_denials=256 foreign_claim_denials=256");
    }
}
