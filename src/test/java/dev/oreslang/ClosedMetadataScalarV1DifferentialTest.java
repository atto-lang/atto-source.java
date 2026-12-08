package dev.oreslang;

import dev.oreslang.compiler.ClosedMetadataScalarV1;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Optional shared-corpus adapter. Only an explicit corpus run is a parity receipt. */
final class ClosedMetadataScalarV1DifferentialTest {
    @Test void exactSharedCorpus() throws Exception {
        String location=System.getProperty("atto.metadata.corpus");
        assumeTrue(location!=null,"explicit shared-corpus path required; not a qualification");
        byte[] bytes=Files.readAllBytes(Path.of(location));
        assertTrue(bytes.length>0 && bytes.length<=256*1024);
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertEquals(System.getProperty("atto.metadata.corpus.sha256"),digest,"exact exported corpus");
        String corpus=new String(bytes,StandardCharsets.US_ASCII);
        assertTrue(corpus.endsWith("\n"));
        assertFalse(corpus.contains("\r"));
        var seen=new HashSet<String>();
        int executions=0,rejections=0,traps=0;
        for(String row:corpus.substring(0,corpus.length()-1).split("\n",-1)){
            String[] cells=row.split("\t",-1);
            assertEquals(3,cells.length);
            String id=cells[0],want=cells[1];
            assertTrue(id.matches("[a-z0-9-]+")&&seen.add(id),"invalid or duplicate fixture ID "+id);
            assertTrue(want.matches("reject|trap|0|-?[1-9][0-9]*"),id);
            byte[] sourceBytes=Base64.getDecoder().decode(cells[2]);
            assertEquals(cells[2],Base64.getEncoder().encodeToString(sourceBytes),id);
            assertTrue(sourceBytes.length>0&&sourceBytes.length<=4096,id);
            String source=new String(sourceBytes,StandardCharsets.UTF_8);
            assertArrayEquals(sourceBytes,source.getBytes(StandardCharsets.UTF_8),id);
            if(want.equals("reject")){
                assertThrows(IllegalArgumentException.class,()->ClosedMetadataScalarV1.lowerToCheckedSource(source),id);
                rejections++;
                continue;
            }
            assertNotNull(ClosedMetadataScalarV1.check(source),id);
            String ordinary=ClosedMetadataScalarV1.lowerToCheckedSource(source);
            try(Context c=Context.newBuilder("ores").allowAllAccess(false).build()){
                if(want.equals("trap")){
                    PolyglotException ex=assertThrows(PolyglotException.class,()->c.eval("ores",ordinary),id);
                    assertTrue(ex.getMessage().contains("ORES_I64_OVERFLOW"),()->id+": "+ex.getMessage());
                    traps++;
                }else{
                    var value=c.eval("ores",ordinary);
                    assertTrue(value.fitsInLong(),id);
                    assertEquals(Long.parseLong(want),value.asLong(),id);
                }
                executions++;
            }
        }
        assertEquals(90,seen.size(),"pinned corpus cardinality");
        assertEquals(77,executions);
        assertEquals(13,rejections);
        assertTrue(traps>0);
        System.out.printf("METADATA_JAVA_DIFFERENTIAL cases=%d executions=%d rejections=%d traps=%d sha256=%s%n",
                seen.size(),executions,rejections,traps,digest);
    }
}
