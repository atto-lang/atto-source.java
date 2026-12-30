package dev.oreslang.runtime;
import java.util.concurrent.*;

public final class OwnerSealedScanParity {
    private static void check(boolean ok){if(!ok)throw new AssertionError("sealed scan");}
    private static int rank(OwnerCompletionPump p){
        var s=p.resourceSnapshot();
        check(s.sealed()&&s.free()>=0&&s.reserved()>=0&&s.ready()>=0&&s.running()>=0&&s.running()<=1&&s.retired()>=0);
        check(s.capacity()==s.free()+s.reserved()+s.ready()+s.running()+s.retired());
        int r=3*s.reserved()+2*s.ready()+s.running();check(s.drained()==(r==0));return r;
    }
    private static final class Fault extends RuntimeException {private static final long serialVersionUID=1L;}
    private static void await(CountDownLatch l){
        try{check(l.await(5,TimeUnit.SECONDS));}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
    }
    public static void main(String[] args)throws Exception{
        int cases=0;var executor=Executors.newSingleThreadExecutor();
        try{
            for(int mode=0;mode<8;mode++)for(int round=0;round<32;round++){
                final int m=mode;
                var a=OwnerCompletionPump.withSeed(2,-2L);
                var made=new CompletableFuture<OwnerCompletionPump>();
                var start=new CountDownLatch(1);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
                var worker=executor.submit(()->{
                    var b=OwnerCompletionPump.withSeed(2,-2L);made.complete(b);await(start);
                    try{
                        var result=b.runOne(0,v->{check(v==7&&rank(b)==1);entered.countDown();await(release);check(rank(b)==1);if((m&2)!=0)throw new Fault();});
                        check((m&2)==0&&result==OwnerCompletionPump.Result.RAN);
                    }catch(Fault e){check((m&2)!=0);}
                    check(rank(b)==0);return null;
                });
                try{
                    var b=made.get(5,TimeUnit.SECONDS);
                    var x=a.reserve();var xc=a.reserve();var y=b.reserve();var yc=b.reserve();
                    check(x!=null&&xc!=null&&y!=null&&yc!=null);a.seal();b.seal();
                    check(rank(a)+rank(b)==12);
                    check(a.cancel(xc)&&b.cancel(yc)&&a.complete(x,42)&&b.complete(y,7));
                    int first=(m&4)!=0?rank(b):rank(a);check(first==2);
                    start.countDown();await(entered);
                    try{
                        var result=a.runOne(0,v->{
                            check(v==42&&rank(a)==1&&rank(b)==1);
                            int second=(m&4)!=0?rank(a):rank(b);
                            check(second==1&&first+second==3&&rank(a)+rank(b)==2);
                            check(a.reserve()==null&&b.reserve()==null&&!a.cancel(x)&&!b.cancel(y));
                            release.countDown();if((m&1)!=0)throw new Fault();
                        });
                        check((m&1)==0&&result==OwnerCompletionPump.Result.RAN);
                    }catch(Fault e){check((m&1)!=0);}
                    worker.get(5,TimeUnit.SECONDS);
                    check(rank(a)+rank(b)==0&&a.sealedAndDrained()&&b.sealedAndDrained());
                    check(a.resourceSnapshot().retired()==2&&b.resourceSnapshot().retired()==2);
                    check(!a.complete(x,99)&&!b.complete(y,99));cases++;
                }finally{start.countDown();release.countDown();}
            }
        }finally{executor.shutdownNow();}
        check(cases==256);
        System.out.println("SEALED_SCAN_PASS cases=256 conservative=256 active=256 guest=no");
    }
}
