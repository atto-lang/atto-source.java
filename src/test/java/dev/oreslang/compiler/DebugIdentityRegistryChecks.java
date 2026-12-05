package dev.oreslang.compiler;

import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Host registry tests. Forced weak-reference clearing avoids GC timing assumptions. */
public final class DebugIdentityRegistryChecks {
    private static int checks;
    private static void yes(boolean condition) {
        if (!condition) throw new AssertionError("registry check " + checks);
        ++checks;
    }
    private static void rejected(Runnable action) {
        try { action.run(); throw new AssertionError("expected rejection"); }
        catch (IllegalArgumentException expected) { ++checks; }
    }
    private static final class Key {
        @Override public boolean equals(Object other) { throw new AssertionError("user equals called"); }
        @Override public int hashCode() { throw new AssertionError("user hashCode called"); }
    }
    public static void main(String[] args) throws Exception {
        rejected(() -> new DebugIdentityRegistry<>(0));
        rejected(() -> new DebugIdentityRegistry<>(4097));
        var registry = new DebugIdentityRegistry<Object, String>(2);
        Object a = new Key(), b = new Key(), c = new Key();
        registry.putNew(a, "a"); registry.putNew(b, "b");
        yes("a".equals(registry.lookup(a))); yes("b".equals(registry.lookup(b)));
        yes(registry.lookup(c) == null);
        rejected(() -> registry.putNew(a, "new"));
        rejected(() -> registry.putNew(c, "c"));
        yes("a".equals(registry.lookup(a)));
        Field field = DebugIdentityRegistry.class.getDeclaredField("values");
        field.setAccessible(true);
        Map<?,?> entries = (Map<?,?>) field.get(registry);
        // Simulate the JVM clearing/enqueuing precisely one weak reference.
        for (Object key : entries.keySet()) {
            Reference<?> ref = (Reference<?>) key;
            if (ref.get() == a) { ref.clear(); yes(ref.enqueue()); }
        }
        yes(registry.lookup(a) == null); yes("b".equals(registry.lookup(b)));
        registry.putNew(c, "c"); yes("c".equals(registry.lookup(c)));
        for (int trial = 0; trial < 100; ++trial) {
            var race = new DebugIdentityRegistry<Object, Integer>(1);
            Object same = new Key();
            var start = new CountDownLatch(1);
            var accepted = new AtomicInteger();
            var problem = new AtomicReference<Throwable>();
            Thread[] workers = new Thread[4];
            for (int i = 0; i < workers.length; ++i) {
                final int n = i;
                workers[i] = new Thread(() -> {
                    try { start.await(); race.putNew(same, n); accepted.incrementAndGet(); }
                    catch (IllegalArgumentException expected) { }
                    catch (Throwable t) { problem.set(t); }
                });
                workers[i].setDaemon(true); workers[i].start();
            }
            start.countDown();
            for (Thread worker : workers) { worker.join(5000); yes(!worker.isAlive()); }
            yes(problem.get() == null); yes(accepted.get() == 1);
            Integer result = race.lookup(same); yes(result != null && result >= 0 && result < 4);
            yes(race.lookup(new Key()) == null);
        }
        System.out.println("DebugIdentityRegistry: " + checks + " checks passed (host only)");
    }
}
