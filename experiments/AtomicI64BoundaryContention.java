// Host-only regression against the actual runtime primitive, no guest lowering claim.
import dev.oreslang.runtime.AtomicI64Cell;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicInteger;

public final class AtomicI64BoundaryContention {
    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
    private static void race(boolean add) throws Exception {
        final int capacity = 4096, workers = 8, attempts = 1024;
        final long start = add ? Long.MAX_VALUE - capacity : Long.MIN_VALUE + capacity;
        final long limit = add ? Long.MAX_VALUE : Long.MIN_VALUE;
        var cell = new AtomicI64Cell(start);
        var seen = new AtomicIntegerArray(capacity);
        var overflows = new AtomicInteger();
        var ready = new CountDownLatch(workers);
        var go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            java.util.List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i=0; i<workers; i++) {
                final int order = i % 5;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    for (int j=0; j<attempts; j++) {
                        try {
                            long old = add ? cell.fetch_add(1, order) : cell.fetch_sub(1, order);
                            long index = add ? Math.subtractExact(old, start) : Math.subtractExact(start, old);
                            require(index >= 0 && index < capacity, "invalid old value");
                            require(seen.incrementAndGet((int)index) == 1, "duplicate old value");
                        } catch (ArithmeticException overflow) {
                            // The observed limit is terminal for this monotonic workload.
                            require(cell.load() == limit, "overflow before boundary or wrapped publication");
                            overflows.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            require(ready.await(5, TimeUnit.SECONDS), "startup");
            go.countDown();
            for (var f : futures) f.get(20, TimeUnit.SECONDS);
            require(cell.load() == limit, "incorrect final boundary");
            require(overflows.get() == workers*attempts-capacity, "overflow count");
            for (int i=0; i<capacity; i++) require(seen.get(i) == 1, "missing old value");
            System.out.printf("PASS %s: %d unique successes, %d overflow failures%n", add ? "add" : "sub", capacity, overflows.get());
        } finally {
            go.countDown();
            pool.shutdownNow();
            require(pool.awaitTermination(5, TimeUnit.SECONDS), "workers did not terminate");
        }
    }
    private static void matrix() {
        String[] valid = {"10000","11000","10000","11000","11001"};
        int cases=0;
        for (int s=-1;s<=5;s++) for (int f=-1;f<=5;f++) {
            var cell = new AtomicI64Cell(42);
            boolean allowed = s>=0 && s<5 && f>=0 && f<5 && valid[s].charAt(f)=='1';
            try {
                var fail=cell.compare_exchange(41, 99, s, f);
                require(allowed && !fail.exchanged() && fail.observed()==42 && cell.load()==42, "invalid CAS failure receipt");
                var success=cell.compare_exchange(42, 7, s, f);
                require(success.exchanged() && success.observed()==42 && cell.load()==7, "invalid CAS success receipt");
            } catch (IllegalArgumentException e) {
                require(!allowed && cell.load()==42, "CAS admission or mutation");
            }
            cases++;
        }
        System.out.println("PASS CAS admission/observed value: "+cases+" order pairs");
    }
    public static void main(String[] args) throws Exception {
        matrix(); race(true); race(false);
    }
}
