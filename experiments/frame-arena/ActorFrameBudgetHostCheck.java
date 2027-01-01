package dev.oreslang.runtime;

final class ActorFrameBudgetHostCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void deny(Runnable r) {
        try { r.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("unexpected admission");
    }
    private static final class RuntimeBudget {
        long used;
        boolean denyCharge, denyRefund;
        void charge(long n) {
            if (denyCharge || n > 64 - used) throw new IllegalStateException("runtime quota");
            used += n;
        }
        void refund(long n) {
            if (denyRefund || n > used) throw new IllegalStateException("runtime refund");
            used -= n;
        }
    }
    public static void main(String[] args) {
        var owner = ExecutionContext.actor(20, 1, 30, 7, 1, 0, 0).allocationDomain();
        for (int i = 0; i < 10000; i++) {
            var budget = new RuntimeBudget();
            var ledger = new ActorChargeLedger(48);
            var arena = new ActorFrameArena(owner, 4, 64, ledger, budget::charge, budget::refund);
            ledger.reserve(ActorChargeLedger.Kind.HEAP, 24, budget::charge);
            var e = arena.newSynchronousExecution();
            var f = arena.push(e, 8);
            arena.write(e, f, 0, new byte[] {42});
            deny(() -> arena.push(e, 17));
            check(arena.usedBytes() == 8 && ledger.remaining() == 16 && budget.used == 32);
            budget.denyCharge = true;
            deny(() -> arena.push(e, 8));
            check(arena.usedBytes() == 8 && ledger.remaining() == 16 && budget.used == 32);
            budget.denyCharge = false;
            check(arena.read(e, f, 0, 1)[0] == 42);
            var g = arena.push(e, 16);
            check(arena.usedBytes() == 24 && ledger.remaining() == 0 && budget.used == 48);
            arena.suspend(e, g);
            check(ledger.used(ActorChargeLedger.Kind.FRAME) == 24);
            arena.resume(e, g);
            budget.denyRefund = true;
            deny(() -> arena.pop(e, g));
            check(arena.isPoisoned() && arena.liveFrames() == 2 && arena.usedBytes() == 24 && budget.used == 48);
            deny(arena::retireQuiesced);
            check(!arena.isRetired() && ledger.used(ActorChargeLedger.Kind.FRAME) == 24);
            budget.denyRefund = false;
            arena.cancel(e); arena.cancel(e); arena.retireQuiesced(); arena.retireQuiesced();
            check(arena.isRetired() && arena.usedBytes() == 0 && arena.liveFrames() == 0);
            check(ledger.used(ActorChargeLedger.Kind.FRAME) == 0 && ledger.remaining() == 24 && budget.used == 24);
            ledger.release(ActorChargeLedger.Kind.HEAP, 24, budget::refund);
            check(budget.used == 0 && ledger.remaining() == 48);
        }
        System.out.println("budget_cycles=10000 committed_frames=20000 actor_denials=10000 runtime_denials=10000 refund_failures=20000 final_refunds=10000 PASS");
    }
}
