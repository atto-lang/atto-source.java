package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class HeterogeneousQuotaProfileTest {
    @Test void quotaProfilesPreserveGeometry() {
        HeterogeneousQuotaProfileChecks.run();
    }
}
