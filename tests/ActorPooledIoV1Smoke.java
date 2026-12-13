package dev.oreslang.runtime;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
public final class ActorPooledIoV1Smoke {
 static void check(boolean ok){if(!ok)throw new AssertionError("pool invariant");}
 static void deny(Runnable f){try{f.run();}catch(IllegalStateException e){return;}throw new AssertionError("expected denial");}
 public static void main(String[] args)throws Exception{
  var pool=new ActorPooledIoV1.Pool(1,16);var l=new ActorRetirementLedgerV1(2,16);var h=l.begin_handler();
  for(int i=0;i<8192;i++){
   var w=new ActorPooledIoV1(pool,l,h);check(pool.available()==0&&l.io_budget().used()==16);
   w.run(b->{for(int j=0;j<b.capacity();j++)check(b.get(j)==0);b.put(0,(byte)42);});
   check(pool.available()==0&&l.io_budget().used()==16);check(w.settle((b,e)->check(e==null&&b.get(0)==42))==null);
   check(pool.available()==1&&l.io_budget().used()==0);
  }
  l.close();l.finish_handler(h);check(l.try_retire());
  var small=new ActorRetirementLedgerV1(2,15);var sh=small.begin_handler();deny(()->new ActorPooledIoV1(pool,small,sh));check(pool.available()==1);
  try(var executor=Executors.newFixedThreadPool(3)){
   for(int i=0;i<128;i++){
    var pipe=Pipe.open();try(var source=pipe.source();var sink=pipe.sink()){
     var ledger=new ActorRetirementLedgerV1(2,16);var handler=ledger.begin_handler();var w=new ActorPooledIoV1(pool,ledger,handler);var entered=new CountDownLatch(1);byte expected=(byte)i;
     var worker=executor.submit(()->w.run(b->{entered.countDown();check(source.read(b)==1);}));check(entered.await(5,TimeUnit.SECONDS));ledger.close();ledger.finish_handler(handler);check(w.request_cancel()&&!w.request_cancel());
     check(pool.available()==0&&!ledger.try_retire());deny(()->w.settle((b,e)->{}));check(sink.write(ByteBuffer.wrap(new byte[]{expected}))==1);worker.get(5,TimeUnit.SECONDS);
     var wins=new AtomicInteger();var losses=new AtomicInteger();var gate=new CountDownLatch(1);
     Callable<Void> settle=()->{check(gate.await(5,TimeUnit.SECONDS));try{check(w.settle((b,e)->{check(e==null&&b.get(0)==expected&&pool.available()==0&&!ledger.try_retire());wins.incrementAndGet();})==null);}catch(IllegalStateException e){losses.incrementAndGet();}return null;};
     var a=executor.submit(settle);var b=executor.submit(settle);gate.countDown();a.get(5,TimeUnit.SECONDS);b.get(5,TimeUnit.SECONDS);check(wins.get()==1&&losses.get()==1&&pool.available()==1&&ledger.try_retire());
    }
   }
  }
  var last=new ActorRetirementLedgerV1(2,16);var lh=last.begin_handler();var w=new ActorPooledIoV1(pool,last,lh);last.close();last.finish_handler(lh);var error=new RejectedExecutionException();w.fail_submission(error);deny(()->w.run(b->{}));
  check(w.settle((b,e)->{check(e==error&&b.get(0)==0);throw new IllegalArgumentException("callback");}) instanceof IllegalArgumentException);check(last.try_retire()&&pool.available()==1);
  System.out.println("JAVA_POOLED_IO_PASS|reuse=8192|pipe_reads=128|settlement_races=128");
 }
}
