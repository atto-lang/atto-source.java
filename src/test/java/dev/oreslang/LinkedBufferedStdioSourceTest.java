package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class LinkedBufferedStdioSourceTest {
    @TempDir Path directory;

    private static final String IMPORT = "import module words from \"./words.atto\";\n";
    private static final String WORDS = """
            define pub module words as
              pub fnc text(): String { return "linked"; }
            end
            """;
    private static String text(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }

    private Path entry(String body) throws IOException {
        Files.writeString(directory.resolve("words.atto"), WORDS);
        Path result = directory.resolve("main.atto");
        Files.writeString(result, IMPORT + body);
        return result;
    }

    private static LinkedProgramRunner.RunResult run(Path path, OutputStream out, OutputStream err)
            throws IOException {
        return LinkedProgramRunner.runWithExitStatus(path, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err);
    }

    @Test void exactLinkedProofExecutesBothDescriptorsInSuspendedMain() throws Exception {
        Path path = entry("""
                pub susp fnc main(): int {
                  val msg = words.text();
                  stdio.out.write_line(msg);
                  stdio.err.write("diagnostic ");
                  process.stderr.write_line(msg);
                  return 42;
                }
                """);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = run(path, out, err);
        var unit = result.build().units().get(path.toString());
        assertNotNull(unit);
        assertNotNull(unit.bufferedStdioProof());
        assertSame(unit.program(), unit.bufferedStdioProof().program());
        assertEquals(3, unit.bufferedStdioProof().size());
        assertEquals(42, result.exitStatus());
        assertEquals("linked\n", text(out));
        assertEquals("diagnostic linked\n", text(err));
    }

    @Test void linkedProfileDoesNotChangeOrdinaryCompilerOrUnsupportedContexts() throws Exception {
        String ordinary = "pub fnc main(): int { stdio.out.write_line(\"x\"); return 1; }";
        String suspended = "pub susp fnc main(): int { stdio.out.write_line(\"x\"); return 1; }";
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(suspended));
        assertThrows(IllegalArgumentException.class, () -> new IncrementalCompiler()
                .compile(Map.of("main.atto", suspended)));
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry(ordinary), Map.of()));
        assertTrue(rejected.getMessage().contains("STDOUT_RUNTIME_PARK_LOWERING_UNVERIFIED"), rejected::getMessage);
        for (String wrong : new String[]{"42", "true"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(
                    entry("pub susp fnc main(): int { stdio.out.write_line(" + wrong + "); return 1; }"), Map.of()));
            assertTrue(error.getMessage().contains("requires owned string"), error::getMessage);
        }
        var importedOutput = entry("pub susp fnc main(): int { await words.write(); return 1; }");
        Files.writeString(directory.resolve("words.atto"), """
                define pub module words as
                  pub susp fnc write(): void { stdio.out.write_line("unapproved"); return; }
                end
                """);
        assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(importedOutput, Map.of()));
    }

    @Test void liveBorrowAtOutputRejectsAndLastUseBeforeOutputRuns() throws Exception {
        String declarations = "define class Parcel as pub val int value; end\n";
        Path bad = entry(declarations + """
                pub susp fnc main(): int {
                  val p = new Parcel(21);
                  const view = borrow! p;
                  stdio.out.write_line("blocked");
                  return view.value + view.value;
                }
                """);
        var invalid = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(bad, Map.of()));
        assertTrue(invalid.getMessage().contains("borrow") && invalid.getMessage().contains("suspension"),
                invalid::getMessage);

        Path good = entry(declarations + """
                pub susp fnc main(): int {
                  val msg = words.text();
                  val p = new Parcel(21);
                  const view = borrow! p;
                  val n = view.value;
                  stdio.out.write_line(msg);
                  return n + n;
                }
                """);
        var output = new ByteArrayOutputStream();
        assertEquals(42, run(good, output, new ByteArrayOutputStream()).exitStatus());
        assertEquals("linked\n", text(output));
    }

    @Test @Timeout(40)
    void linkedSourceParksAtFullBufferAndResumesWithoutSkippingARecord() throws Exception {
        String frame = "x".repeat(65_536);
        Path path = entry("""
                pub susp fnc main(): int {
                  val message = words.text();
                  let int i = 0;
                  while i < 64 do
                    stdio.out.write(message);
                    set i <- i + 1;
                  done
                  stdio.err.write_line("BEFORE");
                  stdio.out.write_line("TAIL");
                  stdio.err.write_line("AFTER");
                  return 42;
                }
                """);
        Files.writeString(directory.resolve("words.atto"),
                "define pub module words as pub fnc text(): String { return \"" + frame + "\"; } end");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var before = new CountDownLatch(1);
        var after = new CountDownLatch(1);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var gated = new OutputStream() {
            private void waitForRelease() throws IOException {
                entered.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS))
                        throw new IOException("test output gate timed out");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }
            }
            @Override public void write(int b) throws IOException { waitForRelease(); out.write(b); }
            @Override public void write(byte[] b, int offset, int length) throws IOException {
                waitForRelease(); out.write(b, offset, length);
            }
        };
        var diagnostic = new OutputStream() {
            private void observe() {
                if (text(err).contains("BEFORE\n")) before.countDown();
                if (text(err).contains("AFTER\n")) after.countDown();
            }
            @Override public void write(int b) { err.write(b); observe(); }
            @Override public void write(byte[] b, int offset, int length) {
                err.write(b, offset, length); observe();
            }
        };

        var host = Executors.newSingleThreadExecutor();
        try {
            var result = host.submit(() -> run(path, gated, diagnostic));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTrue(before.await(10, TimeUnit.SECONDS));
            assertFalse(after.await(300, TimeUnit.MILLISECONDS));
            assertFalse(result.isDone());
            release.countDown();
            assertEquals(42, result.get(10, TimeUnit.SECONDS).exitStatus());
            assertEquals(frame.repeat(64) + "TAIL\n", text(out));
            assertEquals("BEFORE\nAFTER\n", text(err));
        } finally {
            release.countDown();
            host.shutdownNow();
        }
    }
}
