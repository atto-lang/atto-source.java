package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Actual linked guest acceptance, not a physical activation-count receipt. */
@Timeout(180)
final class CrossUnitTailTransferTest {
    @TempDir Path directory;

    private Path cycle(int depth, boolean explicit) throws Exception {
        String callA = explicit ? "imports::a" : "a";
        String callB = explicit ? "imports::b" : "b";
        Files.writeString(directory.resolve("a.ores"), """
                import fnc b from "./b.ores";
                pub fnc a(int n, int acc): int {
                  if n == 0; do return acc; fi
                  return %s(n - 1, acc + 1);
                }
                """.formatted(callB));
        Files.writeString(directory.resolve("b.ores"), """
                import fnc a from "./a.ores";
                pub fnc b(int n, int acc): int {
                  if n == 0; do return acc; fi
                  return %s(n - 1, acc + 1);
                }
                """.formatted(callA));
        Path entry = directory.resolve("main.ores");
        Files.writeString(entry, """
                import fnc a from "./a.ores";
                pub routine main(): void {
                  stdio.stdout.write(a(%d, 42));
                  return;
                }
                """.formatted(depth));
        return entry;
    }

    private String run(Path entry) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, err);
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void shallowLinkedCycleEstablishesFixtureAdmission() throws Exception {
        assertEquals("52", run(cycle(10, false)));
        assertEquals("52", run(cycle(10, true)));
    }

    @Test void deepNamedImportCycleReturnsCorrectAccumulator() throws Exception {
        assertEquals("50042", run(cycle(50_000, false)));
    }

    @Test void deepExplicitImportCycleReturnsCorrectAccumulator() throws Exception {
        assertEquals("50042", run(cycle(50_000, true)));
    }

    @Test void crossUnitDeferRunsExactlyOnceAfterCallee() throws Exception {
        Files.writeString(directory.resolve("leaf.ores"), """
                pub fnc leaf(): int {
                  stdio.stdout.write("L");
                  return 42;
                }
                """);
        Path entry = directory.resolve("main.ores");
        Files.writeString(entry, """
                import fnc leaf from "./leaf.ores";
                fnc caller(): int {
                  defer stdio.stdout.write("D");
                  return imports::leaf();
                }
                pub routine main(): void {
                  stdio.stdout.write(caller());
                  return;
                }
                """);
        assertEquals("LD42", run(entry));
    }

    @Test void incompatibleProviderReturnRejectedAtLinkTime() throws Exception {
        Path entry = cycle(10, true);
        Files.writeString(directory.resolve("b.ores"),
                "pub fnc b(int n, int acc): bool { return true; }");
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry, Map.of()));
        assertTrue(failure.getMessage().toLowerCase(java.util.Locale.ROOT).contains("return"),
                failure::getMessage);
    }
}
