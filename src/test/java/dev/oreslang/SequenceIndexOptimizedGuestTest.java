package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.ast.Ast;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Strict guest index parity before and after executable-build optimization. */
final class SequenceIndexOptimizedGuestTest {
    private static String execute(String source, boolean optimized) throws Exception {
        Ast.Program program;
        if (optimized) {
            var compiled = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable());
            var readmitted = TypeChecker.checkTypesWithDiagnostics(compiled.program(), true);
            OwnershipChecker.check(readmitted.program(), readmitted.shortInferredAliases());
            program = readmitted.program();
        } else {
            program = OresCompiler.parseAndTypeCheckStrictAtto(source);
        }
        String name = "sequence-index-optimized.atto";
        var output = new ByteArrayOutputStream();
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
             Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source,
                    name).mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void dynamicWriteReadsBackAndPreservesOtherSlots() throws Exception {
        String source = """
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    val Array<int> slots = [11, 22, 33];
                    val int index = selector();
                    slots[index] = 42;
                    stdio.println(slots[0]);
                    stdio.println(slots[index]);
                    stdio.println(slots[2]);
                    return;
                }
                """;
        for (boolean optimized : new boolean[]{false, true}) {
            assertEquals("11\n42\n33\n", execute(source, optimized));
        }
    }

    @Test
    void tupleReadUsesDynamicIndex() throws Exception {
        String source = """
                fnc selector(): int { return 1; }
                pub fnc main(): void {
                    const pair = tuple(11, 42);
                    val int index = selector();
                    stdio.println(pair[index]);
                    return;
                }
                """;
        for (boolean optimized : new boolean[]{false, true}) {
            assertEquals("42\n", execute(source, optimized));
        }
    }

    private static void reject(String index, boolean write, String diagnostic) {
        String operation = write ? "slots[index] = 42;" : "stdio.println(slots[index]);";
        String source = """
                fnc selector(): int { return %s; }
                pub fnc main(): void {
                    val Array<int> slots = [11, 22];
                    val int index = selector();
                    %s
                    return;
                }
                """.formatted(index, operation);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckNumericProfile(source, true),
                "dynamic index must reach the runtime boundary");
        String prior = null;
        for (boolean optimized : new boolean[]{false, true}) {
            var failure = assertThrows(PolyglotException.class, () -> execute(source, optimized));
            assertFalse(failure.isInternalError(), "ordinary index denial must not be an engine fault");
            assertTrue(failure.isGuestException(), "expected a guest exception");
            assertTrue(failure.getMessage() != null && failure.getMessage().contains(diagnostic),
                    () -> "unexpected failure for " + index + " write=" + write
                            + " optimized=" + optimized + ": " + failure.getMessage());
            if (prior != null) assertEquals(prior, failure.getMessage());
            prior = failure.getMessage();
        }
    }

    @Test
    void dynamicReadAndWriteRejectNegativeAndUpperBounds() {
        for (boolean write : new boolean[]{false, true}) {
            reject("-1", write, "array/list/tuple index -1 outside length 2");
            reject("2", write, "array/list/tuple index 2 outside length 2");
        }
    }

    @Test
    void dynamicReadAndWriteRejectUnrepresentableIndices() {
        for (boolean write : new boolean[]{false, true}) {
            reject("2147483648", write, "array/list index outside supported signed 32-bit range");
            reject("4294967296", write, "array/list index outside supported signed 32-bit range");
            reject("-4294967296", write, "array/list index outside supported signed 32-bit range");
        }
        System.out.println("SEQUENCE_INDEX_OPTIMIZED_BOUNDARIES_PASS");
    }

}
