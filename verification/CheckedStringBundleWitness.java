import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Host-only byte parity witness for shared checked-string bundle publication. */
public final class CheckedStringBundleWitness {
    record Entry(String literal, String provider, String schema, String options, byte[] payload) {}
    static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    static Map<String,byte[]> build(List<Entry> entries) throws Exception {
        if (entries.size() > 4096) throw new IllegalArgumentException("entries");
        var records = new TreeMap<String,String>();
        var files = new TreeMap<String,byte[]>();
        long total = 0;
        for (var e : entries) {
            for (String v : new String[]{e.literal(), e.provider(), e.schema(), e.options()})
                if (v == null || !v.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("digest");
            if (e.payload() == null || (total += e.payload().length) > 16*1024*1024 || records.containsKey(e.literal())) throw new IllegalArgumentException("payload or duplicate");
            var file = e.literal()+".payload";
            byte[] data = e.payload().clone();
            files.put(file, data);
            records.put(e.literal(), "{\"file\":\""+file+"\",\"literal\":\""+e.literal()+"\",\"options\":\""+e.options()+"\",\"payload\":\""+hash(data)+"\",\"provider\":\""+e.provider()+"\",\"schema\":\""+e.schema()+"\",\"size\":"+data.length+"}");
        }
        files.put("manifest.json", ("{\"entries\":["+String.join(",",records.values())+"],\"version\":1}\n").getBytes(StandardCharsets.US_ASCII));
        return files;
    }
    static Entry entry(int n, byte[] data) {
        return new Entry(Integer.toString(n).repeat(64), "a".repeat(64), "b".repeat(64), "c".repeat(64), data);
    }
    static void reject(List<Entry> entries) throws Exception {
        try { build(entries); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("accepted bad input");
    }
    public static void main(String[] args) throws Exception {
        byte[] data = "UPDATE x SET y=1".getBytes(StandardCharsets.US_ASCII);
        var entries = List.of(entry(1,data),entry(2,new byte[]{13,10,0}),entry(3,data));
        var expected = build(entries);
        if (!hash(expected.get("manifest.json")).equals("d5384ebf7e1680ad46c04cf95903b5557dd4f3fcc3b9585e13b4486b9cf7cf48")) throw new AssertionError("known answer");
        for (int[] p : new int[][]{{0,1,2},{0,2,1},{1,0,2},{1,2,0},{2,0,1},{2,1,0}}) {
            var actual = build(List.of(entries.get(p[0]),entries.get(p[1]),entries.get(p[2])));
            if (!actual.keySet().equals(expected.keySet())) throw new AssertionError("keys");
            for (String name : expected.keySet()) if (!Arrays.equals(actual.get(name),expected.get(name))) throw new AssertionError("bytes");
        }
        reject(List.of(entries.getFirst(), entries.getFirst()));
        reject(List.of(new Entry("../x","a".repeat(64),"b".repeat(64),"c".repeat(64),data)));
        reject(List.of(entry(1,null)));
        reject(List.of(entry(1,new byte[16*1024*1024+1])));
        reject(java.util.Collections.nCopies(4097,entries.getFirst()));
        Arrays.fill(data,(byte)0);
        if (!hash(expected.get("1".repeat(64)+".payload")).equals("af75c143d02b75ec4f4e467a0400f7a1a83ab3eff4a991c7fa6a3ac5280e90bc")) throw new AssertionError("copy");
        System.out.println("6 permutations, 5 negative controls, input copy and shared manifest known answer passed");
    }
}
