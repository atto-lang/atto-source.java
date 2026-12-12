package dev.oreslang.runtime;

public final class CheckedProtocolIdentityCheck {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("checked identity contract");
    }
    public static void main(String[] args) {
        long max = CheckedProtocolIdentity.MAX_PACKED_GENERATION;
        for (long i = 0; i < 256; i++) {
            check(CheckedProtocolIdentity.nextPackedGeneration(i) == i + 1);
            check(CheckedProtocolIdentity.nextUnsigned64(i) == i + 1);
        }
        check(CheckedProtocolIdentity.nextPackedGeneration(max - 1) == max);
        check(CheckedProtocolIdentity.nextPackedGeneration(max) == 0);
        check(CheckedProtocolIdentity.nextUnsigned64(Long.MAX_VALUE) == Long.MIN_VALUE);
        check(CheckedProtocolIdentity.nextUnsigned64(-2L) == -1L);
        check(CheckedProtocolIdentity.nextUnsigned64(-1L) == 0);
        for (long invalid : new long[] {-1, max + 1}) {
            try {
                CheckedProtocolIdentity.nextPackedGeneration(invalid);
                throw new AssertionError("invalid packed generation accepted");
            } catch (IllegalArgumentException expected) { }
        }
    }
}
