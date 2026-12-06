// Host-only release/acquire publication witness; not an exhaustive JMM proof.
import dev.oreslang.runtime.AtomicI64Cell;
import java.util.concurrent.*;

public final class AtomicI64PlainPublication {
    private static final int ROUNDS=10_000;
    private static final long MASK=0x9e3779b97f4a7c15L;
    private static long payload(long round) { return round*MASK; }
    private static void require(boolean b,String why) { if(!b) throw new AssertionError(why); }
    private static void await(AtomicI64Cell cell,long expected,int order) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(true) {
            long observed=cell.load(order);
            if(observed==expected) return;
            if(observed>expected) throw new AssertionError("skipped publication "+observed);
            if(Thread.currentThread().isInterrupted() || System.nanoTime()-deadline>=0)
                throw new AssertionError("publication timeout "+expected);
            Thread.onSpinWait();
        }
    }
    private static void run(int writeOrder,int readOrder) throws Exception {
        AtomicI64Cell published=new AtomicI64Cell(0), acknowledged=new AtomicI64Cell(0);
        // Ordinary nonvolatile fields; only the two tested cells synchronize rounds.
        long[] data=new long[2];
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            Future<?> producer=pool.submit(()->{
                for(long i=1;i<=ROUNDS;i++) {
                    await(acknowledged,i-1,readOrder);
                    long v=payload(i);
                    data[0]=v; data[1]=~v;
                    published.store(i,writeOrder);
                }
            });
            Future<?> consumer=pool.submit(()->{
                for(long i=1;i<=ROUNDS;i++) {
                    await(published,i,readOrder);
                    long expected=payload(i);
                    require(data[0]==expected && data[1]==~expected,"stale or inconsistent payload at "+i);
                    acknowledged.store(i,writeOrder);
                }
            });
            producer.get(30,TimeUnit.SECONDS); consumer.get(30,TimeUnit.SECONDS);
            require(published.load()==ROUNDS && acknowledged.load()==ROUNDS,"final handshake");
            System.out.printf("PASS store=%d load=%d rounds=%d%n",writeOrder,readOrder,ROUNDS);
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(15,TimeUnit.SECONDS),"worker termination");
        }
    }
    public static void main(String[] args) throws Exception {
        run(2,1); // Release/acquire in both directions.
        run(4,4); // SC comparison.
    }
}
