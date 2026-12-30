package dev.oreslang.runtime;

import java.util.function.LongConsumer;

/** Per-actor logical charges; callbacks may only acquire the runtime budget lock. */
final class ActorChargeLedger {
    enum Kind { HEAP, MAILBOX, OUTPUT, SLICE, SHARD, STARTUP }
    private final long limit;
    private final long[] used = new long[Kind.values().length];
    private long total;

    ActorChargeLedger(long limit) {
        if (limit < 0) throw new IllegalArgumentException("negative actor limit");
        this.limit = limit;
    }

    synchronized long used(Kind kind) { return used[kind.ordinal()]; }
    synchronized long remaining() { return limit - total; }

    synchronized void reserve(Kind kind, long bytes, LongConsumer charge) {
        if (bytes < 0) throw new IllegalArgumentException("negative charge");
        if (bytes > limit - total) throw new IllegalStateException("combined actor memory limit exceeded");
        charge.accept(bytes);
        used[kind.ordinal()] += bytes;
        total += bytes;
    }

    synchronized void release(Kind kind, long bytes, LongConsumer refund) {
        if (bytes < 0 || bytes > used[kind.ordinal()]) {
            throw new IllegalStateException("actor charge accounting underflow");
        }
        refund.accept(bytes);
        used[kind.ordinal()] -= bytes;
        total -= bytes;
    }
}
