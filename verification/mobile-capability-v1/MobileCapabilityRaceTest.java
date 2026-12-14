import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public final class MobileCapabilityRaceTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    static int retry(java.util.function.IntSupplier f){int r;while((r=f.getAsInt())==-2)Thread.onSpinWait();return r;}
    public static void main(String[] args)throws Exception{
        MobileCapabilityGate g=new MobileCapabilityGate();long owner=0;int rounds=0;
        for(int mode=0;mode<3;mode++)for(int i=0;i<1000;i++){
            final long id=++owner;final int m=mode;long[] ticket={-1},receipt=new long[257];int[] result=new int[2];
            check(g.open(0,id,2,1)==1);if(m!=1)check(g.issue(0,id,0,ticket)==1);
            CountDownLatch ready=new CountDownLatch(2),go=new CountDownLatch(1);AtomicReference<Throwable> err=new AtomicReference<>();
            Thread a=new Thread(()->{try{ready.countDown();go.await();result[0]=retry(()->m==1?g.issue(0,id,0,ticket):g.finish(0,id,ticket[0]));}catch(Throwable e){err.set(e);}});
            Thread b=new Thread(()->{try{ready.countDown();go.await();result[1]=retry(()->m==1?g.revoke(0,id,0,receipt):g.transition(0,id,m==0?1:3,receipt));}catch(Throwable e){err.set(e);}});
            a.start();b.start();ready.await();go.countDown();a.join();b.join();if(err.get()!=null)throw new AssertionError(err.get());
            check(result[1]==1&&(result[0]==0||result[0]==1));check(receipt[0]==(m==1?result[0]:1-result[0]));if(receipt[0]==1)check(receipt[1]==ticket[0]);
            check(g.issue(0,id,0,ticket)==0);check(g.transition(0,id,3,receipt)==1&&receipt[0]==0);check(g.releaseQuiesced(0,id)==1);rounds++;
        }
        System.out.println("MOBILE_JAVA_GATE_RACE_PASS "+rounds);
    }
}
