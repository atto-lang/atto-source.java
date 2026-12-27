package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Host thread regression, not a source-level ownership or scheduler proof. */
public final class ParallelPartitionExecutionChecks {
    private ParallelPartitionExecutionChecks() {}
    private static void require(boolean value) {
        if (!value) throw new AssertionError("parallel execution mismatch");
    }
    public static void run() throws Exception {
        int cases = 0, updates = 0;
        for (int workers : new int[] {1,2,4,7}) {
            try (var executor = Executors.newFixedThreadPool(workers)) {
                for (int rows : new int[] {0,1,3,7,8,9,31,32,33,129,1025}) {
                    long[] cells = new long[rows + 2];
                    Arrays.fill(cells, Long.MIN_VALUE);
                    for (int i=0;i<rows;i++) cells[i+1] = 2L*i+5;
                    var tasks = new ArrayList<Future<Long>>();
                    for (int w=0;w<workers;w++) {
                        var range = ParallelPartition.split(rows,workers,w);
                        tasks.add(executor.submit(() -> {
                            long sum=0;
                            for (int i=Math.toIntExact(range.begin());i<range.end();i++) {
                                cells[i+1] += 3L*i+1;
                                sum += cells[i+1];
                            }
                            return sum;
                        }));
                    }
                    long actual=0, expected=0;
                    for (var task : tasks) actual += task.get();
                    for (int i=0;i<rows;i++) {
                        require(cells[i+1] == 5L*i+6);
                        expected += 5L*i+6;
                    }
                    require(actual==expected && cells[0]==Long.MIN_VALUE && cells[rows+1]==Long.MIN_VALUE);
                    cases++; updates+=rows;
                }
            }
        }
        require(cases==44 && updates==5112);
        System.out.println("JAVA_PARALLEL_EXECUTION_PASS cases="+cases+" updates="+updates);
    }
    public static void main(String[] args) throws Exception { run(); }
}
