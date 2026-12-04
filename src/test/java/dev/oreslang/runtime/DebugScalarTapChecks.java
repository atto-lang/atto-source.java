package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone host component checks; not guest execution or AOT evidence. */
public final class DebugScalarTapChecks {
    private static int checks;
    private static void equal(Object a, Object b) {
        if (!java.util.Objects.equals(a,b)) throw new AssertionError(a + " != " + b);
        checks++;
    }
    private static void rejects(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException e) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    private static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    public static void main(String[] args) throws Exception {
        var s = new DebugScalarRecord.Site("main.atto", 2, 3, "counter = counter + 1");
        var marker = new DebugScalarRecord.Site("main.atto", 3, 1, null);
        var tap = new DebugScalarTap(2);
        long[] counter = {0};
        equal(1L, tap.integer(s, ++counter[0]));
        equal(1L, counter[0]);
        equal(true, tap.bool(s, true));
        equal(42L, tap.integer(s, 42)); // full: drop record, preserve value
        equal("[main.atto:2:3] counter = counter + 1 = 1\n", text(tap.poll()));
        equal("[main.atto:2:3] counter = counter + 1 = true\n", text(tap.poll()));
        equal(null, tap.poll());
        tap.location(marker);
        equal("[main.atto:3:1]\n", text(tap.poll()));
        try { tap.integer(s, fail()); throw new AssertionError("missing failure"); }
        catch (IllegalStateException e) { equal("operand", e.getMessage()); }
        equal(null, tap.poll());
        tap.integer(s, 5);
        tap.revoke();
        equal(null, tap.poll());
        equal(9L, tap.integer(s, 9));
        equal(false, tap.bool(s, false));
        tap.location(marker);
        equal(null, tap.poll());
        tap.revoke();
        rejects(() -> new DebugScalarTap(0));
        rejects(() -> new DebugScalarTap(257));
        rejects(() -> new DebugScalarRecord.Site("../x.atto", 1, 1, "x"));
        rejects(() -> new DebugScalarRecord.Site("x.atto", 0, 1, "x"));
        rejects(() -> new DebugScalarRecord.Site("x.atto", 1, 1, "x".repeat(8193)));
        // Stress two producers against a revoking owner. Dropping under lock
        // contention is permitted, but no returned scalar may change.
        var concurrent = new DebugScalarTap(8);
        var start = new CountDownLatch(1);
        var problem = new AtomicReference<Throwable>();
        Runnable producer = () -> {
            try {
                start.await();
                for (long i = 0; i < 20000; i++) if (concurrent.integer(s, i) != i)
                    throw new AssertionError("scalar changed");
            } catch (Throwable t) { problem.compareAndSet(null, t); }
        };
        Thread a = new Thread(producer), b = new Thread(producer);
        a.setDaemon(true); b.setDaemon(true);
        a.start(); b.start(); start.countDown();
        concurrent.revoke();
        a.join(TimeUnit.SECONDS.toMillis(5)); b.join(TimeUnit.SECONDS.toMillis(5));
        equal(false, a.isAlive()); equal(false, b.isAlive());
        equal(null, problem.get()); equal(null, concurrent.poll());
        System.out.println("DebugScalarTap: " + checks + " checks passed (host only)");
    }
    private static long fail() { throw new IllegalStateException("operand"); }
}
