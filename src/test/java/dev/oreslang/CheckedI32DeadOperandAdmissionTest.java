package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32DeadOperandAdmissionTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);

    @Test
    void reachableArithmeticStillRequiresProof() {
        deny("pub fnc main(i32 x): i32 { do if x >= -2147483648 && x*x > 0 then return 1; else return 0; fi }",
             "reachable", "arithmetic result may exceed signed i32");
    }

    @Test
    void deadCallDoesNotBypassArgumentValidation() {
        deny("fnc identity(i32 v): i32 { return v; } "
             + "pub fnc main(i32 x): i32 { do if x < -2147483648 && identity(x*x) > 0 then return 1; else return 0; fi }",
             "call", "arithmetic result may exceed signed i32");
    }

    private void deny(String source, String id, String reason) {
        Path output = root.resolve(id);
        var error = assertThrows(IllegalArgumentException.class,
                () -> CheckedI32PrimitiveCompiler.compile(source, "main", 1, BUDGET, output));
        assertTrue(error.getMessage().startsWith("RT-CHECKED-I32: " + reason), error::toString);
        assertFalse(Files.exists(output));
    }
}
