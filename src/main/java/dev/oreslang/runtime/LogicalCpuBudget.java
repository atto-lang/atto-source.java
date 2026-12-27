package dev.oreslang.runtime;

/** Signed nanosecond debt for one logical actor task; caller owns synchronization. */
final class LogicalCpuBudget {
    private long remaining;
    private boolean exceeded;

    LogicalCpuBudget(long limit, long initialDebt) {
        if (limit <= 0 || initialDebt < 0) {
            throw new IllegalArgumentException("invalid CPU budget");
        }
        exceeded = initialDebt > limit;
        remaining = exceeded ? 0 : limit - initialDebt;
    }

    boolean exceedsWithPending(long delta) {
        if (delta < 0) throw new IllegalArgumentException("negative CPU charge");
        return exceeded || delta > remaining;
    }

    void charge(long delta) {
        if (exceedsWithPending(delta)) {
            exceeded = true;
            remaining = 0;
        } else {
            remaining -= delta;
        }
    }
}
