package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Candidate actual Atto guest invocation of a separately compiled test class. */
final class JvmCustomSourceImportTest {
    @Test
    void invokesOriginalJavaSourceThroughExplicitHostGrant() {
        var policy = IsolatePolicy.developer()
                .withCapabilities(IsolatePolicy.Capability.JAVA_INTEROP);
        try (Context context = policy.restrictedContextBuilder(
                ExecutionProfile.serverJit(), Set.of("atto.interop.fixture.ForeignMath")).build()) {
            String source = """
                    import jvm "atto.interop.fixture.ForeignMath" as ForeignMath;
                    pub fnc main(): int { return ForeignMath.combine(11, 9); }
                    """;
            assertEquals(42L, context.eval(OresLanguage.ID, source).asLong());
        }
    }
}
