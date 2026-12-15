import java.math.BigInteger;

/** Host reference only: signed i64 input, positive u64 ratio bits. */
public final class ExactRationalI64Reference {
    private enum Status { OK, INEXACT, RANGE, INVALID }
    private record Result(Status status, long value) {}
    private static final boolean MUT_TRUNCATE = false;
    private static final boolean MUT_REJECT_MIN = false;
    private static final boolean MUT_WRAP = false;
    private static Result error(Status s) { return new Result(s, 0); }
    private static long gcd(long a, long b) {
        while (b != 0) { long r = Long.remainderUnsigned(a, b); a = b; b = r; }
        return a;
    }
    private static Result convert(long x, long n, long d) {
        if (n == 0 || d == 0) return error(Status.INVALID);
        long mag = x < 0 ? -x : x; // unsigned magnitude bits, including MIN_VALUE
        long g = gcd(n, d);
        n = Long.divideUnsigned(n, g); d = Long.divideUnsigned(d, g);
        g = gcd(mag, d);
        mag = Long.divideUnsigned(mag, g); d = Long.divideUnsigned(d, g);
        if (!MUT_TRUNCATE && d != 1) return error(Status.INEXACT);
        long limit = x < 0 && !MUT_REJECT_MIN ? Long.MIN_VALUE : Long.MAX_VALUE;
        if (!MUT_WRAP && Long.compareUnsigned(mag, Long.divideUnsigned(limit, n)) > 0)
            return error(Status.RANGE);
        long product = mag * n;
        if (MUT_TRUNCATE) product = Long.divideUnsigned(product, d);
        return new Result(Status.OK, x < 0 ? -product : product);
    }
    private static BigInteger unsigned(long bits) {
        BigInteger low = BigInteger.valueOf(bits & Long.MAX_VALUE);
        return bits < 0 ? low.setBit(63) : low;
    }
    private static Result oracle(long x, long n, long d) {
        if (n == 0 || d == 0) return error(Status.INVALID);
        BigInteger[] qr = BigInteger.valueOf(x).multiply(unsigned(n)).divideAndRemainder(unsigned(d));
        if (qr[1].signum() != 0) return error(Status.INEXACT);
        try { return new Result(Status.OK, qr[0].longValueExact()); }
        catch (ArithmeticException e) { return error(Status.RANGE); }
    }
    private static final long[] counts = new long[4];
    private static long checked, digest = 0xcbf29ce484222325L;
    private static void mix(long v) { digest = (digest ^ v) * 0x100000001b3L; }
    private static void check(long x, long n, long d) {
        Result expected = oracle(x,n,d), actual = convert(x,n,d);
        if (!actual.equals(expected)) throw new AssertionError("MISMATCH x=" + x + " n=" + Long.toUnsignedString(n) + " d=" + Long.toUnsignedString(d) + " expected=" + expected + " actual=" + actual);
        checked++; counts[actual.status().ordinal()]++;
        mix(x); mix(n); mix(d); mix(actual.status().ordinal()); mix(actual.value());
    }
    private static long rng = 0x8ce7c8c9af01b753L;
    private static long next() { rng ^= rng << 13; rng ^= rng >>> 7; rng ^= rng << 17; return rng; }
    public static void main(String[] args) {
        for(long x=-128;x<=127;x++) for(long n=1;n<=24;n++) for(long d=1;d<=24;d++) check(x,n,d);
        long[] values={Long.MIN_VALUE,Long.MIN_VALUE+1,-2,-1,0,1,2,Long.MAX_VALUE-1,Long.MAX_VALUE};
        long[] ratios={0,1,2,3,Long.MIN_VALUE,-2,-1};
        for(long x:values) for(long n:ratios) for(long d:ratios) check(x,n,d);
        for(int i=0;i<100000;i++) {
            long x=next(),n=next(),d=next();
            check(x,n,d); check(x,n,n); check(x,n,1); check(x,1,d);
        }
        System.out.printf("JAVA_RATIONAL_I64_PASS cases=%d ok=%d inexact=%d range=%d invalid=%d digest=%016x%n",checked,counts[0],counts[1],counts[2],counts[3],digest);
    }
}
