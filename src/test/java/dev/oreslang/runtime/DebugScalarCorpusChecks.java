package dev.oreslang.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Arrays;

/** Shared ASCII host-format corpus; not guest execution or native AOT. */
public final class DebugScalarCorpusChecks {
    private static final String EXPECTED = "4e60a91ecb5ceb72eab8dcc9a2c55263c56501cf1f3758bf5636d012a6f0c23f";
    private static void equal(byte[] actual, String expected) {
        if (!Arrays.equals(actual, expected.getBytes(StandardCharsets.UTF_8)))
            throw new AssertionError("debug bytes differ");
    }
    private static void check(MessageDigest digest, long bits) {
        byte[] record = DebugScalarRecord.integer("pkg/main.atto", 2, 3, "x + 1", bits);
        equal(record, "[pkg/main.atto:2:3] x + 1 = " + bits + "\n");
        digest.update(record);
    }
    public static void main(String[] args) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long[] edges = {0,1,9,10,99,100,Long.MAX_VALUE,Long.MIN_VALUE,-1,-2,0xffffffffL,0x100000000L};
        for (long bits : edges) check(digest, bits);
        long x = 0x71e29009f3bcd541L;
        for (int i=0; i<100000; ++i) {
            x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
            check(digest, x);
        }
        String hash = HexFormat.of().formatHex(digest.digest());
        if (!EXPECTED.equals(hash)) throw new AssertionError("corpus digest: " + hash);
        equal(DebugScalarRecord.bool("pkg/main.atto",2,3,"x + 1",false),"[pkg/main.atto:2:3] x + 1 = false\n");
        equal(DebugScalarRecord.bool("pkg/main.atto",2,3,"x + 1",true),"[pkg/main.atto:2:3] x + 1 = true\n");
        equal(DebugScalarRecord.location("pkg/main.atto",2,3),"[pkg/main.atto:2:3]\n");
        equal(DebugScalarRecord.integer("pkg/main.atto",2,3,"a\\b",0),"[pkg/main.atto:2:3] a\\\\b = 0\n");
        // Common coordinate domain is positive signed 32-bit for Java v1.
        byte[] longest = DebugScalarRecord.integer("p".repeat(127),Integer.MAX_VALUE,Integer.MAX_VALUE,"\\".repeat(511),Long.MIN_VALUE);
        if (longest.length != 1198 || longest[1197] != '\n') throw new AssertionError("common ASCII bound");
        System.out.println("100012 Java host integer records, bool/location/escape/bound PASS; SHA-256=" + hash);
    }
}
