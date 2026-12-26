package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class AsyncPrimitiveTest {
    @Test @Timeout(30)
    void runtimePrimitivesAndPhysicalCancellation() throws Exception {
        AsyncPrimitiveProbe.main(new String[0]);
    }
}
