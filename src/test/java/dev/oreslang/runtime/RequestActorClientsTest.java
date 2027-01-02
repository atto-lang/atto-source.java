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
 * Tasks and ordinary actors start request actors and ask them. The programs are the same as on
 * the other compilers. Theirs with an isolated client is not here: on Java an isolated actor has
 * no shared memory, so it cannot start a shared actor.
 */
@Timeout(120)
final class RequestActorClientsTest {
    private record Run(int status, List<String> output) { }

    @TestFactory
    Stream<DynamicTest> programs() throws Exception {
        try (Stream<Path> files = Stream.concat(Files.list(Path.of("src/test/resources/request-actors-v1/pass")),
                Files.list(Path.of("src/test/resources/actor-clients-v1/pass")))) {
            List<Path> found = files.sorted().toList();
            assertEquals(10, found.size());
            return found.stream().map(program -> DynamicTest.dynamicTest(program.getFileName().toString(), () -> check(program)));
        }
    }

    private static void check(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(program, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
        List<String> head = Files.readAllLines(program);
        List<String> order = said(head, "// order: ").flatMap(line -> Stream.of(line.split(" \\| "))).toList();
        assertEquals(new Run(42, order), new Run(status, out.toString().lines().toList()), err::toString);
        List<String> says = said(head, "// says: ").toList();
        assertTrue(says.stream().allMatch(err.toString()::contains), err::toString);
        assertEquals(!says.isEmpty(), err.toString().contains("restarted after a failure"), err::toString);
    }

    private static Stream<String> said(List<String> head, String key) {
        return head.stream().filter(line -> line.startsWith(key)).map(line -> line.substring(key.length()));
    }
}
