import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.util.List;

public final class SqlJoinCheckerWitness {
    private static final SqlQueryCheckerV1 CHECKER = new SqlQueryCheckerV1(List.of(
            table("a", col("id",INT),nullable("v",INT)),table("b",col("id",INT),nullable("v",INT)),table("c",col("id",INT))));
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static String join(String kind, String table, String on) {
        return " "+kind+" JOIN "+table+(kind.equals("CROSS")?"":" ON "+on);
    }
    private static boolean left(String k) { return k.startsWith("RIGHT") || k.startsWith("FULL"); }
    private static boolean right(String k) { return k.startsWith("LEFT") || k.startsWith("FULL"); }
    public static void main(String[] args) {
        var kinds=List.of("INNER","LEFT","RIGHT","FULL","CROSS","LEFT OUTER","RIGHT OUTER","FULL OUTER");
        int cases=0;
        for(String first:kinds) for(String second:kinds) {
            String sql="SELECT a.id AS aid,b.id AS bid,c.id AS cid,b.v FROM a"+join(first,"b","a.id=b.id")+join(second,"c","b.id=c.id");
            var q=CHECKER.check(sql);
            var want=List.of(left(first)||left(second),right(first)||left(second),right(second),true);
            require(q.columns().stream().map(ResultColumn::nullable).toList().equals(want));
            require(q.params().isEmpty()&&!q.mutates());
            System.out.println(q.sql()+"\t"+String.join("",want.stream().map(x->x?"1":"0").toList()));
            cases++;
        }
        require(cases==64);
        require(CHECKER.check("select x.id as xid,y.id as yid from a x left join a y on x.id=y.id").columns().stream().map(ResultColumn::nullable).toList().equals(List.of(false,true)));
        require(!CHECKER.check("select id from a").columns().getFirst().nullable());
        require(CHECKER.check("select b.id from a left join b on a.id=b.id where b.id is not null or a.id is not null").columns().getFirst().nullable());
        var q=CHECKER.check("select a.id from a where a.id=:x or a.id=:x");
        require(q.params().equals(List.of(new Param("x",INT,false),new Param("x",INT,false))));
        require(CHECKER.check("update a set v=:x where id=:id").mutates());
        for(String bad:List.of("select id from a left join b on a.id=b.id","select a.id from a left join b","select a.id from a cross join b on a.id=b.id","select a.id from a left join b using (id)","select a.id from a natural join b on a.id=b.id","select natural.id from a natural join b on natural.id=b.id","select a.id from a left join a on a.id=a.id","select a.id from a full join b on a.id=b.id left join c on missing.id=c.id")) {
            try { CHECKER.check(bad); throw new AssertionError("accepted unsupported: "+bad); } catch(SqlCheckException expected) { }
        }
        StringBuilder many=new StringBuilder("select a.id from a");
        for(int i=0;i<32;i++) many.append(" cross join b b").append(i);
        CHECKER.check(many.toString()); many.append(" cross join b overflow_alias");
        try { CHECKER.check(many.toString()); throw new AssertionError("join budget"); } catch(SqlCheckException expected) { }
        System.err.println("64 chained join shapes, 5 metadata controls, 8 negatives, 32/33 boundary");
    }
}
