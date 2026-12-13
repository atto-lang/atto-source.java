package dev.oreslang.runtime;

import java.util.LinkedHashMap;
import java.util.List;

/** HOST_ONLY exclusive registry. All handler and pooled admission uses this gate.
 * No callbacks run under the registry monitor. Worker settlement only uses
 * the underlying pool and ledger gates, not the registry gate.
 * Storage release drops owned references; it is not a GC or image-unload receipt. */
final class PoolRetirementRegistryV1 {
    static final class PoolToken { private PoolToken() {} }
    private final ActorRetirementLedgerV1 ledger;
    private final LinkedHashMap<PoolToken,ActorPooledIoV1.Pool> pools=new LinkedHashMap<>();
    private final int max_pools;
    private final long max_storage;
    private long reserved;
    private boolean closed,retired;

    PoolRetirementRegistryV1(int max_pools,long max_storage,int obligations,long io_bytes){
        if(max_pools<1||max_pools>4096||max_storage<1)throw new IllegalArgumentException("registry bounds");
        this.max_pools=max_pools;this.max_storage=max_storage;
        ledger=new ActorRetirementLedgerV1(obligations,io_bytes);
    }
    synchronized PoolToken register(int slots,int extent){
        if(closed)throw new IllegalStateException("registry closed");
        if(pools.size()==max_pools)throw new IllegalStateException("registry full");
        if(slots<1||slots>4096||extent<1||extent>(max_storage-reserved)/slots)
            throw new IllegalArgumentException("registry storage budget");
        var pool=new ActorPooledIoV1.Pool(slots,extent);
        var token=new PoolToken();
        pools.put(token,pool);reserved+=(long)slots*extent;
        return token;
    }
    synchronized ActorRetirementLedgerV1.Ticket begin_handler(){
        if(closed)throw new IllegalStateException("registry closed");
        return ledger.begin_handler();
    }
    void finish_handler(ActorRetirementLedgerV1.Ticket ticket){ledger.finish_handler(ticket);}
    synchronized ActorPooledIoV1 launch(PoolToken token,ActorRetirementLedgerV1.Ticket handler){
        if(closed)throw new IllegalStateException("registry closed");
        var pool=pools.get(token);
        if(pool==null)throw new IllegalStateException("foreign pool");
        return new ActorPooledIoV1(pool,ledger,handler);
    }
    synchronized boolean close(){
        if(closed)return false;
        closed=true;ledger.close();
        for(var pool:pools.values())pool.close();
        return true;
    }
    synchronized boolean try_retire(){
        if(!closed)return false;
        if(retired)return true;
        boolean clean=true;
        for(var pool:pools.values())if(!pool.release_storage())clean=false;
        if(!clean||!ledger.try_retire())return false;
        retired=true;return true;
    }
    // Diagnostic only: worker settlement can occur between individual observations.
    record Snapshot(boolean closed,boolean retired,long reserved_bytes,
        List<ActorPooledIoV1.Pool.Snapshot> pools,ActorRetirementLedgerV1.Stats ledger,long io_bytes){}
    synchronized Snapshot snapshot(){
        return new Snapshot(closed,retired,reserved,pools.values().stream().map(ActorPooledIoV1.Pool::snapshot).toList(),ledger.stats(),ledger.io_budget().used());
    }
}
