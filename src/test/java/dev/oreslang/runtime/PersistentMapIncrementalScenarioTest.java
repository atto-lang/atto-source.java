package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Maven/JUnit entry point for the standalone host reference scenario. */
@Timeout(20)
final class PersistentMapIncrementalScenarioTest {
    @Test
    void batchedUpdatesAndSpeculativeBranchesMatchFullRecomputation() {
        PersistentMapIncrementalScenario.run();
    }
}
