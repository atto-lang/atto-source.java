package dev.oreslang.compiler.sql;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** Adapter for parser-supplied, nonoverlapping byte spans. Does not discover
 * literals or establish that the decoded payload was derived from the span. */
public final class SqlSourceCensusV1 {
    private SqlSourceCensusV1() { }
    public record Literal(int start, int end, String payload) { }
    public static final class Source {
        private final String prefix;
        private final byte[] bytes;
        public Source(String pkg, String path, byte[] source) {
            if (pkg == null || !pkg.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") || path == null || path.length() > 1024
                    || !path.matches("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*") || source == null || source.length > 16777216)
                throw new IllegalArgumentException("source identity");
            for (String part:path.split("/")) if (part.equals(".") || part.equals("..")) throw new IllegalArgumentException("path segment");
            bytes=source.clone();
            try { StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)); }
            catch (CharacterCodingException e) { throw new IllegalArgumentException("source UTF-8",e); }
            prefix="atto.checked-source-occurrence.v1\n"+pkg+"\n"+path+"\n"+hash(bytes)+"\n";
        }
        /** Domain-separated identity of the entire validated source snapshot. */
        public String snapshotIdentity() {
            return hash(("atto.checked-source-snapshot.v1\n"+prefix).getBytes(StandardCharsets.US_ASCII));
        }
        private boolean boundary(int offset) { return offset==bytes.length || (bytes[offset]&0xc0)!=0x80; }
        public String identity(int start,int end) {
            if (start<0 || end<=start || end>bytes.length || !boundary(start) || !boundary(end))
                throw new IllegalArgumentException("literal span");
            return hash((prefix+start+"\n"+end+"\n").getBytes(StandardCharsets.US_ASCII));
        }
        public List<SqlCheckedStringExportV1.Occurrence> census(List<Literal> literals) {
            if (literals==null || literals.size()>4096) throw new IllegalArgumentException("census budget");
            var ordered=List.copyOf(literals).stream().sorted(Comparator.comparingInt(Literal::start)).toList();
            var result=new ArrayList<SqlCheckedStringExportV1.Occurrence>();
            int previous=0;
            for (Literal literal:ordered) {
                if (literal.start()<previous || literal.payload()==null) throw new IllegalArgumentException("overlapping spans or missing payload");
                result.add(new SqlCheckedStringExportV1.Occurrence(identity(literal.start(),literal.end()),literal.payload()));
                previous=literal.end();
            }
            return List.copyOf(result);
        }
    }
    public static List<SqlCheckedStringExportV1.Checked> publish(Path destination, List<SqlQueryCheckerV1.Table> schema,
                                                               Source source,List<Literal> literals) throws IOException {
        return SqlCheckedStringExportV1.checkAndPublishDescribed(destination,schema,source.census(literals));
    }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
