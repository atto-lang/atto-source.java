import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
import java.util.concurrent.*;
import java.util.ArrayList;

/** Host-only differential checks for shared object/primitive accounting. */
public final class PhysicalReservationManyOwner {
    private static void need(boolean ok) { if (!ok) throw new AssertionError("ledger mismatch"); }
    private static void phase(CyclicBarrier b) throws Exception { b.await(10, TimeUnit.SECONDS); }
    public static void main(String[] args) throws Exception {
        int cases=0, attempts=0, grants=0, denials=0, stale=0, foreign=0;
        for (int workers : new int[]{4,8,16,32}) {
            ExecutorService pool=Executors.newFixedThreadPool(workers);
            try {
                for (int mode=0; mode<3; ++mode) for (int quota : new int[]{0,1,8,32}) {
                    final int kind=mode;
                    var l=new PhysicalReservationLedgerV1(8L*quota,16);
                    var other=new PhysicalReservationLedgerV1(256,64);
                    var foreignObjects=new Receipt[32];
                    var foreignTokens=new long[32];
                    for(int i=0;i<32;i++){foreignObjects[i]=other.reserve(4); foreignTokens[i]=other.reserveToken(4);need(foreignObjects[i]!=null&&foreignTokens[i]!=0);}
                    var sync=new CyclicBarrier(workers+1);
                    var results=new boolean[workers];
                    var futures=new ArrayList<Future<?>>();
                    for(int i=0;i<workers;i++) {
                        final int k=i;
                        futures.add(pool.submit(()->{
                            phase(sync);
                            boolean token=kind==1||(kind==2&&(k&1)==1);
                            Receipt r=token?null:l.reserve(8);
                            long t=token?l.reserveToken(8):0;
                            results[k]=r!=null||t!=0;
                            phase(sync);phase(sync);
                            if(r!=null){need(!other.acknowledgeReclaim(r));need(l.acknowledgeReclaim(r));}
                            if(t!=0){need(!other.acknowledgeReclaimToken(t));need(l.acknowledgeReclaimToken(t));}
                            phase(sync);phase(sync);
                            if(r!=null)need(!l.acknowledgeReclaim(r));
                            if(t!=0)need(!l.acknowledgeReclaimToken(t));
                            phase(sync);
                            return null;
                        }));
                    }
                    phase(sync);phase(sync);
                    int n=0;for(boolean ok:results)if(ok)n++;
                    need(n==Math.min(Math.min(workers,quota),16)&&l.used()==8L*n);
                    phase(sync);phase(sync);need(l.used()==0);
                    long next=l.reserveToken(8);need((next!=0)==(quota>0));
                    phase(sync);phase(sync);
                    for(var f:futures)f.get(10,TimeUnit.SECONDS);
                    need(l.used()==(next==0?0:8));if(next!=0)need(l.acknowledgeReclaimToken(next));
                    need(l.used()==0&&other.used()==256);
                    for(int i=0;i<32;i++){need(other.acknowledgeReclaim(foreignObjects[i]));need(other.acknowledgeReclaimToken(foreignTokens[i]));}
                    need(other.used()==0);
                    cases++;attempts+=workers;grants+=n;denials+=workers-n;stale+=n;foreign+=n;
                }
            } finally {pool.shutdownNow();}
        }
        var full=new PhysicalReservationLedgerV1(-1L,2);
        long max=full.reserveToken(-1L);need(max!=0&&full.used()==-1L&&full.reserve(1)==null&&full.reserveToken(1)==0);
        need(full.acknowledgeReclaimToken(max)&&full.used()==0&&!full.acknowledgeReclaimToken(max));
        System.out.printf("JAVA_MANY_OWNER_PASS cases=%d attempts=%d grants=%d denials=%d stale=%d foreign=%d max=1%n",cases,attempts,grants,denials,stale,foreign);
    }
}
