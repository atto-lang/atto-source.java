package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Runs shipped examples end to end, so a language change cannot silently break them. */
final class ExampleProgramsTest {
    private static String run(Path source) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        LinkedProgramRunner.run(source, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, new ByteArrayOutputStream());
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void showcaseRuns() throws Exception {
        assertEquals("oreslang-ok\noreslang\n0.0+7.0i\n2\n", run(Path.of("examples/showcase.ores")));
    }

    @Test
    void logNamespaceSmokeRuns() throws Exception {
        assertEquals("severity=WARN|target=guest|message=disk is slow|source_id=12|trace_id=34|span_id=56"
                        + "|field1=ms:250|field2=:\nATTO_STD_LOG_GUEST_OK",
                run(Path.of("examples/log-namespace-guest-smoke.atto")));
    }

    @Test
    void perfTraceRuns() throws Exception {
        assertEquals("events=2 dropped=1 probe=27\n", run(Path.of("examples/perf-trace.atto")));
    }

    @Test
    void tensorLibraryCanBeImported(@TempDir Path directory) throws Exception {
        assertEquals("ok\n", runWithLibrary(directory, "stdlib/tensor.ores", """
                import fnc can_broadcast_2d from './library';

                pub routine main(): void {
                  if can_broadcast_2d(3, 4, 5, 4); do throw! Error("mismatched shapes admitted"); fi
                  if !can_broadcast_2d(3, 1, 1, 4); do throw! Error("valid broadcast rejected"); fi
                  stdio.println("ok");
                  return;
                }
                """));
    }

    @Test
    void layoutAdviceDividesWholeNumbers(@TempDir Path directory) throws Exception {
        assertEquals("ok\n", runWithLibrary(directory, "stdlib/analysis/layout_advice.ores", """
                import fnc aosoa_tile_candidate, structural_churn_candidate from './library';

                pub routine main(): void {
                  // 5 / 2 is 2, so a tile of 2 is not below half of 5.
                  if aosoa_tile_candidate(true, 128, 2, 5) neq ""; do throw! Error("5 / 2 is not 2"); fi
                  if aosoa_tile_candidate(true, 128, 2, 6) neq "ORES-LAYOUT133"; do throw! Error("small tile missed"); fi
                  // 135 / 8 is 16.
                  if structural_churn_candidate(true, true, 135, 16) neq ""; do throw! Error("135 / 8 is not 16"); fi
                  if structural_churn_candidate(true, true, 135, 17) neq "ORES-LAYOUT135"; do throw! Error("churn missed"); fi
                  stdio.println("ok");
                  return;
                }
                """));
    }

    private static String runWithLibrary(Path directory, String library, String program) throws Exception {
        Path root = directory.toRealPath();
        Files.copy(Path.of(library), root.resolve("library.ores"));
        return run(Files.writeString(root.resolve("main.ores"), program));
    }
}
