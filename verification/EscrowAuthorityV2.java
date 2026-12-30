// HOST_ONLY: one-slot receipt reference, no authenticated transport or guest execution.
public final class EscrowAuthorityV2 {
    enum Kind { OWNED, ESCROW, RETIRING, EMPTY }
    record Receipt(long generation, int issuer, Kind kind) {}
    static final class Ledger {
        long generation;
        int owner;
        Kind phase = Kind.OWNED;
        final boolean[] open = {true, true};
        final int[] charge = {32, 0};
        Ledger(long g) { generation = g; }
        Receipt receipt() { return new Receipt(generation, owner, phase); }
        boolean matches(Receipt r, Kind k) {
            return phase == k && r.kind() == k && r.generation() == generation && r.issuer() == owner;
        }
        boolean send(Receipt r) {
            if (!matches(r, Kind.OWNED) || !open[1-owner] || generation == -1L) return false;
            generation++; phase = Kind.ESCROW; return true;
        }
        boolean settle(Receipt r, boolean receive) {
            if (!matches(r, Kind.ESCROW)) return false;
            if (receive) { charge[owner] = 0; owner = 1-owner; charge[owner] = 32; }
            phase = open[owner] ? Kind.OWNED : Kind.RETIRING;
            return true;
        }
        void stop(int actor) {
            open[actor] = false;
            if (phase == Kind.ESCROW || (phase == Kind.OWNED && actor == owner))
                phase = open[owner] ? Kind.OWNED : Kind.RETIRING;
        }
        boolean free(Receipt r) {
            if (!matches(r, Kind.OWNED) && !matches(r, Kind.RETIRING)) return false;
            charge[owner] = 0; phase = Kind.EMPTY; return true;
        }
    }
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) {
        long cases = 0;
        for (long start : new long[]{1, 2, Long.MAX_VALUE, -2L}) {
            for (int outcome = 0; outcome < 4; outcome++) {
                Ledger l = new Ledger(start);
                Receipt old = l.receipt(); check(l.send(old)); Receipt ticket = l.receipt();
                if (outcome == 0) check(l.settle(ticket, false));
                else if (outcome == 1) check(l.settle(ticket, true));
                else l.stop(outcome-2);
                Receipt current = l.receipt();
                for (long g : new long[]{start, current.generation(), current.generation()-1})
                    for (int issuer = 0; issuer < 2; issuer++)
                        for (Kind k : Kind.values()) {
                            Receipt r = new Receipt(g, issuer, k);
                            boolean expected = r.equals(current);
                            check(l.matches(r, current.kind()) == expected); cases++;
                        }
                check(!l.free(old)); check(!l.free(ticket));
                check(!l.settle(ticket, false)); check(!l.settle(ticket, true));
                check(l.charge[0]+l.charge[1] == 32);
                check(l.free(current)); check(!l.free(current));
                check(l.charge[0]+l.charge[1] == 0);
            }
        }
        Ledger l = new Ledger(-1L); check(!l.send(l.receipt())); check(l.free(l.receipt()));
        System.out.println("PASS receipt cases=" + cases);
    }
}
