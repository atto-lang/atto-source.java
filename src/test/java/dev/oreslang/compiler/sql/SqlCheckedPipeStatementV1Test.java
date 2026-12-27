package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static org.junit.jupiter.api.Assertions.*;

final class SqlCheckedPipeStatementV1Test {
    private final SqlQueryCheckerV1 checker = new SqlQueryCheckerV1(List.of(table("items",
        col("id", INT), col("name", TEXT), nullable("note", TEXT))));

    @Test void realSqliteValuesCannotAlterQueryStructure() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var ddl = db.createStatement()) {
            ddl.execute("CREATE TABLE items(id INTEGER NOT NULL,name TEXT NOT NULL,note TEXT)");
            var insert = SqlCheckedStatementV1.checkPipeParts(checker,
                List.of("insert into items(id,name,note) values(", ",", ",", ")"));
            String hostile = "x'); DELETE FROM items; -- ?";
            try (var statement = insert.prepare(db, Arrays.asList(7L, hostile, null))) {
                assertEquals(1, statement.executeUpdate());
            }
            var read = SqlCheckedStatementV1.checkPipeParts(checker,
                List.of("select id,name,note from items where id=", " and name=", ""));
            assertEquals(List.of(Arrays.asList(7L, hostile, null)), read.read(db, List.of(7L, hostile), 2, 100));
            assertEquals(List.of(), read.read(db, List.of(7L, "x' OR 1=1 --"), 2, 100));
            var repeated = SqlCheckedStatementV1.checkPipeParts(checker,
                List.of("select id from items where id=", " or id=", ""));
            assertEquals(List.of(List.of(7L)), repeated.read(db, List.of(8L, 7L), 2, 0));
            assertEquals(List.of(), repeated.read(db, List.of(8L, 9L), 2, 0));
            assertEquals(2, repeated.parameterCount());
            assertThrows(IllegalArgumentException.class, () -> insert.read(db, Arrays.asList(8L, "a", null), 2, 100));
        }
    }

    @Test void validatesAllValuesBeforeAnyDriverInteraction() throws Exception {
        var plan = SqlCheckedStatementV1.checkPipeParts(checker,
            List.of("select id from items where id=", " and name=", ""));
        AtomicInteger prepared = new AtomicInteger();
        var db = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
            (o,m,a) -> { prepared.incrementAndGet(); throw new AssertionError(m.getName()); });
        for (var bad : List.of(List.of(7L), List.of(7L,"a",8L), List.of("7","a"), List.of(7L,9L), Arrays.asList(7L,null), List.of(7L,"x".repeat(1048577))))
            assertThrows(IllegalArgumentException.class, () -> plan.prepare(db,bad));
        assertEquals(0, prepared.get());
    }

    @Test void driverFailureDoesNotBindLaterPositionsAndClosesStatement() throws Exception {
        var plan = SqlCheckedStatementV1.checkPipeParts(checker,
            List.of("select id from items where id=", " and name=", " or id=", ""));
        var events = new ArrayList<String>();
        var stmt = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{PreparedStatement.class},
            (o,m,a) -> {
                events.add(m.getName());
                if (m.getName().equals("setString")) throw new SQLException("injected");
                if (m.getName().equals("setLong") || m.getName().equals("close")) return null;
                throw new AssertionError(m.getName());
            });
        var db = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},
            (o,m,a) -> {
                assertEquals("prepareStatement",m.getName());
                assertEquals("SELECT id FROM items WHERE id = ? AND name = ? OR id = ?",a[0]);
                events.add("prepare");
                return stmt;
            });
        assertThrows(SQLException.class, () -> plan.prepare(db,List.of(7L,"a",9L)));
        assertEquals(List.of("prepare","setLong","setString","close"),events);
    }

    @Test void rejectsNonValueHolesAndSpoofedMarkers() {
        for (var parts : List.of(List.of("select id from ", ""), List.of("select ", " from items"),
            List.of("select id from items where name='", "'"),
            List.of("select id from items where id=", " and id=:manual"),
            List.of("select id from items where name='", "' and id=:atto_pipe_hole_0"),
            List.of("select id from items")))
            assertThrows(RuntimeException.class, () -> SqlCheckedStatementV1.checkPipeParts(checker,parts));
    }
}
