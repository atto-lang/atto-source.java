package dev.oreslang.runtime;

import java.util.concurrent.atomic.AtomicLong;

/** Candidate observation primitive; caller owns ticket/domain and physical quiescence. */
final class SuspensionReleaseAuthority {
    static final int READY = 1, CANCELLED = 2, FAILED = 3;
    static final int REJECTED = 0, PARKED = 1, HANDOFF = 2;
    static final int BEFORE_RELEASE = 1, AFTER_PARK = 2;
    private static final long WINNER = 3, RELEASED = 4, RETIRED = 8;
    private static final long MAX_EPOCH = Long.MAX_VALUE >>> 4;
    private SuspensionReleaseAuthority() {}

    // Caller preallocates the word; no allocation or clock access per transition.
    // Zero is pristine. A retired epoch remains a tombstone until next admission.
    static long begin(AtomicLong word) {
        long old = word.get();
        if (old != 0 && (old & RETIRED) == 0) return 0;
        long epoch = old >>> 4;
        if (epoch >= MAX_EPOCH) return 0; // never recycle a generation
        long next = epoch + 1;
        return word.compareAndSet(old, next << 4) ? next : 0;
    }

    private static boolean active(long state, long epoch) {
        return epoch > 0 && epoch <= MAX_EPOCH && (state >>> 4) == epoch
                && (state & RETIRED) == 0;
    }

    static int release(AtomicLong word, long epoch) {
        for (;;) {
            long old = word.get();
            if (!active(old, epoch) || (old & RELEASED) != 0) return REJECTED;
            if (word.compareAndSet(old, old | RELEASED))
                return (old & WINNER) == 0 ? PARKED : HANDOFF;
        }
    }

    static int publish(AtomicLong word, long epoch, int outcome) {
        if (outcome < READY || outcome > FAILED) return REJECTED;
        for (;;) {
            long old = word.get();
            if (!active(old, epoch) || (old & WINNER) != 0) return REJECTED;
            if (word.compareAndSet(old, old | outcome))
                return (old & RELEASED) == 0 ? BEFORE_RELEASE : AFTER_PARK;
        }
    }

    // Only the existing scheduler may call this AFTER physical quiescence.
    // This word does not establish quiescence or authorize dispatch/reclamation.
    static boolean retireQuiescent(AtomicLong word, long epoch) {
        long old = word.get();
        return active(old, epoch) && (old & RELEASED) != 0 && (old & WINNER) != 0
                && word.compareAndSet(old, old | RETIRED);
    }
}
