import dev.oreslang.ast.ScalarSwitchMask;
import java.lang.management.ManagementFactory;
import com.sun.management.ThreadMXBean;

public final class ScalarSwitchAllocationWitness {
    private static volatile Object sink;
    private static long count(ScalarSwitchMask.Plan plan, int iterations) {
        long hits = 0;
        for (int i = 0; i < iterations; i++) {
            if (plan.matches((i & 255) - 128L)) hits++;
        }
        return hits;
    }
    public static void main(String[] args) {
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) throw new AssertionError("counter unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        var plan = ScalarSwitchMask.compile(new long[]{-64,-63,-32,-1,0,1,31,63});
        if (plan == null) throw new AssertionError("no plan");
        final int iterations = 1_048_576;
        for (int i = 0; i < 64; i++) if (count(plan, 65536) != 2048) throw new AssertionError("warmup");
        bean.getThreadAllocatedBytes(thread);
        long before = bean.getThreadAllocatedBytes(thread);
        long hits = count(plan, iterations);
        long bytes = bean.getThreadAllocatedBytes(thread) - before;
        if (hits != 32768 || bytes != 0) throw new AssertionError("hits=" + hits + " bytes=" + bytes);
        before = bean.getThreadAllocatedBytes(thread);
        sink = new byte[4096];
        long control = bean.getThreadAllocatedBytes(thread) - before;
        if (control < 4096) throw new AssertionError("allocation counter control");
        System.out.printf("JAVA_MASK_ALLOC_PASS lookups=%d hits=%d bytes=%d control_bytes=%d%n", iterations,hits,bytes,control);
    }
}
