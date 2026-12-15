package dev.oreslang.compiler.sql;

import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static org.junit.jupiter.api.Assertions.*;

final class SqlCheckedStatementV1Test {
    private final SqlQueryCheckerV1 checker = new SqlQueryCheckerV1(List.of(table("orders",
            col("id", INT), col("name", TEXT), nullable("note", TEXT), col("active", BOOL), col("total", FLOAT))));

    @Test void realSqliteMemoryAndDisk() throws Exception {
        var file = java.nio.file.Files.createTempFile("atto-sql-bind-", ".db");
        try {
            for (String url : List.of("jdbc:sqlite::memory:", "jdbc:sqlite:" + file)) {
                try (var db = DriverManager.getConnection(url); var ddl = db.createStatement()) {
                    ddl.execute("CREATE TABLE orders(id INTEGER PRIMARY KEY,name TEXT NOT NULL,note TEXT,active INTEGER NOT NULL,total REAL NOT NULL)");
                    var insert = SqlCheckedStatementV1.check(checker, "insert into orders(id,name,note,active,total) values(:id,:name,:note,:active,:total)");
                    assertTrue(insert.mutates());
                    var values = new LinkedHashMap<String,Object>();
                    values.put("total", 9.5d); values.put("active", true); values.put("note", null);
                    values.put("name", "O'Brien ?"); values.put("id", 7L);
                    try (var s = insert.prepare(db, values)) { assertEquals(1, s.executeUpdate()); }
                    var select = SqlCheckedStatementV1.check(checker, "select id,name,note,active,total from orders where id = :id or id = :id");
                    assertFalse(select.mutates()); assertEquals(2, select.parameterCount());
                    assertEquals(List.of(new ResultColumn("id",INT,false),new ResultColumn("name",TEXT,false),
                            new ResultColumn("note",TEXT,true),new ResultColumn("active",BOOL,false),new ResultColumn("total",FLOAT,false)), select.columns());
                    try (var s = select.prepare(db, Map.of("id",7L)); var rows = s.executeQuery()) {
                        assertTrue(rows.next()); assertEquals(7L,rows.getLong("id"));
                        assertEquals("O'Brien ?",rows.getString("name")); assertNull(rows.getString("note"));
                        assertTrue(rows.getBoolean("active")); assertEquals(9.5d,rows.getDouble("total")); assertFalse(rows.next());
                    }
                    try (var s = select.prepare(db, Map.of("id",8L)); var rows = s.executeQuery()) { assertFalse(rows.next()); }
                    assertEquals(List.of(java.util.Arrays.asList(7L,"O'Brien ?",null,true,9.5d)),select.read(db,Map.of("id",7L),1,32));
                    assertEquals(List.of(),select.read(db,Map.of("id",8L),1,0));
                    assertThrows(SQLException.class,()->select.read(db,Map.of("id",7L),1,0));
                    assertThrows(IllegalArgumentException.class,()->insert.read(db,values,1,32));
                    var update = SqlCheckedStatementV1.check(checker, "update orders set note = :v where name = :v");
                    var missing = new LinkedHashMap<String,Object>(); missing.put("v",null);
                    assertThrows(IllegalArgumentException.class, () -> update.prepare(db,missing));
                    try (var s = update.prepare(db,Map.of("v","O'Brien ?"))) { assertEquals(1,s.executeUpdate()); }
                }
            }
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    @Test void ownedSessionReadsAndClosesRealSqlite() throws Exception {
        var file = java.nio.file.Files.createTempFile("atto-owned-read-", ".db");
        try {
            for (String url : List.of("jdbc:sqlite::memory:", "jdbc:sqlite:" + file)) {
                try (var db = DriverManager.getConnection(url)) {
                    try (var ddl = db.createStatement()) {
                        ddl.execute("CREATE TABLE orders(id INTEGER PRIMARY KEY,name TEXT,note TEXT,active INTEGER,total REAL)");
                        ddl.execute("INSERT INTO orders VALUES (7,'one',NULL,1,9.5)");
                    }
                    Object owner = new Object();
                    String schema = "a".repeat(64);
                    var query = SqlCheckedStatementV1.check(checker, "select id,note from orders where id = :id");
                    var session = SqlOwnedReadSessionV1.open(owner,1,schema,schema,db);
                    try {
                        assertThrows(IllegalArgumentException.class,()->query.readOwned(session,new Object(),1,schema,Map.of("id",7L),1,0));
                        assertThrows(IllegalArgumentException.class,()->query.readOwned(session,owner,2,schema,Map.of("id",7L),1,0));
                        assertThrows(IllegalArgumentException.class,()->query.readOwned(session,owner,1,"b".repeat(64),Map.of("id",7L),1,0));
                        assertEquals(List.of(java.util.Arrays.asList(7L,null)),query.readOwned(session,owner,1,schema,Map.of("id",7L),1,0));
                    } finally { session.close(owner,1); }
                    assertTrue(db.isClosed());
                    assertThrows(IllegalStateException.class,()->query.readOwned(session,owner,1,schema,Map.of("id",7L),1,0));
                }
            }
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    @Test void validatesBeforePreparingAndClosesOnBindingFailure() throws Exception {
        var query = SqlCheckedStatementV1.check(checker,"select id from orders where id = :id");
        var prepared = new AtomicInteger(); var closed = new AtomicInteger();
        var stmt = (PreparedStatement)Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (o,m,a) -> { if (m.getName().equals("close")) { closed.incrementAndGet(); return null; }
                    if (m.getName().equals("setLong")) throw new SQLException("injected binding failure");
                    throw new AssertionError(m.getName()); });
        var db = (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},
                (o,m,a) -> { if (!m.getName().equals("prepareStatement")) throw new AssertionError(m.getName());
                    assertEquals("SELECT id FROM orders WHERE id = ?",a[0]); prepared.incrementAndGet(); return stmt; });
        assertThrows(IllegalArgumentException.class,() -> query.prepare(db,Map.of("id","7")));
        assertThrows(IllegalArgumentException.class,() -> query.prepare(db,Map.of()));
        assertThrows(IllegalArgumentException.class,() -> query.prepare(db,Map.of("id",7L,"extra",8L)));
        assertEquals(0,prepared.get());
        assertThrows(SQLException.class,() -> query.prepare(db,Map.of("id",7L)));
        assertEquals(1,prepared.get()); assertEquals(1,closed.get());
        assertThrows(SqlCheckException.class,() -> SqlCheckedStatementV1.check(checker,"select missing from orders"));
    }

    @Test void directNamedBindingsEnforceAggregateBudgetBeforeJdbc() throws Exception {
        var query = SqlCheckedStatementV1.check(checker,
                "select id from orders where name = :a or name = :b");
        var prepared = new AtomicInteger();
        var bound = new AtomicInteger();
        var stmt = (PreparedStatement)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (o,m,a) -> {
                    if (m.getName().equals("setString")) { bound.incrementAndGet(); return null; }
                    if (m.getName().equals("close")) return null;
                    throw new AssertionError(m.getName());
                });
        var db = (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Connection.class}, (o,m,a) -> {
                    assertEquals("prepareStatement", m.getName());
                    prepared.incrementAndGet(); return stmt;
                });
        String half = "x".repeat(524288);
        var error = assertThrows(IllegalArgumentException.class,
                () -> query.prepare(db, Map.of("a",half,"b",half+"x")));
        assertEquals("E_SQL_BIND_TEXT_BUDGET",error.getMessage());
        assertEquals(0,prepared.get()); assertEquals(0,bound.get());
        try (var admitted = query.prepare(db, Map.of("a",half,"b",half))) {
            assertSame(stmt,admitted);
        }
        assertEquals(1,prepared.get()); assertEquals(2,bound.get());
    }

