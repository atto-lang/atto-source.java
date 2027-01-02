package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Eight exact source vectors from atto-platform-conformance (fixtures/future-chaining/v2).
 * The Git blob pins prohibit a JVM-only copy from silently drifting away from
 * the shared Future v2 corpus. These are real compiler/guest test methods
 * once JUnit executes, not evidence that this draft has run.
 *
 * This test is local to the source organization; no private cross-repository
 * checkout, mirroring, secret or service-token is necessary.
 */
final class FutureChainingV2PinnedGuestTest {
    @Test
    void flat_map_one_layer() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub suspends fnc main(): void {
                val Future<int> result = seed().flat_map(|int number| -> {
                    return double_it(number);
                });
                stdio.stdout.write(await result);
                return;
            }
            """;
        assertEquals("892dff20e112269d0d503823c17e9fd625f18a7f", git_blob_sha1(source), "must match the conformance fixture");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("42", run_guest(source));
    }

    @Test
    void map_preserves_nested() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub suspends fnc main(): void {
                val Future<Future<int>> nested = seed().map(|int number| -> {
                    return double_it(number);
                });
                val Future<int> inner = await nested;
                stdio.stdout.write(await inner);
                return;
            }
            """;
        assertEquals("519c18bcfcec89f69a1e8af730fa63d2f3f17b24", git_blob_sha1(source), "must match the conformance fixture");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("42", run_guest(source));
    }

    @Test
    void flatten_one_layer() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub suspends fnc main(): void {
                val Future<Future<int>> nested = seed().map(|int number| -> {
                    return double_it(number);
                });
                val Future<int> inner = nested.flatten();
                stdio.stdout.write(await inner);
                return;
            }
            """;
        assertEquals("4a76079b3bbf791e6426428d99f8f7fc5395004c", git_blob_sha1(source), "must match the conformance fixture");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("42", run_guest(source));
    }

    @Test
    void flat_map_preserves_deeper_nesting() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub suspends fnc main(): void {
                val Future<Future<int>> nested = seed().flat_map(|int number| -> {
                    return double_it(number).map(|int doubled| -> {
                        return double_it(doubled);
                    });
                });
                val Future<int> inner = await nested;
                stdio.stdout.write(await inner);
                return;
            }
            """;
        assertEquals("17ce2374c8147509d146f58291cfc145035c51d9", git_blob_sha1(source), "must match the conformance fixture");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        assertEquals("84", run_guest(source));
    }

    @Test
    void reject_flat_map_scalar() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            
            pub fnc main(): void {
                val Future<int> invalid = seed().flat_map(|int number| -> {
                    return number * 2;
                });
                return;
            }
            """;
        assertEquals("fa9630be8013ac1ff329f57477f57a42dd124000", git_blob_sha1(source), "must match the conformance fixture");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("Future.flat_map callback must return Future<T>"), error::getMessage);
    }

    @Test
    void reject_implicit_map_flatten() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub fnc main(): void {
                val Future<int> invalid = seed().map(|int number| -> {
                    return double_it(number);
                });
                return;
            }
            """;
        assertEquals("1bc8cf251990d337e482edb97450ef954088f8a5", git_blob_sha1(source), "must match the conformance fixture");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("initializer for invalid has type"), error::getMessage);
        assertTrue(error.getMessage().contains("Future"), error::getMessage);
        assertTrue(error.getMessage().contains("but expected"), error::getMessage);
    }

    @Test
    void reject_one_await_flatten() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub suspends fnc main(): void {
                val Future<Future<int>> nested = seed().map(|int number| -> {
                    return double_it(number);
                });
                val int invalid = await nested;
                return;
            }
            """;
        assertEquals("853ab1bbadc67d0538e00e8c9764bdb8ca31e71f", git_blob_sha1(source), "must match the conformance fixture");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("initializer for invalid has type"), error::getMessage);
        assertTrue(error.getMessage().contains("Future"), error::getMessage);
        assertTrue(error.getMessage().contains("but expected"), error::getMessage);
    }

    @Test
    void reject_flat_map_deeper_nesting() throws Exception {
        String source = """
            pub fnc seed(): Future<int> { return task { return 21; }; }
            pub fnc double_it(int number): Future<int> { return task { return number * 2; }; }
            
            pub fnc main(): void {
                val Future<int> invalid = seed().flat_map(|int number| -> {
                    return double_it(number).map(|int doubled| -> {
                        return double_it(doubled);
                    });
                });
                return;
            }
            """;
        assertEquals("e82f2b1a340552e07b44da3a81ce52310058ca46", git_blob_sha1(source), "must match the conformance fixture");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains("initializer for invalid has type"), error::getMessage);
        assertTrue(error.getMessage().contains("Future"), error::getMessage);
        assertTrue(error.getMessage().contains("but expected"), error::getMessage);
    }

    private static String git_blob_sha1(String source) throws Exception {
        byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        sha1.update(bytes);
        return HexFormat.of().formatHex(sha1.digest());
    }

    private static String run_guest(String source) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, source, "future-v2-pinned.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(guest);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
