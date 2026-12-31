import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.util.List;

public final class SqlUpdateTargetWitness {
    public static void main(String[] args){
        var checker=new SqlQueryCheckerV1(List.of(table("a",col("id",INT),nullable("name",TEXT))));
        for(String q:List.of("update a set name=:n where id=:id","update a as x set name=:n where x.id=:id","update a x set name=:n where x.id=:id","update a set id=:x where id=:x","update a set id=2,name=null where id=1","delete from a x where x.id=:id","delete from a as x where x.id=1")){
            var checked=checker.check(q);
            if(!checked.mutates() || !checked.columns().isEmpty())throw new AssertionError();
            System.out.println(checked.params().size()+"\t"+checked.sql());
        }
        for(String bad:List.of("update a set a.name=:n where id=1","update a x set x.name=:n where x.id=1","update a as x set a.name=:n where x.id=1","update a set missing=:n where id=1","update a set name=:n,name=:x where id=1","update a set name=:n")){
            try{checker.check(bad);throw new AssertionError(bad);}catch(SqlCheckException expected){}
        }
        System.err.println("7 mutation statements, 6 negative controls");
    }
}
