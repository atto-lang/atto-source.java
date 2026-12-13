package dev.oreslang.runtime;

// Trusted host adapter: synchronize every access, resolve after possible slab
// relocation, never expose backing buffer or raw offsets. Explicit close required.
public final class ActorSlabTemporalHeap implements AutoCloseable {
    private static final class Slot {
        ActorSlabHeap.ScopedHandle handle;
        int extent, readers;
        boolean writer, draining;
    }
    public enum Mode { READ, WRITE }
    public final class Lease implements AutoCloseable {
        private final Slot slot;
        private final Mode mode;
        private boolean active=true;
        private Lease(Slot slot,Mode mode){this.slot=slot;this.mode=mode;}
        public void read(byte[] out){synchronized(ActorSlabTemporalHeap.this){
            check(active && out.length<=slot.extent,"lease/bounds");
            ok(slab.read(resolve(slot),out,out.length));
        }}
        public void write(byte[] in){synchronized(ActorSlabTemporalHeap.this){
            check(active && mode==Mode.WRITE && in.length<=slot.extent,"lease/mode/bounds");
            ok(slab.write(resolve(slot),in,in.length));
        }}
        @Override public void close(){synchronized(ActorSlabTemporalHeap.this){
            if(!active)return;
            active=false;if(mode==Mode.WRITE)slot.writer=false;else slot.readers--;
            loans--;settle(slot);
        }}
    }
    private final ActorSlabHeap slab;
    private final Slot[] slots;
    private final int loanCap;
    private int loans;
    private boolean open=true;
    public ActorSlabTemporalHeap(long reserve,long budget,int capacity,int generationBits,int slotCap,int loanCap){
        check(capacity>0 && capacity<=slotCap && loanCap>0,"config");
        slots=new Slot[capacity];this.loanCap=loanCap;
        slab=new ActorSlabHeap(reserve,budget,4096,capacity,generationBits);
    }
    private static void check(boolean b,String m){if(!b)throw new IllegalStateException("E_TEMPORAL "+m);}
    private static void ok(ActorSlabHeap.Status s){check(s==ActorSlabHeap.Status.OK,s.name());}
    private int index(ActorSlabHeap.ScopedHandle h){return (h.word() & ((1<<slab.handleSlotBits())-1))-1;}
    private int resolve(Slot s){var r=slab.resolveScopedHandle(s.handle);ok(r.status());return r.word();}
    private Slot live(ActorSlabHeap.ScopedHandle h){
        var r=slab.resolveScopedHandle(h);ok(r.status());
        Slot s=slots[index(h)];check(s!=null && s.handle==h && !s.draining,"authority/draining");return s;
    }
    public synchronized ActorSlabHeap.ScopedHandle allocate(int bytes){
        check(open && bytes>0,"closed/size");
        Slot s=new Slot();var a=slab.allocateScopedHandle(bytes,8);ok(a.status());
        int i=index(a.handle());check(slots[i]==null,"occupied");
        s.handle=a.handle();s.extent=bytes;slots[i]=s;return s.handle;
    }
    // Trusted host byte snapshot. Source monitor serializes competing promotions
    // across heaps. No source storage is exposed; callers must not race the
    // initial input snapshot. This is not typed-object move/drop or stack placement.
    public static final class PromotionSource {
        private byte[] bytes;
        public PromotionSource(byte[] input){
            check(input!=null && input.length>0,"source/size");
            bytes=input.clone();
        }
        public synchronized byte[] snapshot(){
            check(bytes!=null,"consumed source");return bytes.clone();
        }
    }
    public synchronized ActorSlabHeap.ScopedHandle promoteBytes(PromotionSource source){
        check(open && source!=null,"closed/source");
        synchronized(source){
            byte[] input=source.bytes;check(input!=null,"consumed source");
            Slot s=new Slot();
            var a=slab.allocateScopedHandle(input.length,8);ok(a.status());
            int i=index(a.handle());check(slots[i]==null,"occupied");
            var r=slab.resolveScopedHandle(a.handle());
            var status=r.status();
            if(status==ActorSlabHeap.Status.OK)status=slab.write(r.word(),input,input.length);
            if(status!=ActorSlabHeap.Status.OK){
                var rollback=slab.freeScopedHandle(a.handle());
                if(rollback!=ActorSlabHeap.Status.OK){close();ok(rollback);}
                ok(status);
            }
            s.handle=a.handle();s.extent=input.length;slots[i]=s;
            source.bytes=null;return s.handle;
        }
    }
    public synchronized Lease acquire(ActorSlabHeap.ScopedHandle h,Mode mode){
        check(open && mode!=null && loans<loanCap,"closed/mode/cap");
        Slot s=live(h);check(!s.writer && (mode==Mode.READ || s.readers==0),"conflict");
        Lease l=new Lease(s,mode);if(mode==Mode.WRITE)s.writer=true;else s.readers++;
        loans++;return l;
    }
    // Trusted synchronous host scope; no raw lease escape. Escaped views
    // are revoked by closing the private lease even on an exceptional exit.
    public final class LoanView {
        private final Lease lease;
        private LoanView(Lease lease){this.lease=lease;}
        public void read(byte[] out){lease.read(out);}
        public void write(byte[] in){lease.write(in);}
    }
    public <R> R withLoan(ActorSlabHeap.ScopedHandle h,Mode mode,java.util.function.Function<LoanView,R> body){
        java.util.Objects.requireNonNull(body);
        try(Lease l=acquire(h,mode)){return body.apply(new LoanView(l));}
    }
    public synchronized void destroy(ActorSlabHeap.ScopedHandle h){check(open,"closed");Slot s=live(h);s.draining=true;settle(s);}
    private void settle(Slot s){
        if(s.draining && s.readers==0 && !s.writer){ok(slab.freeScopedHandle(s.handle));slots[index(s.handle)]=null;}
        if(!open && slab.liveObjects()==0)slab.close();
    }
    @Override public synchronized void close(){
        if(!open)return;open=false;
        for(Slot s:slots)if(s!=null){s.draining=true;settle(s);}
        if(slab.liveObjects()==0)slab.close();
    }
    public synchronized long liveObjects(){return slab.liveObjects();}
    public synchronized int activeLoans(){return loans;}
}
