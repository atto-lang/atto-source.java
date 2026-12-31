package dev.oreslang;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.stdlib.CoreLibrarySources;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Closed source registration and actual source-linked Spin scalar policy tests. */
final class SpinScalarPolicyGuestTest {
    @Test void explicitRegistryPackagesOriginalSourceBytes() throws Exception {
        for (String unit : new String[]{"core/utf8_width_v1", "core/budget_growth_v2", "core/html_text_width_v1"}) {
            var canonical = CoreLibrarySources.libraryUnit("atto." + unit);
            var suffixed = CoreLibrarySources.libraryUnit("atto." + unit + ".atto");
            assertEquals(canonical, suffixed);
            assertArrayEquals(Files.readAllBytes(Path.of("stdlib", unit + ".atto")),
                    CoreLibrarySources.librarySource(canonical).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertEquals(CoreLibrarySources.libraryUnit("atto.core/budget_growth_v2"),
                CoreLibrarySources.libraryUnit("atto.alloc/budget_growth_v2"));
        assertEquals(CoreLibrarySources.libraryUnit("atto.core/html_text_width_v1"),
                CoreLibrarySources.libraryUnit("atto.std/html_text_width_v1"));
        for (String name : new String[]{"atto.alloc/unknown", "atto.core/unknown", "atto.std/unknown",
                "atto.alloc/../budget_growth_v2", "atto.std/html_text_width_v1.ores"}) {
            assertThrows(IllegalArgumentException.class, () -> CoreLibrarySources.libraryUnit(name), name);
        }
    }

    @Test void allSharedPolicyFixturesExecuteWithActualImports() throws Exception {
        for (String name : new String[]{"alloc-budget-growth-v2", "alloc-budget-growth-monotonic-v6",
                "html-text-width-v1", "escape-reserve-composition-v7"}) {
            Path fixture = Path.of("tests", "fixtures", name + ".atto");
            assertTrue(Files.isRegularFile(fixture), name);
            LinkedProgramRunner.validate(fixture, Map.of());
            var result = LinkedProgramRunner.runWithExitStatus(fixture, IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), new ByteArrayOutputStream(), new ByteArrayOutputStream());
            assertEquals(0, result.exitStatus(), name);
        }
    }
}
