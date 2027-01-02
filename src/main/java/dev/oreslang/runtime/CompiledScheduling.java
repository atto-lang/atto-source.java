package dev.oreslang.runtime;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

/** Immutable launcher policy. The generated guest never sets a process-wide property. */
record CompiledScheduling(Mode mode, boolean singleThreaded, boolean report, List<String> remaining) {
    enum Mode {
        AUTO(0), ROUND_ROBIN(2), WORK_STEALING(3);

        // The public mode numbers are shared with OresNativeQueuePolicy.
        final int id;
        Mode(int id) { this.id = id; }

        static Mode parse(String value) {
            return switch (value) {
                case "auto", "0" -> AUTO;
                case "round-robin", "2" -> ROUND_ROBIN;
                case "work-stealing", "3" -> WORK_STEALING;
                default -> throw new IllegalArgumentException(
                        "scheduler mode must be auto, round-robin or work-stealing");
            };
        }
    }

    static CompiledScheduling parse(String[] arguments) {
        Mode mode = null;
        boolean report = false;
        var single = new java.util.HashSet<String>();
        var remaining = new ArrayList<String>();
        for (String arg : arguments) {
            if (arg.startsWith("--scheduler-mode=") || arg.startsWith("--scheduler=")) {
                if (mode != null) throw new IllegalArgumentException("duplicate scheduler mode");
                mode = Mode.parse(arg.substring(arg.indexOf('=') + 1));
            } else if (arg.equals("--report-scheduler")) {
                if (report) throw new IllegalArgumentException("duplicate --report-scheduler");
                report = true;
            } else if (arg.equals("--single-threaded") || arg.equals("--max-threads-per-space=1")
                    || arg.equals("--mode=single-threaded")) {
                if (!single.add(arg)) throw new IllegalArgumentException("duplicate " + arg);
            } else {
                remaining.add(arg);
            }
        }
        return new CompiledScheduling(mode == null ? Mode.AUTO : mode, !single.isEmpty(),
                report, List.copyOf(remaining));
    }

    void rejectSingleThreadedActors() {
        // A single worker in each of ROOT, CONTROL and SHARED would still allow
        // concurrent access. Do not advertise that as a single-space scheduler.
        if (singleThreaded) throw new IllegalArgumentException(
                "single-threaded guest access is unsupported for compiled actor and HTTP programs");
    }

    ActorRuntime.DispatcherConfig actorConfig(JavaPoolReceipt.Layout layout) {
        if (layout != null) return layout.actorConfig();
        var settings = ActorRuntime.DispatcherConfig.defaults();
        // Respect the operator's aggregate CPU budget and explicit lane count.
        if (System.getProperty("ores.runtime.actor.max-carriers") != null) return settings;
        int cpus = CpuCarrierBudget.effectiveProcessors();
        int shared = System.getProperty("ores.runtime.actor.shared.parallelism") == null
                ? defaultLimit(cpus, settings.sharedParallelism()) : settings.sharedParallelism();
        return new ActorRuntime.DispatcherConfig(defaultLimit(cpus, settings.privateParallelism()), shared,
                settings.throughput(), settings.maxActors(), defaultLimit(cpus, settings.untrustedParallelism()));
    }

    static int defaultLimit(int cpus, int proposed) {
        return cpus <= 1 ? 1 : Math.clamp(proposed, 2, Math.min(10, cpus));
    }

    void reportTo(PrintStream err, OresVM vm) {
        if (!report) return;
        err.println("{\"schema\":\"atto.compiled.scheduler.v1\",\"mode\":" + vm.schedulerMode().id
                + ",\"root_limit\":1,\"control_limit\":" + vm.controlParallelism()
                + ",\"actor_pools\":\"coarse\",\"single_threaded\":" + singleThreaded + "}");
        if (err.checkError()) throw new IllegalStateException("scheduler report failed");
    }
}
