package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

/** Standalone host reference; not connected to ActorRuntime or guest dispatch. */
final class OwnerCompletionPump {
    enum Result { RAN, TIMEOUT, DRAINED, FOREIGN, BUSY }
    static final class Ticket {
        private final Object identity;
        private final int slot;
        private final long generation;
        private Ticket(Object identity, int slot, long generation) {
            this.identity=identity; this.slot=slot; this.generation=generation;
        }
    }
    private static final byte FREE=0, RESERVED=1, READY=2, RUNNING=3;
    private final Thread owner=Thread.currentThread();
    private final Object identity=new Object();
    private final ReentrantLock lock=new ReentrantLock();
    private final Condition changed=lock.newCondition();
    private final byte[] phases;
    private final long[] generations, values;
    private final int[] ready, free;
    private final long generationLimit;
    private int freeCount;
    private int head, tail, count, live;
    private boolean sealed, active;
    OwnerCompletionPump(int capacity) {this(capacity,-1L,0);}
    // Preserve the historical positive signed generation-limit overload.
    OwnerCompletionPump(int capacity,long generationLimit) {
        this(capacity,checkedLimit(generationLimit),0);
    }
    private static long checkedLimit(long limit){
        if(limit<1)throw new IllegalArgumentException("generation limit");
        return limit;
    }
    // Explicit unsigned seed, distinct from the existing limit overload.
    static OwnerCompletionPump withSeed(int capacity,long initialGeneration){
        return new OwnerCompletionPump(capacity,-1L,initialGeneration);
    }
    private OwnerCompletionPump(int capacity,long generationLimit,long initialGeneration) {
        if(capacity<1 || capacity>65536)throw new IllegalArgumentException("capacity");
        if(Long.compareUnsigned(initialGeneration,generationLimit)>0)throw new IllegalArgumentException("generation seed");
        this.generationLimit=generationLimit;
        phases=new byte[capacity]; generations=new long[capacity];
        values=new long[capacity]; ready=new int[capacity]; free=new int[capacity];
        for(int i=0;i<capacity;i++){
            generations[i]=initialGeneration;
            if(initialGeneration!=generationLimit)free[freeCount++]=capacity-1-i;
        }
    }
    private int advance(int i){return i+1==phases.length?0:i+1;}
    private boolean valid(Ticket t){
        return t!=null && t.identity==identity && t.slot>=0 && t.slot<phases.length
            && generations[t.slot]==t.generation;
    }
    private void release(int i){
        phases[i]=FREE; values[i]=0; --live;
        if(generations[i]!=generationLimit)free[freeCount++]=i;
    }
    // Null is backpressure or sealed/exhausted. Unsigned generation never wraps.
    // The ticket object allocates; this is not a zero-GC implementation.
    Ticket reserve(){
        lock.lock();
        try {
            if(sealed||freeCount==0)return null;
            int i=free[freeCount-1];
            // Allocate before popping or mutating the ledger, including on OOME.
            Ticket t=new Ticket(identity,i,generations[i]+1);
            --freeCount;generations[i]=t.generation;phases[i]=RESERVED;++live;return t;
        } finally {lock.unlock();}
    }
    boolean complete(Ticket t,long value){
        lock.lock();
        try {
            if(!valid(t)||phases[t.slot]!=RESERVED)return false;
            values[t.slot]=value; phases[t.slot]=READY;
            ready[tail]=t.slot; tail=advance(tail); ++count; changed.signal(); return true;
        } finally {lock.unlock();}
    }
    boolean cancel(Ticket t){
        lock.lock();
        try {
            if(!valid(t)||phases[t.slot]!=RESERVED)return false;
            release(t.slot); changed.signal(); return true;
        } finally {lock.unlock();}
    }
    void seal(){lock.lock();try{sealed=true;changed.signal();}finally{lock.unlock();}}
    // Stable ledger predicate, not physical I/O retirement.
    boolean sealedAndDrained(){
        lock.lock();try{return sealed && live==0 && !active;}finally{lock.unlock();}
    }
    // Coherent diagnostic snapshot; free credits are not admission authority.
    record ResourceSnapshot(int capacity,int free,int reserved,int ready,int running,int retired,boolean sealed,boolean drained) {}
    ResourceSnapshot resourceSnapshot(){
        lock.lock();
        try {
            int running=active?1:0;
            return new ResourceSnapshot(phases.length,freeCount,live-count-running,count,running,
                phases.length-freeCount-live,sealed,sealed&&live==0&&!active);
        } finally {lock.unlock();}
    }
    // Advisory query only, not an execution lease.
    boolean canDispatchHere(){
        if(Thread.currentThread()!=owner)return false;
        lock.lock();try{return !active;}finally{lock.unlock();}
    }
    Result runOne(long timeoutMillis,LongConsumer consumer)throws InterruptedException{
        if(Thread.currentThread()!=owner)return Result.FOREIGN;
        if(timeoutMillis<0)throw new IllegalArgumentException("timeout");
        Objects.requireNonNull(consumer,"consumer");
        long left=TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        final int i; final long value;
        lock.lockInterruptibly();
        try {
            if(active)return Result.BUSY;
            while(count==0 && !(sealed&&live==0)){
                if(left<=0)return Result.TIMEOUT;
                left=changed.awaitNanos(left);
            }
            if(count==0)return Result.DRAINED;
            i=ready[head]; head=advance(head); --count;
            value=values[i]; phases[i]=RUNNING; active=true;
        } finally {lock.unlock();}
        try {consumer.accept(value); return Result.RAN;}
        finally {lock.lock();try{release(i);active=false;changed.signal();}finally{lock.unlock();}}
    }
}
