package dev.oreslang.runtime;

/** Candidate v1 routing projection. Digest equality is never actor identity or authority. */
public final class TheatreShardIndexV1 {
    private TheatreShardIndexV1() {}

    /** Unsigned big-endian 256-bit digest modulo the fixed virtual shard count. */
    public static int from_digest(byte[] digest, int shard_count) {
        if (digest == null || digest.length != 32 || shard_count <= 0) {
            throw new IllegalArgumentException("invalid shard routing input");
        }
        long remainder = 0;
        for (byte octet : digest) {
            remainder = (remainder * 256 + Byte.toUnsignedInt(octet)) % shard_count;
        }
        return (int) remainder;
    }
}
