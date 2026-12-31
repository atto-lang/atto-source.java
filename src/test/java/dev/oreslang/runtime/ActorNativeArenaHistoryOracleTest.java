package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** Bounded observed histories of the actual pre-JNI admission/refund implementation. */
@Timeout(60)
final class ActorNativeArenaHistoryOracleTest {
    private static final int[][] ORDERS = {
        {0,1,2}, {0,2,1}, {1,0,2}, {1,2,0}, {2,0,1}, {2,1,0}
    };
    // Zero denotes close; positive values are region admission byte charges.
    private static final int[][] OPERATIONS = {{16,32,0}, {16,0,0}, {16,32,64}};

    private enum Outcome { CLOSED, ADMISSION, ADMISSION_PENDING, REFUND, OK }
    private record Ledger(long charged, int reserves, int probes, int attempts, int refunds) {}
    private record Event(int invoke, int respond, Outcome outcome) {}
    private static final class AdmissionFault extends IllegalArgumentException {}
    private static final class RefundFault extends IllegalStateException {}

    /** Independent serial reference, with one outstanding retryable reservation. */
    private static final class Spec {
        int failures, pending, reserves, probes, attempts, refunds;
        boolean closed;
        Spec(int failures) { this.failures = failures; }
        boolean settle() {
            if (pending == 0) return true;
            attempts++;
            if (failures > 0) { failures--; return false; }
            pending = 0;
            refunds++;
            return true;
        }
        Outcome call(int bytes) {
            if (bytes == 0) {
                closed = true;
                return settle() ? Outcome.OK : Outcome.REFUND;
            }
            if (closed) return Outcome.CLOSED;
            if (!settle()) return Outcome.REFUND;
            reserves++;
            probes++;
            pending = bytes;
            return settle() ? Outcome.ADMISSION : Outcome.ADMISSION_PENDING;
        }
        Ledger ledger() { return new Ledger(pending, reserves, probes, attempts, refunds); }
    }

    private static final class Actual implements AutoCloseable {
        final AtomicLong charged = new AtomicLong();
        final AtomicInteger reserves = new AtomicInteger();
        final AtomicInteger probes = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger refunds = new AtomicInteger();
        final AtomicInteger failures;
        final ActorNativeArena arena;
        Actual(int fail) {
            failures = new AtomicInteger(fail);
            arena = new ActorNativeArena(256, () -> {}, bytes -> {
                reserves.incrementAndGet();
                charged.addAndGet(bytes);
                return () -> {
                    attempts.incrementAndGet();
                    if (failures.getAndUpdate(n -> Math.max(0,n-1)) > 0)
                        throw new RefundFault();
                    charged.addAndGet(-bytes);
                    refunds.incrementAndGet();
                };
            }, bytes -> {
                probes.incrementAndGet();
                throw new AdmissionFault();
            });
        }
        Outcome call(int bytes) {
            try {
                if (bytes == 0) { arena.close(); return Outcome.OK; }
                arena.region(bytes);
                throw new AssertionError("injected admission unexpectedly succeeded");
            } catch (AdmissionFault e) {
                Throwable[] suppressed = e.getSuppressed();
                if (suppressed.length == 0) return Outcome.ADMISSION;
                assertEquals(1, suppressed.length);
                assertInstanceOf(RefundFault.class, suppressed[0]);
                return Outcome.ADMISSION_PENDING;
            } catch (RefundFault e) {
                return Outcome.REFUND;
            } catch (IllegalStateException e) {
                assertEquals("actor native arena is closed", e.getMessage());
                assertTrue(bytes > 0);
                return Outcome.CLOSED;
            }
        }
        Ledger ledger() {
            return new Ledger(charged.get(), reserves.get(), probes.get(), attempts.get(), refunds.get());
        }
        @Override public void close() {
            failures.set(0);
            arena.close();
            assertEquals(0, charged.get());
            assertEquals(reserves.get(), refunds.get());
            Ledger after = ledger();
            arena.close();
            assertEquals(after, ledger(), "repeat close must not refund twice");
        }
    }

    private static boolean matches(int[] ops, int failures, Event[] events, Ledger actual) {
        for (int[] order : ORDERS) {
            boolean valid = true;
            for (int i=0; i<3; i++) for (int j=i+1; j<3; j++)
                if (events[order[j]].respond() < events[order[i]].invoke()) valid = false;
            if (!valid) continue;
            Spec s = new Spec(failures);
            for (int i : order) if (s.call(ops[i]) != events[i].outcome()) valid = false;
            if (valid && s.ledger().equals(actual)) return true;
        }
        return false;
    }

    @Test
    void observedConcurrentHistoriesRefineSerialAccounting() throws Exception {
        int histories = 0;
        int overlaps = 0;
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int[] ops : OPERATIONS) for (int failures=0; failures<4; failures++)
                for (int round=0; round<16; round++) {
                    try (var actual = new Actual(failures)) {
                        var clock = new AtomicInteger();
                        var gate = new CountDownLatch(1);
                        var ready = new CountDownLatch(round%2 == 0 ? 3 : 2);
                        var events = new Event[3];
                        @SuppressWarnings("unchecked")
                        Future<Event>[] tasks = new Future[3];
                        int first = round%2 == 0 ? 0 : 1;
                        if (first == 1) {
                            int start = clock.incrementAndGet();
                            Outcome out = actual.call(ops[0]);
                            events[0] = new Event(start,clock.incrementAndGet(),out);
                        }
                        for (int i=first; i<3; i++) {
                            final int n=i;
                            tasks[i] = pool.submit(() -> {
                                int start = clock.incrementAndGet();
                                ready.countDown();
                                if (!gate.await(5,TimeUnit.SECONDS)) throw new AssertionError("start gate");
                                Outcome out = actual.call(ops[n]);
                                return new Event(start,clock.incrementAndGet(),out);
                            });
                        }
                        try {
                            assertTrue(ready.await(5,TimeUnit.SECONDS));
                        } finally { gate.countDown(); }
                        for (int i=first; i<3; i++) events[i] = tasks[i].get(5,TimeUnit.SECONDS);
                        Ledger observed = actual.ledger();
                        assertTrue(matches(ops,failures,events,observed),
                                "no real-time serial witness: "+Arrays.toString(ops)+
                                " failures="+failures+" events="+Arrays.toString(events)+" ledger="+observed);
                        assertTrue(events[1].invoke() < events[2].respond()
                                && events[2].invoke() < events[1].respond());
                        overlaps++;
                        histories++;
                    }
                }
        }
        assertEquals(192,histories);
        assertEquals(192,overlaps);
        System.out.println("ARENA_HISTORY_ORACLE_PASS histories="+histories+" overlapping="+overlaps);
    }

    @Test
    void oracleRejectsDuplicateRefundAndImpossibleRealTimeOrder() {
        int[] ops = {16,0,0};
        Event[] events = {new Event(1,2,Outcome.ADMISSION_PENDING),
                new Event(3,4,Outcome.OK),new Event(5,6,Outcome.OK)};
        assertTrue(matches(ops,1,events,new Ledger(0,1,1,2,1)));
        assertFalse(matches(ops,1,events,new Ledger(-16,1,1,3,2)));
        Event[] impossible = {new Event(3,4,Outcome.ADMISSION_PENDING),
                new Event(1,2,Outcome.OK),new Event(5,6,Outcome.OK)};
        assertFalse(matches(ops,1,impossible,new Ledger(0,1,1,2,1)));
    }
}
