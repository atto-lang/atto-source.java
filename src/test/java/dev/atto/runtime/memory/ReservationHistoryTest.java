package dev.atto.runtime.memory;

import org.junit.jupiter.api.Test;

final class ReservationHistoryTest {
    @Test void actualLedgerHistoriesHaveSequentialWitnesses() throws Exception {
        ReservationHistoryChecks.run();
    }
}
