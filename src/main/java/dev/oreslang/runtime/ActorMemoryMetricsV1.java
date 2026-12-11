package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/** Maps measured Java actor charges to canonical metadata, without inferring provenance. */
final class ActorMemoryMetricsV1 {
    private static final Map<String, String> UNSUPPORTED = Map.of("state", "unsupported");

    private ActorMemoryMetricsV1() {}

    static Map<String, Map<String, String>> fromCharges(
            OptionalLong used, OptionalLong limit, long shards, long mailbox, long output) {
        Objects.requireNonNull(used, "used");
        Objects.requireNonNull(limit, "limit");
        if (used.isPresent() != limit.isPresent()
                || (used.isPresent() && (used.getAsLong() < 0
                        || limit.getAsLong() < used.getAsLong()))) {
            throw new IllegalArgumentException("invalid private heap accounting");
        }
        Map<String, Map<String, String>> metrics = new HashMap<>();
        metrics.put("private_heap_used_bytes", metric(used));
        metrics.put("private_heap_limit_bytes", metric(limit));
        metrics.put("actor_shard_reserved_bytes", metric(OptionalLong.of(shards)));
        metrics.put("shared_mailbox_queued_bytes", metric(OptionalLong.of(mailbox)));
        metrics.put("output_queued_bytes", metric(OptionalLong.of(output)));
        for (String name : new String[] {
                "private_shard_reserved_bytes", "shared_shard_reserved_bytes",
                "native_attributed_bytes", "stack_attributed_bytes", "unattributed_actor_bytes",
                "allocated_total_bytes", "freed_total_bytes", "process_rss_bytes",
                "process_unattributed_bytes", "attributed_total_bytes"}) {
            metrics.put(name, UNSUPPORTED);
        }
        return Map.copyOf(metrics);
    }

    private static Map<String, String> metric(OptionalLong value) {
        if (value.isEmpty()) return UNSUPPORTED;
        long bytes = value.getAsLong();
        if (bytes < 0) throw new IllegalArgumentException("negative memory charge");
        return Map.of("state", "supported", "value", Long.toString(bytes));
    }
}
