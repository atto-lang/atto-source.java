package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SqlBindingPlanWitness {
    private static int checks;
    private static void eq(Object a, Object b) {
        checks++;
        if (!java.util.Objects.equals(a, b)) throw new AssertionError(a + " != " + b);
    }
    private static void rejects(Runnable f) {
        checks++;
        try { f.run(); } catch (IllegalArgumentException e) { return; }
        throw new AssertionError("expected binding rejection");
    }
    private static SqlBindingPlanV1.Parameter p(String name, SqlBindingPlanV1.Kind kind, boolean nullable) {
        return new SqlBindingPlanV1.Parameter(name, kind, nullable);
    }
    public static void main(String[] args) throws Exception {
        var k = SqlBindingPlanV1.Kind.values();
        Object[] valid = {Long.MIN_VALUE, "O'Brien ?", true, -1.25d};
        String[] methods = {"setLong", "setString", "setBoolean", "setDouble"};
        int[] sqlTypes = {Types.BIGINT, Types.VARCHAR, Types.BOOLEAN, Types.DOUBLE};
        List<List<?>> calls = new ArrayList<>();
        var stmt = (PreparedStatement) Proxy.newProxyInstance(SqlBindingPlanWitness.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (o,m,a) -> {
                    if (!m.getName().startsWith("set")) throw new AssertionError(m.getName());
                    calls.add(List.of(m.getName(), a[0], a[1])); return null;
                });
        for (int i=0;i<k.length;i++) {
            final var kind=k[i]; final Object value=valid[i];
            var one=List.of(p("x",kind,false));
            var repeated=List.of(p("x",kind,true),p("x",kind,false));
            var map=new LinkedHashMap<String,Object>(); map.put("x",value);
            var plan=SqlBindingPlanV1.of(repeated,map); map.put("x",null);
            eq(plan.size(),2); calls.clear(); plan.bind(stmt);
            eq(calls,List.of(List.of(methods[i],1,value),List.of(methods[i],2,value)));
            rejects(() -> SqlBindingPlanV1.of(repeated,map));
            calls.clear(); SqlBindingPlanV1.of(List.of(p("x",kind,true)),map).bind(stmt);
            eq(calls,List.of(List.of("setNull",1,sqlTypes[i])));
            rejects(() -> SqlBindingPlanV1.of(one,Map.of()));
            rejects(() -> SqlBindingPlanV1.of(one,Map.of("x",value,"extra",value)));
            for (int j=0;j<k.length;j++) if(i!=j){final Object wrong=valid[j]; rejects(() -> SqlBindingPlanV1.of(one,Map.of("x",wrong)));}
            rejects(() -> SqlBindingPlanV1.of(one,Map.of("x",1)));
        }
        for (double d: new double[]{Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY})
            rejects(() -> SqlBindingPlanV1.of(List.of(p("x",k[3],false)),Map.of("x",d)));
        rejects(() -> SqlBindingPlanV1.of(List.of(p("x",k[0],false),p("x",k[1],false)),Map.of("x",1L)));
        rejects(() -> SqlBindingPlanV1.of(java.util.Collections.nCopies(4097,p("x",k[0],false)),Map.of("x",1L)));
        for (int a=0;a<4;a++) for(int b=0;b<4;b++) for(int c=0;c<4;c++) {
            int[] indices={a,b,c}; var positions=new ArrayList<SqlBindingPlanV1.Parameter>();
            var values=new LinkedHashMap<String,Object>(); var expected=new ArrayList<List<?>>();
            for(int i=0;i<3;i++){int n=indices[i]; positions.add(p("p"+n,k[n],false));values.put("p"+n,valid[n]);expected.add(List.of(methods[n],i+1,valid[n]));}
            calls.clear();SqlBindingPlanV1.of(positions,values).bind(stmt);eq(calls,expected);
        }
        calls.clear();SqlBindingPlanV1.of(List.of(),Map.of()).bind(stmt);eq(calls,List.of());
        System.out.println("PASS typed binding plan: "+checks+" checks, 64 ordered parameter histories");
    }
}
