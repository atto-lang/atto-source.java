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

final class ScalarBlockSourceStackTest {
    @TempDir Path temp;
    private static final String ENTRY="src/main.atto";
    private static final long[] EDGES={Long.MIN_VALUE,Long.MIN_VALUE+1,-1,0,1,Long.MAX_VALUE-1,Long.MAX_VALUE};
    private static String emit(String source,int arity){
        return LinkedScalarGuestC.emitStackFunction(Map.of(ENTRY,source),ENTRY,"evaluate",arity);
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
                    +"do if x "+op+" y then return y-x; else return x+y; fi }";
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
                    long result=(test(op,a,b)?y.subtract(x):x.add(y)).longValueExact();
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
        System.out.println("SCALAR_SOURCE_STACK_BRANCH_PASS outcomes=588");
    }
    @Test void deadCheckedInitializerStillTrapsAndOutputIsUnchanged()throws Exception{
        String c=emit("pub fnc evaluate(int a): int { const int ignored = a+1; return 17; }",1);
        String driver=c+"\n#include <stdio.h>\n#include <inttypes.h>\nint main(void){int64_t out=99; int status=atto_block_guest(&out,INT64_MAX); printf(\"%d:%\" PRId64 \"\\n\",status,out); status=atto_block_guest(&out,1); printf(\"%d:%\" PRId64 \"\\n\",status,out);return 0;}\n";
        for(String cc:List.of("gcc","clang")){
            Path dir=Files.createTempDirectory(temp,cc);Files.writeString(dir.resolve("guest.c"),driver);
            run(dir,List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"));
            assertEquals("70:99\n0:17\n",run(dir,List.of("./guest")));
        }
    }
    @Test void closedProfileDoesNotSilentlyFallBack(){
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return a/2; }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return evaluate(a); }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return helper(a); } pub fnc helper(int a): int { return a; }",1));
        assertThrows(IllegalArgumentException.class,()->emit("pub fnc evaluate(int a): int { return a; }",2));
        assertThrows(IllegalArgumentException.class,()->emit("fnc evaluate(int a): int { return a; }",1));
        String many="pub fnc evaluate(int a,int b,int c,int d,int e,int f,int g,int h): int { const int x = a+1; do if a eq b then return a+b+c+d+e+f+g+h+x; else return 0; fi }";
        var rejected=assertThrows(IllegalArgumentException.class,()->emit(many,8));
        assertTrue(rejected.getMessage().contains("edge capture budget"),rejected::getMessage);
    }
}
