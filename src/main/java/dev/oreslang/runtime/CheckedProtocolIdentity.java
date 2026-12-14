package dev.oreslang.runtime;

/** Identity arithmetic only; caller serializes allocation. Zero means exhausted. */
final class CheckedProtocolIdentity {
    private CheckedProtocolIdentity() { }
    static final long MAX_PACKED_GENERATION = 0xffff_ffffL;

    static long nextPackedGeneration(long current) {
        if (current < 0 || current > MAX_PACKED_GENERATION)
            throw new IllegalArgumentException("invalid packed generation");
        return current == MAX_PACKED_GENERATION ? 0 : current + 1;
    }

    /** Java long bit pattern representing an unsigned 64-bit identity. */
    static long nextUnsigned64(long current) {
        return current == -1L ? 0 : current + 1;
    }
}
