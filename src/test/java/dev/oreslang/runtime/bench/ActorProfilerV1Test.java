package dev.oreslang.runtime.bench;

import dev.oreslang.runtime.bench.ActorProfilerV1.BudgetVerdict;
import dev.oreslang.runtime.bench.ActorProfilerV1.CostLedger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ActorProfilerV1Test {
    @Test
    void histogramPercentilesAreWithinRelativeErrorBound() {
        var h = new LatencyHistogramV1(7);
        for (long v = 1; v <= 1_000_000; v++) h.record(v);
        for (double q : new double[]{.5, .9, .99, .999}) {
            long exact = (long) Math.ceil(q * 1_000_000);
            long got = h.percentile(q);
            assertTrue(got >= exact && got <= exact * (1 + 1.0 / 128) + 1, q + " -> " + got + " vs " + exact);
        }
        assertEquals(1_000_000, h.max());
        assertEquals(1, h.min());
        assertEquals(1_000_000, h.percentile(1.0));
        assertEquals(500_000.5, h.mean(), 1e-6);
    }

    @Test
    void smallValuesAreExactAndMergeEqualsCombined() {
        var a = new LatencyHistogramV1();
        var b = new LatencyHistogramV1();
        var both = new LatencyHistogramV1();
        for (long v = 0; v < 128; v++) { a.record(v); both.record(v); }
        for (long v = 5_000; v < 9_000; v += 7) { b.record(v); both.record(v); }
        assertEquals(63, a.percentile(.5), "values below 2^precision are exact");
        a.merge(b);
        for (double q : new double[]{0, .25, .5, .75, .99, 1}) assertEquals(both.percentile(q), a.percentile(q));
        assertEquals(both.count(), a.count());
        assertThrows(IllegalArgumentException.class, () -> a.merge(new LatencyHistogramV1(5)));
        assertThrows(IllegalArgumentException.class, () -> a.record(-1));
        assertEquals(Long.MAX_VALUE, recordMax().max());
    }

    private static LatencyHistogramV1 recordMax() {
        var h = new LatencyHistogramV1();
        h.record(Long.MAX_VALUE);
        assertEquals(Long.MAX_VALUE, h.percentile(.5));
        return h;
    }

    @Test
    void allocationBudgetsCatchAllocatingCode() {
        Assumptions.assumeTrue(ActorProfilerV1.allocationTrackingSupported(), "JVM lacks per-thread allocation counters");
        var heavy = ActorProfilerV1.withinBudget(1 << 20, () -> {
            byte[][] keep = new byte[16][];
            for (int i = 0; i < keep.length; i++) keep[i] = new byte[1 << 20];
            if (keep[15].length == 0) throw new AssertionError();
        });
        assertEquals(BudgetVerdict.EXCEEDED, heavy.verdict());
        assertTrue(heavy.allocated() >= 16L << 20, "measured " + heavy.allocated());
        long[] sink = new long[1];
        var light = ActorProfilerV1.withinBudget(64 * 1024, () -> { for (int i = 0; i < 1000; i++) sink[0] += i; });
        assertEquals(BudgetVerdict.WITHIN, light.verdict(), "measured " + light.allocated());
    }

    @Test
    void ledgerAttributesMailboxLatencyAndCostPerActor() {
        AtomicLong now = new AtomicLong();
        CostLedger ledger = new CostLedger(16, now::get);
        for (long m = 1; m <= 100; m++) {
            ledger.enqueued(m);
            now.addAndGet(m % 10 == 0 ? 5_000 : 100); // every 10th message waits long
            String actor = m % 2 == 0 ? "busy" : "idle";
            ledger.turn(actor, m, () -> now.addAndGet(actor.equals("busy") ? 50 : 5));
        }
        assertEquals(50, ledger.get("busy").turns());
        assertEquals(5_000, ledger.get("busy").mailboxLatency().percentile(.99));
        assertEquals(100, ledger.get("idle").mailboxLatency().percentile(.99), "odd ids never wait long");
        assertEquals(50, ledger.get("busy").turnNanos().max());
        List<CostLedger.ActorCost> worst = ledger.top(1, CostLedger.BY_MAILBOX_P99);
        assertEquals("busy", worst.getFirst().actor);
        assertThrows(IllegalStateException.class, () -> ledger.turn("x", 999, () -> { }));
        ledger.enqueued(500);
        assertThrows(IllegalStateException.class, () -> ledger.enqueued(500));
    }

    @Test
    void ledgerIsBoundedAndChargesFailedTurns() {
        AtomicLong now = new AtomicLong();
        CostLedger ledger = new CostLedger(1, now::get);
        ledger.enqueued(1);
        assertThrows(RuntimeException.class, () -> ledger.turn("a", 1, () -> { throw new RuntimeException("crash"); }));
        assertEquals(1, ledger.get("a").turns(), "a crashed turn is still accounted");
        ledger.enqueued(2);
        assertThrows(IllegalStateException.class, () -> ledger.turn("b", 2, () -> { }));
    }

    @Test
    void benchExcludesWarmupAndRecordsEveryIteration() {
        AtomicLong clock = new AtomicLong();
        int[] runs = {0};
        var r = ActorProfilerV1.bench("tick", 5, 20, () -> { runs[0]++; clock.addAndGet(runs[0] <= 5 ? 1_000_000 : 10); }, clock::get);
        assertEquals(25, runs[0]);
        assertEquals(20, r.nanosPerOp().count());
        assertEquals(10, r.nanosPerOp().max(), "warmup cost never reported");
        assertThrows(IllegalArgumentException.class, () -> ActorProfilerV1.bench("x", -1, 1, () -> { }));
        assertThrows(IllegalArgumentException.class, () -> ActorProfilerV1.bench("x", 0, 0, () -> { }));
    }

    @Test
    void largeLatenciesDoNotOverflowMeanAndMerge() {
        var a = recordMax();
        var b = recordMax();
        a.merge(b);
        assertEquals(2, a.count());
        assertEquals((double) Long.MAX_VALUE, a.mean(), 0);
        assertEquals(Long.MAX_VALUE, a.percentile(.99));
    }

    @Test
    void pendingAdmissionBoundAndRejectionPreserveAccounting() {
        CostLedger ledger = new CostLedger(1, 1, () -> 0L);
        ledger.enqueued(1);
        assertThrows(IllegalStateException.class, () -> ledger.enqueued(2));
        ledger.turn("a", 1, () -> {});
        ledger.enqueued(2);
        assertThrows(IllegalStateException.class, () -> ledger.turn("b", 2, () -> {}));
        ledger.turn("a", 2, () -> {});
        assertEquals(2, ledger.get("a").turns());
        ledger.enqueued(3);
        assertTrue(ledger.cancelled(3));
        ledger.enqueued(4);
        assertThrows(IllegalArgumentException.class, () -> ActorProfilerV1.bench("x", 10_000_001, 1, () -> {}));
    }
}
