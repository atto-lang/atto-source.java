package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual ledger tests; no actor registry or scheduler is simulated as qualified. */
public final class RestartBoundMemberSmoke {
    private static int checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError("check " + checks);
        checks++;
    }
    public static void main(String[] args) throws InterruptedException {
        int cases = 0;
        for (int n = 1; n <= 8; n++) {
            for (int mask = 0; mask < (1 << n); mask++) {
                long[] old = new long[n]; Arrays.fill(old, 1);
                var ledger = new ActorRestartActivation(7, old);
                var owner = new Object();
                var foreign = new Object();
                var members = new ActorRestartActivation.Member[n];
                for (int i = 0; i < n; i++) {
                    check(ledger.stageMember(owner, 6, i, i + 2) == null);
                    check(ledger.stageMember(owner, 7, i + 1, i + 2) == null);
                    if (i > 0) check(ledger.stageMember(foreign, 7, i, i + 2) == null);
                    members[i] = ledger.stageMember(owner, 7, i, i + 2);
                    check(members[i] != null);
                    check(!members[i].visible());
                    check(!ledger.stage(7, i + 1, i + 3));
                    check(ledger.stageMember(owner, 7, i, i + 2) == null);
                }
                for (int i = n - 1; i >= 0; i--) {
                    if ((mask & (1 << i)) != 0) {
                        check(members[i].initialized());
                        check(!members[i].initialized());
                    }
                    for (var member : members) check(!member.visible());
                }
                boolean all = mask == (1 << n) - 1;
                check(ledger.commit(7) == all);
                for (var member : members) check(member.visible() == all);
                if (!all) {
                    members[n - 1].abort();
                    check(!ledger.commit(7));
                    for (int i = n - 1; i >= 0; i--) {
                        check(!members[i].initialized());
                        check(ledger.retired(7, i, i + 2));
                        check(!members[i].visible());
                    }
                    check(ledger.retained() == 0);
                }
                cases++;
            }
        }
        var mixed = new ActorRestartActivation(1, new long[]{1, 1});
        check(mixed.stage(1, 0, 2));
        check(mixed.stageMember(new Object(), 1, 1, 3) == null);
        for (int i = 0; i < 256; i++) {
            var x = new ActorRestartActivation(9, new long[]{1, 1});
            var owner = new Object();
            var first = x.stageMember(owner, 9, 0, 2);
            var second = x.stageMember(owner, 9, 1, 3);
            check(first.initialized()); check(second.initialized());
            var gate = new CountDownLatch(1);
            var wins = new AtomicInteger();
            Thread a = new Thread(() -> { await(gate); if (x.commit(9)) wins.incrementAndGet(); });
            Thread b = new Thread(() -> { await(gate); if (x.abort(9)) wins.incrementAndGet(); });
            a.start(); b.start(); gate.countDown(); a.join(); b.join();
            check(wins.get() == 1); check(first.visible() == second.visible());
        }
        System.out.printf("PASS BOUND_COHORT cases=%d checks=%d commit_abort_races=256%n", cases, checks);
    }
    private static void await(CountDownLatch gate) {
        try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
