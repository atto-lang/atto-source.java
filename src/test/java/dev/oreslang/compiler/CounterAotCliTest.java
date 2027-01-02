package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

final class CounterAotCliTest {
    private static final Path CORPUS = Path.of("tests/atto_libraries");
    @TempDir Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"", "_resize", "_growth", "_u64", "_unsigned"})
    void standaloneProgramRunsWithoutACompilerOrInterpreter(String suffix) throws Exception {
        Path guest = CORPUS.resolve("std_sharded_counter" + suffix + ".atto");
        Path jar = dir.resolve("counter.jar");
        CounterAotCli.compile(guest, jar);
        try (var archive = new JarFile(jar.toFile())) {
            assertTrue(archive.stream().allMatch(e -> e.getName().equals("META-INF/MANIFEST.MF")
                    || e.getName().startsWith("CounterProgram")
                    || e.getName().startsWith("dev/oreslang/runtime/CounterStorage")));
        }
        var output = dir.resolve("stdout");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toString()).directory(dir.toFile()).redirectOutput(output.toFile())
                .redirectError(dir.resolve("stderr").toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> diagnostics(dir.resolve("stderr")));
            assertTrue(Files.readAllLines(guest).contains("// expect-stdout-json: \"" + Files.readString(output) + "\""),
                    () -> diagnostics(output));
        } finally {
            process.destroyForcibly();
        }
    }

    private static String diagnostics(Path path) {
        try { return Files.readString(path); }
        catch (java.io.IOException ex) { return ex.toString(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"counter_delta", "counter_width", "u64_delta", "u64_overflow"})
    void invalidGuestDoesNotPublishAnArtifact(String name) {
        Path jar = dir.resolve("invalid.jar");
        assertThrows(RuntimeException.class, () -> CounterAotCli.compile(CORPUS.resolve("neg_" + name + ".atto"), jar));
        assertFalse(Files.exists(jar));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "await f; await f;", "if true do await f; fi"})
    void requiresOneUnconditionalJoin(String joins) throws Exception {
        Path guest = Files.writeString(dir.resolve("join.atto"), """
                import module sharded_counter as c from "atto.std/sharded_counter";
                pub async fnc main(): void {
                    val h = c.new_int(1);
                    val Future<void> f = cpu task { h.add(1); return; };
                    %s
                    return;
                }
                """.formatted(joins));
        Path jar = dir.resolve("join.jar");
        assertThrows(RuntimeException.class, () -> CounterAotCli.compile(guest, jar));
        assertFalse(Files.exists(jar));
    }

    @Test
    void existingArtifactIsPreserved() throws Exception {
        Path jar = Files.writeString(dir.resolve("existing.jar"), "original");
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> CounterAotCli.compile(CORPUS.resolve("std_sharded_counter_growth.atto"), jar));
        assertEquals("original", Files.readString(jar));
    }
}