    @Test void cleanupPreservesPrimaryForDriverFailuresAndSelfSuppression() throws Exception {
        var query = SqlCheckedStatementV1.check(checker,"select id from orders where id = :id");
        for (Throwable primary : List.of(new SQLException("bind"),new IllegalStateException("bind"),new AssertionError("bind"))) {
            for (Throwable close : List.of(primary,new SQLException("close"),new IllegalStateException("close"),new AssertionError("close"))) {
                var closed = new AtomicInteger();
                var stmt = (PreparedStatement)Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{PreparedStatement.class},(o,m,a) -> {
                            if (m.getName().equals("setLong")) throw primary;
                            if (m.getName().equals("close")) { closed.incrementAndGet(); throw close; }
                            throw new AssertionError(m.getName());
                        });
                var db = (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{Connection.class},(o,m,a) -> {
                            assertEquals("prepareStatement",m.getName()); return stmt;
                        });
                int previous = primary.getSuppressed().length;
                assertSame(primary,assertThrows(primary.getClass(),() -> query.prepare(db,Map.of("id",7L))));
                assertEquals(1,closed.get());
                assertEquals(previous+(primary==close?0:1),primary.getSuppressed().length);
                if(primary!=close)assertSame(close,primary.getSuppressed()[previous]);
            }
        }
    }
}
