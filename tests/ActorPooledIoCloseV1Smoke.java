package dev.oreslang.runtime;
import java.util.concurrent.*;
public final class ActorPooledIoCloseV1Smoke {
 static void check(boolean b){if(!b)throw new AssertionError("pool drain invariant");}
 static void closed(Runnable r){try{r.run();}catch(IllegalStateException e){check("pool closed".equals(e.getMessage()));return;}throw new AssertionError("expected pool closed");}
 public static void main(String[] args)throws Exception{
  try(var executor=Executors.newFixedThreadPool(2)){
   for(int i=0;i<256;i++){
    var p=new ActorPooledIoV1.Pool(2,8);var l=new ActorRetirementLedgerV1(3,16);var h=l.begin_handler();var w=new ActorPooledIoV1(p,l,h);
    var entered=new CountDownLatch(1);var gate=new CountDownLatch(1);var worker=executor.submit(()->w.run(b->{entered.countDown();check(gate.await(5,TimeUnit.SECONDS));b.put(0,(byte)42);}));
    try{check(entered.await(5,TimeUnit.SECONDS));p.close();p.close();var s=p.drain_status();check(s.closed()&&s.capacity()==2&&s.available()==1&&s.leased()==1&&!s.drained());closed(()->new ActorPooledIoV1(p,l,h));check(l.io_budget().used()==8);l.close();l.finish_handler(h);check(w.request_cancel()&&!l.try_retire());}finally{gate.countDown();}
    worker.get(5,TimeUnit.SECONDS);check(!p.drain_status().drained()&&!l.try_retire());check(w.settle((b,e)->check(e==null&&b.get(0)==42&&!p.drain_status().drained()&&!l.try_retire()))==null);check(p.drain_status().drained()&&l.try_retire());
   }
   for(int i=0;i<256;i++){
    var p=new ActorPooledIoV1.Pool(1,8);var l=new ActorRetirementLedgerV1(2,8);var h=l.begin_handler();var gate=new CountDownLatch(1);
    var a=executor.submit(()->{check(gate.await(5,TimeUnit.SECONDS));try{var w=new ActorPooledIoV1(p,l,h);w.run(b->{});check(w.settle((b,e)->{})==null);return true;}catch(IllegalStateException e){check("pool closed".equals(e.getMessage()));return false;}});
    var b=executor.submit(()->{check(gate.await(5,TimeUnit.SECONDS));p.close();return true;});gate.countDown();a.get(5,TimeUnit.SECONDS);b.get(5,TimeUnit.SECONDS);
    check(p.drain_status().drained()&&l.io_budget().used()==0);closed(()->new ActorPooledIoV1(p,l,h));l.close();l.finish_handler(h);check(l.try_retire());
   }
  }
  System.out.println("JAVA_POOL_CLOSE_PASS|active=256|races=256");
 }
}
