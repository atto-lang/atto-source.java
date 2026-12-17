import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Comparator;

public final class SqlNamedSchemaUnitWitness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    public static void main(String[] args)throws Exception{
        var schemas=Map.of("alpha",List.of(table("a",col("id",INT))),"beta",List.of(table("a",nullable("id",TEXT))));
        Path parent=Files.createTempDirectory("atto-named-unit");int cases=0;
        try{
            for(String gap:List.of(""," ","\t","\r\n"))for(boolean trim:List.of(false,true))for(String quote:List.of("'","\"","|'","||`")){
                String close=quote.substring(quote.length()-1)+quote.substring(0,quote.length()-1);
                String a="sql<"+gap+"schema=alpha,"+gap+"trim="+trim+">"+quote+" \tselect id from a\r\n"+close;
                String b="sql<schema=beta>\"select id from a where id='é😀'\"";
                String unit=gap+a+";"+gap+b+";";
                byte[] source=bytes(unit);var ids=new SqlSourceCensusV1.Source("demo","unit.atto",source);
                Path out=parent.resolve("out"+cases++);
                var checked=SqlNamedSchemaUnitV1.export(out,"demo","unit.atto",source,schemas);
                int start=bytes(gap).length,end=start+bytes(a).length,next=end+1+bytes(gap).length;
                require(checked.size()==2 && checked.get(0).id().equals(ids.identity(start,end)) && checked.get(1).id().equals(ids.identity(next,next+bytes(b).length)));
                require(checked.get(0).query().columns().getFirst().type()==INT && checked.get(1).query().columns().getFirst().type()==TEXT);
                require(Files.readString(out.resolve(checked.get(0).id()+".payload")).equals(trim?"select id from a":" \tselect id from a\r\n"));
            }
            for(String bad:List.of("sql<>\"select id from a\";","sql<schema=missing>\"select id from a\";","sql<schema=alpha,trim=1>\"select id from a\";","sql<schema=alpha, schema=beta>\"select id from a\";","sql<schema=alpha>\"select id from a\";sql<schema=beta>\"select missing from a\";","sql<schema=alpha> \"select id from a\";","sql<schema=alpha>\"select id from a\"","sql<schema=alpha>||'select id from a'|;")){
                Path dest=parent.resolve("bad");try{SqlNamedSchemaUnitV1.export(dest,"demo","unit.atto",bytes(bad),schemas);throw new AssertionError();}catch(IllegalArgumentException | SqlCheckException expected){require(!Files.exists(dest));}
            }
            require(cases==32);System.out.println(cases+" source units, 64 schema-bound occurrences, 8 fail-closed controls");
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
