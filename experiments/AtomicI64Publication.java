// Host-only bounded message-passing probe; not a JMM proof.
import dev.oreslang.runtime.AtomicI64Cell;
import java.util.concurrent.*;
public final class AtomicI64Publication {
    static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    static void await(AtomicI64Cell cell,long target,int order,long deadline){
        for(;;){long v=cell.load(order);require(v<=target,"sequence overshoot");
            if(v==target)return;require(System.nanoTime()-deadline<0,"deadline");Thread.onSpinWait();}
    }
    static void run(int publish,int observe,String label)throws Exception{
        int rounds=4096;var data=new AtomicI64Cell(0);var ready=new AtomicI64Cell(0);var ack=new AtomicI64Cell(0);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        var pool=Executors.newFixedThreadPool(2);
        try{
            var p=pool.submit(()->{for(int i=1;i<=rounds;i++){await(ack,i-1,observe,deadline);data.store(-17L*i,0);ready.store(i,publish);}});
            var c=pool.submit(()->{for(int i=1;i<=rounds;i++){await(ready,i,observe,deadline);require(data.load(0)==-17L*i,"stale payload");ack.store(i,publish);}});
            p.get(20,TimeUnit.SECONDS);c.get(20,TimeUnit.SECONDS);require(ack.load()==rounds,"final ack");
        }finally{pool.shutdownNow();require(pool.awaitTermination(5,TimeUnit.SECONDS),"termination");}
        System.out.println("JAVA_PUBLICATION_PASS mode="+label+" rounds="+rounds);
    }
    public static void main(String[] args)throws Exception{run(2,1,"release_acquire");run(4,4,"seq_cst");}
}
