package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class ActorDeploymentCoordinatorOracle {
    private static final String A="a".repeat(64), B="b".repeat(64);
    private static final ActorUpgradeEpochGate.Image V1=new ActorUpgradeEpochGate.Image(A,A,A,A);
    private static final ActorUpgradeEpochGate.Image V2=new ActorUpgradeEpochGate.Image(B,A,A,A);
    private static final AtomicInteger checks=new AtomicInteger();
    private static void require(boolean value,String msg) {
        checks.incrementAndGet();
        if(!value)throw new AssertionError(msg);
    }
    private static void deny(Runnable action) {
        try { action.run(); } catch(IllegalStateException expected) { checks.incrementAndGet(); return; }
        throw new AssertionError("expected denial");
    }
    private static void await(CountDownLatch l) throws InterruptedException {
        require(l.await(10,TimeUnit.SECONDS),"timeout");
    }
    private static void round(ExecutorService pool,boolean abort) throws Exception {
        var c=new ActorDeploymentCoordinatorV1(7,V1,8,16,128);
        var foreign=new ActorDeploymentCoordinatorV1(8,V1,8,16,128);
        var pin=c.pin();
        byte[] bytes={1}; require(c.admit(bytes)==1,"first"); bytes[0]=99;
        var d=c.dispatch();
        require(d.sequence()==1 && d.epoch()==1 && d.payload()[0]==1,"immutable delivery");
        foreign.admit(new byte[]{9}); var alien=foreign.dispatch();
        deny(()->c.complete(alien));
        var start=new CountDownLatch(1);
        Callable<ActorDeploymentCoordinatorV1.Preparation> compete=()->{
            await(start);
            try{return c.prepare(1,V2);}catch(IllegalStateException expected){return null;}
        };
        var a=pool.submit(compete); var b=pool.submit(compete); start.countDown();
        var pa=a.get(10,TimeUnit.SECONDS);var pb=b.get(10,TimeUnit.SECONDS);
        require((pa==null)!=(pb==null),"one prepare winner");
        var p=pa==null?pb:pa;
        deny(c::pin); require(c.admit(new byte[]{2})==2 && c.dispatch()==null,"queue frozen");
        require(!c.publish(p),"both barriers");
        if(abort) {
            c.complete(d); require(!c.publish(p),"pin blocks"); pin.close();
        } else {
            pin.close(); require(!c.publish(p),"mail blocks"); c.complete(d);
        }
        pin.close(); deny(()->c.complete(d));
        var observed=new CountDownLatch(1);var terminal=new CountDownLatch(1);
        var observer=pool.submit(()->{
            require(c.publication().epoch()==1,"before"); observed.countDown();
            for(int i=0;i<128;i++){
                var v=c.publication();
                require(v.actorId()==7 && ((v.epoch()==1 && v.image().equals(V1) && v.completedThrough()==0)
                     || (v.epoch()==2 && v.image().equals(V2) && v.completedThrough()==1)),"coherent publication");
            }
            await(terminal);
            require(c.publication().epoch()==(abort?1:2),"after");return null;
        });
        var writer=pool.submit(()->{await(observed);try{
            if(abort)c.abort(p);else require(c.publish(p),"publish");
        }finally{terminal.countDown();}return null;});
        writer.get(10,TimeUnit.SECONDS);observer.get(10,TimeUnit.SECONDS);
        deny(()->c.publish(p));deny(()->c.abort(p));
        if(!abort)deny(()->c.prepare(1,V1));
        require(c.mailboxSnapshot().routeEpoch()==c.publication().epoch(),"epoch parity");
        var next=c.dispatch();
        require(next.sequence()==2 && next.epoch()==(abort?1:2),"preserved queue");
        c.complete(next); deny(()->c.complete(next));
        require(c.mailboxSnapshot().retainedMessages()==0,"credits restored");
        var fresh=c.prepare(abort?1:2,abort?V2:V1);
        require(c.publish(fresh) && c.publication().completedThrough()==2,"fresh generation");
    }
    public static void main(String[] args) throws Exception {
        var pool=Executors.newFixedThreadPool(4);
        try{for(int i=0;i<64;i++){round(pool,false);round(pool,true);}}
        finally{pool.shutdownNow();require(pool.awaitTermination(10,TimeUnit.SECONDS),"shutdown");}
        System.out.println("ACTUAL_COORDINATOR_HOST_PASS rounds=128 observations=16384 checks="+checks.get());
    }
}
