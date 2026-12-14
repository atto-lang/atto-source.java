package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual front-end cache lifecycle regressions, separate from native guest evidence. */
final class IncrementalCacheResetTest {
    private static final String ID = "src/main.atto";
    private static final Map<String,String> SOURCES =
            Map.of(ID, "pub fnc main(): int { return 7; }");

    @Test
    void emptyStrictSnapshotEvictsOnlyStrictProfileAndOldResultSurvives() {
        var c = new IncrementalCompiler();
        var legacy = c.compile(SOURCES);
        var strict = c.compileStrictAtto(SOURCES);
        assertNotSame(legacy.units().get(ID), strict.units().get(ID));
        var empty = c.compileStrictAtto(Map.of());
        assertTrue(empty.units().isEmpty());
        assertTrue(empty.rebuiltUnits().isEmpty());
        assertTrue(empty.reusedUnits().isEmpty());
        assertTrue(empty.reparsedUnits().isEmpty());
        assertSame(legacy.units().get(ID), c.compile(SOURCES).units().get(ID));
        var next = c.compileStrictAtto(SOURCES);
        assertEquals(java.util.Set.of(ID), next.rebuiltUnits());
        assertEquals(java.util.Set.of(ID), next.reparsedUnits());
        assertNotSame(strict.units().get(ID), next.units().get(ID));
        assertEquals(java.util.Set.of(ID), strict.units().keySet());
    }

    @Test
    void rejectedEmptySnapshotPreservesBothProfilesThenClearResetsBoth() {
        var c = new IncrementalCompiler();
        var legacy = c.compile(SOURCES);
        var strict = c.compileStrictAtto(SOURCES);
        var resolutions = Map.of(ID, Map.of("package.helper", "src/helper.atto"));
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> c.compileStrictAtto(Map.of(), resolutions));
        assertTrue(rejected.getMessage().contains("nonempty source inventory"), rejected::getMessage);
        assertSame(legacy.units().get(ID), c.compile(SOURCES).units().get(ID));
        assertSame(strict.units().get(ID), c.compileStrictAtto(SOURCES).units().get(ID));
        c.clear();
        var strictNew = c.compileStrictAtto(SOURCES);
        var legacyNew = c.compile(SOURCES);
        for (var result : java.util.List.of(strictNew, legacyNew)) {
            assertEquals(java.util.Set.of(ID), result.rebuiltUnits());
            assertEquals(java.util.Set.of(ID), result.reparsedUnits());
            assertTrue(result.reusedUnits().isEmpty());
        }
        assertNotSame(strict.units().get(ID), strictNew.units().get(ID));
        assertNotSame(legacy.units().get(ID), legacyNew.units().get(ID));
        assertEquals(java.util.Set.of(ID), strict.units().keySet());
        assertEquals(java.util.Set.of(ID), legacy.units().keySet());
    }
}
