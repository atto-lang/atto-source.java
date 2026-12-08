package dev.oreslang.runtime;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;

public final class TheatreShardIndexV1Regression {
    private static void check(byte[] digest, int count) {
        byte[] before = digest.clone();
        int want = new BigInteger(1, digest).mod(BigInteger.valueOf(count)).intValueExact();
        int got = TheatreShardIndexV1.from_digest(digest, count);
        if (got != want || !Arrays.equals(before, digest)) throw new AssertionError("routing mismatch");
    }
    private static void reject(byte[] digest, int count) {
        try { TheatreShardIndexV1.from_digest(digest, count); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("accepted invalid routing input");
    }
    public static void main(String[] args) {
        int[] counts = {1, 2, 3, 7, 255, 256, 257, 1024, 65535, 65536, 1073741825, Integer.MAX_VALUE};
        byte[] zero = new byte[32];
        byte[] ones = new byte[32];
        Arrays.fill(ones, (byte) 255);
        byte[] golden = HexFormat.of().parseHex("b2dbb6759eda51e096106dd0a0c9b87b29ba03d9df9008650152674bdd5f3498");
        for (int count : counts) { check(zero, count); check(ones, count); check(golden, count); }
        Random random = new Random(0x4154544fL);
        for (int i = 0; i < 100000; i++) {
            byte[] digest = new byte[32];
            random.nextBytes(digest);
            check(digest, 1 + random.nextInt(Integer.MAX_VALUE));
        }
        reject(null, 1); reject(new byte[31], 1); reject(new byte[33], 1);
        reject(zero, 0); reject(zero, -1); reject(zero, Integer.MIN_VALUE);
        System.out.println("100036 oracle comparisons; 6 invalid inputs rejected");
    }
}
