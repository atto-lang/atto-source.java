package dev.oreslang.compiler.sql;

import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import static dev.oreslang.compiler.sql.SqlBindingPlanV1.Kind.*;

public final class SqlMaterializedReadWitness {
    private static int checks;
    private static void eq(Object a,Object b){checks++;if(!java.util.Objects.equals(a,b))throw new AssertionError(a+" != "+b);}
    private interface Attempt { void run() throws SQLException; }
    private static void reject(Attempt a,String code) throws SQLException {
        checks++;try{a.run();}catch(SQLException|IllegalArgumentException e){if(!e.getMessage().contains(code))throw new AssertionError(e);return;}throw new AssertionError("expected "+code);
    }
    private static final List<SqlRowDecoderV1.Column> SHAPE=List.of(new SqlRowDecoderV1.Column("id",INT,false),new SqlRowDecoderV1.Column("note",TEXT,true));
    private static final class Fixture {
        int prepares,statementCloses,resultCloses,pos=-1;
        final Object[][] rows; final boolean failClose;
        Fixture(Object[][] rows,boolean failClose){this.rows=rows;this.failClose=failClose;}
        PreparedStatement prepare(){
            prepares++;
            var metadata=(ResultSetMetaData)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ResultSetMetaData.class},(o,m,a)->switch(m.getName()){
                case "getColumnCount" -> 2;
                case "getColumnLabel" -> (Integer)a[0]==1?"id":"note";
                default -> throw new AssertionError(m.getName());
            });
            var result=(ResultSet)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{ResultSet.class},(o,m,a)->switch(m.getName()){
                case "next" -> ++pos<rows.length;
                case "getMetaData" -> metadata;
                case "getObject" -> rows[pos][(Integer)a[0]-1];
                case "close" -> {resultCloses++;if(failClose)throw new SQLException("injected close");yield null;}
                default -> throw new AssertionError(m.getName());
            });
            return (PreparedStatement)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{PreparedStatement.class},(o,m,a)->switch(m.getName()){
                case "executeQuery" -> result;
                case "close" -> {statementCloses++;yield null;}
                default -> throw new AssertionError(m.getName());
            });
        }
        void closed(){eq(prepares,1);eq(resultCloses,1);eq(statementCloses,1);}
    }
    public static void main(String[] args) throws SQLException {
        int histories=0;
        for(int n=0;n<=4;n++)for(int rowLimit=1;rowLimit<=4;rowLimit++)for(int textLimit=0;textLimit<=8;textLimit++){
            Object[][] rows=new Object[n][2];for(int i=0;i<n;i++){rows[i][0]=i;rows[i][1]=i%2==0?"ab":null;}
            Fixture f=new Fixture(rows,false);
            int text=0;String failure=null;
            for(int i=0;i<n;i++){if(i==rowLimit){failure="E_SQL_ROW_BUDGET";break;}if(i%2==0)text+=2;if(text>textLimit){failure="E_SQL_TEXT_BUDGET";break;}}
            final int rl=rowLimit,tl=textLimit;
            if(failure!=null)reject(()->SqlMaterializedReadV1.read(f::prepare,SHAPE,rl,tl),failure);
            else {
                var out=SqlMaterializedReadV1.read(f::prepare,SHAPE,rowLimit,textLimit);eq(out.size(),n);
                for(int i=0;i<n;i++)eq(out.get(i),Arrays.asList((long)i,rows[i][1]));
            }
            f.closed();histories++;
        }
        var bad=new Fixture(new Object[][]{{1,"ok"},{"wrong",null}},false);
        reject(()->SqlMaterializedReadV1.read(bad::prepare,SHAPE,2,8),"E_SQL_ROW_TYPE");bad.closed();
        var empty=new Fixture(new Object[0][2],false);
        reject(()->SqlMaterializedReadV1.read(empty::prepare,List.of(SHAPE.get(0)),1,0),"E_SQL_ROW_SHAPE");empty.closed();
        var invalid=new Fixture(new Object[0][2],false);
        reject(()->SqlMaterializedReadV1.read(invalid::prepare,SHAPE,0,0),"E_SQL_READ_BUDGET");eq(invalid.prepares,0);
        var close=new Fixture(new Object[][]{{1,null}},true);
        reject(()->SqlMaterializedReadV1.read(close::prepare,SHAPE,1,0),"injected close");close.closed();
        var good=new Fixture(new Object[][]{{1,null}},false);var out=SqlMaterializedReadV1.read(good::prepare,SHAPE,1,0);
        try{out.clear();throw new AssertionError("mutable rows");}catch(UnsupportedOperationException e){checks++;}
        try{out.get(0).clear();throw new AssertionError("mutable row");}catch(UnsupportedOperationException e){checks++;}
        eq(histories,180);
        System.out.println("PASS materialized read: "+histories+" budget histories, "+checks+" checks");
    }
}
