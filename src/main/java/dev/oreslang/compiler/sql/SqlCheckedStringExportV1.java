package dev.oreslang.compiler.sql;

import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;

/** Restricted portable SQL payload-to-bundle bridge. Does not discover source
 * occurrences, launch engines, or certify a database. Caller supplies the
 * already decoded literal inventory and resolved logical schema.
 */
public final class SqlCheckedStringExportV1 {
    public record Occurrence(String id, String payload) { }
    public record Checked(String id, SqlQueryCheckerV1.CheckedQuery query) { }
    private static final String PROVIDER = digest("atto.sql.portable.v1".getBytes(StandardCharsets.US_ASCII));
    private static final String OPTIONS = digest("atto.sql.checked-payload.no-options.v1".getBytes(StandardCharsets.US_ASCII));
    private SqlCheckedStringExportV1() { }

    public static List<Checked> checkAndPublish(Path destination, List<SqlQueryCheckerV1.Table> schema,
                                                List<Occurrence> census) throws IOException {
        return checkAndPublishInternal(destination,schema,census,false);
    }
    /** Persist original payload and canonical typed query descriptor together. */
    public static List<Checked> checkAndPublishDescribed(Path destination,List<SqlQueryCheckerV1.Table> schema,
                                                         List<Occurrence> census) throws IOException {
        return checkAndPublishInternal(destination,schema,census,true);
    }
    private static List<Checked> checkAndPublishInternal(Path destination,List<SqlQueryCheckerV1.Table> schema,
                                                         List<Occurrence> census,boolean described) throws IOException {
        if (schema == null || schema.isEmpty() || schema.size() > 128 || census == null || census.size() > CheckedStringBundleV1.MAX_ITEMS)
            throw new IllegalArgumentException("schema or census budget");
        var tables = List.copyOf(schema);
        String fingerprint = fingerprint(tables);
        var checker = new SqlQueryCheckerV1(tables);
        var entries = new ArrayList<CheckedStringBundleV1.Entry>();
        var descriptors = new ArrayList<CheckedStringBundleV1.DescribedEntry>();
        var checked = new ArrayList<Checked>();
        var seen = new HashSet<String>();
        long total = 0;
        for (var literal : List.copyOf(census)) {
            if (literal.id() == null || !literal.id().matches("[0-9a-f]{64}") || !seen.add(literal.id()))
                throw new IllegalArgumentException("invalid or duplicate occurrence");
            var query = checker.check(literal.payload());
            byte[] bytes = encode(literal.payload());
            if ((total += bytes.length) > CheckedStringBundleV1.MAX_BYTES) throw new IllegalArgumentException("payload budget");
            var entry = new CheckedStringBundleV1.Entry(literal.id(),PROVIDER,fingerprint,OPTIONS,bytes);
            if (described) {
                byte[] metadata=SqlCheckedMetadataV1.encode(query);
                if ((total += metadata.length) > CheckedStringBundleV1.MAX_BYTES) throw new IllegalArgumentException("descriptor budget");
                descriptors.add(new CheckedStringBundleV1.DescribedEntry(entry,metadata));
            } else entries.add(entry);
            checked.add(new Checked(literal.id(),query));
        }
        if (described) CheckedStringBundleV1.publishDescribed(destination,descriptors);
        else CheckedStringBundleV1.publish(destination,entries);
        return List.copyOf(checked);
    }

    // Same length-prefixed framing as the existing logical-schema v1 draft.
    // This does not include foreign-engine constraints outside the v1 schema.
    static String fingerprint(List<SqlQueryCheckerV1.Table> tables) {
        if (tables.isEmpty() || tables.size() > 128) throw new IllegalArgumentException("schema budget");
        var out = new ByteArrayOutputStream();
        field(out,"atto.sql.logical-schema.v1"); field(out,Integer.toString(tables.size()));
        var names = new HashSet<String>();
        for (var table : tables.stream().sorted(Comparator.comparing(SqlQueryCheckerV1.Table::name)).toList()) {
            if (!names.add(table.name()) || table.columns().isEmpty() || table.columns().size() > 256)
                throw new IllegalArgumentException("schema table");
            field(out,table.name()); field(out,Integer.toString(table.columns().size()));
            for (var column : table.columns()) {
                field(out,column.name()); field(out,column.type().name());
                field(out,column.nullable()?"1":"0"); field(out,column.hasDefault()?"1":"0");
            }
        }
        return digest(out.toByteArray());
    }
    private static void field(ByteArrayOutputStream out, String value) {
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        out.writeBytes((b.length+":").getBytes(StandardCharsets.US_ASCII)); out.writeBytes(b);
    }
    private static byte[] encode(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()]; encoded.get(bytes); return bytes;
        } catch (CharacterCodingException e) { throw new IllegalArgumentException("invalid UTF-16 payload",e); }
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
