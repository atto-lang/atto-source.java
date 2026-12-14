package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/** Direct ledger tests, not an ActorRuntime qualification. */
public final class RestartTerminationFenceSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    private static ActorRestartActivation.Member[] members(ActorRestartActivation ledger, int n) {
        var owner = new Object();
        var members = new ActorRestartActivation.Member[n];
        for (int i = 0; i < n; i++) {
            members[i] = ledger.stageMember(owner, 7, i, i + 2);
            check(members[i] != null);
            check(members[i].initialized());
        }
        return members;
    }
    public static void main(String[] args) throws InterruptedException {
        int cases = 0;
        for (int n = 1; n <= 8; n++) {
            long[] old = new long[n]; Arrays.fill(old, 1);
            for (int mask = 0; mask < (1 << n); mask++) {
                for (boolean terminate : new boolean[]{false, true}) {
                    var ledger = new ActorRestartActivation(7, old);
                    var members = members(ledger, n);
                    for (int i = 0; i < n; i++) {
                        if ((mask & (1 << i)) != 0) {
                            check(members[i].beginForceFence());
                            check(!members[i].beginForceFence());
                        }
                    }
                    if (mask != 0) check(!ledger.commit(7));
                    if (terminate) check(members[n - 1].fenceTermination());
                    for (int i = n - 1; i >= 0; i--) {
                        members[i].endForceFence();
                        members[i].endForceFence();
                    }
                    check(ledger.commit(7) == !terminate);
                    for (var member : members) check(member.visible() == !terminate);
                    if (terminate) {
                        check(ledger.retained() == n);
                        for (int i = n - 1; i >= 0; i--)
                            check(ledger.retired(7, i, i + 2));
                        check(ledger.retained() == 0);
                    } else {
                        check(!members[0].fenceTermination());
                        check(members[0].visible());
                    }
                    cases++;
                }
            }
        }
        for (int i = 0; i < 512; i++) {
            var ledger = new ActorRestartActivation(7, new long[]{1, 1});
            var members = members(ledger, 2);
            var gate = new CountDownLatch(1);
            var committed = new AtomicBoolean();
            var fenced = new AtomicBoolean();
            Thread a = new Thread(() -> { await(gate); committed.set(ledger.commit(7)); });
            Thread b = new Thread(() -> { await(gate); fenced.set(members[1].fenceTermination()); });
            a.start(); b.start(); gate.countDown(); a.join(); b.join();
            check(committed.get() != fenced.get());
            check(members[0].visible() == committed.get());
            check(members[1].visible() == committed.get());
        }
        System.out.printf("PASS TERMINATION_FENCE cases=%d checks=%d commit_termination_races=512%n", cases, checks);
    }
    private static void await(CountDownLatch gate) {
        try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
