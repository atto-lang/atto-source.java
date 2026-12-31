package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.oreslang.compiler.sql.SqlBindingPlanV1.Kind.*;

public final class SqlPhysicalSchemaWitness {
    private static int checks;
    private static final List<SqlSchemaIdentityV1.Table> SCHEMA=List.of(new SqlSchemaIdentityV1.Table("orders",List.of(
            new SqlSchemaIdentityV1.Column("id",INT,false,false),new SqlSchemaIdentityV1.Column("note",TEXT,true,false),
            new SqlSchemaIdentityV1.Column("active",BOOL,false,false),new SqlSchemaIdentityV1.Column("total",FLOAT,false,false))));
    private static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    private static final class Fixture {
        final boolean badShape, badRollback, badRestore;
        boolean auto=true;
        final List<String> events=new ArrayList<>();
        Fixture(boolean shape,boolean rollback,boolean restore){badShape=shape;badRollback=rollback;badRestore=restore;}
        ResultSet rows(List<Map<String,Object>> values){
            int[] pos={-1};boolean[] wasNull={false};
            return (ResultSet)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ResultSet.class},(o,m,a)->switch(m.getName()){
                case "next" -> ++pos[0]<values.size();
                case "getInt" -> {Object v=values.get(pos[0]).get(String.valueOf(a[0]));wasNull[0]=v==null;yield v==null?0:(Integer)v;}
                case "getString" -> (String)values.get(pos[0]).get(String.valueOf(a[0]));
                case "wasNull" -> wasNull[0];
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
        }
        ResultSet query(String sql){
            if(auto)throw new AssertionError("metadata outside transaction");
            return switch(sql){
                case "PRAGMA read_uncommitted" -> rows(List.of(Map.of("1",0)));
                case "PRAGMA database_list" -> rows(List.of(Map.of("name","main")));
                case "SELECT 1 FROM temp.sqlite_schema LIMIT 1" -> rows(List.of());
                case "PRAGMA main.table_list" -> rows(List.of(Map.of("name","orders","schema","main","type","table","ncol",4,"wr",0,"strict",badShape?0:1)));
                default -> throw new AssertionError(sql);
            };
        }
        Connection connection(){
            var s=(Statement)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Statement.class},(o,m,a)->switch(m.getName()){
                case "executeQuery" -> query((String)a[0]);
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
            var p=(PreparedStatement)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{PreparedStatement.class},(o,m,a)->switch(m.getName()){
                case "setString" -> {if(!Integer.valueOf(1).equals(a[0])||!"orders".equals(a[1]))throw new AssertionError();yield null;}
                case "executeQuery" -> rows(List.of(Map.of("cid",0,"name","id","type","INTEGER","notnull",1,"hidden",0),Map.of("cid",1,"name","note","type","TEXT","notnull",0,"hidden",0),Map.of("cid",2,"name","active","type","INTEGER","notnull",1,"hidden",0),Map.of("cid",3,"name","total","type","REAL","notnull",1,"hidden",0)));
                case "close" -> null;
                default -> throw new AssertionError(m.getName());
            });
            return (Connection)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{Connection.class},(o,m,a)->switch(m.getName()){
                case "getAutoCommit" -> auto;
                case "setAutoCommit" -> {boolean next=(Boolean)a[0];events.add(next?"restore":"begin");if(next&&badRestore)throw new SQLException("restore");auto=next;yield null;}
                case "rollback" -> {events.add("rollback");if(badRollback)throw new SQLException("rollback");yield null;}
                case "createStatement" -> s;
                case "prepareStatement" -> p;
                default -> throw new AssertionError(m.getName());
            });
        }
    }
    public static void main(String[] args) throws Exception {
        int cases=0;
        for(boolean shape:new boolean[]{false,true})for(boolean work:new boolean[]{false,true})
            for(boolean rollback:new boolean[]{false,true})for(boolean restore:new boolean[]{false,true}){
                Fixture f=new Fixture(shape,rollback,restore);
                String failure=shape?"E_SQL_PHYSICAL_SCHEMA":work?"work":rollback?"rollback":restore?"restore":null;
                var expected=new ArrayList<String>();expected.add("begin");if(!shape)expected.add("read");expected.add("rollback");if(!rollback)expected.add("restore");
                try{
                    var result=SqlPhysicalSchemaV1.read(f.connection(),SCHEMA,()->{f.events.add("read");if(f.auto)throw new AssertionError("read outside transaction");if(work)throw new SQLException("work");return List.of(List.of(7L));});
                    eq(failure,null);eq(result,List.of(List.of(7L)));
                }catch(SQLException e){
                    eq(e.getMessage(),failure);
                    if(shape||work){eq(e.getSuppressed().length,rollback||restore?1:0);if(rollback||restore)eq(e.getSuppressed()[0].getMessage(),rollback?"rollback":"restore");}
                }
                eq(f.events,expected);eq(f.auto,!rollback&&!restore);cases++;
            }
        Fixture existing=new Fixture(false,false,false);existing.auto=false;
        try{SqlPhysicalSchemaV1.read(existing.connection(),SCHEMA,()->{throw new AssertionError("read invoked");});throw new AssertionError("admitted existing transaction");}
        catch(SQLException e){eq(e.getMessage(),"E_SQL_PHYSICAL_TRANSACTION");eq(existing.events,List.of());}
        eq(cases,16);
        System.out.println("PASS physical-schema JDBC transaction witness: "+cases+" fault histories, "+checks+" checks");
    }
}
