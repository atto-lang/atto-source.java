package dev.oreslang.runtime;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/** Host-side storage and nonblocking admission checks, not a guest heap proof. */
public final class DebugScalarStorageChecks {
    private static int checks;
    private static void eq(Object a, Object b) {
        if (!Objects.equals(a,b)) throw new AssertionError(a + " != " + b);
        checks++;
    }
    private static Object field(DebugScalarTap tap, String name) throws Exception {
        Field f = DebugScalarTap.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(tap);
    }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    public static void main(String[] args) throws Exception {
        var tap = new DebugScalarTap(2);
        var site = new DebugScalarRecord.Site("main.atto", 1, 1, "42");
        var marker = new DebugScalarRecord.Site("main.atto", 1, 2, null);
        long[] values = (long[]) field(tap, "values");
        byte[] kinds = (byte[]) field(tap, "kinds");
        var sites = (DebugScalarRecord.Site[]) field(tap, "sites");
        eq(2, values.length); eq(2, kinds.length); eq(2, sites.length);
        eq(Long.MIN_VALUE, tap.integer(site, Long.MIN_VALUE));
        eq(Long.MIN_VALUE, values[0]); eq(true, sites[0] == site);
        eq(true, tap.bool(site, true));
        eq(1L, values[1]);
        eq(Long.MAX_VALUE, tap.integer(site, Long.MAX_VALUE));
        eq(Long.MIN_VALUE, values[0]);
        eq("[main.atto:1:1] 42 = -9223372036854775808\n", text(tap.poll()));
        eq(0L, values[0]); eq((byte)0, kinds[0]); eq(null, sites[0]);
        tap.location(marker); // wrap into the cleared slot
        eq("[main.atto:1:1] 42 = true\n", text(tap.poll()));
        eq("[main.atto:1:2]\n", text(tap.poll()));
        eq(null, tap.poll());
        // Deliberately hold the producer lock from a different thread.
        var lock = (ReentrantLock) field(tap, "lock");
        var problem = new AtomicReference<Throwable>();
        var result = new AtomicReference<Long>();
        Thread worker = new Thread(() -> {
            try { result.set(tap.integer(site, 42)); }
            catch (Throwable failure) { problem.set(failure); }
        });
        worker.setDaemon(true);
        lock.lock();
        try { worker.start(); worker.join(2000); eq(false, worker.isAlive()); }
        finally { lock.unlock(); }
        eq(null, problem.get()); eq(42L, result.get()); eq(null, tap.poll());
        tap.integer(site, Long.MAX_VALUE); tap.bool(site, true);
        tap.revoke();
        for (int i = 0; i < 2; i++) {
            eq(0L, values[i]); eq((byte)0, kinds[i]); eq(null, sites[i]);
        }
        eq(7L, tap.integer(site, 7)); eq(null, tap.poll());
        eq(true, values == field(tap, "values"));
        eq(true, kinds == field(tap, "kinds"));
        eq(true, sites == field(tap, "sites"));
        System.out.println("DebugScalarStorage: " + checks + " checks passed (host only)");
    }
}
