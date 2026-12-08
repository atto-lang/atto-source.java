package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ActorMemoryMetricsV1Test {
    @Test
    void exhaustiveBoundaryMatrixPreservesAvailabilityAndExactDecimalBytes() {
        long[] values = {Long.MIN_VALUE, -1, 0, 1, 4096, 9007199254740993L, Long.MAX_VALUE};
        var optional = new ArrayList<OptionalLong>();
        optional.add(OptionalLong.empty());
        for (long value : values) optional.add(OptionalLong.of(value));
        int accepted = 0, rejected = 0;
        for (var used : optional) for (var limit : optional)
            for (long shards : values) for (long mailbox : values) for (long output : values) {
                boolean valid = used.isPresent() == limit.isPresent()
                        && (used.isEmpty() || (used.getAsLong() >= 0 && limit.getAsLong() >= used.getAsLong()))
                        && shards >= 0 && mailbox >= 0 && output >= 0;
                if (!valid) {
                    assertThrows(IllegalArgumentException.class,
                            () -> ActorMemoryMetricsV1.fromCharges(used, limit, shards, mailbox, output));
                    rejected++;
                    continue;
                }
                var result = ActorMemoryMetricsV1.fromCharges(used, limit, shards, mailbox, output);
                assertEquals(15, result.size());
                assertEquals(used.isEmpty() ? Map.of("state", "unsupported") : supported(used.getAsLong()),
                        result.get("private_heap_used_bytes"));
                assertEquals(limit.isEmpty() ? Map.of("state", "unsupported") : supported(limit.getAsLong()),
                        result.get("private_heap_limit_bytes"));
                assertEquals(supported(shards), result.get("actor_shard_reserved_bytes"));
                assertEquals(supported(mailbox), result.get("shared_mailbox_queued_bytes"));
                assertEquals(supported(output), result.get("output_queued_bytes"));
                for (String key : List.of("private_shard_reserved_bytes", "shared_shard_reserved_bytes",
                        "native_attributed_bytes", "stack_attributed_bytes", "unattributed_actor_bytes",
                        "allocated_total_bytes", "freed_total_bytes", "process_rss_bytes",
                        "process_unattributed_bytes", "attributed_total_bytes")) {
                    assertEquals(Map.of("state", "unsupported"), result.get(key), key);
                }
                accepted++;
            }
        assertEquals(2000, accepted);
        assertEquals(19952, rejected);
    }

    private static Map<String, String> supported(long value) {
        return Map.of("state", "supported", "value", Long.toString(value));
    }
}
