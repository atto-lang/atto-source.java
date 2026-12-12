package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/** Host-owned choices, resolved before any VM carrier is started. */
public final class ReadyQueuePolicies {
    public static final String PROPERTY = "ores.scheduler.ready-queue-policy";

    enum Algorithm {
        FIFO, LOCALITY;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum Pool {
        ROOT, CONTROL, SHARED, ISOLATED, UNTRUSTED;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final Map<Pool, Algorithm> overrides;
    private final Algorithm actorDefault;
    private final int[] pinnedCpus;

    private ReadyQueuePolicies(Map<Pool, Algorithm> overrides, String affinity, String cpus) {
        this.overrides = Map.copyOf(overrides);
        actorDefault = switch (affinity) {
            case "none" -> Algorithm.FIFO;
            case "lane", "cpu" -> Algorithm.LOCALITY;
            default -> throw new IllegalArgumentException("ores.actor.affinity must be lane, cpu, or none");
        };
        if (affinity.equals("cpu")) {
            if (actor(Pool.SHARED) == Algorithm.FIFO || actor(Pool.ISOLATED) == Algorithm.FIFO
                    || actor(Pool.UNTRUSTED) == Algorithm.FIFO) {
                throw new IllegalArgumentException("actor FIFO ready queues conflict with hard CPU affinity");
            }
            if (cpus.isEmpty()) throw new IllegalArgumentException("CPU affinity requires ores.actor.cpus");
            pinnedCpus = Arrays.stream(cpus.split(",", -1)).map(String::trim)
                    .mapToInt(Integer::parseInt).toArray();
        } else {
            pinnedCpus = new int[0];
        }
    }

    /** A single algorithm for every pool, or comma-separated pool=algorithm overrides. */
    public static ReadyQueuePolicies configured(String requested) {
        return parse(requested, System.getProperty("ores.actor.affinity", "lane").trim(),
                System.getProperty("ores.actor.cpus", "").trim());
    }

    static ReadyQueuePolicies parse(String requested, String affinity, String cpus) {
        var overrides = new EnumMap<Pool, Algorithm>(Pool.class);
        if (requested != null) {
            if (!requested.contains("=")) {
                Algorithm algorithm = parseAlgorithm(requested);
                for (Pool pool : Pool.values()) overrides.put(pool, algorithm);
            } else {
                for (String entry : requested.split(",", -1)) {
                    int separator = entry.indexOf('=');
                    if (separator < 1) {
                        throw new IllegalArgumentException("expected pool=algorithm in ready queue policy");
                    }
                    Pool pool = parsePool(entry.substring(0, separator));
                    Algorithm algorithm = parseAlgorithm(entry.substring(separator + 1));
                    if (overrides.putIfAbsent(pool, algorithm) != null) {
                        throw new IllegalArgumentException("duplicate ready queue pool: " + pool.label());
                    }
                }
            }
        }
        return new ReadyQueuePolicies(overrides, affinity, cpus);
    }

    private static Algorithm parseAlgorithm(String value) {
        return switch (value) {
            case "fifo" -> Algorithm.FIFO;
            case "locality" -> Algorithm.LOCALITY;
            default -> throw new IllegalArgumentException("ready queue algorithm must be fifo or locality: " + value);
        };
    }

    private static Pool parsePool(String name) {
        for (Pool pool : Pool.values()) {
            if (pool.label().equals(name)) return pool;
        }
        throw new IllegalArgumentException("unknown ready queue pool: " + name);
    }

    Algorithm root() {
        return overrides.getOrDefault(Pool.ROOT, Algorithm.LOCALITY);
    }

    Algorithm control() {
        return overrides.getOrDefault(Pool.CONTROL, Algorithm.LOCALITY);
    }

    Algorithm actor(Pool pool) {
        return overrides.getOrDefault(pool, actorDefault);
    }

    boolean overrides(Pool pool) {
        return overrides.containsKey(pool);
    }

    int[] pinnedCpus() {
        return pinnedCpus.clone();
    }
}
