import dev.oreslang.runtime.SourceCooperationQuantum;
import java.math.BigInteger;
import java.util.SplittableRandom;
import java.util.function.LongSupplier;

/** Sequential public-API differential test; no scheduler concurrency claim. */
public final class SourceQuantumRefinementProbe {
    private static final long LIMIT = 2_000_000L;
    private static long transitions, tickets, requests, clockReads;
    private static final class Clock implements LongSupplier {
        long now, reads;
        public long getAsLong() { reads++; return now; }
    }
    private static final class Oracle {
        final int cap;
        long total, startEdge, startTime, lastCooperate, reads = 1;
        boolean ticket, pending, acknowledged;
        Oracle(int cap, long now) { this.cap = cap; startTime = lastCooperate = now; }
        long count() { return total - startEdge; }
        boolean exit() { return pending || (!acknowledged && count() >= cap); }
        static long elapsed(long now, long then) {
            BigInteger d = BigInteger.valueOf(now).subtract(BigInteger.valueOf(then));
            return d.signum() < 0 || d.bitLength() > 63 ? Long.MAX_VALUE : d.longValueExact();
        }
    }
    private static final class Case {
        final Clock clock = new Clock();
        final Oracle o;
        final SourceCooperationQuantum q;
        Case(int cap, long initial) {
            clock.now = initial; o = new Oracle(cap, initial);
            q = new SourceCooperationQuantum(clock, cap, LIMIT);
            verify();
        }
        void equal(long actual, long expected, String name) {
            if (actual != expected) throw new AssertionError(name + " cap=" + o.cap + " step=" + transitions + " actual=" + actual + " expected=" + expected);
        }
        void equal(boolean actual, boolean expected, String name) { equal(actual ? 1 : 0, expected ? 1 : 0, name); }
        void verify() {
            equal(q.completedBackedgesThisDispatch(), o.count(), "count");
            equal(q.hasPendingHandoff(), o.pending, "pending");
            equal(q.pendingHandoffOnNoYieldExit(), o.exit(), "exit observation");
            equal(clock.reads, o.reads, "clock reads");
        }
        void step(int action, long now) {
            clock.now = now; transitions++;
            switch (action) {
                case 0 -> {
                    o.total++; o.ticket = o.total % 128 == 0;
                    equal(q.completedBackedgeNeedsCheck(), o.ticket, "poll ticket");
                    if (o.ticket) tickets++;
                }
                case 1 -> {
                    o.pending = o.exit(); o.acknowledged = false;
                    o.startEdge = o.total; o.startTime = now; o.ticket = false; o.reads++;
                    q.beginDispatch();
                }
                case 2, 3 -> {
                    boolean expected = false;
                    if (o.ticket) {
                        o.ticket = false;
                        expected = o.pending || action == 3 || o.count() >= o.cap;
                        if (!expected) { o.reads++; expected = Oracle.elapsed(now, o.startTime) >= LIMIT; }
                        o.pending |= expected;
                    }
                    equal(action == 2 ? q.shouldCooperateAtCheck() : q.shouldCooperateAtCheck(true), expected, "handoff check");
                    if (expected) requests++;
                }
                case 4 -> {
                    o.lastCooperate = now; o.ticket = o.pending = false; o.acknowledged = true; o.reads++;
                    q.recordedCooperate();
                }
                case 5 -> {
                    o.reads++; equal(q.timeSinceLastCooperateNanos(), Oracle.elapsed(now, o.lastCooperate), "cooperation time");
                }
                case 6 -> equal(q.pendingHandoffOnNoYieldExit(), o.exit(), "no-yield read");
                default -> throw new AssertionError("invalid action");
            }
            verify();
        }
    }
    public static void main(String[] args) {
        long[] times = {Long.MIN_VALUE, -1, 0, 1, LIMIT - 1, LIMIT, LIMIT + 1, Long.MAX_VALUE};
        for (int cap : new int[] {128, 129, 512, 65536}) {
            for (long initial : times) {
                Case c = new Case(cap, initial);
                for (int i = 0; i < cap + 128; i++) c.step(0, initial);
                c.step(2, initial); c.step(3, initial); c.step(6, initial);
                c.step(1, initial); c.step(4, initial); c.step(1, initial);
                // Exercise a carried phase and both consumed and discarded tickets.
                for (int i = 0; i < 127; i++) c.step(0, initial);
                c.step(1, initial);
                for (int i = 0; i < 257; i++) { c.step(0, initial); c.step(2, initial); c.step(3, initial); }
                for (long now : times) {
                    c.step(1, initial);
                    for (int i = 0; i < 128; i++) c.step(0, now);
                    c.step(2, now); c.step(2, now); c.step(5, now); c.step(4, now);
                }
                SplittableRandom r = new SplittableRandom(0x492bL + cap + initial);
                for (int i = 0; i < 50_000; i++) {
                    int draw = r.nextInt(100);
                    int action = draw < 87 ? 0 : draw < 90 ? 1 : draw < 94 ? 2 : draw < 96 ? 3 : draw < 97 ? 4 : draw < 98 ? 5 : 6;
                    c.step(action, times[r.nextInt(times.length)]);
                }
                clockReads += c.clock.reads;
            }
        }
        System.out.printf("SOURCE_QUANTUM_PUBLIC_API_REFINEMENT transitions=%d tickets=%d requests=%d clock_reads=%d%n", transitions, tickets, requests, clockReads);
    }
}
