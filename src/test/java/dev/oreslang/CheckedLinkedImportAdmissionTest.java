package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedLinkedImportAdmissionTest {
    @TempDir Path dir;

    private int run(Path entry) throws Exception {
        return LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream()).exitStatus();
    }

    @Test
    void extensionlessTransitiveCheckedGraphExecutes() throws Exception {
        Files.writeString(dir.resolve("leaf.atto"), "pub fnc value(): int { return 42; }");
        Files.writeString(dir.resolve("middle.atto"), """
                import fnc value from "./leaf";
                pub fnc answer(): int { return value(); }
                """);
        Path entry = dir.resolve("main.atto");
        Files.writeString(entry, """
                import fnc answer from "./middle";
                pub routine main(): int { return answer(); }
                """);
        assertEquals(42, run(entry));
    }

    @Test
    void transitiveUncheckedDependencyFailsBeforeExecution() throws Exception {
        Files.writeString(dir.resolve("leaf.ores"), "pub fnc value(): int { return 42; }");
        Files.writeString(dir.resolve("middle.atto"), """
                import fnc value from "./leaf.ores";
                pub fnc answer(): int { return value(); }
                """);
        Path entry = dir.resolve("main.atto");
        Files.writeString(entry, """
                import fnc answer from "./middle";
                pub routine main(): int { return answer(); }
                """);
        var failure = assertThrows(IllegalArgumentException.class, () -> run(entry));
        assertTrue(failure.getMessage().contains("ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED"),
                failure::getMessage);
    }

    @Test
    void checkedCalleeStillRejectsOverflow() throws Exception {
        Files.writeString(dir.resolve("helper.atto"), """
                pub fnc add(int a, int b): int { return a + b; }
                """);
        Path entry = dir.resolve("main.atto");
        Files.writeString(entry, """
                import fnc add from "./helper";
                pub routine main(): int { return add(9223372036854775807, 1); }
                """);
        var failure = assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> run(entry));
        assertTrue(failure.getMessage().contains("ORES_I64_OVERFLOW"), failure::getMessage);
    }
}
