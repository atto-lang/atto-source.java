package dev.oreslang.runtime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public final class ActorIoBudgetV1Smoke {
 static void check(boolean b){if(!b)throw new AssertionError("budget invariant");}
 static void deny(Runnable f){try{f.run();}catch(IllegalStateException e){check("byte full".equals(e.getMessage()));return;}throw new AssertionError("expected byte denial");}
 public static void main(String[] args) throws Exception {
  for(long cap:new long[]{0,7,Long.MAX_VALUE}){
   var l=new ActorRetirementLedgerV1(4,cap);var h=l.begin_handler();var a=l.launch_io(h,cap/2);var b=l.launch_io(h,cap-cap/2);
   check(l.io_budget().used()==cap&&l.io_budget().free()==0);deny(()->l.launch_io(h,1));l.request_cancel(a);l.complete_io(a);l.start_callback(a);check(l.io_budget().used()==cap);l.finish_handler(a);check(l.io_budget().used()==cap-cap/2);
   l.complete_io(b);l.start_callback(b);l.finish_handler(b);l.finish_handler(h);l.close();check(l.try_retire()&&l.io_budget().used()==0);
  }
  for(int i=0;i<256;i++){
   var l=new ActorRetirementLedgerV1(4,8);var h=l.begin_handler();var go=new CountDownLatch(1);var ticket=new AtomicReference<ActorRetirementLedgerV1.Ticket>();var wins=new AtomicInteger();var denials=new AtomicInteger();var fault=new AtomicReference<Throwable>();
   Runnable compete=()->{try{go.await();try{var t=l.launch_io(h,8);check(ticket.compareAndSet(null,t));wins.incrementAndGet();}catch(IllegalStateException e){check("byte full".equals(e.getMessage()));denials.incrementAndGet();}}catch(Throwable e){fault.set(e);}};
   var x=new Thread(compete);var y=new Thread(compete);x.start();y.start();go.countDown();x.join();y.join();if(fault.get()!=null)throw new AssertionError(fault.get());check(wins.get()==1&&denials.get()==1&&l.io_budget().used()==8);
   deny(()->new ActorIoExecutionV1(l,h,Integer.MAX_VALUE));var t=ticket.get();l.request_cancel(t);l.complete_io(t);l.start_callback(t);check(l.io_budget().used()==8);l.finish_handler(t);
   var worker=new ActorIoExecutionV1(l,h,8);check(l.io_budget().used()==8);var done=worker.fail_submission(new RejectedExecutionException());check(done.buffer().capacity()==8&&l.io_budget().used()==8);l.start_callback(done.ticket());l.finish_handler(done.ticket());l.finish_handler(h);l.close();check(l.try_retire()&&l.io_budget().used()==0);
  }
  System.out.println("JAVA_BUDGET_PASS|races=256|rejection_cycles=256");
 }
}
