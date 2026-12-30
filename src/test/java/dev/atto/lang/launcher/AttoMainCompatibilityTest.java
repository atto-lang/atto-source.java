package dev.atto.lang.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AttoMainCompatibilityTest {
    @TempDir Path scratch;

    private record Observation(int status, byte[] stdout, byte[] stderr) { }

    private Observation run(String mainClass, List<String> args) throws Exception {
        Path out = Files.createTempFile(scratch, "stdout-", ".txt");
        Path err = Files.createTempFile(scratch, "stderr-", ".txt");
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8", "-Duser.language=en", "-Duser.country=US",
                "-Dpolyglot.engine.WarnInterpreterOnly=false",
                "-cp", classpath, mainClass));
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile())
                .redirectError(err.toFile()).start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "launcher timed out");
            return new Observation(process.exitValue(), Files.readAllBytes(out), Files.readAllBytes(err));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void canonicalAndHistoricalLaunchersHaveSameObservations() throws Exception {
        Path source = scratch.resolve("valid source é.atto");
        Path malformed = scratch.resolve("malformed.atto");
        Files.writeString(source, "pub fnc main(): int { return 42; }\n");
        Files.writeString(malformed, "pub fnc main(): int { return ; }\n");
        List<List<String>> cases = List.of(
                List.of("--venv-compiler-facts-v1"),
                List.of("--venv-compiler-facts-v1", "extra"),
                List.of("--build-info"),
                List.of("--unknown-at-to-launcher-option"),
                List.of("--check", source.toString()),
                List.of("--check", malformed.toString()),
                List.of("--check", scratch.resolve("missing.atto").toString())
        );
        for (List<String> args : cases) {
            Observation legacy = run("dev.oreslang.launcher.OresMain", args);
            Observation canonical = run("dev.atto.lang.launcher.AttoMain", args);
            assertEquals(legacy.status(), canonical.status(), args.toString());
            assertArrayEquals(legacy.stdout(), canonical.stdout(), args.toString());
            assertArrayEquals(legacy.stderr(), canonical.stderr(), args.toString());
            if (args.equals(List.of("--venv-compiler-facts-v1"))
                    || args.equals(List.of("--build-info"))
                    || args.equals(List.of("--check", source.toString()))) {
                assertEquals(0, canonical.status(), args.toString());
            } else {
                assertNotEquals(0, canonical.status(), args.toString());
            }
        }
    }
}
