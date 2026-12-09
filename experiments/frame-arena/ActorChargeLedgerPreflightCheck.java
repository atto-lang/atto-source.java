package dev.oreslang.runtime;

/** Validate local arguments before invoking external budget effects. */
final class ActorChargeLedgerPreflightCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Class<? extends Throwable> type, Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            check(type.isInstance(failure));
            return;
        }
        throw new AssertionError("unexpected acceptance");
    }
    private static final class Budget {
        long used;
        int charges, refunds;
        void charge(long n) { used = Math.addExact(used, n); charges++; }
        void refund(long n) { check(n <= used); used -= n; refunds++; }
    }
    public static void main(String[] args) {
        int cases = 0, denials = 0;
        for (long limit : new long[]{0, 1, 2, 64, Long.MAX_VALUE}) {
            for (var kind : ActorChargeLedger.Kind.values()) {
                for (long held : new long[]{0, limit}) {
                    var ledger = new ActorChargeLedger(limit);
                    var budget = new Budget();
                    ledger.reserve(kind, held, budget::charge);
                    for (long n : new long[]{0, limit - held}) {
                        reject(NullPointerException.class, () -> ledger.reserve(null, n, budget::charge));
                        reject(NullPointerException.class, () -> ledger.release(null, n, budget::refund));
                        reject(NullPointerException.class, () -> ledger.reserve(kind, n, null));
                        reject(NullPointerException.class, () -> ledger.release(kind, 0, null));
                        denials += 4;
                        check(budget.used == held && budget.charges == 1 && budget.refunds == 0);
                        check(ledger.remaining() == limit - held);
                        for (var k : ActorChargeLedger.Kind.values())
                            check(ledger.used(k) == (k == kind ? held : 0));
                    }
                    ledger.release(kind, held, budget::refund);
                    check(budget.used == 0 && budget.refunds == 1 && ledger.remaining() == limit);
                    cases++;
                }
            }
        }
        System.out.printf("JAVA_CHARGE_PREFLIGHT_PASS cases=%d denials=%d%n", cases, denials);
    }
}
