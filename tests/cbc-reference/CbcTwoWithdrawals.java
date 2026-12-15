// Source-free reference; not an Atto compiler or guest.
final class CbcTwoWithdrawals {
    static long apply(long b, long a, long c) {
        if (b < 0 || a < 0 || c < 0 || a > b) return -1;
        long r = b - a;
        return c > r ? -1 : r - c;
    }
    static void check(long actual, long expected) {
        if (actual != expected) throw new AssertionError(actual + " != " + expected);
    }
    public static void main(String[] args) {
        long valid = 0, invalid = 0;
        for (int b = -128; b <= 127; b++)
            for (int a = -128; a <= 127; a++)
                for (int c = -128; c <= 127; c++) {
                    boolean ok = b >= 0 && a >= 0 && c >= 0 && a + c <= b;
                    check(apply(b,a,c), ok ? b-a-c : -1);
                    if (ok) valid++; else invalid++;
                }
        long m = Long.MAX_VALUE;
        check(apply(m,m,0),0); check(apply(m,0,m),0);
        check(apply(m,m,1),-1); check(apply(m,m,m),-1);
        check(apply(m,Long.MIN_VALUE,0),-1); check(apply(100,40,30),30);
        check(apply(100,70,70),-1); check(apply(0,0,0),0);
        System.out.printf("valid=%d invalid=%d edges=8%n", valid, invalid);
    }
}
