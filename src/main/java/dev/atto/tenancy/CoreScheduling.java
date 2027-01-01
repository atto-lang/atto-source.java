package dev.atto.tenancy;

/**
 * Whether the other hardware thread of a core stays idle while a guest runs. Linux 5.14 and later can do it, at the price of
 * throughput.
 */
public enum CoreScheduling { // in the order of TenantVmCApi.h
    /** It runs whatever the system likes. */
    OFF,
    /** {@link TenantVmHost#besideGuests} says whether it worked. */
    IF_POSSIBLE,
    /** The host does not start if it would be {@link BesideGuests#UNAVAILABLE}. */
    REQUIRED
}
