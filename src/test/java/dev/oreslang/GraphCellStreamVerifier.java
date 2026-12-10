package dev.oreslang;

import java.io.OutputStream;
import java.util.Arrays;

/** Test-only bounded streaming oracle. Does not compile Atto source. */
public final class GraphCellStreamVerifier extends OutputStream {
    private static final int CELLS = 65536 * 32;
    private static final int TOTAL = CELLS + 16;
    private final int[] depth = new int[16];
    private final int[] pool = new int[4];
    private final int[] expected = new int[32];
    private int count, magnitude, digits;
    private boolean negative, failed;
    private static int sat(int x) { return Math.max(-128, Math.min(127, x)); }
    private void prepare(int mask) {
        Arrays.fill(depth, -1);
        Arrays.fill(pool, -128);
        for (int i = 0; i < 16; i++) {
            int v = (mask >>> i) & 1;
            depth[i] += 2 * v;
            if (i < 12) depth[i + 4] -= v;
            if (i % 4 != 0) depth[i - 1] += v;
        }
        for (int i = 0; i < 16; i++) {
            depth[i] = sat(depth[i]);
            int p = (i / 8) * 2 + (i % 4) / 2;
            pool[p] = Math.max(pool[p], depth[i]);
        }
        for (int c = 0; c < 2; c++) for (int i = 0; i < 16; i++) {
            int d = depth[i], p = pool[(i / 8) * 2 + (i % 4) / 2];
            int a = 3 * sat(c == 0 ? 3*d - 2*p + 1 : -2*d + 3*p - 1);
            int q = a / 2 + (a % 2 == 0 ? 0 : Integer.signum(a));
            expected[c * 16 + i] = sat(q - 2);
        }
    }
    private void deny(String reason) {
        failed = true;
        throw new AssertionError("graph stream at ordinal " + count + ": " + reason);
    }
    @Override public void write(int raw) {
        if (failed) deny("previous failure");
        if (count >= TOTAL) deny("excess output");
        int b = raw & 255;
        if (b == '-') {
            if (negative || digits != 0) deny("misplaced minus");
            negative = true;
        } else if (b >= '0' && b <= '9') {
            if (digits >= 3 || (digits > 0 && magnitude == 0)) deny("noncanonical decimal");
            magnitude = magnitude * 10 + b - '0';
            digits++;
            if (magnitude > 129) deny("out of range");
        } else if (b == '\n') {
            if (digits == 0 || (negative && magnitude == 0)) deny("empty or negative zero");
            int actual = negative ? -magnitude : magnitude;
            if (count < CELLS && count % 32 == 0) prepare(count / 32);
            int want = count < CELLS ? expected[count % 32] : -129;
            if (actual != want) deny("expected " + want + ", got " + actual);
            count++; digits = magnitude = 0; negative = false;
        } else deny("unexpected byte " + b);
    }
    public int finish() {
        if (failed || count != TOTAL || digits != 0 || negative) deny("incomplete stream");
        return count;
    }
    public static void main(String[] args) throws Exception {
        var verifier = new GraphCellStreamVerifier();
        System.in.transferTo(verifier);
        System.out.println("JAVA_STREAM_ORACLE_PASS cells=" + CELLS + " rejected=16 total=" + verifier.finish());
    }
}
