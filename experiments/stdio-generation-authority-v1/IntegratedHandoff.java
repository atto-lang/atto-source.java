// Composed serialized host reference; not a guest ABI or physical frame allocator.
// All mutating operations share the monitor. Caller authenticates the host and
// certifies that frame access has ended before retirement or exit.
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

public final class IntegratedHandoff {
    private final GenerationAuthority authority;
    private final long[] generation, serial, carrier, wait;
    private final boolean[] retired, settled;
    public IntegratedHandoff(int slots) {
        authority = new GenerationAuthority(slots);
        generation = new long[slots]; serial = new long[slots];
        carrier = new long[slots]; wait = new long[slots];
        retired = new boolean[slots]; settled = new boolean[slots];
    }
    public long domain() { return authority.domain(); }
    private boolean exact(long d, int i, long g) {
        return d == domain() && i >= 0 && i < generation.length && g != 0 && generation[i] == g;
    }
    private boolean live(long d, int i, long g) { return exact(d, i, g) && authority.live(d, i, g); }
    private boolean owns(long d, int i, long g, long c) { return exact(d, i, g) && c != 0 && carrier[i] == c; }
    public synchronized long start(int i) {
        long g = authority.start(i);
        if (g != 0) { generation[i] = g; serial[i] = 0; }
        return g;
    }
    public synchronized long enter(long d, int i, long g) {
        if (!live(d,i,g) || carrier[i] != 0 || wait[i] != 0 || serial[i] == -1L) return 0;
        return carrier[i] = ++serial[i];
    }
    public synchronized long park(long d, int i, long g, long c) {
        if (!live(d,i,g) || !owns(d,i,g,c) || wait[i] != 0 || serial[i] == -1L) return 0;
        long w = authority.reserve(d,i,g);
        if (w != 0) { wait[i] = w; retired[i] = false; settled[i] = false; }
        return w;
    }
    private boolean exactWait(long d,int i,long g,long w) { return exact(d,i,g) && w != 0 && wait[i] == w; }
    public synchronized boolean complete(long d,int i,long g,long w) {
        if (!live(d,i,g) || !exactWait(d,i,g,w) || settled[i]) return false;
        settled[i] = true; return true;
    }
    private void release(long d,int i,long g) {
        check(authority.release(d,i,g,wait[i]));
        wait[i] = 0; retired[i] = false; settled[i] = false;
    }
    public synchronized boolean retire(long d,int i,long g,long c,long w) {
        if (!owns(d,i,g,c) || !exactWait(d,i,g,w) || retired[i]) return false;
        carrier[i] = 0; retired[i] = true;
        if (!live(d,i,g)) release(d,i,g);
        return true;
    }
    // Claim the next physical carrier before releasing the reservation.
    public synchronized long dispatch(long d,int i,long g,long w) {
        if (!live(d,i,g) || !exactWait(d,i,g,w) || !retired[i] || !settled[i] || carrier[i] != 0 || serial[i] == -1L) return 0;
        long c = ++serial[i]; carrier[i] = c; release(d,i,g); return c;
    }
    public synchronized boolean exit(long d,int i,long g,long c) {
        if (!owns(d,i,g,c) || wait[i] != 0) return false;
        carrier[i] = 0; return true;
    }
    public synchronized boolean revoke(long d,int i,long g) {
        if (!live(d,i,g) || !authority.revoke(d,i,g)) return false;
        if (wait[i] != 0 && retired[i]) release(d,i,g);
        return true;
    }
    public synchronized boolean reclaim(long d,int i,long g,boolean quiesced) {
        if (!exact(d,i,g) || carrier[i] != 0 || wait[i] != 0 || !authority.reclaim(d,i,g,quiesced)) return false;
        generation[i] = 0; return true;
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static void sequential() {
        var a = new IntegratedHandoff(2); var b = new IntegratedHandoff(1);
        long d = a.domain(), foreign = b.domain(), old = 0, oldWait = 0;
        long peer = a.start(1);
        for (int i=0;i<100000;i++) {
            long g=a.start(0), c=a.enter(d,0,g), w=a.park(d,0,g,c);
            check(g!=0 && c!=0 && w!=0);
            check(a.park(foreign,0,g,c)==0 && !a.complete(foreign,0,g,w));
            check(!a.complete(d,0,old,oldWait) && !a.retire(d,0,g,c+1,w));
            check(a.enter(d,0,g)==0 && !a.exit(d,0,g,c));
            if ((i&1)==0) { check(a.complete(d,0,g,w)); check(a.dispatch(d,0,g,w)==0); check(a.retire(d,0,g,c,w)); }
            else { check(a.retire(d,0,g,c,w)); check(a.dispatch(d,0,g,w)==0); check(a.complete(d,0,g,w)); }
            long next=a.dispatch(d,0,g,w); check(next!=0 && next!=c && a.dispatch(d,0,g,w)==0);
            long w2=a.park(d,0,g,next); check(w2!=0 && w2!=w && !a.complete(d,0,g,w));
            check(a.revoke(d,0,g) && !a.reclaim(d,0,g,true));
            check(a.dispatch(d,0,g,w2)==0 && !a.complete(d,0,g,w2));
            check(a.retire(d,0,g,next,w2) && !a.reclaim(d,0,g,false));
            check(a.reclaim(d,0,g,true) && a.live(d,1,peer)); old=g; oldWait=w2;
        }
        long g=a.start(0); a.serial[0]=-2L;
        long c=a.enter(d,0,g); check(c==-1L && a.park(d,0,g,c)==0 && a.exit(d,0,g,c));
        check(a.enter(d,0,g)==0 && a.revoke(d,0,g) && a.reclaim(d,0,g,true));
        System.out.println("COMPOSED_PASS generations=100000 waits=200000 dispatches=100000 abandonment=100000 exhaustion=PASS");
    }
    static void race() throws Exception {
        final int rounds=10000; var a=new IntegratedHandoff(1); long d=a.domain();
        var barrier=new CyclicBarrier(3); var failure=new AtomicReference<Throwable>();
        long[] data=new long[3]; boolean[] revoked=new boolean[1];
        Thread dispatcher=new Thread(()->{try{for(int i=0;i<rounds;i++){barrier.await();data[2]=a.dispatch(d,0,data[0],data[1]);barrier.await();}}catch(Throwable t){failure.set(t);barrier.reset();}});
        Thread revoker=new Thread(()->{try{for(int i=0;i<rounds;i++){barrier.await();revoked[0]=a.revoke(d,0,data[0]);barrier.await();}}catch(Throwable t){failure.set(t);barrier.reset();}});
        dispatcher.start();revoker.start();int claimed=0;
        for(int i=0;i<rounds;i++) {
            long g=a.start(0), c=a.enter(d,0,g), w=a.park(d,0,g,c);
            check(a.complete(d,0,g,w) && a.retire(d,0,g,c,w));
            data[0]=g;data[1]=w;data[2]=0;revoked[0]=false;
            barrier.await();barrier.await();check(revoked[0] && failure.get()==null);
            if(data[2]!=0){claimed++;check(!a.reclaim(d,0,g,true));check(a.exit(d,0,g,data[2]));}
            check(a.reclaim(d,0,g,true));
        }
        dispatcher.join();revoker.join();check(failure.get()==null);
        System.out.println("RACE_PASS rounds="+rounds+" dispatch_wins="+claimed+" revoke_wins="+(rounds-claimed));
    }
    public static void main(String[] args) throws Exception { sequential(); race(); }
}
