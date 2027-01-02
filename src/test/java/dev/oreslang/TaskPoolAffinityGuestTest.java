package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A task runs on the carriers of whatever started it: the main pool outside an
 * actor, the shared pool in a shared actor, and an isolated actor kind's own pool.
 * Each program does the same steps in all four places at once, and every step
 * prints its place. The stream sees which thread printed it.
 */
@Timeout(60)
final class TaskPoolAffinityGuestTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/fixtures/task-affinity-v1");
    private static final Map<String, String> POOLS = Map.of(
            "root", "ores-root-process-",
            "shared", "ores-shared-actor-dispatcher-",
            "own", "own:Own-",
            "other", "own:Other-");

    private record Line(String text, String thread) { }

    /** Keeps each line with the thread that wrote it. */
    private static final class Threads extends OutputStream {
        private final Map<Thread, ByteArrayOutputStream> open = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Line> lines = new ConcurrentLinkedQueue<>();

        @Override public void write(int value) {
            var line = open.computeIfAbsent(Thread.currentThread(), ignored -> new ByteArrayOutputStream());
            if (value != '\n') {
                line.write(value);
                return;
            }
            lines.add(new Line(line.toString(StandardCharsets.UTF_8), Thread.currentThread().getName()));
            line.reset();
        }
    }

    static Stream<String> programs() throws Exception {
        try (var files = Files.list(PROGRAMS)) {
            return files.filter(Files::isRegularFile).map(file -> file.getFileName().toString()).sorted().toList().stream();
        }
    }

    private static int header(String program, String name) throws Exception {
        var found = Pattern.compile("(?m)^// " + name + ": *(\\d+)$").matcher(Files.readString(PROGRAMS.resolve(program)));
        assertTrue(found.find(), program + " has no '" + name + "' comment");
        return Integer.parseInt(found.group(1));
    }

    @ParameterizedTest @MethodSource("programs")
    void everyStepRunsWhereItsTaskWasStarted(String program) throws Exception {
        var out = new Threads();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(PROGRAMS.resolve(program),
                IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertEquals(header(program, "exit"), result.exitStatus(), err.toString(StandardCharsets.UTF_8));

        Map<String, Integer> counts = new TreeMap<>();
        for (Line line : out.lines) {
            String place = line.text().split(" ")[0];
            String pool = POOLS.get(place);
            assertNotNull(pool, () -> "no such place: " + line);
            assertTrue(line.thread().startsWith(pool), () -> "ran on another pool: " + line);
            counts.merge(place, 1, Integer::sum);
        }
        int each = header(program, "lines");
        assertEquals(Map.of("root", each, "shared", each, "own", each, "other", each), counts);
    }
}
