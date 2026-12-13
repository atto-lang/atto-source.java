package dev.oreslang.runtime;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone exact-source JVM regression; no scheduler or guest execution claim. */
public final class TaskCancellationLinkReceiptTest {
    static void require(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    static int size(TaskCancellation t, String field) throws Exception {
        Field f=TaskCancellation.class.getDeclaredField(field); f.setAccessible(true);
        return ((Set<?>)f.get(t)).size();
    }
    static void empty(TaskCancellation source, TaskCancellation target) throws Exception {
        require(size(source,"observers")==0,"source retained link");
        require(size(target,"upstreamLinks")==0,"target retained link");
    }
    static void race(Runnable a,Runnable b) throws Exception {
        var go=new CountDownLatch(1); var failure=new AtomicReference<Throwable>();
        var x=Thread.startVirtualThread(()->{try{go.await();a.run();}catch(Throwable e){failure.compareAndSet(null,e);}});
        var y=Thread.startVirtualThread(()->{try{go.await();b.run();}catch(Throwable e){failure.compareAndSet(null,e);}});
        go.countDown();x.join(5000);y.join(5000);
        require(!x.isAlive()&&!y.isAlive(),"race timeout");
        if(failure.get()!=null)throw new AssertionError(failure.get());
    }
    public static void main(String[] args) throws Exception {
        var target=new TaskCancellation();
        for(int i=0;i<10000;i++) {
            var source=new TaskCancellation();
            var link=target.linkCancellationFrom(source);link.close();link.close();empty(source,target);
            source.cancel();require(!target.isCancelled(),"closed link fired");
        }
        for(int i=0;i<1000;i++) {
            var source=new TaskCancellation();var dest=new TaskCancellation();
            source.cancel("first");dest.linkCancellationFrom(source);
            require(dest.isCancelled()&&"linked:first".equals(dest.cancellationReason()),"immediate delivery lost");empty(source,dest);
            var retired=new TaskCancellation();retired.retire();
            dest.linkCancellationFrom(retired);empty(retired,dest);
        }
        int delivered=0;
        for(int i=0;i<512;i++) {
            var source=new TaskCancellation();var dest=new TaskCancellation();var count=new AtomicInteger();
            dest.onCancel(count::incrementAndGet);var link=dest.linkCancellationFrom(source);
            race(source::cancel,link::close);empty(source,dest);
            require(count.get()==(dest.isCancelled()?1:0),"duplicate delivery");delivered+=count.get();
        }
        for(int i=0;i<512;i++) {
            var source=new TaskCancellation();var dest=new TaskCancellation();
            race(()->dest.linkCancellationFrom(source),dest::retire);empty(source,dest);
            source.cancel();require(!dest.isCancelled(),"retired target revived");
        }
        for(int i=0;i<512;i++) {
            var source=new TaskCancellation();var dest=new TaskCancellation();
            race(()->dest.linkCancellationFrom(source),source::retire);empty(source,dest);
            require(!dest.isCancelled(),"retired source delivered");
        }
        // Revocation barrier and lifetime edges are unaffected by link retirement.
        var root=new TaskCancellation();var child=root.child();var linked=new TaskCancellation();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var seen=new AtomicInteger();
        linked.linkCancellationFrom(child);child.onRevoke(()->{entered.countDown();try{release.await();}catch(InterruptedException e){throw new AssertionError(e);}});
        child.onCancel(seen::incrementAndGet);var t=Thread.startVirtualThread(root::cancel);
        require(entered.await(5,java.util.concurrent.TimeUnit.SECONDS),"revocation not entered");
        require(!linked.isCancelled()&&seen.get()==0,"early observer");
        boolean denied=false;try{root.retire();}catch(IllegalStateException e){denied=true;}
        require(denied,"parent retired with child");child.retire();release.countDown();t.join(5000);
        require(!t.isAlive()&&seen.get()==1&&linked.isCancelled(),"observer lost");empty(child,linked);root.retire();
        System.out.printf("JAVA_LINK_RECEIPT_PASS closed=10000 immediate=1000 races=1536 delivered=%d barrier=1%n",delivered);
    }
}
