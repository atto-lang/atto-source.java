package dev.oreslang.compiler.sql;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Canonical, inert descriptor of a checked SQL query. Not execution evidence. */
public final class SqlCheckedMetadataV1 {
    private SqlCheckedMetadataV1() { }
    public static byte[] encode(SqlQueryCheckerV1.CheckedQuery query) {
        var params = List.copyOf(query.params());
        var columns = List.copyOf(query.columns());
        var out = new ByteArrayOutputStream();
        field(out,"atto.sql.checked-metadata.v1");
        field(out,query.sql()); field(out,query.mutates()?"1":"0");
        field(out,Integer.toString(params.size()));
        for (var p:params) { field(out,p.name()); field(out,p.type().name()); field(out,p.nullable()?"1":"0"); }
        field(out,Integer.toString(columns.size()));
        for (var c:columns) { field(out,c.name()); field(out,c.type().name()); field(out,c.nullable()?"1":"0"); }
        return out.toByteArray();
    }
    private static void field(ByteArrayOutputStream out,String value) {
        if (value == null || value.indexOf('\0') >= 0) throw new IllegalArgumentException("invalid field");
        try {
            ByteBuffer buf=StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
            if (buf.remaining()>262144 || (long)out.size()+buf.remaining()+12>1048576) throw new IllegalArgumentException("descriptor budget");
            byte[] bytes=new byte[buf.remaining()];buf.get(bytes);
            out.writeBytes((bytes.length+":").getBytes(StandardCharsets.US_ASCII));out.writeBytes(bytes);
        } catch (CharacterCodingException e) { throw new IllegalArgumentException("invalid UTF-16",e); }
    }
}
