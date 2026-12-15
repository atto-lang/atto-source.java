package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Actual ledger, bounded serial refinement and deterministic release-phase race. */
public final class ActorContinuationLedgerRefinement {
    private static final ActorContinuationLedger.Lane ORDINARY = ActorContinuationLedger.Lane.ORDINARY;
    private static final ActorContinuationLedger.Lane SOURCE = ActorContinuationLedger.Lane.SOURCE_TASK;
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void same(long expected, long actual, String field) {
        require(expected == actual, field + ": expected " + expected + ", actual " + actual);
    }
    private static final class DropFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
    private static final class Model {
        final boolean[] queued = {true, true};
        final int[] called = {0, 0}, dropped = {0, 0};
        final boolean[] fails;
        boolean ordinarySealed, allSealed, quarantined;
        int debt;
        Model(int mask) { fails = new boolean[]{(mask & 1) != 0, (mask & 2) != 0}; }
        int step(int op) {
            if (op == 4 || op == 5) {
                ordinarySealed = true;
                if (op == 5) allSealed = true;
                return 0;
            }
            int id = op % 2;
            boolean run = op < 2;
            if (!queued[id]) return run ? 1 : 0;
            queued[id] = false;
            if (run && !allSealed && (id == 1 || (!ordinarySealed && !quarantined))) called[id]++;
            dropped[id]++;
            if (fails[id]) { debt++; quarantined = true; return 2; }
            return 0;
        }
        int pending() { return (queued[0] ? 1 : 0) + (queued[1] ? 1 : 0); }
        boolean admits(boolean source) {
            return !quarantined && !allSealed && (source || !ordinarySealed) && pending() + debt < 2;
        }
        boolean ready() { return allSealed && debt == 0 && pending() == 0; }
    }
    private static int runOp(ActorContinuationLedger ledger, ActorContinuationLedger.Admission[] receipts, int op) {
        try {
            switch (op) {
                case 0, 1 -> receipts[op].run();
                case 2, 3 -> receipts[op-2].close();
                case 4 -> ledger.sealOrdinary();
                case 5 -> ledger.sealAll();
                default -> throw new AssertionError("invalid operation");
            }
            return 0;
        } catch (DropFailure e) { return 2; }
        catch (IllegalStateException e) {
            require(e.getMessage().contains("receipt replay"), "unexpected rejection: " + e);
            return 1;
        }
    }
    private static void observe(ActorContinuationLedger ledger, Model m, int[] called, int[] dropped, int seq) {
        var s = ledger.snapshot();
        same(m.ordinarySealed ? 2 : 1, s.generation(), "generation");
        same(seq, s.lastSequence(), "sequence");
        same(m.pending(), s.queued(), "queued");
        same(m.debt, s.running(), "quarantine debt");
        require(ledger.hasReleaseFailure() == m.quarantined, "failure state");
        require(ledger.retirementReady() == m.ready(), "retirement readiness");
        for (int i=0; i<2; i++) { same(m.called[i], called[i], "callback"); same(m.dropped[i], dropped[i], "drop"); }
    }
    private static void await(CountDownLatch latch) {
        try { require(latch.await(5, TimeUnit.SECONDS), "latch timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    private static void blockedRelease(boolean fail) throws Exception {
        var ledger = new ActorContinuationLedger(2);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var outcome = new AtomicReference<Throwable>();
        var first = ledger.admit(ORDINARY, () -> {}, () -> {
            entered.countDown(); await(finish); if (fail) throw new DropFailure();
        });
        var other = ledger.admit(SOURCE, () -> {});
        var worker = new Thread(() -> {
            try { first.run(); } catch (Throwable e) { outcome.set(e); }
        });
        worker.setDaemon(true);
        worker.start();
        try {
            await(entered);
            same(1, ledger.snapshot().running(), "physical release running");
            same(1, ledger.snapshot().queued(), "peer queued");
            first.close();
            ledger.sealOrdinary();
            other.run();
            ledger.sealAll();
            same(1, ledger.snapshot().running(), "foreign close cannot release");
            require(!ledger.retirementReady(), "retired before release returned");
        } finally { finish.countDown(); worker.join(5000); }
        require(!worker.isAlive(), "stranded release");
        require(fail ? outcome.get() instanceof DropFailure : outcome.get() == null, "release outcome");
        same(fail ? 1 : 0, ledger.snapshot().running(), "physical debt after unwind");
        require(ledger.retirementReady() == !fail, "release retirement");
    }
    // A rejected admission must leave its resource with the caller. Two
    // producers contend for a single remaining ledger credit while an actual
    // callback is physically releasing its resource.
    private static void competingAdmission() throws Exception {
        for (int round = 0; round < 128; round++) {
            var ledger = new ActorContinuationLedger(2);
            var releasing = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            var first = ledger.admit(ORDINARY, () -> {}, () -> {
                releasing.countDown(); await(release);
            });
            var worker = new Thread(() -> {
                try { first.run(); } catch (Throwable e) { failure.set(e); }
            });
            worker.setDaemon(true);
            worker.start();
            var start = new CountDownLatch(1);
            var winners = new java.util.concurrent.atomic.AtomicInteger();
            var drops = new java.util.concurrent.atomic.AtomicInteger();
            var receipt = new AtomicReference<ActorContinuationLedger.Admission>();
            Runnable compete = () -> {
                await(start);
                AutoCloseable resource = drops::incrementAndGet;
                try {
                    var admitted = ledger.admit(ORDINARY, () -> {}, resource);
                    receipt.set(admitted);
                    winners.incrementAndGet();
                } catch (IllegalStateException expected) {
                    try { resource.close(); }
                    catch (Exception unexpected) { failure.set(unexpected); }
                }
            };
            var a = new Thread(compete);
            var b = new Thread(compete);
            a.setDaemon(true);
            b.setDaemon(true);
            try {
                await(releasing);
                a.start(); b.start(); start.countDown();
                a.join(5000); b.join(5000);
                require(!a.isAlive() && !b.isAlive(), "admission contenders stranded");
                same(1, winners.get(), "one remaining credit");
                same(1, drops.get(), "rejected resource remains caller-owned");
                same(1, ledger.snapshot().queued(), "queued winner");
                same(1, ledger.snapshot().running(), "physical release still charged");
                ledger.sealAll();
                receipt.get().close();
                same(2, drops.get(), "accepted resource released once");
                require(!ledger.retirementReady(), "early retirement while release is blocked");
            } finally {
                start.countDown(); release.countDown(); worker.join(5000);
            }
            require(!worker.isAlive() && failure.get() == null, "release failure");
            require(ledger.retirementReady(), "retirement after physical release");
        }
        System.out.println("JAVA_LEDGER_CONTENTION_PASS races=128");
    }
    public static void main(String[] args) throws Exception {
        long histories=0, operations=0, admissions=0, denied=0, failures=0, replays=0;
        for (int mask=0; mask<4; mask++) {
            for (int word=0; word<7776; word++) {
                var ledger = new ActorContinuationLedger(2);
                var m = new Model(mask);
                int[] called={0,0}, dropped={0,0};
                var receipts = new ActorContinuationLedger.Admission[2];
                for (int i=0;i<2;i++) {
                    final int id=i;
                    receipts[i]=ledger.admit(i==0?ORDINARY:SOURCE, () -> called[id]++, () -> {
                        dropped[id]++; if (m.fails[id]) throw new DropFailure();
                    });
                    same(i+1, receipts[i].sequence(), "receipt sequence");
                }
                int code=word;
                for (int j=0;j<5;j++) {
                    int op=code%6; code/=6;
                    int expected=m.step(op);
                    same(expected, runOp(ledger,receipts,op), "transition " + op);
                    if (expected==2) failures++;
                    if (expected==1) replays++;
                    observe(ledger,m,called,dropped,2); operations++;
                }
                int seq=2;
                for (boolean source : new boolean[]{false,true}) {
                    boolean accepted=false;
                    ActorContinuationLedger.Admission extra=null;
                    try { extra=ledger.admit(source?SOURCE:ORDINARY, () -> { throw new AssertionError("probe ran"); }); accepted=true; }
                    catch (IllegalStateException expected) { /* compare below */ }
                    require(accepted==m.admits(source), "admission after trace");
                    if (accepted) { seq++; admissions++; same(seq, extra.sequence(), "new identity"); extra.close(); }
                    else denied++;
                    observe(ledger,m,called,dropped,seq);
                }
                histories++;
            }
        }
        same(31104,histories,"histories"); same(155520,operations,"operations");
        same(62208,admissions+denied,"admission probes");
        require(failures>0 && replays>0 && admissions>0 && denied>0,"nonvacuity");
        blockedRelease(false); blockedRelease(true);
        competingAdmission();
        System.out.printf("JAVA_LEDGER_REFINEMENT_PASS histories=%d operations=%d admission_probes=%d accepted=%d denied=%d failures=%d replays=%d release_races=2%n",
                histories,operations,admissions+denied,admissions,denied,failures,replays);
    }
}
