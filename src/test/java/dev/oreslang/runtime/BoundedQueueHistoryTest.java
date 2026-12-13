package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Actual JVM histories, checked against an independent sequential specification. */
final class BoundedQueueHistoryTest {
    private record Event(String op, long start, long end, String result) {}
    private record Model(String decision, boolean seed, boolean payload, boolean closed) {}
    private record Step(Model state, String result) {}
    private static Step step(Model s, String op) {
        return switch (op) {
            case "cancel" -> s.decision.equals("pending")
                ? new Step(new Model("cancel", s.seed, false, s.closed), "true")
                : new Step(s, "false");
            case "close" -> s.closed ? new Step(s, "false")
                : new Step(new Model(s.decision.equals("pending") ? "close" : s.decision,
                    s.seed, s.payload, true), "true");
            case "read" -> {
                if (s.seed) {
                    boolean admit = s.decision.equals("pending") && !s.closed;
                    yield new Step(new Model(admit ? "admit" : s.decision, false,
                        s.payload || admit, s.closed), "seed");
                }
                if (s.payload) yield new Step(new Model(s.decision, false, false, s.closed), "payload");
                yield new Step(s, s.closed ? "closed" : "empty");
            }
            default -> throw new AssertionError(op);
        };
    }
    private static boolean linearizes(List<Event> es, int mask, Model state, String decision, String drain) {
        if (mask == (1 << es.size()) - 1) {
            if (!state.decision.equals(decision)) return false;
            String remaining = (state.seed ? "seed," : "") + (state.payload ? "payload," : "");
            return remaining.equals(drain);
        }
        for (int i = 0; i < es.size(); i++) {
            if ((mask & (1 << i)) != 0) continue;
            Event e = es.get(i);
            boolean ready = true;
            for (int j = 0; j < es.size(); j++)
                if ((mask & (1 << j)) == 0 && es.get(j).end < e.start) ready = false;
            if (!ready) continue;
            Step next = step(state, e.op);
            if (next.result.equals(e.result) && linearizes(es, mask | (1 << i), next.state, decision, drain)) return true;
        }
        return false;
    }
    private static Event run(String op, AtomicLong clock, CyclicBarrier barrier, Callable<String> action) throws Exception {
        long start = clock.incrementAndGet();
        // Include the invocation gate in the recorded client operation interval.
        // Internal commit/publication overlap is separately forced in BoundedQueueForcedHistoryTest.
        barrier.await(5, TimeUnit.SECONDS);
        String result = action.call();
        return new Event(op, start, clock.incrementAndGet(), result);
    }
    private static String read(BoundedQueueRuntime<Object> q, Object seed, Object payload) {
        var r = q.tryPop();
        return switch (r.status()) {
            case EMPTY -> "empty";
            case CLOSED_DRAINED -> "closed";
            case VALUE -> { assertTrue(r.value() == seed || r.value() == payload); yield r.value() == seed ? "seed" : "payload"; }
        };
    }
    @Test @Timeout(45)
    void competingCancelCloseAndReadHistories() throws Exception {
        int overlaps = 0;
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 240; i++) {
                var q = new BoundedQueueRuntime<Object>(1);
                Object seed = new Object(), payload = new Object();
                assertEquals(BoundedQueueRuntime.PushStatus.ADMITTED, q.tryPush(seed, q.newTicket()).status());
                var ticket = q.newTicket();
                var push = q.pushAsync(payload, ticket);
                assertFalse(push.isDone());
                AtomicLong clock = new AtomicLong();
                CyclicBarrier barrier = new CyclicBarrier(4);
                var tasks = new ArrayList<Future<Event>>();
                List<String> ops = new ArrayList<>(List.of("cancel", "cancel", "close", "read"));
                java.util.Collections.rotate(ops, i % 4);
                for (String op : ops) tasks.add(pool.submit(() -> {
                    return run(op, clock, barrier, () -> switch (op) {
                        case "cancel" -> Boolean.toString(ticket.cancel());
                        case "close" -> Boolean.toString(q.closeQueue());
                        case "read" -> read(q, seed, payload);
                        default -> throw new AssertionError(op);
                    });
                }));
                List<Event> events = new ArrayList<>();
                for (var task : tasks) events.add(task.get(5, TimeUnit.SECONDS));
                for (int j = 0; j < events.size(); j++) for (int k = j + 1; k < events.size(); k++)
                    if (events.get(j).start < events.get(k).end && events.get(k).start < events.get(j).end) overlaps++;
                var receipt = push.get(5, TimeUnit.SECONDS);
                String decision = switch (receipt.status()) {
                    case ADMITTED -> { assertNull(receipt.rejectedValue()); yield "admit"; }
                    case CANCELLED -> { assertSame(payload, receipt.rejectedValue()); yield "cancel"; }
                    case CLOSED -> { assertSame(payload, receipt.rejectedValue()); yield "close"; }
                    default -> throw new AssertionError(receipt);
                };
                StringBuilder drain = new StringBuilder();
                for (int j = 0; j < 3; j++) {
                    String result = read(q, seed, payload);
                    if (result.equals("closed")) break;
                    assertNotEquals("empty", result);
                    drain.append(result).append(',');
                }
                assertEquals("closed", read(q, seed, payload));
                assertTrue(ticket.isSettled());
                assertEquals(0, q.pendingRegistrations());
                assertTrue(linearizes(events, 0, new Model("pending", true, false, false),
                    decision, drain.toString()), () -> events + " decision=" + decision + " drain=" + drain);
            }
        }
        assertEquals(240 * 6, overlaps, "all four invocation intervals must overlap");
        System.out.println("QUEUE_HISTORY_PASS histories=240 operations=960 overlapping_invocation_pairs=" + overlaps);
    }
    @Test void checkerRejectsImpossibleHistories() {
        var initial = new Model("pending", true, false, false);
        assertFalse(linearizes(List.of(new Event("cancel",1,2,"true"),new Event("cancel",3,4,"true")),0,initial,"cancel","seed,"));
        assertFalse(linearizes(List.of(new Event("read",1,2,"seed"),new Event("cancel",3,4,"true")),0,initial,"cancel",""));
        assertFalse(linearizes(List.of(new Event("close",1,2,"true"),new Event("read",3,4,"payload")),0,initial,"close",""));
        assertFalse(linearizes(List.of(new Event("close",1,2,"true")),0,initial,"close","seed,payload,"));
        assertTrue(linearizes(List.of(new Event("read",1,2,"seed"),new Event("cancel",3,4,"false"),new Event("close",5,6,"true")),0,initial,"admit","payload,"));
    }
}
