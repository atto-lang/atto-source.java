import java.lang.management.ManagementFactory;
import com.sun.management.ThreadMXBean;

/** Isolated current-thread allocation census, not a whole-runtime zero-GC proof. */
public final class PortableStatusAllocationProbe {
    private static volatile long sink;
    private static long run(long[] out, int iterations) {
        long checksum = 0;
        for (int i = 0; i < iterations; i++) {
            int mode = i & 3;
            int op = mode == 0 ? 0 : mode == 1 ? 2 : mode == 2 ? 3 : 8;
            long a = mode == 0 ? i : mode == 1 || mode == 3 ? Long.MAX_VALUE : 42;
            long b = mode == 0 ? 1 : mode == 1 ? 2 : mode == 2 ? 0 : Long.MIN_VALUE;
            out[1] = i;
            int status = PortableStatusReference.checked(op, a, b, out, 1);
            int expected = mode == 0 ? 0 : mode == 2 ? 2 : 1;
            if (status != expected || out[1] != (mode == 0 ? i + 1L : i)) throw new AssertionError("unexpected result");
            checksum ^= out[1] + status;
            sink = checksum;
        }
        return checksum;
    }
    public static void main(String[] args) {
        var base = ManagementFactory.getThreadMXBean();
        if (!(base instanceof ThreadMXBean bean) || !bean.isThreadAllocatedMemorySupported()) {
            throw new AssertionError("thread allocation census unavailable");
        }
        bean.setThreadAllocatedMemoryEnabled(true);
        if (!bean.isThreadAllocatedMemoryEnabled()) throw new AssertionError("census disabled");
        long id = Thread.currentThread().threadId();
        long[] out = new long[3];
        for (int i = 0; i < 6; i++) run(out, 200000);
        // Prime the accounting calls before the measured interval.
        bean.getThreadAllocatedBytes(id);
        long before = bean.getThreadAllocatedBytes(id);
        long result = run(out, 1000000);
        long after = bean.getThreadAllocatedBytes(id);
        if (before < 0 || after < before || result != sink) throw new AssertionError("invalid measurement");
        long delta = after - before;
        if (delta != 0) throw new AssertionError("allocated bytes=" + delta);
        System.out.println("JAVA_PORTABLE_STATUS_ALLOCATION_PASS calls=1000000 bytes=" + delta);
    }
}
