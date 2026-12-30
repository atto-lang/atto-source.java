import dev.oreslang.runtime.OresAsyncTrace;
import java.util.HashSet;
import java.util.concurrent.*;

public final class AsyncTraceConcurrentAudit {
    private static final int WORKERS = 8;
    private static final int CAP = 32;
    private static void require(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static OresAsyncTrace.Trace trace(int id) {
        return OresAsyncTrace.root(new OresAsyncTrace.Frame("task-" + id,
                new OresAsyncTrace.SourceSite("audit.atto", id + 1, 1, "audit")));
    }
    private static void parallel(ExecutorService pool, Runnable[] jobs) throws Exception {
        require(jobs.length == WORKERS, "worker count");
        var ready = new CountDownLatch(WORKERS);
        var start = new CountDownLatch(1);
        var futures = new Future<?>[WORKERS];
        try {
            for (int i = 0; i < WORKERS; i++) {
                Runnable job = jobs[i];
                futures[i] = pool.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(5, TimeUnit.SECONDS))
                            throw new AssertionError("start timeout");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ex);
                    }
                    job.run();
                });
            }
            require(ready.await(5, TimeUnit.SECONDS), "workers ready");
        } finally {
            start.countDown();
        }
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
    }
    private static void verify(Throwable failure, int expectedRetained, long expectedElided) {
        int markers = 0;
        long elided = 0;
        var unique = new HashSet<String>();
        int retained = 0;
        for (Throwable item : failure.getSuppressed()) {
            if (item instanceof OresAsyncTrace.LogicalAsyncStackTrace trace) {
                retained++;
                require(unique.add(trace.logicalTrace()), "duplicate causal snapshot");
            } else if (item instanceof OresAsyncTrace.LogicalAsyncTraceElision marker) {
                markers++;
                elided += marker.elidedTraces();
            } else {
                throw new AssertionError("unexpected suppressed diagnostic");
            }
        }
        require(retained == expectedRetained, "retained count: " + retained);
        require(markers == (expectedElided == 0 ? 0 : 1), "marker count: " + markers);
        require(elided == expectedElided, "elision count: " + elided);
    }
    public static void main(String[] args) throws Exception {
        var pool = Executors.newFixedThreadPool(WORKERS);
        try {
            for (int round = 0; round < 128; round++) {
                var failure = new IllegalStateException("shared");
                var admitted = new OresAsyncTrace.Trace[WORKERS];
                var jobs = new Runnable[WORKERS];
                for (int i = 0; i < WORKERS; i++) admitted[i] = trace(i);
                // Every worker observes every identical, safely published trace.
                // Trace mutation is intentionally absent; attachment is concurrent.
                for (int i = 0; i < WORKERS; i++) jobs[i] = () -> {
                    for (var t : admitted)
                        require(OresAsyncTrace.attach(failure, t) == failure, "failure identity");
                };
                parallel(pool, jobs);
                verify(failure, WORKERS, 0);
                // Distinct identities race for the remaining 24 of 32 slots.
                for (int i = 0; i < WORKERS; i++) {
                    final int first = WORKERS + i * 7;
                    jobs[i] = () -> {
                        for (int j = 0; j < 7; j++)
                            require(OresAsyncTrace.attach(failure, trace(first + j)) == failure,
                                    "failure identity");
                    };
                }
                parallel(pool, jobs);
                verify(failure, CAP, 64 - CAP);
                // Already admitted identities remain deduplicated even at capacity.
                for (int i = 0; i < WORKERS; i++) jobs[i] = () -> {
                    for (var t : admitted) OresAsyncTrace.attach(failure, t);
                };
                parallel(pool, jobs);
                verify(failure, CAP, 64 - CAP);
            }
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "worker shutdown");
        }
        System.out.println("ATTO_ASYNC_TRACE_CONCURRENT_PASS rounds=128 workers=8 distinct=64 cap=32");
    }
}
