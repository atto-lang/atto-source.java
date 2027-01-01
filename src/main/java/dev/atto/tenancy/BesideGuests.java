package dev.atto.tenancy;

/**
 * What can run on the other hardware thread of a core while a guest runs on it. Two such threads share caches, so one can
 * measure what the other does.
 */
public enum BesideGuests { // in the order of TenantVmCApi.h
    /** The host was not asked to prevent it. */
    NOT_ASKED,
    /** Nothing. */
    NOTHING,
    /** This machine shows no core with two hardware threads. A virtual machine may hide that it has them. */
    NOT_NEEDED,
    /** Anything, and the system cannot prevent it. */
    UNAVAILABLE
}
