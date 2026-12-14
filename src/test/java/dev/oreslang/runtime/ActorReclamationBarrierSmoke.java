package dev.oreslang.runtime;

/** Exhaust every eight-event history against an independent scalar state oracle. */
final class ActorReclamationBarrierSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    public static void main(String[] args) {
        int histories = 1 << 16;
        for (int history = 0; history < histories; history++) {
            var barrier = new ActorReclamationBarrierV1();
            var fault = new IllegalStateException("cleanup failed");
            int phase = 0;
            for (int step = 0; step < 8; step++) {
                int event = (history >>> (step * 2)) & 3;
                if (event == 0) {
                    check(barrier.begin() == (phase == 0));
                    if (phase == 0) phase = 1;
                } else if (event == 1 || event == 2) {
                    boolean accepted = true;
                    try {
                        if (event == 1) barrier.confirm();
                        else barrier.quarantine(fault);
                    } catch (IllegalStateException rejected) { accepted = false; }
                    check(accepted == (phase == 1));
                    if (accepted) phase = event == 1 ? 2 : 3;
                } else check(!barrier.quarantined() || barrier.failure() == fault);
                check(barrier.confirmed() == (phase == 2));
                check(barrier.quarantined() == (phase == 3));
                check(barrier.failure() == (phase == 3 ? fault : null));
            }
        }
        System.out.printf("PASS ACTIVE_RECLAMATION histories=%d transitions=%d checks=%d%n", histories, histories * 8, checks);
    }
}
