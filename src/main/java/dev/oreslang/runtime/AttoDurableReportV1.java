package dev.oreslang.runtime;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * How a table of durable actors is doing, for the people who run it. See
 * {@link AttoDurableKeyedActorsV1#report}.
 *
 * @param shards          those that this process runs
 * @param active          keys of this process that are in memory
 * @param stopped         keys of this process that stopped and wait for {@code resume}
 * @param stoppedKeys     the first of them, by shard and key
 * @param nodes           what each node did since the table was made
 * @param waitingMessages accepted and not run yet, of all keys in the store
 * @param waitingOutputs  saved and not delivered yet, of all keys in the store
 * @param saves           the writes of this process, each with its wait for the drive
 * @param removalProblem  why the last removal of old message IDs failed, else empty
 */
public record AttoDurableReportV1(String actorType, int shards, long active, long stopped, List<StoppedKey> stoppedKeys,
                                  Map<String, AttoDurableKeyedActorsV1.NodeStats> nodes, long waitingMessages,
                                  long waitingOutputs, Saves saves, String removalProblem) {
    public record StoppedKey(String key, int shard, String node, String reason) { }

    /** In seconds. A save on a healthy drive takes one of the first three. */
    private static final List<String> BOUNDS = List.of("0.001", "0.005", "0.025", "0.1", "0.5", "2.5", "10.0");

    /**
     * @param failed how many threw an error, which are in the other numbers too
     * @param nanos  the time of all together
     * @param within how many took at most 1, 5, 25, 100, 500, 2500 and 10000 ms, and at last all
     */
    public record Saves(long failed, long nanos, List<Long> within) {
        public long count() { return within.get(within.size() - 1); }
    }

    /** Counts saves. Any thread. */
    static final class Clock {
        private final AtomicLong failed = new AtomicLong(), nanos = new AtomicLong();
        private final AtomicLongArray took = new AtomicLongArray(BOUNDS.size() + 1);

        <T> T time(java.util.function.Supplier<T> save) {
            long began = System.nanoTime();
            boolean saved = false;
            try {
                T result = save.get();
                saved = true;
                return result;
            } finally {
                long time = System.nanoTime() - began;
                int i = 0;
                while (i < BOUNDS.size() && time > Double.parseDouble(BOUNDS.get(i)) * 1e9) i++;
                took.incrementAndGet(i);
                nanos.addAndGet(time);
                if (!saved) failed.incrementAndGet();
            }
        }

        Saves read() {
            Long[] within = new Long[took.length()];
            long sum = 0;
            for (int i = 0; i < within.length; i++) within[i] = sum += took.get(i);
            return new Saves(failed.get(), nanos.get(), List.of(within));
        }
    }

    /**
     * The numbers in the OpenMetrics text format, which Prometheus and others read. Keys and reasons
     * are not in it, as they can be private and there may be very many.
     */
    public String openMetrics() {
        var text = new StringBuilder();
        String actor = "actor=\"" + label(actorType) + '"';
        one(text, "shards", "gauge", "Shards that this process runs.", actor, shards);
        one(text, "keys_active", "gauge", "Keys in the memory of this process.", actor, active);
        one(text, "keys_stopped", "gauge", "Keys of this process that stopped and wait for resume.", actor, stopped);
        one(text, "messages_waiting", "gauge", "Messages of all processes that are accepted and have not run.", actor, waitingMessages);
        one(text, "outputs_waiting", "gauge", "Outputs of all processes that are saved and not delivered.", actor, waitingOutputs);
        one(text, "removal_failing", "gauge", "1 if the last removal of old message IDs failed.", actor, removalProblem.isEmpty() ? 0 : 1);
        family(text, "messages_run", "counter", "Messages that were run and saved.");
        var sorted = new TreeMap<>(nodes);
        sorted.forEach((node, did) -> sample(text, "messages_run_total", node(actor, node), did.saved()));
        family(text, "key_stops", "counter", "Times that a key stopped.");
        sorted.forEach((node, did) -> sample(text, "key_stops_total", node(actor, node), did.stopped()));
        family(text, "keys_converted", "counter", "Keys whose state was converted from another version.");
        sorted.forEach((node, did) -> sample(text, "keys_converted_total", node(actor, node), did.converted()));
        family(text, "saves_failed", "counter", "Writes to the store that failed.");
        sample(text, "saves_failed_total", actor, saves.failed());
        text.append("# TYPE atto_durable_save_seconds histogram\n# UNIT atto_durable_save_seconds seconds\n"
                + "# HELP atto_durable_save_seconds Time of each write to the store.\n");
        for (int i = 0; i <= BOUNDS.size(); i++)
            sample(text, "save_seconds_bucket", actor + ",le=\"" + (i == BOUNDS.size() ? "+Inf" : BOUNDS.get(i)) + '"', saves.within().get(i));
        sample(text, "save_seconds_count", actor, saves.count());
        text.append("atto_durable_save_seconds_sum{").append(actor).append("} ")
                .append(java.math.BigDecimal.valueOf(saves.nanos(), 9).toPlainString()).append('\n');
        return text.append("# EOF\n").toString();
    }

    private static String node(String actor, String node) { return actor + ",node=\"" + label(node) + '"'; }

    private static String label(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n"); }

    private static void one(StringBuilder text, String name, String type, String help, String labels, long value) {
        family(text, name, type, help);
        sample(text, name, labels, value);
    }

    private static void family(StringBuilder text, String name, String type, String help) {
        text.append("# TYPE atto_durable_").append(name).append(' ').append(type).append("\n# HELP atto_durable_").append(name)
                .append(' ').append(help).append('\n');
    }

    private static void sample(StringBuilder text, String name, String labels, long value) {
        text.append("atto_durable_").append(name).append('{').append(labels).append("} ").append(value).append('\n');
    }
}
