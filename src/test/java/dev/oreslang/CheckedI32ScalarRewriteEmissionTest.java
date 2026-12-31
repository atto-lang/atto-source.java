package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32ScalarRewriteEmissionTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
        new RealtimePrimitiveCompiler.Budget(1000,8);

    @Test
    void typedConstantArithmeticExecutesAndUntypedLiteralPairsAreRejected() throws Exception {
        String[] expressions={"19;23;+","47;5;-","6;7;*","0;2147483647;-"};
        int[] results={42,42,42,-2147483647};
        for(int i=0;i<expressions.length;i++) {
            String[] part=expressions[i].split(";");
            String source="pub fnc main(i32 x): i32 { const i32 left = "+part[0]+"; const i32 right = "
                +part[1]+"; return left "+part[2]+" right; }";
            Path output=root.resolve("fold-"+i);
            CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
            String java=Files.readString(output.resolve("RtPrimitiveModule.java"));
            assertTrue(java.contains("return (left "+part[2]+" right);"),java);
            String untyped="pub fnc main(i32 x): i32 { return "+part[0]+" "+part[2]+" "+part[1]+"; }";
            Path rejected=root.resolve("untyped-"+i);
            assertThrows(IllegalArgumentException.class,
                ()->CheckedI32PrimitiveCompiler.compile(untyped,"main",1,BUDGET,rejected));
            assertFalse(Files.exists(rejected));
            try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
                method.setAccessible(true);
                for(int x:new int[]{Integer.MIN_VALUE,0,Integer.MAX_VALUE})
                    assertEquals(results[i],method.invoke(null,x));
            }
        }
    }

    @Test
    void overflowingLiteralIsNotAdmitted() {
        String source="pub fnc main(i32 x): i32 { const i32 max = 2147483647; const i32 one = 1; return max + one; }";
        Path output=root.resolve("overflow");
        assertThrows(IllegalArgumentException.class,
            ()->CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }
}
