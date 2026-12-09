package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;

final class ActorSessionRetirementTest {
    @Test void preservesPrimaryAndAttemptsEverySibling() throws Exception {
        ActorSessionRetirementCheck.main(new String[0]);
    }
}
