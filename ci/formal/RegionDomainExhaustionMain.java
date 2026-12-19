package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentSkipListSet;

/** Isolated process boundary check of the actual region issuer. */
public final class RegionDomainExhaustionMain {
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
    public static void main(String[] args) throws Exception {
        var field = ReusableLongStateRegion.class.getDeclaredField("NEXT_DOMAIN");
        field.setAccessible(true);
        var next = (AtomicInteger) field.get(null);
        int limit = 0x7F_FFFF;
        next.set(limit - 63); // Isolated host process; never reset a live issuer.
        var domains = new ConcurrentSkipListSet<Integer>();
        var denied = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var futures = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < 128; j++) {
                        ReusableLongStateRegion region;
                        try { region = new ReusableLongStateRegion(1); }
                        catch (IllegalStateException expected) { denied.incrementAndGet(); continue; }
                        try (region) {
                            long h = region.insert(42);
                            check(region.read(h) == 42, "live region");
                            int d = (int) (h >>> 40);
                            check(d >= limit - 63 && d <= limit && domains.add(d), "unique domain");
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        }
        check(domains.size() == 64 && denied.get() == 960, "exact boundary allocation");
        check(next.get() == limit + 1, "issuer must remain at terminal sentinel");
        for (int i = 0; i < 100000; i++) {
            try { new ReusableLongStateRegion(1); throw new AssertionError("exhausted issuer admitted"); }
            catch (IllegalStateException expected) { }
        }
        check(next.get() == limit + 1, "exhaustion not sticky");
        System.out.println("REGION_DOMAIN_EXHAUSTION_PASS issued=64 denied=100960");
    }
}
