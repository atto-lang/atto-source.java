package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;

final class DebugIdentityBindingTest {
    @Test void boundedWeakIdentityRegistry() throws Exception {
        DebugIdentityRegistryChecks.main(new String[0]);
    }
    @Test void immutableSourceAndNodeIdentityBinding() {
        DebugProgramBindingChecks.main(new String[0]);
    }
}
