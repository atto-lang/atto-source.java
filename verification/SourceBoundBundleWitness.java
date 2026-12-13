import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.*;
import dev.oreslang.compiler.sql.SqlSourceCensusV1.Source;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class SourceBoundBundleWitness {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        byte[] bytes="é\n".getBytes(StandardCharsets.UTF_8);
        var src=new Source("demo","unit.atto",bytes);
        String id=src.snapshotIdentity();
        var changed=new Source("demo","unit.atto",new byte[]{32}).snapshotIdentity();
        require(!id.equals(changed));
        require(!id.equals(new Source("other","unit.atto",bytes).snapshotIdentity()));
        require(!id.equals(new Source("demo","other.atto",bytes).snapshotIdentity()));
        bytes[2]=32;require(id.equals(src.snapshotIdentity()));
        Path parent=Files.createTempDirectory("atto-source-bound");
        try{
            var entry=new DescribedEntry(new Entry("1".repeat(64),"2".repeat(64),"3".repeat(64),"4".repeat(64),new byte[]{1}),new byte[]{2});
            for(var census:List.of(List.<DescribedEntry>of(),List.of(entry))){
                Path root=parent.resolve("v3-"+census.size()),old=parent.resolve("v2-"+census.size());
                CheckedStringBundleV1.publishSourceBound(root,census,id);
                CheckedStringBundleV1.publishDescribed(old,census);
                require(CheckedStringBundleV1.matchesSourceBound(root,census,id));
                require(!CheckedStringBundleV1.matchesSourceBound(root,census,changed));
                require(!CheckedStringBundleV1.matchesDescribed(root,census));
                require(!CheckedStringBundleV1.matchesSourceBound(old,census,id));
                if(census.isEmpty()) require(Files.readString(root.resolve("manifest.json")).equals("{\"entries\":[],\"source\":\""+id+"\",\"version\":3}\n"));
                System.out.print(Files.readString(root.resolve("manifest.json")));
                Files.writeString(root.resolve("manifest.json"),"{}");require(!CheckedStringBundleV1.matchesSourceBound(root,census,id));
            }
            try{CheckedStringBundleV1.publishSourceBound(parent.resolve("bad"),List.of(),"bad");throw new AssertionError();}catch(IllegalArgumentException expected){require(!Files.exists(parent.resolve("bad")));}
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
        System.out.println("empty/nonempty source binding, downgrade, drift and corruption controls");
    }
}
