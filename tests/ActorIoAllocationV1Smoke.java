package dev.oreslang.runtime;
import java.nio.ByteBuffer;
import java.util.concurrent.*;
public final class ActorIoAllocationV1Smoke {
 static void check(boolean b){if(!b)throw new AssertionError("allocation invariant");}
 public static void main(String[] args)throws Exception{
  try(var executor=Executors.newFixedThreadPool(2)){
   for(int i=0;i<128;i++){
    var l=new ActorRetirementLedgerV1(3,8);var h=l.begin_handler();var entered=new CountDownLatch(1);var proceed=new CountDownLatch(1);boolean fail=i%2==1;
    var allocation=executor.submit(()->{try{return l.allocate_io(h,8,n->{entered.countDown();try{check(proceed.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){throw new IllegalStateException(e);}if(fail)throw new OutOfMemoryError("injected");return ByteBuffer.allocate(n);});}catch(OutOfMemoryError e){check("injected".equals(e.getMessage()));return null;}});
    try{
     check(entered.await(5,TimeUnit.SECONDS));
     var observe=executor.submit(()->{check(l.io_budget().used()==8&&l.stats().io()==1);var d=l.retirement_debt();check(d.allocating()==1&&d.io()==0&&d.handlers()==1&&d.free()==1&&d.used_bytes()==8&&!d.can_retire());try{l.launch_io(h,1);throw new AssertionError();}catch(IllegalStateException e){check("byte full".equals(e.getMessage()));}l.close();l.finish_handler(h);check(!l.try_retire());});
     observe.get(5,TimeUnit.SECONDS);
    }finally{proceed.countDown();}
    var a=allocation.get(5,TimeUnit.SECONDS);
    if(fail)check(a==null&&l.io_budget().used()==0&&l.stats().io()==0&&l.try_retire());
    else{check(a.buffer().capacity()==8&&l.io_budget().used()==8&&!l.try_retire());l.complete_io(a.ticket());l.start_callback(a.ticket());l.finish_handler(a.ticket());check(l.try_retire()&&l.io_budget().used()==0);}
   }
  }
  var l=new ActorRetirementLedgerV1(2,8);var h=l.begin_handler();try{l.allocate_io(h,8,n->ByteBuffer.allocate(n-1));throw new AssertionError();}catch(IllegalArgumentException expected){}check(l.io_budget().used()==0&&l.stats().io()==0);l.close();l.finish_handler(h);check(l.try_retire());
  System.out.println("JAVA_ALLOCATION_TRANSACTION_PASS|success=64|rollback=64|extent_mismatch=1");
 }
}
