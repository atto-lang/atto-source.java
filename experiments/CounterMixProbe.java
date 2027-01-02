import dev.oreslang.runtime.ShardedCounter;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

// Host-only comparison. Compile alongside LeftRightProbe with target/classes
// on the classpath. Every worker performs the same number of mixed operations.
public final class CounterMixProbe {
    private static final int OPS = 200_000;
    private interface Counter {
        void add();
        long value(int reader);
    }

    private static Counter counter(int kind, int workers) {
        return switch (kind) {
            case 0 -> new Counter() {
                final AtomicLong n = new AtomicLong();
                public void add() { n.incrementAndGet(); }
                public long value(int reader) { return n.get(); }
            };
            case 1 -> new Counter() {
                long n;
                public synchronized void add() { n++; }
                public synchronized long value(int reader) { return n; }
            };
            case 2 -> new Counter() {
                final LeftRightProbe.Store store = new LeftRightProbe.Store(workers, 0);
                long n;
                // Serialize the read-modify-publish operation for multiple writers.
                public synchronized void add() {
                    if (!store.tryPublish(++n)) throw new AssertionError("publish");
                }
                public long value(int reader) {
                    try (var guard = store.tryRead(reader)) { return guard.read().version(); }
                }
            };
            case 3 -> new Counter() {
                final ShardedCounter n = new ShardedCounter(false, workers);
                public void add() { n.addLong(1); }
                public long value(int reader) { return n.longValue(); }
            };
            default -> throw new IllegalArgumentException();
        };
    }

    private static double run(int kind, int workers, int reads) throws Exception {
        Counter counter = counter(kind, workers);
        long expected = (long) workers * OPS / 100 * (100 - reads);
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        var results = new java.util.ArrayList<Future<Long>>();
        try (var pool = Executors.newFixedThreadPool(workers)) {
            for (int worker = 0; worker < workers; worker++) {
                int id = worker;
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    long sum = 0;
                    for (int i = 0; i < OPS; i++) {
                        // A full permutation every 100 operations, staggered across workers.
                        if ((i * 37 + id * 13) % 100 < reads) sum += counter.value(id);
                        else counter.add();
                    }
                    return sum;
                }));
            }
            ready.await();
            long begin = System.nanoTime();
            start.countDown();
            for (var result : results) {
                long sum = result.get(30, TimeUnit.SECONDS);
                if (sum < 0 || sum > expected * OPS) throw new AssertionError("read range");
            }
            long nanos = System.nanoTime() - begin;
            if (counter.value(0) != expected) throw new AssertionError("final count");
            return workers * OPS * 1000.0 / nanos;
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("workers reads% atomic mutex left-right sharded (median Mops/s)");
        for (int workers : new int[]{1, 4, 8}) {
            for (int reads : new int[]{0, 1, 50, 99}) {
                double[][] samples = new double[4][5];
                for (int trial = -1; trial < 5; trial++) {
                    for (int i = 0; i < 4; i++) {
                        int kind = (i + trial + 1) % 4;
                        double rate = run(kind, workers, reads);
                        if (trial >= 0) samples[kind][trial] = rate;
                    }
                }
                System.out.printf("%d %d", workers, reads);
                for (double[] rates : samples) {
                    Arrays.sort(rates);
                    System.out.printf(" %.2f", rates[2]);
                }
                System.out.println();
            }
        }
    }
}
