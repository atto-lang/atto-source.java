package dev.oreslang.runtime;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Trusted blocking host adapter; exclusive connected socket ownership.
 * Payload must remain immutable until send returns. ACK authentication and
 * inbound parsing are caller obligations. Never call from an actor carrier. */
final class ProxyFramedSessionV1 {
    enum Send { SENT, BUSY, REJECTED }
    record Snapshot(long logical, long physical, boolean poisoned) {}
    private final Object state = new Object(), closeGate = new Object();
    private final Socket socket;
    private final OutputStream output;
    private final ProxyStreamCreditLedgerV1 ledger;
    private final IdentityHashMap<ProxyStreamCreditLedgerV1.Handle, Long> completed = new IdentityHashMap<>();
    private boolean busy, closeAttempted, closeConfirmed;
    private IOException closeFailure;
    ProxyFramedSessionV1(Socket socket, int maxStreams, long maxBytes) throws IOException {
        this.socket = Objects.requireNonNull(socket);
        ledger = new ProxyStreamCreditLedgerV1(maxStreams, maxBytes);
        output = socket.getOutputStream();
    }
    ProxyStreamCreditLedgerV1.Handle open(ProxyStreamCreditLedgerV1.Direction d, long id, long window) {
        synchronized (state) {
            var h = ledger.open(d,id,window);
            if (h != null) completed.put(h,0L);
            return h;
        }
    }
    // ACKs beyond successfully returned writes are rejected, not queued.
    // An early legitimate ACK must be retried by the trusted protocol adapter.
    boolean ack(ProxyStreamCreditLedgerV1.Handle h, long offset) {
        synchronized (state) {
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
            if (!closeConfirmed || !ledger.retireAfterDisposal(h)) return false;
            completed.remove(h);
            return true;
        }
    }
}
