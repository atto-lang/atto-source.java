package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class VrtlAdmissionGuestTest {
    @TempDir Path scratch;

    @Test
    void exactScalarGuest() throws Exception {
        byte[] source;
        try (var in = getClass().getResourceAsStream("/atto/vrtl-admission/vrtl_admission.atto")) {
            assertNotNull(in);
            source = in.readAllBytes();
        }
        MessageDigest hash = MessageDigest.getInstance("SHA-1");
        hash.update(("blob " + source.length + "\0").getBytes(StandardCharsets.US_ASCII));
        hash.update(source);
        assertEquals("87cbbdcabc55fb25ffda29c54519769fd7f0a339", HexFormat.of().formatHex(hash.digest()));
        Path entry = scratch.resolve("main.atto");
        Files.writeString(entry, new String(source, StandardCharsets.UTF_8)
                + "\npub routine main(): void { stdio.stdout.println(vrtl_fixture()); return; }\n");
        assertEquals(1, LinkedProgramRunner.validate(entry, Map.of()).units().size());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals(1, result.units().size());
        assertEquals("42\n", out.toString(StandardCharsets.UTF_8));
        System.out.println("VRTL_GUEST_EXECUTED backend=java result=42");
    }
}
