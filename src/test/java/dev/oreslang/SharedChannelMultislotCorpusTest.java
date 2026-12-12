package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

/** Exact UTF-8 source targets from conformance #898, manifest blob 59e61bb0e904a64a986b02f048cf4a1dacad941e. */
final class SharedChannelMultislotCorpusTest {
    private static String sha256(String source) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(source.getBytes(StandardCharsets.UTF_8)));
    }

    private static void verify(String id, String good, String bad, String expected) throws Exception {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(good), id);
        System.out.println("CHANNEL_CORPUS_PASS " + id + " accept " + sha256(good));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(bad), id);
        assertTrue(failure.getMessage().contains(expected), id + ": " + failure.getMessage());
        System.out.println("CHANNEL_CORPUS_PASS " + id + " reject " + sha256(bad) + " " + expected);
    }

    @Test void pair1() throws Exception {
        verify("generic-identity-retag", "fnc carry<T>(Channel<T> input): Channel<T> {\n    return input;\n}\nfnc compute(): int {\n    val Channel<i8> original = Channel.new<i8>(1);\n    val Channel<i8> view = carry<i8>(original);\n    return 9;\n}\n", "fnc carry<T>(Channel<T> input): Channel<T> {\n    return input;\n}\nfnc compute(): int {\n    val Channel<i8> original = Channel.new<i8>(1);\n    val Channel<int> view = carry<i8>(original);\n    return 9;\n}\n",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test void pair2() throws Exception {
        verify("generic-identity-write", "fnc carry<T>(Channel<T> input): Channel<T> {\n    return input;\n}\nfnc compute(): int {\n    val original = Channel.new<i8>(1);\n    val transported = carry<i8>(original);\n    writech transported, 127;\n    return 9;\n}\n", "fnc carry<T>(Channel<T> input): Channel<T> {\n    return input;\n}\nfnc compute(): int {\n    val original = Channel.new<i8>(1);\n    val transported = carry<i8>(original);\n    writech transported, 128;\n    return 9;\n}\n",
                "ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE");
    }

    @Test void pair3() throws Exception {
        verify("explicit-generic-width", "fnc carry<T>(Channel<T> input): Channel<T> { return input; }\nfnc compute(): int {\n    val original = Channel.new<i8>(1);\n    val output = carry<i8>(original);\n    return 42;\n}\n", "fnc carry<T>(Channel<T> input): Channel<T> { return input; }\nfnc compute(): int {\n    val original = Channel.new<i8>(1);\n    val output = carry<int>(original);\n    return 42;\n}\n",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test void pair4() throws Exception {
        verify("same-slot-inferred-width", "fnc choose<T>(Channel<T> first, Channel<T> second, T seed): Channel<T> { return first; }\nfnc compute(): int {\n    val first = Channel.new<int>(1);\n    val second = Channel.new<int>(1);\n    val output = choose(first, second, 42);\n    return 42;\n}\n", "fnc choose<T>(Channel<T> first, Channel<T> second, T seed): Channel<T> { return first; }\nfnc compute(): int {\n    val first = Channel.new<int>(1);\n    val second = Channel.new<i8>(1);\n    val output = choose(first, second, 42);\n    return 42;\n}\n",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }

    @Test void pair5() throws Exception {
        verify("independent-generic-slots", "fnc choose<T, U>(Channel<T> first, Channel<U> second): Channel<T> { return first; }\nfnc compute(): int {\n    val first = Channel.new<i8>(1);\n    val second = Channel.new<int>(1);\n    val output = choose<i8, int>(first, second);\n    return 42;\n}\n", "fnc choose<T, U>(Channel<T> first, Channel<U> second): Channel<T> { return first; }\nfnc compute(): int {\n    val first = Channel.new<i8>(1);\n    val second = Channel.new<int>(1);\n    val output = choose<i8, i8>(first, second);\n    return 42;\n}\n",
                "ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES");
    }
}
