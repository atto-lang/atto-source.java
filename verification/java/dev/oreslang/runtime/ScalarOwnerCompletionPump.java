package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;

/** Standalone host reference; not connected to ActorRuntime or guest dispatch. */
final class ScalarOwnerCompletionPump {
    enum Result { RAN, TIMEOUT, DRAINED, FOREIGN, BUSY }
    // Trusted host scalar ticket: 20-bit pump domain, 28-bit generation,
    // 16-bit slot. Zero is denial; signed negative values remain valid.
    // No cryptographic/untrusted-guest authority. All namespaces saturate.
    private static final int MAX_DOMAIN=(1<<20)-1;
    private static final long MAX_GENERATION=(1L<<28)-1;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_DOMAIN=
            new java.util.concurrent.atomic.AtomicInteger(1);
    static int allocateDomain(java.util.concurrent.atomic.AtomicInteger issuer){
        int candidate=issuer.get();
        while(candidate>0&&candidate<=MAX_DOMAIN){
            if(issuer.compareAndSet(candidate,candidate+1))return candidate;
            candidate=issuer.get();
        }
        throw new IllegalStateException("pump domain exhausted");
    }
    private static final byte FREE=0, RESERVED=1, READY=2, RUNNING=3;
    private final Thread owner=Thread.currentThread();
    private final int domain;
    private final ReentrantLock lock=new ReentrantLock();
    private final Condition changed=lock.newCondition();
    private final byte[] phases;
    private final long[] generations, values;
    private final int[] ready, free;
    private final long generationLimit;
    private int freeCount, freeHead, freeTail;
    private int head, tail, count, live;
    private boolean sealed, active;
    ScalarOwnerCompletionPump(int capacity) {this(capacity,MAX_GENERATION);}
    ScalarOwnerCompletionPump(int capacity,long generationLimit) {
        this(capacity,checkedLimit(generationLimit),0);
    }
    private static long checkedLimit(long limit){
        if(limit<1)throw new IllegalArgumentException("generation limit");
        return limit;
    }
    // Only the 28-bit generation field may be seeded.
    static ScalarOwnerCompletionPump withSeed(int capacity,long initialGeneration){
        return new ScalarOwnerCompletionPump(capacity,MAX_GENERATION,initialGeneration);
    }
    private ScalarOwnerCompletionPump(int capacity,long generationLimit,long initialGeneration) {
        if(capacity<1 || capacity>65536)throw new IllegalArgumentException("capacity");
        if(generationLimit<1||generationLimit>MAX_GENERATION)throw new IllegalArgumentException("generation limit");
        if(initialGeneration<0 || initialGeneration>generationLimit)throw new IllegalArgumentException("generation seed");
        this.generationLimit=generationLimit;
        domain=allocateDomain(NEXT_DOMAIN);
        phases=new byte[capacity]; generations=new long[capacity];
        values=new long[capacity]; ready=new int[capacity]; free=new int[capacity];
        for(int i=0;i<capacity;i++){
            generations[i]=initialGeneration;
            if(initialGeneration!=generationLimit)free[freeCount++]=i;
        }
    }
    private int advance(int i){return i+1==phases.length?0:i+1;}
    private static int slot(long ticket){return (int)(ticket&0xffffL);}
    private boolean valid(long ticket){
        int i=slot(ticket);
        long generation=(ticket>>>16)&MAX_GENERATION;
        return (ticket>>>44)==domain && i<phases.length && generation!=0
            && generations[i]==generation;
    }
    private void release(int i){
        phases[i]=FREE; values[i]=0; --live;
        if(generations[i]!=generationLimit){
            free[freeTail]=i;freeTail=advance(freeTail);++freeCount;
        }
    }
    // Zero is backpressure or sealed/exhausted; no allocation in slot bookkeeping.
    long reserve(){
        lock.lock();
        try {
            if(sealed||freeCount==0)return 0;
            int i=free[freeHead];freeHead=advance(freeHead);--freeCount;
            long generation=++generations[i];phases[i]=RESERVED;++live;
            return ((long)domain<<44)|(generation<<16)|i;
        } finally {lock.unlock();}
    }
    boolean complete(long t,long value){
        lock.lock();
        try {
            if(!valid(t)||phases[slot(t)]!=RESERVED)return false;
            values[slot(t)]=value; phases[slot(t)]=READY;
            ready[tail]=slot(t); tail=advance(tail); ++count; changed.signal(); return true;
        } finally {lock.unlock();}
    }
    boolean cancel(long t){
        lock.lock();
        try {
            if(!valid(t)||phases[slot(t)]!=RESERVED)return false;
            release(slot(t)); changed.signal(); return true;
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
