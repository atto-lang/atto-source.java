package dev.oreslang;

import org.junit.jupiter.api.Test;

final class ConstructorLoopClosureTest {
    @Test
    void allTwoFieldLoopEffectsAgreeWithConcretePublication() {
        ConstructorLoopClosureOracle.verify();
    }
}
