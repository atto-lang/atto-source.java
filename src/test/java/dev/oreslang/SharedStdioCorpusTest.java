package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import dev.oreslang.compiler.OresCompiler;

final class SharedStdioCorpusTest {
    record Vector(String id, String source, String hex, int exit) {}
    private static List<Vector> readVectors(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_ARRAY,p.currentToken());
        var rows=new ArrayList<Vector>();
        while(p.nextToken()!=JsonToken.END_ARRAY){
            assertEquals(JsonToken.START_OBJECT,p.currentToken());
            String id=null,source=null,hex=null;
            int exit=-1;
            while(p.nextToken()!=JsonToken.END_OBJECT){
                String field=p.currentName();p.nextToken();
                switch(field){
                    case "id" -> id=p.getText();
                    case "source" -> source=p.getText();
                    case "stdout_utf8_hex" -> hex=p.getText();
                    case "exit_code" -> exit=p.getIntValue();
                    default -> p.skipChildren();
                }
            }
            assertNotNull(id);assertNotNull(source);
            rows.add(new Vector(id,source,hex,exit));
        }
        return rows;
    }
    @Test void exactSharedCorpus() throws Exception {
        String filename=System.getenv("ATTO_SHARED_STDIO_CORPUS");
        assertNotNull(filename,"canonical corpus required");
        byte[] raw=Files.readAllBytes(Path.of(filename));
        var sha=MessageDigest.getInstance("SHA-1");
        sha.update(("blob "+raw.length+"\0").getBytes(StandardCharsets.UTF_8));
        assertEquals("5576bb41898bcad07854216ce9b06f91dc800c76",HexFormat.of().formatHex(sha.digest(raw)));
        List<Vector> positive=null,negative=null;
        try(var p=new JsonFactory().createParser(raw)){
            assertEquals(JsonToken.START_OBJECT,p.nextToken());
            while(p.nextToken()!=JsonToken.END_OBJECT){
                String field=p.currentName();p.nextToken();
                if(field.equals("positive"))positive=readVectors(p);
                else if(field.equals("negative"))negative=readVectors(p);
                else p.skipChildren();
            }
        }
        assertNotNull(positive);assertNotNull(negative);
        assertEquals(41,positive.size());assertEquals(3,negative.size());
        int passed=0,rejected=0;
        for(var v:positive){
            var out=new ByteArrayOutputStream();
            var source=Source.newBuilder(OresLanguage.ID,v.source(),v.id()+".ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
            try(var context=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()){
                var result=context.eval(source);
                assertTrue(result.fitsInLong(),v.id()+" guest return");
                assertEquals(v.exit(),result.asLong(),v.id());
            }
            assertEquals(v.hex(),HexFormat.of().formatHex(out.toByteArray()),v.id());
            passed++;
        }
        for(var v:negative){
            assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheck(v.source()),v.id());
            rejected++;
        }
        System.out.println("JAVA_SHARED_STDIO_RECEIPT positive="+passed+" negative="+rejected+" failures=0 scope=JVM-bytes-and-result;record-boundaries-unobserved");
    }
}
