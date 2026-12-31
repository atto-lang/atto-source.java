package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import static dev.oreslang.compiler.ActorExecutionEffectsMirV1.*;

public final class ActorExecutionLaneGateV1Check {
    private static void check(boolean v) { if (!v) throw new AssertionError(); }
    private static void await(CountDownLatch l) {
        try { l.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    public static void main(String[] args) throws InterruptedException {
        int admitted = 0;
        for (int i = 0; i < 1000; i++) {
            var g = new ActorExecutionLaneGateV1();
            var other = new ActorExecutionLaneGateV1();
            var t = g.begin(Lane.DATA);
            var foreign = other.begin(Lane.DATA);
            check(t != null && foreign != null && g.begin(Lane.DATA) == null);
            check(g.begin(Lane.CONTROL) == null && g.admit(foreign, Op.SEND) == null);
            var start = new CountDownLatch(1);
            var receipt = new ActorExecutionLaneGateV1.Effect[1];
            var fenced = new boolean[1];
            var a = new Thread(() -> { await(start); receipt[0] = g.admit(t, Op.SEND); });
            var b = new Thread(() -> { await(start); fenced[0] = g.fence(); });
            a.start(); b.start(); start.countDown(); a.join(); b.join();
            check(fenced[0] && g.admit(t, Op.SEND) == null && !g.retireLocalGate());
            if (receipt[0] != null) {
                admitted++;
                check(!g.end(t) && !g.settle(foreign,receipt[0]));
                check(g.settle(t,receipt[0]) && !g.settle(t,receipt[0]));
            }
            check(g.end(t) && !g.end(t) && g.begin(Lane.DATA) == null);
            var c = g.begin(Lane.CLEANUP);
            check(c != null && g.admit(c,Op.SPAWN) == null && g.admit(c,Op.FENCE_CHILD) == null);
            var release = g.admit(c,Op.RELEASE_LOAN);
            check(release != null && !g.end(c) && !g.retireLocalGate());
            check(g.settle(c,release) && g.end(c) && g.retireLocalGate());
            check(g.begin(Lane.DATA) == null && g.begin(Lane.CLEANUP) == null && !g.fence());
        }
        System.out.println("PASS gate races=1000 admitted_before_fence=" + admitted);
    }
}
