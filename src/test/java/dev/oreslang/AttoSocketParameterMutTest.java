package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Socket reads and writes, and file changes, need a {@code mut} parameter (atto-spec chapter 26). */
final class AttoSocketParameterMutTest {
    private static String function(String parameter, String body) {
        return "pub async fnc use_it(" + parameter + "): void { " + body + " return; }";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "NioReader s     | val b = await s.read_owned_bytes_async(8);",
        "NioReader s     | val b = await s.read_bytes_async(8);",
        "NioWriter s     | await s.write_owned_bytes_async(Bytes.empty());",
        "NioConnection s | val b = await s.read_owned_bytes_async(8);",
        "NioConnection s | await s.write_owned_bytes_async(Bytes.empty());",
        "NioReader s     | task scope { let Future<void> t = task { val b = await s.read_owned_bytes_async(8); return; }; }",
        "BinaryFile s    | val at = await s.append_async(Bytes.empty());",
        "BinaryFile s    | await s.truncate_async(0);",
        "BinaryFile s    | task scope { let Future<void> t = task { await s.truncate_async(0); return; }; }",
    })
    void aChangeNeedsMut(String parameter, String body) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(function("mut " + parameter, body)));
        for (String mode : new String[] {"", "rebind "}) {
            RuntimeException refused = assertThrows(RuntimeException.class,
                    () -> OresCompiler.parseAndTypeCheck(function(mode + parameter, body)), mode + parameter);
            assertTrue(refused.getMessage().contains("declare the parameter `mut`"), refused.getMessage());
        }
    }

    @Test
    void closingNeedsNoMut() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                function("rebind NioReader s", "await s.close_async();")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "plain  | val b = await s.read_at_async(0, 8);",
        "plain  | val n = await s.size_async();",
        "plain  | await s.sync_async();",
        "rebind | val n = await s.size_async(); await s.close_async();",
    })
    void readingAFileNeedsNoMut(String mode, String body) {
        String parameter = mode.equals("rebind") ? "rebind BinaryFile s" : "BinaryFile s";
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(function(parameter, body)));
    }

    /** The example in atto-spec decisions/2027-01-01-socket-reads-need-mut.md, with a caller. */
    @Test
    void theFileExampleFromTheSpecIsAccepted() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                pub async fnc add_record(mut BinaryFile log, rebind Bytes record): int {
                  val at = await log.append_async(take! record);
                  await log.sync_async();
                  await log.close_async();
                  return at;
                }
                pub async routine main(): void {
                  val f = await fs.open_binary_async("/tmp/never-opened.bin");
                  val record = Bytes.from_string("a");
                  val at = await add_record(take! f, take! record);
                  return;
                }
                """));
    }

    @Test
    void aLocalThatOwnsTheSocketNeedsNothing() {
        for (String declared : new String[] {"val", "let"}) {
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                    pub async routine main(): void {
                      val listener = await network.listen_async("127.0.0.1", 0);
                      %s socket = await listener.accept_async();
                      val b = await socket.read_owned_bytes_async(8);
                      [const input, const out] = socket.split();
                      val c = await input.read_owned_bytes_async(8);
                      await out.write_owned_bytes_async(Bytes.empty());
                      return;
                    }
                    """.formatted(declared)));
        }
    }
}
