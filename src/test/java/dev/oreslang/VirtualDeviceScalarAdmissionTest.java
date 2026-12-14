package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class VirtualDeviceScalarAdmissionTest {
    @Test
    void executesExactSharedScalarAdmissionFixture() throws Exception {
        byte[] fixture;
        try (var in = Objects.requireNonNull(
                getClass().getResourceAsStream("/vrtl/vrtl_admission.atto"))) {
            fixture = in.readAllBytes();
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + fixture.length + "\0").getBytes(StandardCharsets.US_ASCII));
        assertEquals("87cbbdcabc55fb25ffda29c54519769fd7f0a339",
                HexFormat.of().formatHex(digest.digest(fixture)));
        String source = new String(fixture, StandardCharsets.UTF_8)
                + "\npub fnc main(): int { return vrtl_fixture(); }\n";
        try (Context context = Context.newBuilder(OresLanguage.ID).build()) {
            var value = context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "vrtl_admission.atto").buildLiteral());
            assertEquals(42L, value.asLong());
        }
    }
}
