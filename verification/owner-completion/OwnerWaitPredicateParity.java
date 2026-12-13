package dev.oreslang.runtime;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

// HOST_ONLY: actual Java reference, not compiled guest scheduling.
public final class OwnerWaitPredicateParity {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    private static void unexpected(long v){throw new AssertionError("unexpected callback");}
    private static void inv(OwnerCompletionPump.ResourceSnapshot s){
        check(s.free()>=0&&s.reserved()>=0&&s.ready()>=0&&s.running()>=0&&s.running()<=1&&s.retired()>=0);
        check(s.capacity()==s.free()+s.reserved()+s.ready()+s.running()+s.retired());
        check(s.drained()==(s.sealed()&&s.reserved()+s.ready()+s.running()==0));
    }
    public static void main(String[] args)throws Exception{
        int cases=0;
        for(int mode=0;mode<4;mode++)for(int round=0;round<128;round++){
            var p=new OwnerCompletionPump(1);var ticket=p.reserve();check(ticket!=null);
            check(p.runOne(0,OwnerWaitPredicateParity::unexpected)==OwnerCompletionPump.Result.TIMEOUT);
            if(mode<2)p.seal();
            var gate=new CyclicBarrier(2);var failure=new AtomicReference<Throwable>();
            final int m=mode;final long value=round;
            var producer=new Thread(()->{try{
                gate.await();
                if(m%2==0){check(p.complete(ticket,value));check(!p.complete(ticket,999));}
                else {check(p.cancel(ticket));check(!p.cancel(ticket));}
                if(m>=2)p.seal();
            }catch(Throwable t){failure.set(t);}});
            producer.start();gate.await();
            int[] calls={0};
            var result=p.runOne(3000,v->{calls[0]++;check(v==value);var s=p.resourceSnapshot();inv(s);check(s.running()==1&&!s.drained());});
            producer.join();if(failure.get()!=null)throw new AssertionError(failure.get());
            check(m%2==0?result==OwnerCompletionPump.Result.RAN&&calls[0]==1:result==OwnerCompletionPump.Result.DRAINED&&calls[0]==0);
            var s=p.resourceSnapshot();inv(s);check(s.drained()&&s.free()==1);
            check(p.runOne(Long.MAX_VALUE,OwnerWaitPredicateParity::unexpected)==OwnerCompletionPump.Result.DRAINED);
            check(p.reserve()==null);cases++;
        }
        var p=new OwnerCompletionPump(1);var t=p.reserve();check(t!=null&&p.complete(t,42));
        check(p.runOne(Long.MAX_VALUE,v->check(v==42))==OwnerCompletionPump.Result.RAN);
        System.out.println("JAVA_OWNER_WAIT_PREDICATE_PASS cases="+cases+" guest=no");
    }
}
