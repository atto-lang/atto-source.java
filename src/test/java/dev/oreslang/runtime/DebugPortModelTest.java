package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class DebugPortModelTest {
    @Test void exhaustiveBoundedModelAndMutationControls() {
        DebugPortModelChecks.main(new String[0]);
    }
}
