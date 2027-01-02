package dev.oreslang.compiler;

import dev.oreslang.runtime.LinkedProgramRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class StrictXorWidthTest {
    @TempDir Path root;

    @Test
    void assignmentKeepsTheWidthThroughBothXorSteps() throws Exception {
        Path source = Files.writeString(root.resolve("roundtrip.atto"), """
                pub fnc main(): int {
                    let int x = 43;
                    val int mask = 1;
                    set x <- x ^^ mask;
                    const middle = x;
                    set x <- x ^^ mask;
                    return middle eq 42 && x eq 43 ? 42 : 1;
                }
                """);
        LinkedProgramRunner.validateStaticSourceGraph(source, Map.of());
    }

    @Test
    void anErasedIntegerDoesNotProveAnExactWidth() throws Exception {
        Path source = Files.writeString(root.resolve("mixed.atto"), """
                pub fnc mix(int left, i32 right): int {
                    let int x = left;
                    set x <- x ^^ right;
                    return x;
                }
                """);
        var error = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validateStaticSourceGraph(source, Map.of()));
        assertTrue(error.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), error::getMessage);
    }
}
