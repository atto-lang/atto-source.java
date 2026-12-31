import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.Entry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Arrays;
import java.util.Comparator;

public final class CheckedStringPublisherWitness {
    static Entry entry(int n, byte[] data) { return new Entry(Integer.toString(n).repeat(64),"a".repeat(64),"b".repeat(64),"c".repeat(64),data); }
    static String hash(Path p) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))); }
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        Path parent = Files.createTempDirectory("atto-bundle-witness");
        try {
            byte[] bytes = "UPDATE x SET y=1".getBytes(StandardCharsets.US_ASCII);
            var e = List.of(entry(1,bytes),entry(2,new byte[]{13,10,0}),entry(3,bytes));
            Arrays.fill(bytes,(byte)0); Arrays.fill(e.getFirst().payload(),(byte)0);
            int count=0;
            for (int[] p : new int[][]{{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}}) {
                Path root=parent.resolve("bundle"+count++);
                CheckedStringBundleV1.publish(root,List.of(e.get(p[0]),e.get(p[1]),e.get(p[2])));
                require(hash(root.resolve("manifest.json")).equals("d5384ebf7e1680ad46c04cf95903b5557dd4f3fcc3b9585e13b4486b9cf7cf48"));
                require(hash(root.resolve("1".repeat(64)+".payload")).equals("af75c143d02b75ec4f4e467a0400f7a1a83ab3eff4a991c7fa6a3ac5280e90bc"));
                require(Arrays.equals(Files.readAllBytes(root.resolve("2".repeat(64)+".payload")),new byte[]{13,10,0}));
                require(Files.getPosixFilePermissions(root).equals(PosixFilePermissions.fromString("rwx------")));
                try(var stream=Files.list(root)) { require(stream.count()==4); }
                try { CheckedStringBundleV1.publish(root,e); throw new AssertionError("overwrite"); } catch (java.nio.file.FileAlreadyExistsException expected) { }
            }
            Path bad=parent.resolve("duplicate");
            try { CheckedStringBundleV1.publish(bad,List.of(e.getFirst(),e.getFirst())); throw new AssertionError("duplicate"); } catch (IllegalArgumentException expected) { require(!Files.exists(bad)); }
            Path alias=parent.resolve("alias"); Files.createSymbolicLink(alias,parent.resolve("bundle0"));
            try { CheckedStringBundleV1.publish(alias,e); throw new AssertionError("symlink"); } catch (java.nio.file.FileAlreadyExistsException expected) { }
            Path empty=parent.resolve("empty"); CheckedStringBundleV1.publish(empty,List.of());
            require(Files.readString(empty.resolve("manifest.json")).equals("{\"entries\":[],\"version\":1}\n"));
            System.out.println("6 disk permutations, 6 overwrite rejections, copied payloads, duplicate/symlink/empty controls passed");
        } finally {
            try(var paths=Files.walk(parent)) { for(Path p:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
        }
    }
}
