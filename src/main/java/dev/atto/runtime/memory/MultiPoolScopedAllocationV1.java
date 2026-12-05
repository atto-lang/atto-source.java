package dev.atto.runtime.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.Objects;
import java.util.function.IntConsumer;

/** Trusted host-only, thread-confined FFM backing. Counts requested payload
 * bytes, not allocator overhead or RSS. No actor scheduling or guest authority.
 * Callers must not construct unsafe aliases of the returned segments.
 */
public final class MultiPoolScopedAllocationV1 implements AutoCloseable {
    private final MultiPoolReservationLedgerV1 ledger;
    private final Thread owner = Thread.currentThread();
    private final MemorySegment[] segments;
    private final Arena arena;
    private long token;
    private boolean backing_closed;

    private MultiPoolScopedAllocationV1(MultiPoolReservationLedgerV1 ledger, int pools) {
        this.ledger = ledger;
        segments = new MemorySegment[pools];
        arena = Arena.ofConfined();
    }

    /** Null on accounting denial; FFM failures propagate after rollback.
     * Signed-negative selected amounts are not representable FFM byte counts.
     */
    public static MultiPoolScopedAllocationV1 open(MultiPoolReservationLedgerV1 ledger,
                                                    boolean[] selected, long[] amounts) {
        return open_checked(ledger, selected, amounts, i -> {});
    }

    // Package-local pre-allocation fault injection; cannot supply backing.
    static MultiPoolScopedAllocationV1 open_checked(MultiPoolReservationLedgerV1 ledger,
            boolean[] selected, long[] amounts, IntConsumer before_allocate) {
        Objects.requireNonNull(ledger);
        Objects.requireNonNull(before_allocate);
        boolean[] mask = selected.clone();
        long[] sizes = amounts.clone();
        if (mask.length != sizes.length) return null;
        for (int i = 0; i < mask.length; i++) if (mask[i] && sizes[i] < 0) return null;
        // Construct all ownership bookkeeping before charging.
        var scope = new MultiPoolScopedAllocationV1(ledger, mask.length);
        try {
            scope.token = ledger.reserve(mask, sizes);
            if (scope.token == 0) {
                scope.close();
                return null;
            }
            for (int i = 0; i < mask.length; i++) {
                if (!mask[i] || sizes[i] == 0) continue;
                before_allocate.accept(i);
                scope.segments[i] = scope.arena.allocate(sizes[i], 1);
            }
            return scope;
        } catch (RuntimeException | Error failure) {
            try { scope.close(); }
            catch (RuntimeException | Error cleanup) {
                // A failed physical close keeps the charge, even if the failed
                // construction cannot be returned. Never pretend it was freed.
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void check_owner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("wrong allocation owner");
    }

    public MemorySegment data(int pool) {
        check_owner();
        if (backing_closed) throw new IllegalStateException("allocation closed");
        return pool >= 0 && pool < segments.length ? segments[pool] : null;
    }

    @Override public void close() {
        check_owner();
        if (!backing_closed) {
            // FFM invalidates all segments and relinquishes native backing.
            // If close fails, leave both token and state intact; no refund.
            arena.close();
            backing_closed = true;
        }
        if (token != 0) {
            if (!ledger.acknowledge_reclaim(token))
                throw new IllegalStateException("allocation refund rejected");
            token = 0;
        }
    }
}
