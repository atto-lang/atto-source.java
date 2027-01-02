package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ActorUpgradeReferencesTest {
    @Test
    void aPositionTheUpgradeDidNotWriteIsRefused() {
        var references = new ActorUpgradeReferences();
        assertTrue(references.isEmpty());
        for (int position : new int[] {-1, 0, 1, Integer.MAX_VALUE, Integer.MIN_VALUE})
            assertThrows(SecurityException.class, () -> references.get(position), "" + position);
        assertThrows(NullPointerException.class, () -> references.add(null));
    }
}
