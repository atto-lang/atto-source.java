package dev.atto.tenancy;

/** What a processor learned about branches from one tenant can steer what it runs ahead of time for the next one. */
public enum Predictors {
    /** The host was not asked to prevent it. */
    NOT_ASKED,
    /** The processor forgets it before another tenant runs there. */
    FLUSHED,
    /** There is no kernel module, no permission to use it, or fewer free cores than carriers. */
    UNAVAILABLE;

    static Predictors of(int code) { // as in TenantVmCApi.h
        return switch (code) {
            case 0 -> NOT_ASKED;
            case 1 -> FLUSHED;
            case 3 -> UNAVAILABLE;
            default -> throw new IllegalStateException("libtenantvm answered " + code);
        };
    }
}
