package dev.oreslang.compiler.sql;

import dev.oreslang.parser.SqlSourceInspectionV1;
import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class SqlSourceInspectionV1Test {
    private static final String SCHEMA = """
            define table orders as
                pub val int id;
                pub val String? note;
                pub val bool active;
                pub val float total;
            end
            """;

    @Test void sourceSchemaAndQueryInference() {
        var result = SqlSourceInspectionV1.inspect(SCHEMA + "sql\"select id,note from orders where id = :id\";");
        assertEquals("SELECT id, note FROM orders WHERE id = ?",result.query().sql());
        assertEquals(List.of(new SqlQueryCheckerV1.Param("id",SqlQueryCheckerV1.SqlType.INT,false)),result.query().params());
        assertEquals(List.of(new SqlQueryCheckerV1.ResultColumn("id",SqlQueryCheckerV1.SqlType.INT,false),
                new SqlQueryCheckerV1.ResultColumn("note",SqlQueryCheckerV1.SqlType.TEXT,true)),result.query().columns());
        assertFalse(result.query().mutates());
        assertEquals(result.schemaIdentity(),SqlSourceInspectionV1.inspect(SCHEMA + "sql\"delete from orders where id = :id\"").schemaIdentity());
        assertNotEquals(result.schemaIdentity(),SqlSourceInspectionV1.inspect(SCHEMA.replace("String?","String") + "sql\"select id from orders\"").schemaIdentity());
    }

    @Test void unsupportedSourceFailsClosed() {
        for (String source : List.of(SCHEMA + "sql \"select id from orders\"",
                SCHEMA + "sql'select id from orders'",
                SCHEMA + "sql\"select id from orders\"; sql\"select id from orders\"",
                SCHEMA + "sql\"select id from orders\"; let a = 1;",
                SCHEMA.replace("pub val int id;","pub val int id = 1;") + "sql\"select id from orders\"",
                SCHEMA.replace("String? note","int id") + "sql\"select id from orders\"",
                "sql\"select id from orders\"",
                SCHEMA + "sql\"select id from orders \\x\""))
            assertThrows(IllegalArgumentException.class, () -> SqlSourceInspectionV1.inspect(source),source);
        assertThrows(SqlQueryCheckerV1.SqlCheckException.class,() -> SqlSourceInspectionV1.inspect(SCHEMA + "sql\"select missing from orders\""));
    }

    @Test void configuredSpellingPreservesCheckedMetadata() {
        String legacy = "sql\"select id,note from orders where id = :id\"";
        var expected = SqlSourceInspectionV1.inspect(SCHEMA + legacy);
        for (String configured : List.of(
                "sql<>\"select id,note from orders where id = :id\"",
                "sql<Postgres>'select id,note from orders where id = :id'",
                "sql<trim=false>|'select id,note from orders where id = :id'|",
                "sql<>@|select id,note from orders where id = :id|",
                "sql<>@@SQL|select id,note from orders where id = :idSQL|",
                "sql<Postgres, trim=true>||'\r\n select id,note from orders where id = :id \r\n'||;",
                "sql<Postgres, trim=true>|` select id,note from orders where id = :id `|"))
            assertEquals(expected, SqlSourceInspectionV1.inspect(SCHEMA + configured), configured);
        var literal = SqlSourceInspectionV1.inspect(SCHEMA
                + "sql<>|'select id from orders where note = 'It''s \"ok\"' '|");
        assertTrue(literal.query().params().isEmpty());
        assertTrue(literal.query().sql().contains("It''s \"ok\""));
    }

    @Test void configuredSyntaxRejectsUnsupportedOrTrailingSource() {
        for (String bad : List.of(
                "sql<Mysql>\"select id from orders\"",
                "sql<trim=dynamic>\"select id from orders\"",
                "sql<Postgres,trim=true,trim=false>\"select id from orders\"",
                "sql<interpolate=true>\"select id from orders\"",
                "sql<>@|select id from orders where id = ${x}|",
                "sql<>@@SQL|select id from ordersSQL|; let x = 1;",
                "sql<>||'select id from orders'|",
                "sql<>\"select id from orders\"; sql<>\"select id from orders\"",
                "sql<>|'select id from orders'|; let x = 1;",
                "sql<>|'select id from orders'|;;",
                "sql<>|'select id from orders" + (char)0 + "'|",
                "sql<>|'select id from orders" + (char)0x202E + "'|"))
            assertThrows(IllegalArgumentException.class, () -> SqlSourceInspectionV1.inspect(SCHEMA + bad), bad);
        assertThrows(SqlQueryCheckerV1.SqlCheckException.class,
                () -> SqlSourceInspectionV1.inspect(SCHEMA + "sql<Postgres>|'select missing from orders'|"));
        assertThrows(SqlQueryCheckerV1.SqlCheckException.class,
                () -> SqlSourceInspectionV1.inspect(SCHEMA + "sql<>|'select id from orders; delete from orders'|"));
    }

    @Test void realSqliteDecoder() throws Exception {
        var checked=SqlSourceInspectionV1.inspect(SCHEMA + "sql\"select id,note,active,total from orders where id = :id\"");
        var columns=checked.query().columns().stream().map(c->new SqlRowDecoderV1.Column(c.name(),SqlBindingPlanV1.Kind.valueOf(c.type().name()),c.nullable())).toList();
        try(var db=DriverManager.getConnection("jdbc:sqlite::memory:");var ddl=db.createStatement()){
            ddl.execute("CREATE TABLE orders(id INTEGER,note TEXT,active INTEGER,total REAL)");
            ddl.execute("INSERT INTO orders VALUES (7,NULL,1,9.5)");
            try(var s=db.prepareStatement(checked.query().sql())){
                SqlBindingPlanV1.of(checked.query().params().stream().map(p->new SqlBindingPlanV1.Parameter(p.name(),SqlBindingPlanV1.Kind.valueOf(p.type().name()),p.nullable())).toList(),Map.of("id",7L)).bind(s);
                try(var row=s.executeQuery()){
                    assertTrue(row.next());assertEquals(Arrays.asList(7L,null,true,9.5d),SqlRowDecoderV1.decode(row,columns));assertFalse(row.next());
                }
            }
            ddl.execute("UPDATE orders SET active=2");
            try(var row=ddl.executeQuery("SELECT id,note,active,total FROM orders")){
                assertTrue(row.next());assertThrows(java.sql.SQLException.class,()->SqlRowDecoderV1.decode(row,columns));
            }
        }
    }
}
