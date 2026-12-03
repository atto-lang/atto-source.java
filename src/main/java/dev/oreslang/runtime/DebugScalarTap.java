package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/** Host-owned, preallocated scalar queue. No guest address or reference is stored. */
final class DebugScalarTap {
    static final int MAX_RECORDS = 256;
    private static final byte INTEGER = 1, BOOL = 2, LOCATION = 3;
    private final ReentrantLock lock = new ReentrantLock();
    // Separate primitive payloads from immutable compiler-owned host metadata.
    private final long[] values;
    private final byte[] kinds;
    private final DebugScalarRecord.Site[] sites;
    private int head;
    private int size;
    private boolean revoked;

    DebugScalarTap(int capacity) {
        if (capacity < 1 || capacity > MAX_RECORDS) throw new IllegalArgumentException("invalid diagnostic capacity");
        values = new long[capacity];
        kinds = new byte[capacity];
        sites = new DebugScalarRecord.Site[capacity];
    }

    long integer(DebugScalarRecord.Site site, long value) {
        if (site.approvedExpression() != null) offer(site, INTEGER, value);
        return value;
    }

    boolean bool(DebugScalarRecord.Site site, boolean value) {
        if (site.approvedExpression() != null) offer(site, BOOL, value ? 1 : 0);
        return value;
    }

    void location(DebugScalarRecord.Site site) {
        if (site.approvedExpression() == null) offer(site, LOCATION, 0);
    }

    // No explicit allocation, rendering, callback, guest read, or blocking
    // lock acquisition on this producer path. Not a JVM-wide zero-GC proof.
    private void offer(DebugScalarRecord.Site site, byte kind, long value) {
        if (!lock.tryLock()) return;
        try {
            if (revoked || size == sites.length) return;
            int index = (head + size) % sites.length;
            sites[index] = site;
            kinds[index] = kind;
            values[index] = value;
            size++;
        } finally { lock.unlock(); }
    }

    // Host drain only: detach primitives and compiler metadata under lock,
    // clear the slot, then render outside the producer lock. The record is
    // transferred at removal; revocation cannot recall already detached data.
    byte[] poll() {
        DebugScalarRecord.Site site;
        byte kind;
        long value;
        lock.lock();
        try {
            if (revoked || size == 0) return null;
            site = sites[head];
            kind = kinds[head];
            value = values[head];
            sites[head] = null;
            kinds[head] = 0;
            values[head] = 0;
            head = (head + 1) % sites.length;
            size--;
        } finally { lock.unlock(); }
        return switch (kind) {
            case INTEGER -> DebugScalarRecord.integer(site.path(), site.line(), site.column(), site.approvedExpression(), value);
            case BOOL -> DebugScalarRecord.bool(site.path(), site.line(), site.column(), site.approvedExpression(), value != 0);
            case LOCATION -> DebugScalarRecord.location(site.path(), site.line(), site.column());
            default -> throw new IllegalStateException("invalid diagnostic slot kind");
        };
    }

    void revoke() {
        lock.lock();
        try {
            revoked = true;
            Arrays.fill(sites, null);
            Arrays.fill(kinds, (byte) 0);
            Arrays.fill(values, 0L);
            size = 0;
            head = 0;
        } finally { lock.unlock(); }
    }
}
