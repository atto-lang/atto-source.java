package dev.oreslang.runtime;

import java.util.Arrays;

/** Serialized trusted descriptor owner. Transport returns each chunk ticket once;
 * caller retains this broker until revoke and quiescent. Null bytes mean EOF,
 * empty chunks are errors. No guest authority, scheduler or OS calls here. */
public final class StdinDescriptorBroker {
    public enum Action { IDLE, READ_CHUNK, PUBLISHED }
    public enum Completion { ACCEPTED, STALE }
    public static final class Chunk { private Chunk() {} }
    public record Drive(Action action, Chunk ticket) {}
    private final StdinLeaseHost host;
    private StdinByteFramer frame;
    private final byte[] tail;
    private int pos, end;
    private StdinLeaseHost.Physical physical;
    private Chunk chunk;
    private boolean eof, revoked;
    public StdinDescriptorBroker(int recordLimit, int chunkLimit) {
        if (chunkLimit < 1 || chunkLimit > 65536) throw new IllegalArgumentException("stdin chunk quota");
        host = new StdinLeaseHost(recordLimit); frame = new StdinByteFramer(recordLimit);
        tail = new byte[chunkLimit];
    }
    public StdinLeaseHost.Claim claim(StdinLeaseHost.Kind kind) { return host.claim(kind); }
    public StdinLeaseHost.Read request(StdinLeaseHost.Lease lease) { return host.request(lease); }
    public StdinLeaseHost.Read reserve(StdinLeaseHost.Lease lease){return host.reserve(lease);}
    public StdinLeaseHost.Read poll(StdinLeaseHost.Lease lease) { return host.poll(lease); }
    public boolean cancel(StdinLeaseHost.Lease lease) { return host.cancel(lease); }
    public boolean cancelPending(StdinLeaseHost.Lease lease){return host.cancelPending(lease);}
    public boolean ready(StdinLeaseHost.Lease token){return host.ready(token);}
    public int retainedBytes() { return end-pos; }
    public boolean quiescent() { return host.quiescent() && chunk == null; }
    private void clearTail() { Arrays.fill(tail,0,end,(byte)0); pos=end=0; }
    private void finishRecord(byte[] record, boolean failed) {
        if (host.complete(physical,record,failed) != StdinLeaseHost.Status.OK)
            throw new IllegalStateException("broker physical ownership");
        physical=null;
    }
    private Drive publish(StdinByteFramer.Status status) {
        switch(status) {
            case RECORD -> { finishRecord(frame.record(),false); frame.acknowledge();
                if (!host.accounting().staged()) { clearTail(); frame=null; } }
            case EOF -> finishRecord(null,false);
            default -> { clearTail(); finishRecord(null,true); frame=null; }
        }
        return new Drive(Action.PUBLISHED,null);
    }
    public Drive drive() {
        if (revoked || chunk != null || !host.accounting().pending()) return new Drive(Action.IDLE,null);
        if (physical == null) {
            var start=host.start(); if (start.status()!=StdinLeaseHost.Status.OK) return new Drive(Action.IDLE,null);
            physical=start.ticket();
        }
        if (pos<end) {
            var step=frame.feed(tail,pos,end-pos);
            Arrays.fill(tail,pos,pos+step.consumed(),(byte)0); pos+=step.consumed();
            if (pos==end) clearTail();
            if (step.status()!=StdinByteFramer.Status.NEED_INPUT) return publish(step.status());
        }
        if (eof) return publish(frame.finish());
        chunk=new Chunk(); return new Drive(Action.READ_CHUNK,chunk);
    }
    public Completion completeChunk(Chunk ticket, byte[] bytes, boolean failed) {
        if (chunk==null || chunk!=ticket) return Completion.STALE;
        chunk=null;
        if (revoked) { finishRecord(null,true); return Completion.ACCEPTED; }
        if (failed || (bytes!=null && (bytes.length==0 || bytes.length>tail.length))) {
            publish(StdinByteFramer.Status.QUOTA); return Completion.ACCEPTED;
        }
        if (bytes==null) eof=true;
        else { System.arraycopy(bytes,0,tail,0,bytes.length); pos=0; end=bytes.length; }
        return Completion.ACCEPTED;
    }
    public void revoke() {
        revoked=true; host.revoke(); clearTail(); frame=null;
        if (physical!=null && chunk==null) finishRecord(null,true);
    }

// Trusted serialized one-shot continuation; scheduler authenticates retirement.
// Try dispatch on retirement, every accepted transport completion (including
// failure), and Published drive. No periodic polling or guest ABI here.
public static final class StdinReadContinuation {
    public record Begin(StdinLeaseHost.Read result, StdinLeaseHost.Lease token) {}
    private final StdinDescriptorBroker broker;
    private StdinLeaseHost.Lease wait;
    private boolean retired, abandoned;
    public StdinReadContinuation(int recordLimit,int chunkLimit) {
        broker=new StdinDescriptorBroker(recordLimit,chunkLimit);
    }
    private void clear(){wait=null;retired=abandoned=false;}
    private boolean owns(StdinLeaseHost.Lease token){return wait!=null&&wait==token;}
    public Begin begin(){
        if(wait!=null)return new Begin(new StdinLeaseHost.Read(StdinLeaseHost.Status.READ_BUSY,null),null);
        var claim=broker.claim(StdinLeaseHost.Kind.READ);
        if(claim.status()!=StdinLeaseHost.Status.OK)return new Begin(new StdinLeaseHost.Read(claim.status(),null),null);
        var result=broker.request(claim.token());
        if(result.status()==StdinLeaseHost.Status.PENDING){wait=claim.token();return new Begin(result,wait);}
        return new Begin(result,null);
    }
    public boolean retire(StdinLeaseHost.Lease token){
        if(!owns(token)||retired)return false;
        retired=true;if(abandoned)clear();return true;
    }
    public boolean abandon(StdinLeaseHost.Lease token){
        if(!owns(token)||abandoned||!broker.cancel(token))return false;
        abandoned=true;if(retired)clear();return true;
    }
    /** Non-consuming level-triggered ready token, or null. */
    public StdinLeaseHost.Lease wakeToken(){return wait!=null&&retired&&!abandoned&&broker.ready(wait)?wait:null;}
    public StdinLeaseHost.Read dispatch(StdinLeaseHost.Lease token){
        if(!owns(token)||abandoned)return new StdinLeaseHost.Read(StdinLeaseHost.Status.STALE_LEASE,null);
        if(!retired)return new StdinLeaseHost.Read(StdinLeaseHost.Status.PENDING,null);
        var result=broker.poll(token);if(result.status()!=StdinLeaseHost.Status.PENDING)clear();return result;
    }
    public StdinDescriptorBroker.Drive drive(){return broker.drive();}
    public StdinDescriptorBroker.Completion completeChunk(StdinDescriptorBroker.Chunk ticket,byte[] bytes,boolean failed){
        return broker.completeChunk(ticket,bytes,failed);
    }
    public void revoke(){broker.revoke();if(wait!=null){abandoned=true;if(retired)clear();}}
    public boolean quiescent(){return wait==null&&broker.quiescent();}
}

// Serialized persistent stream gate. Stream lease and per-demand identity are
// intentionally distinct; readiness does not authorize a later stale dispatch.
public static final class StdinStreamContinuation {
    public static final class Op { private Op() {} }
    public record Next(StdinLeaseHost.Read result, Op token) {}
    private final StdinDescriptorBroker broker;
    private StdinLeaseHost.Lease stream;
    private Op wait;
    private boolean retired, abandoned, held, oneShot;
    public StdinStreamContinuation(int recordLimit,int chunkLimit){broker=new StdinDescriptorBroker(recordLimit,chunkLimit);}
    private void clear(){wait=null;retired=abandoned=held=oneShot=false;}
    private boolean owns(Op op){return wait!=null&&wait==op;}
    private static StdinLeaseHost.Read status(StdinLeaseHost.Status s){return new StdinLeaseHost.Read(s,null);}
    public StdinLeaseHost.Claim open(){
        if(wait!=null)return new StdinLeaseHost.Claim(StdinLeaseHost.Status.READ_BUSY,null);
        var c=broker.claim(StdinLeaseHost.Kind.STREAM);
        if(c.status()==StdinLeaseHost.Status.OK)stream=c.token();
        return c;
    }
    // Same broker and lease authority for one-shot reads and persistent streams.
    public Next beginRead(){return admitRead(false);}
    public Next reserveRead(){return admitRead(true);}
    private Next admitRead(boolean selected){
        if(wait!=null)return new Next(status(StdinLeaseHost.Status.READ_BUSY),null);
        if(stream!=null)return new Next(status(StdinLeaseHost.Status.CONSUMER_BUSY),null);
        var op=new Op();var c=broker.claim(StdinLeaseHost.Kind.READ);
        if(c.status()!=StdinLeaseHost.Status.OK)return new Next(status(c.status()),null);
        var r=broker.reserve(c.token());
        if(r.status()!=StdinLeaseHost.Status.PENDING){broker.cancel(c.token());return new Next(r,null);}
        stream=c.token();wait=op;held=selected;oneShot=true;return new Next(r,op);
    }
    public Next next(StdinLeaseHost.Lease lease){return admit(lease,false);}
    public Next reserveNext(StdinLeaseHost.Lease lease){return admit(lease,true);}
    private Next admit(StdinLeaseHost.Lease lease,boolean held){
        if(oneShot||stream==null||stream!=lease)return new Next(status(StdinLeaseHost.Status.STALE_LEASE),null);
        if(wait!=null)return new Next(status(StdinLeaseHost.Status.READ_BUSY),null);
        var op=new Op();
        var result=held?broker.reserve(lease):broker.request(lease);
        if(result.status()==StdinLeaseHost.Status.PENDING){wait=op;this.held=held;return new Next(result,op);}
        if(result.status()!=StdinLeaseHost.Status.RECORD)stream=null;
        return new Next(result,null);
    }
    /** Trusted serialized owner lane; no external callbacks during commit. */
    public record Arm(StdinStreamContinuation gate,Op op) {}
    public static StdinLeaseHost.Read commitMany(Arm[] arms,int winner){
        if(arms==null||arms.length<2||arms.length>64||winner<0||winner>=arms.length)return status(StdinLeaseHost.Status.STALE_LEASE);
        for(int i=0;i<arms.length;i++){
            var a=arms[i];if(a==null||a.gate()==null||!a.gate().owns(a.op())||!a.gate().held||a.gate().abandoned)return status(StdinLeaseHost.Status.STALE_LEASE);
            for(int j=0;j<i;j++)if(arms[j].gate()==a.gate())return status(StdinLeaseHost.Status.STALE_LEASE);
        }
        var w=arms[winner];if(w.gate().wakeToken()!=w.op())return status(StdinLeaseHost.Status.PENDING);
        var result=w.gate().dispatch(w.op());
        for(int i=0;i<arms.length;i++)if(i!=winner&&!arms[i].gate().abandon(arms[i].op()))throw new IllegalStateException("serialized selection invariant");
        return result;
    }
    public static StdinLeaseHost.Read commitPair(StdinStreamContinuation winner,Op w,StdinStreamContinuation loser,Op l){
        return commitMany(new Arm[]{new Arm(winner,w),new Arm(loser,l)},0);
    }
    public boolean retire(Op op){
        if(!owns(op)||retired)return false;
        retired=true;if(abandoned)clear();return true;
    }
    public Op wakeToken(){return wait!=null&&retired&&!abandoned&&broker.ready(stream)?wait:null;}
    public StdinLeaseHost.Read dispatch(Op op){
        if(!owns(op)||abandoned)return status(StdinLeaseHost.Status.STALE_LEASE);
        if(!retired)return status(StdinLeaseHost.Status.PENDING);
        var r=broker.poll(stream);
        if(r.status()!=StdinLeaseHost.Status.PENDING){if(oneShot||r.status()!=StdinLeaseHost.Status.RECORD)stream=null;clear();}
        return r;
    }
    public boolean abandon(Op op){
        if(!owns(op)||abandoned)return false;
        if(oneShot){if(!broker.cancel(stream))return false;stream=null;}
        else if(!broker.cancelPending(stream))return false;
        abandoned=true;if(retired)clear();return true;
    }
    public boolean close(StdinLeaseHost.Lease lease){
        if(oneShot||stream==null||stream!=lease||!broker.cancel(lease))return false;
        stream=null;if(wait!=null){abandoned=true;if(retired)clear();}return true;
    }
    public Drive drive(){return broker.drive();}
    public Completion completeChunk(Chunk ticket,byte[] bytes,boolean failed){return broker.completeChunk(ticket,bytes,failed);}
    public void revoke(){broker.revoke();stream=null;if(wait!=null){abandoned=true;if(retired)clear();}}
    public boolean quiescent(){return wait==null&&broker.quiescent();}
}
}
