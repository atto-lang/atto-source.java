package dev.oreslang.compiler.sql;

import java.util.List;
import org.junit.jupiter.api.Test;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static org.junit.jupiter.api.Assertions.*;

final class SqlOuterJoinV1Test {
    private final SqlQueryCheckerV1 checker = new SqlQueryCheckerV1(List.of(
            table("a", col("id", INT), nullable("v", INT)),
            table("b", col("id", INT), nullable("v", INT)),
            table("c", col("id", INT))));

    private List<Boolean> flags(String sql) {
        return checker.check(sql).columns().stream().map(ResultColumn::nullable).toList();
    }

    @Test void allJoinKinds() {
        for (String kind : List.of("INNER", "LEFT", "RIGHT", "FULL", "LEFT OUTER", "RIGHT OUTER", "FULL OUTER", "CROSS")) {
            boolean left = kind.startsWith("RIGHT") || kind.startsWith("FULL");
            boolean right = kind.startsWith("LEFT") || kind.startsWith("FULL");
            String sql = "select a.id as aid, b.id as bid, b.v from a " + kind + " join b"
                    + (kind.equals("CROSS") ? "" : " on a.id = b.id");
            assertEquals(List.of(left, right, true), flags(sql), kind);
        }
    }

    @Test void chainedAndSelfJoinsPreservePresence() {
        assertEquals(List.of(false, true, true), flags(
                "select a.id as aid, b.id as bid, c.id as cid from a left join b on a.id = b.id left join c on b.id = c.id"));
        assertEquals(List.of(true, true, false), flags(
                "select a.id as aid, b.id as bid, c.id as cid from a left join b on a.id = b.id right join c on b.id = c.id"));
        assertEquals(List.of(false, true), flags(
                "select x.id as xid, y.id as yid from a x left join a y on x.id = y.id"));
        assertEquals(List.of(false, true), flags("select id, v from a"));
    }

    @Test void whereRemainsConservative() {
        assertEquals(List.of(true, true), flags(
                "select b.id, b.v from a left join b on a.id = b.id where b.id is not null"));
        assertEquals(List.of(true), flags(
                "select b.id from a left join b on a.id = b.id where b.id is not null or a.id is not null"));
    }

    @Test void failClosed() {
        for (String sql : List.of(
                "select id from a left join b on a.id=b.id",
                "select a.id from a left join b",
                "select a.id from a full join b on a.id=b.id left join c on missing.id=c.id",
                "select a.id from a left join b on a.id=b.id and a.id=b.id",
                "select a.id from a cross join b on a.id=b.id",
                "select a.id from a left join b using (id)",
                "select a.id from a left join a on a.id=a.id"))
            assertThrows(SqlCheckException.class, () -> checker.check(sql), sql);
        StringBuilder many = new StringBuilder("select a.id from a");
        for (int i = 0; i < 33; i++) many.append(" cross join b b").append(i);
        assertThrows(SqlCheckException.class, () -> checker.check(many.toString()));
    }
}
