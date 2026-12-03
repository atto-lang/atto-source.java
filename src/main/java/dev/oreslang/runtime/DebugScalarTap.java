package dev.oreslang.runtime;

import java.util.concurrent.locks.ReentrantLock;

/** Host-owned scalar diagnostic boundary. Not a guest capability or compiler lowering. */
final class DebugScalarTap {
    static final int MAX_RECORDS = 256;
    private final ReentrantLock lock = new ReentrantLock();
    private final byte[][] ring;
    private int head;
    private int size;
    private boolean revoked;

    // Only a trusted runtime may construct a buffer after policy admission.
    DebugScalarTap(int capacity) {
        if (capacity < 1 || capacity > MAX_RECORDS) throw new IllegalArgumentException("invalid diagnostic capacity");
        ring = new byte[capacity][];
    }

    /** Metadata must originate from checked source and privacy admission. */
    record Site(String path, int line, int column, String approvedExpression) {
        Site {
            if (approvedExpression != null && approvedExpression.length() > 8192)
                throw new IllegalArgumentException("debug metadata exceeds source budget");
            if (approvedExpression == null) DebugScalarRecord.location(path, line, column);
            else DebugScalarRecord.integer(path, line, column, approvedExpression, 0);
        }
    }

    // Java evaluates the primitive argument before entering this function. No
    // supplier/callback can be repeated or evaluated on a diagnostic worker.
    long integer(Site site, long value) {
        if (lock.tryLock()) {
            try {
                if (!revoked && size < ring.length && site.approvedExpression() != null)
                    append(DebugScalarRecord.integer(site.path(), site.line(), site.column(), site.approvedExpression(), value));
            } finally { lock.unlock(); }
        }
        return value;
    }

    boolean bool(Site site, boolean value) {
        if (lock.tryLock()) {
            try {
                if (!revoked && size < ring.length && site.approvedExpression() != null)
                    append(DebugScalarRecord.bool(site.path(), site.line(), site.column(), site.approvedExpression(), value));
            } finally { lock.unlock(); }
        }
        return value;
    }

    void location(Site site) {
        if (lock.tryLock()) {
            try {
                if (!revoked && size < ring.length && site.approvedExpression() == null)
                    append(DebugScalarRecord.location(site.path(), site.line(), site.column()));
            } finally { lock.unlock(); }
        }
    }

    private void append(byte[] record) {
        ring[(head + size) % ring.length] = record;
        size++;
    }

    // Host drain only. Returned bytes are detached, and no guest reference is retained.
    byte[] poll() {
        lock.lock();
        try {
            if (revoked || size == 0) return null;
            byte[] record = ring[head];
            ring[head] = null;
            head = (head + 1) % ring.length;
            size--;
            return record;
        } finally { lock.unlock(); }
    }

    // Host control only; revocation prevents new admission and discards queued
    // records. It cannot recall bytes already transferred to the host consumer.
    void revoke() {
        lock.lock();
        try {
            revoked = true;
            java.util.Arrays.fill(ring, null);
            size = 0;
            head = 0;
        } finally { lock.unlock(); }
    }
}
