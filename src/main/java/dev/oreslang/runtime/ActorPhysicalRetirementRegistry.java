package dev.oreslang.runtime;

import java.util.IdentityHashMap;
import java.util.Objects;

/**
 * Bounded host-only physical receipt registry for a single ActorCell.
 * All methods are leaf operations: no callbacks, no guest work.
 * The owning lifecycle monitor serializes registration, STOP and retirement.
 * The trusted driver must register before acquiring/publishing a resource and
 * confirm release only after the last physical accessor has exited.
 */
final class ActorPhysicalRetirementRegistry {
    static final int MAX_PENDING = 4096;
    enum Kind { CHANNEL, NATIVE_IO, FFI, MUTEX, ITERATOR, BLOB, OTHER }
    static final class Receipt {
        private Receipt() {}
    }
    record Snapshot(int pending, boolean sealed, boolean retired, boolean failed) {}
    private final int limit;
    private final IdentityHashMap<Receipt, Kind> pending = new IdentityHashMap<>();
    private boolean sealed, retired;
    private Throwable failure;

    ActorPhysicalRetirementRegistry(int limit) {
        if (limit < 1 || limit > MAX_PENDING) throw new IllegalArgumentException("receipt capacity");
        this.limit = limit;
    }
    synchronized Receipt register(Kind kind) {
        Objects.requireNonNull(kind);
        if (sealed || retired || failure != null) throw new IllegalStateException("physical receipt admission sealed");
        if (pending.size() == limit) throw new IllegalStateException("physical receipt capacity");
        Receipt receipt = new Receipt();
        pending.put(receipt, kind);
        return receipt;
    }
    synchronized void seal() { sealed = true; }
    // Foreign and already-settled receipts are inert. Failure retains debt.
    synchronized boolean settle(Receipt receipt, Throwable releaseFailure) {
        Objects.requireNonNull(receipt);
        if (!pending.containsKey(receipt)) return false;
        if (releaseFailure != null) {
            if (failure == null) failure = releaseFailure;
            return false;
        }
        if (failure != null) return false; // sticky quarantine; no recovery authority here
        pending.remove(receipt);
        return true;
    }
    synchronized Throwable failure() { return failure; }
    synchronized Snapshot snapshot() { return new Snapshot(pending.size(), sealed, retired, failure != null); }
    synchronized boolean tryRetire() {
        if (!sealed || failure != null || !pending.isEmpty()) return false;
        retired = true;
        return true;
    }
}
