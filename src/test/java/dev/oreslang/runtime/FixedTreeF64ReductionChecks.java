package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.Executors;

public final class FixedTreeF64ReductionChecks {
    private FixedTreeF64ReductionChecks() {}
    private static void require(boolean value) {
        if (!value) throw new AssertionError("fixed tree mismatch");
    }
    private static double reference(double[] values, int lo, int hi) {
        int n=hi-lo;
        if (n==0) return 0.0;
        if (n==1) return values[lo];
        int cut=Integer.highestOneBit(n-1);
        return reference(values,lo,lo+cut)+reference(values,lo+cut,hi);
    }
    private static long bits(double value) { return Double.doubleToLongBits(value); }
    public static void run() throws Exception {
        double[] pool={0,-0.0,1,-1,1e16,-1e16,Double.MIN_VALUE,-Double.MIN_VALUE,Double.MAX_VALUE,-Double.MAX_VALUE,
                Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NaN,0.1,-0.1};
        int checks=0;
        for (int w:new int[]{1,2,3,4,7,8,16,32}) {
            try (var executor=Executors.newFixedThreadPool(w)) {
                for (int n:new int[]{0,1,2,3,5,7,8,9,17,33,65,129}) for (int seed=0;seed<12;seed++) {
                    double[] input=new double[n];
                    for (int i=0;i<n;i++) input[i]=pool[(i*i+3*i+seed*7)%pool.length];
                    double[] before=input.clone();
                    require(bits(FixedTreeF64Reduction.sum(input,w,executor))==bits(reference(input,0,n)));
                    require(Arrays.equals(before,input));
                    checks++;
                }
                require(bits(FixedTreeF64Reduction.sum(new double[]{-0.0,-0.0},w,executor))==bits(-0.0));
                require(FixedTreeF64Reduction.sum(new double[]{1e16,1,-1e16,1},w,executor)==0);
                try { FixedTreeF64Reduction.sum(new double[]{1},0,executor); throw new AssertionError("invalid worker count"); }
                catch (IllegalArgumentException expected) { /* expected */ }
            }
        }
        require(checks==1152);
        System.out.println("FIXED_TREE_JAVA_PASS checks="+checks);
    }
    public static void main(String[] args) throws Exception { run(); }
}
