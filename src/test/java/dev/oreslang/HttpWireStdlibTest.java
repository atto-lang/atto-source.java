package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the actual stdlib pure HTTP policy, not a Java reimplementation. */
final class HttpWireStdlibTest {
    private static String evaluate(String body) throws Exception {
        String wire = Files.readString(Path.of("stdlib/net/http.ores"));
        // The pure functions do not use nio. Isolate them from the still-pending
        // filesystem/module linking migration, without rewriting their bodies.
        String unusedImport = "import fnc * as nio from \"./native.ores\";";
        assertTrue(wire.startsWith(unusedImport + "\n"));
        String program = wire.substring(unusedImport.length()) + """
                
                define module app
                  pub fnc main() => void {
                """ + body + """
                    return;
                  }
                end
                """;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "http-wire-test.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8).strip();
    }

    @Test
    void redirectClassificationMatchesExplicitStatusSet() throws Exception {
        Set<Integer> redirects = Set.of(301, 302, 303, 307, 308);
        StringBuilder program = new StringBuilder();
        StringBuilder expected = new StringBuilder();
        for (int status = 299; status <= 310; status++) {
            program.append("    if http_wire.is_redirect(").append(status)
                    .append(") do\n      stdio.println(1);\n    else\n      stdio.println(0);\n    fi\n");
            if (expected.length() > 0) expected.append('\n');
            expected.append(redirects.contains(status) ? "1" : "0");
        }
        assertEquals(expected.toString(), evaluate(program.toString()).replace("\r\n", "\n"));
    }

    @Test
    void defaultPortsAreDefinedByTheGuestStdlib() throws Exception {
        assertEquals("80\n443", evaluate("""
                    stdio.println(http_wire.default_port("http"));
                    stdio.println(http_wire.default_port("https"));
                """).replace("\r\n", "\n"));
    }
}
