package dev.atto.runtime.memory;

/** Bounded synchronous Array<int> backing for the explicit compiled profile.
 * All 248 requested bytes are charged before access. No guest pointer escapes.
 * Thread-confined; caller must use try-with-resources. Not a general Array ABI.
 */
public final class GrowingArrayBackingV1 implements AutoCloseable {
    private final MultiPoolScopedAllocationV1 scope;
    private final Thread owner = Thread.currentThread();
    private final int budget;
    private int len, cap=1, base, used=1;
    private boolean closed;
    private GrowingArrayBackingV1(MultiPoolScopedAllocationV1 scope,int budget) {
        this.scope=scope; this.budget=budget;
    }
    public static GrowingArrayBackingV1 try_open(MultiPoolReservationLedgerV1 ledger,int budget) {
        return open(ledger,budget,0);
    }
    // Trusted package-local fault points: before native allocation and before publication.
    static GrowingArrayBackingV1 open(MultiPoolReservationLedgerV1 ledger,int budget,int fail) {
        if(budget<8||budget>248||fail<0||fail>2)return null;
        var scope=MultiPoolScopedAllocationV1.open(ledger,new boolean[]{true,false},new long[]{248,0},fail==1?1:0);
        if(scope==null)return null;
        try {
            if(fail==2)throw new IllegalStateException("injected array publication failure");
            return new GrowingArrayBackingV1(scope,budget);
        } catch(RuntimeException|Error failure) {
            try { scope.close(); } catch(RuntimeException|Error cleanup) {
                if(cleanup!=failure)failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }
    private void check(){
        if(Thread.currentThread()!=owner||closed)throw new IllegalStateException("inactive array backing");
    }
    private long read_cell(int cell){
        long v=0;
        for(int j=0;j<8;j++)v|=(scope.read(0,8L*cell+j)&255L)<<(8*j);
        return v;
    }
    private void write_cell(int cell,long v){
        for(int j=0;j<8;j++)scope.write(0,8L*cell+j,(byte)(v>>>(8*j)));
    }
    public int size(){check();return len;}
    public boolean valid_index(long i){check();return i>=0&&i<len;}
    public long get(long i){if(!valid_index(i))throw new IndexOutOfBoundsException();return read_cell(base+(int)i);}
    public void set(long i,long v){if(!valid_index(i))throw new IndexOutOfBoundsException();write_cell(base+(int)i,v);}
    public boolean add(long v){
        check();
        if(len==cap){
            if(cap==16)return false;
            int next=2*cap,end=used+next;
            if(end>31||8*end>budget)return false;
            for(int j=0;j<cap;j++){write_cell(used+j,read_cell(base+j));write_cell(base+j,0);}
            base=used;used=end;cap=next;
        }
        write_cell(base+len,v);len++;return true;
    }
    @Override public void close(){
        if(Thread.currentThread()!=owner)throw new IllegalStateException("foreign thread");
        if(closed)return;
        closed=true; // quarantine on cleanup failure; never resume access
        for(int j=0;j<31;j++)write_cell(j,0);
        scope.close();
    }
}
