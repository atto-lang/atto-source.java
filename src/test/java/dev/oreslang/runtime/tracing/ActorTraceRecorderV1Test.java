package dev.oreslang.runtime.tracing;

import dev.oreslang.runtime.TraceContextV1;
import dev.oreslang.runtime.tracing.ActorTraceRecorderV1.Event;
import dev.oreslang.runtime.tracing.ActorTraceRecorderV1.Kind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ActorTraceRecorderV1Test {
    @Test
    void oneTraceFollowsARequestAcrossActorHops() {
        var r = new ActorTraceRecorderV1(64, 42);
        TraceContextV1 gateway = r.spawn("gateway", null, true);
        r.spawn("orders", "gateway", true);
        r.spawn("billing", "gateway", true);
        long m1 = r.send("gateway", "orders", "PlaceOrder");
        TraceContextV1 inOrders = r.receive("orders", m1);
        long m2 = r.send("orders", "billing", "Charge");
        TraceContextV1 inBilling = r.receive("billing", m2);

        assertEquals(gateway.traceLow(), inBilling.traceLow());
        assertEquals(gateway.traceHigh(), inBilling.traceHigh());
        assertNotEquals(inOrders.spanId(), inBilling.spanId());

        List<Kind> chain = r.causalChain(inBilling.spanId()).stream().map(Event::kind).toList();
        assertEquals(List.of(Kind.SPAWN, Kind.SEND, Kind.RECEIVE, Kind.SEND, Kind.RECEIVE), chain);
        List<String> actors = r.causalChain(inBilling.spanId()).stream().map(Event::actor).toList();
        assertEquals(List.of("gateway", "gateway", "orders", "orders", "billing"), actors);
    }

    @Test
    void logsAreCorrelatedWithTheCurrentSpanAndRedacted() {
        var r = new ActorTraceRecorderV1(16, 7);
        r.spawn("api", null, true);
        r.spawn("db", "api", true);
        TraceContextV1 ctx = r.receive("db", r.send("api", "db", "Query"));
        r.log("db", "info", Map.of("rows", 3, "user_password", "hunter2", "Authorization".toLowerCase(), "Bearer x",
                "note", "line1\n\"q\""));
        Event log = r.snapshot().getLast();
        assertEquals(Kind.LOG, log.kind());
        assertEquals(ctx, log.context());
        String line = ActorTraceRecorderV1.toJsonLine(log);
        assertFalse(line.contains("hunter2"));
        assertFalse(line.contains("Bearer"));
        assertTrue(line.contains("\"user_password\":\"[REDACTED]\""), line);
        assertTrue(line.contains("\"note\":\"line1\\n\\\"q\\\"\""), line);
        assertTrue(line.contains("\"traceparent\":\"" + ctx.traceparent() + "\""), line);
        assertTrue(line.contains("\"level\":\"INFO\",\"authorization\":\"[REDACTED]\""), line);
    }

    @Test
    void crashAndRestartOpenALinkedNewIncarnation() {
        var r = new ActorTraceRecorderV1(32, 1);
        r.spawn("sup", null, false);
        TraceContextV1 worker = r.spawn("worker", "sup", false);
        r.crash("worker", "IndexOutOfBounds");
        assertThrows(IllegalStateException.class, () -> r.send("worker", "sup", "X"));
        TraceContextV1 again = r.restart("worker", worker);
        assertEquals(worker.traceLow(), again.traceLow());
        Event restart = r.snapshot().getLast();
        assertEquals(Kind.RESTART, restart.kind());
        assertEquals(2, restart.incarnation());
        assertEquals(worker.spanId(), restart.parentSpanId());
        assertFalse(again.sampled());
        r.stop("worker", "shutdown");
        assertEquals(Kind.STOP, r.snapshot().getLast().kind());
    }

    @Test
    void ringBufferIsBoundedAndCountsDrops() {
        var r = new ActorTraceRecorderV1(4, 3);
        r.spawn("a", null, true);
        for (int i = 0; i < 9; i++) r.log("a", "debug", Map.of("i", i));
        List<Event> kept = r.snapshot();
        assertEquals(4, kept.size());
        assertEquals(6, r.droppedCount());
        assertEquals(5L, kept.getFirst().fields().get("i"), "spawn is seq 0, so seq 6 is log i=5");
        assertEquals(9L, kept.getLast().seq());
    }

    @Test
    void sameSeedGivesIdenticalTraces() {
        String a = run(99);
        assertEquals(a, run(99));
        assertNotEquals(a, run(100));
    }

    private static String run(long seed) {
        var r = new ActorTraceRecorderV1(16, seed);
        r.spawn("x", null, true);
        r.spawn("y", "x", true);
        r.receive("y", r.send("x", "y", "Ping"));
        StringBuilder b = new StringBuilder();
        for (Event e : r.snapshot()) b.append(ActorTraceRecorderV1.toJsonLine(e)).append('\n');
        return b.toString();
    }

    @Test
    void invalidUseFailsClosed() {
        var r = new ActorTraceRecorderV1(8, 5);
        r.spawn("a", null, true);
        assertThrows(IllegalStateException.class, () -> r.spawn("a", null, true));
        assertThrows(IllegalStateException.class, () -> r.send("ghost", "a", "X"));
        long id = r.send("a", "a", "Self");
        r.receive("a", id);
        assertThrows(IllegalStateException.class, () -> r.receive("a", id), "double receive");
        assertThrows(IllegalArgumentException.class, () -> r.spawn("bad actor!", null, true));
        assertThrows(IllegalArgumentException.class, () -> r.log("a", "info", Map.of("Bad-Key", 1)));
        assertThrows(IllegalArgumentException.class, () -> r.log("a", "info", Map.of("obj", new Object())));
        assertThrows(IllegalArgumentException.class, () -> new ActorTraceRecorderV1(0, 1));
        String big = "x".repeat(300);
        r.log("a", "warn", Map.of("payload", big));
        Map<String, Object> f = r.snapshot().getLast().fields();
        assertEquals(256, ((String) f.get("payload")).length());
        assertEquals(true, f.get("payload.truncated"));
    }

    @Test
    void pendingMessagesAreFencedByActorAndIncarnation() {
        var r = new ActorTraceRecorderV1(4, 1);
        var a = r.spawn("a", null, true);
        var b = r.spawn("b", "a", true);
        r.spawn("c", "a", true);
        long id = r.send("a", "b", "Ping");
        assertThrows(IllegalStateException.class, () -> r.receive("c", id));
        r.receive("b", id);
        long old = r.send("a", "c", "Ping");
        r.crash("c", "failure");
        assertThrows(IllegalStateException.class, () -> r.restart("c", a));
        assertThrows(IllegalArgumentException.class, () -> r.log("a", "info", Map.of("seq", 9)));
        assertThrows(IllegalArgumentException.class, () -> r.log("a", "info", Map.of("x.truncated", false)));
        assertThrows(IllegalArgumentException.class, () -> r.log("a", "info", Map.of("level", "spoof")));
        assertThrows(IllegalStateException.class, () -> r.receive("b", old));
        r.spawn("d", "a", true);
        assertThrows(IllegalStateException.class, () -> r.spawn("e", "a", true));
    }

    @Test
    void boundedPendingInventoryReleasesOnReceive() {
        var r = new ActorTraceRecorderV1(2, 1);
        r.spawn("a", null, true);
        r.spawn("b", "a", true);
        long id = r.send("a", "b", "X");
        r.send("a", "b", "Y");
        assertThrows(IllegalStateException.class, () -> r.send("a", "b", "Z"));
        r.receive("b", id);
        r.send("a", "b", "Z");
    }
}
