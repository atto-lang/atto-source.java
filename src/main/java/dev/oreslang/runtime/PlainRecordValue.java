package dev.oreslang.runtime;

/** A guest record that nothing can change after it was made. Only the evaluator makes them. */
public interface PlainRecordValue {
    java.util.Map<String, Object> plainFields();
}
