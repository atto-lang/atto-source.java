package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32ScalarRewriteEmissionTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
        new RealtimePrimitiveCompiler.Budget(1000,8);

    // A bare literal is an int and never becomes an i32 implicitly, so arithmetic
    // on literals alone is refused before the emitter could fold it.
    @Test
    void literalArithmeticNeedsTypedOperands() {
        String[] expressions={"19 + 23","47 - 5","6 * 7","0 - 2147483647"};
        for(int i=0;i<expressions.length;i++) {
            String expression=expressions[i];
            Path output=root.resolve("fold-"+i);
            assertThrows(IllegalArgumentException.class,()->CheckedI32PrimitiveCompiler.compile(
                "pub fnc main(i32 x): i32 { return "+expression+"; }","main",1,BUDGET,output),expression);
            assertThrows(IllegalArgumentException.class,()->CheckedI32PrimitiveCompiler.compile(
                "pub fnc main(i32 x): i32 { do if x == "+expression+" then return x; else return x; fi }",
                "main",1,BUDGET,output),expression);
            assertFalse(Files.exists(output));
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
