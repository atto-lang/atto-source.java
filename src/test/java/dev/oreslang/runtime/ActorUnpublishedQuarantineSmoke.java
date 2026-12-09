package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.List;

/** Exercises the actual rollback ticket; not a proof of physical reclamation. */
final class ActorUnpublishedQuarantineSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    public static void main(String[] args) {
        int cases = 0, quarantined = 0, refunded = 0, attempts = 0;
        for (int n = 0; n <= 4; n++) {
            for (int mask = 0; mask < (1 << n); mask++) {
                for (boolean uncertain : new boolean[]{false, true}) {
                    var primary = new IllegalStateException("admission");
                    var ticket = new ActorUnpublishedCleanupV1.Ticket();
                    var order = new ArrayList<Integer>();
                    var failures = new ArrayList<Throwable>();
                    if (uncertain) ticket.markUncertain();
                    for (int i = n - 1; i >= 0; i--) {
                        int index = i;
                        boolean fail = (mask & (1 << i)) != 0;
                        Throwable injected = (i & 1) == 0 ? primary : new AssertionError("cleanup");
                        if (fail && injected != primary) failures.add(injected);
                        ticket.releaseOwned(primary, () -> {
                            order.add(index);
                            if (fail) {
                                if (injected instanceof RuntimeException e) throw e;
                                throw (Error) injected;
                            }
                        });
                        attempts++;
                        check(ticket.refundable() == (!uncertain && (mask >>> i) == 0));
                    }
                    check(order.size() == n);
                    for (int i = 0; i < n; i++) check(order.get(i) == n - 1 - i);
                    check(List.of(primary.getSuppressed()).equals(failures));
                    check(ticket.retainedFailures() == Integer.bitCount(mask));
                    boolean canRefund = !uncertain && mask == 0;
                    check(ticket.refundable() == canRefund);
                    if (canRefund) refunded++; else quarantined++;
                    cases++;
                }
            }
        }
        check(cases == quarantined + refunded);
        System.out.printf("PASS UNPUBLISHED_QUARANTINE cases=%d checks=%d attempts=%d quarantined=%d refunded=%d%n",
                cases, checks, attempts, quarantined, refunded);
    }
}
