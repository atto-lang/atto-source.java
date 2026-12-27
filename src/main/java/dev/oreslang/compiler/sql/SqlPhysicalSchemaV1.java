package dev.oreslang.compiler.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Narrow trusted SQLite STRICT table shape profile, not a DDL equivalence proof. */
public final class SqlPhysicalSchemaV1 {
    private SqlPhysicalSchemaV1() { }
    private static SQLException mismatch() { return new SQLException("E_SQL_PHYSICAL_SCHEMA"); }

    static void attest(Connection db, List<SqlSchemaIdentityV1.Table> descriptor) throws SQLException {
        SqlSchemaIdentityV1.fingerprint(descriptor);
        if (db.getAutoCommit()) throw mismatch();
        try (var s = db.createStatement(); var rows = s.executeQuery("PRAGMA read_uncommitted")) {
            if (!rows.next() || rows.getInt(1) != 0 || rows.wasNull() || rows.next()) throw mismatch();
        }
        try (var s = db.createStatement(); var rows = s.executeQuery("PRAGMA database_list")) {
            boolean main = false;
            while (rows.next()) {
                String name = rows.getString("name");
                if ("main".equals(name)) { if (main) throw mismatch(); main = true; }
                else if (!"temp".equals(name)) throw mismatch();
            }
            if (!main) throw mismatch();
        }
        try (var s = db.createStatement(); var rows = s.executeQuery("SELECT 1 FROM temp.sqlite_schema LIMIT 1")) {
            if (rows.next()) throw mismatch();
        }
        Map<String, SqlSchemaIdentityV1.Table> remaining = new HashMap<>();
        for (var t : descriptor) remaining.put(t.name(), t);
        try (var s = db.createStatement(); var rows = s.executeQuery("PRAGMA main.table_list")) {
            int count = 0;
            while (rows.next()) {
                if (++count > 4096) throw mismatch();
                var table = remaining.remove(rows.getString("name"));
                if (table == null) continue;
                if (!"main".equals(rows.getString("schema")) || !"table".equals(rows.getString("type"))
                        || rows.getInt("ncol") != table.columns().size() || rows.getInt("wr") != 0
                        || rows.getInt("strict") != 1) throw mismatch();
            }
        }
        if (!remaining.isEmpty()) throw mismatch();
        try (var stmt = db.prepareStatement("SELECT cid,name,type,\"notnull\",dflt_value,hidden FROM pragma_table_xinfo(?, 'main') ORDER BY cid")) {
            for (var table : descriptor) {
                stmt.setString(1, table.name());
                try (var rows = stmt.executeQuery()) {
                    int i = 0;
                    while (rows.next()) {
                        if (i == table.columns().size()) throw mismatch();
                        var col = table.columns().get(i);
                        String storage = switch (col.kind()) {
                            case INT, BOOL -> "INTEGER";
                            case TEXT -> "TEXT";
                            case FLOAT -> "REAL";
                        };
                        if (rows.getInt("cid") != i || !col.name().equals(rows.getString("name"))
                                || !storage.equals(rows.getString("type"))
                                || rows.getInt("notnull") != (col.nullable() ? 0 : 1)
                                || (rows.getString("dflt_value") != null) != col.hasDefault()
                                || rows.getInt("hidden") != 0) throw mismatch();
                        i++;
                    }
                    if (i != table.columns().size()) throw mismatch();
                }
            }
        }
    }

    @FunctionalInterface interface ReadWork { List<List<Object>> read() throws SQLException; }

    /** Both attestation and read run within the same transaction on an exclusive connection. */
    static List<List<Object>> read(Connection db, List<SqlSchemaIdentityV1.Table> descriptor,
                                   ReadWork work) throws SQLException {
        Objects.requireNonNull(work);
        var frozen = List.copyOf(descriptor);
        SqlSchemaIdentityV1.fingerprint(frozen);
        if (!db.getAutoCommit()) throw new SQLException("E_SQL_PHYSICAL_TRANSACTION");
        db.setAutoCommit(false);
        List<List<Object>> result;
        try {
            attest(db, frozen);
            result = Objects.requireNonNull(work.read());
        } catch (SQLException | RuntimeException | Error failure) {
            try { db.rollback(); } catch (SQLException | RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
                throw failure; // do not enable autocommit after unknown rollback
            }
            try { db.setAutoCommit(true); } catch (SQLException | RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        db.rollback();
        db.setAutoCommit(true);
        return result; // publish only after transaction cleanup succeeds
    }
}
