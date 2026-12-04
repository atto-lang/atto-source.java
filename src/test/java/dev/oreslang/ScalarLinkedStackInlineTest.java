package dev.oreslang;

import dev.oreslang.compiler.LinkedScalarGuestC;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ScalarLinkedStackInlineTest {
    @TempDir Path temp;
    private static final String ENTRY="src/main.atto";
    private static final long[] EDGES={Long.MIN_VALUE,Long.MIN_VALUE+1,-1,0,1,Long.MAX_VALUE-1,Long.MAX_VALUE};
    private static String emit(String source,int arity){
        return LinkedScalarGuestC.emitLinkedStackFunction(Map.of(ENTRY,
                "import fnc {bump,drop} from \"./helper.atto\"; "+source,
                "src/helper.atto","pub fnc bump(int x): int { return x+1; } pub fnc drop(int x): int { return x-1; }"),
                ENTRY,"evaluate",arity);
    }
    private static String literal(long v){return v==Long.MIN_VALUE?"INT64_MIN":v<0?"(-INT64_C("+(-v)+"))":"INT64_C("+v+")";}
    private String run(Path dir,List<String> command)throws Exception{
        Path log=dir.resolve("log");var p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)){p.destroyForcibly();fail("process timeout");}
        String out=Files.readString(log);assertEquals(0,p.exitValue(),out);return out;
    }
    private static boolean test(String op,long a,long b){return switch(op){
        case "eq"->a==b;case "neq"->a!=b;case "<"->a<b;case "<="->a<=b;case ">"->a>b;case ">="->a>=b;
        default->throw new AssertionError(op);
    };}
    @Test void actualSourceNativeBranchAndTrapRefinement()throws Exception{
        int outcomes=0;
        for(String op:List.of("eq","neq","<","<=",">",">=")){
            String source="pub fnc evaluate(int a,int b): int { const int x = a+0; const int y = b+0; "
                    +"do if x "+op+" y then return bump(x); else return drop(y); fi }";
            String c=emit(source,2);
            assertEquals(c,emit(source,2));
            assertTrue(c.contains("atto_block_guest"));
            assertFalse(c.contains("malloc("));
            var driver=new StringBuilder(c).append("#include <stdio.h>\n#include <inttypes.h>\nint main(void) { int64_t out; int status;\n");
            var expected=new StringBuilder();
            for(long a:EDGES)for(long b:EDGES){
                driver.append("out=99; status=atto_block_guest(&out,").append(literal(a)).append(",").append(literal(b)).append("); printf(\"%d:%\" PRId64 \"\\n\",status,out);\n");
                try{
                    var x=BigInteger.valueOf(a);var y=BigInteger.valueOf(b);
                    long result=(test(op,a,b)?x.add(BigInteger.ONE):y.subtract(BigInteger.ONE)).longValueExact();
                    expected.append("0:").append(result).append('\n');
                }catch(ArithmeticException ex){expected.append("70:99\n");}
            }
            driver.append("return 0;}\n");
            for(String cc:List.of("gcc","clang")){
                Path dir=Files.createTempDirectory(temp,cc);Files.writeString(dir.resolve("guest.c"),driver);
                run(dir,List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"));
                assertEquals(expected.toString(),run(dir,List.of("./guest")));outcomes+=49;
            }
        }
        assertEquals(588,outcomes);
        System.out.println("SCALAR_LINKED_STACK_BRANCH_PASS outcomes=588");
    }
    @Test void deadCheckedInitializerStillTrapsAndOutputIsUnchanged()throws Exception{
        String c=emit("pub fnc evaluate(int a): int { const int ignored = bump(a); return 17; }",1);
        String driver=c+"\n#include <stdio.h>\n#include <inttypes.h>\nint main(void){int64_t out=99; int status=atto_block_guest(&out,INT64_MAX); printf(\"%d:%\" PRId64 \"\\n\",status,out); status=atto_block_guest(&out,1); printf(\"%d:%\" PRId64 \"\\n\",status,out);return 0;}\n";
        for(String cc:List.of("gcc","clang")){
            Path dir=Files.createTempDirectory(temp,cc);Files.writeString(dir.resolve("guest.c"),driver);
            run(dir,List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"));
            assertEquals("70:99\n0:17\n",run(dir,List.of("./guest")));
        }
    }
    @Test void linkedNestedCallsAndAliasedParametersPreserveValues()throws Exception{
        String c=emit("fnc combine(int x,int y): int { return bump(x)-drop(y); } "
                +"pub fnc evaluate(int a,int b): int { const int x = combine(b,a); return combine(x,x); }",2);
        String driver=c+"\n#include <stdio.h>\n#include <inttypes.h>\nint main(void){int64_t out=99; int status=atto_block_guest(&out,4,7); printf(\"%d:%\" PRId64 \"\\n\",status,out); status=atto_block_guest(&out,0,INT64_MAX); printf(\"%d:%\" PRId64 \"\\n\",status,out);return 0;}\n";
        for(String cc:List.of("gcc","clang")){
            Path dir=Files.createTempDirectory(temp,cc);Files.writeString(dir.resolve("guest.c"),driver);
            run(dir,List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"));
            assertEquals("0:2\n70:2\n",run(dir,List.of("./guest")));
        }
    }
    @Test void linkedProfileRejectsUnsupportedAndExcessiveExpansion(){
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return a/2; }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return evaluate(a); }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return choose(a); } fnc choose(int a): int { do if a eq 0 then return 1; else return 2; fi }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return a; }",2));
        var many=new StringBuilder("fnc f0(int x): int { return x+1; } ");
        for(int i=1;i<=9;i++)many.append("fnc f").append(i).append("(int x): int { return f").append(i-1).append("(x)+f").append(i-1).append("(x); } ");
        many.append("pub fnc evaluate(int x): int { return f9(x); }");
        var rejected=assertThrows(IllegalArgumentException.class,()->emit(many.toString(),1));
        assertTrue(rejected.getMessage().contains("expanded arithmetic budget"),rejected::getMessage);
    }
}
