package dev.oreslang.launcher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class CounterBuildCommandTest {
    private static final String SOURCE = "tests/atto_libraries/std_sharded_counter_growth.atto";
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    @TempDir Path dir;

    @Test void jarRunsOutsideTheProjectOnJavaBaseAlone() throws Exception {
        Path jar = dir.resolve("guest counter.jar");
        assertEquals(0, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar", SOURCE, jar.toString()}));
        ProcessBuilder command = new ProcessBuilder(JAVA, "-Xint", "--limit-modules", "java.base", "-jar", jar.toString());
        command.directory(dir.toFile());
        assertEquals(0, run(command));
        assertEquals("7|7|18|8", Files.readString(dir.resolve("stdout")));
    }

    @Test void malformedCommandsAndUnsupportedProgramsCannotPublishArtifacts() throws Exception {
        String output = dir.resolve("out").toString();
        assertEquals(2, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar", SOURCE}));
        assertEquals(2, OresMain.exitStatusForArgs(new String[]{"build", "--counter-native", SOURCE, output, "extra"}));
        assertEquals(2, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar", "main.ores", output}));
        assertEquals(2, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar", SOURCE, "--mode=jit"}));
        Path scalar = Files.writeString(dir.resolve("scalar.atto"), "pub fnc main(): int { return 42; }");
        assertEquals(1, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar", scalar.toString(), output}));
        assertEquals(1, OresMain.exitStatusForArgs(new String[]{"build", "--counter-jar",
                "tests/atto_libraries/neg_counter_width.atto", output}));
        assertFalse(Files.exists(Path.of(output)));
        Files.writeString(Path.of(output), "keep");
        for (String kind : new String[]{"--counter-jar", "--counter-native"}) {
            assertEquals(1, OresMain.exitStatusForArgs(new String[]{"build", kind, SOURCE, output}));
            assertEquals("keep", Files.readString(Path.of(output)));
        }
        assertTrue(ListBuildCommand.handles(new String[]{"build", SOURCE, output}));
    }

    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void failedNativeToolPublishesNeitherTheIntermediateJarNorAPartialBinary() throws Exception {
        Path tool = Files.createDirectories(dir.resolve("bin")).resolve("native-image");
        Files.writeString(tool, """
                #!/bin/sh
                set -eu
                test -z "${ATTO_TEST_SENTINEL:-}" || exit 97
                test "$1" = --no-fallback && test "$3" = -jar && test -s "$4" && test "$5" = -o || exit 98
                printf partial > "$6"
                echo native-build-rejected >&2
                exit 17
                """);
        assertTrue(tool.toFile().setExecutable(true));
        Path output = dir.resolve("guest");
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder command = new ProcessBuilder(JAVA, "-cp", cp, OresMain.class.getName(),
                "build", "--counter-native", SOURCE, output.toString());
        command.environment().put("GRAALVM_HOME", dir.toString());
        command.environment().put("ATTO_TEST_SENTINEL", "scrub-me");
        assertEquals(1, run(command));
        assertTrue(Files.readString(dir.resolve("stderr")).contains("native-build-rejected"));
        assertFalse(Files.exists(output));
        try (var files = Files.list(dir)) {
            assertFalse(files.anyMatch(p -> p.getFileName().toString().startsWith(".counter-native-")));
        }
    }

    private int run(ProcessBuilder command) throws Exception {
        Process process = command.redirectOutput(dir.resolve("stdout").toFile())
                .redirectError(dir.resolve("stderr").toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }
}
