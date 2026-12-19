import dev.oreslang.compiler.sql.SqlNamedSchemaExportV1;
import dev.oreslang.compiler.sql.SqlNamedSchemaExportV1.Literal;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Comparator;

public final class SqlNamedCensusWitness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        var schemas=Map.of("alpha",List.of(table("a",col("id",INT))),"beta",List.of(table("a",nullable("id",TEXT))));
        var literals=List.of(new Literal("1".repeat(64),"alpha","select id from a",false),new Literal("2".repeat(64),"beta","select id from a",true));
        var checked=SqlNamedSchemaExportV1.check(schemas,literals);
        require(checked.entries().size()==2 && checked.checked().size()==2);
        require(checked.checked().get(0).query().columns().getFirst().type()==INT && checked.checked().get(1).query().columns().getFirst().nullable());
        try{checked.entries().clear();throw new AssertionError();}catch(UnsupportedOperationException expected){}
        try{checked.checked().clear();throw new AssertionError();}catch(UnsupportedOperationException expected){}
        Path parent=Files.createTempDirectory("atto-census");
        try{
            Path root=parent.resolve("out");
            SqlNamedSchemaExportV1.publish(root,schemas,literals);
            require(CheckedStringBundleV1.matchesDescribed(root,checked.entries()));
            require(CheckedStringBundleV1.matchesDescribed(root,SqlNamedSchemaExportV1.check(schemas,literals.reversed()).entries()));
            var changed=Map.of("alpha",List.of(table("a",col("id",TEXT))),"beta",schemas.get("beta"));
            require(!CheckedStringBundleV1.matchesDescribed(root,SqlNamedSchemaExportV1.check(changed,literals).entries()));
            for(var bad:List.of(List.of(literals.getFirst(),literals.getFirst()),List.of(new Literal("3".repeat(64),"missing","select id from a",false)),List.of(new Literal("3".repeat(64),"alpha","select missing from a",false)))){
                try{SqlNamedSchemaExportV1.check(schemas,bad);throw new AssertionError();}catch(IllegalArgumentException|SqlCheckException expected){}
            }
            System.out.println("pure census, exact published bytes, permutation, schema drift and five rejection controls");
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
