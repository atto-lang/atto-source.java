package dev.oreslang;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AllocStringLinkedGuestTest {
    @Test void strictUtf8AndOwnedAppendExecuteActualLibrary() throws Exception {
        for (String file : new String[]{"utf8-contract.atto", "utf8-owned-append.atto"}) {
            var path = Path.of("tests", "fixtures", "alloc-collections-source", file);
            LinkedProgramRunner.validate(path, Map.of());
            var result = LinkedProgramRunner.runWithExitStatus(path, IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), new ByteArrayOutputStream(), new ByteArrayOutputStream());
            assertEquals(0, result.exitStatus(), file);
        }
    }
}
