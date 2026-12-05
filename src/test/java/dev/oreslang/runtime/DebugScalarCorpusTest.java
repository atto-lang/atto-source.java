package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

final class DebugScalarCorpusTest {
    @Test void nativeAndJsAsciiCorpus() throws Exception {
        DebugScalarCorpusChecks.main(new String[0]);
    }
}
