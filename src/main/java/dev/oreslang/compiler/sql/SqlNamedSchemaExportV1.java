package dev.oreslang.compiler.sql;

import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Explicit named logical schemas for the portable SQL profile, not engine attestations. */
public final class SqlNamedSchemaExportV1 {
    private SqlNamedSchemaExportV1() { }
    public record Literal(String id,String schema,String payload,boolean trim) { }
    public record CheckedCensus(List<SqlCheckedStringExportV1.Checked> checked,
                                List<CheckedStringBundleV1.DescribedEntry> entries) {
        public CheckedCensus { checked=List.copyOf(checked); entries=List.copyOf(entries); }
    }
    private record Resolved(SqlQueryCheckerV1 checker,String fingerprint) { }
    private static final String PROVIDER = digest("atto.sql.portable.v1");
    public static List<SqlCheckedStringExportV1.Checked> publish(Path destination,
            Map<String,List<SqlQueryCheckerV1.Table>> schemas,List<Literal> census) throws IOException {
        var result=check(schemas,census);
        CheckedStringBundleV1.publishDescribed(destination,result.entries());
        return result.checked();
    }
    /** Recompute the expected artifact inventory without reading or writing any files. */
    public static CheckedCensus check(Map<String,List<SqlQueryCheckerV1.Table>> schemas,List<Literal> census) {
        if(schemas==null || schemas.isEmpty() || schemas.size()>128 || census==null || census.size()>4096)
            throw new IllegalArgumentException("schema or census budget");
        var resolved=new HashMap<String,Resolved>();
        for(var item:Map.copyOf(schemas).entrySet()) {
            name(item.getKey());
            var tables=List.copyOf(item.getValue());
            resolved.put(item.getKey(),new Resolved(new SqlQueryCheckerV1(tables),SqlCheckedStringExportV1.fingerprint(tables)));
        }
        var entries=new ArrayList<CheckedStringBundleV1.DescribedEntry>();
        var checked=new ArrayList<SqlCheckedStringExportV1.Checked>();
        var seen=new HashSet<String>();long total=0;
        for(var literal:List.copyOf(census)) {
            name(literal.schema());
            var schema=resolved.get(literal.schema());
            if(schema==null || literal.id()==null || !literal.id().matches("[0-9a-f]{64}") || !seen.add(literal.id()) || literal.payload()==null)
                throw new IllegalArgumentException("unknown schema or invalid occurrence");
            String payload=literal.trim()?trim(literal.payload()):literal.payload();
            var query=schema.checker().check(payload);
            byte[] data=encode(payload),metadata=SqlCheckedMetadataV1.encode(query);
            if((total+=data.length+metadata.length)>CheckedStringBundleV1.MAX_BYTES)throw new IllegalArgumentException("bundle budget");
            var entry=new CheckedStringBundleV1.Entry(literal.id(),PROVIDER,schema.fingerprint(),options(literal.schema(),literal.trim()),data);
            entries.add(new CheckedStringBundleV1.DescribedEntry(entry,metadata));
            checked.add(new SqlCheckedStringExportV1.Checked(literal.id(),query));
        }
        return new CheckedCensus(checked,entries);
    }
    public static String options(String schema,boolean trim) {
        name(schema);return digest("atto.sql.named-schema-options.v1\n"+schema+"\n"+(trim?"1":"0")+"\n");
    }
    private static void name(String value) {
        if(value==null || !value.matches("[a-z_][a-z0-9_]{0,127}"))throw new IllegalArgumentException("schema name");
    }
    private static String trim(String value) {
        int a=0,b=value.length();while(a<b && space(value.charAt(a)))a++;while(b>a && space(value.charAt(b-1)))b--;
        return value.substring(a,b);
    }
    private static boolean space(char c){return c==' '||c=='\t'||c=='\r'||c=='\n';}
    private static byte[] encode(String value) {
        try {ByteBuffer buf=StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));byte[] b=new byte[buf.remaining()];buf.get(b);return b;}
        catch(CharacterCodingException e){throw new IllegalArgumentException("invalid UTF-16",e);}
    }
    private static String digest(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
