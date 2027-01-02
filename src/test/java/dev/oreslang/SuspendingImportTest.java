package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A suspending function can be imported and called; it cannot become a plain function value. */
@Timeout(30)
final class SuspendingImportTest {
    @TempDir Path app;

    private String run(String helper, String main) throws Exception {
        Files.writeString(app.resolve("helper.atto"), helper);
        Path file = Files.writeString(app.resolve("main.atto"), main);
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String helper(String effect) {
        return "pub " + effect + " fnc later(int n): int { await process.sleep_async(1); return n + 1; }\n";
    }

    @Test void aSuspendingFunctionIsImportedAndAwaited() throws Exception {
        for (String effect : new String[] {"susp", "async"}) {
            assertEquals("42", run(helper(effect), """
                    import fnc later from "./helper.atto";
                    pub susp fnc main(): void {
                      val n = await later(41);
                      stdio.stdout.write(n);
                      return;
                    }
                    """), effect);
        }
    }

    @Test void aPlainFunctionCannotCallAnImportedSuspendingFunction() {
        assertThrows(IllegalArgumentException.class, () -> run(helper("susp"), """
                import fnc later from "./helper.atto";
                fnc plain(): int { return later(41); }
                pub susp fnc main(): void { stdio.stdout.write(plain()); return; }
                """));
    }

    @Test void anImportedSuspendingFunctionIsNotAPlainFunctionValue() {
        for (String use : new String[] {"val f = later;", "val f = imports::later;", "val int n = apply(later);"}) {
            assertThrows(IllegalArgumentException.class, () -> run(helper("susp"), """
                    import fnc later from "./helper.atto";
                    fnc apply(Fnc<int, (int)> f): int { return f(1); }
                    pub susp fnc main(): void {
                    """ + use + "\n stdio.stdout.write(1); return; }\n"), use);
        }
    }
}
