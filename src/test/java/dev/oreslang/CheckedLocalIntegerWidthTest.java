package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedLocalIntegerWidthTest {
    @TempDir Path temp;

    private int run(String body) throws Exception {
        var file = temp.resolve("width.atto");
        Files.writeString(file, "pub fnc main(): int { " + body + " }");
        LinkedProgramRunner.validate(file, Map.of());
        return LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), OutputStream.nullOutputStream(),
                OutputStream.nullOutputStream()).exitStatus();
    }

    @Test void requireFittingLiterals() throws Exception {
        for (String width : new String[]{"int32", "i32"}) {
            assertEquals(42, run("val " + width + " x = -2147483648; if x < 0 { return 42; } return 1;"));
            for (String bad : new String[]{"2147483648", "-2147483649"}) {
                var ex = assertThrows(Exception.class,
                        () -> run("val " + width + " x = " + bad + "; return 42;"));
                assertTrue(ex.toString().contains("E_INTEGER_RANGE"), ex.toString());
            }
        }
    }

    @Test void checkBeforeRebindingOrComputingTheNextTerm() throws Exception {
        for (String body : new String[]{
                "val int32 x = 2147483647; return x + 1 - 1;",
                "val i16 x = -32768; return -x;",
                "let uint8 x = 0; set x <- x - 1; return x;",
                "val uint32 x = 4294967295; return x * 2;",
                "val int8 x = 127; val y = x; return y + 1;"}) {
            var failure = assertThrows(Exception.class, () -> run(body));
            assertTrue(failure.toString().contains("GuestOrdinaryThrow: ORES_I64_OVERFLOW"), failure.toString());
        }
        assertEquals(42, run("val int32 x = 40; return x + 2;"));
    }
}
