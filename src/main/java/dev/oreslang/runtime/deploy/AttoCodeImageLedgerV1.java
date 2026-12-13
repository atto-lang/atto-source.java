package dev.oreslang.runtime.deploy;

/**
 * Java host port of atto-common-source {@code stdlib/alloc/code_lease.atto}
 * ({@code CodeImageLedger}); conformance: {@code lease-vectors-v1.json}.
 *
 * <p>One ledger per loaded code image. Each incarnation running the image and
 * each pending code route naming it holds a LEASE; each cohort that may route
 * to it holds a REFERENCE. The image may be unloaded only after
 * {@link #retire()} returns {@link AttoDeployRouteV1#OK}, which requires both
 * counters at zero; a retired ledger never admits a lease or reference again.
 * Counters are bounded at 2^32 - 1 and fail closed instead of wrapping.</p>
 *
 * <p>Methods are synchronized so runtime threads observe one linear history;
 * decisions are exactly the shared module's.</p>
 */
public final class AttoCodeImageLedgerV1 {
    static final long COUNTER_LIMIT = 4_294_967_295L;

    private final long imageId;
    private long leases;
    private long references;
    private boolean retired;

    private AttoCodeImageLedgerV1(long imageId) { this.imageId = imageId; }

    /** A ledger for {@code id}, or an unusable one (image id 0) when {@code id < 1}. */
    public static AttoCodeImageLedgerV1 open(long id) {
        return new AttoCodeImageLedgerV1(id < 1 ? 0 : id);
    }

    public long id() { return imageId; }
    public synchronized long leaseCount() { return leases; }
    public synchronized long referenceCount() { return references; }
    public synchronized boolean isRetired() { return retired; }

    public synchronized boolean retireAdmissible() {
        return imageId >= 1 && !retired && leases == 0 && references == 0;
    }

    /** New lease count, or -1 if retired, unusable or at the bound. */
    public synchronized long acquireLease() {
        if (imageId < 1 || retired || leases >= COUNTER_LIMIT) return -1;
        return ++leases;
    }

    /** Remaining lease count, or -1 on underflow (a double release is reported, not absorbed). */
    public synchronized long releaseLease() {
        if (leases <= 0) return -1;
        return --leases;
    }

    public synchronized long addReference() {
        if (imageId < 1 || retired || references >= COUNTER_LIMIT) return -1;
        return ++references;
    }

    public synchronized long dropReference() {
        if (references <= 0) return -1;
        return --references;
    }

    /** OK: retired, the runtime may unload. BUSY: leased or referenced. INVALID_ARGUMENT: unusable or already retired. */
    public synchronized int retire() {
        if (imageId < 1 || retired) return AttoDeployRouteV1.INVALID_ARGUMENT;
        if (leases != 0 || references != 0) return AttoDeployRouteV1.BUSY;
        retired = true;
        return AttoDeployRouteV1.OK;
    }
}
