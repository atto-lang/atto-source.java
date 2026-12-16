package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Candidate JVM host-call conformance; not a Native Image execution receipt. */
final class JvmStaticMathParityTest {
    @Test
    void quotedImportNestedMathCalls() {
        var policy = IsolatePolicy.developer()
                .withCapabilities(IsolatePolicy.Capability.JAVA_INTEROP);
        String[] expressions = {"Math.max(Math.abs(-42), 10)",
                "Math.max(Math.abs(-7), 19)", "Math.max(Math.abs(0), -1)",
                "Math.max(Math.min(42, 70), Math.abs(-9))",
                "Math.min(-9223372036854775808, 9223372036854775807)"};
        long[] expected = {42, 19, 0, 42, Long.MIN_VALUE};
        for (int i = 0; i < expressions.length; i++) {
            String source = "import jvm \"java.lang.Math\" as Math; "
                    + "pub fnc main(): int { return " + expressions[i] + "; }";
            try (Context context = policy.restrictedContextBuilder(
                    ExecutionProfile.serverJit(), Set.of("java.lang.Math")).build()) {
                assertEquals(expected[i], context.eval(OresLanguage.ID, source).asLong(),
                        expressions[i]);
            }
        }
    }
}
