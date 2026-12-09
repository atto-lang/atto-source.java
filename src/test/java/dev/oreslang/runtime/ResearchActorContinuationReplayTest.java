package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

// Bounded serial replay of the actual host ledger. Ordinary STOP and final
// seal are distinct; queued receipts retain credit until drained.
final class ResearchActorContinuationReplayTest {
    private static final class Receipt {
        ActorContinuationLedger.Admission actual;
        final boolean cleanup;
        boolean queued = true;
        int calls;
        int releases;
        int expectedCalls;
        int expectedReleases;
        Receipt(boolean cleanup) { this.cleanup = cleanup; }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    @Test
    void replay() { main(new String[0]); }

    public static void main(String[] args) {
        int steps = 0;
        for (int trace = 0; trace < 16807; trace++) {
            var ledger = new ActorContinuationLedger(2);
            List<Receipt> receipts = new ArrayList<>();
            boolean ordinarySealed = false, allSealed = false;
            int code = trace;
            for (int step = 0; step < 5; step++) {
                int op = code % 7;
                code /= 7;
                long queued = receipts.stream().filter(r -> r.queued).count();
                if (op == 0 || op == 1) {
                    boolean cleanup = op == 1;
                    boolean allowed = !allSealed && (cleanup || !ordinarySealed) && queued < 2;
                    Receipt r = new Receipt(cleanup);
                    try {
                        r.actual = ledger.admit(cleanup ? ActorContinuationLedger.Lane.SOURCE_TASK
                                : ActorContinuationLedger.Lane.ORDINARY,
                                () -> r.calls++, () -> r.releases++);
                    } catch (IllegalStateException denied) {
                        require(!allowed, "unexpected admission denial");
                    }
                    require((r.actual != null) == allowed, "admission result");
                    if (allowed) {
                        receipts.add(r);
                        require(r.actual.sequence() == receipts.size(), "sequence");
                    } else require(r.calls == 0 && r.releases == 0, "denied ownership");
                } else if (op == 5) {
                    ledger.sealOrdinary();
                    ordinarySealed = true;
                } else if (op == 6) {
                    ledger.sealAll();
                    ordinarySealed = allSealed = true;
                } else if (!receipts.isEmpty()) {
                    Receipt r = receipts.get(op == 4 ? receipts.size() - 1 : 0);
                    if (op == 3) {
                        r.actual.close();
                    } else {
                        boolean rejected = false;
                        try { r.actual.run(); }
                        catch (IllegalStateException replay) { rejected = true; }
                        require(rejected != r.queued, "run replay rejection");
                        if (r.queued && !allSealed && (r.cleanup || !ordinarySealed))
                            r.expectedCalls++;
                    }
                    if (r.queued) r.expectedReleases++;
                    r.queued = false;
                }
                var s = ledger.snapshot();
                long expectedQueued = receipts.stream().filter(r -> r.queued).count();
                require(s.queued() == expectedQueued && s.running() == 0, "credit conservation");
                require(s.generation() == (ordinarySealed ? 2 : 1), "generation");
                require(s.lastSequence() == receipts.size(), "sequence conservation");
                require(ledger.retirementReady() == (allSealed && expectedQueued == 0), "retirement");
                for (Receipt r : receipts) {
                    require(r.calls == r.expectedCalls && r.releases == r.expectedReleases, "callback or release replay");
                }
                steps++;
            }
            ledger.sealAll();
            for (Receipt r : receipts) {
                r.actual.close();
                require(r.releases == 1, "final release");
            }
            require(ledger.retirementReady(), "final drain");
        }
        require(steps == 84035, "coverage");
        System.out.println("JAVA_LEDGER_REPLAY_PASS traces=16807 transitions=84035");
    }
}
