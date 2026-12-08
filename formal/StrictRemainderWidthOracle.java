import dev.oreslang.runtime.StrictIntegerArithmetic;
import java.math.BigInteger;
import java.util.SplittableRandom;

/** Independent widened arithmetic oracle; not a guest/compiler proof. */
public final class StrictRemainderWidthOracle {
    private static long pairs, traps, remMutants, modMutants;
    private static void check(long x, long y) {
        if (y == 0) {
            try { StrictIntegerArithmetic.rem(x, y); throw new AssertionError("rem accepted zero"); }
            catch (ArithmeticException expected) { traps++; }
            try { StrictIntegerArithmetic.mod(x, y); throw new AssertionError("mod accepted zero"); }
            catch (ArithmeticException expected) { traps++; }
            return;
        }
        BigInteger a = BigInteger.valueOf(x), b = BigInteger.valueOf(y), d = b.abs();
        BigInteger q = a.divide(b), r = a.subtract(q.multiply(b)), m = a.mod(d);
        long actualR = StrictIntegerArithmetic.rem(x, y), actualM = StrictIntegerArithmetic.mod(x, y);
        if (actualR != r.longValueExact() || actualM != m.longValueExact()
                || r.abs().compareTo(d) >= 0 || (r.signum() != 0 && r.signum() != a.signum())
                || m.signum() < 0 || m.compareTo(d) >= 0 || !a.subtract(m).mod(d).equals(BigInteger.ZERO)) {
            throw new AssertionError("mismatch: " + x + "," + y);
        }
        if (actualM != r.longValueExact()) remMutants++;
        if (actualR != m.longValueExact()) modMutants++;
        pairs++;
    }
    public static void main(String[] args) {
        for (long x = -128; x <= 127; x++) for (long y = -128; y <= 127; y++) check(x, y);
        long[] edges = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -4294967296L, -2147483649L,
            -2147483648L, -129, -1, 0, 1, 127, 128, 2147483647L, 2147483648L,
            4294967296L, Long.MAX_VALUE - 1, Long.MAX_VALUE};
        for (long x : edges) for (long y : edges) check(x, y);
        SplittableRandom random = new SplittableRandom(0x2406L);
        for (int i = 0; i < 100000; i++) check(random.nextLong(), random.nextLong());
        if (pairs != 165520 || traps != 544 || remMutants == 0 || modMutants == 0) throw new AssertionError("incomplete coverage");
        System.out.printf("STRICT_REM_MOD_ORACLE_PASS pairs=%d traps=%d remMutants=%d modMutants=%d%n", pairs, traps, remMutants, modMutants);
    }
}
