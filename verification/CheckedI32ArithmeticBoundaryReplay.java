package dev.oreslang.compiler;

/** Independent concrete enumeration; boundary witnesses use widened Java arithmetic. */
public final class CheckedI32ArithmeticBoundaryReplay {
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    private static long intervals, transfers, witnesses;
    private static void verify(CheckedI32ArithmeticBounds actual, long lo, long hi) {
        require(actual.lo()==lo && actual.hi()==hi);
        require(actual.fits()==(lo>=Integer.MIN_VALUE && hi<=Integer.MAX_VALUE));
        transfers++;
    }
    private static void check(long[] values) {
        for(int i=0;i<values.length;i++) for(int j=i;j<values.length;j++) {
            long a=values[i], b=values[j];
            verify(CheckedI32ArithmeticBounds.negate(a,b),-b,-a);
            for(int u=0;u<values.length;u++) for(int v=u;v<values.length;v++) {
                long c=values[u], d=values[v];
                long[] lo={Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE};
                long[] hi={Long.MIN_VALUE,Long.MIN_VALUE,Long.MIN_VALUE};
                for(int x=i;x<=j;x++) for(int y=u;y<=v;y++) {
                    long p=values[x], q=values[y];
                    long[] result={p+q,p-q,p*q};
                    for(int op=0;op<3;op++) {
                        lo[op]=Math.min(lo[op],result[op]);
                        hi[op]=Math.max(hi[op],result[op]);
                        witnesses++;
                    }
                }
                verify(CheckedI32ArithmeticBounds.add(a,b,c,d),lo[0],hi[0]);
                verify(CheckedI32ArithmeticBounds.subtract(a,b,c,d),lo[1],hi[1]);
                verify(CheckedI32ArithmeticBounds.multiply(a,b,c,d),lo[2],hi[2]);
                intervals++;
            }
        }
    }
    private static void rejects(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid input admitted");
    }
    public static void main(String[] args) {
        check(new long[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1L,-46341,-46340,-1,0,1,46340,46341,Integer.MAX_VALUE-1L,Integer.MAX_VALUE});
        rejects(()->CheckedI32ArithmeticBounds.add(1,0,0,0));
        rejects(()->CheckedI32ArithmeticBounds.subtract(0,0,0,1L+Integer.MAX_VALUE));
        rejects(()->CheckedI32ArithmeticBounds.multiply(Integer.MIN_VALUE-1L,0,0,0));
        rejects(()->CheckedI32ArithmeticBounds.negate(1,0));
        System.out.printf("CHECKED_I32_ARITHMETIC_BOUNDARY_PASS interval_pairs=%d transfers=%d witnesses=%d negatives=4%n",intervals,transfers,witnesses);
    }
}
