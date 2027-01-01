package dev.oreslang.types;

import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class BorrowReportImportsTest {
    @TempDir Path temp;

    @Test
    void standaloneReportDoesNotInventAVerdictForALinkedCall() throws Exception {
        Path lib = temp.resolve("read.atto");
        Files.writeString(lib, """
                pub fnc total(Array<int> values): int {
                  return values.get(0) + values.get(1);
                }
                """);
        String source = """
                import fnc total from "./read.atto";
                pub fnc main(): int {
                  let mut Array<int> items = new Array<int>();
                  items.add(20);
                  items.add(22);
                  return total(items) + items.size;
                }
                """;
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        LinkedProgramRunner.validate(entry);
        assertThrows(BorrowReportV1.UnlinkedSource.class,
                () -> BorrowReportV1.report(source, entry.toString(), "a".repeat(40)));
    }

    @Test
    void importedPackageStopsExportWithoutPublishingPartialResults() throws Exception {
        Path simple = temp.resolve("simple.atto");
        Files.writeString(simple, "pub fnc main(): int { return 42; }");
        Path entry = temp.resolve("entry.atto");
        Files.writeString(entry, """
                import module http_routing from pkg "@atto-lang.http.routing/routing";
                pub fnc main(): int { return 42; }
                """);
        Path report = temp.resolve("report.jsonl");
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            assertEquals(2, BorrowReportCli.run(new String[] {
                    "--emit-borrow-report", simple.toString(), entry.toString(),
                    "--out", report.toString(), "--compiler-git-sha", "b".repeat(40)
            }, System.out, err));
        }
        String message = errors.toString(StandardCharsets.UTF_8);
        assertTrue(message.contains("entry.atto"), message);
        assertTrue(message.contains("linked compiler"), message);
        assertFalse(Files.exists(report));
    }
}
