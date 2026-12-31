package dev.oreslang.runtime;

/** Standalone test of the actual ledger; callback faults occur before side effects. */
public final class ActorChargeLedgerConservation {
    private static final ActorChargeLedger.Kind[] KINDS = ActorChargeLedger.Kind.values();
    private static final RuntimeException FAULT = new RuntimeException("synthetic callback failure");
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        long histories = 0, steps = 0, failures = 0, rejected = 0;
        for (int limit = 0; limit <= 4; limit++) {
            for (int code = 0; code < 27000; code++) {
                ActorChargeLedger ledger = new ActorChargeLedger(limit);
                long[] expected = new long[5], external = {0};
                int digits = code;
                for (int step = 0; step < 3; step++) {
                    int operation = digits % 30;
                    digits /= 30;
                    int kind = operation / 6, mode = operation % 6;
                    boolean reserve = mode == 0 || mode == 1 || mode == 4;
                    boolean fault = mode >= 4;
                    long bytes = mode == 1 || mode == 3 ? 2 : 1;
                    long total = 0;
                    for (long used : expected) total += used;
                    boolean allowed = reserve ? bytes <= limit - total : bytes <= expected[kind];
                    int[] calls = {0};
                    java.util.function.LongConsumer callback = n -> {
                        calls[0]++;
                        check(n == bytes, "callback amount");
                        if (fault) throw FAULT;
                        external[0] += reserve ? n : -n;
                    };
                    try {
                        if (reserve) ledger.reserve(KINDS[kind], bytes, callback);
                        else ledger.release(KINDS[kind], bytes, callback);
                        check(allowed && !fault, "unexpected success");
                        expected[kind] += reserve ? bytes : -bytes;
                    } catch (RuntimeException failure) {
                        if (!allowed) {
                            check(failure instanceof IllegalStateException && failure != FAULT, "wrong rejection");
                            rejected++;
                        } else {
                            check(fault && failure == FAULT, "wrong callback fault");
                            failures++;
                        }
                    }
                    check(calls[0] == (allowed ? 1 : 0), "callback count");
                    long sum = 0;
                    for (int i = 0; i < expected.length; i++) {
                        check(ledger.used(KINDS[i]) == expected[i], "kind balance");
                        sum += expected[i];
                    }
                    check(ledger.remaining() == limit - sum && external[0] == sum, "conservation");
                    steps++;
                }
                histories++;
            }
        }
        ActorChargeLedger max = new ActorChargeLedger(Long.MAX_VALUE);
        max.reserve(KINDS[0], Long.MAX_VALUE, n -> check(n == Long.MAX_VALUE, "max charge"));
        max.reserve(KINDS[1], 0, n -> check(n == 0, "zero charge"));
        try {
            max.reserve(KINDS[1], 1, n -> { throw new AssertionError("overflow callback"); });
            throw new AssertionError("overflow admitted");
        } catch (IllegalStateException expected) { }
        max.release(KINDS[0], Long.MAX_VALUE, n -> check(n == Long.MAX_VALUE, "max refund"));
        check(max.remaining() == Long.MAX_VALUE && max.used(KINDS[0]) == 0, "max restore");
        check(histories == 135000 && steps == 405000, "inventory");
        System.out.printf("ACTUAL_LEDGER_CONSERVATION_PASS histories=%d steps=%d callback_faults=%d rejected=%d%n", histories, steps, failures, rejected);
    }
}
