package dev.oreslang;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PhiloxExplicitCursorGuestTest {
    @Test
    void executesSharedExplicitCursor() throws Exception {
        Path source = Path.of("tests", "fixtures", "philox-local-cursor-unrolled.atto");
        LinkedProgramRunner.validate(source, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(
                source, IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertEquals(42, result.exitStatus(), "guest stderr=" + err);
        assertEquals(0, err.size(), "unexpected guest stderr");
        System.out.println("PHILOX_EXPLICIT_CURSOR_GUEST_PASS words=23 sequences=3");
    }
}
