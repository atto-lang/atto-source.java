package dev.oreslang.runtime;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Host-only, opt-in physical carrier observation for the compiled launcher. */
final class JavaPoolReceipt implements AutoCloseable {
    static final String CONTROL = "control", ROOT = "root", SHARED = "shared", PRIVATE = "isolated", UNTRUSTED = "untrusted";
    record Layout(int control, int shared, int isolated, Path receipt) {
        private static final List<String> ENV = List.of("ATTO_CONTROL_CARRIERS", "ATTO_SHARED_CARRIERS", "ATTO_ISOLATED_CARRIERS");
        static Layout read(Map<String, String> environment) {
            String path = environment.get("ATTO_SCHEDULER_RECEIPT");
            long specified = ENV.stream().filter(environment::containsKey).count();
            if (specified == 0 && path == null) return null;
            if (specified != ENV.size()) throw new IllegalArgumentException("all three ATTO carrier limits are required");
            if (environment.containsKey("ATTO_ROOT_CARRIERS"))
                throw new IllegalArgumentException("legacy ATTO_ROOT_CARRIERS cannot accompany independent carrier limits");
            int control = count(environment.get(ENV.get(0))), shared = count(environment.get(ENV.get(1))), isolated = count(environment.get(ENV.get(2)));
            if (control + shared + isolated + 1 + 2 > 64)
                throw new IllegalArgumentException("ATTO configured carrier budget including ROOT and UNTRUSTED exceeds 64");
            if (path != null && (!Path.of(path).isAbsolute() || path.isBlank()))
                throw new IllegalArgumentException("ATTO_SCHEDULER_RECEIPT must be an absolute path");
            return new Layout(control, shared, isolated, path == null ? null : Path.of(path));
        }
        private static int count(String value) {
            if (value == null || !value.matches("[1-9][0-9]?") || Integer.parseInt(value) > 64)
                throw new IllegalArgumentException("ATTO carrier limits must be canonical decimal counts 1..64");
            return Integer.parseInt(value);
        }
        ActorRuntime.DispatcherConfig actorConfig() {
            return new ActorRuntime.DispatcherConfig(isolated, shared, 64, 16_384, 2);
        }
    }

    private static final ThreadLocal<Worker> CURRENT = new ThreadLocal<>();
    private final Map<String, Pool> pools = new LinkedHashMap<>();
    private final OutputStream output;
    private final long callerId = Thread.currentThread().threadId();
    private boolean written;

