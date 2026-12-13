package dev.oreslang.compiler.checkedstrings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

/** Inert bundle publisher for an independently collected, already checked census.
 * Requires a trusted POSIX parent and fresh destination. No execution or upload.
 * The final manifest is a logical commit marker, not a power-loss guarantee.
 */
public final class CheckedStringBundleV1 {
    private CheckedStringBundleV1() { }
    public static final int MAX_ITEMS = 4096;
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    public record Entry(String literal, String provider, String schema, String options, byte[] payload) {
        public Entry {
            for (String digest : new String[]{literal,provider,schema,options})
                if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("digest");
            if (payload == null || payload.length > MAX_BYTES) throw new IllegalArgumentException("payload");
            payload = payload.clone();
        }
        @Override public byte[] payload() { return payload.clone(); }
    }
    /** Version 2 adds an opaque, byte-exact metadata sidecar for every entry. */
    public record DescribedEntry(Entry entry, byte[] metadata) {
        public DescribedEntry {
            if (entry == null || metadata == null || metadata.length > 1048576) throw new IllegalArgumentException("metadata");
            metadata = metadata.clone();
        }
        @Override public byte[] metadata() { return metadata.clone(); }
    }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static void publish(Path destination, List<Entry> census) throws IOException {
        publishFiles(destination,build(census,null));
    }
    public static void publishDescribed(Path destination,List<DescribedEntry> census) throws IOException {
        publishFiles(destination,buildDescribed(census));
    }
    /** V3 adds a source-snapshot identity even for an empty inventory. */
    public static void publishSourceBound(Path destination,List<DescribedEntry> census,String source) throws IOException {
        publishFiles(destination,buildSourceBound(census,source));
    }
    private static TreeMap<String,byte[]> buildSourceBound(List<DescribedEntry> census,String source) {
        if (source == null || !source.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("source digest");
        var files=buildDescribed(census);
        var manifest=new String(files.get("manifest.json"),StandardCharsets.US_ASCII);
        String suffix=",\"version\":2}\n";
        if(!manifest.endsWith(suffix))throw new IllegalStateException("manifest version");
        files.put("manifest.json",(manifest.substring(0,manifest.length()-suffix.length())+",\"source\":\""+source+"\",\"version\":3}\n").getBytes(StandardCharsets.US_ASCII));
        return files;
    }
    public static boolean matchesSourceBound(Path destination,List<DescribedEntry> census,String source) {
        return matchesFiles(destination,buildSourceBound(census,source));
    }
    private static TreeMap<String,byte[]> buildDescribed(List<DescribedEntry> census) {
        if (census == null || census.size() > MAX_ITEMS) throw new IllegalArgumentException("census");
        var entries = List.copyOf(census);
        var metadata = new TreeMap<String,byte[]>();
        for (var item:entries)
            if (metadata.putIfAbsent(item.entry().literal(),item.metadata) != null) throw new IllegalArgumentException("duplicate");
        return build(entries.stream().map(DescribedEntry::entry).toList(),metadata);
    }
    private static TreeMap<String,byte[]> build(List<Entry> census,TreeMap<String,byte[]> metadata) {
        if (census == null || census.size() > MAX_ITEMS) throw new IllegalArgumentException("census");
        var entries = List.copyOf(census);
        if (entries.size() > MAX_ITEMS) throw new IllegalArgumentException("census");
        var ordered = new TreeMap<String,Entry>();
        long total = 0;
        for (Entry e : entries) {
            if ((total += e.payload.length + (metadata == null ? 0 : metadata.get(e.literal()).length)) > MAX_BYTES || ordered.putIfAbsent(e.literal(),e) != null)
                throw new IllegalArgumentException("duplicate or budget");
        }
        var manifest = new StringBuilder("{\"entries\":[");
        for (Entry e : ordered.values()) {
            if (manifest.length() > "{\"entries\":[".length()) manifest.append(',');
            manifest.append("{\"file\":\"").append(e.literal()).append(".payload\",\"literal\":\"").append(e.literal())
                    .append('"');
            if (metadata != null) {
                byte[] bytes=metadata.get(e.literal());
                manifest.append(",\"metadata\":\"").append(hash(bytes)).append("\",\"metadata_file\":\"").append(e.literal())
                        .append(".metadata\",\"metadata_size\":").append(bytes.length);
            }
            manifest.append(",\"options\":\"").append(e.options()).append("\",\"payload\":\"").append(hash(e.payload))
                    .append("\",\"provider\":\"").append(e.provider()).append("\",\"schema\":\"").append(e.schema())
                    .append("\",\"size\":").append(e.payload.length).append('}');
        }
        manifest.append("],\"version\":").append(metadata == null ? 1 : 2).append("}\n");
        var files = new TreeMap<String,byte[]>();
        for (Entry e : ordered.values()) files.put(e.literal()+".payload",e.payload);
        if (metadata != null) for (var item:metadata.entrySet()) files.put(item.getKey()+".metadata",item.getValue());
        files.put("manifest.json",manifest.toString().getBytes(StandardCharsets.US_ASCII));
        return files;
    }
    private static void publishFiles(Path destination,TreeMap<String,byte[]> files) throws IOException {
        Files.createDirectory(destination, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        for (var item:files.entrySet()) if (!item.getKey().equals("manifest.json"))
            Files.write(destination.resolve(item.getKey()),item.getValue(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        Path temporary = destination.resolve(".manifest.tmp");
        Files.write(temporary,files.get("manifest.json"),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        Files.move(temporary,destination.resolve("manifest.json"),StandardCopyOption.ATOMIC_MOVE);
    }
    /** Exact comparison under a trusted parent and quiescent directory. */
    public static boolean matchesDescribed(Path destination,List<DescribedEntry> census) {
        return matchesFiles(destination,buildDescribed(census));
    }
    private static boolean matchesFiles(Path destination,TreeMap<String,byte[]> expected) {
        try {
            if (!Files.isDirectory(destination,java.nio.file.LinkOption.NOFOLLOW_LINKS) || !namesMatch(destination,expected)) return false;
            for (var item:expected.entrySet()) {
                Path path=destination.resolve(item.getKey());
                var attrs=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile() || attrs.size()!=item.getValue().length) return false;
                try(var in=Files.newInputStream(path,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    if (!java.util.Arrays.equals(in.readNBytes(item.getValue().length+1),item.getValue())) return false;
                }
            }
            return namesMatch(destination,expected);
        } catch(IOException e) {return false;}
    }
    private static boolean namesMatch(Path destination,TreeMap<String,byte[]> expected)throws IOException {
        try(var paths=Files.list(destination)) {
            return paths.limit(expected.size()+1L).map(p->p.getFileName().toString()).collect(java.util.stream.Collectors.toSet()).equals(expected.keySet());
        }
    }
}
