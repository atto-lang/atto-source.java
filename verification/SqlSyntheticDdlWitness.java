import dev.oreslang.compiler.sql.SqlSyntheticDdlV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static dev.oreslang.compiler.sql.SqlSyntheticDdlV1.Dialect.*;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SqlSyntheticDdlWitness {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception {
        var tables=List.of(table("z",col("id",INT)),table("a",col("id",INT),nullable("name",TEXT),col("active",BOOL),nullable("score",FLOAT)));
        for(var d:List.of(SQLITE,POSTGRES)) {
            String ddl=SqlSyntheticDdlV1.render(tables,d);
            require(ddl.equals(SqlSyntheticDdlV1.render(tables.reversed(),d)));
            Files.writeString(Path.of(args[0],d.name()+".sql"),ddl);
        }
        require(SqlSyntheticDdlV1.render(tables,SQLITE).equals("CREATE TABLE \"a\" (\"id\" INTEGER NOT NULL, \"name\" TEXT, \"active\" BOOLEAN NOT NULL, \"score\" REAL);\nCREATE TABLE \"z\" (\"id\" INTEGER NOT NULL);\n"));
        require(SqlSyntheticDdlV1.render(tables,POSTGRES).contains("\"score\" DOUBLE PRECISION"));
        for(var bad:List.of(List.<Table>of(),List.of(tables.getFirst(),tables.getFirst()),List.of(new Table("empty",List.of())),List.of(table("a",new Column("id",INT,false,true))),List.of(table("a".repeat(64),col("id",INT))))) {
            try {SqlSyntheticDdlV1.render(bad,POSTGRES);throw new AssertionError("invalid schema");}catch(IllegalArgumentException expected){}
        }
        try {SqlSyntheticDdlV1.render(List.of(table("sqlite_hidden",col("id",INT))),SQLITE);throw new AssertionError();}catch(IllegalArgumentException expected){}
        System.out.println("two dialect renderings, order invariance, six rejection controls");
    }
}
