package dev.oreslang.runtime;

import java.math.BigInteger;

public final class ParallelPartitionChecks {
    private ParallelPartitionChecks() {}
    private static void require(boolean value) {
        if (!value) throw new AssertionError("parallel partition mismatch");
    }
    private static long reference(long rows, int workers, long i) {
        return BigInteger.valueOf(rows).multiply(BigInteger.valueOf(i))
                .divide(BigInteger.valueOf(workers)).longValueExact();
    }
    private static void reject(long rows, int workers, int worker) {
        try { ParallelPartition.split(rows, workers, worker); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid partition admitted");
    }
    public static void run() {
        long checks = 0;
        long max = Long.MAX_VALUE;
        for (long rows : new long[] {0,1,2,3,7,8,9,63,64,max/2,max-1,max}) {
            for (int workers=1; workers<=256; workers++) {
                long previous = 0;
                for (int w=0; w<workers; w++) {
                    var range = ParallelPartition.split(rows, workers, w);
                    require(range.begin() == previous && range.end() >= previous && range.end() <= rows);
                    require(range.begin() == reference(rows, workers, w));
                    require(range.end() == reference(rows, workers, (long)w+1));
                    previous = range.end(); checks++;
                }
                require(previous == rows);
                reject(rows, workers, workers);
            }
            for (int workers : new int[] {Integer.MAX_VALUE-1, Integer.MAX_VALUE}) {
                for (int w : new int[] {0,1,workers/2,workers-2,workers-1}) {
                    var range = ParallelPartition.split(rows, workers, w);
                    require(range.begin() == reference(rows, workers, w));
                    require(range.end() == reference(rows, workers, (long)w+1));
                    checks++;
                }
            }
        }
        reject(-1,1,0); reject(1,0,0); reject(1,-1,0); reject(1,1,-1);
        require(checks == 394872);
        System.out.println("JAVA_PARTITION_PASS checks=" + checks);
    }
    public static void main(String[] args) { run(); }
}
