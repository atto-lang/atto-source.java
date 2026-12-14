package dev.oreslang.runtime;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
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
    // Trusted host scratch, exclusively owned until reserveInto returns.
    // Snapshot all three fields before reusing scratch. Never expose this raw ABI to guests.
    static final class ReservationScratch {
        Object pumpIdentity;
        int slot;
        long generation;
    }
    private static final byte FREE=0, RESERVED=1, READY=2, RUNNING=3;
    private final Thread owner=Thread.currentThread();
    private final Object identity=new Object();
    // Experimental opt-in host synchronization; default remains ReentrantLock.
    // Non-reentrant gate: no callouts under it. Spin/yield acquisition is not fair.
    // Only the owner may park on the condition; callers must tolerate spurious
    // LockSupport permits, including permits left by a signal racing a timeout.
    private interface Gate {
        void lock();
        void lockInterruptibly() throws InterruptedException;
        void unlock();
        void signal();
        long awaitNanos(long nanos) throws InterruptedException;
    }
    private static final class StandardGate implements Gate {
        final ReentrantLock lock=new ReentrantLock();
        final Condition condition=lock.newCondition();
        public void lock(){lock.lock();}
        public void lockInterruptibly()throws InterruptedException{lock.lockInterruptibly();}
        public void unlock(){lock.unlock();}
        public void signal(){condition.signal();}
        public long awaitNanos(long nanos)throws InterruptedException{return condition.awaitNanos(nanos);}
    }
    private static final class PreallocatedGate implements Gate {
        final AtomicBoolean held=new AtomicBoolean();
        final Thread owner;
        boolean waiting; // accessed exclusively under held
        final boolean bounded;
        PreallocatedGate(Thread owner,boolean bounded){this.owner=owner;this.bounded=bounded;}
        private void backoff(int spins){
            if(bounded ? spins>=64 : (spins&63)==0)Thread.yield();else Thread.onSpinWait();
        }
        public void lock(){
            int spins=0;
            while(!held.compareAndSet(false,true)){
                if(spins<64||!bounded)++spins;backoff(spins);
            }
        }
        public void lockInterruptibly()throws InterruptedException{
            int spins=0;
            for(;;){
                if(Thread.interrupted())throw new InterruptedException();
                if(held.compareAndSet(false,true)){
                    if(Thread.interrupted()){unlock();throw new InterruptedException();}
                    return;
                }
                if(spins<64||!bounded)++spins;backoff(spins);
            }
        }
        public void unlock(){held.set(false);}
        public void signal(){if(waiting)LockSupport.unpark(owner);}
        public long awaitNanos(long nanos)throws InterruptedException{
            if(Thread.interrupted())throw new InterruptedException();
            long start=System.nanoTime();
            waiting=true;
            unlock();
            // Periodically recheck the protected predicate even if a permit is lost.
            // A park slice is not a hard scheduling latency bound.
            try {LockSupport.parkNanos(this,bounded?Math.min(nanos,1_000_000L):nanos);}
            finally {lock();waiting=false;}
            if(Thread.interrupted())throw new InterruptedException();
            return nanos-(System.nanoTime()-start);
        }
    }
    private final Gate lock;

    private final byte[] phases;
    private final long[] generations, values;
    private final int[] ready, free;
    private int freeCount;
    private int head, tail, count, live;
    private boolean sealed, active;
    OwnerCompletionPump(int capacity) { this(capacity,0); }
    // Package-local seeded constructor for deterministic exhaustion qualification.
    OwnerCompletionPump(int capacity,long initialGeneration) {
        if(capacity<1 || capacity>65536)throw new IllegalArgumentException("capacity");
        String mode=System.getenv("ATTO_OWNER_GATE");
        lock="bounded".equals(mode)?new PreallocatedGate(owner,true):"preallocated".equals(mode)?new PreallocatedGate(owner,false):new StandardGate();
        phases=new byte[capacity]; generations=new long[capacity];
        values=new long[capacity]; ready=new int[capacity]; free=new int[capacity];
        for(int i=0;i<capacity;i++){
            generations[i]=initialGeneration;
            if(initialGeneration!=-1L)free[freeCount++]=capacity-1-i;
        }
    }
    private int advance(int i){return i+1==phases.length?0:i+1;}
    private boolean valid(Ticket t){
        return t!=null && t.identity==identity && t.slot>=0 && t.slot<phases.length
            && generations[t.slot]==t.generation;
    }
    private void release(int i){
        phases[i]=FREE; values[i]=0; --live;
        if(generations[i]!=-1L)free[freeCount++]=i;
    }
    // Null is backpressure or sealed/exhausted. Unsigned generation never wraps.
    // The ticket object allocates; this is not a zero-GC implementation.
    Ticket reserve(){
        lock.lock();
        try {
            if(sealed||freeCount==0)return null;
            int i=free[freeCount-1];
            // Allocate before mutating the ledger, including on OOME.
            Ticket t=new Ticket(identity,i,generations[i]+1);
            --freeCount; generations[i]=t.generation; phases[i]=RESERVED; ++live;
            return t;
        } finally {lock.unlock();}
    }
    boolean reserveInto(ReservationScratch out){
        Objects.requireNonNull(out,"scratch");
        lock.lock();
        try {
            if(sealed||freeCount==0)return false; // leave output unchanged
            int i=free[freeCount-1];
            long g=generations[i]+1;
            out.pumpIdentity=identity; out.slot=i; out.generation=g;
            --freeCount;generations[i]=g;phases[i]=RESERVED;++live;
            return true;
        }finally{lock.unlock();}
    }
    private boolean validScalar(Object id,int slot,long generation){
        return id==identity&&slot>=0&&slot<phases.length&&generations[slot]==generation&&phases[slot]==RESERVED;
    }
    boolean completeScalar(Object id,int slot,long generation,long value){
        lock.lock();
        try{
            if(!validScalar(id,slot,generation))return false;
            values[slot]=value;phases[slot]=READY;ready[tail]=slot;tail=advance(tail);++count;lock.signal();return true;
        }finally{lock.unlock();}
    }
    boolean cancelScalar(Object id,int slot,long generation){
        lock.lock();
        try{
            if(!validScalar(id,slot,generation))return false;
            release(slot);lock.signal();return true;
        }finally{lock.unlock();}
    }
    boolean complete(Ticket t,long value){
        lock.lock();
        try {
            if(!valid(t)||phases[t.slot]!=RESERVED)return false;
            values[t.slot]=value; phases[t.slot]=READY;
            ready[tail]=t.slot; tail=advance(tail); ++count; lock.signal(); return true;
        } finally {lock.unlock();}
    }
    boolean cancel(Ticket t){
        lock.lock();
        try {
            if(!valid(t)||phases[t.slot]!=RESERVED)return false;
            release(t.slot); lock.signal(); return true;
        } finally {lock.unlock();}
    }
    void seal(){lock.lock();try{sealed=true;lock.signal();}finally{lock.unlock();}}
    // Owner-only advisory query, not an execution lease.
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
                left=lock.awaitNanos(left);
            }
            if(count==0)return Result.DRAINED;
            i=ready[head]; head=advance(head); --count;
            value=values[i]; phases[i]=RUNNING; active=true;
        } finally {lock.unlock();}
        try {consumer.accept(value); return Result.RAN;}
        finally {lock.lock();try{release(i);active=false;lock.signal();}finally{lock.unlock();}}
    }
}
