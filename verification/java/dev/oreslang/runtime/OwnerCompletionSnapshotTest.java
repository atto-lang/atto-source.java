package dev.oreslang.runtime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class OwnerCompletionSnapshotTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError("snapshot invariant");}
    private static void inv(OwnerCompletionPump.ResourceSnapshot s){
        check(s.free()>=0&&s.reserved()>=0&&s.ready()>=0&&s.running()>=0&&s.running()<=1&&s.retired()>=0);
        check(s.capacity()==s.free()+s.reserved()+s.ready()+s.running()+s.retired());
        check(s.drained()==(s.sealed()&&s.reserved()+s.ready()+s.running()==0));
    }
    private static void expect(OwnerCompletionPump p,int free,int reserved,int ready,int running,int retired,boolean sealed,boolean drained){
        var s=p.resourceSnapshot();inv(s);
        check(s.equals(new OwnerCompletionPump.ResourceSnapshot(s.capacity(),free,reserved,ready,running,retired,sealed,drained)));
    }
    private static final class CallbackFault extends RuntimeException {
        private static final long serialVersionUID=1L;
    }
    private static void await(CountDownLatch latch){
        try{check(latch.await(5,TimeUnit.SECONDS));}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    private static void activeOverlap()throws Exception{
        int cases=0;
        var pool=Executors.newSingleThreadExecutor();
        try{
            for(int n:new int[]{1,2,4})for(boolean last:new boolean[]{false,true})
            for(boolean fault:new boolean[]{false,true})for(boolean seal:new boolean[]{false,true})
            for(int round=0;round<64;round++){
                var p=OwnerCompletionPump.withSeed(n,last?-2L:0);
                var first=p.reserve();check(first!=null&&p.complete(first,7));
                var entry=new CountDownLatch(1);var done=new CountDownLatch(1);
                var producer=pool.submit(()->{
                    try{
                        await(entry);
                        expect(p,n-1,0,0,1,0,false,false);
                        check(p.runOne(0,v->{throw new AssertionError();})==OwnerCompletionPump.Result.FOREIGN);
                        var tickets=new java.util.ArrayList<OwnerCompletionPump.Ticket>();
                        for(int i=1;i<n;i++){var t=p.reserve();check(t!=null);tickets.add(t);}
                        expect(p,0,n-1,0,1,0,false,false);
                        check(p.reserve()==null&&!p.cancel(first)&&!p.complete(first,99));
                        if(seal)p.seal();
                        for(int i=0;i<tickets.size();i++)check(p.complete(tickets.get(i),8+i));
                        expect(p,0,0,n-1,1,0,seal,false);
                        return null;
                    }finally{done.countDown();}
                });
                try{
                    var r=p.runOne(0,v->{
                        check(v==7);entry.countDown();await(done);
                        expect(p,0,0,n-1,1,0,seal,false);
                        check(p.reserve()==null);
                        try{check(p.runOne(0,x->{throw new AssertionError();})==OwnerCompletionPump.Result.BUSY);}
                        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
                        if(fault)throw new CallbackFault();
                    });
                    check(!fault&&r==OwnerCompletionPump.Result.RAN);
                }catch(CallbackFault expected){check(fault);}
                finally{entry.countDown();}
                producer.get(5,TimeUnit.SECONDS);
                expect(p,last?0:1,0,n-1,0,last?1:0,seal,seal&&n==1);
                check(!p.complete(first,99)&&!p.cancel(first));
                for(int i=1;i<n;i++){long expected=7+i;check(p.runOne(0,v->check(v==expected))==OwnerCompletionPump.Result.RAN);}
                p.seal();expect(p,last?0:n,0,0,0,last?n:0,true,true);
                cases++;
            }
        }finally{pool.shutdownNow();}
        check(cases==1536);
        System.out.println("JAVA_ACTIVE_SNAPSHOT_OVERLAP_PASS cases="+cases);
    }
    public static void main(String[] args)throws Exception{
        activeOverlap();
        var p=OwnerCompletionPump.withSeed(2,-2L);
        expect(p,2,0,0,0,0,false,false);
        var a=p.reserve();var b=p.reserve();check(a!=null&&b!=null);
        expect(p,0,2,0,0,0,false,false);
        check(p.cancel(a));expect(p,0,1,0,0,1,false,false);
        check(p.complete(b,7));expect(p,0,0,1,0,1,false,false);
        p.seal();expect(p,0,0,1,0,1,true,false);
        check(p.runOne(0,v->{check(v==7);expect(p,0,0,0,1,1,true,false);})==OwnerCompletionPump.Result.RAN);
        expect(p,0,0,0,0,2,true,true);
        var exhausted=OwnerCompletionPump.withSeed(2,-1L);expect(exhausted,0,0,0,0,2,false,false);
        for(int r=0;r<32;r++){
            var q=new OwnerCompletionPump(8);var anchor=q.reserve();check(anchor!=null);
            var start=new CountDownLatch(1);
            var pool=Executors.newFixedThreadPool(2);
            try{
                var tasks=new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for(int j=0;j<2;j++)tasks.add(pool.submit(()->{
                    start.await();
                    for(int i=0;i<1024;i++){
                        var t=q.reserve();if(t!=null)check(q.cancel(t));inv(q.resourceSnapshot());
                    }
                    return null;
                }));
                start.countDown();
                for(int i=0;i<1024;i++){if(i==512)q.seal();var s=q.resourceSnapshot();inv(s);check(!s.drained()&&s.reserved()>=1);}
                for(var task:tasks)task.get(10,TimeUnit.SECONDS);
            } finally {pool.shutdownNow();}
            expect(q,7,1,0,0,0,true,false);
            check(q.complete(anchor,1));
            check(q.runOne(0,v->expect(q,7,0,0,1,0,true,false))==OwnerCompletionPump.Result.RAN);
            expect(q,8,0,0,0,0,true,true);
        }
        System.out.println("JAVA_SNAPSHOT_PASS samples=98304 rounds=32");
    }
}
