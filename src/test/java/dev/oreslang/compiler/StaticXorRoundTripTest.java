package dev.oreslang.compiler;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class StaticXorRoundTripTest {
    @TempDir Path root;

    @Test
    void compiledXorPreservesAllBitsAndReverses() throws Exception {
        Path source = Files.writeString(root.resolve("xor.atto"), """
                pub fnc change(int input, int mask): int {
                    let int x = input;
                    set x <- x ^^ mask;
                    return x;
                }
                """);
        Path out = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compile(source, "change", Map.of(), out);
        try (var loader = new URLClassLoader(new URL[]{out.toUri().toURL()}, getClass().getClassLoader())) {
            var entry = loader.loadClass(generated.binaryName());
            assertSame(loader, entry.getClassLoader());
            var run = entry.getMethod("run", long.class, long.class);
            long[] edges = {Long.MIN_VALUE, Long.MAX_VALUE, 0, -1, 1, 42, -43, 0x5555555555555555L};
            for (long x : edges) for (long mask : edges) check(run, x, mask);
            var random = new SplittableRandom(20261231);
            for (int i = 0; i < 4096; i++) check(run, random.nextLong(), random.nextLong());
        }
    }

    private static void check(java.lang.reflect.Method run, long x, long mask) throws Exception {
        long middle = (long) run.invoke(null, x, mask);
        assertEquals(x ^ mask, middle);
        assertEquals(x, (long) run.invoke(null, middle, mask));
    }

    @Test
    void booleanOperandsAreRejectedBeforePublishingClasses() throws Exception {
        Path source = Files.writeString(root.resolve("invalid.atto"),
                "pub fnc main(): int { return true ^^ false; }\n");
        Path out = root.resolve("classes");
        var error = assertThrows(IllegalArgumentException.class,
                () -> StaticNominalAotCompiler.compileExecutable(source, Map.of(), out));
        assertTrue(error.getMessage().contains("integer XOR"), error::getMessage);
        assertFalse(Files.exists(out));
    }
}
