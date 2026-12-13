import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import dev.oreslang.compiler.sql.SqlSourceCensusV1.Source;
import dev.oreslang.compiler.sql.SqlSourceCensusV1.Literal;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

public final class SqlSourceCensusWitness {
    static void require(boolean ok) { if(!ok) throw new AssertionError(); }
    static void reject(Runnable f) { try { f.run(); } catch(IllegalArgumentException expected) { return; } throw new AssertionError("accepted bad source"); }
    public static void main(String[] args) throws Exception {
        String q="select id from a";
        byte[] bytes=("é\nsql<>\""+q+"\"\nsql<>\""+q+"\"").getBytes(StandardCharsets.UTF_8);
        var src=new Source("demo","src/main.atto",bytes);
        var first=new Literal(3,26,q); var second=new Literal(27,50,q);
        var a=src.census(List.of(first,second));
        require(a.equals(src.census(List.of(second,first))) && !a.get(0).id().equals(a.get(1).id()));
        System.out.println(a.get(0).id()+"\n"+a.get(1).id());
        require(!src.identity(3,26).equals(new Source("other","src/main.atto",bytes).identity(3,26)));
        require(!src.identity(3,26).equals(new Source("demo","src/other.atto",bytes).identity(3,26)));
        bytes[2]=32;
        require(!src.identity(3,26).equals(new Source("demo","src/main.atto",bytes).identity(3,26)) && a.equals(src.census(List.of(first,second))));
        for(String path:List.of("../a","/a","a//b","a/./b","a/../b","a\\b","a\nb")) reject(()->new Source("demo",path,bytes));
        for(int[] span:new int[][]{{-1,1},{0,1},{1,3},{3,3},{0,51},{4,2}}) reject(()->src.identity(span[0],span[1]));
        reject(()->src.census(List.of(first,first)));reject(()->src.census(List.of(first,new Literal(25,27,q))));
        reject(()->new Source("demo","src/main.atto",new byte[]{(byte)0xff}));
        Path parent=Files.createTempDirectory("atto-census");
        try {
            Path root=parent.resolve("bundle"); var schema=List.of(table("a",col("id",INT)));
            require(SqlSourceCensusV1.publish(root,schema,src,List.of(second,first)).size()==2);
            for(var item:a) require(Files.readString(root.resolve(item.id()+".payload")).equals(q));
            try(var paths=Files.list(root)){require(paths.count()==5);}
            Path bad=parent.resolve("bad");
            try {SqlSourceCensusV1.publish(bad,schema,src,List.of(first,new Literal(27,50,"select missing from a")));throw new AssertionError();}catch(SqlCheckException expected){require(!Files.exists(bad));}
        } finally {try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
        System.out.println("2 distinct occurrences, source snapshot and path binding, 16 negative identity/census controls, actual v2 SQL export");
    }
}
