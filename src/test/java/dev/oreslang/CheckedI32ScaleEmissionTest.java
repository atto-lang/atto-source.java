package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimeClassfileAudit;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32ScaleEmissionTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
        new RealtimePrimitiveCompiler.Budget(1000,8);

    @Test
    void experimentalShiftEmissionAndLegacyAuditIsolation() throws Exception {
        for (int k=1;k<=30;k++) {
            int factor=1<<k,lo=Integer.MIN_VALUE/factor,hi=Integer.MAX_VALUE/factor;
            String source="pub fnc main(i32 x): i32 { do if x >= "+lo+" && x <= "+hi+
                    " then return x * "+factor+"; else return 0; fi }";
            Path output=root.resolve("scale-"+k);
            var artifact=CheckedI32PrimitiveCompiler.compileScale(source,"main",1,BUDGET,output);
            assertTrue(Files.readString(output.resolve("RtPrimitiveModule.java")).contains("(x << "+k+")"));
            assertTrue(Files.readString(artifact.manifestFile()).contains("EXPERIMENTAL_CHECKED_SCALE;NOT_CACHE_QUALIFIED"));
            assertThrows(IllegalArgumentException.class,()->RealtimeClassfileAudit.audit(artifact.classFile()));
            try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
                method.setAccessible(true);
                for (int x:new int[]{Integer.MIN_VALUE,Integer.MAX_VALUE,lo-1,lo,0,hi,hi+1}) {
                    int expected=x>=lo&&x<=hi?Math.multiplyExact(x,factor):0;
                    assertEquals(expected,method.invoke(null,x));
                }
            }
        }
    }

    @Test
    void legacyProfileAndUnsafeScaleRemainUnchanged() throws Exception {
        String safe="pub fnc main(i32 x): i32 { do if x >= -10 && x <= 10 then return x * 8; else return 0; fi }";
        var artifact=CheckedI32PrimitiveCompiler.compile(safe,"main",1,BUDGET,root.resolve("legacy"));
        assertFalse(Files.readString(root.resolve("legacy/RtPrimitiveModule.java")).contains("<<"));
        assertFalse(Files.readString(artifact.manifestFile()).contains("EXPERIMENTAL_CHECKED_SCALE"));
        assertEquals(1,RealtimeClassfileAudit.audit(artifact.classFile()).verifiedMethods());
        String unsafe="pub fnc main(i32 x): i32 { return x * 2; }";
        Path output=root.resolve("unsafe");
        assertThrows(IllegalArgumentException.class,()->CheckedI32PrimitiveCompiler.compileScale(unsafe,"main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }
}
