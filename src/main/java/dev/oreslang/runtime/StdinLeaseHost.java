package dev.oreslang.runtime;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Trusted serialized owner-lane state only. No reader thread, guest ABI, or authority.
 * A single context-owned descriptor broker must authenticate access and dispatch reads.
 * Logical cancellation retains the outstanding physical ticket until its completion.
 */
public final class StdinLeaseHost {
    public enum Kind { READ, STREAM }
    public enum Status { OK, PENDING, RECORD, EOF, CONSUMER_BUSY, READ_BUSY,
        STALE_LEASE, STALE_PHYSICAL, REVOKED, INVALID_RECORD, SOURCE_FAILURE }
    public static final class Lease { private Lease() {} }
    public static final class Physical { private Physical() {} }
    public record Claim(Status status, Lease token) {}
    public record Start(Status status, Physical ticket) {}
    public record Read(Status status, String record) {}
    public record Accounting(boolean lease, boolean pending, boolean physical, boolean staged, int stagedBytes) {}
    private final int limit;
    private Lease lease;
    private Physical physical;
    private Kind kind;
    private boolean pending, eof, revoked;
    private byte[] staged;
    private Status failure;

    public StdinLeaseHost(int limit) {
        if (limit < 1 || limit > 65536) throw new IllegalArgumentException("stdin record quota");
        this.limit = limit;
    }
    public Accounting accounting() {
        return new Accounting(lease != null, pending, physical != null, staged != null,
                staged == null ? 0 : staged.length);
    }
    public Claim claim(Kind mode) {
        if (mode == null) throw new IllegalArgumentException("kind");
        if (revoked) return new Claim(Status.REVOKED, null);
        if (lease != null) return new Claim(Status.CONSUMER_BUSY, null);
        lease = new Lease(); kind = mode;
        return new Claim(Status.OK, lease);
    }
    private boolean owns(Lease token) { return lease != null && lease == token; }
    private Read status(Status s) { return new Read(s, null); }
    private void delivered(boolean terminal) {
        pending = false;
        if (terminal || kind == Kind.READ) lease = null;
    }
    /** Reserve without consuming a staged record or terminal outcome. */
    public Read reserve(Lease token) {
        if (!owns(token)) return status(Status.STALE_LEASE);
        if (pending) return status(Status.READ_BUSY);
        pending = true;
        return status(Status.PENDING);
    }
    public Read request(Lease token) {
        var r=reserve(token);
        return r.status()==Status.PENDING?poll(token):r;
    }
    public Read poll(Lease token) {
        if (!owns(token)) return status(Status.STALE_LEASE);
        if (!pending) return status(Status.READ_BUSY);
        if (staged != null) {
            String text = new String(staged, StandardCharsets.UTF_8);
            Arrays.fill(staged, (byte)0); staged = null; delivered(false);
            return new Read(Status.RECORD, text);
        }
        if (failure != null) { delivered(true); return status(failure); }
        if (eof) { delivered(true); return status(Status.EOF); }
        return status(Status.PENDING);
    }
    public Start start() {
        if (revoked || !pending || physical != null || staged != null || eof || failure != null)
            return new Start(Status.PENDING, null);
        physical = new Physical();
        return new Start(Status.OK, physical);
    }
    /** Trusted provider supplies one already-framed record; null is EOF. */
    public Status complete(Physical ticket, byte[] bytes, boolean failed) {
        if (physical == null || physical != ticket) return Status.STALE_PHYSICAL;
        // Input is borrowed from the trusted serialized provider during this call.
        // Allocate and validate the owned copy before releasing the physical ticket.
        byte[] copy = null;
        Status error = null;
        if (!revoked && !failed && bytes != null) {
            if (bytes.length > limit) error = Status.INVALID_RECORD;
            else {
                copy = bytes.clone();
                try { StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(copy)); }
                catch (CharacterCodingException e) {
                    Arrays.fill(copy, (byte)0); copy = null; error = Status.INVALID_RECORD;
                }
            }
        }
        physical = null;
        if (revoked) return Status.OK;
        if (failed) failure = Status.SOURCE_FAILURE;
        else if (error != null) failure = error;
        else if (bytes == null) eof = true;
        else staged = copy;
        return Status.OK;
    }
    public boolean ready(Lease token) { return owns(token)&&pending&&(staged!=null||eof||failure!=null); }
    /** Owner lane: cancel one demand, retaining the stream and physical ticket. */
    public boolean cancelPending(Lease token) {
        if (!owns(token) || kind != Kind.STREAM || !pending) return false;
        pending = false; return true;
    }
    public boolean cancel(Lease token) {
        if (!owns(token)) return false;
        lease = null; pending = false; return true;
    }
    public void revoke() {
        revoked = true; lease = null; pending = false;
        if (staged != null) Arrays.fill(staged, (byte)0);
        staged = null;
    }
    public boolean quiescent() { return revoked && physical == null; }
}
