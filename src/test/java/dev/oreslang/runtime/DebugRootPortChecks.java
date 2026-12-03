package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone host tests; caller flags are simulated, not real isolate evidence. */
public final class DebugRootPortChecks {
    private static int checks;
    private static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
        checks++;
    }
    public static void main(String[] args) throws Exception {
        var value = new DebugScalarRecord.Site("main.atto", 2, 3, "x");
        var marker = new DebugScalarRecord.Site("main.atto", 3, 1, null);
        var denied = new DebugRootPort(false);
        eq(false, denied.enable(true, 2));
        eq(42L, denied.integer(true, value, 42));
        eq(true, denied.bool(true, value, true));
        denied.location(true, marker);
        eq(null, denied.poll(true));
        var root = new DebugRootPort(true);
        eq(42L, root.integer(true, value, 42));
        eq(null, root.poll(true));
        eq(false, root.enable(false, 2));
        eq(true, root.enable(true, 2));
        eq(false, root.enable(true, 2));
        eq(9L, root.integer(false, value, 9));
        eq(false, root.bool(false, value, false));
        root.location(false, marker);
        eq(null, root.poll(true));
        eq(42L, root.integer(true, value, 42));
        eq(null, root.poll(false));
        eq("[main.atto:2:3] x = 42\n", new String(root.poll(true), StandardCharsets.UTF_8));
        root.location(true, marker);
        var other = new DebugRootPort(true);
        eq(true, other.enable(true, 1));
        eq(null, other.poll(true));
        root.close();
        eq(null, root.poll(true));
        eq(false, root.enable(true, 2));
        eq(42L, root.integer(true, value, 42));
        eq(false, root.bool(true, value, false));
        root.location(true, marker);
        eq(null, root.poll(true));
        eq(7L, other.integer(true, value, 7));
        eq("[main.atto:2:3] x = 7\n", new String(other.poll(true), StandardCharsets.UTF_8));
        other.close();
        // Race close against host provisioning and repeated value admission.
        for (int i = 0; i < 50; i++) {
            var racing = new DebugRootPort(true);
            var start = new CountDownLatch(1);
            var problem = new AtomicReference<Throwable>();
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                    racing.enable(true, 1);
                    for (long n = 0; n < 100; n++) if (racing.integer(true, value, n) != n)
                        throw new AssertionError("changed scalar");
                } catch (Throwable t) { problem.set(t); }
            });
            worker.setDaemon(true);
            worker.start(); start.countDown(); racing.close(); worker.join(5000);
            eq(false, worker.isAlive()); eq(null, problem.get());
            eq(null, racing.poll(true)); eq(false, racing.enable(true, 1));
        }
        System.out.println("DebugRootPort: " + checks + " checks passed (host only)");
    }
}
