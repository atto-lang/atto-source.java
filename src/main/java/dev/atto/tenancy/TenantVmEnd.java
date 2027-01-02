package dev.atto.tenancy;

/** Why a tenant ended. Frozen like {@link TenantVmStatus}. */
public enum TenantVmEnd {
    NONE, MEMORY_FAULT, WILD_ACCESS, STACK_OVERFLOW, TRAP, TURN_DEADLINE, CPU_BUDGET, HOST_KILL, HOST_CLOSED,
    /** A number that is newer than this library. */
    UNKNOWN;

    private static final TenantVmEnd[] ALL = values();

    static TenantVmEnd of(int code) {
        return code >= 0 && code < ALL.length ? ALL[code] : UNKNOWN;
    }
}
