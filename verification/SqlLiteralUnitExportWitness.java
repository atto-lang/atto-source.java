import dev.oreslang.parser.SqlLiteralUnitExportV1;
import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

public final class SqlLiteralUnitExportWitness {
    static void require(boolean ok) { if(!ok) throw new AssertionError(); }
    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    public static void main(String[] args) throws Exception {
        var schema=List.of(table("a",col("id",INT),nullable("v",TEXT)));
        Path parent=Files.createTempDirectory("atto-literal-unit");
        try {
            String first="sql<>||\"select v from a where v='é😀'\"||";
            String second="sql<>|'select id from a'|";
            String source=" \r\n"+first+";\t"+second+";\n"+second+";";
            byte[] bytes=utf8(source);
            Path root=parent.resolve("bundle");
            var checked=SqlLiteralUnitExportV1.export(root,"demo","src/unit.atto",bytes,schema);
            require(checked.size()==3);
            var identity=new SqlSourceCensusV1.Source("demo","src/unit.atto",bytes);
            int a=utf8(" \r\n").length,b=a+utf8(first).length,c=b+2,d=c+utf8(second).length,e=d+2;
            require(checked.get(0).id().equals(identity.identity(a,b)));
            require(checked.get(1).id().equals(identity.identity(c,d)));
            require(checked.get(2).id().equals(identity.identity(e,e+utf8(second).length)));
            require(!checked.get(1).id().equals(checked.get(2).id()));
            require(Files.readString(root.resolve(checked.get(0).id()+".payload")).equals("select v from a where v='é😀'"));
            try(var paths=Files.list(root)){require(paths.count()==7);}
            Path empty=parent.resolve("empty");require(SqlLiteralUnitExportV1.export(empty,"demo","src/unit.atto",utf8(" \t\r\n"),schema).isEmpty());
            require(Files.readString(empty.resolve("manifest.json")).equals("{\"entries\":[],\"version\":2}\n"));
            String pipes="|".repeat(32);Path wide=parent.resolve("wide");
            require(SqlLiteralUnitExportV1.export(wide,"demo","src/unit.atto",utf8("sql<>"+pipes+"`select id from a`"+pipes+";"),schema).size()==1);
            int rejected=0;
            for(String bad:List.of(second,second+"; extra",second+"; // comment", "\""+second+"\";", "sql<Postgres>\"select id from a\";", "sql<trim=true>\"select id from a\";", "sql<> \"select id from a\";", "sql<>||'select id from a'|;", second+";sql<>\"select missing from a\";", "x".repeat(65537),"sql<>\"select id from a\";;")) {
                Path dest=parent.resolve("bad");
                try {SqlLiteralUnitExportV1.export(dest,"demo","src/unit.atto",utf8(bad),schema);throw new AssertionError("accepted invalid unit");}
                catch(IllegalArgumentException | SqlCheckException expected){require(!Files.exists(dest));rejected++;}
            }
            try{SqlLiteralUnitExportV1.export(parent.resolve("bad"),"demo","src/unit.atto",new byte[]{(byte)255},schema);throw new AssertionError();}catch(IllegalArgumentException expected){require(!Files.exists(parent.resolve("bad")));rejected++;}
            System.out.println("3 source occurrences, exact UTF-8 spans, 32-pipe fence, empty unit, "+rejected+" fail-closed controls");
        } finally {try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
