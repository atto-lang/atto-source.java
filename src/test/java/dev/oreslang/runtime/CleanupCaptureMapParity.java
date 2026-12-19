package dev.oreslang.runtime;

/** Independent enumeration oracle, executable without the actor runtime. */
public final class CleanupCaptureMapParity {
    private static long comparisons;
    private static void verify(int capacity, long mask) {
        int n = 0;
        boolean hole = false;
        boolean valid = capacity >= 0 && capacity <= 64;
        for (int bit = 0; bit < 64; bit++) {
            if (((mask >>> bit) & 1L) != 0) {
                if (hole || bit >= capacity) valid = false;
                n++;
            } else hole = true;
        }
        if (CleanupCaptureMap.valid(capacity, mask) != valid
                || CleanupCaptureMap.nextInit(capacity, mask) != (valid && n < capacity ? n : -1)
                || CleanupCaptureMap.nextDrop(capacity, mask) != (valid ? n - 1 : -1)
                || CleanupCaptureMap.complete(capacity, mask) != (valid && n == capacity)) {
            throw new AssertionError("capacity=" + capacity + " mask=" + Long.toUnsignedString(mask));
        }
        comparisons++;
    }
    public static void main(String[] args) {
        for (int cap = 0; cap <= 16; cap++)
            for (int mask = 0; mask < 65536; mask++) verify(cap, mask);
        for (int cap = 0; cap <= 64; cap++) {
            long mask = 0;
            for (int k = 0; k <= cap; k++) {
                if (CleanupCaptureMap.prefix(k) != mask) throw new AssertionError("prefix");
                verify(cap, mask);
                for (int bit = 0; bit < 64; bit++) verify(cap, mask ^ (1L << bit));
                if (k < cap) mask |= 1L << k;
            }
        }
        for (int cap : new int[]{-1, 65, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            verify(cap, 0); verify(cap, -1L);
            try { CleanupCaptureMap.prefix(cap); throw new AssertionError("invalid count accepted"); }
            catch (IllegalArgumentException expected) { /* expected */ }
        }
        System.out.println("CLEANUP_CAPTURE_MAP_PARITY comparisons=" + comparisons);
    }
}
