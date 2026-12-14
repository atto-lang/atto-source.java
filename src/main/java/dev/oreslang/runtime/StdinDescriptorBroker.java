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
    public StdinLeaseHost.Read poll(StdinLeaseHost.Lease lease) { return host.poll(lease); }
    public boolean cancel(StdinLeaseHost.Lease lease) { return host.cancel(lease); }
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
            case RECORD -> { finishRecord(frame.record(),false); frame.acknowledge(); }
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
}
