import java.util.TreeMap;

/** Serialized host model of a quorum-committed command log, NOT a consensus engine.
 *  The trusted authority atomically orders membership observations and commands.
 *  A materialized replica must never accept independent mutations.
 */
public final class QuorumJournalReference {
    public enum Kind { COMMIT, SEAL, TRANSFER, PUBLISH }
    public enum Status { OK, RETRY, NO_QUORUM, STALE, PHASE, GAP, EXPIRED, CONFLICT, EXHAUSTED }
    public record Command(Kind kind, long owner, long epoch, long generation, long seq, long delta) {}
    public record Receipt(Status status, long index, long value) {}
    public record Snapshot(long owner, long epoch, long generation, long tail, long value, long index, int phase, int rows) {}
    private record Entry(long delta, long value) {}
    private final int window;
    private final TreeMap<Long, Entry> journal = new TreeMap<>();
    private long owner, epoch, generation=1, tail, value, index;
    private int phase, reachable=7;
    public QuorumJournalReference(long owner, int window) {
        if (window<1 || window>65536) throw new IllegalArgumentException("window");
        this.owner=owner;this.window=window;
    }
    public synchronized void setReachable(int mask) {
        if(mask<0||mask>7)throw new IllegalArgumentException("membership mask");
        reachable=mask;
    }
    public synchronized Snapshot snapshot(){return new Snapshot(owner,epoch,generation,tail,value,index,phase,journal.size());}
    private Receipt result(Status s){return new Receipt(s,index,value);}
    public synchronized Receipt submit(Command c){
        if(Integer.bitCount(reachable)<2)return result(Status.NO_QUORUM);
        if(c.owner()!=owner||c.epoch()!=epoch||c.generation()!=generation)return result(Status.STALE);
        if(index==Long.MAX_VALUE)return result(Status.EXHAUSTED);
        switch(c.kind()) {
            case COMMIT -> {
                if(phase!=0)return result(Status.PHASE);
                if(c.seq()<=0||c.seq()<=Math.max(0,tail-window))return result(Status.EXPIRED);
                if(c.seq()<=tail){Entry e=journal.get(c.seq());return e!=null&&e.delta()==c.delta()?new Receipt(Status.RETRY,index,e.value()):result(Status.CONFLICT);}
                if(tail==Long.MAX_VALUE)return result(Status.EXHAUSTED);
                if(c.seq()!=tail+1)return result(Status.GAP);
                final long v;
                try {v=Math.addExact(value,c.delta());}catch(ArithmeticException ex){return result(Status.EXHAUSTED);}
                journal.put(c.seq(),new Entry(c.delta(),v));tail=c.seq();value=v;
                while(journal.size()>window)journal.pollFirstEntry();
            }
            case SEAL -> {if(phase!=0)return result(Status.PHASE);phase=1;}
            case TRANSFER -> {
                if(phase!=1)return result(Status.PHASE);
                if(epoch==Long.MAX_VALUE||generation==Long.MAX_VALUE)return result(Status.EXHAUSTED);
                owner=c.delta();epoch++;generation++;phase=2;
            }
            case PUBLISH -> {if(phase!=2)return result(Status.PHASE);phase=0;}
        }
        index++;return result(Status.OK);
    }
}
