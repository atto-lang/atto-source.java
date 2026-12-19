import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.Entry;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.DescribedEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Comparator;
import java.util.HexFormat;
import java.security.MessageDigest;

public final class DescribedBundleWitness {
    static Entry entry(int n,byte[] data) { return new Entry(Integer.toString(n).repeat(64),"a".repeat(64),"b".repeat(64),"c".repeat(64),data); }
    static void require(boolean value) { if(!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        Path parent=Files.createTempDirectory("atto-described");
        try {
            byte[] metadata={1,2,3};
            var e=List.of(new DescribedEntry(entry(1,new byte[]{13,10,0}),metadata),new DescribedEntry(entry(2,new byte[]{4}),new byte[]{5}));
            metadata[0]=99;e.getFirst().metadata()[0]=99;
            Path a=parent.resolve("a"),b=parent.resolve("b");
            CheckedStringBundleV1.publishDescribed(a,e);CheckedStringBundleV1.publishDescribed(b,e.reversed());
            require(Files.mismatch(a.resolve("manifest.json"),b.resolve("manifest.json"))==-1);
            require(java.util.Arrays.equals(Files.readAllBytes(a.resolve("1".repeat(64)+".metadata")),new byte[]{1,2,3}));
            try(var paths=Files.list(a)) { require(paths.count()==5); }
            System.out.println(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(a.resolve("manifest.json")))));
            for(var bad:List.of(List.of(e.getFirst(),e.getFirst()),List.of(new DescribedEntry(entry(3,new byte[16*1024*1024]),new byte[]{1})))) {
                Path dest=parent.resolve("bad");try {CheckedStringBundleV1.publishDescribed(dest,bad);throw new AssertionError();}catch(IllegalArgumentException expected){require(!Files.exists(dest));}
            }
            try{new DescribedEntry(e.getFirst().entry(),new byte[1048577]);throw new AssertionError();}catch(IllegalArgumentException expected){}
            Path empty=parent.resolve("empty");CheckedStringBundleV1.publishDescribed(empty,List.of());require(Files.readString(empty.resolve("manifest.json")).equals("{\"entries\":[],\"version\":2}\n"));
        } finally {try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}
