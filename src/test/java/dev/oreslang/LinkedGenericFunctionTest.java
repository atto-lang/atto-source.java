package dev.oreslang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Generic functions of another file, in a module that also has a signature the importer cannot type. */
final class LinkedGenericFunctionTest {
    private static final String LIB = """
            define module lib as
              pub fnc untyped(Any value): int { return 1; }
              pub fnc same<T>(T value): T { return value; }
              pub fnc last<T>(T a): T { return a; }
              pub fnc last<T>(T a, T b): T { return b; }
              pub susp fnc apply<T: Sendable>(T value, Sendable<fnc(T) -> T> f): T { return f(value); }
            end
            """;

    @TempDir Path directory;

    @Test
    void importedGenericFunctionsAreInferredSpecializedAndOverloaded() throws Exception {
        assertEquals("1 a 2 4 6 1", run("""
                stdio.stdout.write(lib.same(1)); stdio.stdout.write(" ");
                stdio.stdout.write(lib.same<string>("a")); stdio.stdout.write(" ");
                stdio.stdout.write(lib.last(2)); stdio.stdout.write(" ");
                stdio.stdout.write(lib.last<int>(3, 4)); stdio.stdout.write(" ");
                stdio.stdout.write(lib.apply(5, |int x| : int -> x + 1)); stdio.stdout.write(" ");
                stdio.stdout.write(lib.untyped("anything"));
                """));
    }

    @Test
    void importedGenericFunctionsAreTyped() {
        for (String[] c : new String[][] {
                {"expected STRING", "const string s = lib.same(1);"},
                {"expected STRING", "lib.same<string>(1);"},
                {"conflicting inference for generic 'T'", "lib.last(1, \"b\");"},
                {"has type INT but expected STRING", "lib.apply(5, |string s| : string -> s);"}}) {
            RuntimeException rejected = assertThrows(RuntimeException.class, () -> run(c[1]), c[1]);
            assertTrue(rejected.getMessage().contains(c[0]), rejected.getMessage());
        }
    }

    private String run(String body) throws Exception {
        Files.writeString(directory.resolve("lib.atto"), LIB);
        Path entry = directory.resolve("main.atto");
        Files.writeString(entry, "import module lib from \"./lib.atto\";\npub susp fnc main(): void {\n" + body + "\n}\n");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, new ByteArrayOutputStream());
        return output.toString(StandardCharsets.UTF_8);
    }
}
