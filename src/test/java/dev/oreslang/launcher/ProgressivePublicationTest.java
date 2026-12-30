package dev.oreslang.launcher;

import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Same two source byte streams as the Rust browser publication regression. */
final class ProgressivePublicationTest {
    private static String source(boolean early) throws Exception {
        String source = """
                define class Meter as
                    pub let int number = 0;
                    constructor(int n) {
                        %sself.sample();
                        self.number = n;
                    }
                    pub sample(): int { return self.number; }
                end
                pub fnc main(): int {
                    val meter = new Meter(42);
                    return meter.sample();
                }
                """.formatted(early ? "" : "// ");
        assertEquals(early
                ? "4284cb271e811f0689af5b3f3b505fd54c362873b7dc466eb225ec3c9ef72935"
                : "8fa97af3c4b43872a75f610e0b19c628f233b9407b7f7fe9e6093ef255eee8bc",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(source.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        return source;
    }

    @Test
    void completedReceiverExecutes(@TempDir Path root) throws Exception {
        Path file = Files.writeString(root.resolve("meter.atto"), source(false));
        String path = file.toAbsolutePath().toString();
        assertEquals(0, OresMain.exitStatusForArgs(new String[]{"--strict-atto-standalone","--check",path}));
        assertEquals(42, OresMain.exitStatusForArgs(new String[]{"--strict-atto-standalone",path}));
    }

    @Test
    void dispatchIsRejectedForOwnershipBeforeExecution() throws Exception {
        OresCompiler.parseAndTypeCheck(source(false));
        String invalid = source(true);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(invalid));
        // The shared E_OWNERSHIP category is broader than Java's local code.
        // A generic E_INIT (or a parser error) is insufficient evidence here.
        assertEquals("Atto ownership error: E_INIT: constructor cannot invoke methods on partially initialized self",
                failure.getMessage());
    }
}
