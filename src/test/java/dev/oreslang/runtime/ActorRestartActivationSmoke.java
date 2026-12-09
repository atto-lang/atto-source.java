package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Executes the candidate ledger directly; no JUnit or runtime dependencies. */
public final class ActorRestartActivationSmoke {
    private static int checks;
    private static void check(boolean b) {
        if (!b) throw new AssertionError("check " + checks);
        checks++;
    }
    public static void main(String[] args) throws InterruptedException {
        int cases = 0, quarantines = 0;
        for (int n = 1; n <= 8; n++) {
            for (int cut = 0; cut <= n; cut++) {
                for (int mask = 0; mask < (1 << cut); mask++) {
                    long[] old = new long[n]; Arrays.fill(old, 1);
                    var x = new ActorRestartActivation(7, old);
                    old[0] = Long.MAX_VALUE;
                    for (int i = 0; i < cut; i++) {
                        check(!x.stage(6, i, 2)); check(!x.stage(7, i, 1));
                        check(!x.stage(7, i + 1, 2)); check(x.stage(7, i, 2));
                    }
                    for (int i = cut - 1; i >= 0; i--) {
                        check(!x.initialized(6, i, 2)); check(!x.initialized(7, i, 1));
                        if ((mask & (1 << i)) != 0) {
                            check(x.initialized(7, i, 2)); check(!x.initialized(7, i, 2));
                        }
                    }
                    check(!x.initialized(7, -1, 2)); check(!x.initialized(7, cut, 2));
                    check(x.initializedCount() == Integer.bitCount(mask));
                    check(!x.commit(6));
                    for (int i = 0; i < n; i++) check(!x.visible(i, 2));
                    boolean complete = cut == n && mask == (1 << n) - 1;
                    if (complete) {
                        check(x.commit(7)); check(!x.abort(7));
                        for (int i = 0; i < n; i++) {
                            check(x.visible(i, 2)); check(!x.visible(i, 1));
                        }
                    } else {
                        check(!x.commit(7)); check(x.abort(7)); check(!x.commit(7));
                        for (int i = cut - 1; i >= 0; i--) {
                            check(!x.initialized(7, i, 2));
                            check(!x.retirementFailed(6, i, 2));
                            check(!x.retirementFailed(7, i - 1, 2));
                            check(!x.retirementFailed(7, i, 1));
                            check(x.retirementFailed(7, i, 2)); quarantines++;
                            check(x.phase() == ActorRestartActivation.Phase.QUARANTINED);
                            check(x.retained() == i + 1); check(!x.commit(7));
                            check(!x.retired(6, i, 2)); check(!x.retired(7, i, 1));
                            check(!x.retired(7, i - 1, 2)); check(x.retired(7, i, 2));
                            for (int j = 0; j < n; j++) check(!x.visible(j, 2));
                        }
                        check(x.phase() == ActorRestartActivation.Phase.ESCALATED);
                        check(x.retained() == 0); check(x.initializedCount() == 0);
                        check(!x.stage(7, 0, 3));
                    }
                    cases++;
                }
            }
        }
        for (int i = 0; i < 256; i++) {
            var x = new ActorRestartActivation(9, new long[]{1, 1});
            check(x.stage(9, 0, 2)); check(x.stage(9, 1, 2));
            check(x.initialized(9, 0, 2)); check(x.initialized(9, 1, 2));
            var gate = new CountDownLatch(1);
            var wins = new AtomicInteger();
            Thread a = new Thread(() -> { await(gate); if (x.commit(9)) wins.incrementAndGet(); });
            Thread b = new Thread(() -> { await(gate); if (x.abort(9)) wins.incrementAndGet(); });
            a.start(); b.start(); gate.countDown(); a.join(); b.join();
            check(wins.get() == 1); check(x.visible(0, 2) == x.visible(1, 2));
        }
        System.out.printf("PASS COHORT_ACTIVATION cases=%d checks=%d quarantines=%d commit_abort_races=256%n",
                cases, checks, quarantines);
    }
    private static void await(CountDownLatch gate) {
        try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
