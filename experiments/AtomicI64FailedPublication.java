// Host-only failed-operation publication witness; Java RMWs strengthen to SC.
import dev.oreslang.runtime.AtomicI64Cell;
import java.util.concurrent.*;

public final class AtomicI64FailedPublication {
    private static final int ROUNDS=10000;
    private static final long MASK=0x9e3779b97f4a7c15L;
    private static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static void deadline(long end){require(!Thread.currentThread().isInterrupted()&&System.nanoTime()-end<0,"timeout");Thread.onSpinWait();}
    private static void await(AtomicI64Cell cell,long target,int order){
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        for(;;){long v=cell.load(order);require(v<=target,"sequence overshoot");if(v==target)return;deadline(end);}
    }
    private static void awaitMismatch(AtomicI64Cell cell,long target){
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        for(;;){var r=cell.compare_exchange(-1,0,3,1);require(!r.exchanged()&&r.observed()<=target,"CAS mismatch receipt");if(r.observed()==target)return;deadline(end);}
    }
    private static void run(int kind,String label)throws Exception{
        var ready=new AtomicI64Cell(0);var ack=new AtomicI64Cell(0);long[] data=new long[2];
        var pool=Executors.newFixedThreadPool(2);
        try{
            var p=pool.submit(()->{for(long i=1;i<=ROUNDS;i++){await(ack,i-1,1);long v=i*MASK;data[0]=v;data[1]=~v;ready.store(i,2);}});
            var c=pool.submit(()->{for(long i=1;i<=ROUNDS;i++){
                if(kind==2)awaitMismatch(ready,i);
                else{
                    await(ready,i,0);boolean overflow=false;
                    try{if(kind==0)ready.fetch_add(Long.MAX_VALUE,1);else ready.fetch_sub(Long.MIN_VALUE,3);}
                    catch(ArithmeticException e){overflow=true;}
                    require(overflow,"overflow status");
                }
                long v=i*MASK;require(data[0]==v&&data[1]==~v,"stale payload");
                require(ready.load(0)==i,"failed operation published");ack.store(i,2);
            }});
            p.get(30,TimeUnit.SECONDS);c.get(30,TimeUnit.SECONDS);
            require(ready.load()==ROUNDS&&ack.load()==ROUNDS,"final handshake");
            System.out.printf("PASS mode=%s rounds=%d%n",label,ROUNDS);
        }finally{pool.shutdownNow();require(pool.awaitTermination(15,TimeUnit.SECONDS),"worker termination");}
    }
    public static void main(String[] args)throws Exception{
        run(0,"add_overflow_acquire");run(1,"sub_overflow_acq_rel");run(2,"cas_mismatch_acquire");
    }
}
