package dev.oreslang.runtime;

/** Scalar cleanup ordinal-mask arithmetic; no frame ownership or dispatch authority. */
final class CleanupCaptureMap {
    private CleanupCaptureMap() { }

    static long prefix(int count) {
        if (count < 0 || count > 64) throw new IllegalArgumentException("capture count");
        return count == 64 ? -1L : (1L << count) - 1L;
    }

    static boolean valid(int capacity, long mask) {
        return capacity >= 0 && capacity <= 64
                && (mask & ~prefix(capacity)) == 0
                && (mask & (mask + 1L)) == 0;
    }

    static int nextInit(int capacity, long mask) {
        if (!valid(capacity, mask)) return -1;
        int n = Long.bitCount(mask);
        return n < capacity ? n : -1;
    }

    static int nextDrop(int capacity, long mask) {
        return valid(capacity, mask) ? Long.bitCount(mask) - 1 : -1;
    }

    static boolean complete(int capacity, long mask) {
        return valid(capacity, mask) && mask == prefix(capacity);
    }
}
