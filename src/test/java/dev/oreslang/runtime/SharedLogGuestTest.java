package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SharedLogGuestTest {
    // Original fixtures from atto-common-source 879c6b45309a144a115f7e81b001749b5c51248e.
    // tests/fixtures/guests/log.atto and tests/fixtures/guests/std/log_buffer.atto.
    private static final String LOG_SHA256 = "6a2f518522781438d373efedc780b07beeeb2e8feddeeffd8d36c4ddf870cb3d";
    private static final String BUFFER_SHA256 = "9445ad5aa74719cff105a81da0d5aca311629a8516fe745c5f2236c53f554dfb";
    @TempDir Path temp;

    @Test
    void canonicalLogAdmissionVectorsExecuteAsBuiltInImport() throws Exception {
        String fixture = fixture("log", LOG_SHA256);
        // The canonical fixture expects file-scope functions. Qualify those same
        // calls when importing the module instead of appending the source.
        String qualified = fixture.replaceAll(
                "(?<![\\w.])(valid_severity|valid_threshold|enabled|severity_name|sink_byte_budget_ok)(?=\\s*\\()",
                "log.$1");
        runCanonical("log", qualified);
    }

    @Test
    void canonicalLogBufferPreservesOrderAndAdmissionOverOneThousandRecords() throws Exception {
        runCanonical("log_buffer", fixture("log_buffer", BUFFER_SHA256));
    }

    @Test
    void legacyNamespaceLinksCanonicalPolicyAndRetainsItsQueueContract() throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var linked = LinkedProgramRunner.run(Path.of("examples/log-namespace-guest-smoke.atto"),
                IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertTrue(linked.units().containsKey("@atto.std/log.atto"), "canonical policy must link transitively");
        assertEquals("ATTO_STD_LOG_GUEST_OK", out.toString(StandardCharsets.UTF_8).trim(),
                () -> err.toString(StandardCharsets.UTF_8));
    }

    private String fixture(String name, String expectedHash) throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/resources/stdlib-parity/shared/std", name + ".atto"));
        assertEquals(expectedHash, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        String text = new String(bytes, StandardCharsets.UTF_8);
        String original = "pub fnc main(): int {";
        assertTrue(text.indexOf(original) >= 0);
        assertEquals(text.indexOf(original), text.lastIndexOf(original));
        return text.replace(original, "pub fnc canonical_result(): int {");
    }

    private void runCanonical(String module, String fixture) throws Exception {
        Path entry = temp.resolve(module + ".atto");
        Files.writeString(entry, "import module " + module + " from \"atto.std/" + module + "\";\n"
                + fixture + "\npub routine main(): void { stdio.println(canonical_result()); return; }\n");
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var linked = LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertTrue(linked.units().containsKey("@atto.std/" + module + ".atto"));
        assertEquals("42", out.toString(StandardCharsets.UTF_8).trim(),
                () -> module + ": " + err.toString(StandardCharsets.UTF_8));
        System.out.println("SHARED_LOG_GUEST_PASS atto.std/" + module);
    }
}
