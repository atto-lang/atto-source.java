package dev.oreslang.compiler.sql;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable, bounded positional binding plan. No SQL interpolation or execution. */
public final class SqlBindingPlanV1 {
    public enum Kind { INT, TEXT, BOOL, FLOAT }
    public record Parameter(String name, Kind kind, boolean nullable) {
        public Parameter {
            if (name == null || name.isEmpty()) throw new IllegalArgumentException("empty parameter name");
            Objects.requireNonNull(kind);
        }
    }
    private record Binding(Kind kind, Object value) { }
    private final List<Binding> bindings;
    private SqlBindingPlanV1(List<Binding> bindings) { this.bindings = List.copyOf(bindings); }
    public int size() { return bindings.size(); }

    /** Validate every argument before a statement is prepared or bound. Owner-confined inputs. */
    public static SqlBindingPlanV1 of(List<Parameter> positions, Map<String, ?> arguments) {
        Objects.requireNonNull(positions);
        Objects.requireNonNull(arguments);
        if (positions.size() > 4096 || arguments.size() > 4096)
            throw new IllegalArgumentException("E_SQL_BIND_BUDGET");
        var parameters = List.copyOf(positions);
        Map<String, Parameter> names = new LinkedHashMap<>();
        for (Parameter p : parameters) {
            Parameter previous = names.get(p.name());
            if (previous != null && previous.kind() != p.kind())
                throw new IllegalArgumentException("E_SQL_BIND_TYPE_CONFLICT: " + p.name());
            names.put(p.name(), new Parameter(p.name(), p.kind(), p.nullable() && (previous == null || previous.nullable())));
        }
        Map<String, ?> values = new LinkedHashMap<>(arguments);
        if (!values.keySet().equals(names.keySet())) throw new IllegalArgumentException("E_SQL_BIND_NAMES");
        for (Parameter p : names.values()) {
            Object v = values.get(p.name());
            if (v == null) {
                if (!p.nullable()) throw new IllegalArgumentException("E_SQL_BIND_NULL: " + p.name());
                continue;
            }
            boolean valid = switch (p.kind()) {
                case INT -> v instanceof Long;
                case TEXT -> v instanceof String;
                case BOOL -> v instanceof Boolean;
                case FLOAT -> v instanceof Double d && Double.isFinite(d);
            };
            if (!valid) throw new IllegalArgumentException("E_SQL_BIND_TYPE: " + p.name());
        }
        var ordered = new ArrayList<Binding>(parameters.size());
        for (Parameter p : parameters) ordered.add(new Binding(p.kind(), values.get(p.name())));
        return new SqlBindingPlanV1(ordered);
    }

    /** On SQLException, caller must discard the statement; never execute partially bound SQL. */
    public void bind(PreparedStatement statement) throws SQLException {
        Objects.requireNonNull(statement);
        for (int i = 0; i < bindings.size(); i++) {
            Binding b = bindings.get(i);
            int index = i + 1;
            if (b.value() == null) {
                statement.setNull(index, switch (b.kind()) {
                    case INT -> Types.BIGINT;
                    case TEXT -> Types.VARCHAR;
                    case BOOL -> Types.BOOLEAN;
                    case FLOAT -> Types.DOUBLE;
                });
            } else {
                switch (b.kind()) {
                    case INT -> statement.setLong(index, (Long) b.value());
                    case TEXT -> statement.setString(index, (String) b.value());
                    case BOOL -> statement.setBoolean(index, (Boolean) b.value());
                    case FLOAT -> statement.setDouble(index, (Double) b.value());
                }
            }
        }
    }
}
