package dev.oreslang.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import static dev.oreslang.runtime.SupervisorFailureEscrowV1.RestartMember;

final class SupervisorRestartCohortFenceStandalone {
    private static final int ROUNDS = 64;
    private static final int ATTEMPTS = 128;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static SupervisorFailureEscrowV1 fixture() {
        var ledger = new SupervisorFailureEscrowV1();
        ledger.registerRoot(1, 1);
        ledger.registerChild(2, 1, 2);
        ledger.registerChild(3, 1, 3);
        ledger.registerChild(4, 1, 4);
        ledger.registerChild(5, 3, 5);
        ledger.registerChild(6, 4, 6);
        ledger.fail(2);
        return ledger;
    }

    private static RestartMember member(long id, long generation) {
        return new RestartMember(id, generation);
    }

    private static void rejectedWithoutMutation(SupervisorFailureEscrowV1 ledger,
            long anchor, long generation, RestartMember... members) {
        var before = ledger.snapshot();
        int pending = ledger.pendingCount();
        try {
            ledger.fenceRestartCohort(anchor, generation, members);
            throw new AssertionError("invalid cohort admitted");
        } catch (IllegalArgumentException | IllegalStateException expected) {
            check(before.equals(ledger.snapshot()), "rejected plan changed ledger");
            check(pending == ledger.pendingCount(), "rejected plan changed failure notices");
        }
    }

    public static void main(String[] args) throws InterruptedException {
        var ledger = fixture();
        rejectedWithoutMutation(ledger, 2, 2, member(2, 2), member(3, 3), member(4, 99));
        rejectedWithoutMutation(ledger, 2, 2, member(2, 2), member(3, 3), member(3, 3));
        rejectedWithoutMutation(ledger, 2, 2, member(2, 2), member(3, 3), member(5, 5));
        rejectedWithoutMutation(ledger, 2, 2, member(3, 3), member(4, 4));
        rejectedWithoutMutation(ledger, 2, 99, member(2, 2), member(3, 3));
        rejectedWithoutMutation(ledger, 3, 3, member(3, 3), member(4, 4));
        rejectedWithoutMutation(ledger, 2, 2, member(2, 2), member(3, 3), member(99, 99));
        rejectedWithoutMutation(ledger, 2, 2);

        var permit = ledger.beginDataAdmission(5, 5);
        check(permit != null, "pre-fence permit not admitted");
        ledger.fenceRestartCohort(2, 2, new RestartMember[]{member(2, 2), member(3, 3)});
        check(ledger.snapshot().get(3L).alive(), "fence fabricated termination");
        check(ledger.pendingCount() == 1, "fence fabricated failure");
        check(ledger.dataInFlightInSubtree(3) == 1, "fence erased permit");
        check(ledger.beginDataAdmission(3, 3) == null, "selected root admitted DATA");
        check(ledger.beginDataAdmission(5, 5) == null, "selected descendant admitted DATA");
        check(ledger.mayAdmit(4, 4) && ledger.mayAdmit(6, 6), "unselected subtree fenced");
        ledger.finishDataAdmission(permit, true);
        check(ledger.dataInFlightInSubtree(3) == 0, "permit failed to settle");
        check(ledger.dataAdmissionStatus(5).committed() == 1, "commit lost");
        try {
            ledger.registerChild(7, 3, 7);
            throw new AssertionError("fenced member registered child");
        } catch (IllegalStateException expected) {
            check(!ledger.snapshot().containsKey(7L), "failed registration published");
        }
        rejectedWithoutMutation(ledger, 2, 2, member(2, 2), member(3, 3), member(4, 4));
        ledger.completeNormally(3);
        check(!ledger.snapshot().get(3L).alive(), "normal finalization lost");
        check(ledger.pendingCount() == 1, "clean cancellation manufactured failure");

        for (int round = 0; round < ROUNDS; round++) {
            var race = fixture();
            var held = race.beginDataAdmission(5, 5);
            check(held != null, "pre-race permit missing");
            var start = new CountDownLatch(1);
            var problem = new AtomicReference<Throwable>();
            Thread writer = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < ATTEMPTS; i++) {
                        var p = race.beginDataAdmission(5, 5);
                        if (p != null) race.finishDataAdmission(p, (i & 1) == 0);
                    }
                } catch (Throwable t) {
                    problem.set(t);
                }
            });
            writer.start();
            start.countDown();
            race.fenceRestartCohort(2, 2,
                    new RestartMember[]{member(2, 2), member(3, 3), member(4, 4)});
            writer.join();
            if (problem.get() != null) throw new AssertionError(problem.get());
            check(race.dataInFlightInSubtree(3) == 1, "race lost pre-fence reservation");
            for (int id = 2; id <= 6; id++) {
                check(race.beginDataAdmission(id, id) == null, "post-fence admission");
            }
            race.finishDataAdmission(held, false);
            var status = race.dataAdmissionStatus(5);
            check(status.inFlight() == 0 && status.aborted() >= 1,
                    "race lost settlement");
            check(status.committed() + status.aborted() <= ATTEMPTS + 1,
                    "race double counted permit");
        }
        System.out.println("PASS SupervisorRestartCohortFenceStandalone rounds=64 attempts=8192");
    }
}
