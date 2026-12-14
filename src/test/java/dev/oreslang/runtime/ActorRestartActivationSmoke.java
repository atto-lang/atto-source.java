package dev.oreslang.runtime;

/** Executes the candidate ledger directly; no JUnit or runtime dependencies. */
public final class ActorRestartActivationSmoke {
    private static void check(boolean b) { if (!b) throw new AssertionError(); }
    public static void main(String[] args) throws InterruptedException {
        int traces = 0, checks = 0;
        for (int n = 1; n <= 8; n++) {
            for (int cut = 0; cut <= n; cut++) {
                long[] old = new long[n]; java.util.Arrays.fill(old, 1);
                var x = new ActorRestartActivation(7, old);
                old[0] = Long.MAX_VALUE;
                for (int i = 0; i < cut; i++) {
                    check(!x.stage(6, i, 2)); check(!x.stage(7, i, 1));
                    check(!x.stage(7, i + 1, 2)); check(x.stage(7, i, 2));
                    checks += 4;
                    for (int j = 0; j < n; j++) { check(!x.visible(j, 2)); checks++; }
                }
                check(!x.commit(6)); checks++;
                if (cut < n) { check(!x.commit(7)); checks++; }
                check(x.abort(7)); check(!x.commit(7)); checks += 2;
                for (int i = cut - 1; i >= 0; i--) {
                    check(!x.retired(6, i, 2)); check(!x.retired(7, i, 1));
                    check(!x.retired(7, i - 1, 2)); check(x.retired(7, i, 2));
                    checks += 4;
                    for (int j = 0; j < n; j++) { check(!x.visible(j, 2)); checks++; }
                }
                check(x.phase() == ActorRestartActivation.Phase.ESCALATED);
                check(x.retained() == 0); check(!x.stage(7, 0, 3)); checks += 3;
                traces++;
            }
            long[] old = new long[n]; java.util.Arrays.fill(old, 1);
            var x = new ActorRestartActivation(7, old);
            for (int i = 0; i < n; i++) { check(x.stage(7, i, 2)); checks++; }
            check(x.commit(7)); check(!x.abort(7)); checks += 2;
            for (int i = 0; i < n; i++) { check(x.visible(i, 2)); check(!x.visible(i, 1)); checks += 2; }
            traces++;
        }
        for (int i = 0; i < 256; i++) {
            var x = new ActorRestartActivation(9, new long[]{1, 1});
            check(x.stage(9, 0, 2)); check(x.stage(9, 1, 2));
            var gate = new java.util.concurrent.CountDownLatch(1);
            var wins = new java.util.concurrent.atomic.AtomicInteger();
            Thread a = new Thread(() -> { await(gate); if (x.commit(9)) wins.incrementAndGet(); });
            Thread b = new Thread(() -> { await(gate); if (x.abort(9)) wins.incrementAndGet(); });
            a.start(); b.start(); gate.countDown(); a.join(); b.join();
            check(wins.get() == 1);
            check(x.visible(0, 2) == x.visible(1, 2)); checks += 4;
        }
        System.out.println("HOST_ONLY traces=" + traces + " checks=" + checks + " commit_abort_races=256");
    }
    private static void await(java.util.concurrent.CountDownLatch gate) {
        try { gate.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
    }
}
