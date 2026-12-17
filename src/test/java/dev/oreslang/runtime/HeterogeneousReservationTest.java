package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class HeterogeneousReservationTest {
    @Test void occupiedQuotaAndReservationRemainDistinct() {
        HeterogeneousReservationChecks.run();
    }
}
