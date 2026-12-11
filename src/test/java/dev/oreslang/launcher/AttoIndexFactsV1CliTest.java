package dev.oreslang.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_OUT)
class AttoIndexFactsV1CliTest {
    @TempDir Path root;

    @Test
    void indexStatusAndBytesMatchCheckedOutcome() throws Exception {
        Path source = root.resolve("main.atto");
        var bytes = new ByteArrayOutputStream();
        PrintStream prior = System.out;
        try (var capture = new PrintStream(bytes, true, StandardCharsets.US_ASCII)) {
            System.setOut(capture);
            Files.writeString(source, "fnc main(): int { return 42; }", StandardCharsets.UTF_8);
            String[] args = {"--index-facts-v1", source.toString(), "src/日本.atto"};
            assertEquals(0, OresMain.exitStatusForArgs(args));
            String accepted = bytes.toString(StandardCharsets.UTF_8);
            assertTrue(accepted.contains("\"outcome\":\"accepted\""), accepted);
            assertTrue(accepted.contains("\"unit\":\"src/日本.atto\""), accepted);
            bytes.reset();
            Files.writeString(source, "fnc main(): int { return missing_name; }", StandardCharsets.UTF_8);
            assertEquals(1, OresMain.exitStatusForArgs(args));
            String rejected = bytes.toString(StandardCharsets.UTF_8);
            assertTrue(rejected.contains("\"outcome\":\"rejected\""), rejected);
            assertEquals(1, rejected.lines().count());
            bytes.reset();
            args[2] = "../main.atto";
            assertEquals(2, OresMain.exitStatusForArgs(args));
            assertEquals(0, bytes.size());
        } finally {
            System.setOut(prior);
        }
    }
}