    JavaPoolReceipt(Layout layout) throws IOException {
        pools.put(ROOT, new Pool(this, 1));
        pools.put(CONTROL, new Pool(this, layout.control()));
        pools.put(SHARED, new Pool(this, layout.shared()));
        pools.put(PRIVATE, new Pool(this, layout.isolated()));
        pools.put(UNTRUSTED, new Pool(this, 2));
        output = Files.newOutputStream(layout.receipt(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
    Pool pool(String name) { return pools.get(name); }

    @FunctionalInterface
    interface Launch {
        int run(JavaPoolReceipt receipt) throws Exception;
    }

    /** Record physical retirement after the launcher has closed its VM, even on failure. */
    static int observe(Layout layout, Launch launch) throws Exception {
        if (layout == null || layout.receipt() == null) return launch.run(null);
        try (var receipt = new JavaPoolReceipt(layout)) {
            final int status;
            try {
                status = launch.run(receipt);
            } catch (Exception | Error failure) {
                try { receipt.write(false); }
                catch (IOException writeFailure) { failure.addSuppressed(writeFailure); }
                throw failure;
            }
            receipt.write(true);
            return status;
        }
    }

    static final class Pool {
        private final int configured;
        private final JavaPoolReceipt owner;
        private final ConcurrentHashMap<Long, Worker> workers = new ConcurrentHashMap<>();
        private final AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger();
        private final AtomicLong unreported = new AtomicLong();
        private final AtomicLong accepted = new AtomicLong(), rejected = new AtomicLong(), abandoned = new AtomicLong(), withdrawn = new AtomicLong(), faulted = new AtomicLong();
        void admit() { accepted.incrementAndGet(); }
        void reject() { rejected.incrementAndGet(); }
        void abandon(int count) { abandoned.addAndGet(count); }
        void withdraw() { withdrawn.incrementAndGet(); }
        void fault() { faulted.incrementAndGet(); }
        Pool(JavaPoolReceipt owner, int configured) { this.owner = owner; this.configured = configured; }
        void observeReaper() { owner.observeReaper(); }
        void register() {
            Thread thread = Thread.currentThread();
            if (thread.isVirtual()) throw new IllegalStateException("virtual thread cannot register as a carrier");
            Worker worker = new Worker(this, thread.threadId(), NativeCarrierExecutor.optionalOsThreadId());
            if (CURRENT.get() != null) throw new IllegalStateException("duplicate physical carrier registration");
            synchronized (workers) {
                if (workers.size() < 1024) {
                    if (workers.putIfAbsent(worker.id, worker) != null)
                        throw new IllegalStateException("duplicate physical carrier identity");
                } else unreported.incrementAndGet();
            }
            CURRENT.set(worker);
        }
        void enter() {
            Worker worker = CURRENT.get();
            if (worker == null || worker.pool != this) throw new IllegalStateException("foreign physical carrier");
            worker.work++;
            int count = running.incrementAndGet();
            peak.accumulateAndGet(count, Math::max);
        }
        void leave() { running.decrementAndGet(); }
        void retire() {
            Worker worker = CURRENT.get();
            if (worker == null || worker.pool != this) throw new IllegalStateException("foreign carrier retirement");
            worker.retired = true;
            CURRENT.remove();
        }
    }
    /** Classify only physical entries actually removed from a sealed queue.
     * Without an owning dispatcher's proof every entry is abandoned. */
    static List<Runnable> settleDiscarded(List<Runnable> removed, Pool receipt,
            java.util.function.Predicate<Runnable> provenWithdrawal) {
        if (provenWithdrawal == null) {
            if (receipt != null) receipt.abandon(removed.size());
            return List.copyOf(removed);
        }
        var abandoned = new ArrayList<Runnable>();
        int settled = 0;
        try {
            for (Runnable entry : removed) {
                if (provenWithdrawal.test(entry)) {
                    if (receipt != null) receipt.withdraw();
                } else {
                    if (receipt != null) receipt.abandon(1);
                    abandoned.add(entry);
                }
                settled++;
            }
        } finally {
            // A broken classifier must never erase a physically removed entry.
            if (receipt != null && settled != removed.size()) receipt.abandon(removed.size() - settled);
        }
        return List.copyOf(abandoned);
    }

    private static final class Worker {
        final Pool pool;
        final long id, osThreadId;
        volatile long work, ioPolls, dataSegments, continuationSegments, resumeSegments;
        volatile boolean retired;
        Worker(Pool pool, long id, long osThreadId) { this.pool = pool; this.id = id; this.osThreadId = osThreadId; }
    }
    static void poll() { Worker worker = CURRENT.get(); if (worker != null) worker.ioPolls++; }
    static void actorSegment(boolean wake) {
        Worker worker = CURRENT.get();
        if (worker != null) { if (wake) worker.continuationSegments++; else worker.dataSegments++; }
    }
    static void actorResume() { Worker worker = CURRENT.get(); if (worker != null) worker.resumeSegments++; }
    private volatile int pendingWatches = -1, pendingTimers = -1, pendingCommands = -1, liveReactors = -1, remainingActors = -1;
    private volatile boolean reactorFailed;
    void reactor(NioReadinessGroup.TopologySnapshot s) {
        pendingWatches = s.watches(); pendingTimers = s.timers(); pendingCommands = s.commands();
        liveReactors = s.reactors(); reactorFailed = s.failed();
    }
    void actorsRetired(int count) { remainingActors = count; }
    private static final class AuxStats {
        private static final int SAMPLE_LIMIT = 256;
        private long observed, exited;
        private final java.util.Set<Long> sampled = new java.util.LinkedHashSet<>();
        private final java.util.Set<Long> sampledExited = new java.util.LinkedHashSet<>();
        synchronized void start(long id) {
            observed++;
            if (sampled.size() < SAMPLE_LIMIT) sampled.add(id);
        }
        synchronized void end(long id) {
            exited++;
            if (sampled.contains(id)) sampledExited.add(id);
        }
        synchronized Map<String, Object> snapshot() {
            return Map.of("observed_count", observed, "exited_wrapper_count", exited,
                    "observed_ids", List.copyOf(sampled), "exited_wrapper_ids", List.copyOf(sampledExited),
                    "sample_limit", SAMPLE_LIMIT, "sample_truncated", observed > sampled.size());
        }
        synchronized boolean balanced() { return observed == exited; }
    }
    private final Map<String, AuxStats> auxiliary = new ConcurrentHashMap<>();
    private final Map<Long, Long> reapers = new ConcurrentHashMap<>();
    void auxiliaryStart(String kind) { auxiliary.computeIfAbsent(kind, ignored -> new AuxStats()).start(Thread.currentThread().threadId()); }
    void auxiliaryEnd(String kind) { auxiliary.computeIfAbsent(kind, ignored -> new AuxStats()).end(Thread.currentThread().threadId()); }
    private void observeReaper() {
        reapers.put(Thread.currentThread().threadId(), NativeCarrierExecutor.optionalOsThreadId());
    }
    private Map<String, Object> reaperReceipt() {
        // This executes only on the trusted launcher after its VM joins. The
        // callback was delivered after carrier pthread joins but before reaper
        // detach. Poll the actual kernel ID; never infer exit from that callback.
        var outstanding = new LinkedHashMap<>(reapers);
        var verified = new ArrayList<Long>();
        long expires = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
        do {
            var iterator = outstanding.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (entry.getValue() > 0 && NativeCarrierExecutor.optionalOsThreadAlive(entry.getValue()) == 0) {
                    verified.add(entry.getKey());
                    iterator.remove();
                }
            }
            if (outstanding.isEmpty()) break;
            java.util.concurrent.locks.LockSupport.parkNanos(100_000);
        } while (System.nanoTime() - expires < 0 && !Thread.currentThread().isInterrupted());
        var observations = reapers.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> Map.of("id", e.getKey(), "os_thread_id", e.getValue())).toList();
        return Map.of("observed_ids", reapers.keySet().stream().sorted().toList(),
                "observations", observations, "verified_os_exit_ids", verified.stream().sorted().toList(),
                "unproved_ids", outstanding.keySet().stream().sorted().toList());
    }
    Runnable auxiliary(String kind, Runnable work) {
        return () -> { auxiliaryStart(kind); try { work.run(); } finally { auxiliaryEnd(kind); } };
    }
    void write(boolean joined) throws IOException {
        if (written) throw new IllegalStateException("scheduler receipt already written");
        written = true;
        boolean drained = joined && remainingActors == 0 && pendingWatches == 0 && pendingTimers == 0
                && pendingCommands == 0 && liveReactors == 0 && !reactorFailed;
        Map<String, Object> configured = new LinkedHashMap<>(), started = new LinkedHashMap<>(), entries = new LinkedHashMap<>();
        for (var entry : pools.entrySet()) {
            Pool pool = entry.getValue();
            List<Worker> workers = pool.workers.values().stream().sorted(java.util.Comparator.comparingLong(w -> w.id)).toList();
            configured.put(entry.getKey(), pool.configured);
            started.put(entry.getKey(), workers.size() + pool.unreported.get());
            drained &= pool.unreported.get() == 0 && pool.running.get() == 0 && workers.stream().allMatch(w -> w.retired);
            List<Object> carriers = new ArrayList<>();
            for (Worker w : workers) carriers.add(Map.of("id", w.id, "os_thread_id", w.osThreadId, "work_items", w.work, "io_polls", w.ioPolls,
                    "data_segments", w.dataSegments, "continuation_segments", w.continuationSegments, "resume_segments", w.resumeSegments, "retired", w.retired));
            long work = workers.stream().mapToLong(w -> w.work).sum();
            long pending = pool.accepted.get() - work - pool.abandoned.get() - pool.withdrawn.get();
            drained &= pending == 0 && pool.abandoned.get() == 0;
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("carrier_ids", workers.stream().map(w -> w.id).toList()); stats.put("carriers", carriers);
            stats.put("work_items", work); stats.put("accepted", pool.accepted.get()); stats.put("rejected", pool.rejected.get());
            stats.put("abandoned", pool.abandoned.get()); stats.put("withdrawn", pool.withdrawn.get()); stats.put("faulted", pool.faulted.get());
            stats.put("unreported_carriers", pool.unreported.get());
            stats.put("queued", pending); stats.put("running", pool.running.get()); stats.put("peak_running", pool.peak.get());
            stats.put("io_polls", workers.stream().mapToLong(w -> w.ioPolls).sum());
            stats.put("data_segments", workers.stream().mapToLong(w -> w.dataSegments).sum());
            stats.put("continuation_segments", workers.stream().mapToLong(w -> w.continuationSegments).sum());
            stats.put("resume_segments", workers.stream().mapToLong(w -> w.resumeSegments).sum());
            entries.put(entry.getKey(), stats);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("topology", "split-root-control-shared-coarse-isolated");
        result.put("carrier_id_kind", "jvm_platform_thread_id");
        result.put("configured", configured);
        result.put("started", started);
        result.put("pools", entries);
        result.put("caller_thread_id", callerId);
        Map<String, Object> extras = new LinkedHashMap<>();
        extras.put("watchdog_thread_id", ActorTurnWatchdog.monitorThreadId());
        for (String role : List.of("physical_stop_virtual", "actor_scheduler_close_virtual")) {
            AuxStats statistics = auxiliary.getOrDefault(role, new AuxStats());
            drained &= statistics.balanced();
            extras.put(role, statistics.snapshot());
        }
        var reaperEvidence = reaperReceipt();
        extras.put("native_reaper_callback", reaperEvidence);
        drained &= ((List<?>) reaperEvidence.get("unproved_ids")).isEmpty();
        result.put("auxiliary", extras);
        result.put("pending", Map.of("actors", remainingActors, "reactor_watches", pendingWatches,
                "reactor_timers", pendingTimers, "reactor_commands", pendingCommands, "reactor_instances", liveReactors));
        result.put("reactor_failed", reactorFailed);
        result.put("drained", drained);
        output.write((json(result) + "\n").getBytes(StandardCharsets.UTF_8));
    }
    private static String json(Object value) {
        if (value instanceof String text) return "\"" + text + "\""; // only fixed host labels
        if (value instanceof Map<?, ?> map) return "{" + map.entrySet().stream().map(e -> json(e.getKey()) + ":" + json(e.getValue())).collect(java.util.stream.Collectors.joining(",")) + "}";
        if (value instanceof List<?> list) return "[" + list.stream().map(JavaPoolReceipt::json).collect(java.util.stream.Collectors.joining(",")) + "]";
        return value.toString();
    }
    @Override public void close() throws IOException { output.close(); }
}
