package dev.oreslang.runtime;
import java.util.function.LongConsumer;
public final class OwnerCompletionScalarTest {
    private static void check(boolean b){if(!b)throw new AssertionError();}
    private static final class Probe implements LongConsumer {
        long seen;
        public void accept(long value){seen=value;}
    }
    private static void batch(OwnerCompletionPump p,OwnerCompletionPump.ReservationScratch out,Probe cb,int rounds)throws Exception{
        for(int i=0;i<rounds;i++){
            check(p.reserveInto(out));
            Object id=out.pumpIdentity;int slot=out.slot;long gen=out.generation;
            check(p.completeScalar(id,slot,gen,i));
            check(p.runOne(0,cb)==OwnerCompletionPump.Result.RAN&&cb.seen==i);
            check(p.reserveInto(out));
            check(!p.completeScalar(id,slot,gen,0)&&!p.cancelScalar(id,slot,gen));
            check(p.cancelScalar(out.pumpIdentity,out.slot,out.generation));
            check(!p.cancelScalar(out.pumpIdentity,out.slot,out.generation));
        }
    }
    public static void main(String[] args)throws Exception{
        var p=new OwnerCompletionPump(1);var q=new OwnerCompletionPump(1);
        var out=new OwnerCompletionPump.ReservationScratch();var cb=new Probe();
        check(p.reserveInto(out));Object id=out.pumpIdentity;int slot=out.slot;long gen=out.generation;
        check(!p.reserveInto(out)&&out.pumpIdentity==id&&out.slot==slot&&out.generation==gen);
        check(!q.completeScalar(id,slot,gen,1)&&!p.cancelScalar(null,slot,gen)&&!p.cancelScalar(id,-1,gen));
        check(p.cancelScalar(id,slot,gen));
        var ticket=p.reserve();check(ticket!=null&&!p.cancelScalar(id,slot,gen)&&p.cancel(ticket));
        var e=new OwnerCompletionPump(1,-2L);
        check(e.reserveInto(out)&&out.generation==-1L);
        check(e.cancelScalar(out.pumpIdentity,out.slot,out.generation)&&!e.reserveInto(out));
        batch(p,out,cb,32768);batch(p,out,cb,65536);
        p.seal();check(!p.reserveInto(out)&&p.runOne(0,cb)==OwnerCompletionPump.Result.DRAINED);
        System.out.println("JAVA_OWNER_SCALAR_PASS reservations=131072 completions=65536 cancellations=65536");
    }
    static void allocationProbe()throws Exception{
        var bean=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
        check(bean.isThreadAllocatedMemorySupported());
        if(!bean.isThreadAllocatedMemoryEnabled())bean.setThreadAllocatedMemoryEnabled(true);
        long thread=Thread.currentThread().threadId();
        var p=new OwnerCompletionPump(1);var out=new OwnerCompletionPump.ReservationScratch();var cb=new Probe();
        batch(p,out,cb,65536);
        bean.getThreadAllocatedBytes(thread);
        long before=bean.getThreadAllocatedBytes(thread);
        batch(p,out,cb,65536);
        long bytes=bean.getThreadAllocatedBytes(thread)-before;
        check(bytes==0);
        System.out.println("JAVA_OWNER_SCALAR_ALLOC_PASS reservations=131072 thread_allocated_bytes="+bytes);
    }
}
