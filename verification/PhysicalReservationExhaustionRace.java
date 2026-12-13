import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated JVM boundary test; reflection seeds counters before concurrent access. */
public final class PhysicalReservationExhaustionRace {
    private static void need(boolean ok) { if (!ok) throw new AssertionError("boundary mismatch"); }
    private static Field field(String name) throws Exception {
        Field f=PhysicalReservationLedgerV1.class.getDeclaredField(name); f.setAccessible(true); return f;
    }
    private static void race(ExecutorService pool, Callable<Void> action) throws Exception {
        var start=new CountDownLatch(1);
        var jobs=new ArrayList<Future<Void>>();
        for(int i=0;i<16;i++) jobs.add(pool.submit(()->{start.await();return action.call();}));
        start.countDown();
        for(var job:jobs)job.get(10,TimeUnit.SECONDS);
    }
    public static void main(String[] args) throws Exception {
        final long limit=(1L<<40)-1;
        var sequence=field("nextTicketSequence");
        var generations=field("generations");
        var pool=Executors.newFixedThreadPool(16);
        int issued=0, denied=0, reclaimed=0, duplicates=0, retired=0;
        try {
            for(int round=0;round<32;round++){
                var l=new PhysicalReservationLedgerV1(16,16);
                sequence.setLong(l,limit-2);
                var tokens=new ConcurrentLinkedQueue<Long>();
                var failures=new AtomicInteger();
                race(pool,()->{long t=l.reserveToken(1);if(t==0)failures.incrementAndGet();else tokens.add(t);return null;});
                need(tokens.size()==2&&failures.get()==14&&l.used()==2&&new HashSet<>(tokens).size()==2);
                for(long t:tokens){need(t!=-1L&&((t&limit)==limit-2||(t&limit)==limit-1));}
                issued+=tokens.size();denied+=failures.get();
                for(long token:tokens){
                    var wins=new AtomicInteger();
                    race(pool,()->{if(l.acknowledgeReclaimToken(token))wins.incrementAndGet();return null;});
                    need(wins.get()==1);reclaimed++;duplicates+=15;
                }
                need(l.used()==0&&l.reserveToken(1)==0);
                var object=l.reserve(1);need(object!=null&&l.acknowledgeReclaim(object));
                var terminal=new PhysicalReservationLedgerV1(2,2);
                java.util.Arrays.fill((long[])generations.get(terminal),-2L);
                long token=terminal.reserveToken(1);var receipt=terminal.reserve(1);
                need(token!=0&&receipt!=null&&terminal.used()==2);
                var wins=new AtomicInteger();
                race(pool,()->{if(terminal.acknowledgeReclaimToken(token))wins.incrementAndGet();return null;});
                need(wins.get()==1);wins.set(0);
                race(pool,()->{if(terminal.acknowledgeReclaim(receipt))wins.incrementAndGet();return null;});
                need(wins.get()==1&&terminal.used()==0&&terminal.reserveToken(1)==0&&terminal.reserve(1)==null);
                retired+=2;
            }
            // Run namespace seeding last: no production process observes this test state.
            var namespace=(AtomicInteger)field("NEXT_LEDGER_NAMESPACE").get(null);
            namespace.set(0x00ff_fffe);
            var tokens=new ConcurrentLinkedQueue<Long>();var failed=new AtomicInteger();
            race(pool,()->{
                PhysicalReservationLedgerV1 l;
                try{l=new PhysicalReservationLedgerV1(1,1);}catch(IllegalStateException e){failed.incrementAndGet();return null;}
                long t=l.reserveToken(1);need(t!=0&&t!=-1L&&l.acknowledgeReclaimToken(t));tokens.add(t);return null;
            });
            need(tokens.size()==2&&failed.get()==14&&new HashSet<>(tokens).size()==2&&namespace.get()==0x01000000);
            try{new PhysicalReservationLedgerV1(1,1);throw new AssertionError("namespace reused");}catch(IllegalStateException expected){}
            need(issued==64&&denied==448&&reclaimed==64&&duplicates==960&&retired==64);
            System.out.printf("JAVA_EXHAUSTION_RACE_PASS rounds=32 issued=%d denied=%d reclaimed=%d duplicates=%d retired=%d namespaces=2 namespace_denied=14%n",issued,denied,reclaimed,duplicates,retired);
        }finally{pool.shutdownNow();}
    }
}
