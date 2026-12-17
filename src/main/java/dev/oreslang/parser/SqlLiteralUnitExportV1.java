package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import dev.oreslang.compiler.sql.SqlCheckedStringExportV1;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Restricted source unit: zero or more sql<> literals terminated by semicolons.
 * Resolved schema is supplied externally. Not the general AttoLang parser.
 * Other option spellings are rejected until export binds their semantics.
 */
public final class SqlLiteralUnitExportV1 {
    private SqlLiteralUnitExportV1() { }
    public static List<SqlCheckedStringExportV1.Checked> export(Path destination, String pkg, String path,
            byte[] source, List<SqlQueryCheckerV1.Table> schema) throws IOException {
        if (source == null || source.length > 65536) throw new IllegalArgumentException("source budget");
        byte[] snapshot = source.clone();
        String text;
        try { text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(snapshot)).toString(); }
        catch (CharacterCodingException e) { throw new IllegalArgumentException("source UTF-8",e); }
        SourceAdmissionV1.validate(text);
        var identity = new SqlSourceCensusV1.Source(pkg,path,snapshot);
        var literals = new ArrayList<SqlSourceCensusV1.Literal>();
        int cursor=0, offset=0;
        while (cursor<text.length()) {
            int start=cursor;
            while(start<text.length() && space(text.charAt(start))) start++;
            offset+=start-cursor; // admitted whitespace is ASCII
            if(start==text.length()) break;
            if(literals.size()>=4096 || !text.startsWith("sql<>",start)) throw new IllegalArgumentException("expected sql<> literal");
            var parsed=ConfiguredSqlLiteralV1.parse(text,start+3);
            int end=parsed.next();
            int endByte=offset+text.substring(start,end).getBytes(StandardCharsets.UTF_8).length;
            literals.add(new SqlSourceCensusV1.Literal(offset,endByte,parsed.payload()));
            cursor=end;offset=endByte;
            while(cursor<text.length() && space(text.charAt(cursor))) { cursor++;offset++; }
            if(cursor==text.length() || text.charAt(cursor)!=';') throw new IllegalArgumentException("expected semicolon");
            cursor++;offset++;
        }
        return SqlSourceCensusV1.publish(destination,schema,identity,literals);
    }
    private static boolean space(char c) { return c==' ' || c=='\t' || c=='\r' || c=='\n'; }
}
