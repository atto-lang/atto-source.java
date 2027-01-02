package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** `stop!` is the reserved operation. Bare `stop` names anything a name can name. */
final class StopIsAnOrdinaryNameTest {
    private static final String PROGRAM = """
            define class Range as
              pub final int stop;
              constructor(int stop) { self.stop = stop; }
              pub width(int start): int { return self.stop - start; }
            end
            define class Timer as
              constructor() { }
              pub stop(): int { return 1; }
            end
            define module app
              fnc plus(int stop): int { return stop + 1; }
              fnc count(int start, int stop): int { return stop - start; }
              pub fnc main(): void {
                val range = new Range(9);
                val timer = new Timer();
                let stop = count(2, 5);
                set stop <- stop + range.width(4);
                stdio.println(plus(stop) + timer.stop());
                return;
              }
            end
            """;

    @Test
    void stopNamesFieldsParametersLocalsAndMethods() throws Exception {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(PROGRAM)));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, PROGRAM, "stop-name.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        assertEquals("10", output.toString(StandardCharsets.UTF_8).trim());
    }
}
