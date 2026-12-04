package dev.oreslang;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Actual checked Java/Truffle guests; not Native Image or heap placement evidence. */
final class LeadingLambdaSharedGuestIT {
    private record Case(String id, String blob, boolean accept) {}
    private static final Case[] CASES = {
        new Case("wrapped-scalar", "950272fa4c351370f26e87f5cbb7f74373e2dfee", true),
        new Case("bullet-scalar", "6ca376ec559ffbecf7605b76a844d6c5e1f7f353", true),
        new Case("wrapped-nullary", "4ec61e74ed4a204a951478f1bead1b5e02a42995", true),
        new Case("bullet-block", "b5313169164f6876e378eebcb46ccf0e2ad75ae2", true),
        new Case("wrapped-capture", "a0500246abb6eee950714f264be8db6ef8d26d06", true),
        new Case("bullet-capture", "7df1cac888abf6bf42090b945791bdc1963adcc1", true),
        new Case("wrapped-bare-head", "ed74253593a6edfc9e6f945582c8fb0d6163ef6f", false),
        new Case("bullet-bare-head", "a7c5591960a64407a739e71c112ea6ff15ee5996", false),
        new Case("wrapped-duplicate-grouped", "085f45043d32233b65bd391edf620f4e30bedc30", false),
        new Case("bullet-duplicate-post-arrow", "61463dfb95150e61fac12b465973b6ff9c7c4b99", false),
        new Case("wrapped-duplicate-trailing", "13066126ceee9f0c757a73087f077194eff255fd", false),
        new Case("wrapped-wrong-result", "4a88e49dc62d4c87f0bad7125b4b92d7713030cc", false),
        new Case("bullet-wrong-result", "2b5bfac6ecdf2955a2571ceb3fed281c10a450a8", false),
        new Case("wrapped-nonvoid-fallthrough", "50d6e70a4ef9881ba92c3c0b788bd2b0ed296763", false)
    };
    @TestFactory
    Stream<DynamicTest> exactSharedGuests() {
        // The dedicated hosted lane supplies the pinned corpus; do not silently
        // skip this class when explicitly selected.
        String root = System.getProperty("atto.leading.closure.corpus");
        assertNotNull(root, "set atto.leading.closure.corpus to pinned fixture directory");
        return Stream.of(CASES).map(c -> DynamicTest.dynamicTest(c.id(), () -> {
            Path fixture = Path.of(root).resolve(c.id() + ".atto");
            byte[] bytes = Files.readAllBytes(fixture);
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
            assertEquals(c.blob(), HexFormat.of().formatHex(digest.digest(bytes)), "fixture drift");
            if (!c.accept()) {
                assertThrows(IllegalArgumentException.class,
                        () -> LinkedProgramRunner.validate(fixture, Map.of()),
                        "invalid fixture must reject during validation");
                return;
            }
            LinkedProgramRunner.validate(fixture, Map.of());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            var result = LinkedProgramRunner.runWithExitStatus(fixture,
                    IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
            assertEquals(42, result.exitStatus());
            assertEquals("", out.toString(StandardCharsets.UTF_8));
            assertEquals("", err.toString(StandardCharsets.UTF_8));
        }));
    }
}
