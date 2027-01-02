package dev.oreslang.launcher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

final class ProcessGuestArgumentsTest {
    @TempDir Path directory;

    private Path source(String text) throws Exception {
        return Files.writeString(directory.resolve("main.atto"), text);
    }

    @Test void delimiterBindsOnlyGuestValuesAndScopeDoesNotLeak() throws Exception {
        Path entry = source("""
                pub fnc main(): int {
                  if process.args_count() neq 6 do return 1; fi
                  if process.arg(0) neq "--static-safety" do return 2; fi
                  if process.arg(1) neq "--allow-all" do return 3; fi
                  if process.arg(2) neq "--ores-capabilities=JAVA_INTEROP" do return 4; fi
                  if process.arg(3) neq "--" do return 5; fi
                  if process.arg(4) neq "" do return 6; fi
                  if process.arg(5) neq "café 🚀" do return 7; fi
                  return 42;
                }
                """);
        assertEquals(42, OresMain.exitStatusForArgs(new String[]{
                "--no-core-log", entry.toString(), "--", "--static-safety", "--allow-all",
                "--ores-capabilities=JAVA_INTEROP", "--", "", "café 🚀"
        }));
        source("pub fnc main(): int { return process.args_count(); }");
        assertEquals(0, OresMain.exitStatusForArgs(new String[]{entry.toString()}));
    }

    @Test void duplicateScopedReadGrantsDoNotBecomeAnUnrestrictedGrant() throws Exception {
        Path first = Files.writeString(directory.toRealPath().resolve("first.log"), "first\n");
        Path second = Files.writeString(directory.toRealPath().resolve("second.log"), "second\n");
        Path ungranted = Files.writeString(directory.toRealPath().resolve("ungranted.log"), "secret\n");
        Path entry = source("""
                import namespace fs from std.fs;
                pub susp fnc main(): int {
                  if process.args_count() neq 4 do return 1; fi
                  val first = fs.open_text_tail(process.arg(0), 1);
                  if first.is_err() do return 2; fi
                  val a = (take! first).unwrap();
                  if a.initial_at(0) neq "first" do return 3; fi
                  a.close().unwrap();
                  val second = fs.open_text_tail(process.arg(1), 1);
                  if second.is_err() do return 4; fi
                  val b = (take! second).unwrap();
                  if b.initial_at(0) neq "second" do return 5; fi
                  b.close().unwrap();
                  if process.arg(3) neq "--allow-all" do return 6; fi
                  val denied = fs.open_text_tail(process.arg(2), 1);
                  if denied.is_ok() do return 7; fi
                  return 42;
                }
                """);
        assertEquals(42, OresMain.exitStatusForArgs(new String[]{
                entry.toString(), "--allow-read", first.toString(), "--allow-read", second.toString(),
                "--", first.toString(), second.toString(), ungranted.toString(), "--allow-all"
        }));
        assertEquals(42, OresMain.exitStatusForArgs(new String[]{
                "--allow-read=" + first, "--allow-read=" + second, entry.toString(),
                "--", first.toString(), second.toString(), ungranted.toString(), "--allow-all"
        }));
    }

    @Test void arityTypeAndBoundsAreChecked() throws Exception {
        for (String invalid : new String[]{"process.arg()", "process.arg(true)", "process.arg(\"0\")",
                "process.arg(0, 1)", "process.args_count(0)"}) {
            Path entry = source("pub fnc main(): int { val result = " + invalid + "; return 42; }");
            assertEquals(1, OresMain.exitStatusForArgs(new String[]{"--check", entry.toString()}), invalid);
        }
        for (String invalid : new String[]{"-1", "1", "9223372036854775807"}) {
            Path entry = source("pub fnc main(): int { val text = process.arg(" + invalid + "); return 42; }");
            assertEquals(1, OresMain.exitStatusForArgs(new String[]{entry.toString(), "--", "present"}));
        }
        Path entry = source("pub fnc main(): int { return process.args_count(); }");
        assertEquals(2, OresMain.exitStatusForArgs(new String[]{"--check", entry.toString(), "--", "ignored"}));
    }
}
