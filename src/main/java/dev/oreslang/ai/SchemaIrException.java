package dev.oreslang.ai;

/** Fail-closed rejection of a schema IR descriptor. */
public final class SchemaIrException extends RuntimeException {

    public enum Status {
        /** Malformed JSON or wrong canonical shape. */
        SYNTAX,
        /** Well-formed but not a valid descriptor (id, version, limits,
         * names, kinds, duplicates, or digest mismatch). */
        SCHEMA
    }

    private final Status status;

    public SchemaIrException(Status status, String message) {
        super(message);
        this.status = status;
    }

    public Status status() {
        return status;
    }
}
