import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Arrays;
public final class PoolSlotRaceV1 {
 static void check(boolean x){if(!x)throw new AssertionError();}
 static long[] snap(MultiPoolReservationLedgerV1 l){long[] v=new long[2];check(l.snapshot_into(v));return v;}
 public static void main(String[] args)throws Exception{
  var exec=Executors.newFixedThreadPool(4);
  try{for(int k=0;k<128;k++){
   var l=new MultiPoolReservationLedgerV1(new long[]{2,2},1);
   long old=l.reserve(new boolean[]{true,true},new long[]{1,1});check(old!=0);
   var clock=new AtomicInteger();var gate=new CyclicBarrier(4);long[][] e=new long[4][4];long[] handles=new long[2];
   Future<?>[] futures=new Future<?>[4];
   for(int i=0;i<4;i++){final int j=i;futures[i]=exec.submit(()->{
    gate.await(10,TimeUnit.SECONDS);e[j][0]=clock.getAndIncrement();
    if(j==0)e[j][2]=l.acknowledge_reclaim(old)?1:0;
    else if(j<3){handles[j-1]=l.reserve(new boolean[]{j==1,j==2},new long[]{2,2});e[j][2]=handles[j-1]!=0?1:0;}
    else{long[] v=snap(l);e[j][2]=v[0];e[j][3]=v[1];}
    e[j][1]=clock.getAndIncrement();return null;
   });}
   for(var f:futures)f.get(10,TimeUnit.SECONDS);
   long[] end=snap(l);check(!l.acknowledge_reclaim(old));check(Arrays.equals(end,snap(l)));
   for(long h:handles)if(h!=0)check(l.acknowledge_reclaim(h));
   check(Arrays.equals(snap(l),new long[2]));
   for(int j=0;j<4;j++)for(int z=0;z<(j==3?4:3);z++)System.out.print(e[j][z]+" ");
   System.out.println(end[0]+" "+end[1]);
  }}finally{exec.shutdownNow();}
 }
}
