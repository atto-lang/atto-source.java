import dev.oreslang.parser.SqlLiteralUnitExportV1;
import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Independent constructor oracle for the restricted literal-only unit grammar. */
public final class SqlLiteralUnitCensusWitness {
    static final String SQL="select v from a where v='é😀'";
    static final List<Table> SCHEMA=List.of(table("a",nullable("v",TEXT)));
    static byte[] utf8(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static void require(boolean b){if(!b)throw new AssertionError();}
    static void remove(Path root)throws Exception{try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    public static void main(String[] args)throws Exception{
        var spellings=List.of("sql<>\""+SQL+"\"", "sql<>|'"+SQL+"'|", "sql<>||\""+SQL+"\"||", "sql<>|||`"+SQL+"`|||");
        var gaps=List.of("", " ", "\r\n", "\t");
        Path parent=Files.createTempDirectory("atto-unit-census");
        int cases=0, occurrences=0;
        try{
            for(String first:spellings)for(String second:spellings)for(String gap:gaps)for(String tail:gaps){
                String text=gap+first+tail+";"+gap+second+";"+tail;
                byte[] source=utf8(text);
                int a=utf8(gap).length,b=a+utf8(first).length,c=b+utf8(tail+";"+gap).length,d=c+utf8(second).length;
                var identity=new SqlSourceCensusV1.Source("demo","unit.atto",source);
                var expected=List.of(identity.identity(a,b),identity.identity(c,d));
                Path root=parent.resolve("out");
                var actual=SqlLiteralUnitExportV1.export(root,"demo","unit.atto",source,SCHEMA);
                require(actual.stream().map(x->x.id()).toList().equals(expected));
                var names=new ArrayList<String>();names.add("manifest.json");
                for(String id:expected){names.add(id+".payload");names.add(id+".metadata");require(Files.readString(root.resolve(id+".payload")).equals(SQL));}
                try(var files=Files.list(root)){require(files.map(p->p.getFileName().toString()).sorted().toList().equals(names.stream().sorted().toList()));}
                remove(root);cases++;occurrences+=2;
                // Remove the last semicolon: even a valid prefix must not publish.
                int last=text.lastIndexOf(';');String malformed=text.substring(0,last)+text.substring(last+1);
                try{SqlLiteralUnitExportV1.export(root,"demo","unit.atto",utf8(malformed),SCHEMA);throw new AssertionError("partial unit admitted");}
                catch(IllegalArgumentException expectedFailure){require(!Files.exists(root));}
            }
            require(cases==256&&occurrences==512);
            System.out.println(cases+" complete source units, "+occurrences+" exact occurrences, "+cases+" truncated-unit rejections");
        }finally{remove(parent);}
    }
}
