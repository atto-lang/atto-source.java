package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Full-width actual checked JVM guests; not Native Image or placement evidence. */
final class NestedClosureFullI64GuestTest {
    private static final long[] EDGE = {Long.MIN_VALUE, Long.MIN_VALUE+1, -3037000500L,
            -2,-1,0,1,2,3037000500L,Long.MAX_VALUE-1,Long.MAX_VALUE};
    private static final BigInteger MIN=BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX=BigInteger.valueOf(Long.MAX_VALUE);
    private static Engine engine;
    @BeforeAll static void openEngine() { engine=Engine.newBuilder().build(); }
    @AfterAll static void closeEngine() { if(engine!=null)engine.close(); }

    /** Rows from atto-platform-conformance's generator, vendored byte for byte. */
    private static List<String> sharedCorpus() throws Exception {
        String emit="import {nestedCases,sourceFor} from './contracts/nested-closure-checked-v1/corpus.mjs';"
                +"for(const row of nestedCases())for(const profile of ['direct-angle','direct-bullet'])"
                +"console.log([row.id+'-'+profile,row.expected.outcome==='trap'?'trap':row.expected.value,"
                +"sourceFor(row,profile)].join('\\t'));";
        Process node=new ProcessBuilder("node","--input-type=module","-e",emit)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String out=new String(node.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0,node.waitFor(),"shared corpus generator failed");
        return out.lines().toList();
    }

    @TestFactory Stream<DynamicTest> fullWidthSharedMatrix() throws Exception {
        String corpus=System.getProperty("atto.nested.closure.corpus");
        List<String> rows=corpus!=null?Files.readAllLines(Path.of(corpus)):sharedCorpus();
        List<DynamicTest> tests=new ArrayList<>();
        int values=0,traps=0;
        String[] names={"add","sub","mul"}, symbols={"+","-","*"};
        for(int i=0;i<EDGE.length;i++)for(int j=0;j<EDGE.length;j++)
            for(int op=0;op<3;op++)for(int depth=1;depth<=4;depth++){
                BigInteger a=BigInteger.valueOf(EDGE[i]), b=BigInteger.valueOf(EDGE[j]);
                boolean overflow=false;
                String term=Long.toString(EDGE[i]);
                for(int d=0;d<depth;d++) {
                    term="f("+term+")";
                    if(!overflow){
                        a=switch(op){case 0->a.add(b);case 1->a.subtract(b);default->a.multiply(b);};
                        overflow=a.compareTo(MIN)<0||a.compareTo(MAX)>0;
                    }
                }
                final String expected=overflow?"trap":a.toString();
                for(String profile:List.of("direct-angle","direct-bullet")){
                    String id=i+"-"+j+"-"+names[op]+"-"+depth+"-"+profile;
                    String prefix=profile.equals("direct-angle")?"<int>":"int •";
                    String guest="pub fnc main():int{const offset = "+EDGE[j]+"; const f = "+
                            prefix+" |int x| -> x"+symbols[op]+"offset; return "+term+";}";
                    assertEquals(id+"\t"+expected+"\t"+guest,rows.get(tests.size()),"independent shared corpus match");
                    if(overflow)traps++;else values++;
                    tests.add(DynamicTest.dynamicTest(id,()->{
                        for(int repetition=0;repetition<2;repetition++){
                            Source source=Source.newBuilder(OresLanguage.ID,guest,id+".atto")
                                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build();
                            try(Context ctx=Context.newBuilder(OresLanguage.ID)
                                    .engine(engine).allowAllAccess(false).build()){
                                if(expected.equals("trap")){
                                    PolyglotException e=assertThrows(PolyglotException.class,()->ctx.eval(source),id);
                                    assertTrue(e.getMessage().contains("ORES_I64_OVERFLOW"),e::getMessage);
                                } else {
                                    var value=ctx.eval(source);
                                    assertTrue(value.fitsInLong(),id);
                                    assertEquals(Long.parseLong(expected),value.asLong(),id);
                                }
                            }
                        }
                    }));
                }
            }
        assertEquals(2904,rows.size());assertEquals(2904,tests.size());
        assertEquals(1622,values);assertEquals(1282,traps);
        return tests.stream();
    }

    @TestFactory Stream<DynamicTest> nestedOperandIdentity() {
        String[][] cases = {
            {"right-nested", "const f = <int> |int x,int y| -> x-y; return f(50,f(11,3));", "42"},
            {"weighted-right", "const f = int • |int x,int y| -> x*2-y; return f(25,f(6,4));", "42"},
            {"both-nested", "const f = <int> |int x,int y| -> x-y; return f(f(70,20),f(15,7));", "42"},
            {"shadow-right", "const x = 99; const f = <int> |int x,int y| -> x-y; return f(53,f(17,6));", "42"},
            {"right-capture", "const bias = 3; const f = int • |int x,int y| -> x-y+bias; return f(f(50,4),10);", "42"},
            {"right-overflow", "const f = <int> |int x,int y| -> x-y; return f(42,f(9223372036854775807,-1));", "trap"}
        };
        return Stream.of(cases).map(row -> DynamicTest.dynamicTest(row[0], () -> {
            for (int repetition=0; repetition<2; repetition++) {
                Source source=Source.newBuilder(OresLanguage.ID,"pub fnc main():int{"+row[1]+"}",row[0]+".atto")
                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build();
                try(Context ctx=Context.newBuilder(OresLanguage.ID).engine(engine).allowAllAccess(false).build()) {
                    if(row[2].equals("trap")) {
                        PolyglotException e=assertThrows(PolyglotException.class,()->ctx.eval(source));
                        assertTrue(e.getMessage().contains("ORES_I64_OVERFLOW"),e::getMessage);
                    } else {
                        var value=ctx.eval(source);
                        assertTrue(value.fitsInLong());
                        assertEquals(42L,value.asLong());
                    }
                }
            }
        }));
    }
}
