package dev.atto.tenancy;

/** How a request to the core ended. The order is the numbering of {@code TenantVmCApi.h}, which is frozen. */
public enum TenantVmStatus {
    OK, INVALID_ARGUMENT, DUPLICATE_TENANT, TENANT_QUOTA, HEAP_QUOTA, OUT_OF_ADDRESS_SPACE, STALE_HANDLE, FOREIGN_HANDLE,
    NOT_RUNNING, BUSY, PAYLOAD_TOO_LARGE, ACTOR_QUOTA, UNKNOWN_ACTOR, ACTOR_STOPPING, MAILBOX_FULL, HEAP_BUDGET, BAD_KIND,
    GUEST_ERROR, REPLY_TOO_LARGE, TENANT_FAILED, HOST_CLOSED, SIGNAL_HANDLER_LOST, ACTOR_RESTARTED, ACTOR_TERMINATED,
    CONFIDENTIAL_COMPUTE_UNAVAILABLE,
    /** Only for an upgrade: one of the two guests does not say what its actors take and keep. */
    NO_CONTRACT,
    /** Only for an upgrade: a kind of actor takes or answers something else, is gone, or has another number. */
    INTERFACE_CHANGED,
    /** Only for an upgrade: a live actor keeps its state in another form than the new code reads. */
    STATE_CHANGED,
    /** A number that is newer than this library. */
    UNKNOWN;

    private static final TenantVmStatus[] ALL = values();

    static TenantVmStatus of(int code) {
        return code >= 0 && code < ALL.length ? ALL[code] : UNKNOWN;
    }
}
