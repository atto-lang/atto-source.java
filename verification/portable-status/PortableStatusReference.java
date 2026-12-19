import java.math.BigInteger;

/** Standalone JVM reference, not Atto compiler lowering or native ABI. */
public final class PortableStatusReference {
    private static final long LO = Long.MIN_VALUE, HI = Long.MAX_VALUE;
    private static final BigInteger MIN = BigInteger.valueOf(LO), MAX = BigInteger.valueOf(HI);
    private static final long[] VALUES = {LO, LO+1, -4294967296L, -65536, -42, -1, 0, 1, 42, 65536, 4294967296L, HI-1, HI};
    private static final long[] PRIORS = {LO, 12345, HI};

    // 0 success, 1 overflow, 2 division by zero, 3 invalid operation/slot.
    // Trusted caller owns the output array; no concurrent access is admitted.
    static int checked(int op, long a, long b, long[] out, int at) {
        if (out == null || at < 0 || at >= out.length) return 3;
        long r;
        switch (op) {
            case 0:
                r = a + b;
                if (((a ^ r) & (b ^ r)) < 0) return 1;
                break;
            case 1:
                r = a - b;
                if (((a ^ b) & (a ^ r)) < 0) return 1;
                break;
            case 2:
                r = a * b;
                if (Math.multiplyHigh(a, b) != (r >> 63)) return 1;
                break;
            case 3:
                if (b == 0) return 2;
                if (a == LO && b == -1) return 1;
                r = a / b;
                break;
            case 4:
                if (a == LO) return 1;
                r = -a;
                break;
            case 5:
                if (a == LO) return 1;
                r = Math.abs(a);
                break;
            case 6: r = Math.min(a, b); break;
            case 7: r = Math.max(a, b); break;
            case 8: // ordered abs calls, then max; no intermediate output publication
                if (a == LO) return 1;
                if (b == LO) return 1;
                r = Math.max(Math.abs(a), Math.abs(b));
                break;
            default: return 3;
        }
        out[at] = r;
        return 0;
    }

    private record Expected(int status, long value) {}
    private static Expected oracle(int op, long a, long b) {
        BigInteger x = BigInteger.valueOf(a), y = BigInteger.valueOf(b), z;
        switch (op) {
            case 0: z = x.add(y); break;
            case 1: z = x.subtract(y); break;
            case 2: z = x.multiply(y); break;
            case 3:
                if (y.signum() == 0) return new Expected(2, 0);
                z = x.divide(y); break;
            case 4: z = x.negate(); break;
            case 5: z = x.abs(); break;
            case 6: z = x.min(y); break;
            case 7: z = x.max(y); break;
            case 8:
                x = x.abs(); y = y.abs();
                if (x.compareTo(MAX) > 0 || y.compareTo(MAX) > 0) return new Expected(1, 0);
                z = x.max(y); break;
            default: return new Expected(3, 0);
        }
        if (z.compareTo(MIN) < 0 || z.compareTo(MAX) > 0) return new Expected(1, 0);
        return new Expected(0, z.longValueExact());
    }

    @FunctionalInterface private interface Operation {
        int call(int op, long a, long b, long[] out, int at);
    }
    private static boolean check(Operation fn, int op, long a, long b, long prior, Expected expected, long[] slots) {
        slots[0] = 0x13579bdfL; slots[1] = prior; slots[2] = 0x2468ace0L;
        int status = fn.call(op, a, b, slots, 1);
        return status == expected.status() && slots[1] == (status == 0 ? expected.value() : prior)
            && slots[0] == 0x13579bdfL && slots[2] == 0x2468ace0L;
    }
    private static long next(long x) {
        x ^= x << 13; x ^= x >>> 7; x ^= x << 17; return x;
    }
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        long[] slots = new long[3];
        long count = 0, state = 0x123456789abcdefL;
        long[] statuses = new long[3];
        for (int pair = 0; pair < 169 + 4096; pair++) {
            long a, b;
            if (pair < 169) { a = VALUES[pair / 13]; b = VALUES[pair % 13]; }
            else { state = next(state); a = state; state = next(state); b = state; }
            for (int op = 0; op < 9; op++) {
                Expected expected = oracle(op, a, b);
                for (long prior : PRIORS) {
                    if (!check(PortableStatusReference::checked, op, a, b, prior, expected, slots)) {
                        throw new AssertionError("op="+op+" a="+a+" b="+b+" prior="+prior);
                    }
                    count++; statuses[expected.status()]++;
                }
            }
        }
        int invalid = 0;
        for (int op = -1; op <= 9; op++) {
            require(checked(op, 42, 1, null, 0) == 3, "null slot"); invalid++;
            slots[0] = 11; slots[1] = 22; slots[2] = 33;
            require(checked(op, 42, 1, slots, -1) == 3, "negative slot"); invalid++;
            require(checked(op, 42, 1, slots, 3) == 3, "past end slot"); invalid++;
            require(slots[0] == 11 && slots[1] == 22 && slots[2] == 33, "invalid changed slot");
        }
        for (int op : new int[]{-1, 9, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            require(check(PortableStatusReference::checked, op, 42, 1, 99, oracle(op, 42, 1), slots), "invalid op"); invalid++;
        }
        Operation premature = (op,a,b,out,at) -> { out[at] = 0; return checked(op,a,b,out,at); };
        Operation uncheckedMul = (op,a,b,out,at) -> { out[at] = a*b; return 0; };
        Operation zeroAlias = (op,a,b,out,at) -> b == 0 ? 1 : checked(op,a,b,out,at);
        Operation canary = (op,a,b,out,at) -> { out[at+1] = 0; return checked(op,a,b,out,at); };
        require(!check(premature, 0, HI, 1, 42, oracle(0,HI,1), slots), "premature store mutant");
        require(!check(uncheckedMul, 2, HI, 2, 42, oracle(2,HI,2), slots), "mul mutant");
        require(!check(zeroAlias, 3, 42, 0, 42, oracle(3,42,0), slots), "status mutant");
        require(!check(canary, 0, 1, 2, 42, oracle(0,1,2), slots), "canary mutant");
        require(count == 115155 && invalid == 37, "coverage count");
        System.out.printf("JAVA_PORTABLE_STATUS_PASS observations=%d success=%d overflow=%d divzero=%d invalid=%d mutants=4%n",
            count, statuses[0], statuses[1], statuses[2], invalid);
    }
}
