package dev.oreslang.runtime;

final class CohortStagingTraceCheck {
    public static void main(String[] args) {
        int[][] table = {
            { 1,-1,-1,-1,-1,-1,-1,-1 },
            {-1,-1, 2,-1, 4,-1,-1,-1 },
            {-1,-1,-1,-1,-1, 3,-1,-1 },
            {-1,-1,-1,-1,-1,-1,-1, 4 },
            {-1,-1,-1,-1,-1,-1,-1,-1 }
        };
        int accepted = 0, denied = 0;
        for (int h = 0; h < 32768; h++) {
            var claim = new CohortStagingClaimV1<CohortStagingClaimV1.Reservation>(17);
            var token = new CohortStagingClaimV1.Reservation(17);
            int model = 0, encoded = h;
            for (int i = 0; i < 5; i++) {
                int op = encoded & 7; encoded >>>= 3;
                boolean ok = true;
                try {
                    switch (op) {
                        case 0 -> claim.begin(17);
                        case 1 -> claim.begin(18);
                        case 2 -> claim.finishReservation(token);
                        case 3 -> claim.finishReservation(null);
                        case 4 -> claim.failReservation();
                        case 5 -> {
                            if (claim.takeForDiscard(17) != token) throw new AssertionError("lost ownership");
                        }
                        case 6 -> claim.takeForDiscard(18);
                        case 7 -> {
                            // This oracle operation includes successful physical cleanup.
                            if (claim.phase() == CohortStagingClaimV1.Phase.DISCARDING)
                                token.confirmCleanupReleased();
                            claim.finishDiscard();
                        }
                        default -> throw new AssertionError("invalid opcode");
                    }
                } catch (IllegalStateException | NullPointerException expected) { ok = false; }
                int next = table[model][op];
                if (ok != (next >= 0)) throw new AssertionError("transition disagrees with oracle");
                if (ok) { model = next; accepted++; } else denied++;
                if (claim.phase().ordinal() != model) throw new AssertionError("phase disagrees with oracle");
            }
        }
        System.out.printf("PASS COHORT_STAGING_TRACES histories=32768 transitions=163840 accepted=%d denied=%d%n", accepted, denied);
    }
}
