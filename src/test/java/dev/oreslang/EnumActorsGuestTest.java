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
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Actors with enums declared in their own file (atto-spec S-73). The programs
 * are the ones that atto-source.cranelift runs, so that the compilers agree on
 * what an enum may hold, where an actor may use it and who owns it. One of them,
 * isolated_actor, is not here: it has a plain field, and an isolated actor keeps its state in state { }.
 */
@Timeout(120)
final class EnumActorsGuestTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures/enum-actors-v1");

    /** What this compiler says about each program that no compiler may accept. */
    private static final Map<String, String> REFUSALS = Map.ofEntries(
            Map.entry("array_in_init", "E_ACTOR_INIT_TRANSFER_UNSUPPORTED"),
            Map.entry("array_in_mail", "cannot use same-file nominal enum 'Held'"),
            Map.entry("array_payload", "cannot use same-file nominal enum 'Held'"),
            Map.entry("class_payload", "cannot use same-file nominal enum 'Held'"),
            Map.entry("field_is_fixed", "'by' is not a mutable data field"),
            Map.entry("missing_case", "non-exhaustive match"),
            Map.entry("other_enum", "has type Named[name=Other"),
            Map.entry("sent_after_take", "E_MOVED"),
            Map.entry("state_loan_escapes", "ACTOR_STATE_GUARD"),
            Map.entry("state_loan_in_an_arm", "ACTOR_STATE_GUARD"),
            Map.entry("state_taken", "ACTOR_STATE_GUARD"),
            Map.entry("used_after_take", "E_MOVED"),
            Map.entry("write_in_read", "ACTOR_STATE_GUARD"),
            Map.entry("write_outside", "'level' is not a mutable data field"),
            Map.entry("wrong_mail", "has type Named[name=Other"));

    static Stream<String> accepted() throws Exception { return programs("pass"); }
    static Stream<String> refused() throws Exception { return programs("reject"); }

    private static Stream<String> programs(String folder) throws Exception {
        try (var files = Files.list(PROGRAMS.resolve(folder))) {
            return files.map(file -> file.getFileName().toString().replace(".atto", "")).sorted().toList().stream();
        }
    }

    private static String run(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals(42, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @MethodSource("accepted")
    void runs(String name) throws Exception {
        Path program = PROGRAMS.resolve("pass/" + name + ".atto");
        String order = Files.readAllLines(program).stream().filter(line -> line.startsWith("// order: "))
                .map(line -> line.substring("// order: ".length())).findFirst().orElseThrow();
        assertEquals(List.of(order.split(" \\| ")), run(program).lines().toList());
    }

    @ParameterizedTest
    @MethodSource("refused")
    void refuses(String name) {
        Throwable failure = assertThrows(Throwable.class, () -> run(PROGRAMS.resolve("reject/" + name + ".atto")));
        String said = failure.toString();
        assertTrue(said.contains(REFUSALS.get(name)), said);
    }

    @Test
    void everyRefusalIsTested() throws Exception {
        assertEquals(REFUSALS.keySet(), java.util.Set.copyOf(refused().toList()));
    }
}
