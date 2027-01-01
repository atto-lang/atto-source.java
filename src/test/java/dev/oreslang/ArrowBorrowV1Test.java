package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A plain name after {@code <-} borrows (atto-spec
 * decisions/2026-12-31-arrow-borrows.md). {@code contract} holds the 43
 * programs of atto-platform-conformance contracts/arrow-borrow-v1.json;
 * {@code java} holds harder ones, and {@code paths} holds loans across
 * branches, loops, jumps and errors. ArrowLoanPathsTest adds random ones.
 */
final class ArrowBorrowV1Test {
    @TestFactory Stream<DynamicTest> contract() throws IOException { return programs("contract", 43); }

    @TestFactory Stream<DynamicTest> java() throws IOException { return programs("java", JAVA_PROGRAMS); }

    @TestFactory Stream<DynamicTest> paths() throws IOException { return programs("paths", 107); }

    private static final int JAVA_PROGRAMS = 181;

    private static Stream<DynamicTest> programs(String folder, int count) throws IOException {
        String[] lines = read(folder + "/expect").strip().split("\n");
        assertEquals(count, lines.length);
        return Stream.of(lines).map(line -> {
            String[] parts = line.split(" ", 3);
            return DynamicTest.dynamicTest(parts[0], () -> check(read(folder + "/" + parts[0] + ".atto"), parts));
        });
    }

    private static void check(String source, String[] expected) {
        if (expected[1].equals("rejects")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
            assertTrue(failure.getMessage().contains(expected[2]), failure.getMessage());
            return;
        }
        OresCompiler.parseAndTypeCheck(source);
        if (expected[1].equals("accepts")) return;
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            assertEquals(Long.parseLong(expected[2]), context.eval("ores", source).asLong());
        }
    }

    private static String read(String name) throws IOException {
        try (var in = ArrowBorrowV1Test.class.getResourceAsStream("/arrow-borrow-v1/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
