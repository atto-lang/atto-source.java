package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Two legal serial orders for a real clear/build race, checked through public results. */
final class IncrementalCacheClearRaceTest {
    private static final String ID = "src/main.atto";
    private static final Map<String, String> SOURCE =
            Map.of(ID, "pub fnc main(): int { return 7; }");

    @Test
    void globalClearRacingWithBuildHasOnlyTwoObservableSerialOutcomes() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int iteration = 0; iteration < 32; iteration++) {
                var c = new IncrementalCompiler();
                var oldStrict = c.compileStrictAtto(SOURCE);
                var oldLegacy = c.compile(SOURCE);
                var ready = new CountDownLatch(2);
                var start = new CountDownLatch(1);
                boolean strict = (iteration & 1) == 0;
                var build = pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    return strict ? c.compileStrictAtto(SOURCE) : c.compile(SOURCE);
                });
                var clear = pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                    c.clear();
                    return true;
                });
                try {
                    assertTrue(ready.await(10, TimeUnit.SECONDS));
                } finally {
                    start.countDown();
                }
                var racing = build.get(30, TimeUnit.SECONDS);
                assertTrue(clear.get(30, TimeUnit.SECONDS));
                var old = strict ? oldStrict : oldLegacy;
                var after = strict ? c.compileStrictAtto(SOURCE) : c.compile(SOURCE);
                if (racing.reusedUnits().equals(Set.of(ID))) {
                    // Build linearized before clear.
                    assertTrue(racing.rebuiltUnits().isEmpty());
                    assertTrue(racing.reparsedUnits().isEmpty());
                    assertSame(old.units().get(ID), racing.units().get(ID));
                    assertEquals(Set.of(ID), after.rebuiltUnits());
                    assertEquals(Set.of(ID), after.reparsedUnits());
                    assertNotSame(racing.units().get(ID), after.units().get(ID));
                } else {
                    // Clear linearized before build.
                    assertEquals(Set.of(ID), racing.rebuiltUnits());
                    assertEquals(Set.of(ID), racing.reparsedUnits());
                    assertTrue(racing.reusedUnits().isEmpty());
                    assertNotSame(old.units().get(ID), racing.units().get(ID));
                    assertEquals(Set.of(ID), after.reusedUnits());
                    assertTrue(after.rebuiltUnits().isEmpty());
                    assertTrue(after.reparsedUnits().isEmpty());
                    assertSame(racing.units().get(ID), after.units().get(ID));
                }
                var other = strict ? c.compile(SOURCE) : c.compileStrictAtto(SOURCE);
                assertEquals(Set.of(ID), other.rebuiltUnits());
                assertEquals(Set.of(ID), other.reparsedUnits());
                assertTrue(other.reusedUnits().isEmpty());
                assertNotSame((strict ? oldLegacy : oldStrict).units().get(ID), other.units().get(ID));
                assertEquals(Set.of(ID), oldStrict.units().keySet());
                assertEquals(Set.of(ID), oldLegacy.units().keySet());
                assertEquals(Set.of(ID), racing.units().keySet());
            }
        }
    }
}
