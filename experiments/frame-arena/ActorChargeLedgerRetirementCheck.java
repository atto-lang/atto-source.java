package dev.oreslang.runtime;

/** Tests the actual shared charge ledger, not scheduler authentication. */
final class ActorChargeLedgerRetirementCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void deny(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("unexpected success");
    }
    private static final class Budget {
        final long limit;
        long used;
        boolean failRefund;
        int charges, refunds;
        Budget(long limit) { this.limit=limit; }
        void charge(long n) {
            check(n>=0 && n<=limit-used);
            used+=n; charges++;
        }
        void refund(long n) {
            check(n>=0 && n<=used);
            if(failRefund) throw new IllegalStateException("injected refund failure");
            used-=n; refunds++;
        }
    }
    public static void main(String[] args) {
        long cycles=0, rejected=0, failedRefunds=0, settlements=0;
        var kinds=ActorChargeLedger.Kind.values();
        for(long limit:new long[]{1,2,64,Long.MAX_VALUE}) {
            for(var from:kinds) for(var to:kinds) {
                var ledger=new ActorChargeLedger(limit);
                var budget=new Budget(limit);
                for(int n=0;n<64;n++) {
                    ledger.reserve(from,limit,budget::charge);
                    check(ledger.remaining()==0 && ledger.used(from)==limit && budget.used==limit);
                    int charges=budget.charges, refunds=budget.refunds;
                    deny(()->ledger.reserve(to,1,budget::charge)); rejected++;
                    check(budget.charges==charges);
                    budget.failRefund=true;
                    deny(()->ledger.release(from,limit,budget::refund)); failedRefunds++;
                    check(ledger.remaining()==0 && ledger.used(from)==limit && budget.used==limit && budget.refunds==refunds);
                    deny(()->ledger.reserve(to,1,budget::charge)); rejected++;
                    check(budget.charges==charges);
                    budget.failRefund=false;
                    ledger.release(from,limit,budget::refund); settlements++;
                    check(ledger.remaining()==limit && budget.used==0 && ledger.used(from)==0);
                    ledger.reserve(to,limit,budget::charge);
                    check(ledger.used(to)==limit && ledger.remaining()==0);
                    ledger.release(to,limit,budget::refund); settlements++;
                    for(var kind:kinds) check(ledger.used(kind)==0);
                    check(ledger.remaining()==limit && budget.used==0);
                    cycles++;
                }
            }
        }
        // Four limits, all seven-by-seven transfers, 64 cycles per transfer.
        check(cycles==12544 && rejected==25088 && failedRefunds==12544 && settlements==25088);
        System.out.printf("JAVA_THEATRE_CHARGE_PASS cycles=%d full_denials=%d refund_failures=%d settlements=%d%n",cycles,rejected,failedRefunds,settlements);
    }
}
