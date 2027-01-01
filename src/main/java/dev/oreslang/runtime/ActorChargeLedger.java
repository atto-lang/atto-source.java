package dev.oreslang.runtime;

import java.util.Objects;
import java.util.function.LongConsumer;

/** Per-actor logical charges; callbacks must be fail-atomic and non-reentrant,
 * and may only acquire the runtime budget lock. Validate local arguments before
 * invoking external effects. A callback that mutates and then throws violates
 * this contract; the ledger cannot roll back an arbitrary external effect. */
final class ActorChargeLedger {
    enum Kind { HEAP, MAILBOX, OUTPUT, SLICE, SHARD, STARTUP, FRAME }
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
        int index = Objects.requireNonNull(kind, "kind").ordinal();
        Objects.requireNonNull(charge, "charge").accept(bytes);
        used[index] += bytes;
        total += bytes;
    }

    synchronized void release(Kind kind, long bytes, LongConsumer refund) {
        int index = Objects.requireNonNull(kind, "kind").ordinal();
        if (bytes < 0 || bytes > used[index]) {
            throw new IllegalStateException("actor charge accounting underflow");
        }
        Objects.requireNonNull(refund, "refund").accept(bytes);
        used[index] -= bytes;
        total -= bytes;
    }
}
