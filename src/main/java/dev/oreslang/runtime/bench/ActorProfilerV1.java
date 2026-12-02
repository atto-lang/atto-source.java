package dev.oreslang.runtime.bench;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Built-in benchmarking and profiling v1: allocation budgets, mailbox
 * latency and per-actor cost.
 *
 * <ul>
 *   <li>{@link #allocatedBytes(Runnable)} and {@link #withinBudget}: measure
 *       the bytes a block allocates on the current thread using the JDK's
 *       per-thread allocation counter. When the JVM lacks it, the result is
 *       {@code UNSUPPORTED} rather than a fake pass.</li>
 *   <li>{@link CostLedger}: per-actor turns, CPU nanoseconds, allocated bytes
 *       and mailbox latency (enqueue to turn start). It is driven by
 *       scheduler hooks ({@code enqueued}, {@code turn}), and its report
 *       ranks actors by cost.</li>
 *   <li>{@link #bench}: warmup plus measured iterations into a
 *       {@link LatencyHistogramV1}. Warmup is never reported.</li>
 * </ul>
 */
public final class ActorProfilerV1 {
    private ActorProfilerV1() { }

    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final Method CURRENT_ALLOCATED = currentAllocatedMethod();

    private static Method currentAllocatedMethod() {
        try {
            Class<?> sun = Class.forName("com.sun.management.ThreadMXBean");
            if (!sun.isInstance(THREADS)) return null;
            Method m = sun.getMethod("getCurrentThreadAllocatedBytes");
            Method enabled = sun.getMethod("isThreadAllocatedMemoryEnabled");
            if (!(Boolean) enabled.invoke(THREADS)) return null;
            return m;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    public static boolean allocationTrackingSupported() {
        return CURRENT_ALLOCATED != null;
    }

    static long currentThreadAllocatedBytes() {
        if (CURRENT_ALLOCATED == null) return -1;
        try {
            return (Long) CURRENT_ALLOCATED.invoke(THREADS);
        } catch (ReflectiveOperationException e) {
            return -1;
        }
    }

    static long currentThreadCpuNanos() {
        return THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
    }

    /** Bytes allocated by {@code block} on this thread, or -1 if unsupported. */
    public static long allocatedBytes(Runnable block) {
        long before = currentThreadAllocatedBytes();
        block.run();
        long after = currentThreadAllocatedBytes();
        return before < 0 || after < 0 ? -1 : after - before;
    }

    public enum BudgetVerdict { WITHIN, EXCEEDED, UNSUPPORTED }

    public record BudgetResult(BudgetVerdict verdict, long allocated, long budget) { }

    /** Allocation budget check for a block; {@code UNSUPPORTED} is never reported as a pass. */
    public static BudgetResult withinBudget(long budgetBytes, Runnable block) {
        if (budgetBytes < 0) throw new IllegalArgumentException("budget must be non-negative");
        long used = allocatedBytes(block);
        if (used < 0) return new BudgetResult(BudgetVerdict.UNSUPPORTED, -1, budgetBytes);
        return new BudgetResult(used <= budgetBytes ? BudgetVerdict.WITHIN : BudgetVerdict.EXCEEDED, used, budgetBytes);
    }

    public record BenchResult(String name, int warmup, int iterations, LatencyHistogramV1 nanosPerOp) { }

    /** Run {@code op} warmup times (discarded) then iterations times (recorded). */
    public static BenchResult bench(String name, int warmup, int iterations, Runnable op, LongSupplier clock) {
        if (warmup < 0 || warmup > 10_000_000 || iterations < 1 || iterations > 10_000_000) throw new IllegalArgumentException("invalid iteration counts");
        for (int i = 0; i < warmup; i++) op.run();
        LatencyHistogramV1 h = new LatencyHistogramV1();
        for (int i = 0; i < iterations; i++) {
            long t0 = clock.getAsLong();
            op.run();
            h.record(Math.max(0, clock.getAsLong() - t0));
        }
        return new BenchResult(name, warmup, iterations, h);
    }

    public static BenchResult bench(String name, int warmup, int iterations, Runnable op) {
        return bench(name, warmup, iterations, op, System::nanoTime);
    }

    /** Per-actor cost accounting driven by scheduler hooks. One owner (the scheduler). */
    public static final class CostLedger {
        public static final class ActorCost {
            public final String actor;
            long turns;
            long cpuNanos;
            long allocatedBytes;
            final LatencyHistogramV1 mailboxLatency = new LatencyHistogramV1();
            final LatencyHistogramV1 turnNanos = new LatencyHistogramV1();

            ActorCost(String actor) { this.actor = actor; }
            public long turns() { return turns; }
            public long cpuNanos() { return cpuNanos; }
            public long allocatedBytes() { return allocatedBytes; }
            public LatencyHistogramV1 mailboxLatency() { return mailboxLatency; }
            public LatencyHistogramV1 turnNanos() { return turnNanos; }
        }

        private final Map<String, ActorCost> actors = new HashMap<>();
        private final Map<Long, Long> enqueuedAt = new HashMap<>();
        private final int maxActors;
        private final int maxPending;
        private final LongSupplier clock;

        public CostLedger(int maxActors, LongSupplier clock) {
            this(maxActors, 4096, clock);
        }

        public CostLedger(int maxActors, int maxPending, LongSupplier clock) {
            if (maxActors < 1 || maxActors > 1_000_000) throw new IllegalArgumentException("maxActors out of range");
            if (maxPending < 1 || maxPending > 1_000_000) throw new IllegalArgumentException("maxPending out of range");
            this.maxActors = maxActors;
            this.maxPending = maxPending;
            this.clock = java.util.Objects.requireNonNull(clock);
        }

        private ActorCost cost(String actor) {
            ActorCost c = actors.get(actor);
            if (c == null) {
                if (actors.size() >= maxActors) throw new IllegalStateException("profiler actor table is full");
                c = new ActorCost(actor);
                actors.put(actor, c);
            }
            return c;
        }

        /** Hook: a message entered a mailbox. */
        public void enqueued(long messageId) {
            if (enqueuedAt.size() >= maxPending && !enqueuedAt.containsKey(messageId))
                throw new IllegalStateException("profiler pending table is full");
            if (enqueuedAt.putIfAbsent(messageId, clock.getAsLong()) != null) {
                throw new IllegalStateException("message " + messageId + " enqueued twice");
            }
        }

        /** Hook: the actor runs one turn for {@code messageId}; measures cost of {@code body}. */
        public void turn(String actor, long messageId, Runnable body) {
            java.util.Objects.requireNonNull(actor);
            java.util.Objects.requireNonNull(body);
            Long queued = enqueuedAt.get(messageId);
            if (queued == null) throw new IllegalStateException("turn for unknown message " + messageId);
            ActorCost c = cost(actor);
            enqueuedAt.remove(messageId);
            long start = clock.getAsLong();
            c.mailboxLatency.record(Math.max(0, start - queued));
            long cpu0 = currentThreadCpuNanos();
            long alloc0 = currentThreadAllocatedBytes();
            try {
                body.run();
            } finally {
                long cpu1 = currentThreadCpuNanos();
                long alloc1 = currentThreadAllocatedBytes();
                c.turns++;
                if (cpu0 >= 0 && cpu1 >= 0) c.cpuNanos += cpu1 - cpu0;
                if (alloc0 >= 0 && alloc1 >= 0) c.allocatedBytes += alloc1 - alloc0;
                c.turnNanos.record(Math.max(0, clock.getAsLong() - start));
            }
        }

        /** Release accounting for a message cancelled before a turn. */
        public boolean cancelled(long messageId) { return enqueuedAt.remove(messageId) != null; }

        public ActorCost get(String actor) { return actors.get(actor); }

        /** Actors ranked by the given metric, highest first. */
        public List<ActorCost> top(int n, Comparator<ActorCost> metric) {
            List<ActorCost> all = new ArrayList<>(actors.values());
            all.sort(metric.reversed().thenComparing(c -> c.actor));
            return all.subList(0, Math.min(n, all.size()));
        }

        public static final Comparator<ActorCost> BY_ALLOCATION = Comparator.comparingLong(ActorCost::allocatedBytes);
        public static final Comparator<ActorCost> BY_CPU = Comparator.comparingLong(ActorCost::cpuNanos);
        public static final Comparator<ActorCost> BY_MAILBOX_P99 = Comparator.comparingLong(c -> c.mailboxLatency.percentile(.99));
    }
}
