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
    void checkedLiteralOperationsFoldAndExecute() throws Exception {
        String[] expressions={"19 + 23","47 - 5","6 * 7","0 - 2147483647"};
        int[] results={42,42,42,-2147483647};
        for(int i=0;i<expressions.length;i++) {
            String source="pub fnc main(i32 x): i32 { return "+expressions[i]+"; }";
            Path output=root.resolve("fold-"+i);
            CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
            String java=Files.readString(output.resolve("RtPrimitiveModule.java"));
            assertTrue(java.contains("return ("+results[i]+");"),java);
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
        String source="pub fnc main(i32 x): i32 { return 2147483647 + 1; }";
        Path output=root.resolve("overflow");
        assertThrows(IllegalArgumentException.class,
            ()->CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }
}
