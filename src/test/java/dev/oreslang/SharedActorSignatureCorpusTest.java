package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorContractSignatureWitness;
import dev.oreslang.types.ActorReceiverBinder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Opt-in exact external fixture adapter; never certifies executable actor bodies. */
@EnabledIfEnvironmentVariable(named = "ATTO_SHARED_SIGNATURE_CORPUS", matches = ".+")
final class SharedActorSignatureCorpusTest {
    private static final JsonFactory JSON = new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> SOURCE_PATHS = Set.of(
            "src/actor.atto", "src/contract.atto", "src/method.atto");
    private record Vector(String id, String stage, String expect, Map<String,String> units,
                          boolean bodyCertified, boolean runtimeAuthority) {}

    private static String string(JsonParser p) throws Exception {
        assertEquals(JsonToken.VALUE_STRING, p.currentToken());
        return p.getText();
    }
    private static boolean bool(JsonParser p) {
        assertTrue(p.currentToken() == JsonToken.VALUE_TRUE || p.currentToken() == JsonToken.VALUE_FALSE);
        return p.currentToken() == JsonToken.VALUE_TRUE;
    }
    private static Vector decode(String line) throws Exception {
        try (JsonParser p = JSON.createParser(line)) {
            assertEquals(JsonToken.START_OBJECT,p.nextToken());
            String id=null, stage=null, expect=null;
            Map<String,String> units=null;
            Boolean body=null, runtime=null;
            Set<String> keys = new HashSet<>();
            while (p.nextToken()!=JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME,p.currentToken());
                String key=p.currentName();
                assertTrue(keys.add(key),"duplicate key");
                assertNotNull(p.nextToken());
                switch(key) {
                    case "id" -> id=string(p);
                    case "stage" -> stage=string(p);
                    case "expect" -> expect=string(p);
                    case "bodyCertified" -> body=bool(p);
                    case "runtimeAuthority" -> runtime=bool(p);
                    case "required","actual" -> {
                        assertEquals(JsonToken.START_OBJECT,p.currentToken());
                        p.skipChildren();
                    }
                    case "sourceUnits" -> {
                        assertEquals(JsonToken.START_OBJECT,p.currentToken());
                        units=new TreeMap<>();
                        while(p.nextToken()!=JsonToken.END_OBJECT) {
                            assertEquals(JsonToken.FIELD_NAME,p.currentToken());
                            String name=p.currentName();
                            assertTrue(SOURCE_PATHS.contains(name),name);
                            assertEquals(JsonToken.VALUE_STRING,p.nextToken());
                            assertNull(units.put(name,p.getText()),name);
                        }
                    }
                    default -> fail("unexpected fixture key: "+key);
                }
            }
            assertNull(p.nextToken(),"trailing JSON");
            assertEquals(Set.of("id","stage","expect","required","actual","sourceUnits",
                    "bodyCertified","runtimeAuthority"),keys);
            assertNotNull(id); assertNotNull(stage); assertNotNull(expect); assertNotNull(units);
            assertNotNull(body); assertNotNull(runtime);
            assertEquals(SOURCE_PATHS,units.keySet());
            return new Vector(id,stage,expect,Map.copyOf(units),body,runtime);
        }
    }
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test void executeExactPortableSourceUnits() throws Exception {
        Path corpus=Path.of(System.getenv("ATTO_SHARED_SIGNATURE_CORPUS"));
        String expectedHash=System.getenv("ATTO_SHARED_SIGNATURE_CORPUS_SHA256");
        assertNotNull(expectedHash,"pin corpus digest");
        assertTrue(expectedHash.matches("[0-9a-f]{64}"),"invalid corpus digest");
        assertTrue(Files.size(corpus)<=16*1024*1024,"fixture size budget");
        byte[] bytes=Files.readAllBytes(corpus);
        assertEquals(expectedHash,sha256(bytes),"corpus byte identity");
        String input=new String(bytes,StandardCharsets.UTF_8);
        assertArrayEquals(bytes,input.getBytes(StandardCharsets.UTF_8),"strict UTF-8 round trip");
        assertTrue(input.endsWith("\n"),"expected complete JSONL stream");
        var lines=input.split("\n",-1);
        assertEquals(3970,lines.length);
        Set<String> ids=new HashSet<>();
        int accepted=0,rejected=0,authorityDenied=0;
        for (int i=0;i<lines.length-1;i++) {
            Vector v=decode(lines[i]);
            assertEquals(String.format(Locale.ROOT,"scalar-signature-%02d-%02d",i/63,i%63),v.id());
            assertTrue(ids.add(v.id()));
            assertEquals("static_signature",v.stage());
            assertFalse(v.bodyCertified()); assertFalse(v.runtimeAuthority());
            // Parse the supplied strings verbatim; a parse error is never counted
            // as a successful signature rejection.
            Map<String,Ast.Program> units=new TreeMap<>();
            for(var entry:v.units().entrySet())
                units.put(entry.getKey(),assertDoesNotThrow(()->Parser.parse(entry.getValue()),v.id()));
            if(v.expect().equals("accept_metadata_only")) {
                var receipt=assertDoesNotThrow(()->ActorContractSignatureWitness.verify("portable-fixture",units),v.id());
                var key=new ActorContractSignatureWitness.ActorKey("portable-fixture","billing","Worker");
                assertEquals(Set.of(key),receipt.actors().keySet(),v.id());
                var method=receipt.actors().get(key).getFirst();
                assertEquals(1,receipt.actors().get(key).size());
                assertEquals("src/actor.atto",method.actorUnit());
                assertEquals("src/contract.atto",method.contractUnit());
                assertEquals("src/method.atto",method.methodUnit());
                assertEquals("WorkerApi",method.contract());
                assertEquals("ping",method.method());
                accepted++;
            } else {
                assertEquals("reject",v.expect(),v.id());
                var error=assertThrows(IllegalArgumentException.class,
                        ()->ActorContractSignatureWitness.verify("portable-fixture",units),v.id());
                assertTrue(error.getMessage().startsWith("ACTOR_CONTRACT_SIGNATURE:"),error::getMessage);
                assertTrue(error.getMessage().contains("signature mismatch")
                        || error.getMessage().contains("missing actor contract implementation"),error::getMessage);
                rejected++;
            }
            var denial=assertThrows(IllegalArgumentException.class,
                    ()->ActorReceiverBinder.bindSourceSet("portable-fixture",units),v.id());
            assertTrue(denial.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"),denial::getMessage);
            authorityDenied++;
        }
        assertEquals(3969,ids.size()); assertEquals(63,accepted);
        assertEquals(3906,rejected); assertEquals(3969,authorityDenied);
        assertEquals(expectedHash,sha256(Files.readAllBytes(corpus)),"fixture unchanged");
        System.out.printf(Locale.ROOT,"SHARED_ACTOR_SIGNATURE_CORPUS sha256=%s cases=%d accepted=%d rejected=%d binderDenied=%d%n",
                expectedHash,ids.size(),accepted,rejected,authorityDenied);
    }
}
