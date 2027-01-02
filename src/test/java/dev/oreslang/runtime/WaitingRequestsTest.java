package dev.oreslang.runtime;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An actor may wait before it answers a request. The programs are the same as on the other
 * compilers, with these differences on Java: an answer cannot be given inside {@code handle_state},
 * whose body takes only operations on scalars; an isolated actor cannot be asked; and
 * {@code on_start} takes no arguments, so they go to {@code init}.
 */
@Timeout(120)
final class WaitingRequestsTest {
    private record Run(int status, List<String> output) { }

    @TestFactory
    Stream<DynamicTest> programs() throws Exception {
        return tests("pass", 21, WaitingRequestsTest::runs);
    }

    @TestFactory
    Stream<DynamicTest> refused() throws Exception {
        return tests("reject", 6, program -> {
            String expected = said(Files.readAllLines(program), "// expect: ").findFirst().orElseThrow();
            var err = new ByteArrayOutputStream();
            Exception refused = assertThrows(Exception.class, () -> run(program, new ByteArrayOutputStream(), err));
            assertTrue(refused.getMessage().contains(expected), refused::getMessage);
        });
    }

    private interface Check { void of(Path program) throws Exception; }

    private static Stream<DynamicTest> tests(String kind, int count, Check check) throws Exception {
        try (Stream<Path> files = Files.list(Path.of("src/test/resources/waiting-requests-v1", kind))) {
            List<Path> found = files.sorted().toList();
            assertEquals(count, found.size());
            return found.stream().map(program ->
                    DynamicTest.dynamicTest(program.getFileName().toString(), () -> check.of(program)));
        }
    }

    private static void runs(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = run(program, out, err);
        List<String> head = Files.readAllLines(program);
        List<String> printed = out.toString().lines().toList();
        List<String> order = said(head, "// order: ").flatMap(line -> Stream.of(line.split(" \\| "))).toList();
        List<String> says = said(head, "// says: ").toList();
        assertEquals(new Run(42, order.isEmpty() ? printed : order), new Run(status, printed), err::toString);
        assertTrue(says.stream().allMatch((out + "\n" + err)::contains), err::toString);
        assertTrue(said(head, "// never: ").noneMatch((out + "\n" + err)::contains), err::toString);
        // Nothing fails that the program does not speak of.
        assertEquals(says.stream().anyMatch(text -> text.contains("after a failure")),
                err.toString().contains("after a failure"), err::toString);
    }

    private static int run(Path program, ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(program, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
    }

    private static Stream<String> said(List<String> head, String key) {
        return head.stream().filter(line -> line.startsWith(key)).map(line -> line.substring(key.length()));
    }
}
