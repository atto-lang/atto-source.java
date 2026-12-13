package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/** Trusted host pool. Worker and callback must stop all buffer access on return;
 * retaining aliases is forbidden. Payload storage is fixed, not all JVM allocation. */
final class ActorPooledIoV1 {
    static final class Pool {
        private final byte[][] storage;
        private final int[] free;
        private int available;
        private boolean closed;
        Pool(int slots,int extent){
            if(slots<1||slots>4096||extent<1)throw new IllegalArgumentException("pool bounds");
            storage=new byte[slots][extent];free=new int[slots];available=slots;
            for(int i=0;i<slots;i++)free[i]=slots-1-i;
        }
        // Reusable fixed storage, not heap deallocation or a joint ledger snapshot.
        record Snapshot(int capacity,int extent,int available,int leased,long storage_bytes,boolean closed){
            boolean drained(){return closed&&leased==0;}
        }
        synchronized Snapshot snapshot(){
            return new Snapshot(storage.length,storage[0].length,available,storage.length-available,
                (long)storage.length*storage[0].length,closed);
        }
        // Independent pool admission fence; not an actor-retirement receipt.
        synchronized void close(){closed=true;}
        record DrainStatus(int capacity,int available,int leased,boolean closed){
            boolean drained(){return closed&&leased==0;}
        }
        synchronized DrainStatus drain_status(){return new DrainStatus(free.length,available,free.length-available,closed);}
        synchronized int available(){return available;}
        private synchronized int acquire(){
            if(closed)throw new IllegalStateException("pool closed");
            if(available==0)throw new IllegalStateException("pool full");
            return free[--available];
        }
        private void release(int slot){
            Arrays.fill(storage[slot],(byte)0);
            synchronized(this){free[available++]=slot;}
        }
    }
    @FunctionalInterface interface Operation {void run(ByteBuffer buffer)throws Exception;}
    @FunctionalInterface interface Callback {void run(ByteBuffer buffer,Exception error)throws Exception;}
    private enum Stage { READY,RUNNING,CALLBACK,SETTLING,SETTLED }
    private final Pool pool;
    private final ActorRetirementLedgerV1 ledger;
    private final ActorRetirementLedgerV1.Ticket ticket;
    private final int slot;
    private final AtomicReference<Stage> stage=new AtomicReference<>(Stage.READY);
    private Exception error;
    ActorPooledIoV1(Pool pool,ActorRetirementLedgerV1 ledger,ActorRetirementLedgerV1.Ticket handler){
        this.pool=pool;this.ledger=ledger;slot=pool.acquire();
        try{ticket=ledger.launch_io(handler,pool.storage[slot].length);}
        catch(RuntimeException failure){pool.release(slot);throw failure;}
        // Fatal Errors fail closed; they must not create a false settlement.
    }
    boolean request_cancel(){return ledger.request_cancel(ticket);}
    void run(Operation operation){
        if(operation==null)throw new NullPointerException("operation");
        claim(Stage.READY,Stage.RUNNING);
        try{operation.run(ByteBuffer.wrap(pool.storage[slot]));}catch(Exception e){error=e;}
        ledger.complete_io(ticket);stage.set(Stage.CALLBACK);
    }
    void fail_submission(Exception error){
        if(error==null)throw new NullPointerException("submission error");
        run(buffer->{throw error;});
    }
    Exception settle(Callback callback){
        if(callback==null)throw new NullPointerException("callback");
        claim(Stage.CALLBACK,Stage.SETTLING);ledger.start_callback(ticket);
        Exception failure=null;
        try{callback.run(ByteBuffer.wrap(pool.storage[slot]),error);}catch(Exception e){failure=e;}
        pool.release(slot);ledger.finish_handler(ticket);stage.set(Stage.SETTLED);return failure;
    }
    private void claim(Stage from,Stage to){
        if(!stage.compareAndSet(from,to))throw new IllegalStateException("execution stage");
    }
}
