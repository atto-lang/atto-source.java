package dev.oreslang.ai;

import java.util.List;

/**
 * Decoder plan lowered from a validated {@link SchemaIrDescriptor},
 * in declaration order. The Java analogue of Forge's
 * {@code descriptor_to_fields} + {@code Plan}: a decoder consumes
 * {@link #name(int)} / {@link #kind(int)} by index. Construction
 * re-validates the plan shape so a hand-built plan cannot smuggle
 * in an empty, oversized, or duplicate-field schema.
 */
public final class SchemaIrPlan {

    private final List<SchemaIrDescriptor.Field> fields;

    public SchemaIrPlan(List<SchemaIrDescriptor.Field> fields) {
        if (fields == null || fields.isEmpty() || fields.size() > SchemaIrDescriptor.MAX_FIELDS) {
            throw new SchemaIrException(SchemaIrException.Status.SCHEMA,
                    "plan must have 1.." + SchemaIrDescriptor.MAX_FIELDS + " fields");
        }
        for (int i = 0; i < fields.size(); i++) {
            for (int j = 0; j < i; j++) {
                if (fields.get(j).name().equals(fields.get(i).name())) {
                    throw new SchemaIrException(SchemaIrException.Status.SCHEMA,
                            "duplicate field name: " + fields.get(i).name());
                }
            }
        }
        this.fields = List.copyOf(fields);
    }

    public int count() {
        return fields.size();
    }

    public String name(int index) {
        return fields.get(index).name();
    }

    public SchemaIrDescriptor.Kind kind(int index) {
        return fields.get(index).kind();
    }

    public List<SchemaIrDescriptor.Field> fields() {
        return fields;
    }
}
