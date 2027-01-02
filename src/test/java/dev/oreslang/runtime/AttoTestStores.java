package dev.oreslang.runtime;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

import org.postgresql.ds.PGSimpleDataSource;

/**
 * The store of a test: a SQLite file, or "postgres:SCHEMA" in the database that the system property
 * {@code atto.postgres} names, such as {@code jdbc:postgresql://localhost/test?user=test}.
 */
final class AttoTestStores {
    static final String DATABASE = "atto.postgres";

    private AttoTestStores() { }

    /** The schema for a folder that a test has for itself. */
    static String schema(Path folder) {
        return "postgres:atto_" + Integer.toHexString(folder.toAbsolutePath().toString().hashCode()) + "_" + folder.getFileName().toString().replaceAll("\\W", "");
    }

    static PGSimpleDataSource database(String where) throws SQLException {
        var source = new PGSimpleDataSource();
        source.setUrl(System.getProperty(DATABASE));
        String schema = where.substring("postgres:".length());
        try (Connection db = source.getConnection(); var sql = db.createStatement()) {
            if (!sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname='" + schema + "'").next()) sql.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
        }
        source.setCurrentSchema(schema);
        return source;
    }

    static SharedDurableActorStore open(String where) throws SQLException {
        return where.startsWith("postgres:") ? new AttoPostgresActorStoreV1(database(where)) : SqliteDurableActorStore.open(Path.of(where));
    }

    static void close(SharedDurableActorStore store) throws Exception {
        if (store instanceof AutoCloseable open) open.close();
    }
}
