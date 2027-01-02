package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * An actor message that is an object. It moves: the sender cannot use it any more,
 * and the receive owns it. Most of the programs are those of atto-source.llvm
 * (taken-mail-v1) and atto-source.net (received-mail-v1). Each runs twice: with the
 * classes imported from a file of their own, and with the classes in the same file.
 */
@Timeout(120)
final class ObjectMailGuestTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures/object-mail-v1");

    static Stream<String> accepted() throws Exception { return programs("pass"); }
    static Stream<String> refused() throws Exception { return programs("reject"); }

    private static Stream<String> programs(String folder) throws Exception {
        try (var files = Files.list(PROGRAMS.resolve(folder))) {
            return files.map(file -> folder + "/" + file.getFileName()).sorted().toList().stream();
        }
    }

    private static List<String> notes(String program, String kind) throws Exception {
        return Files.readAllLines(PROGRAMS.resolve(program)).stream()
                .filter(line -> line.startsWith("// " + kind + ": "))
                .map(line -> line.substring(kind.length() + 5)).toList();
    }

    private static List<String> run(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals(0, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8).lines().toList();
    }

    @TempDir Path folder;

    /** The same program with the classes that it imports written into it. */
    private Path inOneFile(String program) throws Exception {
        String imports = "(?m)^import class \\w+ from \"../types.atto\";\n";
        String source = Files.readString(PROGRAMS.resolve(program)).replaceAll(imports, "");
        assertFalse(source.contains("types.atto"), source);
        return Files.writeString(folder.resolve("main.atto"), source + Files.readString(PROGRAMS.resolve("types.atto")));
    }

    /** Messages of one actor can run at the same time, so the lines are compared without their order. */
    @ParameterizedTest
    @MethodSource("accepted")
    void runs(String program) throws Exception {
        for (Path file : List.of(PROGRAMS.resolve(program), inOneFile(program)))
            assertEquals(notes(program, "say").stream().sorted().toList(), run(file).stream().sorted().toList());
    }

    @ParameterizedTest
    @MethodSource("refused")
    void refuses(String program) throws Exception {
        for (Path file : List.of(PROGRAMS.resolve(program), inOneFile(program))) {
            String said = assertThrows(Throwable.class, () -> run(file)).toString();
            assertTrue(said.contains(notes(program, "expect").getFirst()), said);
        }
    }
}
