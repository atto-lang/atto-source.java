package dev.oreslang.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** {@code --check --upgrade-from}: a refused actor upgrade fails the check (atto-cbc21 HU02, HU03). */
@ResourceLock(Resources.SYSTEM_ERR)
final class AttoActorUpgradeCheckCliTest {
    private static final String V1 = counter("int", "let int count = 0;");

    @TempDir Path dir;

    private static String counter(String message, String fields) {
        return """
                define actor Counter as
                  state { %s }
                  receive(ActorMail<%s> mail): void { return; }
                end
                pub routine main(): void { return; }
                """.formatted(fields, message);
    }

    private record Run(int status, String err) { }

    private Run cli(String source, String... options) throws Exception {
        Path file = Files.writeString(dir.resolve("counter.atto"), source);
        String[] args = Arrays.copyOf(options, options.length + 1);
        args[options.length] = file.toString();
        var bytes = new ByteArrayOutputStream();
        PrintStream prior = System.err;
        try (var capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setErr(capture);
            return new Run(OresMain.exitStatusForArgs(args), bytes.toString(StandardCharsets.UTF_8));
        } finally {
            System.setErr(prior);
        }
    }

    @Test
    void theCheckCommandRefusesAndLeavesNoManifest() throws Exception {
        Path v1 = dir.resolve("v1.manifest"), v2 = dir.resolve("v2.manifest");
        assertEquals(new Run(0, ""), cli(V1, "--check", "--actor-state-manifest=" + v1));
        assertEquals(new Run(0, ""), cli(counter("int", "let int count = 0;\n  let int seen = 0;"),
                "--check", "--upgrade-from=" + v1, "--actor-state-manifest=" + v2));
        assertTrue(Files.deleteIfExists(v2));

        Run renamed = cli(counter("int", "let int sum = 0;"),
                "--check", "--upgrade-from=" + v1, "--actor-state-manifest=" + v2);
        assertEquals(1, renamed.status(), renamed.err());
        assertTrue(renamed.err().contains("E_UPGRADE_MIGRATE_MISSING: actor Counter: field 'count'"), renamed.err());
        Run computed = cli(counter("int", "let int count = 0;\n  let int seen = 1 + 1;"),
                "--check", "--upgrade-from=" + v1, "--actor-state-manifest=" + v2);
        assertEquals(1, computed.status(), computed.err());
        assertTrue(computed.err().contains("sealed actor state initializer must be a literal"), computed.err());
        assertFalse(Files.exists(v2), "a refused upgrade writes no manifest");

        assertEquals(1, cli(V1, "--check", "--upgrade-from=" + dir.resolve("absent")).status());
        assertEquals(1, cli("pub routine main(): void { return; }", "--check", "--upgrade-from=" + v1).status());
    }

    @Test
    void modesThatWouldSkipTheCheckRejectTheOptions() throws Exception {
        Path v1 = dir.resolve("v1.manifest");
        assertEquals(0, cli(V1, "--check", "--actor-state-manifest=" + v1).status());
        String from = "--upgrade-from=" + v1;
        assertEquals(2, cli(V1, from).status());
        assertEquals(2, cli(V1, from, "--analyze").status());
        assertEquals(2, cli(V1, from, "--build-analysis").status());
        assertEquals(2, cli(V1, from, "--check", "--strict-atto-standalone").status());
        assertEquals(2, cli(V1, from, from, "--check").status());
    }
}
