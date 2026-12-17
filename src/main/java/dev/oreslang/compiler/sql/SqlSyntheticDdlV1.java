package dev.oreslang.compiler.sql;

import java.util.Comparator;
import java.util.List;

/** Inert DDL for a fresh disposable database. Never connects to an engine. */
public final class SqlSyntheticDdlV1 {
    private SqlSyntheticDdlV1() { }
    public enum Dialect { SQLITE, POSTGRES }
    public static String render(List<SqlQueryCheckerV1.Table> schema, Dialect dialect) {
        var tables = List.copyOf(schema);
        SqlCheckedStringExportV1.fingerprint(tables); // validate the same bounded logical schema
        java.util.Objects.requireNonNull(dialect);
        var out = new StringBuilder();
        for (var table : tables.stream().sorted(Comparator.comparing(SqlQueryCheckerV1.Table::name)).toList()) {
            if (dialect==Dialect.SQLITE && table.name().startsWith("sqlite_")) throw new IllegalArgumentException("reserved SQLite table name");
            out.append("CREATE TABLE ").append(identifier(table.name(),dialect)).append(" (");
            boolean first=true;
            for (var column : table.columns()) {
                if (column.hasDefault()) throw new IllegalArgumentException("logical default value unavailable");
                if (!first) out.append(", ");
                first=false;
                out.append(identifier(column.name(),dialect)).append(' ').append(switch(column.type()) {
                    case INT -> dialect==Dialect.POSTGRES?"BIGINT":"INTEGER";
                    case TEXT -> "TEXT";
                    case BOOL -> "BOOLEAN";
                    case FLOAT -> dialect==Dialect.POSTGRES?"DOUBLE PRECISION":"REAL";
                });
                if (!column.nullable()) out.append(" NOT NULL");
            }
            out.append(");\n");
        }
        return out.toString();
    }
    private static String identifier(String name,Dialect dialect) {
        if (!name.matches("[a-z_][a-z0-9_]{0,127}") || (dialect==Dialect.POSTGRES && name.length()>63))
            throw new IllegalArgumentException("unsupported dialect identifier");
        return "\""+name+"\"";
    }
}
