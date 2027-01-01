package dev.atto.tenancy;

/**
 * Whether a processor forgets what it learned about branches between two tenants. This needs Linux with the kernel module in
 * {@code tools/tenant-vm/kernel} of atto-source.llvm, and a free core for each carrier.
 */
public enum PredictorFlush { // in the order of TenantVmCApi.h
    /** It remembers. */
    OFF,
    /** {@link TenantVmHost#predictors} says whether it worked. */
    IF_POSSIBLE,
    /** The host does not start if it would be {@link Predictors#UNAVAILABLE}. */
    REQUIRED
}
