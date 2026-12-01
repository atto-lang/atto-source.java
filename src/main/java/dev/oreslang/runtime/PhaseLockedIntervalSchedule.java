package dev.oreslang.runtime;

/** Host-only monotonic periodic-release arithmetic. No clock or guest authority. */
final class PhaseLockedIntervalSchedule {
    private PhaseLockedIntervalSchedule() { }

    record Release(long index, long delayNanos, long skipped) { }

    static Release next(long period, long lastIndex, long elapsed) {
        if (period <= 0 || lastIndex < 0 || elapsed < 0) {
            throw new IllegalArgumentException("invalid periodic clock input");
        }
        long next = Math.addExact(lastIndex, 1);
        // If late, admit only the newest already-due release; no catch-up burst.
        long index = Math.max(next, elapsed / period);
        long release = Math.multiplyExact(index, period);
        long delay = release > elapsed ? release - elapsed : 0;
        return new Release(index, delay, index - next);
    }
}
