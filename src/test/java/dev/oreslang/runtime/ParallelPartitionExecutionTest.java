package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class ParallelPartitionExecutionTest {
    @Test void partitionsExecuteDisjointUpdates() throws Exception {
        ParallelPartitionExecutionChecks.run();
    }
}
