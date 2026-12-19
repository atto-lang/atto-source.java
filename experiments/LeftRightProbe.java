import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

// Host-only fixed-slot scalar experiment; not compiler lowering.
public final class LeftRightProbe {
    record Snapshot(long version, long inverse) {}
    static final class Store {
        final AtomicLongArray tickets;
        final AtomicInteger active = new AtomicInteger();
        final AtomicBoolean writing = new AtomicBoolean();
        final long[][] data = {{0, ~0L}, {0, ~0L}};
        Store(int slots, long seed) {
            tickets = new AtomicLongArray(slots);
            for (int i=0;i<slots;i++) tickets.set(i,seed);
        }
        final class Guard implements AutoCloseable {
            final int id, side;
            final long ticket;
            final Thread owner = Thread.currentThread();
            boolean closed;
            Guard(int id, int side, long ticket) { this.id=id; this.side=side; this.ticket=ticket; }
            void check() {
                if (Thread.currentThread()!=owner || closed) throw new IllegalStateException("invalid guard");
            }
            Snapshot read() { check(); return new Snapshot(data[side][0],data[side][1]); }
            public void close() {
                check();
                if (!tickets.compareAndSet(id,ticket,ticket+1)) throw new AssertionError("lost lease");
                closed=true;
            }
        }
        Guard tryRead(int id) {
            if (id<0 || id>=tickets.length()) return null;
            long t=tickets.get(id);
            if ((t&1)!=0 || Long.compareUnsigned(t,-2L)>=0 || !tickets.compareAndSet(id,t,t+1)) return null;
            boolean success=false;
            try { Guard g=new Guard(id,active.get(),t+1); success=true; return g; }
            finally { if (!success) tickets.set(id,t+2); }
        }
        boolean tryPublish(long v) {
            if (!writing.compareAndSet(false,true)) return false;
            try {
                int old=active.get(), next=1-old;
                data[next][0]=v; data[next][1]=~v; active.set(next);
                for (int i=0;i<tickets.length();i++) {
                    long t=tickets.get(i);
                    if ((t&1)!=0) while (tickets.get(i)==t) Thread.onSpinWait();
                }
                data[old][0]=v; data[old][1]=~v;
                return true;
            } finally { writing.set(false); }
        }
    }
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    static void invalid(Runnable f) {
        try { f.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected rejection");
    }
    public static void main(String[] args) throws Exception {
        Store edge=new Store(1,-4L);
        check(edge.tryRead(-1)==null && edge.tryRead(1)==null);
        try (var g=edge.tryRead(0)) { check(g.read().version()==0); check(edge.tryRead(0)==null); }
        check(edge.tickets.get(0)==-2L && edge.tryRead(0)==null);
        Store s=new Store(4,0);
        try (var g=s.tryRead(0)) {
            var foreign=new FutureTask<Void>(()->{invalid(g::read); invalid(g::close); return null;});
            new Thread(foreign).start(); foreign.get(5,TimeUnit.SECONDS);
            check(g.read().version()==0);
        }
        var retired=s.tryRead(0); retired.close(); invalid(retired::read); invalid(retired::close);
        try { try (var g=s.tryRead(0)) { throw new IllegalArgumentException("test unwind"); } }
        catch (IllegalArgumentException expected) {}
        try (var g=s.tryRead(0)) { check(g.read().version()==0); }
        ExecutorService pool=Executors.newFixedThreadPool(4);
        CountDownLatch ready=new CountDownLatch(4), start=new CountDownLatch(1);
        try {
            var futures=new java.util.ArrayList<Future<?>>();
            for (int i=0;i<4;i++) { final int id=i; futures.add(pool.submit(()->{
                ready.countDown(); start.await(); long last=0;
                for (int j=0;j<50000;j++) try (var g=s.tryRead(id)) {
                    check(g!=null); var v=g.read(); check(v.inverse()==~v.version());
                    check(v.version()>=last && v.version()<=10000); last=v.version();
                }
                return null;
            })); }
            check(ready.await(5,TimeUnit.SECONDS)); start.countDown();
            for (long v=1;v<=10000;v++) check(s.tryPublish(v));
            for (var f:futures) f.get(10,TimeUnit.SECONDS);
            for (int i=0;i<4;i++) try (var g=s.tryRead(i)) { check(g.read().version()==10000); }
        } finally { pool.shutdownNow(); }
        System.out.println("PASS: 200000 reads, 10000 publications, unwind, foreign owner, retired guard, u64 exhaustion");
    }
}
