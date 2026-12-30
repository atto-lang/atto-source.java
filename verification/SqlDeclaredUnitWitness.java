import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;

public final class SqlDeclaredUnitWitness {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    static byte[] utf8(String s){return s.getBytes(StandardCharsets.UTF_8);}
    public static void main(String[] args)throws Exception{
        String prefix="define schema alpha as define table a as pub val int id; end end\r\n"+"define schema beta as define table a as pub val String? id; end end\n";
        String a="sql<schema=alpha>\"select id from a\"",b="sql<schema=beta>|\"select id from a where id='é😀'\"|";
        String source=prefix+a+";\n"+b+";";
        byte[] bytes=utf8(source);
        Path parent=Files.createTempDirectory("atto-declared");
        try{
            Path root=parent.resolve("out");var result=SqlNamedSchemaUnitV1.exportDeclared(root,"demo","unit.atto",bytes);
            var snapshot=new SqlSourceCensusV1.Source("demo","unit.atto",bytes);
            int start=utf8(prefix).length,end=start+utf8(a).length,next=end+2;
            require(result.size()==2 && result.get(0).id().equals(snapshot.identity(start,end)) && result.get(1).id().equals(snapshot.identity(next,next+utf8(b).length)));
            require(result.get(0).query().columns().getFirst().type()==SqlType.INT && result.get(1).query().columns().getFirst().nullable());
            require(Files.readString(root.resolve(result.get(1).id()+".payload")).equals("select id from a where id='é😀'"));
            try(var files=Files.list(root)){require(files.count()==5);}
            for(String bad:List.of(source.substring(0,source.length()-1),source+"sql<schema=unknown>\"select id from a\";",source.replace("String?","bytes"),source+"define schema later as end",source.replace("schema beta as","schema alpha as"),source.replace("select id from a where","select missing from a where"))){
                Path out=parent.resolve("bad");try{SqlNamedSchemaUnitV1.exportDeclared(out,"demo","unit.atto",utf8(bad));throw new AssertionError();}catch(IllegalArgumentException|SqlCheckException expected){require(!Files.exists(out));}
            }
            System.out.println("2 declared schemas, 2 full-source identities, 5 files, 6 rejection controls");
        }finally{try(var files=Files.walk(parent)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
