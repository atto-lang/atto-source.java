package dev.oreslang.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.HashMap;
import java.util.Map;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Trusted blocking host adapter; exclusive connected socket ownership.
 * Payload must remain immutable until send returns. ACK authentication and
 * inbound payload interpretation are caller obligations. Never call from an actor carrier. */
final class ProxyFramedSessionV1 {
    enum Send { SENT, BUSY, REJECTED }
    record Snapshot(long logical, long physical, boolean poisoned) {}
    private final Object state = new Object(), closeGate = new Object();
    private final Socket socket;
    private final OutputStream output;
    private final ProxyStreamCreditLedgerV1 ledger;
    private final IdentityHashMap<ProxyStreamCreditLedgerV1.Handle, Long> completed = new IdentityHashMap<>();
    private boolean busy, reading, closeAttempted, closeConfirmed;
    private record Route(int direction, long id, long incarnation) {}
    private final Map<Route, ProxyStreamCreditLedgerV1.Handle> routes = new HashMap<>();
    private byte[] ackSession, ackSecret;
    private long highestIncarnation;
    private static final byte[] ACK_DOMAIN = {65,84,84,79,65,67,75,49};
    private static boolean nonzero(byte[] b) { for(byte v:b) if(v!=0) return true; return false; }
    enum AckRole { INITIATOR, RESPONDER }
    // Trusted authenticated channel selects local role; only peer key verifies ACKs.
    boolean enableRoleAckAuth(byte[] exporter, byte[] context, AckRole local) {
        if (local == null) return false;
        try {
            var keys = ProxySessionKeysV1.derive(exporter, context);
            return enableAckAuth(keys.session(), local == AckRole.INITIATOR ? keys.responderAck() : keys.initiatorAck());
        } catch (GeneralSecurityException | IllegalArgumentException e) { return false; }
    }
    boolean enableAckAuth(byte[] session, byte[] secret) {
        if(session==null || session.length!=16 || secret==null || secret.length!=32) return false;
        byte[] sid=session.clone(), key=secret.clone();
        if(!nonzero(sid)||!nonzero(key)) return false;
        synchronized(state) {
            if(ackSession!=null || !completed.isEmpty() || ledger.isPoisoned()) return false;
            ackSession=sid; ackSecret=key; return true;
        }
    }
    ProxyStreamCreditLedgerV1.Handle openAuthenticated(ProxyStreamCreditLedgerV1.Direction d,long id,long window,long incarnation) {
        synchronized(state) {
            if(ackSession==null || Long.compareUnsigned(incarnation,highestIncarnation)<=0) return null;
            var h=ledger.open(d,id,window);
            if(h!=null){highestIncarnation=incarnation;routes.put(new Route(d.ordinal(),id,incarnation),h);completed.put(h,0L);}
            return h;
        }
    }
    // Caller owns the fixed-size frame through return. No wire data creates authority.
    boolean ackEnvelope(byte[] frame) {
        if(frame==null || frame.length!=81) return false;
        synchronized(state) {
            if(ackSession==null || ledger.isPoisoned()) return false;
            var b=ByteBuffer.wrap(frame);
            byte[] domain=new byte[8], session=new byte[16], tag=new byte[32];
            b.get(domain); b.get(session); int direction=b.get()&255;
            long id=b.getLong(), inc=b.getLong(), offset=b.getLong(); b.get(tag);
            if(direction>1 || !MessageDigest.isEqual(ACK_DOMAIN,domain) || !MessageDigest.isEqual(ackSession,session)) return false;
            try {
                Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(ackSecret,"HmacSHA256"));
                mac.update(frame,0,49);
                if(!MessageDigest.isEqual(mac.doFinal(),tag)) return false;
            } catch(GeneralSecurityException e) { return false; }
            var h=routes.get(new Route(direction,id,inc)); Long upper=completed.get(h);
            return upper!=null && Long.compareUnsigned(offset,upper)<=0 && ledger.ack(h,offset);
        }
    }
    private IOException closeFailure;
    ProxyFramedSessionV1(Socket socket, int maxStreams, long maxBytes) throws IOException {
        this.socket = Objects.requireNonNull(socket);
        ledger = new ProxyStreamCreditLedgerV1(maxStreams, maxBytes);
        output = socket.getOutputStream();
    }
    ProxyStreamCreditLedgerV1.Handle open(ProxyStreamCreditLedgerV1.Direction d, long id, long window) {
        synchronized (state) {
            if (ackSession != null) return null;
            var h = ledger.open(d,id,window);
            if (h != null) completed.put(h,0L);
            return h;
        }
    }
    // ACKs beyond successfully returned writes are rejected, not queued.
    // An early legitimate ACK must be retried by the trusted protocol adapter.
    boolean ack(ProxyStreamCreditLedgerV1.Handle h, long offset) {
        synchronized (state) {
            if (ackSession != null) return false;
            Long upper = completed.get(h);
            return upper != null && Long.compareUnsigned(offset,upper) <= 0 && ledger.ack(h,offset);
        }
    }
    Snapshot snapshot() {
        synchronized (state) { return new Snapshot(ledger.outstanding(),ledger.physicalBytes(),ledger.isPoisoned()); }
    }
    Send trySend(ProxyStreamCreditLedgerV1.Handle h, byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > 1048576) return Send.REJECTED;
        int n = payload.length;
        byte[] header = {(byte)(n >>> 24),(byte)(n >>> 16),(byte)(n >>> 8),(byte)n};
        final ProxyStreamCreditLedgerV1.Pin pin;
        synchronized (state) {
            if (ledger.isPoisoned()) return Send.REJECTED;
            if (busy) return Send.BUSY;
            pin = ledger.admitSend(h,n);
            if (pin == null) return Send.REJECTED;
            busy = true;
        }
        boolean success = false;
        try {
            output.write(header);
            output.write(payload);
            success = true;
        } finally {
            synchronized (state) {
                // OutputStream cannot report a partial byte count on exception.
                // Zero is a conservative lower bound, never a rollback.
                if (!ledger.finishFramedSend(pin,success ? n : 0,success)) {
                    ledger.poisonSession();
                    success = false;
                }
                if (success) completed.put(h,completed.get(h)+n);
                busy = false;
            }
            if (!success) close();
        }
        if (!success) throw new IOException("framed receipt invariant");
        return Send.SENT;
    }
    // Positive result is a complete frame. -1 means busy, 0 rejected.
    // Caller owns dst exclusively through return; discard it on failure.
    int tryReadInto(byte[] dst) throws IOException {
        if (dst == null || dst.length == 0) return 0;
        synchronized (state) {
            if (ledger.isPoisoned()) return 0;
            if (reading) return -1;
            reading = true;
        }
        boolean success = false;
        int n = 0;
        try {
            InputStream in = socket.getInputStream();
            byte[] h = new byte[4];
            if (in.readNBytes(h,0,4) != 4) throw new IOException("truncated header");
            long size = ((h[0]&255L)<<24)|((h[1]&255L)<<16)|((h[2]&255L)<<8)|(h[3]&255L);
            if (size == 0 || size > 1048576 || size > dst.length) throw new IOException("invalid inbound length");
            n = (int)size;
            if (in.readNBytes(dst,0,n) != n) throw new IOException("truncated body");
            success = true;
        } finally {
            synchronized (state) {
                if (ledger.isPoisoned()) success = false;
                if (!success) ledger.poisonSession();
                reading = false;
            }
            if (!success) close();
        }
        if (!success) throw new IOException("session closed during read");
        return n;
    }
    void close() throws IOException {
        synchronized (state) { ledger.poisonSession(); }
        synchronized (closeGate) {
            if (!closeAttempted) {
                closeAttempted = true;
                try {
                    socket.close();
                    synchronized (state) { closeConfirmed = true; }
                } catch (IOException e) { closeFailure = e; }
            }
            if (closeFailure != null) throw closeFailure;
        }
    }
    boolean retire(ProxyStreamCreditLedgerV1.Handle h) {
        synchronized (state) {
            if (!closeConfirmed || reading || !ledger.retireAfterDisposal(h)) return false;
            completed.remove(h);
            routes.values().removeIf(v -> v == h);
            return true;
        }
    }
}
