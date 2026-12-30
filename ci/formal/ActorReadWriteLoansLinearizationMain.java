package dev.oreslang.runtime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Bounded linearizability check against an independent serial state oracle. */
public final class ActorReadWriteLoansLinearizationMain {
    private static final int ROUNDS = 64;
    private static final int[][] ORDERS = {{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}};
    private record Observation(long value, int begin, int end, ActorReadWriteLoans.Ticket ticket) {}
    private record Snapshot(int readers, int active, boolean writer, boolean initialHeld, boolean aHeld, boolean bHeld) {}
    private record Scenario(int initial, boolean stop, boolean sameOwner) {}
    private static void require(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
    private static Observation perform(AtomicInteger clock, Callable<ActorReadWriteLoans.Ticket> action, boolean control) throws Exception {
        int begin = clock.incrementAndGet();
        ActorReadWriteLoans.Ticket ticket = null;
        long value;
        try {
            ticket = action.call();
            value = control ? 0 : ticket == null ? 0 : ticket.epoch();
        } catch (IllegalStateException denied) {
            value = -1;
        }
        return new Observation(value, begin, clock.incrementAndGet(), ticket);
    }
    private static boolean compatible(Scenario s, Observation[] observations, Snapshot actual, int[] order) {
        int[] rank = new int[3];
        for (int i=0;i<3;i++) rank[order[i]]=i;
        for (int a=0;a<3;a++) for (int b=0;b<3;b++)
            if (observations[a].end() < observations[b].begin() && rank[a] >= rank[b]) return false;
        int[] ownerModes = {s.initial(),0,0};
        boolean closed=false;
        long epoch=s.initial()==0?0:1;
        boolean[] acquired=new boolean[2];
        for (int op:order) {
            long expected;
            if (op==2) {
                if(s.stop()) closed=true; else ownerModes[0]=0;
                expected=0;
            } else {
                int owner=op==0 || s.sameOwner()?1:2;
                int mode=op==0?1:2;
                boolean writer=false, active=false;
                for(int m:ownerModes) {writer|=m==2;active|=m!=0;}
                if(closed || ownerModes[owner]!=0) expected=-1;
                else if(writer || (mode==2 && active)) expected=0;
                else {ownerModes[owner]=mode;expected=++epoch;acquired[op]=true;}
            }
            if(expected!=observations[op].value()) return false;
        }
        int readers=0,active=0;boolean writer=false;
        for(int m:ownerModes){if(m!=0)active++;if(m==1)readers++;writer|=m==2;}
        return actual.equals(new Snapshot(readers,active,writer,!closed&&ownerModes[0]!=0,
            !closed&&acquired[0],!closed&&acquired[1]));
    }
    private static void history(ExecutorService pool, Scenario s) throws Exception {
        try(var gate=new ActorReadWriteLoans()) {
            Object root=new Object(), a=new Object(), b=s.sameOwner()?a:new Object();
            var seed=s.initial()==0?null:s.initial()==1?gate.tryRead(root):gate.tryWrite(root);
            require((seed==null)==(s.initial()==0),"seed admission");
            Runnable stopGate=gate::close;
            AtomicInteger clock=new AtomicInteger();
            CyclicBarrier start=new CyclicBarrier(3);
            Future<Observation> fa=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return perform(clock,()->gate.tryRead(a),false);});
            Future<Observation> fb=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return perform(clock,()->gate.tryWrite(b),false);});
            Future<Observation> fc=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return perform(clock,()->{if(s.stop())stopGate.run();else seed.close();return null;},true);});
            Observation[] obs={fa.get(10,TimeUnit.SECONDS),fb.get(10,TimeUnit.SECONDS),fc.get(10,TimeUnit.SECONDS)};
            Snapshot snapshot=new Snapshot(gate.readerCount(),gate.activeCount(),gate.hasWriter(),seed!=null&&seed.heldBy(root),
                obs[0].ticket()!=null&&obs[0].ticket().heldBy(a),obs[1].ticket()!=null&&obs[1].ticket().heldBy(b));
            boolean matches=false;
            for(int[] order:ORDERS)matches|=compatible(s,obs,snapshot,order);
            require(matches,"no legal serial history: "+s+" "+java.util.Arrays.toString(obs)+" "+snapshot);
            // Negative control: impossible final accounting must never match any serial history.
            Snapshot impossible=new Snapshot(snapshot.readers(),snapshot.active()+4,snapshot.writer(),snapshot.initialHeld(),snapshot.aHeld(),snapshot.bHeld());
            for(int[] order:ORDERS) require(!compatible(s,obs,impossible,order),"oracle accepted corrupt accounting");
            if(seed!=null)seed.close();
            for(Observation o:obs)if(o.ticket()!=null){o.ticket().close();o.ticket().close();}
            require(gate.activeCount()==0&&gate.readerCount()==0&&!gate.hasWriter(),"cleanup conservation");
        }
    }
    public static void main(String[] args) throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(3);
        int histories=0;
        try {
            for(int initial=0;initial<=2;initial++)for(boolean stop:new boolean[]{false,true}) {
                if(initial==0&&!stop)continue;
                for(boolean same:new boolean[]{false,true})for(int round=0;round<ROUNDS;round++) {
                    history(pool,new Scenario(initial,stop,same));histories++;
                }
            }
        } finally {pool.shutdownNow();require(pool.awaitTermination(10,TimeUnit.SECONDS),"worker shutdown");}
        require(histories==640,"incomplete histories");
        System.out.println("ACTUAL_LOAN_LINEARIZATION_HISTORIES="+histories+" NEGATIVE_CONTROLS="+histories);
    }
}
