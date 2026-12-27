import dev.atto.runtime.memory.MultiPoolReservationLedgerV1;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded host ledger history test; not a guest-runtime proof. */
public final class MultiPoolConcurrentHistory {
    private static final boolean[] BOTH = {true,true};
    private static final int[][] ORDERS = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
    private static void need(boolean ok) { if (!ok) throw new AssertionError("ledger invariant"); }
    private static long[] used(MultiPoolReservationLedgerV1 l) {
        long[] u = new long[2]; need(l.snapshot_into(u)); return u;
    }
    private static boolean matches(long[] cap,long[] peer,long[][] req,long[] token,int[] begin,int[] end,long[] observed) {
        for(int[] order:ORDERS) {
            boolean legal=true;
            for(int i=0;i<3;i++) for(int j=i+1;j<3;j++)
                if(end[order[j]]<begin[order[i]]) legal=false;
            if(!legal) continue;
            long[] u=peer.clone(); boolean[] accepted=new boolean[2];
            for(int k:order) {
                if(k==2) {u[0]-=peer[0];u[1]-=peer[1];continue;}
                accepted[k]=req[k][0]<=cap[0]-u[0] && req[k][1]<=cap[1]-u[1];
                if(accepted[k]) {u[0]+=req[k][0];u[1]+=req[k][1];}
            }
            if(accepted[0]==(token[0]!=0) && accepted[1]==(token[1]!=0) && Arrays.equals(u,observed)) return true;
        }
        return false;
    }
    private static void orderingControls() {
        long[] cap={1,1}, peer={1,1}, token={1,0}, observed={1,1};
        long[][] req={{1,1},{1,1}};
        need(!matches(cap,peer,req,token,new int[]{1,3,5},new int[]{2,4,6},observed));
        need(matches(cap,peer,req,token,new int[]{3,5,1},new int[]{4,6,2},observed));
    }
    public static void main(String[] args) throws Exception {
        orderingControls();
        int histories=0,stale=0,duplicate=0;
        ExecutorService pool=Executors.newFixedThreadPool(3);
        try {
            for(long ca=1;ca<=3;ca++) for(long cb=1;cb<=3;cb++)
            for(long pa=0;pa<=ca;pa++) for(long pb=0;pb<=cb;pb++)
            for(long a=1;a<=2;a++) for(long b=1;b<=2;b++)
            for(long x=1;x<=2;x++) for(long y=1;y<=2;y++) {
                long[] cap={ca,cb},peer={pa,pb};long[][] req={{a,b},{x,y}};
                var l=new MultiPoolReservationLedgerV1(cap,3);
                long old=l.reserve(BOTH,peer);need(old!=0);
                var clock=new AtomicInteger();var start=new CyclicBarrier(3);
                long[] token=new long[2];int[] begin=new int[3],end=new int[3];
                Future<?>[] jobs=new Future<?>[3];
                for(int i=0;i<3;i++) {final int k=i;jobs[i]=pool.submit(()->{
                    start.await(10,TimeUnit.SECONDS);begin[k]=clock.incrementAndGet();
                    if(k==2) need(l.acknowledge_reclaim(old));else token[k]=l.reserve(BOTH,req[k]);
                    end[k]=clock.incrementAndGet();return null;
                });}
                for(var job:jobs)job.get(10,TimeUnit.SECONDS);
                long[] snapshot=used(l);need(matches(cap,peer,req,token,begin,end,snapshot));
                need(!l.acknowledge_reclaim(old));need(Arrays.equals(snapshot,used(l)));stale++;
                for(long t:token)if(t!=0)need(l.acknowledge_reclaim(t));
                need(Arrays.equals(used(l),new long[2]));
                long next=l.reserve(BOTH,cap);need(next!=0);
                need(!l.acknowledge_reclaim(old));need(Arrays.equals(used(l),cap));stale++;
                var race=new CyclicBarrier(2);
                Callable<Boolean> release=()->{race.await(10,TimeUnit.SECONDS);return l.acknowledge_reclaim(next);};
                var first=pool.submit(release);var second=pool.submit(release);
                need(first.get(10,TimeUnit.SECONDS)!=second.get(10,TimeUnit.SECONDS));
                need(Arrays.equals(used(l),new long[2]));duplicate++;histories++;
            }
        } finally {pool.shutdownNow();}
        need(histories==1296 && stale==2592 && duplicate==1296);
        System.out.printf("JAVA_LEDGER_HISTORY_PASS histories=%d stale=%d duplicate_races=%d%n",histories,stale,duplicate);
    }
}
