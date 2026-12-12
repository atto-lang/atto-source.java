package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.sql.SqlBindingPlanV1.Kind.*;

public final class SqlSchemaRowWitness {
    private static int checks;
    private static void eq(Object a,Object b) { checks++; if (!java.util.Objects.equals(a,b)) throw new AssertionError(a+" != "+b); }
    private interface Attempt { void run() throws SQLException; }
    private static void rejects(Attempt a) throws SQLException { checks++; try { a.run(); } catch (SQLException | IllegalArgumentException e) { return; } throw new AssertionError("expected rejection"); }
    private static ResultSet row(String[] labels,Object... values) {
        var meta=(ResultSetMetaData)Proxy.newProxyInstance(SqlSchemaRowWitness.class.getClassLoader(),new Class<?>[]{ResultSetMetaData.class},(o,m,a)->switch(m.getName()) {
            case "getColumnCount" -> labels.length;
            case "getColumnLabel" -> labels[(Integer)a[0]-1];
            default -> throw new AssertionError(m.getName());
        });
        return (ResultSet)Proxy.newProxyInstance(SqlSchemaRowWitness.class.getClassLoader(),new Class<?>[]{ResultSet.class},(o,m,a)->switch(m.getName()) {
            case "getMetaData" -> meta;
            case "getObject" -> values[(Integer)a[0]-1];
            default -> throw new AssertionError(m.getName());
        });
    }
    public static void main(String[] args) throws SQLException {
        var a=new SqlSchemaIdentityV1.Column("id",INT,false,false);
        var b=new SqlSchemaIdentityV1.Column("note",TEXT,true,false);
        var t=new SqlSchemaIdentityV1.Table("orders",List.of(a,b));
        var u=new SqlSchemaIdentityV1.Table("users",List.of(a));
        String hash=SqlSchemaIdentityV1.fingerprint(List.of(t,u));
        eq(hash,SqlSchemaIdentityV1.fingerprint(List.of(u,t))); eq(hash.length(),64);
        for(var k:SqlBindingPlanV1.Kind.values()) for(boolean nullable:new boolean[]{false,true}) for(boolean def:new boolean[]{false,true}) {
            var altered=new SqlSchemaIdentityV1.Column("id",k,nullable,def);
            eq(hash.equals(SqlSchemaIdentityV1.fingerprint(List.of(new SqlSchemaIdentityV1.Table("orders",List.of(altered,b)),u))),altered.equals(a));
        }
        eq(hash.equals(SqlSchemaIdentityV1.fingerprint(List.of(new SqlSchemaIdentityV1.Table("orders",List.of(b,a)),u))),false);
        rejects(()->SqlSchemaIdentityV1.fingerprint(List.of(t,t)));
        rejects(()->new SqlSchemaIdentityV1.Table("orders",List.of(a,a)));
        var kinds=SqlBindingPlanV1.Kind.values();
        Object[][] good={{1,Long.MIN_VALUE},{"", "O'Brien"},{0,1L},{0.0,1.25}};
        Object[][] normalized={{1L,Long.MIN_VALUE},{"", "O'Brien"},{false,true},{0.0,1.25}};
        for(int i=0;i<kinds.length;i++) {
            var required=List.of(new SqlRowDecoderV1.Column("x",kinds[i],false));
            var optional=List.of(new SqlRowDecoderV1.Column("x",kinds[i],true));
            for(int j=0;j<2;j++) eq(SqlRowDecoderV1.decode(row(new String[]{"x"},good[i][j]),required),List.of(normalized[i][j]));
            rejects(()->SqlRowDecoderV1.decode(row(new String[]{"x"},(Object)null),required));
            eq(SqlRowDecoderV1.decode(row(new String[]{"x"},(Object)null),optional),Arrays.asList((Object)null));
            rejects(()->SqlRowDecoderV1.decode(row(new String[]{"wrong"},1),required));
            rejects(()->SqlRowDecoderV1.decode(row(new String[]{"x","y"},1,2),required));
            rejects(()->SqlRowDecoderV1.decode(row(new String[]{"x"},new byte[]{1}),required));
        }
        var bool=List.of(new SqlRowDecoderV1.Column("x",BOOL,false));
        for(Object x:List.of(2,-1L,"true",true,1.0)) rejects(()->SqlRowDecoderV1.decode(row(new String[]{"x"},x),bool));
        var floating=List.of(new SqlRowDecoderV1.Column("x",FLOAT,false));
        for(Object x:List.of(Double.NaN,Double.POSITIVE_INFINITY,1L,"1.0")) rejects(()->SqlRowDecoderV1.decode(row(new String[]{"x"},x),floating));
        var mixed=List.of(new SqlRowDecoderV1.Column("id",INT,false),new SqlRowDecoderV1.Column("note",TEXT,true));
        var decoded=SqlRowDecoderV1.decode(row(new String[]{"id","note"},7,null),mixed);
        eq(decoded,Arrays.asList(7L,null));
        try { decoded.set(0,8L); throw new AssertionError("mutable row"); } catch (UnsupportedOperationException e) { checks++; }
        System.out.println("PASS schema/row witness: "+checks+" checks; schema="+hash);
    }
}
