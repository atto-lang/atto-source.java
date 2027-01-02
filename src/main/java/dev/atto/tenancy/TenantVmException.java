package dev.atto.tenancy;

/** The core refused to open a tenant, to start an actor, or to upgrade a tenant. */
public final class TenantVmException extends RuntimeException {
    private static final long serialVersionUID = 1;
    private final TenantVmStatus status;
    private final int kind;

    TenantVmException(String action, TenantVmStatus status) {
        this(action, status, -1);
    }

    TenantVmException(String action, TenantVmStatus status, int kind) {
        super(action + ": " + status);
        this.status = status;
        this.kind = kind;
    }

    public TenantVmStatus status() {
        return status;
    }

    /**
     * The first actor kind in the way of an upgrade, for {@link TenantVmStatus#INTERFACE_CHANGED} and
     * {@link TenantVmStatus#STATE_CHANGED}, and otherwise -1.
     */
    public int kind() {
        return kind;
    }
}
