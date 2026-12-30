import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
public final class ReceiptOutboxTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void emit(MessageDigest md,long v){for(int i=0;i<8;i++)md.update((byte)(v>>>(i*8)));}
    static int retry(IntSupplier f){int r;while((r=f.getAsInt())==-2)Thread.onSpinWait();return r;}
    public static void main(String[] args)throws Exception{
        ReceiptOutbox g=new ReceiptOutbox();MessageDigest md=MessageDigest.getInstance("SHA-256");long[] out=new long[4];int steps=0;
        for(int h=0;h<46656;h++){
            check(g.reserve(1,h,7,out)==1);long e=out[0],v=0;int state=1,x=h;
            for(int j=0;j<6;j++){
                int op=x%6;x/=6;int expected=0,r;
                if(op<2){long val=op==0?42:-7;r=g.closed(e,val);if(state==1){state=2;v=val;expected=1;}}
                else if(op==2){r=g.peek(e,out);if(state==2){expected=1;check(out[0]==e&&out[1]==1&&out[2]==h&&out[3]==v);}}
                else if(op==3){r=g.ack(e,1,h);if(state==2){state=0;expected=1;}}
                else if(op==4)r=g.ack(e,2,h);else r=g.ack(e,1,h+1);
                check(r==expected);emit(md,r);if(op==2&&r==1)for(long val:out)emit(md,val);steps++;
            }
            if(state==1)check(g.closed(e,0)==1);if(state!=0)check(g.ack(e,1,h)==1);
        }
        System.out.println("RECEIPT_JVM_ORACLE_PASS 46656 "+steps+" "+HexFormat.of().formatHex(md.digest()));
        long[] ids=new long[256];for(int i=0;i<256;i++){check(g.reserve(-1L,i,i,out)==1);ids[i]=out[0];check(g.closed(ids[i],i)==1);}check(g.reserve(2,0,0,out)==0);
        for(int i=0;i<256;i++){check(g.peek(ids[i],new long[3])==-1);check(g.peek(ids[i],out)==1&&out[3]==i);check(g.ack(ids[i],1,i)==0);check(g.ack(ids[i],-1L,i)==1);}
        check(g.reserve(1,0,0,out)==1);long a=out[0];check(g.ack(a,1,0)==0);check(g.closed(a,99)==1);check(g.reserve(2,0,0,out)==1);long b=out[0];check(g.ack(a,1,0)==1);check(g.closed(b,0)==1);check(g.ack(b,2,0)==1);
        for(int n=0;n<1000;n++){
            final long t=n;check(g.reserve(1,t,0,out)==1);final long e=out[0];check(g.closed(e,42)==1);int[] result=new int[2];long[] rec=new long[4];CountDownLatch ready=new CountDownLatch(2),go=new CountDownLatch(1);AtomicReference<Throwable> error=new AtomicReference<>();
            Thread peek=new Thread(()->{try{ready.countDown();go.await();result[0]=retry(()->g.peek(e,rec));}catch(Throwable ex){error.set(ex);}});
            Thread ack=new Thread(()->{try{ready.countDown();go.await();result[1]=retry(()->g.ack(e,1,t));}catch(Throwable ex){error.set(ex);}});
            peek.start();ack.start();ready.await();go.countDown();peek.join();ack.join();if(error.get()!=null)throw new AssertionError(error.get());
            check(result[1]==1&&(result[0]==0||(result[0]==1&&rec[0]==e&&rec[1]==1&&rec[2]==t&&rec[3]==42)));check(g.peek(e,out)==0);
        }
        System.out.println("RECEIPT_JVM_RACE_PASS 1000 CAPACITY_PASS 256");
    }
}
