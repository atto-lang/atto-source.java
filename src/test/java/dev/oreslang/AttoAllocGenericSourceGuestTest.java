package dev.oreslang;

import dev.oreslang.stdlib.CoreLibrarySources;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoAllocGenericSourceGuestTest {
    @Test
    void canonicalGenericModulesPackageExactAttoBytes() throws Exception {
        // stdlib/alloc/vec.atto is the shared file alloc/policy/vec. The name alloc/vec is another shared file.
        for (var file : Map.of("box", "box", "policy/vec", "vec", "string", "string").entrySet()) {
            String canonical = "atto.alloc/" + file.getKey();
            assertEquals(Files.readString(Path.of("stdlib", "alloc", file.getValue() + ".atto")),
                    CoreLibrarySources.allocSource(canonical));
            assertEquals(CoreLibrarySources.allocUnitId(canonical),
                    CoreLibrarySources.allocUnitId("alloc/" + file.getKey()));
        }
    }

    /**
     * The canonical modules use generic out-of-line class receivers, a target design in
     * out-of-line-receivers-constructors-and-state-v1. The sources require unsupported
     * compilers to reject them before emitting a guest.
     */
    @Test
    void unsupportedGenericReceiversAreRejectedBeforeTheGuestRuns() {
        Path entry = Path.of("tests", "fixtures", "alloc-collections-source", "positive.atto");
        assertTrue(Files.isRegularFile(entry));
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry, Map.of()));
        assertTrue(rejected.getMessage().contains(
                "external receiver must be a non-generic nominal actor"), rejected::getMessage);
    }
}
