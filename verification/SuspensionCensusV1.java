import java.math.BigInteger;

// HOST_ONLY: retained byte census over explicitly provided resource masks.
public final class SuspensionCensusV1 {
    static long charge(int live, long[] sizes, long cap) {
        long total = 0;
        for (int i = 0; i < sizes.length; i++) {
            if ((live & (1 << i)) == 0) continue;
            if (Long.compareUnsigned(sizes[i], cap - total) > 0) return -1;
            total += sizes[i];
        }
        return total;
    }
    static BigInteger unsigned(long n) { return new BigInteger(Long.toUnsignedString(n)); }
    public static void main(String[] args) {
        long[] limits = {0, 1, 127, 255, 1024, Long.MAX_VALUE, Long.MIN_VALUE, -2L};
        long[] bounds = {1, 2, 4, 8, 16, Long.MAX_VALUE, Long.MIN_VALUE, -2L};
        long cases = 0, accepted = 0;
        for (int mask = 0; mask < 256; mask++) {
            for (int rotate = 0; rotate < 8; rotate++) {
                long[] sizes = new long[8];
                BigInteger exact = BigInteger.ZERO;
                for (int i = 0; i < 8; i++) {
                    sizes[i] = bounds[(i + rotate) % 8];
                    if ((mask & (1 << i)) != 0) exact = exact.add(unsigned(sizes[i]));
                }
                for (long cap : limits) {
                    boolean ok = exact.compareTo(unsigned(cap)) <= 0;
                    long actual = charge(mask, sizes, cap);
                    if (ok ? !unsigned(actual).equals(exact) : actual != -1) throw new AssertionError();
                    cases++; if (ok) accepted++;
                }
            }
        }
        System.out.println("PASS cases=" + cases + " accepted=" + accepted);
    }
}
