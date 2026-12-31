package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded refinement of the actual host bridge against a failure-prefix oracle. */
final class SqlPipePrefixRefinementV1Test {
    enum Outcome { OK, NULL, WRONG, THROW, OVERSIZE }
    record Trace(List<String> events, String terminal) {}
    private static final String UNIT = "x".repeat(262145);
    private static final String LARGE = "x".repeat(1048577);
    private long checked, success, denied, driverFailures, early;
    private static Trace oracle(List<Boolean> slots, List<Outcome> values, boolean prepareFails, int bindFailure) {
        var trace = new ArrayList<String>();
        int used = 0;
        for (int i = 0; i < slots.size(); i++) {
            trace.add("eval:"+i);
            var v = values.get(i);
            if (v==Outcome.THROW || v==Outcome.WRONG || (v==Outcome.NULL && !slots.get(i)))
                return new Trace(trace,"denied");
            used += v==Outcome.OVERSIZE ? 4 : v==Outcome.OK ? 1 : 0;
            if (used>3) return new Trace(trace,"denied");
        }
        trace.add("prepare");
        if (prepareFails) return new Trace(trace,"prepare_failed");
        for (int i=0; i<slots.size(); i++) {
            trace.add("bind:"+i);
            if (i==bindFailure) { trace.add("close"); return new Trace(trace,"bind_failed"); }
        }
        trace.add("publish");
        return new Trace(trace,"success");
    }
    private static SqlCheckedPipeStatementV1 plan(List<Boolean> slots) {
        // A comparison predicate does not admit SQL NULL even against a
        // nullable column. Use distinct INSERT columns to exercise the
        // checker-attested nullable parameter contract, never forge a plan.
        var columns = new SqlQueryCheckerV1.Column[slots.size()];
        var names = new ArrayList<String>();
        for (int i=0;i<slots.size();i++) {
            String name = "c"+i;
            names.add(name);
            columns[i]=slots.get(i)?nullable(name,TEXT):col(name,TEXT);
        }
        var checker=new SqlQueryCheckerV1(List.of(table("items",columns)));
        var text=new ArrayList<String>();
        text.add("insert into items("+String.join(",",names)+") values(");
        for(int i=1;i<slots.size();i++)text.add(",");
        text.add(")");
        return SqlCheckedStatementV1.checkPipeParts(checker,text);
    }
    private static Trace actual(SqlCheckedPipeStatementV1 plan, List<Outcome> values, boolean prepareFails, int bindFailure) {
        var events = new ArrayList<String>();
        var suppliers = new ArrayList<Supplier<?>>();
        for (int i=0;i<values.size();i++) {
            final int index=i;
            suppliers.add(() -> { events.add("eval:"+index); return switch(values.get(index)) {
                case OK -> UNIT; case NULL -> null; case WRONG -> 7L;
                case THROW -> throw new IllegalStateException("injected"); case OVERSIZE -> LARGE;
            }; });
        }
        PreparedStatement stmt=(PreparedStatement)Proxy.newProxyInstance(SqlPipePrefixRefinementV1Test.class.getClassLoader(),
            new Class<?>[]{PreparedStatement.class},(o,m,a)->{
                if (m.getName().equals("close")) {events.add("close");return null;}
                int i=(Integer)a[0]-1;
                if (values.get(i)==Outcome.NULL) {
                    assertEquals("setNull",m.getName()); assertEquals(Types.VARCHAR,a[1]);
                } else {
                    assertEquals("setString",m.getName()); assertSame(UNIT,a[1]);
                }
                events.add("bind:"+i);
                if(i==bindFailure)throw new SQLException("bind");
                return null;
            });
        Connection db=(Connection)Proxy.newProxyInstance(SqlPipePrefixRefinementV1Test.class.getClassLoader(),
            new Class<?>[]{Connection.class},(o,m,a)->{
                assertEquals("prepareStatement",m.getName());events.add("prepare");
                if(prepareFails)throw new SQLException("prepare");
                return stmt;
            });
        try { assertSame(stmt,plan.prepareEvaluated(db,suppliers));events.add("publish");return new Trace(events,"success"); }
        catch (SQLException e) {return new Trace(events,e.getMessage()+"_failed");}
        catch (IllegalArgumentException|IllegalStateException e) {return new Trace(events,"denied");}
    }
    private void visitValues(SqlCheckedPipeStatementV1 plan,List<Boolean> slots,List<Outcome> values) {
        if(values.size()<slots.size()){
            for(var v:Outcome.values()){var next=new ArrayList<>(values);next.add(v);visitValues(plan,slots,next);}
            return;
        }
        for(boolean pf:new boolean[]{false,true})for(int bf=0;bf<=slots.size();bf++){
            var expected=oracle(slots,values,pf,bf);
            assertEquals(expected,actual(plan,values,pf,bf),()->slots+" "+values+" "+pf);
            checked++;
            switch(expected.terminal()){
                case "success" -> success++;
                case "denied" -> {denied++;if(expected.events().size()<slots.size())early++;}
                default -> driverFailures++;
            }
        }
    }
    private void visitSlots(List<Boolean> slots){
        if(!slots.isEmpty())visitValues(plan(slots),slots,List.of());
        if(slots.size()<4)for(boolean nullable:new boolean[]{false,true}){
            var next=new ArrayList<>(slots);next.add(nullable);visitSlots(next);
        }
    }
    @Test void productionTracesMatchIndependentAbstractOracle(){
        visitSlots(List.of());
        assertEquals(108640,checked);assertEquals(104,success);assertEquals(107708,denied);
        assertEquals(828,driverFailures);assertEquals(105000,early);
        System.out.printf("SQL_PIPE_PREFIX_PRODUCTION_PASS checked=%d success=%d denied=%d driverFailures=%d early=%d%n",
            checked,success,denied,driverFailures,early);
    }
}
