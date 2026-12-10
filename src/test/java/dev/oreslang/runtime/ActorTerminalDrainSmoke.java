package dev.oreslang.runtime;

/** All seven-event histories against an independent six-state oracle. */
final class ActorTerminalDrainSmoke {
    private static int checks;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("check " + checks);
        checks++;
    }
    public static void main(String[] args) {
        final int histories = 279936; // 6^7
        for (int history = 0; history < histories; history++) {
            var barrier = new ActorReclamationBarrierV1();
            var fault = new IllegalStateException("drain or cleanup failed");
            int phase = 0, code = history;
            for (int step = 0; step < 7; step++, code /= 6) {
                int event = code % 6;
                boolean allowed = switch (event) {
                    case 0 -> phase == 0;
                    case 1, 2 -> phase == 1;
                    case 3 -> phase == 2;
                    case 4, 5 -> phase == 3;
                    default -> throw new AssertionError();
                };
                boolean accepted = true;
                try {
                    switch (event) {
                        case 0 -> accepted = barrier.claimDrain();
                        case 1 -> barrier.finishDrain();
                        case 2 -> barrier.quarantineDrain(fault);
                        case 3 -> accepted = barrier.beginAfterDrain();
                        case 4 -> barrier.confirm();
                        case 5 -> barrier.quarantine(fault);
                        default -> throw new AssertionError();
                    }
                } catch (IllegalStateException rejected) { accepted = false; }
                check(accepted == allowed);
                if (allowed) phase = switch (event) {
                    case 0 -> 1;
                    case 1 -> 2;
                    case 3 -> 3;
                    case 4 -> 4;
                    default -> 5;
                };
                check(barrier.confirmed() == (phase == 4));
                check(barrier.quarantined() == (phase == 5));
                check(barrier.failure() == (phase == 5 ? fault : null));
            }
        }
        System.out.printf("PASS TERMINAL_DRAIN histories=%d transitions=%d checks=%d%n", histories, histories * 7, checks);
    }
}
