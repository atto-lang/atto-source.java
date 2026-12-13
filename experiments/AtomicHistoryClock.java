// Host-only history clock validation, not a proof of atomic implementation correctness.
public final class AtomicHistoryClock {
    private AtomicHistoryClock() {}

    static boolean valid(int[] begin, int[] end) {
        if (begin == null || end == null || begin.length != end.length
                || begin.length == 0 || begin.length > 15) return false;
        int bound = 2 * begin.length, seen = 0;
        for (int i = 0; i < begin.length; i++) {
            int b = begin[i], e = end[i];
            if (b < 0 || e >= bound || b >= e) return false;
            int bits = (1 << b) | (1 << e);
            if ((seen & bits) != 0) return false;
            seen |= bits;
        }
        return seen == (1 << bound) - 1;
    }

    private static boolean oracle(int[] begin, int[] end) {
        int[] counts = new int[begin.length * 2];
        for (int i = 0; i < begin.length; i++) {
            if (begin[i] < 0 || begin[i] >= counts.length || end[i] < 0
                    || end[i] >= counts.length || begin[i] >= end[i]) return false;
            counts[begin[i]]++;
            counts[end[i]]++;
        }
        for (int count : counts) if (count != 1) return false;
        return true;
    }

    public static void main(String[] args) {
        int cases = 0, accepted = 0;
        int[] begin = new int[3], end = new int[3];
        // Include -1 and 6 as well as all six legal event stamps.
        for (int k = 0; k < 262144; k++) {
            int n = k;
            for (int i = 0; i < 3; i++) {
                begin[i] = (n & 7) - 1; n >>>= 3;
                end[i] = (n & 7) - 1; n >>>= 3;
            }
            boolean expected = oracle(begin, end), actual = valid(begin, end);
            if (actual != expected) throw new AssertionError("clock census mismatch " + k);
            cases++; if (actual) accepted++;
        }
        if (accepted != 90 || valid(null, end) || valid(begin, null)
                || valid(new int[0], new int[0]) || valid(new int[16], new int[16])
                || valid(new int[1], new int[2])
                || valid(new int[]{0}, new int[]{Integer.MAX_VALUE})
                || valid(new int[]{Integer.MIN_VALUE}, new int[]{1}))
            throw new AssertionError("clock controls");
        int[] b = {0, 2, 4, 6, 8, 10}, e = {1, 3, 5, 7, 9, 11};
        if (!valid(b, e)) throw new AssertionError("six-operation history");
        b[1] = 0;
        if (valid(b, e)) throw new AssertionError("duplicate invocation accepted");
        System.out.println("JAVA_HISTORY_CLOCK_PASS cases=" + cases + " accepted=" + accepted);
    }
}
