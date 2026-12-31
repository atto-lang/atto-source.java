package dev.oreslang.runtime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public final class ActorIoSubmissionV1Smoke {
 static void check(boolean b){if(!b)throw new AssertionError("submission invariant");}
 public static void main(String[] args) throws Exception {
  var executor=Executors.newSingleThreadExecutor();executor.shutdown();
  for(int i=0;i<256;i++){
   var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var w=new ActorIoExecutionV1(l,h,1);
   try{w.fail_submission(null);throw new AssertionError();}catch(NullPointerException expected){}check(l.stats().io()==1);
   l.close();l.finish_handler(h);if(i%2==1)check(w.request_cancel());
   RejectedExecutionException failure;try{executor.submit(()->w.run(b->{throw new AssertionError();}));throw new AssertionError();}catch(RejectedExecutionException e){failure=e;}
   var c=w.fail_submission(failure);check(c.error()==failure&&c.buffer().get(0)==0&&!l.try_retire());
   try{w.run(b->{throw new AssertionError();});throw new AssertionError();}catch(IllegalStateException expected){check("already started".equals(expected.getMessage()));}
   l.start_callback(c.ticket());l.finish_handler(c.ticket());check(l.try_retire());
  }
  for(int i=0;i<256;i++){
   var l=new ActorRetirementLedgerV1(2);var h=l.begin_handler();var w=new ActorIoExecutionV1(l,h,1);l.close();l.finish_handler(h);
   var go=new CountDownLatch(1);var ran=new AtomicInteger();var denied=new AtomicInteger();var fault=new AtomicReference<Throwable>();var result=new AtomicReference<ActorIoExecutionV1.Completion>();var failure=new RejectedExecutionException();
   Runnable worker=()->{try{go.await();var c=w.run(b->{ran.incrementAndGet();b.put(0,(byte)9);});check(result.compareAndSet(null,c));}catch(IllegalStateException e){denied.incrementAndGet();}catch(Throwable e){fault.set(e);}};
   Runnable reject=()->{try{go.await();var c=w.fail_submission(failure);check(result.compareAndSet(null,c));}catch(IllegalStateException e){denied.incrementAndGet();}catch(Throwable e){fault.set(e);}};
   var a=new Thread(worker);var b=new Thread(reject);a.start();b.start();go.countDown();a.join();b.join();if(fault.get()!=null)throw new AssertionError(fault.get());
   var c=result.get();check(c!=null&&denied.get()==1);check(c.error()==null?(ran.get()==1&&c.buffer().get(0)==9):(ran.get()==0&&c.error()==failure&&c.buffer().get(0)==0));
   check(l.stats().callbacks()==1&&!l.try_retire());l.start_callback(c.ticket());l.finish_handler(c.ticket());check(l.try_retire());
  }
  System.out.println("JAVA_SUBMISSION_PASS|rejected=256|races=256");
 }
}
