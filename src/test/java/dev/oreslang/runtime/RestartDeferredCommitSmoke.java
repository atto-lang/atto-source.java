package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual ledger tests; runtime scheduling and physical release are not modeled as qualified. */
public final class RestartDeferredCommitSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    private static ActorRestartActivation.Member[] stage(ActorRestartActivation ledger, int n) {
        var owner = new Object();
        var members = new ActorRestartActivation.Member[n];
        for (int i = 0; i < n; i++) {
            members[i] = ledger.stageMember(owner, 7, i, i + 2);
            check(members[i] != null);
            check(members[i].initialized());
        }
        return members;
    }
    private static void settle(ActorRestartActivation ledger, AtomicInteger result, boolean ok) {
        if (Thread.holdsLock(ledger) || !result.compareAndSet(0, ok ? 1 : -1))
            throw new AssertionError("invalid notification");
    }
    public static void main(String[] args) throws InterruptedException {
        int cases = 0;
        for (int n = 1; n <= 8; n++) {
            long[] old = new long[n]; Arrays.fill(old, 1);
            for (int mask = 0; mask < (1 << n); mask++) {
                for (boolean abort : new boolean[]{false, true}) {
                    var ledger = new ActorRestartActivation(7, old);
                    var members = stage(ledger, n);
                    var result = new AtomicInteger();
                    for (int i = 0; i < n; i++)
                        if ((mask & (1 << i)) != 0) check(members[i].beginForceFence());
                    check(!ledger.requestCommit(6, ok -> settle(ledger, result, ok)));
                    check(ledger.requestCommit(7, ok -> settle(ledger, result, ok)));
                    check(!ledger.requestCommit(7, ok -> settle(ledger, result, ok)));
                    check(!ledger.commit(7));
                    check(result.get() == (mask == 0 ? 1 : 0));
                    if (abort) check(members[0].fenceTermination() == (mask != 0));
                    int remaining = Integer.bitCount(mask);
                    for (int i = n - 1; i >= 0; i--) {
                        members[i].endForceFence();
                        members[i].endForceFence();
                        if ((mask & (1 << i)) != 0) remaining--;
                        if (mask != 0 && !abort && remaining > 0) check(result.get() == 0);
                    }
                    int expected = abort && mask != 0 ? -1 : 1;
                    check(result.get() == expected);
                    for (var member : members) check(member.visible() == (expected == 1));
                    if (expected == -1) check(ledger.retained() == n);
                    cases++;
                }
            }
        }
        for (int i = 0; i < 512; i++) {
            var ledger = new ActorRestartActivation(7, new long[]{1, 1});
            var members = stage(ledger, 2);
            var result = new AtomicInteger();
            check(members[1].beginForceFence());
            check(ledger.requestCommit(7, ok -> settle(ledger, result, ok)));
            var gate = new CountDownLatch(1);
            Thread a = new Thread(() -> { await(gate); members[1].endForceFence(); });
            Thread b = new Thread(() -> { await(gate); members[0].fenceTermination(); });
            a.start(); b.start(); gate.countDown(); a.join(); b.join();
            check(result.get() != 0);
            check(members[0].visible() == (result.get() == 1));
            check(members[1].visible() == (result.get() == 1));
        }
        var incomplete = new ActorRestartActivation(7, new long[]{1, 1});
        check(!incomplete.requestCommit(7, ok -> { throw new AssertionError(); }));
        System.out.printf("PASS DEFERRED_COMMIT cases=%d checks=%d release_abort_races=512%n", cases, checks);
    }
    private static void await(CountDownLatch gate) {
        try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
