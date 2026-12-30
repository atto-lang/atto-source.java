package dev.oreslang.runtime;

/** Bounded sequential refinement of the actual host gate; not a guest/runtime proof. */
public final class ActorUpgradeEpochGateOracle {
    private static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64);
    private static final ActorUpgradeEpochGate.Image[] IMAGES = {
        new ActorUpgradeEpochGate.Image(A, A, A, A),
        new ActorUpgradeEpochGate.Image(B, A, A, A)
    };
    private static final ActorUpgradeEpochGate.Image[] BAD = {
        new ActorUpgradeEpochGate.Image(C, B, A, A),
        new ActorUpgradeEpochGate.Image(C, A, B, A),
        new ActorUpgradeEpochGate.Image(C, A, A, B)
    };
    private static long traces, transitions, denied, published, blocked, rolledBack, drained;
    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
    private static void replay(int[] trace) {
        var g = new ActorUpgradeEpochGate(7, IMAGES[0]);
        var foreign = new ActorUpgradeEpochGate(8, IMAGES[0]);
        var alien = foreign.prepare(IMAGES[1]);
        var leases = new ActorUpgradeEpochGate.Lease[2];
        boolean[] live = new boolean[2];
        ActorUpgradeEpochGate.Candidate candidate = null, stale = null;
        boolean closed = false, frozen = false;
        int image = 0, epoch = 1;
        for (int op : trace) {
            int pins = (live[0] ? 1 : 0) + (live[1] ? 1 : 0);
            Class<? extends RuntimeException> expected = null;
            if (op <= 1 && (closed || frozen)) expected = IllegalStateException.class;
            if (op >= 4 && op <= 7) {
                if (closed || frozen) expected = IllegalStateException.class;
                else if (op != 4) expected = SecurityException.class;
            }
            if ((op == 8 || op == 9) && (closed || !frozen)) expected = IllegalStateException.class;
            if (op == 10 || op == 11) expected = IllegalStateException.class;
            RuntimeException failure = null;
            try {
                switch (op) {
                    case 0, 1 -> {
                        // Retain at most two leases; duplicate requests exercise an occupied slot via permits.
                        if (live[op]) {
                            require(g.permits(leases[op]) == !closed, "existing authorization");
                            expected = null;
                        } else leases[op] = g.pin();
                    }
                    case 2, 3 -> { if (leases[op - 2] != null) leases[op - 2].close(); }
                    case 4 -> candidate = g.prepare(IMAGES[1 - image]);
                    case 5, 6, 7 -> g.prepare(BAD[op - 5]);
                    case 8 -> require(g.publish(candidate) == (pins == 0), "publication gate");
                    case 9 -> g.abort(candidate);
                    case 10 -> g.publish(stale);
                    case 11 -> g.abort(alien);
                    case 12 -> g.close();
                    default -> throw new AssertionError(op);
                }
            } catch (RuntimeException e) { failure = e; }
            require(expected == null ? failure == null : failure != null && failure.getClass() == expected,
                    "exception mismatch op=" + op + " expected=" + expected + " actual=" + failure);
            if (expected != null) denied++;
            else switch (op) {
                case 0, 1 -> live[op] = true;
                case 2, 3 -> live[op - 2] = false;
                case 4 -> frozen = true;
                case 8 -> {
                    if (pins == 0) { image = 1 - image; epoch++; frozen = false; stale = candidate; candidate = null; published++; }
                    else blocked++;
                }
                case 9 -> { frozen = false; stale = candidate; candidate = null; rolledBack++; }
                case 12 -> { closed = true; frozen = false; stale = candidate; candidate = null; }
                default -> { }
            }
            require(g.actorIdentity() == 7 && g.epoch() == epoch && g.image().equals(IMAGES[image]), "identity/image/epoch");
            require(g.livePins() == (live[0] ? 1 : 0) + (live[1] ? 1 : 0), "pin conservation");
            require(g.frozen() == frozen && g.retired() == (closed && !live[0] && !live[1]), "phase/retirement");
            for (int i = 0; i < 2; i++) require(g.permits(leases[i]) == (live[i] && !closed), "lease authority");
            if (g.retired()) drained++;
            transitions++;
        }
        traces++;
    }
    private static void enumerate(int[] trace, int depth) {
        if (depth == trace.length) { replay(trace); return; }
        for (int op = 0; op < 13; op++) { trace[depth] = op; enumerate(trace, depth + 1); }
    }
    public static void main(String[] args) {
        enumerate(new int[5], 0);
        replay(new int[]{0, 1, 4, 8, 2, 8, 3, 8, 10, 4, 9, 10, 12});
        require(denied > 0 && published > 0 && blocked > 0 && rolledBack > 0 && drained > 0, "vacuous model");
        System.out.printf("traces=%d transitions=%d denied=%d published=%d blocked=%d rolledBack=%d drained=%d%n",
                traces, transitions, denied, published, blocked, rolledBack, drained);
        System.out.println("ACTOR_UPGRADE_EPOCH_GATE_ORACLE_PASS");
    }
}
