package dev.oreslang.runtime;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class SupervisorControlIdentityV1Standalone {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("CONTROL identity invariant violated");
    }

    private static void denied(AtomicLong next) {
        long before = next.get();
        try {
            SupervisorControlIdentityV1.reserve(next);
            throw new AssertionError("exhausted identity admitted");
        } catch (IllegalStateException expected) {
            check(next.get() == before);
        }
    }

    public static void main(String[] args) throws Exception {
        var start = new AtomicLong(2L);
        check(SupervisorControlIdentityV1.reserve(start) == 2L);
        check(start.get() == 3L);
        for (long bad : new long[] {Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE}) {
            var counter = new AtomicLong(bad);
            for (int i = 0; i < 100; i++) denied(counter);
        }
        final int rounds = 32, workers = 8, attempts = 128, available = 127;
        var pool = Executors.newFixedThreadPool(workers);
        try {
            for (int round = 0; round < rounds; round++) {
                var counter = new AtomicLong(Long.MAX_VALUE - available);
                Set<Long> issued = ConcurrentHashMap.newKeySet();
                var rejects = new AtomicInteger();
                var gate = new CountDownLatch(1);
                var jobs = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int w = 0; w < workers; w++) jobs.add(pool.submit(() -> {
                    gate.await();
                    for (int i = 0; i < attempts; i++) {
                        try {
                            long id = SupervisorControlIdentityV1.reserve(counter);
                            check(id >= Long.MAX_VALUE - available && id < Long.MAX_VALUE);
                            check(issued.add(id));
                        } catch (IllegalStateException expected) {
                            rejects.incrementAndGet();
                        }
                    }
                    return null;
                }));
                gate.countDown();
                for (var job : jobs) job.get(10, TimeUnit.SECONDS);
                check(issued.size() == available);
                check(rejects.get() == workers * attempts - available);
                check(counter.get() == Long.MAX_VALUE);
                for (int i = 0; i < available; i++) check(issued.contains(Long.MAX_VALUE - available + i));
                denied(counter);
            }
        } finally {
            pool.shutdownNow();
            check(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        System.out.println("PASS CONTROL_IDENTITY rounds=32 attempts=32768 admitted=4064 rejected=28704 invalid=500 post_exhaustion=32");
    }
}
