package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;
import java.util.IdentityHashMap;

/** Host-only serialized credit accounting for one authenticated session.
 * Authentication, frame I/O and actual byte disposal remain caller obligations. */
final class ProxyStreamCreditLedgerV1 {
    enum Direction { FORWARD, REVERSE }
    private record Key(Direction direction, long id) {}
    static final class Handle {
        private final Key key;
        private Handle(Key key) { this.key = key; }
    }
    static final class Pin { private Pin() {} }
    static final int MAX_PHYSICAL_PINS = 65536;
    private static final class Stream {
        final Handle handle;
        final long window;
        long sent, acked;
        boolean closing;
        int pins;
        Stream(Handle handle, long window) { this.handle = handle; this.window = window; }
        long outstanding() { return sent - acked; }
    }
    private final Map<Key, Stream> streams = new HashMap<>();
    private record Receipt(Stream stream, long bytes) {}
    private final Map<Pin, Receipt> physical = new IdentityHashMap<>();
    private final int maxStreams;
    private final long maxBytes;
    private long outstanding, physicalBytes;
    private boolean poisoned;
    ProxyStreamCreditLedgerV1(int maxStreams, long maxBytes) {
        if (maxStreams < 1 || maxStreams > 65536 || maxBytes < 0) throw new IllegalArgumentException();
        this.maxStreams = maxStreams;
        this.maxBytes = maxBytes;
    }
    synchronized Handle open(Direction direction, long id, long window) {
        if (poisoned || direction == null || id == 0 || window < 0 || window > maxBytes || streams.size() >= maxStreams) return null;
        Key key = new Key(direction, id);
        if (streams.containsKey(key)) return null;
        Handle h = new Handle(key);
        streams.put(key, new Stream(h, window));
        return h;
    }
    private Stream resolve(Handle h) {
        if (h == null) return null;
        Stream s = streams.get(h.key);
        return s != null && s.handle == h ? s : null;
    }
    synchronized boolean reserve(Handle h, long n) {
        Stream s = resolve(h);
        if (s == null || poisoned || s.closing || n <= 0 || n > s.window - s.outstanding() || n > maxBytes - outstanding
                || Long.compareUnsigned(n, ~s.sent) > 0) return false;
        s.sent += n;
        outstanding += n;
        return true;
    }
    synchronized boolean ack(Handle h, long offset) {
        Stream s = resolve(h);
        if (s == null || poisoned || s.closing || Long.compareUnsigned(offset, s.acked) < 0 || Long.compareUnsigned(offset, s.sent) > 0) return false;
        long released = offset - s.acked;
        s.acked = offset;
        outstanding -= released;
        return true;
    }
    /** Fence admission and ACKs without releasing outstanding bytes or identity. */
    synchronized boolean beginClose(Handle h) {
        Stream s = resolve(h);
        if (s == null) return false;
        s.closing = true;
        return true;
    }
    /** Register before trusted physical dispatch; serialized against close. */
    synchronized Pin pinPhysical(Handle h) {
        Stream s = resolve(h);
        if (s == null || poisoned || s.closing || physical.size() >= MAX_PHYSICAL_PINS) return null;
        Pin p = new Pin();
        physical.put(p, new Receipt(s, 0));
        s.pins++;
        return p;
    }
    /** Atomically charge bytes and pin physical dispatch under the same monitor. */
    synchronized Pin admitSend(Handle h, long n) {
        Stream s = resolve(h);
        if (s == null || poisoned || s.closing || n <= 0 || n > s.window - s.outstanding()
                || n > maxBytes - outstanding || n > maxBytes - physicalBytes || Long.compareUnsigned(n, ~s.sent) > 0
                || physical.size() >= MAX_PHYSICAL_PINS) return null;
        Pin p = new Pin();
        physical.put(p, new Receipt(s, n));
        s.pins++;
        s.sent += n;
        outstanding += n;
        physicalBytes += n;
        return p;
    }
    /** Only the trusted completion path may settle a pin, exactly once. */
    synchronized boolean settlePhysical(Pin p) {
        Receipt r = physical.get(p);
        if (r == null || r.bytes() != 0) return false;
        physical.remove(p);
        r.stream().pins--;
        return true;
    }
    /** Trusted completion after buffer ownership returns. Failed writes fence before release. */
    synchronized boolean finishSend(Pin p, long written, boolean success) {
        Receipt r = physical.get(p);
        if (r == null || r.bytes() == 0 || written < 0 || written > r.bytes()
                || (success && written != r.bytes())) return false;
        if (!success) r.stream().closing = true;
        physicalBytes -= r.bytes();
        physical.remove(p);
        r.stream().pins--;
        return true;
    }
    /** Framing loss is terminal. Existing physical receipts remain live. */
    synchronized void poisonSession() { poisoned = true; }
    synchronized boolean isPoisoned() { return poisoned; }
    synchronized boolean finishFramedSend(Pin p, long written, boolean success) {
        if (!finishSend(p, written, success)) return false;
        if (!success) poisonSession();
        return true;
    }
    synchronized long physicalBytes() { return physicalBytes; }
    /** Trusted owner only, after actual pending bytes are disposed. */
    synchronized boolean retireAfterDisposal(Handle h) {
        Stream s = resolve(h);
        if (s == null || (!s.closing && !poisoned) || s.pins != 0) return false;
        outstanding -= s.outstanding();
        streams.remove(h.key);
        return true;
    }
    synchronized long outstanding() { return outstanding; }
}
