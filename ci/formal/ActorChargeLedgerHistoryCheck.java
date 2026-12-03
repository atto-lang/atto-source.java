package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Real ledger histories, with a synthetic bounded runtime counter. */
public final class ActorChargeLedgerHistoryCheck {
    private static final ActorChargeLedger.Kind[] K = ActorChargeLedger.Kind.values();
    private record Op(int actor, int kind, int delta) { }
    private record Event(Op op, long begin, long end, boolean ok) { }
    private static final class Global {
        private final int cap;
        private long used;
        Global(int cap) { this.cap = cap; }
        synchronized void reserve(long n) {
            if (n > cap - used) throw new IllegalStateException("global cap");
            used += n;
        }
        synchronized void release(long n) {
            if (n > used) throw new AssertionError("global underflow");
            used -= n;
        }
        synchronized long used() { return used; }
    }
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("ledger history mismatch");
    }
    private static boolean matches(Event[] es, int mask, int[][] state, int[][] end, int cap, int global) {
        if (mask == (1 << es.length) - 1) return java.util.Arrays.deepEquals(state, end);
        for (int i = 0; i < es.length; i++) {
            if ((mask & (1 << i)) != 0) continue;
            var e = es[i];
            boolean ready = true;
            for (int j = 0; j < es.length; j++) {
                if ((mask & (1 << j)) == 0 && es[j].end() < e.begin()) ready = false;
            }
            if (!ready) continue;
            var o = e.op();
            int[] row = state[o.actor()];
            int own = java.util.Arrays.stream(row).sum();
            int all = java.util.Arrays.stream(state[0]).sum() + java.util.Arrays.stream(state[1]).sum();
            boolean ok = o.delta() > 0 ? own + o.delta() <= cap && all + o.delta() <= global
                    : row[o.kind()] + o.delta() >= 0;
            if (ok != e.ok()) continue;
            if (ok) row[o.kind()] += o.delta();
            boolean found = matches(es, mask | (1 << i), state, end, cap, global);
            if (ok) row[o.kind()] -= o.delta();
            if (found) return true;
        }
        return false;
    }
    private static int[][] initial(int kind) {
        int[][] state = new int[2][K.length];
        state[0][kind] = 1; state[1][kind] = 1;
        return state;
    }
    public static void main(String[] args) throws Exception {
        final int rounds = 1200;
        long events = 0, overlaps = 0, accepted = 0, rejected = 0;
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int r = 0; r < rounds; r++) {
                int cap = 2 + r % 3, globalCap = 2 + r % 4, kind = r % K.length;
                var global = new Global(globalCap);
                var ledgers = new ActorChargeLedger[] {new ActorChargeLedger(cap), new ActorChargeLedger(cap)};
                for (var ledger : ledgers) ledger.reserve(K[kind], 1, global::reserve);
                Op[] ops = {new Op(0, kind, -1), new Op(1, kind, -1),
                        new Op(r % 2, (kind + 1) % K.length, 1 + r % 3),
                        new Op((r + 1) % 2, (kind + 2) % K.length, 1 + (r / 3) % 3)};
                var clock = new AtomicLong();
                var gate = new CountDownLatch(1);
                var entered = new CountDownLatch(4);
                var tasks = new ArrayList<Future<Event>>();
                for (var op : ops) tasks.add(pool.submit(() -> {
                    if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    long begin = clock.incrementAndGet();
                    entered.countDown();
                    if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("entry timeout");
                    boolean ok = true;
                    try {
                        if (op.delta() > 0) ledgers[op.actor()].reserve(K[op.kind()], op.delta(), global::reserve);
                        else ledgers[op.actor()].release(K[op.kind()], -op.delta(), global::release);
                    } catch (IllegalStateException denied) { ok = false; }
                    return new Event(op, begin, clock.incrementAndGet(), ok);
                }));
                gate.countDown();
                Event[] es = new Event[4];
                for (int i = 0; i < es.length; i++) {
                    es[i] = tasks.get(i).get(10, TimeUnit.SECONDS);
                    if (es[i].ok()) accepted++; else rejected++;
                }
                for (int i = 0; i < es.length; i++) for (int j = i + 1; j < es.length; j++) {
                    if (es[i].begin() < es[j].end() && es[j].begin() < es[i].end()) overlaps++;
                }
                int[][] end = new int[2][K.length];
                long sum = 0;
                for (int a = 0; a < 2; a++) {
                    int own = 0;
                    for (int k = 0; k < K.length; k++) {
                        end[a][k] = Math.toIntExact(ledgers[a].used(K[k])); own += end[a][k];
                    }
                    require(own + ledgers[a].remaining() == cap); sum += own;
                }
                require(sum == global.used() && sum <= globalCap);
                require(matches(es, 0, initial(kind), end, cap, globalCap));
                // Control: impossible observation (extra category charge).
                end[0][kind]++;
                require(!matches(es, 0, initial(kind), end, cap, globalCap));
                events += es.length;
            }
        }
        require(accepted > 0 && rejected > 0 && overlaps == 6L * rounds);
        System.out.printf("HISTORY_PASS rounds=%d events=%d overlapPairs=%d controls=%d accepted=%d rejected=%d%n",
                rounds, events, overlaps, rounds, accepted, rejected);
    }
}
