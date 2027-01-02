package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GuardedCheckpointSchemaTest {
    @Test void blockAndBrokerHaveIdenticalWireLayout() {
        String block = "define durable actor Counter as state { let int count: 0; let int limit: 1000; } end";
        String legacy = "define durable actor Counter as state count: int = 0; state limit: int = 1000; end";
        String codec = DurableScalarSourceV1.emitJava(block);
        assertEquals(DurableScalarSourceV1.emitJava(legacy), codec);
        assertNotEquals(DurableScalarSourceV1.emitJava(block.replace("count", "balance")), codec);
        for (String invalid : new String[] {
                block.replace("limit", "count"), block.replace("1000", "9223372036854775808"),
                block.replace("}", ""), block.replace("let int", "pub let int"),
                block.replace("} end", "} state other: int = 1; end"),
                block.replace("1000", "load()")}) {
            assertThrows(IllegalArgumentException.class, () -> DurableScalarSourceV1.emitJava(invalid));
        }
    }
}
