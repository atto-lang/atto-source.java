import dev.oreslang.compiler.sql.SqlPostgresPrepareV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.util.List;

public final class SqlPostgresPrepareWitness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static final List<Table> SCHEMA=List.of(table("a",col("id",INT),nullable("name",TEXT),col("active",BOOL),nullable("score",FLOAT)));
    public static void main(String[] args){
        var update=SqlPostgresPrepareV1.render(SCHEMA,"update a set name=:n, active=:b, score=:f where id=:i");
        require(update.prepareSql().equals("PREPARE atto_verify (TEXT, BOOLEAN, DOUBLE PRECISION, BIGINT) AS UPDATE a SET name = $1, active = $2, score = $3 WHERE id = $4;\n"));
        require(update.query().mutates() && update.deallocateSql().equals("DEALLOCATE atto_verify;\n"));
        var repeat=SqlPostgresPrepareV1.render(SCHEMA,"select id from a where id=:x or id=:x");
        require(repeat.prepareSql().equals("PREPARE atto_verify (BIGINT, BIGINT) AS SELECT id FROM a WHERE id = $1 OR id = $2;\n"));
        int cases=0;
        for(String text:List.of("", "?", "??", "é?😀", "x''?y", "?;?", "$1?")) {
            for(String tail:List.of("", " or id=:x", " or id=:x or id=:x")) {
                String input="select name from a where name='"+text+"'"+tail;
                var actual=SqlPostgresPrepareV1.render(SCHEMA,input);
                String suffix=tail.isEmpty()?"":tail.endsWith("or id=:x or id=:x")?" OR id = $1 OR id = $2":" OR id = $1";
                String types=suffix.isEmpty()?"":suffix.endsWith("$2")?" (BIGINT, BIGINT)":" (BIGINT)";
                require(actual.prepareSql().equals("PREPARE atto_verify"+types+" AS SELECT name FROM a WHERE name = '"+text+"'"+suffix+";\n"));cases++;
            }
        }
        for(String bad:List.of("select id from a;", "select id from a -- comment", "select name from a where name='x\\y'", "select id as "+"a".repeat(64)+" from a", "select id as é from a", "select missing from a")){
            try{SqlPostgresPrepareV1.render(SCHEMA,bad);throw new AssertionError();}catch(IllegalArgumentException|SqlCheckException expected){}
        }
        System.out.println(cases+" quote/placeholder combinations, 2 typed/repeated controls, 6 rejection controls; inert script only");
    }
}
