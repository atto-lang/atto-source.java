import dev.oreslang.compiler.sql.SqlNamedSchemaExportV1;
import dev.oreslang.compiler.sql.SqlNamedSchemaExportV1.Literal;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Comparator;

public final class SqlNamedSchemaExportWitness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static Literal item(int id,String schema,String payload,boolean trim){return new Literal(Integer.toString(id).repeat(64),schema,payload,trim);}
    public static void main(String[] args)throws Exception{
        var schemas=Map.of("alpha",List.of(table("a",col("id",INT))),"beta",List.of(table("a",nullable("id",TEXT))),"alias",List.of(table("a",col("id",INT))));
        var census=List.of(item(1,"alpha","select id from a",false),item(2,"beta","select id from a",false),item(3,"alias","select id from a",false),item(4,"alpha"," \tselect id from a\r\n",true),item(5,"alpha"," \tselect id from a\r\n",false));
        Path parent=Files.createTempDirectory("atto-named");
        try{
            Path root=parent.resolve("out");var checked=SqlNamedSchemaExportV1.publish(root,schemas,census);
            require(checked.get(0).query().columns().getFirst().type()==INT && !checked.get(0).query().columns().getFirst().nullable());
            require(checked.get(1).query().columns().getFirst().type()==TEXT && checked.get(1).query().columns().getFirst().nullable());
            require(Files.readString(root.resolve("4".repeat(64)+".payload")).equals("select id from a"));
            require(Files.readString(root.resolve("5".repeat(64)+".payload")).equals(census.get(4).payload()));
            require(!SqlNamedSchemaExportV1.options("alpha",false).equals(SqlNamedSchemaExportV1.options("alias",false)));
            require(!SqlNamedSchemaExportV1.options("alpha",false).equals(SqlNamedSchemaExportV1.options("alpha",true)));
            Path other=parent.resolve("other");SqlNamedSchemaExportV1.publish(other,schemas,census.reversed());
            require(Files.mismatch(root.resolve("manifest.json"),other.resolve("manifest.json"))==-1);
            for(var bad:List.of(List.of(census.getFirst(),item(6,"missing","select id from a",false)),List.of(census.getFirst(),census.getFirst()),List.of(item(1,"alpha","select id from a where id='x'",false)),List.of(item(1,"alpha\n","select id from a",false)),List.of(item(1,"alpha"," \t",true)))){
                Path dest=parent.resolve("bad");try{SqlNamedSchemaExportV1.publish(dest,schemas,bad);throw new AssertionError();}catch(IllegalArgumentException | SqlCheckException expected){require(!Files.exists(dest));}
            }
            System.out.println(Files.readString(root.resolve("manifest.json")));
            System.out.println("5 occurrences across 3 schemas, option and type separation, permutation and 5 negative controls");
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
