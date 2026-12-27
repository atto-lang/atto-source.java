package dev.oreslang.compiler.sql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static dev.oreslang.compiler.sql.SqlCheckedStringExportV1.*;

public final class SqlCheckedStringExportWitness {
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    static Occurrence occurrence(int n,String payload) { return new Occurrence(Integer.toString(n).repeat(64),payload); }
    public static void main(String[] args) throws Exception {
        Path parent=Files.createTempDirectory("atto-sql-export");
        try {
            var a=table("a",col("id",INT),nullable("v",TEXT)); var b=table("b",col("id",INT));
            var schema=List.of(a,b);
            var census=List.of(occurrence(1,"SELECT a.id AS aid,b.id AS bid FROM a LEFT JOIN b ON a.id=b.id"),occurrence(2,"UPDATE a SET v=:value WHERE id=:id"),occurrence(3,"UPDATE a SET v=:value WHERE id=:id"));
            Path root=parent.resolve("bundle");
            var checked=checkAndPublish(root,schema,census);
            require(checked.size()==3 && checked.getFirst().query().columns().get(1).nullable());
            require(checked.get(1).query().mutates() && checked.get(1).query().params().size()==2);
            for (var item:census) require(Files.readString(root.resolve(item.id()+".payload")).equals(item.payload()));
            Path other=parent.resolve("other"); checkAndPublish(other,schema.reversed(),census.reversed());
            require(Files.mismatch(root.resolve("manifest.json"),other.resolve("manifest.json"))==-1);
            Path changed=parent.resolve("changed"); checkAndPublish(changed,List.of(table("a",col("id",INT),col("v",TEXT)),b),census);
            require(Files.mismatch(root.resolve("manifest.json"),changed.resolve("manifest.json"))!=-1);
            for (var bad:List.of(List.of(census.getFirst(),occurrence(4,"SELECT missing FROM a")),List.of(census.getFirst(),census.getFirst()),List.of(occurrence(1,"UPDATE a SET v='\ud800' WHERE id=1")),List.of(occurrence(1,"UPDATE a SET v='x'")))) {
                Path dest=parent.resolve("bad");
                try { checkAndPublish(dest,schema,bad); throw new AssertionError("admitted bad census"); }
                catch (IllegalArgumentException | SqlCheckException expected) { require(!Files.exists(dest)); }
            }
            System.out.println("3 exact payloads, typed join and update metadata, order and schema drift, 4 fail-closed census controls; schema="+fingerprint(schema));
        } finally { try(var paths=Files.walk(parent)) { for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); } }
    }
}
