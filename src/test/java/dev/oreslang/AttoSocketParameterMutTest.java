package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Reading from or writing to a socket parameter needs {@code mut} (atto-spec chapter 26). */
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
    })
    void aReadOrWriteNeedsMut(String parameter, String body) {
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
