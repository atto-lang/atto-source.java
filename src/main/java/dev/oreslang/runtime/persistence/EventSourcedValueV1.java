package dev.oreslang.runtime.persistence;

import java.util.List;

/**
 * An immutable Atto record or enum value. The name is the enum case, or empty
 * for a record. Values are Long, Boolean or String, in the order of the type's
 * fields, which is by name. Use EventSourcedTypeV1.value and field from a host.
 */
public record EventSourcedValueV1(String name, List<Object> values) {
    public EventSourcedValueV1 { values = List.copyOf(values); }
    public EventSourcedValueV1(String name, Object... values) { this(name, List.of(values)); }

    public long intAt(int index) { return (Long) values.get(index); }
    public boolean boolAt(int index) { return (Boolean) values.get(index); }
    public String stringAt(int index) { return (String) values.get(index); }
}
