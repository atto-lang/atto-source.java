package dev.oreslang.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Actual host API trace, not a guest or handler-acknowledgment test. */
@Timeout(120)
final class ActorEventBusHistoryTraceTest {
    private static String quote(String value) {
        if (!value.matches("[a-z_]+")) throw new IllegalArgumentException("unexpected test ID");
        return "\"" + value + "\"";
    }
    private static String operation(String id, long start, long end, String kind,
                                    String arg, String result) {
        return "{\"id\":" + quote(id) + ",\"start\":" + start + ",\"end\":" + end
                + ",\"kind\":" + quote(kind) + ",\"arg\":" + arg + ",\"result\":" + result + "}";
    }
    private static String publish(ActorEventBus bus, AtomicLong clock, String id,
                                  String value, CountDownLatch barrier) throws Exception {
        long start = clock.getAndIncrement();
        if (barrier != null) {
            barrier.countDown();
            assertTrue(barrier.await(5, TimeUnit.SECONDS), "overlap barrier");
        }
        var result = bus.tryPublishReliableSystem("history", value);
        long end = clock.getAndIncrement();
        String receipt = result.map(r -> "{\"subscribers\":" + r.subscribers()
                + ",\"accepted\":" + r.accepted() + ",\"dropped\":" + r.dropped()
                + ",\"coalesced\":" + r.coalesced() + ",\"sequence\":" + r.sequenceUnsignedString()
                + "}").orElse("null");
        return operation(id, start, end, "publish", "{\"value\":" + quote(value) + "}",
                "{\"receipt\":" + receipt + "}");
    }
    private static String trial() throws Exception {
        try (var runtime = new ActorRuntime()) {
            var group = runtime.createActorGroup();
            var bus = group.events();
            var join = group.joinCapability();
            ActorEventBus.Topic<String> topic = bus.topic("history", ActorEventBus.DeliveryPolicy.RELIABLE, 1);
            AtomicLong clock = new AtomicLong();
            var replies = new ConcurrentHashMap<String, CompletableFuture<String>>();
            List<ActorRuntime.ActorRef<String>> actors = new ArrayList<>();
            for (String subscriber : List.of("a", "b")) {
                AtomicReference<ActorEventBus.Subscription<String>> subscription = new AtomicReference<>();
                var actor = runtime.<String>spawnShared(() -> (message, context) -> {
                    CompletableFuture<String> reply = replies.get(subscriber + ":" + message);
                    try {
                        if (message.equals("setup")) {
                            join.join();
                            subscription.set(topic.subscribe());
                            reply.complete("ready");
                        } else {
                            long start = clock.getAndIncrement();
                            var event = subscription.get().tryRead();
                            long end = clock.getAndIncrement();
                            String result = event.map(e -> "{\"sequence\":"
                                    + Long.toUnsignedString(e.sequence()) + ",\"value\":"
                                    + quote(e.value()) + "}").orElse("null");
                            reply.complete(operation(message, start, end, "read",
                                    "{\"subscriber\":" + quote(subscriber) + "}",
                                    "{\"event\":" + result + "}"));
                        }
                    } catch (Throwable t) {
                        reply.completeExceptionally(t);
                    }
                });
                actors.add(actor);
            }
            var a = actors.get(0);
            var b = actors.get(1);
            class Read {
                String call(int index, String subscriber, String id) throws Exception {
                    String key = subscriber + ":" + id;
                    var future = new CompletableFuture<String>();
                    assertNull(replies.putIfAbsent(key, future));
                    actors.get(index).send(id);
                    try { return future.get(5, TimeUnit.SECONDS); }
                    finally { replies.remove(key); }
                }
            }
            Read read = new Read();
            assertEquals("ready", read.call(0, "a", "setup"));
            assertEquals("ready", read.call(1, "b", "setup"));
            List<String> rows = new ArrayList<>();
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                var barrier = new CountDownLatch(2);
                var p = executor.submit(() -> publish(bus, clock, "p", "alpha", barrier));
                var q = executor.submit(() -> publish(bus, clock, "q", "beta", barrier));
                rows.add(p.get(10, TimeUnit.SECONDS));
                rows.add(q.get(10, TimeUnit.SECONDS));
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
            rows.add(read.call(0, "a", "ra"));
            rows.add(publish(bus, clock, "blocked", "blocked", null));
            rows.add(read.call(1, "b", "rb"));
            rows.add(publish(bus, clock, "next", "next", null));
            rows.add(read.call(0, "a", "ra_second"));
            rows.add(read.call(1, "b", "rb_second"));
            rows.add(read.call(0, "a", "ra_third"));
            rows.add(read.call(1, "b", "rb_third"));
            rows.add(read.call(0, "a", "empty_a"));
            rows.add(read.call(1, "b", "empty_b"));
            a.stop(); b.stop();
            assertTrue(a.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(b.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0L, runtime.sharedMemoryBytes());
            return "{\"profile\":\"java-reliable-outstanding-v1\",\"channel_capacity\":1,"
                    + "\"subscribers\":[\"a\",\"b\"],\"operations\":[" + String.join(",", rows) + "]}";
        }
    }
    @Test
    void overlappingHostPublishersAndActorReadsProduceCompleteHistories() throws Exception {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 8; i++) rows.add(trial());
        Path output = Path.of("target", "theatre-java-history.jsonl");
        Files.createDirectories(output.getParent());
        Files.writeString(output, String.join("\n", rows) + "\n");
    }
}
