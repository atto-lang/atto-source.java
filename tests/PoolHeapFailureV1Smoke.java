package dev.oreslang.runtime;

// Dedicated JVM with -Xmx64m. Real heap exhaustion, no injected allocator.
public final class PoolHeapFailureV1Smoke {
    static void check(boolean ok){if(!ok)throw new AssertionError("heap failure invariant");}
    public static void main(String[] args){
        int extent=16*1024*1024;
        var r=new PoolRetirementRegistryV1(2,8L*extent+8,5,8L*extent+8,1);
        var peer=r.register(1,8);var h=r.begin_handler();var ticket=r.enroll_physical();
        check(ticket!=null&&r.cancel_physical(ticket));
        var active=r.launch(peer,h);active.run(b->b.put(0,(byte)73));
        var before=r.snapshot();var physical=r.physical_snapshot();
        boolean oom=false;
        try{r.register(8,extent);}catch(OutOfMemoryError expected){oom=true;}
        check(oom);check(r.snapshot().equals(before));check(r.physical_snapshot().equals(physical));
        // The failed construction must not consume the last pool slot or budget.
        // A smaller allocation is feasible under the fixed heap limit.
        var retry=r.register(2,extent);check(r.snapshot().reserved_bytes()==2L*extent+8);
        var w=r.launch(retry,h);w.run(b->{check(b.capacity()==extent&&b.get(0)==0);b.put(0,(byte)19);});
        check(r.close());r.finish_handler(h);check(!r.try_retire());
        check(active.settle((b,e)->check(e==null&&b.get(0)==73))==null);
        check(w.settle((b,e)->{check(e==null&&b.get(0)==19);check(!r.try_retire());check(r.snapshot().pools().get(1).storage_bytes()==2L*extent);})==null);
        check(!r.try_retire());check(r.snapshot().pools().get(1).storage_bytes()==0);
        check(r.settle_physical(ticket));check(r.try_retire()&&r.try_retire());
        System.out.println("JAVA_POOL_HEAP_FAILURE_PASS actual_oom=1 retry=1 physical_fence=1");
    }
}
