package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class FixedTreeF64ReductionTest {
    @Test void executorPartitionsPreserveFixedAssociation() throws Exception {
        FixedTreeF64ReductionChecks.run();
    }
}
