package dev.oreslang.compiler.sql;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Deterministic identity of the logical v1 schema, not a database attestation. */
public final class SqlSchemaIdentityV1 {
    public record Column(String name, SqlBindingPlanV1.Kind kind, boolean nullable, boolean hasDefault) {
        public Column { identifier(name); Objects.requireNonNull(kind); }
    }
    public record Table(String name, List<Column> columns) {
        public Table {
            identifier(name);
            columns = List.copyOf(columns);
            if (columns.isEmpty() || columns.size() > 256) throw new IllegalArgumentException("E_SQL_SCHEMA_BUDGET");
            var names = new HashSet<String>();
            for (var column : columns) if (!names.add(column.name())) throw new IllegalArgumentException("E_SQL_SCHEMA_DUPLICATE");
        }
    }
    private SqlSchemaIdentityV1() { }
    private static void identifier(String s) {
        if (s == null || !s.matches("[a-z_][a-z0-9_]{0,127}")) throw new IllegalArgumentException("E_SQL_SCHEMA_NAME");
    }
    /** Table declaration order is irrelevant; column order is significant for SELECT *. */
    public static String fingerprint(List<Table> tables) {
        var ordered = List.copyOf(tables).stream().sorted(java.util.Comparator.comparing(Table::name)).toList();
        if (ordered.isEmpty() || ordered.size() > 128) throw new IllegalArgumentException("E_SQL_SCHEMA_BUDGET");
        var out = new ByteArrayOutputStream();
        field(out, "atto.sql.logical-schema.v1");
        field(out, Integer.toString(ordered.size()));
        var names = new HashSet<String>();
        for (var t : ordered) {
            if (!names.add(t.name())) throw new IllegalArgumentException("E_SQL_SCHEMA_DUPLICATE");
            field(out, t.name()); field(out, Integer.toString(t.columns().size()));
            for (var c : t.columns()) {
                field(out, c.name()); field(out, c.kind().name());
                field(out, c.nullable() ? "1" : "0"); field(out, c.hasDefault() ? "1" : "0");
            }
        }
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray())); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    // ASCII decimal byte length, colon, UTF-8 bytes; no delimiter ambiguity.
    private static void field(ByteArrayOutputStream out, String value) {
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        out.writeBytes((b.length + ":").getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(b);
    }
}
