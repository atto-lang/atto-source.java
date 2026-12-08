package dev.oreslang.runtime;

import java.util.HashMap;
import java.util.Map;

/** Host-only serialized credit accounting for one authenticated session.
 * Authentication, frame I/O and actual byte disposal remain caller obligations. */
final class ProxyStreamCreditLedgerV1 {
    enum Direction { FORWARD, REVERSE }
    private record Key(Direction direction, long id) {}
    static final class Handle {
        private final Key key;
        private Handle(Key key) { this.key = key; }
    }
    private static final class Stream {
        final Handle handle;
        final long window;
        long sent, acked;
        boolean closing;
        Stream(Handle handle, long window) { this.handle = handle; this.window = window; }
        long outstanding() { return sent - acked; }
    }
    private final Map<Key, Stream> streams = new HashMap<>();
    private final int maxStreams;
    private final long maxBytes;
    private long outstanding;
    ProxyStreamCreditLedgerV1(int maxStreams, long maxBytes) {
        if (maxStreams < 1 || maxStreams > 65536 || maxBytes < 0) throw new IllegalArgumentException();
        this.maxStreams = maxStreams;
        this.maxBytes = maxBytes;
    }
    synchronized Handle open(Direction direction, long id, long window) {
        if (direction == null || id == 0 || window < 0 || window > maxBytes || streams.size() >= maxStreams) return null;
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
        if (s == null || s.closing || n <= 0 || n > s.window - s.outstanding() || n > maxBytes - outstanding
                || Long.compareUnsigned(n, ~s.sent) > 0) return false;
        s.sent += n;
        outstanding += n;
        return true;
    }
    synchronized boolean ack(Handle h, long offset) {
        Stream s = resolve(h);
        if (s == null || s.closing || Long.compareUnsigned(offset, s.acked) < 0 || Long.compareUnsigned(offset, s.sent) > 0) return false;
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
    /** Trusted owner only, after actual pending bytes are disposed. */
    synchronized boolean retireAfterDisposal(Handle h) {
        Stream s = resolve(h);
        if (s == null || !s.closing) return false;
        outstanding -= s.outstanding();
        streams.remove(h.key);
        return true;
    }
    synchronized long outstanding() { return outstanding; }
}
