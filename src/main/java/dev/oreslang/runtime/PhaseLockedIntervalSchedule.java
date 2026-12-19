package dev.oreslang.runtime;

/** Host-only monotonic periodic-release arithmetic. No clock or guest authority. */
final class PhaseLockedIntervalSchedule {
    private PhaseLockedIntervalSchedule() { }

    record Release(long index, long delayNanos, long skipped) { }

    // Recompute at successful wake settlement, not at the original arm.
    static Release receipt(long period, long lastIndex, long plannedIndex, long elapsed) {
        Release r = next(period, lastIndex, elapsed);
        if (plannedIndex <= lastIndex || r.index() < plannedIndex || r.delayNanos() != 0) {
            throw new IllegalStateException("early periodic receipt");
        }
        return r;
    }

    static Release next(long period, long lastIndex, long elapsed) {
        if (period <= 0 || lastIndex < 0 || elapsed < 0) {
            throw new IllegalArgumentException("invalid periodic clock input");
        }
        long next = Math.addExact(lastIndex, 1);
        // If late, admit only the newest already-due release; no catch-up burst.
        long index = Math.max(next, elapsed / period);
        // Match the shared skip oracle: publishing a release requires a
        // representable successor cursor. Reject exhaustion before admission.
        Math.addExact(index, 1);
        long release = Math.multiplyExact(index, period);
        long delay = release > elapsed ? release - elapsed : 0;
        return new Release(index, delay, index - next);
    }
}
