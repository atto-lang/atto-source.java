package dev.oreslang.types;

/** Typed primary value lookup failure; preserves the legacy human message. */
public final class UnresolvedValueDiagnostic extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final String subject;
    public UnresolvedValueDiagnostic(String subject) {
        super("unknown name '" + subject + "'");
        this.subject = java.util.Objects.requireNonNull(subject);
    }
    public String subject() { return subject; }
}
