package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class DebugRootAuthorityTest {
    @Test void synchronousRootAuthorityDoesNotEscape() throws Exception {
        DebugRootAuthorityChecks.main(new String[0]);
    }
}
