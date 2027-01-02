package dev.atto.tenancy;

/**
 * A value that is not of its type, a reply that is no frame, an {@code actors.json} that does not fit its library, or a file
 * grant that is not valid.
 */
public final class ValueRefusedException extends IllegalArgumentException {
    private static final long serialVersionUID = 1;

    ValueRefusedException(String reason) {
        super(reason);
    }
}
