package dev.oreslang.runtime;
import java.util.concurrent.atomic.AtomicReference;
public final class OwnerCompletionGateTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        for(int i=0;i<128;i++){
            var p=new OwnerCompletionPump(1);var t=p.reserve();check(t!=null);
            Thread owner=Thread.currentThread();
            var failure=new AtomicReference<Throwable>();
            var worker=new Thread(()->{try{
                long start=System.nanoTime();
                while(owner.getState()!=Thread.State.TIMED_WAITING){
                    check(System.nanoTime()-start<2_000_000_000L);Thread.yield();
                }
                owner.interrupt();
            }catch(Throwable ex){failure.set(ex);}});
            worker.setDaemon(true);worker.start();
            try{p.runOne(4000,v->{throw new AssertionError();});throw new AssertionError();}
            catch(InterruptedException expected){check(!Thread.currentThread().isInterrupted());}
            worker.join();check(failure.get()==null);
            check(p.complete(t,42));check(p.runOne(0,v->check(v==42))==OwnerCompletionPump.Result.RAN);
            p.seal();check(p.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.DRAINED);
        }
        System.out.println("JAVA_OWNER_GATE_PASS interrupts=128");
    }
}
