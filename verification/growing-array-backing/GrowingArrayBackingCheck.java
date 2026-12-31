package dev.atto.runtime.memory;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
public final class GrowingArrayBackingCheck {
 static void need(boolean b){if(!b)throw new AssertionError("backing");}
 static void debt(MultiPoolReservationLedgerV1 l,long a,long b){long[] x=new long[2];need(l.snapshot_into(x)&&Arrays.equals(x,new long[]{a,b}));}
 @SuppressWarnings("try") // Deliberate foreign-thread close denial test.
 public static void main(String[] args)throws Exception{
  var l=new MultiPoolReservationLedgerV1(new long[]{248,1},2);
  long peer=l.reserve(new boolean[]{false,true},new long[]{0,1});need(peer!=0);
  int cases=0,accepted=0,denied=0;
  for(int budget=8;budget<=248;budget++)for(int repeat=0;repeat<2;repeat++){
   try(var a=GrowingArrayBackingV1.try_open(l,budget)){
    need(a!=null);debt(l,248,1);need(GrowingArrayBackingV1.try_open(l,budget)==null);
    int n=budget>=248?16:budget>=120?8:budget>=56?4:budget>=24?2:1;
    for(int k=0;k<n;k++){need(a.add(Long.MIN_VALUE+k));accepted++;need(a.size()==k+1);}
    need(!a.add(77));denied++;
    for(int k=0;k<n;k++)need(a.get(k)==Long.MIN_VALUE+k);
    a.set(n-1,Long.MAX_VALUE);need(a.get(n-1)==Long.MAX_VALUE);
    need(!a.valid_index(-1)&&!a.valid_index(4294967296L)&&!a.valid_index(n));
    var caught=new AtomicInteger();Thread t=new Thread(()->{try{a.add(1);}catch(IllegalStateException e){caught.incrementAndGet();}try{a.close();}catch(IllegalStateException e){caught.incrementAndGet();}});
    t.start();t.join();need(caught.get()==2&&a.size()==n);debt(l,248,1);
   }debt(l,0,1);cases++;
  }
  need(GrowingArrayBackingV1.try_open(l,7)==null&&GrowingArrayBackingV1.try_open(l,249)==null);
  var a=GrowingArrayBackingV1.try_open(l,8);need(a!=null);a.close();a.close();
  try{a.get(0);throw new AssertionError();}catch(IllegalStateException expected){}
  need(l.acknowledge_reclaim(peer));debt(l,0,0);
  need(cases==482&&denied==482&&accepted==2752);
  System.out.println("MANAGED_ARRAY_BACKING_PASS cases="+cases+" adds="+accepted+" denials="+denied+" foreign=964");
 }
}
