package dev.oreslang.compiler.sql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Arrays;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.*;
import static dev.oreslang.compiler.sql.SqlQueryCheckerV1.SqlType.*;
import static dev.oreslang.compiler.sql.SqlCheckedStringExportV1.*;

public final class SqlDescribedExportWitness {
    static void require(boolean ok) { if(!ok) throw new AssertionError(); }
    static Occurrence occurrence(int n,String sql) { return new Occurrence(Integer.toString(n).repeat(64),sql); }
    public static void main(String[] args) throws Exception {
        Path parent=Path.of(args[0]);
        var schema=List.of(table("a",col("id",INT),nullable("v",TEXT)),table("b",col("id",INT)));
        var census=List.of(occurrence(1,"select a.id as aid,b.id as bid from a left join b on a.id=b.id"),occurrence(2,"update a set v=:value where id=:id"),occurrence(3,"select id from a where id=:x or id=:x"),occurrence(4,"select v from a where v='é😀'"));
        Path root=parent.resolve("bundle");var result=checkAndPublishDescribed(root,schema,census);
        for(int i=0;i<census.size();i++) {
            var item=census.get(i);
            require(Files.readString(root.resolve(item.id()+".payload")).equals(item.payload()));
            require(Arrays.equals(Files.readAllBytes(root.resolve(item.id()+".metadata")),SqlCheckedMetadataV1.encode(result.get(i).query())));
        }
        Path reordered=parent.resolve("reordered");checkAndPublishDescribed(reordered,schema.reversed(),census.reversed());
        require(Files.mismatch(root.resolve("manifest.json"),reordered.resolve("manifest.json"))==-1);
        try(var paths=Files.list(root)){require(paths.count()==9);}
        Path invalid=parent.resolve("invalid");
        try{checkAndPublishDescribed(invalid,schema,List.of(census.getFirst(),occurrence(5,"select missing from a")));throw new AssertionError();}catch(SqlCheckException expected){require(!Files.exists(invalid));}
        System.out.println("4 original payloads and descriptors, deterministic manifest, invalid census rejected before publication");
    }
}
