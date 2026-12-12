import dev.oreslang.runtime.SourceCooperationQuantum;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.function.LongSupplier;

/** Standalone sequential differential probe; not a JMM or scheduler liveness proof. */
public final class SourceQuantumTransitionProbe {
    private static final long QUANTUM = 2_000_000L;
    private static final Field PHASE = field("pollPhase"), COUNT = field("backedgesThisDispatch"),
        DUE = field("pollDue"), PENDING = field("pendingHandoff"), ACK = field("acknowledgedCooperate"),
        START = field("dispatchStartedAtNanos"), LAST = field("lastCooperateAtNanos");
    private static Field field(String name) {
        try { Field f = SourceCooperationQuantum.class.getDeclaredField(name); f.setAccessible(true); return f; }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static final class Clock implements LongSupplier {
        long now; int reads;
        public long getAsLong() { reads++; return now; }
    }
    private static void require(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    public static void main(String[] args) throws ReflectiveOperationException {
        long cases = 0;
        long[][] times = {{0,0},{0,QUANTUM-1},{0,QUANTUM},{1,0},{Long.MIN_VALUE,Long.MAX_VALUE}};
        for (int cap : new int[]{128,512,65536}) {
            Clock clock = new Clock();
            SourceCooperationQuantum q = new SourceCooperationQuantum(clock,cap,QUANTUM);
            for (int phase=0;phase<128;phase++)
            for (long count : new long[]{0,1,127,cap-1L,cap,cap+1L,Long.MAX_VALUE-1,Long.MAX_VALUE})
            for (boolean due : new boolean[]{false,true}) {
                if (due && phase != 0) continue;
                for (boolean pending : new boolean[]{false,true})
                for (boolean ack : new boolean[]{false,true})
                for (boolean watchdog : new boolean[]{false,true})
                for (long[] t : times) {
                    boolean overdue = t[1]<t[0] || BigInteger.valueOf(t[1]).subtract(BigInteger.valueOf(t[0])).compareTo(BigInteger.valueOf(QUANTUM))>=0;
                    for (int action=0;action<5;action++) {
                        PHASE.setInt(q,phase); COUNT.setLong(q,count); DUE.setBoolean(q,due);
                        PENDING.setBoolean(q,pending); ACK.setBoolean(q,ack); START.setLong(q,t[0]); LAST.setLong(q,42);
                        clock.now=t[1]; clock.reads=0;
                        int ep=phase, er=0; long ec=count, es=t[0], el=42;
                        boolean ed=due, en=pending, ea=ack;
                        switch(action) {
                            case 0 -> { ep=(phase+1)%128; ec=count==Long.MAX_VALUE?count:count+1; ed=ep==0;
                                require(q.completedBackedgeNeedsCheck()==ed,"backedge result"); }
                            case 1 -> { ec=0; ed=false; en=pending || (!ack && count>=cap); ea=false; es=t[1]; er=1; q.beginDispatch(); }
                            case 2 -> { boolean request=due && (pending || watchdog || count>=cap || overdue);
                                ed=false; en=pending||request; er=due && !pending && !watchdog && count<cap?1:0;
                                require(q.shouldCooperateAtCheck(watchdog)==request,"check result"); }
                            case 3 -> { ed=false; en=false; ea=true; el=t[1]; er=1; q.recordedCooperate(); }
                            case 4 -> require(q.pendingHandoffOnNoYieldExit()==(pending||(!ack&&count>=cap)),"exit result");
                            default -> throw new AssertionError();
                        }
                        require(PHASE.getInt(q)==ep && COUNT.getLong(q)==ec && DUE.getBoolean(q)==ed
                            && PENDING.getBoolean(q)==en && ACK.getBoolean(q)==ea && START.getLong(q)==es
                            && LAST.getLong(q)==el && clock.reads==er,"transition/clock mismatch action="+action);
                        cases++;
                    }
                }
            }
        }
        System.out.println("SOURCE_QUANTUM_DIFFERENTIAL_PASS cases="+cases+" caps=3 phases=128 clock_cases=5");
    }
}
