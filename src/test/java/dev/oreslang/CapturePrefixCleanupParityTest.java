package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Test;
import dev.oreslang.parser.Parser;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Same source matrix and independent trace oracle as Rust #1561; JVM only. */
final class CapturePrefixCleanupParityTest {
    @TestFactory Stream<DynamicTest> capturePrefixes() {
        List<DynamicTest> tests=new ArrayList<>();
        int failed=0,complete=0;
        for(String mode:List.of("raise","throw"))
            for(int n=1;n<=4;n++)for(int fail=0;fail<=n;fail++)for(int old=0;old<=2;old++){
                List<String> args=new ArrayList<>(),prints=new ArrayList<>(),values=new ArrayList<>(),prior=new ArrayList<>();
                for(int i=0;i<n;i++){args.add("int a"+i);prints.add("stdio.println(a"+i+");");values.add("capture("+i+")");}
                for(int i=0;i<old;i++)prior.add("defer { stdio.println("+(100+i)+"); };");
                String guest="fnc capture(int n): int {\n"+
                    "    stdio.println(n);\n"+
                    "    if n eq "+fail+" then "+mode+" Error(\"capture\"); fi\n"+
                    "    return n + 9007199254740993;\n"+
                    "  }\n"+
                    "  pub fnc main(): int {\n"+
                    "    recover |err, cursor| -> { stdio.println(err.message); return 42; };\n"+
                    "    "+String.join("\n",prior)+"\n"+
                    "    defer (|"+String.join(", ",args)+"| -> _ -> { "+String.join(" ",prints)+" })("+String.join(",",values)+");\n"+
                    "    stdio.println(777);\n"+
                    "    return 7;\n"+
                    "  }";
                List<String> lines=new ArrayList<>();
                for(int i=0;i<Math.min(n,fail+1);i++)lines.add(Integer.toString(i));
                if(fail==n){lines.add("777");for(int i=0;i<n;i++)lines.add(Long.toString(9007199254740993L+i));}
                for(int i=old-1;i>=0;i--)lines.add(Integer.toString(100+i));
                if(fail<n)lines.add("capture");
                String expected=String.join("\n",lines)+"\n";
                long want=fail<n?42L:7L;
                if(fail<n)failed++;else complete++;
                String id=mode+"-"+n+"-"+fail+"-"+old;
                tests.add(DynamicTest.dynamicTest(id,()->{
                    try(Engine engine=Engine.newBuilder().build()){
                        for(int repeat=0;repeat<2;repeat++){
                            ByteArrayOutputStream out=new ByteArrayOutputStream();
                            Source src=Source.newBuilder(OresLanguage.ID,guest,id+".atto")
                                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build();
                            try(Context ctx=Context.newBuilder(OresLanguage.ID).engine(engine)
                                    .allowAllAccess(false).out(out).build()){
                                var result=ctx.eval(src);
                                assertTrue(result.fitsInLong(),id);
                                assertEquals(want,result.asLong(),id);
                                assertEquals(expected,out.toString(StandardCharsets.UTF_8),id);
                            }
                        }
                    }
                }));
            }
        assertEquals(84,tests.size());assertEquals(60,failed);assertEquals(24,complete);
        return tests.stream();
    }
    @Test void directCleanupSpellingsNormalizeToSameExecution() throws Exception {
        for(String registration:List.of("defer { stdio.println(7); };",
                "defer _ -> { stdio.println(7); };", "defer || -> { stdio.println(7); };")){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            String guest="pub fnc main(): int { "+registration+" return 42; }";
            try(Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()){
                var result=ctx.eval(Source.newBuilder(OresLanguage.ID,guest,"cleanup.atto")
                        .mimeType(OresLanguage.MIME_TYPE).cached(false).build());
                assertEquals(42L,result.asLong());assertEquals("7\n",out.toString(StandardCharsets.UTF_8));
            }
        }
    }
    @Test void underscoreShorthandDoesNotEscapeRegistrationContext() {
        assertThrows(IllegalArgumentException.class,()->Parser.parse(
            "pub fnc main(): int { val callback = _ -> { stdio.println(7); }; return 42; }"));
    }
}
