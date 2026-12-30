package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32NegativeLiteralRefinementTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);

    @Test
    void safeNegativeBoundInBothOperandOrders() throws Exception {
        int cases = 0;
        for (String guard : new String[]{"x >= -46340 && x <= 46340",
                "-46340 <= x && 46340 >= x"}) {
            String source = "pub fnc main(i32 x): i32 { do if " + guard
                    + " then return x*x; else return 0; fi }";
            Path output = root.resolve("safe-" + cases++);
            CheckedI32PrimitiveCompiler.compile(source, "main", 1, BUDGET, output);
            try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                var method = Class.forName("RtPrimitiveModule", true, loader)
                        .getDeclaredMethod("main", int.class);
                method.setAccessible(true);
                for (int x : new int[]{Integer.MIN_VALUE,-46341,-46340,-1,0,1,46340,46341,Integer.MAX_VALUE}) {
                    int expected = x >= -46340 && x <= 46340 ? Math.multiplyExact(x,x) : 0;
                    assertEquals(expected, method.invoke(null, x));
                }
            }
        }
        assertEquals(2, cases);
    }

    @Test
    void widenedGuardStillRejectsOverflow() {
        String source = "pub fnc main(i32 x): i32 { do if x >= -46341 && x <= 46341 "
                + "then return x*x; else return 0; fi }";
        Path output = root.resolve("unsafe");
        var error = assertThrows(IllegalArgumentException.class,
                () -> CheckedI32PrimitiveCompiler.compile(source, "main", 1, BUDGET, output));
        assertTrue(error.getMessage().startsWith("RT-CHECKED-I32: arithmetic result may exceed signed i32"));
        assertFalse(Files.exists(output));
    }
}
