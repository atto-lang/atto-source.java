package dev.oreslang;

import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedScalarRoadmapTest {
    @org.junit.jupiter.api.Test
    void exactMixedOrdering() {
        String prefix = "pub fnc main(): int { val int n = 9007199254740993; "
                + "val float f = 9007199254740992.0; return ";
        for (String predicate : new String[]{"n > f", "f < n", "n >= f", "f <= n",
                "-1 > -1.5", "0 <= -0.0"}) {
            verify("ORDER", "42", prefix + predicate + " ? 42 : 1; }");
        }
        for (String predicate : new String[]{"n <= f", "f >= n", "0 < (0.0 / 0.0)"}) {
            verify("ORDER", "1", prefix + predicate + " ? 42 : 1; }");
        }
    }

    @TestFactory Iterable<DynamicTest> roadmap() throws Exception {
        var rows = Files.readAllLines(Path.of("src/test/resources/checked-scalar.tsv"));
        assertEquals(15, rows.size());
        return rows.stream().map(row -> {
            var fields = row.split("\\t", 3);
            return DynamicTest.dynamicTest(fields[0] + " " + fields[1],
                    () -> verify(fields[0], fields[1], fields[2]));
        }).toList();
    }

    private static void verify(String id, String expected, String source) {
        if (id.startsWith("TYPE-")) {
            StrictOkPayloadWidthTest.checkMatch(source);
            if (id.equals("TYPE-001")) StrictOkPayloadWidthTest.rejectMatch(source.replace("int n", "i32 n"));
            return;
        }
        try (var context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            var unit = Source.newBuilder("ores", source, "roadmap.atto").buildLiteral();
            if (expected.matches("-?[0-9]+")) {
                assertEquals(Long.parseLong(expected), context.eval(unit).asLong());
            } else {
                String diagnostic = switch (expected) {
                    case "zero" -> "ORES_I64_DIVISION_BY_ZERO";
                    case "range" -> "integer literal overflows signed 64-bit";
                    default -> expected;
                };
                var ex = assertThrows(RuntimeException.class, () -> context.eval(unit));
                assertTrue(ex.getMessage().contains(diagnostic), ex::getMessage);
            }
        }
    }
}
