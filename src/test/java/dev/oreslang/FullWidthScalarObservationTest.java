package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.BuildOptions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FullWidthScalarObservationTest {
    @Test
    void fullWidthResultsThroughActualGuestStdout() throws Exception {
        String[][] cases = {
            {"9223372036854775806 + 1", "9223372036854775807"},
            {"(0 - 9223372036854775807) - 1", "-9223372036854775808"},
            {"9007199254740992 + 1", "9007199254740993"},
            {"3037000499 * 3037000499", "9223372030926249001"}
        };
        for (var fixture : cases) {
            // Preserve the common corpus expression in a checked callable.
            // A void routine observes its actual result without OS exit truncation.
            String source = "fnc observed(): int { return " + fixture[0]
                    + "; } pub routine main(): void { stdio.stdout.write(observed()); }";
            for (boolean optimize : new boolean[]{false, true}) {
                dev.oreslang.ast.Ast.Program program;
                if (optimize) {
                    var compiled = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable());
                    var checked = dev.oreslang.types.TypeChecker.checkTypesWithDiagnostics(compiled.program(), true);
                    dev.oreslang.types.OwnershipChecker.check(checked.program(), checked.shortInferredAliases());
                    program = checked.program();
                } else {
                    program = OresCompiler.parseAndTypeCheckStrictAtto(source);
                }
                var output = new ByteArrayOutputStream();
                String name = "full-width-observation.atto";
                try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
                     Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(output).build()) {
                    context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
                }
                assertEquals(fixture[1], output.toString(StandardCharsets.UTF_8), fixture[0] + " optimized=" + optimize);
                System.out.println("FULL_WIDTH_JVM_PASS value=" + fixture[1] + " optimized=" + optimize);
            }
        }
    }
}
