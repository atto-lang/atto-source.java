package dev.oreslang.ai;

import java.util.List;

/**
 * A decoded, schema-admissible value in plan (declaration) order.
 * Produced only by {@link SchemaIrDecoder}; a failed decode throws
 * and never yields a partial record.
 */
public final class SchemaIrRecord {

    /** One decoded field value. Unused components are zero/false/null. */
    public record Value(SchemaIrDescriptor.Kind kind, long integer, boolean boolValue, String stringValue) {
        public static Value integer(long value) {
            return new Value(SchemaIrDescriptor.Kind.INTEGER, value, false, null);
        }

        public static Value bool(boolean value) {
            return new Value(SchemaIrDescriptor.Kind.BOOLEAN, 0, value, null);
        }

        public static Value string(String value) {
            return new Value(SchemaIrDescriptor.Kind.STRING, 0, false, value);
        }
    }

    private final List<Value> values;
    private final boolean repaired;

    public SchemaIrRecord(List<Value> values, boolean repaired) {
        this.values = List.copyOf(values);
        this.repaired = repaired;
    }

    public List<Value> values() {
        return values;
    }

    public int count() {
        return values.size();
    }

    public Value value(int index) {
        return values.get(index);
    }

    /** True when a single trailing comma was repaired (recover mode). */
    public boolean repaired() {
        return repaired;
    }
}
