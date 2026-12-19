import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

// Host experiment: trusted owner tokens, scalar copy-out, one serialized writer.
public final class LogicalGuardProbe {
    record Snapshot(long version, long inverse) {}
    static final class Store {
        final AtomicLongArray tickets = new AtomicLongArray(2);
        final AtomicInteger active = new AtomicInteger();
        final long[][] copies = {{0, ~0L}, {0, ~0L}};
        boolean pending;
        int old, cursor;
        long observed, target;
        boolean watching;
        final class Guard {
            private final Object owner;
            private final int slot, side;
            private final long ticket;
            private boolean cancelled, retired;
            Guard(Object owner, int slot, int side, long ticket) {
                this.owner=owner; this.slot=slot; this.side=side; this.ticket=ticket;
            }
            private void check(Object who) {
                if (who != owner || retired) throw new IllegalStateException("invalid loan");
            }
            synchronized Snapshot read(Object who) {
                check(who);
                if (cancelled) throw new IllegalStateException("cancelled loan");
                return new Snapshot(copies[side][0], copies[side][1]);
            }
            synchronized void cancel(Object who) { check(who); cancelled=true; }
            synchronized void retire(Object who) {
                check(who);
                if (!tickets.compareAndSet(slot,ticket,ticket+1)) throw new AssertionError("lost ticket");
                retired=true;
            }
        }
        Guard acquire(Object owner, int slot) {
            if (owner==null || slot<0 || slot>=tickets.length()) return null;
            long t=tickets.get(slot);
            if ((t&1)!=0 || Long.compareUnsigned(t,-2L)>=0 || !tickets.compareAndSet(slot,t,t+1)) return null;
            boolean success=false;
            try { Guard g=new Guard(owner,slot,active.get(),t+1); success=true; return g; }
            finally { if (!success) tickets.set(slot,t+2); }
        }
        boolean publish(long v) {
            if (pending) return false;
            old=active.get(); target=v; cursor=0; watching=false;
            copies[1-old][0]=v; copies[1-old][1]=~v;
            active.set(1-old); pending=true; return true;
        }
        int step() {
            if (!pending) return 0;
            while (cursor<tickets.length()) {
                if (!watching) { observed=tickets.get(cursor); watching=true; }
                if ((observed&1)!=0 && tickets.get(cursor)==observed) return 1;
                cursor++; watching=false;
            }
            copies[old][0]=target; copies[old][1]=~target; pending=false; return 2;
        }
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void reject(Runnable f) {
        try { f.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) throws Exception {
        var s=new Store(); Object a=new Object(), b=new Object();
        var g=s.acquire(a,0); check(g.read(a).version()==0);
        var carrier=Executors.newSingleThreadExecutor();
        try {
            carrier.submit(()->{ check(g.read(a).version()==0); reject(()->g.read(b)); reject(()->g.retire(b)); }).get(5,TimeUnit.SECONDS);
            check(s.publish(1)); check(s.step()==1);
            carrier.submit(()->g.cancel(a)).get(5,TimeUnit.SECONDS);
            reject(()->g.read(a)); check(s.step()==1); check(s.acquire(b,0)==null);
            var fresh=s.acquire(b,1); check(fresh.read(b).version()==1); fresh.retire(b);
            carrier.submit(()->g.retire(a)).get(5,TimeUnit.SECONDS); check(s.step()==2);
            var newer=s.acquire(b,0); reject(()->g.retire(a)); check(newer.read(b).version()==1); newer.retire(b);
            s.tickets.set(0,-4L); // quiescent fixture only; not a live reset operation
            var edge=s.acquire(a,0); check(edge!=null); edge.retire(a); check(s.acquire(a,0)==null);
        } finally { carrier.shutdownNow(); }
        var concurrent=new Store(); var pool=Executors.newFixedThreadPool(2);
        var ready=new CountDownLatch(2); var go=new CountDownLatch(1);
        try {
            var f=new java.util.ArrayList<Future<?>>();
            for (int i=0;i<2;i++) { final int id=i; f.add(pool.submit(()->{
                Object owner=new Object(); ready.countDown(); go.await(); long last=0;
                for(int j=0;j<40000;j++) { var loan=concurrent.acquire(owner,id); check(loan!=null);
                    try { var v=loan.read(owner); check(v.inverse()==~v.version() && v.version()>=last && v.version()<=5000); last=v.version(); }
                    finally { loan.retire(owner); }
                } return null;
            })); }
            check(ready.await(5,TimeUnit.SECONDS)); go.countDown();
            for(long v=1;v<=5000;v++) { check(concurrent.publish(v)); while(concurrent.step()==1) Thread.yield(); }
            for(var x:f)x.get(10,TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        System.out.println("PASS: logical owner migration, cancellation vs retirement, stale guard, exhaustion, 80000 reads / 5000 publications");
    }
}
