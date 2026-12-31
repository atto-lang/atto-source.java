package dev.oreslang.runtime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

public final class SqliteKeyCommitmentV1Check {
    public static void main(String[] args) throws Exception {
        var hex=HexFormat.of(); int count=0;
        try (var in=new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            String line;
            while ((line=in.readLine())!=null) {
                String[] parts=line.split(" ");
                byte[] key=hex.parseHex(parts[0]), expected=hex.parseHex(parts[1]);
                if (!SqliteReceiptV1.matches(SqliteReceiptV1.keyCommitment(key),expected)) throw new AssertionError("commitment mismatch");
                expected[0]^=1;
                if (SqliteReceiptV1.matches(SqliteReceiptV1.keyCommitment(key),expected)) throw new AssertionError("modified commitment accepted");
                count++;
            }
        }
        if (count!=256) throw new AssertionError("missing vectors");
        try { SqliteReceiptV1.keyCommitment(new byte[31]); throw new AssertionError("invalid key"); }
        catch (IllegalArgumentException expected) { /* expected */ }
        System.out.println("PASS Java key commitments: 256 vectors, 512 comparisons, invalid length rejection");
    }
}
