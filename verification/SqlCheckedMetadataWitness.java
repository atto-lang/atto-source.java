import dev.oreslang.compiler.sql.SqlCheckedMetadataV1;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.util.List;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SqlCheckedMetadataWitness {
    public static void main(String[] args) throws Exception {
        var checker=new SqlQueryCheckerV1(List.of(table("a",col("id",INT),nullable("v",TEXT)),table("b",col("id",INT))));
        var queries=List.of("select a.id as aid,b.id as bid from a left join b on a.id=b.id", "update a set v=:value where id=:id", "select id from a where id=:x or id=:x", "select v from a where v='é😀'");
        for(int i=0;i<queries.size();i++) {
            var q=checker.check(queries.get(i));var bytes=SqlCheckedMetadataV1.encode(q);
            if(!java.util.Arrays.equals(bytes,SqlCheckedMetadataV1.encode(q)))throw new AssertionError("nondeterministic");
            System.out.println(HexFormat.of().formatHex(bytes));
        }
        for(String invalid:List.of("\ud800","\0","x".repeat(262145))) {
            try { SqlCheckedMetadataV1.encode(new CheckedQuery(invalid,List.of(),List.of(),false));throw new AssertionError("invalid accepted"); }catch(IllegalArgumentException expected) { }
        }
    }
}
