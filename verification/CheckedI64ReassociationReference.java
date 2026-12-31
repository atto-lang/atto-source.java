import java.math.BigInteger;

/** Independent host reference, not execution of the Atto compiler. */
public final class CheckedI64ReassociationReference {
    private record Outcome(int stage, long value) { }
    private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static boolean fits(BigInteger n) {
        return n.compareTo(MIN) >= 0 && n.compareTo(MAX) <= 0;
    }

    private static Outcome oracle(long a, long b, long c, boolean right) {
        BigInteger x = BigInteger.valueOf(a), y = BigInteger.valueOf(b), z = BigInteger.valueOf(c);
        BigInteger middle = right ? y.add(z) : x.add(y);
        if (!fits(middle)) return new Outcome(0, 0);
        BigInteger total = x.add(y).add(z);
        return fits(total) ? new Outcome(2, total.longValueExact()) : new Outcome(1, 0);
    }

    private static Outcome actual(long a, long b, long c, boolean right) {
        long middle;
        try {
            middle = right ? Math.addExact(b, c) : Math.addExact(a, b);
        } catch (ArithmeticException e) {
            return new Outcome(0, 0);
        }
        try {
            return new Outcome(2, right ? Math.addExact(a, middle) : Math.addExact(middle, c));
        } catch (ArithmeticException e) {
            return new Outcome(1, 0);
        }
    }

    public static void main(String[] args) {
        if (args.length != 0) throw new IllegalArgumentException("unexpected arguments");
        long[] points = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -2, -1, 0, 1, 2,
                Long.MAX_VALUE - 1, Long.MAX_VALUE};
        int[] counts = new int[3];
        int orders = 0, asymmetric = 0;
        for (long a : points) for (long b : points) for (long c : points) {
            if ((oracle(a, b, c, false).stage == 2) != (oracle(a, b, c, true).stage == 2)) asymmetric++;
            for (boolean right : new boolean[]{false, true}) {
                Outcome expected = oracle(a, b, c, right);
                Outcome got = actual(a, b, c, right);
                if (got.stage != expected.stage || got.value != expected.value) {
                    throw new AssertionError(a + "," + b + "," + c + "," + right + ": " + got + " != " + expected);
                }
                counts[expected.stage]++;
                orders++;
            }
        }
        if (orders != 1458 || asymmetric != 112 || counts[0] != 360 || counts[1] != 240 || counts[2] != 858) {
            throw new AssertionError("corpus drift");
        }
        System.out.printf("JAVA_REASSOC_PASS triples=%d orders=%d assertions=%d intermediate=%d final=%d values=%d asymmetric=%d%n",
                orders / 2, orders, orders * 2, counts[0], counts[1], counts[2], asymmetric);
    }
}
