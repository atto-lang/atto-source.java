import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
public final class ReceiptReceiverTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void emit(MessageDigest md,long v){for(int i=0;i<8;i++)md.update((byte)(v>>>(i*8)));}
    public static void main(String[] args)throws Exception{
        ReceiptReceiver g=new ReceiptReceiver();MessageDigest md=MessageDigest.getInstance("SHA-256");long count=0;long[] out=new long[1];int steps=0;
        for(int h=0;h<46656;h++){long e=h+1;check(g.reserve(e,1,h)==1);int state=1,x=h;long value=0;
            for(int j=0;j<6;j++){int op=x%6;x/=6;int r,expected=0;
                if(op<2){long val=op==0?42:-7;r=g.apply(e,1,h,val);if(state==1){state=2;value=val;count++;expected=1;}else if(state==2&&val==value)expected=2;}
                else if(op==2){r=g.forget(e,1,h);if(state==2){state=0;expected=1;}}else if(op==3)r=g.apply(e,2,h,42);else if(op==4)r=g.forget(e,1,h+1);else r=g.reserve(e,1,h);
                check(r==expected);emit(md,r);check(g.count(out)==1&&out[0]==count);emit(md,count);steps++;}
            if(state==1){check(g.apply(e,1,h,0)==1);count++;state=2;}if(state==2)check(g.forget(e,1,h)==1);
        }
        System.out.println("RECEIVER_JVM_PASS 46656 "+steps+" "+HexFormat.of().formatHex(md.digest()));
        g=new ReceiptReceiver();for(long e=1;e<=256;e++)check(g.reserve(e,1,e)==1);check(g.reserve(257,1,257)==0);check(g.forget(1,1,1)==0);
        for(long e=1;e<=256;e++){check(g.apply(e,2,e,42)==0);check(g.apply(e,1,e,42)==1);check(g.apply(e,1,e,42)==2);check(g.apply(e,1,e,43)==0);check(g.forget(e,2,e)==0);check(g.forget(e,1,e)==1);check(g.apply(e,1,e,42)==0);check(g.reserve(e,1,e)==0);}
        final ReceiptReceiver gate=g;
        for(long n=257;n<1257;n++){final long e=n;check(g.reserve(e,3,e)==1);int[] result=new int[2];CountDownLatch go=new CountDownLatch(1);AtomicReference<Throwable> err=new AtomicReference<>();Thread[] threads=new Thread[2];
            for(int i=0;i<2;i++){final int id=i;threads[i]=new Thread(()->{try{go.await();int r;while((r=gate.apply(e,3,e,42))==-2)Thread.onSpinWait();result[id]=r;}catch(Throwable x){err.set(x);}});threads[i].start();}
            go.countDown();for(Thread t:threads)t.join();if(err.get()!=null)throw new AssertionError(err.get());check((result[0]==1&&result[1]==2)||(result[1]==1&&result[0]==2));check(g.forget(e,3,e)==1);}
        check(g.count(out)==1&&out[0]==1256);check(g.reserve(Long.MAX_VALUE,1,0)==1);check(g.apply(Long.MAX_VALUE,1,0,Long.MIN_VALUE)==1);check(g.forget(Long.MAX_VALUE,1,0)==1);
        check(g.reserve(Long.MIN_VALUE,1,1)==1);check(g.apply(Long.MIN_VALUE,1,1,1)==1);check(g.forget(Long.MIN_VALUE,1,1)==1);check(g.reserve(-1L,1,2)==1);check(g.apply(-1L,1,2,1)==1);check(g.forget(-1L,1,2)==1);check(g.reserve(1,1,0)==0);
        System.out.println("RECEIVER_JVM_RACE_PASS 1000 CAPACITY_PASS 256 UNSIGNED_PASS");
    }
}
