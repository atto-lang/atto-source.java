import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
public class ReceiptHistoryAdapter {
 public static void main(String[] args) throws Exception {
  for(int r=0;r<192;r++){
   var a=new MultiPoolReservationLedgerV1(new long[]{8,8},2);
   var b=new MultiPoolReservationLedgerV1(new long[]{8,8},2);
   boolean[] selected={true,true};
   long old=a.reserve(selected,new long[]{1,0});
   if(old==0||a.reserve(selected,new long[]{0,2})==0||b.reserve(selected,new long[]{3,0})==0||b.reserve(selected,new long[]{0,4})==0)throw new IllegalStateException();
   int pre=r%3==1?0:r%3==2?3:-1;
   var gate=new CyclicBarrier(pre<0?5:4);var clock=new AtomicInteger();
   long[][] events=new long[5][5];var failure=new AtomicReference<Throwable>();
   java.util.function.IntConsumer call=op->{
    try{
     long[] e=events[op];e[0]=clock.incrementAndGet();
     if(op!=pre)gate.await();
     if(op<2)e[2]=a.acknowledge_reclaim(old)?1:0;
     else if(op==2)e[2]=b.acknowledge_reclaim(old)?1:0;
     else if(op==3)e[2]=a.reserve(selected,new long[]{2,1})!=0?1:0;
     else{long[] s=new long[2];if(!a.snapshot_into(s))throw new IllegalStateException();e[2]=1;e[3]=s[0];e[4]=s[1];}
     e[1]=clock.incrementAndGet();
    }catch(Throwable t){failure.compareAndSet(null,t);}
   };
   if(pre>=0)call.accept(pre);
   Thread[] threads=new Thread[5];
   for(int i=0;i<5;i++){final int op=i;if(i!=pre){threads[i]=new Thread(()->call.accept(op));threads[i].start();}}
   for(Thread t:threads)if(t!=null)t.join();
   if(failure.get()!=null)throw new IllegalStateException(failure.get());
   for(int i=0;i<5;i++){long[] e=events[i];System.out.println(r+" "+i+" "+e[0]+" "+e[1]+" "+e[2]+" "+e[3]+" "+e[4]);}
   long[] x=new long[2],y=new long[2];if(!a.snapshot_into(x)||!b.snapshot_into(y))throw new IllegalStateException();
   System.out.println("F "+r+" "+x[0]+" "+x[1]+" "+y[0]+" "+y[1]);
  }
 }
}
