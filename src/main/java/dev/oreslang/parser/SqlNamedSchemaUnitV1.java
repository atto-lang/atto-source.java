package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlNamedSchemaExportV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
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
import java.util.Map;
import java.util.regex.Pattern;

/** Restricted named-schema source unit, not a general AttoLang parser. */
public final class SqlNamedSchemaUnitV1 {
    private SqlNamedSchemaUnitV1() { }
    private static final String WS="[ \\t\\r\\n]*";
    private static final Pattern HEADER=Pattern.compile("sql<"+WS+"schema"+WS+"="+WS+"([a-z_][a-z0-9_]{0,127})"+WS+"(?:,"+WS+"trim"+WS+"="+WS+"(true|false)"+WS+")?>");
    public static List<SqlCheckedStringExportV1.Checked> export(Path destination,String pkg,String path,byte[] source,
            Map<String,List<SqlQueryCheckerV1.Table>> schemas)throws IOException {
        if(source==null || source.length>65536)throw new IllegalArgumentException("source budget");
        byte[] bytes=source.clone();String text;
        try{text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();}
        catch(CharacterCodingException e){throw new IllegalArgumentException("source UTF-8",e);}
        SourceAdmissionV1.validate(text);
        var result=checkFrom(pkg,path,bytes,text,0,schemas);
        CheckedStringBundleV1.publishDescribed(destination,result.entries());
        return result.checked();
    }
    /** Complete restricted source unit with local schema declarations. */
    public static List<SqlCheckedStringExportV1.Checked> exportDeclared(Path destination,String pkg,String path,byte[] source)throws IOException {
        var result=checkDeclared(pkg,path,source);
        CheckedStringBundleV1.publishDescribed(destination,result.entries());
        return result.checked();
    }
    /** Recheck the complete restricted unit without relying on exported artifacts. */
    public static SqlNamedSchemaExportV1.CheckedCensus checkDeclared(String pkg,String path,byte[] source) {
        if(source==null || source.length>65536)throw new IllegalArgumentException("source budget");
        byte[] bytes=source.clone();String text;
        try{text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();}
        catch(CharacterCodingException e){throw new IllegalArgumentException("source UTF-8",e);}
        SourceAdmissionV1.validate(text);
        var prefix=SqlSchemaDeclarationsV1.parse(text);
        return checkFrom(pkg,path,bytes,text,prefix.next(),prefix.schemas());
    }
    private static SqlNamedSchemaExportV1.CheckedCensus checkFrom(String pkg,String path,byte[] bytes,String text,int startOffset,
            Map<String,List<SqlQueryCheckerV1.Table>> schemas) {
        var identity=new SqlSourceCensusV1.Source(pkg,path,bytes);
        var census=new ArrayList<SqlNamedSchemaExportV1.Literal>();
        var header=HEADER.matcher(text);
        int cursor=startOffset,offset=text.substring(0,startOffset).getBytes(StandardCharsets.UTF_8).length;
        while(cursor<text.length()) {
            while(cursor<text.length() && space(text.charAt(cursor))){cursor++;offset++;}
            if(cursor==text.length())break;
            int start=cursor;
            if(census.size()>=4096 || !header.region(cursor,text.length()).lookingAt())throw new IllegalArgumentException("schema header");
            String schema=header.group(1);boolean trim="true".equals(header.group(2));
            cursor=header.end();
            String payload;
            if(PipeTemplateText.hasOpener(text,cursor)) {
                // Preserve the exact source occurrence, and never stringify holes.
                var span=PipeTemplateText.scan(text,cursor);
                payload=span.value();cursor=span.end();
            } else {
                int quote=cursor;
                while(quote<text.length() && text.charAt(quote)=='|')quote++;
                if(quote==text.length())throw new IllegalArgumentException("literal opener");
                char q=text.charAt(quote);
                if(q!='\'' && q!='"' && (quote==cursor || q!=0x60))throw new IllegalArgumentException("literal opener");
                if(quote>cursor){var span=RawStringFence.scan(text,cursor,quote);payload=text.substring(span.payloadStart(),span.payloadEnd());cursor=span.end();}
                else{
                    int body=++cursor;
                    while(cursor<text.length() && text.charAt(cursor)!=q){if(text.charAt(cursor)=='\\')throw new IllegalArgumentException("ordinary escapes unsupported");cursor++;}
                    if(cursor==text.length())throw new IllegalArgumentException("unterminated literal");
                    payload=text.substring(body,cursor++);
                }
            }
            int end=offset+text.substring(start,cursor).getBytes(StandardCharsets.UTF_8).length;
            census.add(new SqlNamedSchemaExportV1.Literal(identity.identity(offset,end),schema,payload,trim));offset=end;
            while(cursor<text.length() && space(text.charAt(cursor))){cursor++;offset++;}
            if(cursor==text.length() || text.charAt(cursor)!=';')throw new IllegalArgumentException("semicolon");cursor++;offset++;
        }
        return SqlNamedSchemaExportV1.check(schemas,census);
    }
    private static boolean space(char c){return c==' '||c=='\t'||c=='\r'||c=='\n';}
}
