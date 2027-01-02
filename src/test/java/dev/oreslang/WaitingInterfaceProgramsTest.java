package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Interface methods declared with susp: a caller waits for an object that it knows only by its interface. */
final class WaitingInterfaceProgramsTest {
    private static final Path ROOT = Path.of("src/test/resources/waiting-interfaces-v1");

    static Stream<Path> pass() throws IOException { return programs("pass"); }

    static Stream<Path> reject() throws IOException { return programs("reject"); }

    private static Stream<Path> programs(String folder) throws IOException {
        try (Stream<Path> files = Files.list(ROOT.resolve(folder))) {
            return files.sorted().toList().stream();
        }
    }

    private static String note(Path program, String key) throws IOException {
        String first = Files.readAllLines(program).getFirst();
        assertTrue(first.startsWith("// " + key + ": "), program + " has no `" + key + "` line");
        return first.substring(key.length() + 5);
    }

    @ParameterizedTest
    @MethodSource("pass")
    void runs(Path program) throws Exception {
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), OutputStream.nullOutputStream(), OutputStream.nullOutputStream());
        assertEquals(Integer.parseInt(note(program, "exit")), result.exitStatus());
    }

    @ParameterizedTest
    @MethodSource("reject")
    void refuses(Path program) throws IOException {
        String source = Files.readString(program);
        String message = String.valueOf(
                assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(source)).getMessage());
        assertTrue(message.contains(note(program, "expect")), message);
    }
}
