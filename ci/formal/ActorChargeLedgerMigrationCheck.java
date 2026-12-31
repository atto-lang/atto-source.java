package dev.oreslang.runtime;

import java.util.concurrent.atomic.AtomicLong;

/** Executed ledger contract for overlapping old and candidate heap charges. */
public final class ActorChargeLedgerMigrationCheck {
    private static final ActorChargeLedger.Kind HEAP = ActorChargeLedger.Kind.HEAP;
    private static final ActorChargeLedger.Kind OUTPUT = ActorChargeLedger.Kind.OUTPUT;
    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("migration accounting invariant");
    }
    private static void rejected(Runnable operation) {
        try { operation.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) {
        int cases = 0, accepted = 0, refused = 0, rollbacks = 0, commits = 0;
        for (int limit = 1; limit <= 12; limit++) {
            for (int old = 0; old <= limit; old++) {
                for (int output = 0; output <= limit - old; output++) {
                    for (int fresh = 0; fresh <= limit + 1; fresh++) {
                        for (boolean commit : new boolean[] {false, true}) {
                            var ledger = new ActorChargeLedger(limit);
                            var global = new AtomicLong();
                            ledger.reserve(HEAP, old, global::addAndGet);
                            ledger.reserve(OUTPUT, output, global::addAndGet);
                            final int candidate = fresh;
                            if (fresh > limit - old - output) {
                                rejected(() -> ledger.reserve(HEAP, candidate, global::addAndGet));
                                require(ledger.used(HEAP) == old);
                                refused++;
                            } else {
                                ledger.reserve(HEAP, fresh, global::addAndGet);
                                require(ledger.used(HEAP) == old + fresh);
                                ledger.release(HEAP, commit ? old : fresh, n -> global.addAndGet(-n));
                                require(ledger.used(HEAP) == (commit ? fresh : old));
                                accepted++;
                                if (commit) commits++; else rollbacks++;
                            }
                            require(ledger.used(OUTPUT) == output);
                            require(global.get() == ledger.used(HEAP) + output);
                            require(ledger.remaining() + global.get() == limit);
                            ledger.release(HEAP, ledger.used(HEAP), n -> global.addAndGet(-n));
                            require(global.get() == output);
                            ledger.release(OUTPUT, output, n -> global.addAndGet(-n));
                            require(global.get() == 0 && ledger.remaining() == limit);
                            cases++;
                        }
                    }
                }
            }
        }
        var ledger = new ActorChargeLedger(3);
        var global = new AtomicLong();
        ledger.reserve(HEAP, 2, global::addAndGet);
        ledger.reserve(HEAP, 1, global::addAndGet);
        rejected(() -> ledger.release(HEAP, 1, n -> { throw new IllegalStateException("refund not committed"); }));
        require(global.get() == 3 && ledger.remaining() == 0);
        ledger.release(HEAP, 1, n -> global.addAndGet(-n));
        require(global.get() == 2 && ledger.remaining() == 1);
        System.out.printf("cases=%d admitted=%d rejected=%d commits=%d rollbacks=%d refundRetry=PASS%n",
                cases, accepted, refused, commits, rollbacks);
    }
}
