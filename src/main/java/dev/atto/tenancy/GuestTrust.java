package dev.atto.tenancy;

/** Who vouches for a guest. */
public enum GuestTrust {
    /**
     * Code from a tenant that nobody here reviewed. Refused until the Spectre tests and an outside security review have
     * passed.
     */
    UNTRUSTED,
    /** The operator reviewed this exact library. The core still confines it. */
    REVIEWED
}
