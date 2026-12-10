package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.Objects;

/** Trusted host typed DATA copy adapter. Dispatch and settlement remain
 * runtime-only. Not guest lowering, ActorRef authentication or CONTROL. */
public final class ActorAdtLogicalMailboxV1 implements AutoCloseable {
    private final LogicalActorProxyMailboxV1 mailbox;
    private final int slots;
    private final int bytes;
    public ActorAdtLogicalMailboxV1(int slots, int bytes) {
        if (slots < 1 || slots > 4096 || bytes < 7 || bytes > 4096 * 265)
            throw new IllegalArgumentException("ADT mailbox budget");
        this.slots = slots;
        this.bytes = bytes;
        mailbox = new LogicalActorProxyMailboxV1(slots, Math.min(265, bytes), bytes);
    }
    public long admit(ActorAdtDataWireV1.Value value) {
        return mailbox.admit(ActorAdtDataWireV1.encode(value)).messageSequence();
    }
    // Snapshot a complete trusted host batch before publishing any member.
    // No arbitrary guest callbacks or caller-defined List implementations.
    public void admitTurnAtomic(ActorAdtDataWireV1.Value[] values) {
        Objects.requireNonNull(values);
        if (values.length > slots) throw new IllegalArgumentException("batch slot budget");
        var snapshot = values.clone();
        var frames = new ArrayList<byte[]>(snapshot.length);
        int total = 0;
        for (var value : snapshot) {
            var frame = ActorAdtDataWireV1.encode(value);
            if (frame.length > bytes - total) throw new IllegalArgumentException("batch byte budget");
            total += frame.length;
            frames.add(frame);
        }
        mailbox.admitTurnAtomic(frames);
    }
    record Dispatch(long sequence, ActorAdtDataWireV1.Value value) { }
    synchronized Dispatch pollDispatch() {
        var envelope = mailbox.pollDispatch();
        if (envelope == null) return null;
        try {
            return new Dispatch(envelope.messageSequence(), ActorAdtDataWireV1.decode(envelope.payload()));
        } catch (RuntimeException | Error failure) {
            mailbox.requeueProvenUnsent(envelope.messageSequence());
            throw failure;
        }
    }
    synchronized void complete(long sequence) { mailbox.complete(sequence); }
    LogicalActorProxyMailboxV1.Snapshot snapshot() { return mailbox.snapshot(); }
    @Override public synchronized void close() { mailbox.close(); }
}
