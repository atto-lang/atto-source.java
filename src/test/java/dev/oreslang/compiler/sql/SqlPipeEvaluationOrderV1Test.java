package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static org.junit.jupiter.api.Assertions.*;

final class SqlPipeEvaluationOrderV1Test {
    private final SqlQueryCheckerV1 checker = new SqlQueryCheckerV1(List.of(table("items",
        col("id", INT), col("name", TEXT), nullable("note", TEXT))));
    private SqlCheckedPipeStatementV1 plan() {
        return SqlCheckedStatementV1.checkPipeParts(checker,
            List.of("select id from items where id=", " and name=", " or id=", ""));
    }
    @Test void exactlyOnceInOrderThenPrepareAndBind() throws Exception {
        var events = new ArrayList<String>();
        var stmt = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PreparedStatement.class},
            (o,m,a) -> { events.add(m.getName() + ":" + a[0] + ":" + a[1]); return null; });
        var db = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
            (o,m,a) -> { assertEquals("prepareStatement",m.getName()); events.add("prepare"); return stmt; });
        Supplier<Long> repeated = () -> { events.add("int"); return 7L; };
        assertSame(stmt, plan().prepareEvaluated(db,List.<Supplier<?>>of(repeated,() -> { events.add("text"); return "x' --"; },repeated)));
        assertEquals(List.of("int","text","int","prepare","setLong:1:7","setString:2:x' --","setLong:3:7"),events);
    }
    @Test void everyFailurePrefixStopsBeforeDriverAndLaterEffects() {
        for (int fail = 0; fail < 3; fail++) {
            final int failure = fail;
            for (boolean thrown : new boolean[]{false,true}) {
                var events = new ArrayList<Integer>();
                var callbacks = new ArrayList<Supplier<?>>();
                for (int i = 0; i < 3; i++) {
                    final int at = i;
                    callbacks.add(() -> { events.add(at); if (at == failure) {
                        if (thrown) throw new IllegalStateException("injected");
                        return Boolean.TRUE;
                    } return at == 1 ? "valid" : 7L; });
                }
                var db = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (o,m,a) -> { throw new AssertionError("driver reached before full admission"); });
                assertThrows(RuntimeException.class,() -> plan().prepareEvaluated(db,callbacks));
                assertEquals(java.util.stream.IntStream.rangeClosed(0,fail).boxed().toList(),events);
            }
        }
    }
    @Test void rosterSnapshottedBeforeEffectsAndNullsPreserved() {
        var p = SqlCheckedStatementV1.checkPipeParts(checker,
            List.of("insert into items(id,name,note) values(", ",", ",", ")"));
        var callbacks = new ArrayList<Supplier<?>>();
        callbacks.add(() -> { callbacks.set(1,() -> { throw new AssertionError("roster mutation"); }); return 7L; });
        callbacks.add(() -> "a"); callbacks.add(() -> null);
        var evaluated = p.evaluateHoles(callbacks);
        assertEquals(Arrays.asList(7L,"a",null),evaluated);
        assertThrows(UnsupportedOperationException.class, () -> evaluated.set(0,8L));
        assertThrows(IllegalArgumentException.class, () -> p.evaluateHoles(List.of(() -> { throw new AssertionError("wrong arity"); })));
        assertThrows(NullPointerException.class, () -> p.evaluateHoles(Arrays.asList(() -> { throw new AssertionError("invalid roster"); },null,() -> null)));
    }
    @Test void cumulativeBudgetStopsBeforeLaterEffects() {
        var p = SqlCheckedStatementV1.checkPipeParts(checker,
            List.of("select id from items where name=", " or name=", " or id=", ""));
        assertThrows(IllegalArgumentException.class, () -> p.evaluateHoles(List.of(
            () -> "a".repeat(600000), () -> "b".repeat(600000), () -> { throw new AssertionError("budget failure must stop"); })));
    }
}
