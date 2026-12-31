package dev.oreslang.runtime;
import java.util.concurrent.*;
public final class ActorPooledIoReleaseV1Smoke {
 static void check(boolean b){if(!b)throw new AssertionError("release invariant");}
 public static void main(String[] args)throws Exception{
  try(var executor=Executors.newSingleThreadExecutor()){
   for(int i=0;i<256;i++){
    var p=new ActorPooledIoV1.Pool(2,8);var l=new ActorRetirementLedgerV1(3,16);var h=l.begin_handler();var w=new ActorPooledIoV1(p,l,h);
    check(p.snapshot().storage_bytes()==16&&!p.release_storage()&&!p.try_retire_after_storage_release(l));p.close();l.close();w.run(b->b.put(0,(byte)42));
    var entered=new CountDownLatch(1);var gate=new CountDownLatch(1);
    var done=executor.submit(()->w.settle((b,e)->{check(e==null&&b.get(0)==42);entered.countDown();check(gate.await(5,TimeUnit.SECONDS));}));
    try{check(entered.await(5,TimeUnit.SECONDS));check(!p.release_storage()&&!p.try_retire_after_storage_release(l));}finally{gate.countDown();}
    check(done.get(5,TimeUnit.SECONDS)==null);check(p.release_storage()&&p.release_storage());var s=p.snapshot();check(s.capacity()==2&&s.extent()==8&&s.available()==2&&s.storage_bytes()==0&&p.drain_status().drained());
    check(!p.try_retire_after_storage_release(l)&&!l.stats().retired());l.finish_handler(h);check(p.try_retire_after_storage_release(l)&&p.try_retire_after_storage_release(l));
    try{new ActorPooledIoV1(p,l,h);throw new AssertionError();}catch(IllegalStateException e){check("pool closed".equals(e.getMessage()));}
   }
  }
  for(int i=0;i<128;i++){
   var p=new ActorPooledIoV1.Pool(2,8);var a=new ActorRetirementLedgerV1(3,16);var b=new ActorRetirementLedgerV1(3,16);var h=a.begin_handler();var k=b.begin_handler();
   try{new ActorPooledIoV1(p,b,h);throw new AssertionError("foreign admission");}catch(IllegalStateException e){check("obligation".equals(e.getMessage()));}
   var w=new ActorPooledIoV1(p,a,h);w.run(buf->buf.put(0,(byte)42));check(w.settle((buf,e)->check(e==null&&buf.get(0)==42))==null);
   if((i&1)!=0){var other=new ActorPooledIoV1(p,b,k);other.run(buf->{});check(other.settle((buf,e)->check(e==null))==null);}
   a.close();b.close();a.finish_handler(h);b.finish_handler(k);p.close();check(p.release_storage());
   check(!p.try_retire_after_storage_release(b)&&!b.stats().retired());
   check(p.try_retire_after_storage_release(a)==((i&1)==0));check(a.stats().retired()==((i&1)==0));
   check(a.try_retire()&&b.try_retire());
  }
  {var p=new ActorPooledIoV1.Pool(1,8);var l=new ActorRetirementLedgerV1(1);p.close();l.close();check(p.release_storage());check(!p.try_retire_after_storage_release(l)&&!l.stats().retired());}
  System.out.println("JAVA_POOL_ASSOCIATION_PASS|cases=128");
  System.out.println("JAVA_POOL_RELEASE_PASS|cases=256");
 }
}
