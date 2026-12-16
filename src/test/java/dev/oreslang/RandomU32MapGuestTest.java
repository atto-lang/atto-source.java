package dev.oreslang;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RandomU32MapGuestTest {
    @Test
    void executesExactSharedRangeSource() throws Exception {
        executeGuest("random-u32-map-guest-v1.atto");
        System.out.println("RANDOM_U32_MAP_GUEST_PASS cases=14");
    }

    @Test
    void executesExactSharedPhiloxSource() throws Exception {
        executeGuest("philox-word-at-v1.atto");
        System.out.println("PHILOX_WORD_AT_GUEST_PASS cases=26");
    }

    private void executeGuest(String fixture) throws Exception {
        Path source = Path.of("tests", "fixtures", fixture);
        LinkedProgramRunner.validate(source, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(
                source, IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertEquals(42, result.exitStatus(), "guest stderr=" + err);
    }
}
