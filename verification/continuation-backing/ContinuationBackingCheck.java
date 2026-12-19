package dev.atto.runtime.memory;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
public final class ContinuationBackingCheck {
 static void need(boolean b){if(!b)throw new AssertionError("continuation backing");}
 static void debt(MultiPoolReservationLedgerV1 l,long a,long b){long[] x=new long[2];need(l.snapshot_into(x)&&Arrays.equals(x,new long[]{a,b}));}
 static ContinuationBackingV1 open(MultiPoolReservationLedgerV1 l,long a,long b){return ContinuationBackingV1.try_open(l,new boolean[]{a>0,b>0},new long[]{a,b});}
 @SuppressWarnings("try") // deliberate duplicate and foreign close controls
 public static void main(String[] args)throws Exception{
  var l=new MultiPoolReservationLedgerV1(new long[]{16,8},2);
  int cancelled=0,resumed=0;
  for(int n=0;n<256;n++){
   try(var a=open(l,16,0);var b=open(l,0,8)){
    need(a!=null&&b!=null);
    var e=a.try_execute();need(e!=null&&e.read(0,0)==0);e.write(0,0,(byte)42);
    var gate=new CompletableFuture<Void>();
    var next=gate.thenRun(()->{need(e.read(0,0)==42);e.write(0,15,(byte)91);e.close();});
    need(!next.isDone()&&a.stop()&&!a.retired()&&a.try_read()==null&&a.try_execute()==null);
    debt(l,16,8);need(open(l,1,0)==null);
    var foreign=new AtomicInteger();Thread t=new Thread(()->{try{e.read(0,0);}catch(IllegalStateException x){foreign.incrementAndGet();}try{e.close();}catch(IllegalStateException x){foreign.incrementAndGet();}try{a.stop();}catch(IllegalStateException x){foreign.incrementAndGet();}});
    t.start();t.join();need(foreign.get()==3);debt(l,16,8);
    need(b.stop()&&b.retired());debt(l,16,0);
    try(var peer=open(l,0,8)){need(peer!=null&&peer.stop());}
    if(n%2==0){need(next.cancel(false));e.close();gate.complete(null);need(next.isCancelled());cancelled++;}
    else{gate.complete(null);next.join();resumed++;}
    need(a.retired());debt(l,0,0);
    try{e.read(0,0);throw new AssertionError();}catch(IllegalStateException expected){}
   }
   try(var c=open(l,16,8)){
    need(c!=null);
    try(var w=c.try_execute()){need(w!=null&&w.read(0,0)==0);w.write(0,0,(byte)23);}
    var r=c.try_read();var s=c.try_read();need(r!=null&&s!=null&&r.read(0,0)==23);
    need(c.try_execute()==null&&c.stop()&&!c.retired()&&c.try_read()==null);
    r.close();r.close();debt(l,16,8);need(s.read(0,0)==23);s.close();
    need(c.retired());debt(l,0,0);
   }
  }
  need(cancelled==128&&resumed==128);
  System.out.println("JAVA_CONTINUATION_BACKING_PASS histories=256 cancelled=128 resumed=128 borrow_pairs=256 foreign=768");
 }
}
