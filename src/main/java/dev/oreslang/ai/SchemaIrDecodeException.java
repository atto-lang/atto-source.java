package dev.oreslang.ai;

/** Fail-closed rejection of a typed AI payload. Mirrors the
 * {@code Status} enum in Forge's {@code typed_decode_v1.hpp}. */
public final class SchemaIrDecodeException extends RuntimeException {

    public enum Status {
        SYNTAX,
        FIELD,
        TYPE,
        RANGE,
        UNICODE,
        BUDGET,
        SCHEMA
    }

    private final Status status;

    public SchemaIrDecodeException(Status status, String message) {
        super(message);
        this.status = status;
    }

    public Status status() {
        return status;
    }
}
