import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.util.List;

public final class SqlPortableLiteralWitness {
    static final SqlQueryCheckerV1 CHECKER=new SqlQueryCheckerV1(List.of(table("a",col("id",INT),col("score",FLOAT),nullable("name",TEXT))));
    static void require(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        for(String sql:List.of("select id from a where id=0","select id from a where id=9223372036854775807","select id from a limit 9223372036854775807","select score from a where score=1.25","select score from a where score=1.","select name from a where name='é😀'","select id as label_2 from a where id=:x2")) {
            System.out.println(CHECKER.check(sql).sql());
        }
        for(String bad:List.of("select id from a where id=9223372036854775808","select id from a limit 9223372036854775808","select score from a where score="+"9".repeat(309)+".0","select id from a where id=١","select id from a where id=1٢","select id as K from a","select id as café from a","select id from a where id=:é","select name from a where name='\ud800'","select name from a where name='\udc00'")){
            try{CHECKER.check(bad);throw new AssertionError("accepted invalid portable literal");}catch(SqlCheckException expected){}
        }
        require(CHECKER.check("select id from a where id=:x or id=:x").params().size()==2);
        System.err.println("7 valid portable statements, 10 rejected range/Unicode controls, repeated parameter control");
    }
}
