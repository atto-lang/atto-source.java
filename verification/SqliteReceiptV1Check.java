package dev.oreslang.runtime;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

public final class SqliteReceiptV1Check {
    public static void main(String[] args) throws Exception {
        HexFormat hex = HexFormat.of();
        int cases = 0, checks = 0;
        try (var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            for (String line; (line = lines.readLine()) != null;) {
                String[] f = line.split("\\t", -1);
                if (f.length != 15) throw new AssertionError("fields");
                byte[] expected = hex.parseHex(f[14]);
                byte[] actual = SqliteReceiptV1.tag(hex.parseHex(f[0]), hex.parseHex(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3]),
                    Long.parseLong(f[4]), Long.parseLong(f[5]), Long.parseLong(f[6]), Long.parseUnsignedLong(f[7]), hex.parseHex(f[8]),
                    hex.parseHex(f[9]), Long.parseLong(f[10]), hex.parseHex(f[11]), hex.parseHex(f[12]), Long.parseLong(f[13]));
                if (!SqliteReceiptV1.matches(expected, actual)) throw new AssertionError("tag " + cases);
                checks++;
                actual[cases % 32] ^= 1;
                if (SqliteReceiptV1.matches(expected, actual)) throw new AssertionError("tamper " + cases);
                checks++; cases++;
            }
        }
        if(cases != 2048) throw new AssertionError("incomplete corpus " + cases);
        System.out.println("PASS JVM receipt wire parity: "+cases+" envelopes, "+checks+" assertions");
    }
}
