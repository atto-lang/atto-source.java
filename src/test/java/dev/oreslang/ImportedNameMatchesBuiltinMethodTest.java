package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An imported function may share its name with a built-in collection,
 * Option/Result or Stream method. The direct call must reach the import.
 */
final class ImportedNameMatchesBuiltinMethodTest {

    private static Map<String, String> program(String name, String argument) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("lib.atto", """
                define module lib as
                  pub fnc %s(int value): int {
                    return value + 1;
                  }
                end
                """.formatted(name));
        sources.put("main.atto", """
                import fnc %s from './lib';
                pub routine main(): void {
                  val int result = %s(%s);
                  return;
                }
                """.formatted(name, name, argument));
        return sources;
    }

    @ParameterizedTest
    @ValueSource(strings = {"map", "filter", "reduce", "take", "skip", "collect",
            "transpose", "flatten", "ok", "unrelated"})
    void directCallReachesTheImport(String name) {
        Map<String, String> sources = program(name, "41");
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(sources), name);
    }

    @Test
    void argumentsAreStillCheckedAgainstTheImportedSignature() {
        Map<String, String> sources = program("transpose", "\"text\"");
        assertThrows(RuntimeException.class, () -> new IncrementalCompiler().compile(sources));
    }
}
