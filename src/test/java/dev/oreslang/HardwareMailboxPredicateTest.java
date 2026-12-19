package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.core.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(120)
final class HardwareMailboxPredicateTest {
    private static Map<String,Object> object(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_OBJECT,p.currentToken());
        Map<String,Object> result=new LinkedHashMap<>();
        while(p.nextToken()!=JsonToken.END_OBJECT){
            assertEquals(JsonToken.FIELD_NAME,p.currentToken());
            String key=p.currentName();
            assertFalse(result.containsKey(key));
            p.nextToken();result.put(key,value(p));
        }
        return result;
    }
    private static Object value(JsonParser p) throws Exception {
        return switch(p.currentToken()){
            case START_OBJECT -> object(p);
            case START_ARRAY -> {
                List<Object> list=new ArrayList<>();
                while(p.nextToken()!=JsonToken.END_ARRAY)list.add(value(p));
                yield list;
            }
            case VALUE_STRING -> p.getText();
            case VALUE_NUMBER_INT -> p.getIntValue();
            default -> throw new IllegalArgumentException("unexpected JSON token");
        };
    }
    @SuppressWarnings("unchecked")
    @Test void canonicalCorpusExecutesInActualGuest() throws Exception {
        byte[] bytes=Files.readAllBytes(Path.of("tests/fixtures/hardware-mailbox-predicate-v1.json"));
        MessageDigest digest=MessageDigest.getInstance("SHA-1");
        digest.update(("blob "+bytes.length+"\0").getBytes(StandardCharsets.UTF_8));
        assertEquals("97b232054b6c68675c1fe49a293754ff46f0a0b5",HexFormat.of().formatHex(digest.digest(bytes)));
        Map<String,Object> corpus;
        try(JsonParser p=new JsonFactory().createParser(bytes)){
            p.nextToken();corpus=object(p);assertNull(p.nextToken());
        }
        Map<String,Object> formulas=(Map<String,Object>)corpus.get("formulas");
        List<Object> rows=(List<Object>)corpus.get("rows");
        assertEquals(32,rows.size());assertEquals(3,formulas.size());
        StringBuilder guest=new StringBuilder("pub fnc main(): void {\n"),expected=new StringBuilder();
        for(Object row:rows){
            Map<String,Object> entry=(Map<String,Object>)row;
            Map<String,Object> input=(Map<String,Object>)entry.get("inputs"),oracle=(Map<String,Object>)entry.get("expected");
            for(var formula:formulas.entrySet()){
                String expr=(String)formula.getValue();
                for(var v:input.entrySet())expr=expr.replaceAll("\\b"+v.getKey()+"\\b",v.getValue().toString());
                guest.append("stdio.stdout.write(").append(expr).append(");\n");
                expected.append(oracle.get(formula.getKey()));
            }
        }
        guest.append("return; }");
        assertEquals(96,expected.length());
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        try(Context context=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(output).build()){
            context.eval(Source.newBuilder(OresLanguage.ID,guest.toString(),"mailbox-predicate.atto").mimeType(OresLanguage.MIME_TYPE).buildLiteral());
        }
        String actual=output.toString(StandardCharsets.UTF_8);
        assertEquals(expected.toString(),actual);
        assertThrows(AssertionError.class,()->assertEquals((expected.charAt(0)=='0'?"1":"0")+expected.substring(1),actual));
        System.out.println("HARDWARE_MAILBOX_JAVA_GUEST_PASS cases=96 mutant=1");
    }
}
