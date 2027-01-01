package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The pools of {@code isolated} source actors: each actor has one of its own,
 * with one carrier that runs its turns and nothing else. Work of another actor
 * never reaches that carrier, and the actor never runs on a shared one.
 *
 * <p>A pool starts with its actor and ends with it. Every pool is an OS thread,
 * so the number of actors that may live at once is limited.</p>
 */
final class IsolatedActorPools {
    static final String LIMIT_PROPERTY = "ores.runtime.actor.isolated-actors";
    static final String LIMIT_VARIABLE = "ATTO_ISOLATED_ACTORS";
    static final int DEFAULT_LIMIT = 64, MAX_LIMIT = 1024;

    /**
     * An actor has at most one live turn queued. The rest is room for turns
     * that were cancelled after they were queued and now do nothing.
     */
    static final int QUEUE_CAPACITY = 64;

    private final int limit;
    private final int[] cpus;
    private final Function<String, ExecutorService> carriers;
    /** Open pools, and ended ones whose thread may still be leaving. */
    private final List<Pool> pools = new ArrayList<>();
    private int places;
    private int opened;
    private boolean closed;

    IsolatedActorPools(int limit, int[] cpus, Function<String, ExecutorService> carriers) {
        if (limit < 0 || limit > MAX_LIMIT)
            throw new IllegalArgumentException(LIMIT_VARIABLE + " must be in [0," + MAX_LIMIT + "]");
        this.limit = limit;
        this.cpus = cpus.clone();
        this.carriers = Objects.requireNonNull(carriers);
    }

    /** The property, which the launcher sets from its flag, wins over the variable. */
    static int configuredLimit(String property, String variable) {
        String raw = property != null ? property : variable;
        if (raw == null) return DEFAULT_LIMIT;
        if (raw.matches("0|[1-9][0-9]{0,3}")) {
            int value = Integer.parseInt(raw);
            if (value <= MAX_LIMIT) return value;
        }
        throw new IllegalArgumentException(LIMIT_VARIABLE + " must be an integer in [0," + MAX_LIMIT + "]");
    }

    /** Takes a place for one actor. No thread exists before {@link Pool#start()}. */
    synchronized Pool open(String actorType) {
        if (closed) throw new IllegalStateException("actor runtime is closed");
        if (places >= limit)
            throw new IllegalStateException("E_SPAWN_QUOTA: isolated actor limit, see --isolated-actors");
        pools.removeIf(pool -> pool.ended && pool.carrier.isTerminated());
        int cpu = cpus.length == 0 ? -1 : cpus[Math.floorMod(opened, cpus.length)];
        Pool pool = new Pool(carriers.apply("own:" + actorType + "-"), cpu);
        opened++;
        places++;
        pools.add(pool);
        return pool;
    }

    synchronized int startedCarriers() {
        int started = 0;
        for (Pool pool : pools) if (pool.hasCarrier()) started++;
        return started;
    }

    /**
     * Stops the pools of actors that are still there. A pool whose actor has
     * retired is already ending by itself and may be running its last entries.
     */
    void shutdownNow() {
        List<Pool> open = new ArrayList<>();
        synchronized (this) {
            closed = true;
            for (Pool pool : pools) if (!pool.ended) open.add(pool);
        }
        for (Pool pool : open) {
            pool.carrier.shutdownNow();
            pool.shutDown.countDown();
        }
    }

    /** After {@link #shutdownNow()}: true once every thread has ended. */
    boolean awaitTermination(long deadlineNanos) throws InterruptedException {
        List<Pool> all;
        synchronized (this) { all = List.copyOf(pools); }
        for (Pool pool : all) {
            // A retired actor's pool shuts down from its own queue. Until then it
            // would report at once that it has not terminated.
            if (!pool.shutDown.await(Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)
                    || !pool.carrier.awaitTermination(
                            Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                return false;
            }
        }
        return true;
    }

    /** The pool of one actor. */
    final class Pool {
        private final ExecutorService carrier;
        private final int cpu;
        private final CountDownLatch shutDown = new CountDownLatch(1);
        private boolean placeHeld = true;
        private boolean ended;

        private Pool(ExecutorService carrier, int cpu) {
            this.carrier = carrier;
            this.cpu = cpu;
        }

        ExecutorService carrier() { return carrier; }

        /** The CPU this pool is bound to, or -1. */
        int cpu() { return cpu; }

        /** Called before the actor is published, so a failed start rejects the spawn. */
        void start() {
            if (carrier instanceof NativeCarrierExecutor pthread) pthread.ensureStarted();
            else if (carrier instanceof ThreadPoolExecutor pool) ActorRuntime.startUnlanedJvmCarrier(pool);
        }

        private boolean hasCarrier() {
            if (carrier.isTerminated()) return false;
            if (carrier instanceof NativeCarrierExecutor pthread) return pthread.isStarted();
            return carrier instanceof ThreadPoolExecutor pool && pool.getPoolSize() > 0;
        }

        /** Another isolated actor may be spawned. The thread can still be on its way out. */
        void releasePlace() {
            synchronized (IsolatedActorPools.this) {
                if (!placeHeld) return;
                placeHeld = false;
                places--;
            }
        }

        /** The actor has retired, or was never published. Often called on this very carrier. */
        void end() {
            releasePlace();
            synchronized (IsolatedActorPools.this) {
                if (ended) return;
                ended = true;
            }
            if (!(carrier instanceof NativeCarrierExecutor pthread)) {
                // Runs what is queued, then ends the thread.
                carrier.shutdown();
                shutDown.countDown();
                return;
            }
            if (pthread.isStarted()) {
                try {
                    // Entries queued before this one are cancelled turns. They run, and do nothing.
                    pthread.execute(() -> shutDown(pthread));
                    return;
                } catch (RejectedExecutionException fullOrClosed) {
                    // Shut it down from here. Doing that twice is harmless.
                }
            }
            shutDown(pthread);
        }

        private void shutDown(NativeCarrierExecutor pthread) {
            try {
                if (pthread.isCurrentCarrierThread()) pthread.requestShutdownFromCarrier();
                else pthread.shutdownNow();
            } finally {
                shutDown.countDown();
            }
        }
    }
}
