package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real linked guest candidate, not native AOT or executable-image lifetime evidence. */
final class AttoCodeImageLeaseGuestTest {
    private static final String FIXTURE_BLOB = "1fc38c11fd6b686b83ef1459832d33a348e0387e";

    private static String blob(byte[] bytes) throws Exception {
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(digest.digest(bytes));
    }

    @Test
    void canonicalLeaseGuestExecutesAll42Operations() throws Exception {
        Path entry = Path.of("tests", "fixtures", "code-lease-v1.atto");
        assertTrue(Files.isRegularFile(entry) && !Files.isSymbolicLink(entry));
        byte[] source = Files.readAllBytes(entry);
        assertEquals(FIXTURE_BLOB, blob(source), "canonical common-source fixture changed");
        LinkedProgramRunner.validate(entry, Map.of());
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(
                entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(), stdout, stderr);
        assertEquals(0, result.exitStatus(), stderr.toString(StandardCharsets.UTF_8));
        assertEquals("ATTO_CODE_LEASE_V1=42\n", stdout.toString(StandardCharsets.UTF_8));
        assertArrayEquals(source, Files.readAllBytes(entry));
    }
}
