package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

final class AuxiliaryShutdownStageTest {
    @Test void everyNonemptyFailureCombinationHasOnlyFixedStageNames() {
        String[] names = {"http", "async", "stdio", "vm"};
        for (int mask = 1; mask < 16; mask++) {
            var expected = new ArrayList<String>();
            for (int i = 0; i < names.length; i++) {
                if ((mask & (1 << i)) != 0) expected.add(names[i]);
            }
            assertEquals(String.join(",", expected), OresContext.auxiliaryShutdownStages(mask));
        }
    }

    @Test void invalidMasksCannotProduceMisleadingStageLabels() {
        for (int mask : new int[] {0, -1, 16, 17, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> OresContext.auxiliaryShutdownStages(mask));
        }
    }
}
