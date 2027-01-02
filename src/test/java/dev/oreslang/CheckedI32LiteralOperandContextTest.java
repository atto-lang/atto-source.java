package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32LiteralOperandContextTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);

    @Test
    void contextualLiteralProofNeverCoercesTypedOperandsOrUnprovenWidths() {
        String[] sources = {
                "pub fnc main(i32 x, int other): bool { return x eq other; }",
                "pub fnc main(i32 x, int other): i32 { return x * other; }",
                "pub fnc main(i32 x): bool { return x eq 2147483648; }",
                "pub fnc main(i32 x): i32 { return x * -2147483649; }",
                "pub fnc main(i32 x): bool { return x eq -(1 + 2); }"
        };
        for (int i = 0; i < sources.length; ++i) {
            String source = sources[i];
            int arity = i < 2 ? 2 : 1;
            Path output = root.resolve("width-" + i);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
                    CheckedI32PrimitiveCompiler.compile(source, "main", arity, BUDGET, output));
            assertTrue(failure.getMessage().startsWith("ATTO_STRICT_"), failure::toString);
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void deadShortCircuitDoesNotAuthorizeUnsupportedOperationsOrCallees() {
        String[] sources = {
                "pub fnc main(i32 x): i32 { do if x < -2147483648 && x / x > 0.5 then return 1; else return 0; fi }",
                "fnc bad_factor(i32 x): i32 { return x * x; } pub fnc main(i32 x): i32 { do if x < -2147483648 && bad_factor(x) > 0 then return 1; else return 0; fi }"
        };
        for (int i = 0; i < sources.length; ++i) {
            String source = sources[i];
            Path output = root.resolve("dead-" + i);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () ->
                    CheckedI32PrimitiveCompiler.compile(source, "main", 1, BUDGET, output));
            assertTrue(failure.getMessage().startsWith("RT-CHECKED-I32:"), failure::toString);
            assertFalse(Files.exists(output));
        }
    }
}
