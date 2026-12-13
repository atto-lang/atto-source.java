package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded history checker for actual logical accounting, not physical reclamation. */
public final class ActorChargeLedgerLinearizability {
    private static final int[][] ORDERS = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
    private static final ActorChargeLedger.Kind[] KINDS = ActorChargeLedger.Kind.values();
    private static final int OK = 0, DENIED = 1, FAULT = 2;
    private static final RuntimeException INJECTED = new RuntimeException("pre-effect fault");
    private record Op(int kind, boolean reserve, int amount, boolean fault) {}
    private record Observation(long start, long end, int result, int callbacks) {}
    private static Op decode(int digit, int first, int second) {
        int mode = digit % 6;
        return new Op(digit < 6 ? first : second, mode == 0 || mode == 1 || mode == 4,
                mode == 1 || mode == 3 ? 2 : 1, mode >= 4);
    }
    private static boolean legal(int[] order, Op[] ops, Observation[] observed, long[] initial, long[] end, long external) {
        long[] state = initial.clone();
        for (int i = 0; i < 3; i++) {
            int index = order[i];
            for (int j = i + 1; j < 3; j++) {
                if (observed[order[j]].end < observed[index].start) return false;
            }
            Op op = ops[index];
            long total = Arrays.stream(state).sum();
            boolean allowed = op.reserve ? op.amount <= 2 - total : op.amount <= state[op.kind];
            int result = !allowed ? DENIED : op.fault ? FAULT : OK;
            if (observed[index].result != result || observed[index].callbacks != (allowed ? 1 : 0)) return false;
            if (result == OK) state[op.kind] += op.reserve ? op.amount : -op.amount;
        }
        return Arrays.equals(state, end) && Arrays.stream(state).sum() == external;
    }
    private static boolean linearizable(Op[] ops, Observation[] observed, long[] initial, long[] end, long external) {
        for (int[] order : ORDERS) if (legal(order, ops, observed, initial, end, external)) return true;
        return false;
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static Observation run(ActorChargeLedger ledger, Op op, AtomicLong clock, AtomicLong external) {
        long start = clock.incrementAndGet();
        int[] calls = {0};
        java.util.function.LongConsumer effect = n -> {
            calls[0]++;
            check(n == op.amount, "callback amount");
            if (op.fault) throw INJECTED;
            external.addAndGet(op.reserve ? n : -n);
        };
        int result = OK;
        try {
            if (op.reserve) ledger.reserve(KINDS[op.kind], op.amount, effect);
            else ledger.release(KINDS[op.kind], op.amount, effect);
        } catch (RuntimeException ex) {
            if (ex == INJECTED) result = FAULT;
            else if (ex instanceof IllegalStateException) result = DENIED;
            else throw ex;
        }
        return new Observation(start, clock.incrementAndGet(), result, calls[0]);
    }
    private static void negativeControls() {
        Op[] ops = {new Op(0,true,2,false),new Op(0,true,2,false),new Op(1,false,1,false)};
        Observation[] observed = {new Observation(1,4,OK,1),new Observation(2,5,OK,1),new Observation(3,6,DENIED,0)};
        check(!linearizable(ops, observed, new long[5], new long[]{4,0,0,0,0}, 4), "overadmission control");
        ops = new Op[]{new Op(0,true,1,false),new Op(0,false,1,false),new Op(1,true,1,true)};
        observed = new Observation[]{new Observation(3,4,OK,1),new Observation(1,2,OK,1),new Observation(5,6,FAULT,1)};
        check(!linearizable(ops, observed, new long[5], new long[5], 0), "real-time control");
        observed = new Observation[]{new Observation(1,2,OK,1),new Observation(3,4,OK,1),new Observation(5,6,FAULT,0)};
        check(!linearizable(ops, observed, new long[5], new long[5], 0), "callback control");
        observed[2] = new Observation(5,6,FAULT,1);
        check(linearizable(ops, observed, new long[5], new long[5], 0), "positive control");
    }
    public static void main(String[] args) throws Exception {
        negativeControls();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        int histories = 0;
        try {
            for (int seed = 0; seed < 3; seed++) {
                for (int code = 0; code < 1728; code++) {
                    int first = code % 5, second = (first + 1) % 5;
                    long[] initial = new long[5];
                    if (seed == 1) initial[first] = 1;
                    if (seed == 2) { initial[first] = 1; initial[second] = 1; }
                    ActorChargeLedger ledger = new ActorChargeLedger(2);
                    AtomicLong external = new AtomicLong(), clock = new AtomicLong();
                    for (int i = 0; i < 5; i++) if (initial[i] != 0) ledger.reserve(KINDS[i], initial[i], external::addAndGet);
                    Op[] ops = {decode(code % 12, first, second), decode(code / 12 % 12, first, second), decode(code / 144, first, second)};
                    CyclicBarrier start = new CyclicBarrier(3);
                    @SuppressWarnings("unchecked") Future<Observation>[] tasks = (Future<Observation>[]) new Future<?>[3];
                    for (int i = 0; i < 3; i++) {
                        Op op = ops[i];
                        tasks[i] = pool.submit(() -> { start.await(10, TimeUnit.SECONDS); return run(ledger, op, clock, external); });
                    }
                    Observation[] observed = new Observation[3];
                    for (int i = 0; i < 3; i++) observed[i] = tasks[i].get(10, TimeUnit.SECONDS);
                    long[] end = new long[5];
                    for (int i = 0; i < 5; i++) end[i] = ledger.used(KINDS[i]);
                    check(ledger.remaining() == 2 - Arrays.stream(end).sum(), "remaining mismatch");
                    check(linearizable(ops, observed, initial, end, external.get()), "nonlinearizable seed=" + seed + " code=" + code);
                    histories++;
                }
            }
        } finally {
            pool.shutdownNow();
            check(pool.awaitTermination(15, TimeUnit.SECONDS), "workers did not exit");
        }
        check(histories == 5184, "inventory");
        System.out.println("ACTUAL_LEDGER_LINEARIZABILITY_PASS histories=5184 operations=15552 negative_controls=3 positive_controls=1");
    }
}
