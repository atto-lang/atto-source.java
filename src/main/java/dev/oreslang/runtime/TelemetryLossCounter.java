package dev.oreslang.runtime;

import java.util.concurrent.atomic.AtomicLong;

/** A coherent, allocation-free increment of a bounded telemetry loss count. */
final class TelemetryLossCounter {
    private static final long MAX = Integer.MAX_VALUE;
    private static final long OVERFLOW = MAX + 1;
    private final AtomicLong state;

    TelemetryLossCounter() { this(0); }

    // Package-private initialization for boundary qualification.
    TelemetryLossCounter(int initialCount) {
        if (initialCount < 0) throw new IllegalArgumentException("negative loss");
        state = new AtomicLong(initialCount);
    }

    void record() {
        long old = state.get();
        while (old < OVERFLOW) {
            if (state.compareAndSet(old, old + 1)) return;
            old = state.get();
        }
    }

    int count() { return (int) Math.min(state.get(), MAX); }

    record Report(int count, boolean lowerBound) {}

    Report report() {
        long observed = state.get();
        return new Report((int) Math.min(observed, MAX), observed == OVERFLOW);
    }
}
