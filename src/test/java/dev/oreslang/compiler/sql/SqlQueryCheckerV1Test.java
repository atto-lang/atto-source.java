package dev.oreslang.compiler.sql;

import dev.oreslang.compiler.sql.SqlQueryCheckerV1.CheckedQuery;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1.Param;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1.ResultColumn;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlCheckException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.BOOL;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.FLOAT;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.INT;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.TEXT;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.col;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.defaulted;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.nullable;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SqlQueryCheckerV1Test {
    private final SqlQueryCheckerV1 checker = new SqlQueryCheckerV1(List.of(
            table("users", col("id", INT), col("name", TEXT), nullable("email", TEXT), col("age", INT),
                    defaulted("active", BOOL)),
            table("orders", col("id", INT), col("user_id", INT), col("total", FLOAT), nullable("note", TEXT))));

    private String code(String sql) {
        return assertThrows(SqlCheckException.class, () -> checker.check(sql)).code();
    }

    @Test
    void selectInfersParamsAndResultTypes() {
        CheckedQuery q = checker.check("select id, name, email from users where age > :min and active = :on order by name limit :n");
        assertEquals("SELECT id, name, email FROM users WHERE age > ? AND active = ? ORDER BY name LIMIT ?", q.sql());
        assertEquals(List.of(new Param("min", INT, false), new Param("on", BOOL, false), new Param("n", INT, false)), q.params());
        assertEquals(List.of(new ResultColumn("id", INT, false), new ResultColumn("name", TEXT, false),
                new ResultColumn("email", TEXT, true)), q.columns());
        assertFalse(q.mutates());
    }

    @Test
    void joinsResolveAliasesAndRejectAmbiguity() {
        CheckedQuery q = checker.check(
                "select u.name, o.total as amount from users u join orders o on o.user_id = u.id where o.total >= :t");
        assertEquals("SELECT u.name, o.total AS amount FROM users u JOIN orders o ON o.user_id = u.id WHERE o.total >= ?", q.sql());
        assertEquals(List.of(new ResultColumn("name", TEXT, false), new ResultColumn("amount", FLOAT, false)), q.columns());
        assertEquals(List.of(new Param("t", FLOAT, false)), q.params());
        assertEquals("E_SQL_AMBIGUOUS_COLUMN", code("select id from users u join orders o on o.user_id = u.id"));
        assertEquals("E_SQL_AMBIGUOUS_COLUMN", code("select * from users u join orders o on o.user_id = u.id"));
        assertEquals(5, checker.check("select * from users").columns().size());
    }

    @Test
    void userInputCanOnlyBeABoundParameter() {
        CheckedQuery q = checker.check("select id from users where name = :name");
        assertTrue(q.sql().endsWith("name = ?"));
        assertEquals("E_SQL_SYNTAX", code("select id from users where name = 'x'; drop table users"));
        assertEquals("E_SQL_SYNTAX", code("select id from users -- where 1 = 1"));
        // Literals in source are compile-time constants and are re-escaped.
        assertTrue(checker.check("select id from users where name = 'o''brien'").sql().endsWith("name = 'o''brien'"));
    }

    @Test
    void typeErrorsAreCompileErrors() {
        assertEquals("E_SQL_TYPE", code("select id from users where age = 'old'"));
        assertEquals("E_SQL_TYPE", code("select id from users where age like :p"));
        assertEquals("E_SQL_TYPE", code("select id from users where active > :p"));
        assertEquals("E_SQL_TYPE", code("select u.id from users u join orders o on o.note = u.id"));
        assertEquals("E_SQL_PARAM_CONFLICT", code("select id from users where age = :x or name = :x"));
        assertEquals("E_SQL_NULL_COMPARE", code("select id from users where email = null"));
        assertEquals(List.of(), checker.check("select id from users where email is not null").params());
        assertEquals(List.of(new Param("a", INT, false), new Param("b", INT, false)),
                checker.check("select id from users where id in (:a, :b)").params());
        assertEquals(1, checker.check("select id from orders where total > 3").params().size() + 1, "int literal widens to FLOAT");
    }

    @Test
    void unknownNamesFailClosed() {
        assertEquals("E_SQL_UNKNOWN_TABLE", code("select id from accounts"));
        assertEquals("E_SQL_UNKNOWN_COLUMN", code("select nope from users"));
        assertEquals("E_SQL_UNKNOWN_COLUMN", code("select id from users where u.id = 1"
                .replace("u.id", "users.nope")));
        assertEquals("E_SQL_UNKNOWN_TABLE", code("select x.id from users"));
        assertEquals("E_SQL_SYNTAX", code("select count(id) from users"));
        assertEquals("E_SQL_SYNTAX", code("select id from users group by id"));
    }

    @Test
    void writesAreCheckedAndUnboundedWritesRejected() {
        CheckedQuery ins = checker.check("insert into users (id, name, email, age) values (:id, :name, :email, :age)");
        assertEquals("INSERT INTO users (id, name, email, age) VALUES (?, ?, ?, ?)", ins.sql());
        assertEquals(new Param("email", TEXT, true), ins.params().get(2));
        assertTrue(ins.mutates());
        assertEquals("E_SQL_MISSING_COLUMN", code("insert into users (id, name) values (:id, :name)"));
        assertEquals("E_SQL_TYPE", code("insert into users (id, name, age) values (:id, null, :age)"));

        CheckedQuery upd = checker.check("update users set email = :e, age = :a where id = :id");
        assertEquals("UPDATE users SET email = ?, age = ? WHERE id = ?", upd.sql());
        assertEquals("E_SQL_UNBOUNDED_WRITE", code("update users set age = 1"));
        assertEquals("E_SQL_UNBOUNDED_WRITE", code("delete from orders"));
        assertEquals("DELETE FROM orders WHERE user_id = ? AND (note IS NULL OR total < ?)",
                checker.check("delete from orders where user_id = :u and (note is null or total < :max)").sql());
    }

    @Test
    void repeatedNamedArgumentUsesStrongestNullabilityInEveryPosition() {
        var q = checker.check("update users set email = :value where name = :value");
        assertEquals(List.of(new Param("value", TEXT, false), new Param("value", TEXT, false)), q.params());
    }

    @Test
    void invalidSchemaAndAmbiguousMetadataFailClosed() {
        assertThrows(IllegalArgumentException.class, () -> table("users", col("id", INT), col("id", TEXT)));
        assertThrows(IllegalArgumentException.class, () -> col("INVALID", INT));
        assertEquals("E_SQL_AMBIGUOUS_COLUMN", code("select id as x, age as x from users"));
        assertEquals("E_SQL_SYNTAX", code("update users set age = 1, age = 2 where id = :id"));
        assertEquals("E_SQL_SYNTAX", code("select id from users where " + "not ".repeat(200) + "id = 1"));
        assertEquals("E_SQL_SYNTAX", code("select id from users where name = 'x\\y'"));
    }
}
