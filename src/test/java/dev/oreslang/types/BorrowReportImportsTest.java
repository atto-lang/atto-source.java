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

    /** A class and its helpers in one file, for actors in another. */
    private static final String PARCEL = """
            pub define class C as
              pub let int x = 1;
            end
            pub fnc eat(rebind C c): int { return c.x; }
            """;

    private String linked(String library, String body) throws Exception {
        Files.writeString(temp.resolve("parcel.atto"), library);
        Path entry = temp.resolve("actor.atto");
        Files.writeString(entry, """
                import class C from "./parcel.atto";
                import fnc eat from "./parcel.atto";
                define actor Worker as
                  receive(ActorMail<C> mail): void { %s }
                end
                pub fnc main(): int { return 0; }
                """.formatted(body));
        Path report = temp.resolve("linked.jsonl");
        assertEquals(0, BorrowReportCli.run(new String[] {
                "--emit-borrow-report", entry.toString(), "--out", report.toString(), "--link-imports"
        }, System.out, System.err));
        return Files.readString(report);
    }

    private static String callable(String report, String name) {
        return report.lines().filter(line -> line.contains("\"function\":\"" + name + "\"")).findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + " in " + report));
    }

    @Test
    void aLinkedReportHasTheVerdictOfEachCallableOfTheFile() throws Exception {
        String good = linked(PARCEL, "const int k = imports::eat(take! mail.value);");
        assertEquals(2, good.lines().count(), good);
        for (String name : new String[] {"Worker.receive", "main"}) {
            assertTrue(callable(good, name).contains("\"verdict\":\"accept\""), good);
            assertTrue(callable(good, name).contains("mirUnavailable"), good);
        }
        String bad = callable(linked(PARCEL,
                "const int k = imports::eat(take! mail.value); const int n = mail.value.x;"), "Worker.receive");
        assertTrue(bad.contains("\"verdict\":\"reject\",\"code\":\"E_MOVED\""), bad);
    }

    @Test
    void anErrorInAnImportedFileIsNotBlamedOnTheProgram() throws Exception {
        String report = linked(PARCEL + "pub fnc bad(C c): int { return eat(take! c); }\n", "return;");
        assertEquals(1, report.lines().count(), report);
        assertTrue(callable(report, "<module>").contains("\"verdict\":\"reject\""), report);
    }

    @Test
    void linkingIsNotCombinedWithTheCacheOrTheStandaloneProfile() {
        for (String[] extra : new String[][] {{"--cache-dir", temp.toString()}, {"--strict-atto-standalone"}}) {
            var arguments = new java.util.ArrayList<>(java.util.List.of(
                    "--emit-borrow-report", "x.atto", "--out", "y.jsonl", "--link-imports"));
            arguments.addAll(java.util.List.of(extra));
            assertEquals(2, BorrowReportCli.run(arguments.toArray(String[]::new), System.out,
                    new PrintStream(new ByteArrayOutputStream())));
        }
    }
}
