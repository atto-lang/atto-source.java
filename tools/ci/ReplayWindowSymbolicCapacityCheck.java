/** Standalone JVM arithmetic reference. Not compiled Atto guest evidence. */
public final class ReplayWindowSymbolicCapacityCheck {
    private static final int MAX_CAPACITY = 2_097_152;
    private static long cases, singleMutation, boundaryMutation;

    private static void check(int c, int n, int d) {
        if (c < 1 || c > MAX_CAPACITY || n < 0 || d < 0 || d > 2*c
                || (long)n + d > Integer.MAX_VALUE) throw new AssertionError("invalid test input");
        int x = n % c + d;
        int result = x < c ? x : x < 2*c ? x-c : x-2*c;
        long expected = ((long)n + d) % c;
        if (result != expected || result < 0 || result >= c)
            throw new AssertionError("fold mismatch: " + c + "," + n + "," + d);
        int single = x < c ? x : x-c;
        int wrongBoundary = x <= c ? x : x < 2*c ? x-c : x-2*c;
        if (single != expected) singleMutation++;
        if (wrongBoundary != expected) boundaryMutation++;
        cases++;
    }

    public static void main(String[] args) {
        // Enumerate every legal capacity and exact one/two-subtraction boundaries.
        for (int c=1;c<=MAX_CAPACITY;c++) {
            check(c,0,c);
            check(c,c-1,2*c);
            check(c,Integer.MAX_VALUE-2*c,2*c);
            check(c,Integer.MAX_VALUE,0);
        }
        // Exhaustive canonical starting remainder and bounded distance at small capacities.
        for (int c=1;c<=128;c++)
            for (int r=0;r<c;r++)
                for (int d=0;d<=2*c;d++) check(c,r,d);
        // Deterministic additional absolute offsets, including nonzero quotient origins.
        java.util.SplittableRandom random = new java.util.SplittableRandom(0x2a163bdb9b730c51L);
        for (int i=0;i<100_000;i++) {
            int c=random.nextInt(1,MAX_CAPACITY+1);
            int d=random.nextInt(2*c+1);
            int n=(int)random.nextLong(0L,(long)Integer.MAX_VALUE-d+1L);
            check(c,n,d);
        }
        if (singleMutation == 0 || boundaryMutation == 0) throw new AssertionError("mutation survived");
        System.out.printf("REPLAY_FOLD_JVM_PASS capacities=%d cases=%d single_mutation=%d boundary_mutation=%d%n",
                MAX_CAPACITY,cases,singleMutation,boundaryMutation);
    }
}
