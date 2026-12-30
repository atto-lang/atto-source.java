import java.lang.management.ManagementFactory;
import com.sun.management.ThreadMXBean;

/** Measure a warmed, primitive-only guest call window; host startup is excluded. */
public final class AttoCheckedLoopAllocationEntry {
    private static volatile Object escape;
    private static volatile long resultSink;
    private static final int CALLS=1<<20;

    private static long guest(int count,int seed) {
        long checksum=0;
        int state=seed;
        for(int k=0;k<count;k++) {
            state=state*1664525+1013904223; // host input generator, intentionally modular
            checksum+=RtPrimitiveModule.main((short)(state>>>16));
        }
        return checksum;
    }
    private static long reference(int count,int seed) {
        long checksum=0;
        int state=seed;
        for(int k=0;k<count;k++) {
            state=state*1664525+1013904223;
            int x=(short)(state>>>16);
            checksum+=expected(x);
        }
        return checksum;
    }
    private static int expected(int x) {
        long a=0,b=0;
        for(long i=0;i<128;i+=2) if(i<x) a+=i;
        for(long i=63;i>-1;i-=2) { b+=i; if(i==x) break; }
        return Math.toIntExact(a+b);
    }
    private static void check(int x) {
        int actual=RtPrimitiveModule.main(x), want=expected(x);
        if(actual!=want) throw new AssertionError("input="+x+" expected="+want+" actual="+actual);
    }
    static void verifyOutputs() {
        for(int k=Short.MIN_VALUE;k<=Short.MAX_VALUE;k++) check(k);
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-65536,-32769,32768,65536,
                Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int x:edges) check(x);
        System.out.println("CHECKED_LOOP_ALLOCATION_OUTPUT_PASS vectors="+(65536+edges.length));
    }
    private static long read(ThreadMXBean bean,long id) {
        long bytes=bean.getThreadAllocatedBytes(id);
        if(bytes<0) throw new AssertionError("allocation counter unavailable");
        return bytes;
    }
    public static void main(String[] args) {
        int seed=Integer.parseInt(args[0]);
        var raw=ManagementFactory.getThreadMXBean();
        if(!(raw instanceof ThreadMXBean bean)||!bean.isThreadAllocatedMemorySupported())
            throw new AssertionError("thread allocation measurement unsupported");
        if(!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        long id=Thread.currentThread().threadId();
        // Fixed, disclosed warmup, not a retry-until-zero policy. Measure
        // warmup separately, including any lazy runtime initialization.
        resultSink=guest(4096,seed);
        long warmBefore=read(bean,id);
        resultSink=guest(CALLS,seed);
        long warmMiddle=read(bean,id);
        resultSink=guest(CALLS,seed^0x5a5a5a5a);
        long warmAfter=read(bean,id);
        System.out.println("CHECKED_LOOP_WARMUP calls="+(2L*CALLS)+" first_bytes="+
                (warmMiddle-warmBefore)+" second_bytes="+(warmAfter-warmMiddle));
        for(int i=0;i<32;i++) read(bean,id);
        long base=read(bean,id), afterBase=read(bean,id);
        if(afterBase!=base) throw new AssertionError("counter read allocates: "+(afterBase-base));
        // Publish each array to a volatile reference; allocation cannot be scalar-replaced.
        long beforeControl=read(bean,id);
        for(int i=0;i<64;i++) { byte[] a=new byte[1024]; a[0]=(byte)i; escape=a; }
        long control=read(bean,id)-beforeControl;
        if(control<65536) throw new AssertionError("allocation positive control failed: "+control);
        // Measure both fixed windows; report raw deltas. No baseline
        // subtraction or selective exclusion of a failing measured window.
        long before=read(bean,id);
        long result=guest(CALLS,seed);
        long middle=read(bean,id);
        long result2=guest(CALLS,seed^0x5a5a5a5a);
        long after=read(bean,id);
        resultSink=result^result2;
        long d1=middle-before,d2=after-middle;
        System.out.println("CHECKED_LOOP_MEASURED first_bytes="+d1+" second_bytes="+d2+" control_bytes="+control);
        if(d1!=0 || d2!=0) throw new AssertionError("guest window allocation nonzero");
        long want=reference(CALLS,seed),want2=reference(CALLS,seed^0x5a5a5a5a);
        if(result!=want || result2!=want2) throw new AssertionError("guest checksum mismatch");
        // Check each input on this very binary, after both measured windows.
        verifyOutputs();
        System.out.println("CHECKED_LOOP_ALLOCATION_PASS calls="+(2L*CALLS)+" bytes=0 control_bytes="+control+" seed="+seed+" checksum="+result+" checksum2="+result2);
    }
}
