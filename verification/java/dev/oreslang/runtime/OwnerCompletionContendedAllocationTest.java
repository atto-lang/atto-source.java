package dev.oreslang.runtime;
public final class OwnerCompletionContendedAllocationTest {
    public static void main(String[] args)throws Exception{
        var bean=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
        if(!bean.isThreadAllocatedMemorySupported())throw new AssertionError("allocation counter unsupported");
        if(!bean.isThreadAllocatedMemoryEnabled())bean.setThreadAllocatedMemoryEnabled(true);
        // Positive control cannot be optimized away: volatile publication.
        long before=bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        control=new byte[4096];
        if(bean.getThreadAllocatedBytes(Thread.currentThread().threadId())<=before)throw new AssertionError("allocation counter");
        if(!bean.isCurrentThreadCpuTimeSupported())throw new AssertionError("CPU counter unsupported");
        if(!bean.isThreadCpuTimeEnabled())bean.setThreadCpuTimeEnabled(true);
        OwnerCompletionContendedTest.run(()->bean.getThreadAllocatedBytes(Thread.currentThread().threadId()),bean::getCurrentThreadCpuTime);
    }
    private static volatile Object control;
}
